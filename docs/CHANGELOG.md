# 变更历史

> 精简索引：只保留每个时间点的结论与影响，逐项证据、命令输出和真机原始数据在链接文档中。README 只描述当前事实；实际状态以源码与 `python tools/verify_ci.py` 为准。

## 2026-12-31

- **第六轮全仓审查：确定性清理与基线同步（公开 ABI 零变化）**。承接 2026-12-30 提交 `8b95c74` 的第三方审查修复（133 suites / 1047 tests），本轮通读当前树后落地高确信修复并同步文档基线：
  - **冗余**：移除 `ApmSlowMethodPlugin.kt` 因改用 `instrumentationContext.apiVersion` 而遗留的未使用 `Opcodes` 导入；移除 `MainActivity` 零引用的 `NANOS_PER_MILLISECOND` 常量。
  - **低效**：`ApmConfig.snapshotForRuntime()` 去掉 `mapValues` 之后的冗余 `.toMap()` 二次拷贝（`mapValues` 已返回新的 Map）。
  - **一致性**：`HprofDumper` 四处 KDoc（类说明、`dumpInternal`、`waitForChild`、`nativeForkAndDump`）改为描述 native 层恒返回 `FORK_ERROR` 的 fail-closed 事实，不再把「子进程 PID / 超时杀进程」写成生产主路径；`AGENTS.md`、`README.md`、`Android_APM_项目文档.md`、`PROJECT_HANDOFF.md` 的测试基线由 1039/949 更新为实测 1047/957，同步日期与基线日期对齐当前树。
- **验证**：`python tools/verify_ci.py` PASSED（133 suites / 1047 tests、0 failures/errors、24 ABI 基线、四组依赖指纹、25 坐标发布候选与独立 consumer、40 Markdown / 165 links）；另执行 `git diff --check` 与 `:apm-memory:compileDebugKotlin` 复核门禁运行期间的注释改动。`HISTORICAL_VERIFICATION.md` 的 2026-12-27 记录保留当时的 1039 实测值，不追溯改写。

## 2026-12-27

- **第五轮全仓审查：跨 27 个构建单元、Native C/JNI、Python 门禁与 40 份文档的系统性缺陷与一致性修复（公开 ABI 零变化）**。并行通读全仓后落地高确信修复，涉公开契约/架构取舍的项单独留作审查清单：
  - **core 运行时与多进程/诊断/隐私**：`SdkHealthReport` 新增 `internal fun withDiagnosticDeltas` 保留类体字段 `outboxQueueSize`（此前 Kotlin `copy()` 会将其清空为 `null`）；多进程非上传子进程改用轻量 `IpcForwardOnlyEventStore` + `IpcForwardOnlyApmUploader`，不再打开共享 SQLite 或启动持久上传器；`ProcessEventCoordinator` 以进程级 `PROCESS_BUDGET_LOCK` 序列化 `FileChannel.lock()`（消除并发同步/异步 IPC 写入的 `OverlappingFileLockException`）、上传进程不再创建写线程、补全停止/撤回态落丢归因、撤回跳过最终刷盘并消除 `emitLazy` 二次快照；`Apm.stop`/`revokeCollectionConsentInternal` 把 `modules.clear()` 移入首把 `initLock` 且重叠撤回时显式关闭退场协调器；`PersistentUploadWorker` 拆分单事件 `ApmUploader` 局部失败处理（已成功项 ACK、仅失败项 `failClaim`、未尝试项 `releaseClaims` 保全 `retryCount`）；`ApmDispatcher` 补齐 `StorageType.FILE` 关键事件非阻塞转发、清空 worker 闲置暂存缓冲、`enqueue` 淘汰前复试、`shutdown` 先停聚合执行器；`UploaderFactory` 透传 `uploadBatchSize`、`ApmConfig` 拒绝 SQLite + `RetryingApmUploader` 组合、`ApmInitProvider` 显式按 `GET_META_DATA` 查询元数据、`ProcessUtils` 判空 `getProcessName()`；`DefaultSanitizationRules`/`DiagnosticSanitizer` 补齐 `?session=`、引号多词凭据与 URL 编码凭据脱敏并给 `PiiSanitizer.sanitizeFrozen` 与 `DynamicEventPolicy(NOOP)` 加零分配快路径；`DiagnosticRecorder`/`ApmDiagnostics`/`DiagnosticArchiveExporter`/`DiagnosticFileStore`/`HostIntegrationRegistry` 修复关闭/清理竞态、活跃进程目录优先与错误隔离、ZIP 流式写盘与单次编码、以及读写锁会话边界；`EventAggregator` 过期桶先 flush 再入新样本并移除死常量，`RateLimiter` 钳制窗口 `>=1ms`，`SampleController` 改四舍五入，`SdkSelfMonitor` 消除重复模块隔离计数器。
  - **数据面（model/storage/uploader/remote-config/otel）**：`HttpApmUploader` 禁止自动重定向并在批入口清空上次 `Retry-After`；`RetryingApmUploader` 修正单事件委派局部失败、零间隔改阻塞 `take()` 消除 CPU 空转、关机等待 `retryScheduler` 终止并完善 `isUploadWorkerStopped()`；`SignedRemoteConfigProvider` 坏缓存清 ETag、仅有效文档发条件请求、304 缺 `Date` 时保留受信时钟锚点与原 ETag；`HttpRemoteConfigTransport` 校验 ETag 字符/长度并把 `transfer-encoding` 纳入保留头；`ApmResourceContext`/`RemoteConfigRequest` 的 `toString()` 隐藏 `installationId`；`SQLiteEventStore.trimIfNeeded` 核对删除数与优先级汇总、`FileEventStore` 实现单锁批量 `appendBatch`、`ApmEventCodec` 严格读取 presence 字节、`OtelEventBridge.toLogData` 对非有限浮点降级为字符串。
  - **Native/Crash/ANR/Memory/IO**：`apm_io_jni.c` 用显式注册/刷新标记准确回滚 xhook、在非记录路径仍清理复用/关闭的过期 fd 会话、`generation==0` 跳过 `get_time_ns()`、为安装/卸载加互斥锁与引用计数；`NativeIoHook` 同步管理监控线程生命周期并守护未初始化调用；`apm_crash_jni.c` 初始化并清洗 `thread_name`、检查 `NewStringUTF` 返回/异常、同步信号直链原有 handler 而不先卸载自身并正确解除信号屏蔽后转发；`CrashModule`/`ExitReasonCollector`/`NativeCrashMonitor` 增补启动态守卫、取消准入不推高历史退出水位、目录读取失败告警；`AnrModule` 补全 watchdog 睡眠后轮询与实测阻塞时长、传递真实 `BLOCKED` 状态分类并清理死代码；`MemoryModule`/`ViewModelLeakDetector`/`OomMonitor`/`HprofDumper` 修复主线程注册 `ProcessLifecycleOwner`、`sampleRate=0` 边界、会话期重建 scheduler、父类字段扫描、单一 `AtomicLong` 冷却、目录创建与未接收入队才删临时文件。
  - **其余监控模块**：`WebviewModule` 用 `WeakReference` 打破 `WeakHashMap` 强引用泄漏并修补部分安装回滚与跨线程重装竞态；`QueryPlanAnalyzer`/`ApmSQLiteDatabase`/`SqliteModule` 修正 `AUTOMATIC INDEX` 与表名正则、移除硬编码 500 截断与游标回调引用；`NetworkModule`/`ApmEventListener`/`ApmNetworkInterceptor` 隔离回调异常、按重定向跳复位指标并短路未启动态；`BatteryModule` 同步告警时间窗与电量检查、`ApmSpan`/`ApmTrace` 加锁与隔离 fatal 错误、`IpcModule` 防负耗时与非正聚合窗口、`SlowMethodModule`/`ApmSlowMethodTracer`/`StackSamplingProfiler` 修复打印器恢复竞态/抓栈序号检查/可重入与热路径分配、`RenderModule` 弱引用防 Activity 泄漏、`FpsMonitor`/`FpsModule` 统一 `System.nanoTime()` 单调时钟与跨线程安全停止、`LaunchModule` 幂等启动/配置变更过滤/有界 Provider 映射、`GcMonitorModule`/`ThreadMonitorModule` 补齐会话并发守卫与单次抓栈。
  - **构建、插件、工具链与文档**：`consumer-rules.pro` 增补 `ApmConfigProvider` keep 规则；`com.apm.release-publish` 忽略空白 `SIGNING_KEY`；`smoke-tests/maven-consumer` 改从 `-PapmVersion`/`libs.versions.toml` 读版本并限定候选仓；`apm-benchmark/build.gradle.kts` 相对路径改用 `rootProject.file`；`apm-plugin` 禁用态短路、通过 `MethodNode` 保证 `visitTryCatchBlock` 先于标签发出且不再跳过非合成 Kotlin `internal` 方法；`verify_ci.py`/`verify_release_candidate.py`/`verify_collector_e2e.py` 使用绝对 wrapper 路径并加强非 bundle AAR 非空检查与版本传递；`run_device_soak.py`/`verify_device_soak.py`/`verify_benchmark_budgets.py` 修复单样本段、零分配预算与原始样本对账；`docs/verify_docs.py` 去重文件、剔除代码块内伪链接并拒绝越界路径；同步修正 16 份文档的过时事实与基线计数。
  - **12 项待审最佳实操收口**：① `apm_dumper_jni.c` 不再在不暂停 ART VM 的情况下直接 `fork()`，改为 fail-closed 返回 `FORK_ERROR` 让 `HprofDumper` 安全回退直接 `Debug.dumpHprofData`，`MemoryConfig.enableForkHprofDump` 标记 `@Deprecated`（0.3.0 移除）；② `ApmEvent.equals`/`hashCode` 纳入 V3 `occurrence` 快照；③ `EventDbHelper` 升级至 schema v5，移除 `claimPending` 无法利用的冗余索引 `idx_lease_expiry_priority_ts` 并保留全部历史行；④ `apm-sample-app` 将 `SampleApplication`/`MainActivity` 排除出 `com.apm.slow-method`（新增独立插桩载体 `SampleSlowMethodWorkload` 保留交互式 ASM dogfood）并在 `MainActivity` 恢复中断的对照组状态防崩溃；⑤ `ApmEventListener.factory` 默认继承 `NetworkModule` 的 `slowThresholdMs`、跨请求复用单实例、尊重 listener 显式阈值且 `ListenerSummaryOwners` 单模块路径零 `HashSet` 分配；⑥ `BatteryModule` 的 `activeWakeLocks`/`activeGpsSessions` 设 256 上限并改为每会话边沿告警一次；⑦ `NativeIoHook` 改为按打开流计次重复读、`largeBufferSize` 在 wrapper/Native 读写一致生效、以 O(1) 有界 `ArrayDeque` 替换只写不读 `activeSessions`，`IoModule.onIoOperation` 同步发射规范键 `operation` 与弃用别名 `opType`（0.3.0 移除）；⑧ `OtelEventBridge.toLogData` 补齐 `collectorEndpoint` 与 `context.*` 全局上下文属性；⑨ `ResourceWaterfall` 忽略大小写解析 `Content-Length`、在 `slow_resource`/`resource_waterfall` 实际发射 `httpStatus`/`sizeBytes`/`totalSizeBytes` 并移除无用 `WaterfallResult` 分配；⑩ `LaunchModule` 未调用 `onAppOnCreateEnd` 时省略拆分阶段避免重复计数、瓶颈归因扣除 `content_provider` 避免重叠掩盖；⑪ `EventAggregator` 单趟拆分字段并在已冻结 dispatcher 路径走 `processFrozen`，`DynamicEventPolicy` 改用两级 `ConcurrentHashMap` 消除每事件键拼接分配；⑫ `ApmClassTransformer` 补充内部类 `$` 排除边界并标记 `transformJar`/`transformDirectory` `@Deprecated`（0.3.0 移除）、`RenderModule` 上报 `RenderStats.timestamp`、`com.apm.release-publish` 统一默认候选仓路径、`apm-plugin`/`build-logic`/`apm-benchmark` Gradle 脚本去重与 `FAIL_ON_PROJECT_REPOS`、`verify_ci.py` 合并根/插件 Gradle 门禁并使用任务级 `--rerun`（全量门禁由 5m47s 降至 3m30s）、`verify_device_soak.py` 在 schema v3 强制要求原始 `pss_kb`/`disk_bytes`/`thermal_status`、`docs/verify_docs.py` 新增全仓 `#anchor` 标题锚点校验。
  - **测试**：累计新增 16 项 JUnit 回归（`SdkSelfMonitorTest`、`PiiSanitizerTest`、`DiagnosticSanitizerTest`、`ExitReasonCollectorTest`、`PersistentUploadWorkerTest`、`ApmSlowMethodPluginTest`、`HprofDumperLifecycleTest`、`ApmEventTest`、`EventDbMigrationTest`、`NetworkModuleBehaviorTest`、`BatteryModuleTest`、`NativeIoHookTest`、`OtelEventBridgeTest`、`ResourceWaterfallTest`、`LaunchLifecycleTest` ×2）与 2 项 Python 回归（`test_verify_device_soak.py` ×2）。
- **验证**：见 [历史验证记录](HISTORICAL_VERIFICATION.md) 的 2026-12-27 条目。

## 2026-12-24

- **第四轮全仓审查：修复 2026-12-20 轮的遗留问题与独立复查发现（公开 ABI 零变化）**。先完整复核上一轮未提交改动并重跑全部门禁，再按本轮通读结论逐项修复：
  - **隐私回退修复**：`DefaultSanitizationRules` 的 URL token 规则补回复合密钥参数名（`secret_key`/`private_key`/`access_key`/`appkey`/`sign_key`/`encryption_key`/`client_key`，含可选分隔符），`PiiSanitizer` 的字段名后缀集合同步补齐这些复合密钥名。上一轮移除裸 `key=` 修掉了 `monkey=`/`donkey=`/`hotkey=` 误伤，但同时让上述真实密钥不再脱敏；本轮在不恢复裸 `key=` 的前提下补齐。
  - **OTel 数值边界**：`OtelMetricExporter` 只为有限数值生成 Gauge（此前宿主 `Double.NaN`/`Infinity`、`"NaN"`/`"Infinity"`/`1e400` 字面量与溢出的大 `BigInteger`/`BigDecimal` 会产出非法数据点）；`OtelSpanExporter` 把非有限 `Float`/`Double` attribute 降级为其字面字符串，既不静默丢字段也不直传非法数值。
  - **core**：`PersistentUploadWorker` 的空闲轮询与退避等待收到非 shutdown 中断时清除标记并继续（此前直接 `running = false`，永久停止本进程唯一的持久 drain 线程并让 claim 滞留到 lease expiry），与 `RetryingApmUploader` 的 drain 循环策略对齐；`StackFingerprinter` 的指纹缓存改为访问序 `LinkedHashMap`，`trimToCapacity` 因此淘汰真正最久未访问的条目（此前命中已有键不改变插入序，刚刷新过的指纹会先被逐出）；构造函数修正独立成行的逗号。
  - **native**：`apm_crash_jni.c` 的 `capture_backtrace` KDoc 声称使用 `<unwind.h>` 的 `_Unwind_Backtrace`、函数内注释声称使用 `dladdr`，两者均不存在（函数只写固定占位文本），已改写为描述真实行为并删除死 `offset` 累加；信号处理栈上的 `MAX_BACKTRACE_STR_LEN` 由 4096 降为 128，与占位文本实际长度匹配。
  - **文档**：补上 `CHANGELOG` 2026-12-20 条目指向但缺失的 `HISTORICAL_VERIFICATION.md` 记录；`AGENTS.md`/`README.md`/`Android_APM_项目文档.md` 的已验证基线测试数由 1016/928 更正为实测的 1023/935；本轮改动过的架构文档与 `API_COMPATIBILITY.md` 的「同步日期」统一为 2026-12-24；`.gitignore` 补 `/.screenshots/`。
  - **测试**：新增复合密钥参数/字段名脱敏回归（同时钉住裸 `key`/`monkey`/`hotkey` 不脱敏）、OTel 非有限数值 metric/span 回归、`StackFingerprinter` 访问序淘汰回归。
- **验证**：见 [历史验证记录](HISTORICAL_VERIFICATION.md) 的 2026-12-24 条目。

## 2026-12-20

- **第三轮全仓审查：正确性/一致性/低效/冗余修复（公开 ABI 零变化）**。按 13 个范围逐文件通读全部主源码、测试、C/JNI、构建脚本、Python 工具与文档后修复：
  - **core**：`UploaderFactory` 的 endpoint scheme 路由改为不区分大小写，与 strict 校验一致（此前 `HTTPS://host` 能通过 strict 校验却被路由到丢弃上传器）；`ProcessEventCoordinator` 改为启动时探测一次 `android.util.Base64` 是否可用，而不是每次解码失败就回退 `java.util.Base64`——此前设备上的损坏 IPC 行也会触发回退，在 minSdk 24/25 上变成 `NoClassDefFoundError` 并终止扫描调度；`DiagnosticRecorder.flush` 不再让 `InterruptedException` 逃逸（此前被中断的关闭线程会中止 shutdown 并让 writer 继续循环）；`freezeEventField` 对宿主 `StringBuilder/StringBuffer` 改为单次 `toString()` 快照，并发修改导致复制失败时降级为 `[unsupported]`，不再把 `StringIndexOutOfBoundsException` 抛进宿主 emit；`DiagnosticSanitizer` 补齐 JSON 引号形式的 `Authorization/Cookie/Set-Cookie` 整值脱敏；`GrayReleaseController`/`isInSample` 对 NaN `sample_rate` 按默认全量处理（此前对所有用户静默关闭功能）；`StackFingerprinter` KDoc 改为描述真实生产用途（只服务 ALERT 聚合，crash/ANR 绕过）。
  - **uploader/storage/model**：`RetryingApmUploader` 运行期间收到非 shutdown 来源的中断不再终止唯一 drain 线程（此前 `upload()` 持续返回成功却无人发送）；`HttpApmUploader` 构造期校验正数超时；`StoragePriorityMapper` 不再每次调用克隆 `ApmPriority.values()`；移除 `ProtobufWriter.flush()` 及 5 处对 `ByteArrayOutputStream` 的空操作；`pruneExpiredWithResult` 单次读时钟。
  - **监控模块**：FPS Choreographer 回退只把确实错过 VSync 周期间隔计为 jank（此前 60Hz 每一帧都被 16 ms 阈值误判，`jankCount≈frameCount`）；`NetworkModule.onRequestComplete` 对负耗时/负长度按 0 计，拦截器对 `contentLength()=-1` 记 0 并把读取失败记入 internal error，`contentLength()` 每次响应只读一次；`ApmSpan.setAttribute` 在 `maxAttributes<=0` 时忽略属性而不是 `NoSuchElementException`；`ThreadMonitorModule.blockedStreaks` 改为 `ConcurrentHashMap`（此前停止线程 `clear()` 与采样线程写入无同步）；`CpuJiffiesSampler` 对格式不合法的 `/proc/self/stat` 返回 null 跳过窗口（此前以 0 为基线，下一次采样把进程生命期 jiffies 当作区间增量而误报高 CPU）；`SlowMethodModule` 关闭 `includeStackTrace` 时不再让主线程白等 20 ms 预算；`MemoryModule` 的 `onTrimMemory/onLowMemory` 触发的采样改在采样线程执行（PSS 采集 5~20 ms，此前同步跑在主线程）；`AnrModule` 在 SIGQUIT 确认失败时撤销占位标记（此前在下一个 tick 前若主线程真的阻塞，Watchdog 会判为“已上报”而永不告警）；`NativeCrashMonitor` 兼容小写 `backtrace:` 并跳过 `*.pb`；`ExitReasonCollector` 补 `PACKAGE_STATE_CHANGE/PACKAGE_UPDATED`；`LaunchModule` 的冷启动超时门控对 `enableColdStart=false` 同样生效（与 `LaunchConfig`/文档契约一致），`phaseFirstFrameMs` 钳制为非负；`HprofStripProcessor` 失败记入 `hprof_strip_failed` internal error；`IpcModule.traceBinderCall` 的 finally 遥测隔离异常。
  - **plugin/native/构建**：`ApmClassTransformer` 的插桩失败告警计数在每次 jar/目录转换入口重置（此前守护进程内跨构建累积，21 次后静默）；`apm_crash_jni.c` 移除未用 include/宏，`jclass`→`jobject` 并修正注释，CMake 去掉未使用的 `dl`；`apm_io_jni.c` 移除只写不读的 `open_time_ns`，修正头注释（xhook 是运行时 dlopen）；示例应用 androidx.test 版本进入 version catalog；移除 `themes.xml` 过期的 `tools:targetApi` 与 benchmark 的空 `buildTypes` 块；`build-logic` 注释补上 `com.apm.release-publish`。
  - **测试**：`FileEventStoreTest` 重写为真正覆盖 `FileEventStore` 的环形缓冲/落盘/重载/清空（此前从未构造该类）；`ApmDispatcherTest` 关机测试改为断言 `DISPATCHER_SHUTDOWN` 丢弃并去掉 100 ms 固定 sleep；慢方法线程隔离测试真正 `start()` 泄漏线程；FrameMetrics 淘汰分支测试不再先 snapshot；`AnrDetectionSessionTest` 把工作线程断言带回测试线程；ApmSpan 属性上限/setError/timeout 测试补齐有效断言；`HostIntegrationRegistryTest` 用 try/finally 释放线程池并把挂死保护放宽到 30 秒；`DiagnosticFileStoreTest` 不再硬编码 SDK 版本；`RetryPolicyTest` 修正与断言相悖的 KDoc 算术；新增 endpoint 大小写、IPC 坏行隔离、FPS 回退、JSON 引号脱敏、零属性上限、stat 行格式等回归；移除 9 个文件的未使用 import、若干空断言与未用测试夹具。
  - **文档**：README 的 `traceHttpUrlConnection` 示例参数顺序、占位 endpoint 说明；`API_COMPATIBILITY.md` 不再把 internal 的 `checkAt/fingerprintOf` 写成宿主可用；架构文档对齐 sqlite 去重范围、thread-monitor 的 onStop 行为与堆栈范围、Hprof 回退条件与回调线程、network_phase 的 500 字符上限与 slow 门控、负值防御、slow-method 的 `$` 名称跳过与关闭堆栈时的等待语义、init 顺序、schema DDL 与 deprecated `PendingEventStore` API、uploader 线程名/构造期校验/中断处理、协议 64 KiB 下限、remote-config feature 键、trace 非正属性上限、battery 非法 stat 行、crash tombstone 兼容与退出原因、ANR 占位撤销、otel codec v4；`CLAUDE.md` 读取顺序补齐协议文档、服务端清单与 targetSdk；RELEASE_PROCESS 段落归位；HANDOFF/CHANGELOG 死引用改指向历史验证记录；架构图 build-logic 节点文案更新。
- **验证**：见 [历史验证记录](HISTORICAL_VERIFICATION.md) 的 2026-12-20 条目。

## 2026-12-19

- **第二轮全仓审查：正确性/一致性/低效/冗余修复（公开 ABI 零变化）**。逐文件通读全部 25 个模块主源码、4 个 C/JNI 文件、构建脚本、Python 门禁与架构文档后修复：
  - **R8/混淆**：`consumer-rules.pro` 对 `NativeIoHook.onNativeIoEvent` 的 keep 规则原写为 `public static`，而 Kotlin `@JvmStatic private` companion 回调在字节码中是 `private static`，规则不命中；R8 会在压缩宿主中移除该唯一 JNI 入口，`JNI_OnLoad` 失败后 native IO hook 静默降级为 Java 代理。规则改为不限定可见性。
  - **损坏/误用即失败**：`ProcessModuleFilter.filterModulesForProcess` 的 `@Deprecated(replaceWith)` 引用了作用域内不存在的 `moduleName` 且参数顺序错误，IDE 一键替换会产出不可编译代码；改为 `allModules.filter { shouldRunInCurrentProcess(it, processName, strategy, customMapping) }`。`RetryingApmUploader` 构造时快速失败校验 `batchSize >= 1`、`flushIntervalMs >= 0`：负 poll 超时此前会让唯一 worker 以 `IllegalArgumentException` 静默死亡，整条内存队列停止上传。
  - **锁与归因**：`StackSamplingProfiler.stopSampling` 把 `onSamplingComplete` 回调移到监视器之外，回调内经 `Apm.emit` 执行的宿主业务上下文代码不再可能阻塞主线程 `Finished` 路径的 `startSampling()`；`ProcessEventCoordinator.writeEventSyncWithResult` 在同意撤回后按 `CONSENT_REVOKED` 归因（与异步 `writeEvent` 同一口径），仅模块未启动时才回落到 `IPC_HANDOFF_FAILURE`；`IoModule.nativeIoHook` 加 `@Volatile`，`onStop` 清空对宿主线程可见。
  - **重复契约收敛**：strict init 的 `hasStrictOccurrenceIdentity()` 改为直接复用 `ProtobufSerializer.validateOccurrence`（两者规则逐条等价，此前靠手工同步）；native frame 上限收敛为 apm-model 单一 `MAX_OCCURRENCE_NATIVE_FRAMES`（codec 与 wire 校验共用）；`DiagnosticArchiveExporter` manifest 的 SDK 版本改为引用 `ApmWireProtocol.SDK_VERSION`；`tools/verify_release_candidate.py` 新增 `verify_source_version_consistency`，构建与 `--verify-only` 都先核对根 `build.gradle.kts`、`apm-plugin/build.gradle.kts` 与 wire 常量三处版本声明与候选版本一致（新增 4 个 Python 测试，release verifier 共 15 项）。
  - **冗余移除**：`LaunchModule.isStopped`（只自翻转、无任何读取效果）与 `activityStoppedTime`（只写不读）；`NativeCrashMonitor.FIELD_PROCESS_NAME`（未使用）；`OtelEventBridge.export` 中误导性的空 FILE 分支（FILE 事件本就只走统一 LogRecord 路径）；`HprofDumper` 每次调用的 `Regex` 编译改为预编译；`apm_io_jni.c` 头注释（close 已不计算会话耗时）与 `JNI_OnUnload` 漏重置的 `s_xhook_unregister`。
  - **约束遵守**：`ApmSpan.setError`/`timeout` 经 `setAttribute` 写入，不再绕过 `TraceConfig.maxAttributes`；`MemoryConfig` 9 个默认值常量补齐 KDoc（全仓扫描仅此一处缺失）。
  - **KDoc 与代码相悖（12 处）**：`TraceConfig.maxSpanDurationMs`（不会自动结束 Span，只在 `end` 时打标记）；`LaunchConfig.enableFirstFrameTracking`（Choreographer/Handler 近似，非 `OnFrameRenderedListener`，且依赖冷启动开启）；`AnrConfig.anrSevereThresholdMs`（上报 ERROR，不存在 SEVERE 级别）；`OtelConfig.exportMetrics`（仅 Gauge）；`BatteryConfig` 类与 `enableWakeLockHook`（SDK 不代理 PowerManager/SystemService，均为宿主回调）；`NetworkRequestStats.statusCode`（默认 0，-1 才是传输失败）与 `ApmEventListener.STATUS_CODE_UNKNOWN`；`NumericStats.fromSortedSamples`（内部排序）；`ApmBatchEnvelopeSerializer.eventContributionBytes`（`b2-`/`b3-`）；`EventDbHelper` 三条 ALTER 注释（schema v3 非 v2）；`NativeHeapStats`（Debug API 下 total* 为瞬时值而非累计量）。
  - **文档对齐代码**：`AGENTS.md` 与 `04_apm-crash.md` 的 tombstone 描述（每文件最多 4,000 字符、按 1,024 字符分块，`tombstone_crash` 走普通 `Apm.emit`，仅 JNI `native_crash` 走 `emitCriticalSync`，指纹为 `name:lastModified`）；`01_apm-core.md`/`02`/`09`/`10` 补充本轮行为说明。
- **验证**：见 [历史验证记录](HISTORICAL_VERIFICATION.md) 的 2026-12-19 条目。
- **待审项逐项处置（同日第二轮，公开 ABI 零变化）**：
  - **trace wire 字段**：`ApmSpan` 上报新增规范键 `durationMs`（与全仓 camelCase 约定一致），旧 `duration_ms` 按 append-only 规则作为同值别名保留并登记 0.3.0 移除；上报字段构造提取为可测的 `reportFields()`。`OtelSpanExporter` 派生的 trace/span ID 改为由稳定 `eventId` 的 SHA-256 派生（原来 traceId 由 module+timestamp 组合、spanId 混入 `System.nanoTime()`，同毫秒事件会合并、重复导出不稳定）。
  - **launch**：`enableFirstFrameTracking` 不再依赖 `enableColdStart`——首帧监听在进程首个 Activity 创建路径独立注册（冷启动超过 `launchTimeoutMs` 时仍不作为基线）；`onAppOnCreateStart()` 记录的边界终于被消费：宿主同时上报 start/end 时冷启动与首帧事件新增 `phaseAppOnCreateMs`（Application.onCreate 自身耗时），缺 start 边界则省略。新增 4 个生命周期回归。
  - **memory**：`OomMonitor` 的 Java Heap warn/critical 区间与 `native_heap_warn` 改为边沿触发（持续高于阈值只上报一次，回落重新武装；critical→warn 不补发 WARN），与系统低内存告警同一口径，不再与周期快照 `memory_alert` 叠加成逐周期重复告警；`memory_alert`/`oom_*`/`memory_leak`/`hprof_dump`/`native_heap_stats` 的 25+ 个内联字段名收敛为 `MemoryFields` 单一常量来源；`native_heap_stats` 新增瞬时值规范键 `nativeAllocatedBytes`/`nativeFreeBytes`，旧 `nativeTotalAllocBytes`/`nativeTotalFreeBytes` 作为同值别名登记 0.3.0 移除；移除 `MemorySampler` 中 minSdk 24 下不可达的两处 `SDK_INT >= M` 守卫。新增 3 个单元测试。
  - **thread monitor**：`blocked_thread` 的 `threadInfo` 改为按线程数均分 `maxStackTraceLength` 预算、边构建边截断（原来先拼接全部线程堆栈再截断，只剩第一个线程的堆栈）；格式化提取为纯函数 `formatBlockedThreads` 并新增 3 个回归。
  - **storage 遗留 API**：`PendingEventStore.readPending` / `markRetry` / `deletePending` 标记 `@Deprecated` 并登记 0.3.0 移除（它们只作为不支持租约的旧 store 的 `claimPending`/`acknowledgeClaim`/`failClaim` 默认实现兜底，运行时持久重放没有调用方）；接口默认实现、`SQLiteEventStore` 覆写与测试替身显式抑制弃用告警，公开 ABI 零变化。
  - **样例应用与 R8 覆盖**：ingest key 从静态 `httpHeaders` 移到每次请求的 `httpHeaderProvider`（`ApmConfig` 明确要求静态头不得放长期密钥）；release 构建开启 R8（`proguard-android-optimize.txt` + 样例 `proguard-rules.pro`）作为 SDK consumer 规则的构建期 dogfood，debug 构建保持不混淆供 device-soak 使用；新增 `consumer-rules.pro` 契约测试（反射比对 JNI 回调可见性与规则限定）。实测：旧 `public static` 规则下 R8 产出的 dex 中不存在 `onNativeIoEvent`，修正后保留；压缩后的 release APK（1.2 MB）已构建但未在真机运行。
  - **版本单一来源**：发布版本从根 `build.gradle.kts` 与 `apm-plugin/build.gradle.kts` 两处字面量收敛到 `gradle/libs.versions.toml` 的 `apm` 条目（四个 Gradle 根共享同一 catalog），两个构建脚本改为 `libs.versions.apm.get()`；发布门禁改为核对 catalog 条目与 `ApmWireProtocol.SDK_VERSION`，`--version` 默认值也取自 catalog。发布签名/仓库配置在根与 `apm-plugin` 两个独立 Gradle 根中仍有重复（约 50 行），本轮未引入跨 included build 的 convention plugin。
  - **依赖时效**（联网核对 Maven Central / Google Maven 元数据后升级）：lifecycle-process 2.8.7→2.11.1、fragment-ktx 1.8.5→1.9.2、appcompat 1.7.0→1.8.0（三者 AAR `minCompileSdk=34`，兼容 compileSdk 36）、robolectric 4.14.1→4.18.1、gson 2.13.2→2.15.0、tink-android 1.22.0→1.24.0、asm 9.5→9.11.1；四个构建根的依赖校验和重算为 `668/392/383/310`。未升级：okhttp 4.12.1（5.5.1 为大版本且本库仅 compileOnly，宿主普遍在 4.x）、benchmark 1.5.0 / test runner 1.7.0 / BCV 0.18.2（已是最新稳定版）、Kotlin/AGP/Gradle（工具链基线）。Robolectric 4.18 首次在本 sandbox 懒加载原生 SQLite 运行时会拷贝字体目录，`AnrSessionLifecycleTest` 中 SDK 持久上传 worker 作为首个调用方被 `Apm.stop()` 的 `shutdownNow()` 打断会打坏加载器（`ClosedByInterruptException` → `UnsatisfiedLinkError`），测试改为在测试线程预加载；`StackSamplingProfilerTest` 的竞态回归原靠固定 5 ms sleep 与 20 ms 预算争抢，改为门闩触发发布，消除 Windows 睡眠粒度下的偶发失败。
  - **文档仓库整理**：两份 DOCX 报告（约 1.5 MB 二进制，`python docs/generate_report.py` 的生成产物）不再入库——`git rm --cached` 并用 `.gitignore` 忽略 `docs/*.docx`，本地文件保留、按需重新生成；四份日期化历史评审文档（`APM_Review_2026-07-08`、`APM_Optimization_2026-07-08`、`AndroidAPM_第一性原理SDK评审_2026-07-21`、`REVIEW_2026_10_13`）移入 `docs/archive/`，项目文档、架构索引、CHANGELOG 与历史验证记录中的引用同步更新，文档链接门禁通过。
  - **注释清理**：移除 `ApmConfig`、`MemoryConfig`、`MemoryModule` 中遗留的项目计划 `Phase N` 标记（分节标签保留）；`LaunchModule` 的 Phase 1–6 是启动阶段语义，保留。
  - **发布配置去重**：POM 元数据、候选/外部仓库、`apmRequireSigning`/外部仓库 fail-closed 校验与可选 PGP 签名抽成 `build-logic` 的 `com.apm.release-publish` convention plugin；根 `subprojects` 与 `apm-plugin` included build（新增 `includeBuild("../build-logic")`）共用，两边各约 50 行的重复配置删除；POM `name` 改为按 `artifactId` 惰性派生（插件 marker 为 `<pluginId> Gradle plugin marker`）。`apm-plugin` 根因新 includeBuild 需要登记 `kotlin-dsl` 插件标记的校验和（392→412）。**okhttp 决策落档**：`compileOnly` 钉在最低支持线 4.12.1（Maven Central 最新 5.5.1），按最低线编译以同时兼容 4.x/5.x 宿主，见 `07_apm-network.md`。

## 2026-12-04

- **全仓审查：正确性/一致性/低效/冗余修复（公开 ABI 仅 4 处新增，零破坏）**。逐模块核对后修复：
  - **uploader/storage**：`HttpApmUploader` 传输异常时清空上次 `Retry-After` hint，避免复用已过期响应的延迟；`RetryingApmUploader` 把服务端 hint 一并钳制到 60 秒，shutdown 在没有在途传输时才中断 worker，忽略 interrupt 的同步 delegate 被放弃时输出带 `shutdownAbandoned` 计数的 warning，并在传输结束后清除残留 interrupt；`SQLiteEventStore` 所有 ID-IN 写语句按 500 个 ID 分片，不再随批量大小触碰 SQLite 绑定变量上限。
  - **core 生命周期**：`ApmUploader.isUploadWorkerStopped(): Boolean?` 作为 additive 取证能力替代对具体 uploader 的反射式判断，`HttpApmUploader.isShutdownComplete(): Boolean` 的已发布签名保持不变；`SdkSelfMonitor` 区分 dispatcher backlog 与 outbox 深度（`outboxQueueSize`，无持久 worker 时 `SdkHealthReport.outboxQueueSize` 为 `null`（内部哨兵 `-1`）且事件字段省略）；dispatcher 模块占用键达上限时回收零占用键、全部占用时落共享 `overflow` 桶；`startModule` 在 `onStart()` 抛出时调用 `onStop()` 释放已占用资源；`ProcessModuleFilter` 以包名精确判定主进程；`shutdown` 对 store close 做一次有界重试并记录 `dispatcher_store_close_unproven`；`ProcessEventCoordinator` 在未启动/已撤回时对 IPC hand-off 调用 `onDrop` 给出准确原因。
  - **诊断**：`DiagnosticRecorder` 每条记录只编码一次 JSONL（字节核算与文件写入复用同一行）；单条超过 `maxFileBytes` 的记录在入队前计入 drop，`DiagnosticFileStore.appendLine` 对超限行抛出 IO 异常，使“每个 segment 不超过 maxFileBytes”对任意调用方成立。
  - **ANR/crash**：`AnrModule` 收到 SIGQUIT 后先确认主线程确实无响应（1,000 ms / 20 ms 轮询）再分析，`onStop` 在锁外卸载 handler，注册/注销异常记为 internal error，JNI handler 链回宿主原有 SIGQUIT 处置；`apm_crash_jni.c` 在 re-raise 返回后清除“处理中”标记；`NativeCrashMonitor` 改用 `emitCriticalSync`、按 1,024 字符有界读取 tombstone、按文件指纹去重且只回看 60 秒。
  - **IO**：`NativeIoHook` 会话逐出时同步释放 session/Closeable 引用，`onClose` 不再因会话缺失提前返回；`apm_io_jni.c` 的 read/write/close 增加无锁 `in_use`/generation 预检查、每次 generation 只做一次 fstat，并保存 `xhook_unregister` 在注册/ignore/刷新失败时回滚；`IoSession` 标记 deprecated（0.3.0 移除）。
  - **监控模块**：`ThreadMonitorModule` 不再在 `onStop` 清空线程池注册表；`BatteryModule` 首次 CPU 基线经 executor 建立且 `/proc/self/stat` 读失败时跳过窗口，`unregisterReceiver` 异常计入 internal error；`LaunchModule` 未启动时的阶段标记队列上限 256 并在 stop 清空；`ApmSlowMethodTracer` 帧栈改为并行数组（无 `Pair`/装箱/`Stack` 同步），`configureSevereThreshold()` 让 ASM 路径与 Looper 路径共用 severe 阈值；`QueryPlanAnalyzer` 按（数据库名, SQL）用 128 条 LRU 去重，同一慢查询不在每次执行时重复 EXPLAIN；`HttpRemoteConfigTransport` 禁用自动重定向、缺失 `Date` 时以 0 为锚点并移除未使用的 `clock` 参数；`OomMonitor` 对系统 low-memory/trim 边沿触发并附带系统可用内存字段；`MemorySampler` 的 `/proc/self/status` 失败计入 `memory_proc_status`。
  - **低效/冗余**：`PersistentUploadWorker` 在 `pendingCount == 0` 时跳过 prune；`SqliteModule` 堆栈用 `buildString` 并提前截断；`RenderModule` 单次遍历累加视图树；新增 `ApmExecutors.newHandlerThread` 并让 leak check/栈采样统一使用；`ApmClassTransformer` 插桩失败不再静默返回原字节码，改为 Gradle warning（逐条 20 次后汇总）；聚合字段名/统计后缀/IPC 标注键提取为唯一常量来源；`SlowMethodModule.MODULE_NAME_REF` 与私有 `MODULE_NAME` 共享同一常量。
  - **按兼容策略弃用而非删除**：`ProcessModuleFilter.filterModulesForProcess`、`StackFingerprinter.check/DedupResult`、`NativeIoHook.IoSession` 标记 `@Deprecated` 并登记 0.3.0 移除计划。
  - **测试对齐**：并发突发回归改为断言“无容量丢弃且每次丢失都有计数”，不再承诺 250 us 有界准入等待在调度器争用下永不超时；`CriticalHandoffPriorityTest` 改为端到端验证每种调用方优先级都被提升为 CRITICAL。
- **验证**：见 [历史验证记录](HISTORICAL_VERIFICATION.md) 的 2026-12-04 条目。

## 2026-11-30

- **真机实测驱动的 3 项稳定性/诊断优化 + 1 项测试确定性修复（公开 ABI 零变化）**：
  - `ApmDispatcher`：`releaseQueueOccupancy` 改用 `AtomicLong queuedBytes` 与 `ConcurrentHashMap<String, AtomicInteger>`（键数上限 `128`）在 offer 前占位并在 worker drain 后无锁释放，移除 `admissionLock` 的 worker 占用争用；producer 准入保留无等待 `tryLock()` 快路径并在罕见微秒级交叠时有界等待最多 `250 us`，且淘汰前若容量已被 worker 清出则先复试 `offerTracked`，消除空队列下连续 `emit` 误触发 `DISPATCHER_ADMISSION_BUSY` 丢包的问题（新增并发突发与持续持锁有界丢包 2 项回归测试）。
  - `apm-io`：当宿主未打包可选 `libxhook.so` 导致 `resolve_xhook_symbols()` 返回 0 时，`apm_io_jni.c` 改为抛出 `UnsatisfiedLinkError`，走 `NativeIoHookInstaller` 既有的预期 Java wrapper 降级路径，消除每次冷启动在 `diagnostics` 中产生 `ERROR io_native_install` 与 `internalErrorCount=1` 的误报噪音（仅保留真实 `xhook` 注册/刷新失败时的 `IllegalStateException`；新增 `NativeIoHookInstallerTest` 回归）。
  - `HttpApmUploader`：在 4xx 响应已有可控 `Content-Length` 且可读时，从 `errorStream` 前 `512` 字节提取受限安全 JSON `"code"` 字段（`[A-Za-z0-9_.:-]{1,64}`）附带至告警日志（如 `403 code=scope_mismatch`），不输出原始正文或 PII；同时修复 `HttpApmUploaderTest` 中因 `ApmEventIdGenerator` 跨十六进制位宽边界与首连接过短 `soTimeout` 引起的拆批取消用例偶发失败（新增 `403` JSON 错误码测试）。
- **审查修复两项（公开 ABI 零变化）**：`SlowMethodModule` 现场抓栈改为 `AtomicReference` 原子占位/发布，Finished 侧对"抓栈进行中"竞态在模块级 20ms 累计预算内有界等待，修复慢消息刚过阈值即结束时 `mainThreadStack` 丢失；`BatteryModule` alarm 洪泛检测窗口与上报 `durationMs` 统一使用钳制后的检测间隔（下限 1s），修复配置低于 1s 时窗口与真实调度节奏不一致导致的洪泛漏报。新增 2 个确定性回归测试（Robolectric 竞态复现 + 纯 JVM 窗口保留），两模块单测与 `apiCheck` 通过，文档门禁通过。
- **模块注册表会话边界（语义修复，公开 ABI 零变化）**：`stop` / `revokeCollectionConsent` 的清理收尾清空模块注册表，模块名去重仅在同一会话内生效；修复 stop 后同名模块无法重新注册、以及新 init 隐式复用上一会话模块实例的问题。宿主 stop 后重启须显式重新 `register`（见 [apm-core 架构](architecture/01_apm-core.md)）。新增 stop/撤回两条注册表边界回归；core/slow-method/crash/anr/launch/webview 共 443 tests 全绿，`apiCheck` 与 24 份基线完整性通过。`.gitignore` 补充本地 collector 凭据与工具状态目录。

## 0.2.0（2026-11-26）

- **全仓正确性与性能加固**：修复 `consumer-rules.pro` 混淆规则拼写与 JNI 类签名保护；加固 `apm_crash_jni.c` / `apm_io_jni.c` 的全局类引用、Modified UTF-8 与 `dlclose` 生命周期；修复 `emitCriticalSync` 优先级提升与多进程转发自监控计数；修复 `AnrModule` 原因分类优先级（BINDER 先于 CPU）及栈采样延迟窗口隔离；修复 `SlowMethodModule` 此前在 `Finished` 事后抓栈与启动采样的问题，改为在采样线程上通过零空闲唤醒的合并看门狗于慢分发阻塞期间抓取真实业务堆栈并立即启动热点采样；补齐 `GrayReleaseController` 对 `apm.feature.<feature>.sample_rate` 按 `feature + userId/installationId/sessionId` 的确定性分桶与 `SdkSelfMonitor.reportIntervalMs` 调度接线；修复 `RelaunchTracker` 长后台停留温启动误抑制、`ViewModelLeakDetector` 对 `Application`（`AndroidViewModel`）误报、`BatteryModule` 充电水位重置与 `SqliteModule` `WITH ... SELECT` / 多行 SQL 识别；将 `DiagnosticRecorder` 空闲 100ms 轮询改为 `Condition` 零空转唤醒，并对 `DiagnosticSanitizer` 超长消息做正则前预截断；收敛 `PiiSanitizer`、`ApmEventCodec`、`SQLiteEventStore` 与 `OtelSpanExporter` 热路径分配与边界。
- **0.2.0 公开 API 清理与 ABI 门禁补齐**：按 [API 兼容策略](API_COMPATIBILITY.md) 移除全部 17 项计划在 `0.2.0` 清理的 `@Deprecated` 声明（含未接线的 `ReferenceChainAnalyzer` 及其结果类型、12 项无运行时作用的配置字段与 `ApmWireProtocol.ENVELOPE_SCHEMA_VERSION`），升级 SDK 版本至 `0.2.0` 并刷新 24 份 ABI 基线；同时补齐 AGP 9 内置 Kotlin 下 Android Library 模块的 `apiBuild` / `apiCheck` / `apiDump` 任务接线，消除 BCV 0.18.2 因缺少旧 `kotlin-android` 插件 ID 而静默跳过 Android 模块校验的盲区。
- **工程与示例清理**：删除 `docs/` 下 3 个历史临时调试 shell 脚本，将 `apm-sample-app` 默认测试 Collector 地址替换为占位域名 `https://collector.example.com/v1/events`，统一 Maven POM `developer.id/name` 与仓库归属为 `XZQ`，并重生成两份跟踪的 `.docx` 报告。
- **JDK 21 与 AGP 9.5.2**。将 Gradle daemon、编译和测试工具链及 JVM 字节码统一到 21。发布候选逐个检查 AAR 的 `minCompileSdk=36` 与 class file major 65。
- **示例应用的 Strict V3**。Debug 与 Release 可通过 Gradle 属性选择测试 Collector。默认使用 Logcat，构建凭据的使用限制见 [README](../README.md)。
- **Android Studio Sync**。核对 IDE 所需的 Kotlin、Groovy、Javadoc 与示例源码制品，并登记对应校验和。完整 Sync 已通过，排查过程见 [历史验证记录](HISTORICAL_VERIFICATION.md)。

- **2026-11-21**。修复 ANR SIGQUIT 生命周期与原因分类、远程配置到期通知竞态，以及独立 consumer 的 SDK 配置传播。发布候选切换为归档上一轮产物。
- **2026-11-15**。收窄 native IO 吞吐统计，限制 FD 会话表，修复 WebView 卸载线程和远程配置到期调度，清理未使用的依赖。
- **2026-11-14**。弃用未接线的 Hprof 引用链分析器，补齐内存与 IO 回归测试，并记录 Native 崩溃扫描降级。
- **2026-11-11**。完成协议编码、同意撤回、交付边界和模块生命周期的全仓审查。逐轮证据见 [历史验证记录](HISTORICAL_VERIFICATION.md)。

## 2026-11-08

- **构建链迁移**：AGP 8.13.2 → 9.5.1、Gradle 8.13 → 9.6.0、compileSdk 35 → 36（4 处），targetSdk 保持 34。Kotlin 刻意留在 2.2.21：AGP 9 内置 Kotlin 用构建类路径上的 KGP，升到 2.4.21 会让 AAR 的 `kotlin_module` 元数据变为 2.4.0，默认 AGP 9 消费方编译直接失败——元数据版本就是消费方编译器下限。代码侧把 `DiagnosticRecorder` 的裸 `Object` 监视器换成 `ReentrantLock` + `Condition`。
- **消费方下限提升**：AAR 元数据 `minCompileSdk=36`，`com.apm:apm-plugin` 依赖 AGP 9.5.1，接入方须 AGP 9.x。KGP 2.2.x 官方矩阵上限为 Gradle 8.14，与 AGP 9.5 的 ≥9.6 无法同时满足，该偏离由完整门禁覆盖。
- **验证**：24 份 ABI 基线零变化；123 suites / 922 tests（根 Android 117/839、model 5/60、plugin 1/23）全 0 failures/errors/skips；全模块 `lintDebug` 0 error；sample Debug（含 ASM 插桩）与 benchmark Release AndroidTest 编译通过；25 坐标候选与独立 consumer 在严格依赖校验下 clean assembleDebug；四组指纹重建为 473 / 218 / 206 / 281。
- **同日其他**：compileSdk 35 迁移（ABI 零变化）；补 4 个零覆盖测试文件（全项目 test/main 比 0.62 → 0.64）；删除 `docs/superpowers/` 下 10 个零引用过程文档；全量文档同步；发布候选脏树身份改为 `git diff --binary --no-textconv`，避免 `.docx` 变更触发 Git textconv 对本机 `file` 命令的依赖。

逐轮命令输出与真机原始数据见 [历史验证记录](HISTORICAL_VERIFICATION.md)；当前事实见 [项目文档](Android_APM_项目文档.md)。

## 2026-10-13

- 深度审查修复 16 项：init 所有权、旧 ANR/Hprof/Launch 回调的会话隔离、WebView 宿主回调与后台线程约束、上传边界、签名配置 scope、完整 Header 脱敏、ART Hprof 流式布局、Launch 时钟等；既有 wire/codec/SQLite schema 保持不变。详见 [审查记录](archive/REVIEW_2026_10_13.md)。
- 最终本地验收：119 suites / 886 tests、25 坐标候选、`sourceDirty=false`、独立 consumer 完成 ASM transformation；当轮未执行真机与 Collector E2E，也未向外发布。

## 2026-09-23

- 慢方法插件复核：`transformJar`/`transformDirectory` 改为保留输入 class 的精确 StackMapFrame、仅重算最大栈，避免类加载期 `VerifyError`；Windows 反斜杠 class 路径在匹配前归一化。该结果是 JVM/构建验证，不替代 ART/OEM 真机。

## 2026-09-12

- **聚合隐私**：聚合输入先按原字段名与类型脱敏，周期与关闭 flush 不再重复执行自定义规则；数字文本（含前导零、状态码）保持文本维度，只对显式 Number 计算统计。
- **OkHttp 结算**：默认 EventListener 在 callEnd/callFailed 结算唯一 summary，`totalMs` 含 body 消费/关闭；与拦截器同时接入时按 Call/模块协商所有权，避免重复。
- **历史退出归属**：`app_exit` 使用系统记录的历史进程与退出前保存的版本/构建/安装身份，无法恢复时明确丢弃并记录 `HISTORICAL_OCCURRENCE_UNAVAILABLE`，不冒用当前 release。
- **完整门禁**：Android/model/plugin 共 817 项测试零失败，ABI、严格依赖校验、Maven 候选与独立消费、示例/benchmark 构建、真实 V2/V3 Collector 联调均通过（源码 `62665ae`）。

## 2026-09-07

- 可靠性：HTTP 支持活动请求取消，撤回结果通过 `uploadWorkerStopped` 报告退出证据；上传退避不再被新事件通知打断。
- 字段口径：事件字段接受不可变标量，可变文本在入口有界复制并脱敏，其他对象以 `[unsupported]` 替换；FrameMetrics 的空闲绘制间隔不再计为卡顿，OkHttp 成功的连接重试按最终成功统计。

## 2026-08-02

- Android Studio Sync 会下载的 source classifier 纳入严格 SHA-256 校验：root / `apm-plugin` / `build-logic` 分别登记 298 / 154 / 176 个源码制品，并补齐缓存内 POM/module 与缺失的 BOM/Groovy component；未关闭 verification，也未扩大 trusted group。

## 2026-07-31

- **验证基线**：`--rerun-tasks` 强制重跑根 Android 98 suites / 663 tests、model 5 / 51、plugin 1 / 18，全零失败；根 Android + model 完整基线 103 suites / 714 tests。`apiCheck` 覆盖 23 个根发布制品与 included plugin，24 份基线中仅 `apm-bundle` 为空（与其无实现类分发设计一致）。
- **隐私、安全与协议加固**：固定种子语料覆盖 durable 截断/位翻转/非法 UTF-8、远程配置 JSON 变异与重复 key、PII 分隔符与大小写、V2 ACK 非规范整数、`Retry-After` 乘法溢出；确定性回归不替代持续 fuzz 或第三方渗透测试。
- **Collector 联调**：与 `codex/collector-v2-e2e`（tip `2feb2f5`）完成真实 HTTP 闭环，两次发送同一 2-event V2 Gzip batch 后 SQLite 仍为 2 个唯一 `eventId`；PostgreSQL/Compose/SigNoz 仍是外部待验收项。
- **性能预算**：除 codec 与 SQLite 外新增 32 次 `Apm.emit` 准入与 2,048 满队列 HIGH 插入/LOW 淘汰两项契约；新两项只完成 AndroidTest 编译，历史三项真机结果不能外推。
- **设备实验室准入**：三个不重叠的物理 ARM64 lane（24–28 smoke、29–33 smoke/24h、34–36 smoke/24h/72h）与覆盖要求写入矩阵；不带 `--results` 时只校验计划与预算 schema。

## 2026-07-23 ~ 07-25

- **真机 smoke 与 OEM 差异**：Redmi `22041216UC` 的 FPS 采集改为 API 24+ event-driven FrameMetrics（Choreographer 仅作失败回退）后，主线程 CPU 从 28–32% 降到 11–13%，同一 APK 两轮通过 20% 门禁；OnePlus `PLK110` 拒绝 ADB shell `pm clear`，改用限定包卸载重装回退并通过 schema-v2 smoke。
- **功耗采集**：OEM 隐藏 sample UID 时回退到 current checkin 的 `pwi,uid`，并要求累计值严格增长，避免把 `0→0` 或计数回退伪装成 `0 mAh/hour`。
- **24h/72h**：首次后台 24h 因设备持续离线正确失败且未生成 JSON；长 profile 只读重连窗口改为 300 秒、绝对上限 600 秒。随后项目决定不再长期占用个人手机，`24h`/`72h` 作为预生产门槛延期到受控设备实验室执行。

真机原始数据与采集契约见 [benchmark 文档](../apm-benchmark/README.md) 与 [benchmark 架构文档](architecture/22_apm-benchmark.md)。
