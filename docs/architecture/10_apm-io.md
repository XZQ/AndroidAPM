# apm-io 模块

> 同步日期：2026-12-27｜模块名：`io`

## 目的与接入层次

### Java wrapper

`IoModule.wrapInputStream` / `wrapOutputStream` 返回代理流，自动把 read/write/close 交给 `NativeIoHook` 统计。也可手动调用 `onRead`, `onClose`, `onBufferCopy`, `onIoOperation`。

### Native PLT Hook

`enableNativePltHook=true` 时尝试加载 `libapm-io.so`。C 层运行时 `dlopen/dlsym` 解析 `libxhook.so`，按 xhook 的“调用方 ELF pathname”语义匹配 `.*\.so$` 的 PLT，并忽略 `libapm-io.so`/`libxhook.so` 自身，然后 hook open/openat/read/write/close；可选 `libxhook.so` 未打包时 JNI 抛出 `UnsatisfiedLinkError`，由 `NativeIoHookInstaller` 按预期静默降级至宿主显式 Java wrapper（仅在 `libxhook.so` 存在但 Hook 注册/刷新失败时抛 `IllegalStateException` 计入 `io_native_install` 内部错误）。C 回调使用 thread-local depth 防止 APM 自身 IO 递归；patched/recording 使用 C11 atomic 分离，stop 后 PLT 即使仍存在也只调用原函数，再次 start 不重复注册。Native pthread 仅在未附加时 attach JVM，并通过 pthread TLS destructor detach；非 ASCII、控制字符和字面 `%` 路径字节使用无歧义 `%HH` 编码，截断时追加完整输入的稳定哈希后缀，JNI 构造失败会清除监控异常。read/write 回调只上报有会话跟踪的文件 IO：无会话的 fd（hook 安装前已打开、socket/eventfd/管道、stdin/stdout/stderr）不属于文件 IO，直接跳过，不再以 `unknown` 计入吞吐，避免非文件 IO 污染文件吞吐统计并减少无意义 JNI 跨越；generation 校验仍防 fd 复用串线。**刻意不做每 syscall 的原生侧阈值门控**：默认 `enableThroughputStats=true` 时每次 read/write 都需上报计数，原生门控仅在关闭吞吐（非默认）时受益，且需把阈值/开关下沉 native、改 JNI 契约并真机验证，风险大于收益，故保留现状。

Native target 设置 16 KiB page-size linker alignment；JNI 静态方法绑定有 contract test。Kotlin companion 回调 `onNativeIoEvent` 在字节码中是 `private static`，因此 `consumer-rules.pro` 的 keep 规则不限定 `public`；若限定 `public`，R8 会在压缩宿主中移除该唯一 JNI 入口，`JNI_OnLoad` 失败后 native hook 静默降级为 Java 代理。该契约由 `NativeIoHookJniContractTest`/`NativeCrashMonitorJniContractTest` 锁定（反射读取回调可见性并与 `consumer-rules.pro` 的成员限定比对），样例应用 release 构建开启 R8 作为构建期 dogfood；实测旧规则下压缩 APK 的 dex 中确实不存在 `onNativeIoEvent`，修正后保留。

## 检测

- main-thread/slow IO
- small buffer 与 duplicate read
- read/write throughput 聚合
- FD 数量与 `/proc/self/fd` 路径
- Closeable PhantomReference 泄漏
- buffer-copy chain 与可选 zero-copy opportunity

事件：`io_issue`, `io_small_buffer`, `io_duplicate_read`, `io_main_thread`, `io_closeable_leak`, `io_fd_leak`, `io_zero_copy_opportunity`, `io_throughput`。吞吐指标是累计快照，每达到 `throughputWindow` 个操作输出一次。显式 wrapper 在执行底层流调用时设置 ThreadLocal 深度，Native 同步回调不重复统计；wrapper 自己使用 `System.nanoTime` 测量 read/write/flush/close 的真实调用边界，因此文件流不双报、内存/自定义流也不会漏掉慢操作；`IoConfig.largeBufferSize` 在手动回调、Java wrapper 与 Native PLT 读写路径一致生效；`io_issue` 统一使用规范键 `operation`（`IoModule.onIoOperation` 同步保留弃用别名 `opType` 至 0.3.0）。Native 只把实际计时的 read/write 作为 latency，不把 open→close 会话寿命伪装成 close 耗时。`wrapInputStream` 的重复读按流打开次数计数而非按每次 `read()` 分块调用计数；duplicate-read 与 small-buffer 对每个路径只输出一次。

## 默认配置

| 配置 | 默认 |
|---|---:|
| monitor | 开 |
| main-thread/single IO | 50ms / 500ms |
| large buffer | 512 KiB |
| small buffer | 4096 bytes |
| duplicate read | 5 |
| Closeable/FD detection | 开 |
| FD threshold | 500 |
| throughput | 开，window 100 |
| Native PLT hook | 开（可降级） |
| zero-copy detection | 关 |

## 线程与资源

FD monitor 和 ReferenceQueue monitor 是 daemon/background 线程；throughput 通过操作数窗口限制事件频率。duplicate-read/small-buffer/throughput 最多保留 256 个路径，超限吞吐合并到 `<other>`；zero-copy 最多保留 256 条 copy chain，避免高基数路径造成 SDK 内存增长。duplicate-read 路径表饱和后新路径直接放弃、不再竞争全局锁（已存在路径仍无锁递增），避免高基数路径串行化包装读。Native fd session table 由 mutex 与 generation 保护：read/write/close 先做无锁 `in_use`/`generation` 预检查，只有通过后才加锁；fd 复用（generation 不匹配）或 fstat 失败时清除陈旧会话，每次 generation 只做一次 fstat，避免并发读写数据竞争和 close 后 fd 复用串线。会话只保留路径/打开时间/generation，不再累加无人读取的读写字节。xhook 支持时保存 `xhook_unregister` 并在注册失败、ignore 失败或刷新失败时回滚已注册 hook，避免半安装状态残留 PLT 改写。Java 会话表（有界 FIFO `activeSessionIds` 与 `openFdPaths`）上限 4096：未启用 Closeable 泄漏检测时 GC 清理线程不运行，超限按 O(1) 队头逐出最旧会话并同步释放对应的 `openFdPaths`/Closeable 引用，不再分配只写不读的 `IoSession` 对象；`onClose` 对未注册手动流为安全 no-op（保留 `totalBytes` 参数仅作二进制兼容）。`IoSession` 类型已标记 deprecated（计划 0.3.0 移除），运行时路径不依赖它。`countOpenFds` 扫描 `/proc/self/fd` 失败时记为 `io_fd_count` internal error，不再静默返回 0。主线程回调快速构造事件，core 负责异步落盘。

Java wrapper 在底层 read/write/close 已完成后执行的全部监控 bookkeeping 都有异常隔离；业务看到的结果和异常只来自原始流。

## 边界

- Java wrapper 只覆盖实际包装的流，不会替换任意 JDK/Android 流实例。
- ThreadLocal 去重只关联同线程同步 syscall；若自定义流把底层 syscall 转交给另一线程，宿主应只启用 wrapper 或 Native 路径之一，避免跨线程双计。
- Native path 需要 ABI 库和可解析的 xhook，不是独立完整 hook engine；失败时只保留宿主已显式安装的 wrapper，不会自动代理任意流。
- FD 扫描与 PhantomReference 是启发式，可能受 GC 时机/OEM `/proc` 权限影响。
- 零拷贝事件是优化建议，不证明业务可以无条件改用 `transferTo/sendfile`。

## 测试

Config、module 未启动直通、NativeIoHookInstaller 降级和 JNI contract 有测试；NativeIoHook 行为测试覆盖 wrapper 字节/操作计数、EOF 与 flush/close 不计数、Native read/write/open/close/零字节归属、路径维度统计与 256 上限加 `<other>` 溢出桶、防御性快照、destroy 清理与零拷贝链条饱和。真实 PLT hook、ABI、16 KiB page 与文件系统行为需真机测试。

## 时间语义

Java wrapper 与 Native IO session 的操作 duration 通过 `ApmClock` 单调时间计算；文件元数据和 collector timestamp 仍使用各自的 epoch 语义。
