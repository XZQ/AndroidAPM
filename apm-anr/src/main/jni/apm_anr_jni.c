/*
 * apm_anr_jni.c — SIGQUIT 信号检测 JNI 层。
 *
 * 设计要点（异步信号安全优先）：
 * 1. ART 的 "Signal Catcher" 线程通过 sigwait 消费进程级 SIGQUIT 并 dump
 *    trace；普通线程默认阻塞 SIGQUIT。本库创建一个专用接收线程并解除其
 *    SIGQUIT 阻塞，使 sigaction 安装的处理器有机会先于 sigwait 收到信号。
 * 2. 信号处理器内只做两件异步信号安全的事：
 *    - 以原子交换记录时间戳（供 Java 侧轮询消费）
 *    - 通过 tgkill 把 SIGQUIT 定向转发给 Signal Catcher 线程，
 *      保证系统的 ANR trace dump 行为不受影响
 * 3. 不做任何 JNI 回调、不分配内存、不加锁 —— Java 侧通过
 *    nativeConsumeSigquitTimestamp 轮询获取信号标志。
 * 4. SIGQUIT 处置是进程级资源：注册/注销由互斥锁序列化并按引用计数共享，
 *    同进程多个 AnrModule 实例互不撤销对方的检测；锁只在生命周期函数中
 *    持有，信号处理器内绝不加锁。
 */

#include <jni.h>

#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

/** Logcat tag。 */
#define LOG_TAG "ApmAnrNative"
/** 错误日志宏。 */
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
/** 信息日志宏。 */
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/** Signal Catcher 线程在 /proc/<pid>/task/<tid>/comm 中的名称。 */
#define SIGNAL_CATCHER_THREAD_NAME "Signal Catcher"
/** comm 读取缓冲区大小。 */
#define COMM_BUFFER_SIZE 32
/** comm 路径缓冲区大小。 */
#define COMM_PATH_BUFFER_SIZE 64
/** 接收线程空转睡眠间隔（毫秒）。 */
#define RECEIVER_SLEEP_MS 500
/** 每秒毫秒数。 */
#define MILLIS_PER_SECOND 1000LL
/** 每毫秒纳秒数。 */
#define NANOS_PER_MILLI 1000000LL

/** 最近一次 SIGQUIT 的单调毫秒标记（CLOCK_MONOTONIC，与墙钟无关）；0 表示无未消费信号。 */
static atomic_llong s_sigquit_timestamp_ms = 0;

/** ART Signal Catcher 线程 tid（注册时缓存，处理器内直接使用）。 */
static pid_t s_signal_catcher_tid = -1;

/** 注册前的原始 SIGQUIT 处理配置，注销时恢复。 */
static struct sigaction s_old_sigquit_action;

/** 处理器是否已安装（仅在 s_lifecycle_mutex 内读写）。 */
static int s_handler_installed = 0;

/**
 * 进程级注册引用计数（仅在 s_lifecycle_mutex 内读写）。
 * SIGQUIT 处置是进程级资源：同进程多个 AnrModule 实例共享一个处理器，
 * 最后一个注销者才真正卸载，避免先停的实例撤掉仍在运行实例的检测。
 */
static int s_registrations = 0;

/** 序列化注册/注销生命周期，防止并发 start/stop 竞态（信号处理器内绝不加锁）。 */
static pthread_mutex_t s_lifecycle_mutex = PTHREAD_MUTEX_INITIALIZER;

/** SIGQUIT 接收线程句柄。 */
static pthread_t s_receiver_thread;

/** 接收线程运行标志。 */
static atomic_int s_receiver_running = 0;

/**
 * 读取任意原点的单调毫秒标记。
 * clock_gettime 是异步信号安全函数，可在处理器内调用。
 *
 * @return 单调毫秒
 */
static long long monotonic_time_ms(void) {
    struct timespec ts;
    /* Detection markers use CLOCK_MONOTONIC so wall-clock corrections cannot affect intervals. */
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (long long)ts.tv_sec * MILLIS_PER_SECOND + ts.tv_nsec / NANOS_PER_MILLI;
}

/**
 * SIGQUIT 信号处理器。
 * 仅执行异步信号安全操作：记录时间戳 + 定向转发给 Signal Catcher。
 *
 * @param sig 信号编号
 * @param info 信号详情（未使用）
 * @param context 上下文（未使用）
 */
static void sigquit_handler(int sig, siginfo_t *info, void *context) {
    /* 保存被中断代码的 errno：clock_gettime/syscall 失败时会改写 errno，
     * 处理器返回后被打断的代码可能正在读取它。 */
    int saved_errno = errno;

    /* 时间戳为 0 时兜底写 1，保证 Java 侧能感知到信号 */
    long long now = monotonic_time_ms();
    atomic_store(&s_sigquit_timestamp_ms, now > 0 ? now : 1);

    /* 把信号定向转发给 Signal Catcher，保留系统 ANR trace dump 行为；
     * 该线程通过 sigwait 消费信号，不会再次触发本处理器（无递归风险） */
    if (sig == SIGQUIT && s_signal_catcher_tid > 0) {
        syscall(SYS_tgkill, getpid(), s_signal_catcher_tid, SIGQUIT);
    }

    /* 宿主可能已安装自己的 SIGQUIT 处理器；记录并转发后链式调用，避免吞掉宿主行为。
     * SIG_DFL/SIG_IGN 不是可调用函数，必须排除。 */
    if (s_old_sigquit_action.sa_flags & SA_SIGINFO) {
        if (s_old_sigquit_action.sa_sigaction != NULL) {
            s_old_sigquit_action.sa_sigaction(sig, info, context);
        }
    } else if (s_old_sigquit_action.sa_handler != SIG_DFL &&
               s_old_sigquit_action.sa_handler != SIG_IGN) {
        s_old_sigquit_action.sa_handler(sig);
    }
    errno = saved_errno;
}

/**
 * 查找 ART Signal Catcher 线程的 tid。
 * 遍历 /proc/self/task 下各线程的 comm 名称匹配。
 * 仅在注册阶段调用（opendir/fopen 非异步信号安全，不可在处理器内使用）。
 *
 * @return Signal Catcher tid；未找到返回 -1
 */
static pid_t find_signal_catcher_tid(void) {
    DIR *task_dir = opendir("/proc/self/task");
    if (task_dir == NULL) {
        return -1;
    }

    pid_t found_tid = -1;
    struct dirent *entry;
    /* 遍历所有线程目录项 */
    while ((entry = readdir(task_dir)) != NULL) {
        /* 跳过 . 和 .. */
        if (entry->d_name[0] == '.') {
            continue;
        }
        char comm_path[COMM_PATH_BUFFER_SIZE];
        snprintf(comm_path, sizeof(comm_path), "/proc/self/task/%s/comm", entry->d_name);
        FILE *comm_file = fopen(comm_path, "r");
        if (comm_file == NULL) {
            continue;
        }
        char comm[COMM_BUFFER_SIZE] = {0};
        /* 读取线程名并匹配 Signal Catcher */
        if (fgets(comm, sizeof(comm), comm_file) != NULL) {
            /* 去掉换行符 */
            comm[strcspn(comm, "\n")] = '\0';
            if (strcmp(comm, SIGNAL_CATCHER_THREAD_NAME) == 0) {
                found_tid = (pid_t)atoi(entry->d_name);
            }
        }
        fclose(comm_file);
        if (found_tid > 0) {
            break;
        }
    }
    closedir(task_dir);
    return found_tid;
}

/**
 * SIGQUIT 接收线程主循环。
 * 解除本线程的 SIGQUIT 阻塞，使进程级 SIGQUIT 投递到本线程并触发处理器；
 * 线程自身仅低频空转，等待注销标志。
 *
 * @param arg 未使用
 * @return NULL
 */
static void *sigquit_receiver_loop(void *arg) {
    (void)arg;
    pthread_setname_np(pthread_self(), "apm-anr-sigquit");

    /* 解除 SIGQUIT 阻塞：ART 默认所有线程阻塞 SIGQUIT，
     * 只有本线程解除后，内核才会把进程级信号投递到这里 */
    sigset_t unblock_set;
    sigemptyset(&unblock_set);
    sigaddset(&unblock_set, SIGQUIT);
    pthread_sigmask(SIG_UNBLOCK, &unblock_set, NULL);

    /* 低频空转等待注销；信号处理器由内核异步在本线程上调用 */
    struct timespec sleep_spec = {
        .tv_sec = 0,
        .tv_nsec = RECEIVER_SLEEP_MS * NANOS_PER_MILLI
    };
    while (atomic_load(&s_receiver_running)) {
        nanosleep(&sleep_spec, NULL);
    }
    return NULL;
}

/**
 * 注册 SIGQUIT 信号处理器。
 * 缓存 Signal Catcher tid → 安装 sigaction → 启动接收线程。
 * 引用计数：处理器已安装时只递增计数并报告成功（进程级共享）。
 * 失败即关闭（fail-closed）：任何一步失败都不安装，返回 JNI_FALSE，
 * Java 侧降级为 Watchdog-only，绝不吞掉系统 ANR 信号。
 *
 * @param env JNIEnv
 * @param thiz AnrModule 实例
 * @return JNI_TRUE 表示处理器已安装；JNI_FALSE 表示未安装
 */
JNIEXPORT jboolean JNICALL
Java_com_apm_anr_AnrModule_nativeRegisterSigquitHandler(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;

    pthread_mutex_lock(&s_lifecycle_mutex);

    /* 已安装：递增引用计数，共享既有处理器（不清零时间戳，避免丢正在等待消费的信号） */
    if (s_handler_installed) {
        s_registrations++;
        pthread_mutex_unlock(&s_lifecycle_mutex);
        return JNI_TRUE;
    }

    /* 注册阶段缓存 Signal Catcher tid，处理器内禁止做目录遍历。
     * 找不到 catcher 时拒绝安装：接收线程是唯一解除 SIGQUIT 阻塞的线程，
     * 若无法定向转发，进程级 SIGQUIT 会被本库吞掉，系统 ANR trace dump 将失效。 */
    s_signal_catcher_tid = find_signal_catcher_tid();
    if (s_signal_catcher_tid <= 0) {
        LOGE("Signal Catcher thread not found; refusing to install SIGQUIT handler");
        pthread_mutex_unlock(&s_lifecycle_mutex);
        return JNI_FALSE;
    }

    /* 新会话不得消费上一会话遗留的未消费信号标记，否则重启后会误报 ANR */
    atomic_store(&s_sigquit_timestamp_ms, 0);

    /* 安装 SIGQUIT 处理器，保存原始配置供注销恢复 */
    struct sigaction action;
    memset(&action, 0, sizeof(action));
    action.sa_sigaction = sigquit_handler;
    sigemptyset(&action.sa_mask);
    action.sa_flags = SA_SIGINFO | SA_RESTART | SA_ONSTACK;
    if (sigaction(SIGQUIT, &action, &s_old_sigquit_action) != 0) {
        LOGE("sigaction(SIGQUIT) failed");
        pthread_mutex_unlock(&s_lifecycle_mutex);
        return JNI_FALSE;
    }

    /* 启动专用接收线程（唯一解除 SIGQUIT 阻塞的线程） */
    atomic_store(&s_receiver_running, 1);
    if (pthread_create(&s_receiver_thread, NULL, sigquit_receiver_loop, NULL) != 0) {
        LOGE("failed to start sigquit receiver thread");
        /* 回滚 sigaction，保持未安装状态 */
        sigaction(SIGQUIT, &s_old_sigquit_action, NULL);
        atomic_store(&s_receiver_running, 0);
        pthread_mutex_unlock(&s_lifecycle_mutex);
        return JNI_FALSE;
    }

    s_handler_installed = 1;
    s_registrations = 1;
    LOGI("SIGQUIT handler installed, signal catcher tid=%d", (int)s_signal_catcher_tid);
    pthread_mutex_unlock(&s_lifecycle_mutex);
    return JNI_TRUE;
}

/**
 * 注销 SIGQUIT 信号处理器（引用计数递减，最后一个注销者真正卸载）。
 * 卸载顺序：先停止并回收接收线程，再恢复原始 sigaction。
 * 顺序不可颠倒：接收线程是唯一解除 SIGQUIT 阻塞的线程，若先恢复原处置
 * （ART 下通常为 SIG_DFL，默认终止进程），在接收线程退出前到达的 SIGQUIT
 * 会按默认动作直接杀死宿主进程。线程退出后进程级 SIGQUIT 只会被
 * Signal Catcher 的 sigwait 消费，此时恢复处置是安全的。
 *
 * @param env JNIEnv
 * @param thiz AnrModule 实例
 */
JNIEXPORT void JNICALL
Java_com_apm_anr_AnrModule_nativeUnregisterSigquitHandler(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;

    pthread_mutex_lock(&s_lifecycle_mutex);

    /* 未安装时无需注销 */
    if (!s_handler_installed) {
        pthread_mutex_unlock(&s_lifecycle_mutex);
        return;
    }

    /* 仍有其他实例持有处理器：只递减计数，不卸载 */
    if (s_registrations > 1) {
        s_registrations--;
        pthread_mutex_unlock(&s_lifecycle_mutex);
        return;
    }

    /* 先停止并回收接收线程：此后不再有线程解除 SIGQUIT 阻塞 */
    atomic_store(&s_receiver_running, 0);
    pthread_join(s_receiver_thread, NULL);

    /* 再恢复原始信号处理配置 */
    sigaction(SIGQUIT, &s_old_sigquit_action, NULL);

    /* 丢弃本会话未消费的信号标记，避免泄漏到下一会话 */
    atomic_store(&s_sigquit_timestamp_ms, 0);
    s_handler_installed = 0;
    s_registrations = 0;
    LOGI("SIGQUIT handler uninstalled");
    pthread_mutex_unlock(&s_lifecycle_mutex);
}

/**
 * 消费最近一次 SIGQUIT 时间戳。
 * 原子交换读取并清零，Java 侧轮询调用。
 *
 * @param env JNIEnv
 * @param thiz AnrModule 实例
 * @return 单调毫秒标记（CLOCK_MONOTONIC，非 epoch）；0 表示无未消费信号
 */
JNIEXPORT jlong JNICALL
Java_com_apm_anr_AnrModule_nativeConsumeSigquitTimestamp(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return (jlong)atomic_exchange(&s_sigquit_timestamp_ms, 0);
}
