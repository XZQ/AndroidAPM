/**
 * apm_dumper_jni.c
 *
 * Fork 子进程 Hprof Dump JNI 桥接层。
 *
 * 安全说明：在多线程 Android ART 进程中，不先暂停全部 ART Mutator 线程（`SuspendVM` /
 * `ScopedSuspendAll`）就调用 `fork()`，子进程会继承被已消失线程持有的 ART 堆/运行时锁，
 * 随后调用 `Debug.dumpHprofData()` 必然死锁直至超时被 `SIGKILL`。由于 ART 虚拟机暂停接口
 * 属于私有符号且不受公开 Android API 支持，本实现 fail-closed 直接返回 `FORK_ERROR`，
 * 让 Kotlin 侧 `HprofDumper` 立即安全回退到直接 dump，避免 10 秒子进程僵死并丢失 dump 产物。
 */

#include <jni.h>
#include <android/log.h>
#include <signal.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <errno.h>

/* ------------------------------------------------------------------ */
/* 常量定义                                                            */
/* ------------------------------------------------------------------ */

/** 日志 Tag。 */
#define TAG "ApmDumper"

/** fork 不可用/失败返回值。 */
#define FORK_ERROR (-1)

/** waitpid 返回值：子进程仍在运行。 */
#define WAIT_PID_RUNNING 0

/** Logcat 日志宏。 */
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

/* ------------------------------------------------------------------ */
/* JNI 接口                                                            */
/* ------------------------------------------------------------------ */

/**
 * JNI_OnLoad：校验 JNI 环境并返回受支持的 JNI 版本号。
 *
 * @param vm JavaVM 指针
 * @param reserved 预留参数
 * @return JNI 版本号
 */
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;

    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    LOGI("JNI_OnLoad: dumper JNI layer initialized (fail-closed direct fallback mode)");
    return JNI_VERSION_1_6;
}

/**
 * Fork 子进程 Hprof Dump 入口（fail-closed）。
 *
 * 不使用私有 ART 符号挂起 VM 的前提下，多线程进程 fork 后调用 Debug.dumpHprofData()
 * 会必然死锁。此处明确拒绝 fork 并返回 FORK_ERROR，由调用方安全降级为直接 dump。
 *
 * @param env JNIEnv
 * @param thiz this 对象
 * @param output_path hprof 文件输出路径
 * @return 恒返回 FORK_ERROR (-1)，触发直接 dump 回退
 */
JNIEXPORT jint JNICALL
Java_com_apm_memory_oom_HprofDumper_nativeForkAndDump(
    JNIEnv *env, jobject thiz, jstring output_path) {
    (void)env;
    (void)thiz;
    (void)output_path;

    LOGW("nativeForkAndDump: fork-based hprof dump is disabled because safe ART VM suspension "
         "requires private symbols; failing closed to direct Debug.dumpHprofData fallback");
    return FORK_ERROR;
}

/**
 * 非阻塞 waitpid 包装方法。
 * 调用 waitpid(pid, &status, WNOHANG) 检查子进程状态。
 *
 * @param env JNIEnv
 * @param thiz this 对象
 * @param pid 子进程 PID
 * @return 0 表示子进程仍在运行，非 0 表示子进程已退出
 */
JNIEXPORT jint JNICALL
Java_com_apm_memory_oom_HprofDumper_waitPidNonBlocking(
    JNIEnv *env, jobject thiz, jint pid) {

    int status = 0;
    /* WNOHANG：如果没有子进程退出则立即返回 0 */
    pid_t result = waitpid((pid_t)pid, &status, WNOHANG);

    if (result == (pid_t)WAIT_PID_RUNNING) {
        /* 子进程仍在运行 */
        return WAIT_PID_RUNNING;
    } else if (result == (pid_t)FORK_ERROR) {
        /* waitpid 调用失败，通常表示子进程已不存在 */
        LOGW("waitPidNonBlocking: waitpid failed for pid=%d, errno=%d", pid, errno);
        return FORK_ERROR;
    } else if (WIFEXITED(status)) {
        /* 子进程已退出，result 为子进程 PID */
        int exit_status = WEXITSTATUS(status);
        if (exit_status != 0) {
            LOGW("waitPidNonBlocking: child %d exited with failure status %d", pid, exit_status);
            return FORK_ERROR;
        }
        LOGI("waitPidNonBlocking: child %d exited with status %d", pid, exit_status);
        return (jint)result;
    } else {
        LOGW("waitPidNonBlocking: child %d ended without normal exit", pid);
        return FORK_ERROR;
    }
}

/**
 * 杀死并回收 fork 子进程。
 * 等待超时或会话关闭时调用：SIGKILL 不可被捕获，子进程此后不能再写 hprof；
 * 随后阻塞 waitpid 回收，避免僵尸进程继续占用 COW 内存。
 *
 * @param env JNIEnv
 * @param thiz this 对象
 * @param pid 子进程 PID
 */
JNIEXPORT void JNICALL
Java_com_apm_memory_oom_HprofDumper_killAndReapChild(
    JNIEnv *env, jobject thiz, jint pid) {
    (void)env;
    (void)thiz;

    if (pid <= 0) {
        return;
    }
    if (kill((pid_t)pid, SIGKILL) != 0 && errno != ESRCH) {
        LOGW("killAndReapChild: kill pid=%d failed, errno=%d", pid, errno);
    }
    int status = 0;
    pid_t result;
    /* 阻塞回收；被信号中断时重试，子进程已不存在（ECHILD）时视为完成。 */
    do {
        result = waitpid((pid_t)pid, &status, 0);
    } while (result == (pid_t)-1 && errno == EINTR);
    if (result == (pid_t)-1 && errno != ECHILD) {
        LOGW("killAndReapChild: waitpid pid=%d failed, errno=%d", pid, errno);
    }
}
