# AndroidAPM 公共 API 兼容策略

> 同步日期：2026-12-27｜当前 SDK 版本：0.2.0

## 目标与范围

所有发布型 Kotlin 制品都提交了公开 JVM ABI 基线，包括 22 个运行时实现模块、空实现的 `apm-bundle` 分发制品和 included build `apm-plugin`。`apm-sample-app` 与非发布的 `apm-benchmark` 不属于兼容承诺。`build-logic` 是仓库构建约定，也不作为 SDK 制品发布。

项目使用 Kotlin 官方维护的 [binary-compatibility-validator](https://github.com/Kotlin/binary-compatibility-validator) 0.18.2。它会从 Android Library 的 Release 编译产物（AGP 9 内置 Kotlin 不再应用旧 `kotlin-android` 插件 ID，由根 `build.gradle.kts` 显式将 `bundleLibRuntimeToJarRelease` 的 `classes.jar` 接入 `apiBuild` / `apiCheck` / `apiDump`）和纯 JVM JAR 生成 `模块/api/模块.api`，并在 `apiCheck` 中比较当前 ABI 与已提交基线。项目当前 Kotlin 2.2.21 自带的实验性 ABI 工具只在纯 JVM 模块生成了有效基线，Android Library 输出为空，因此当前不能替代该门禁；升级 Kotlin 后应重新验证 Android 输入，再依据 [Kotlin 内置 ABI 校验文档](https://kotlinlang.org/docs/gradle-binary-compatibility-validation.html)评估迁移。

基线完整性脚本还会 fail closed 地确认：

- 24 个发布制品都有且只有一个预期基线；
- 除不承载实现类的 `apm-bundle` 外，其余 23 个基线非空且包含公开声明；
- sample 与 benchmark 没有被误纳入稳定 API 范围。

## 消费方下限

发布制品的接入要求如下。

- 所有发布 AAR 的元数据为 `minCompileSdk=36`（`compileSdk = 36`），接入方必须使用 `compileSdk ≥ 36`，否则 AAR 在解析期即被拒绝；
- `com.apm:apm-plugin` 与 `com.apm.slow-method` 插件 marker 使用 AGP 9.5.2 构建并声明对应依赖，接入方必须使用 AGP 9.x；
- JVM 制品与插件使用 Java/Kotlin 21 字节码，Gradle 插件和纯 JVM 制品要求 JDK 21；
- Kotlin 元数据保持 2.2.0（`Kotlin 2.2.21`），因此默认 AGP 9 工具链（内置 Kotlin 2.2.10）可直接读取，未被同步抬高。

这项下限属于发布契约的一部分：变更 `compileSdk`、AGP 主版本、目标 JVM 版本或 Kotlin 元数据版本时，必须在发布说明中显式声明，并同步更新本节与 `README.md` 的“当前基线”。24 份 ABI 基线本身在迁移前后零变化，`minCompileSdk` 由 AAR 元数据而非 `.api` 文件表达，因此 `apiCheck` 不会替接入方发现这项变化。

## 版本规则

项目采用 SemVer 坐标，并对 `0.x` 阶段施加比 SemVer 最低要求更严格的约束：

| 版本变化 | 公共 API 规则 |
|---|---|
| `0.1.x` patch | 不允许删除、改名或改变已有公开 ABI；只允许修复和向后兼容的新增 |
| `0.x.0` minor | 默认仍保持兼容；确需破坏时必须有明确迁移说明、变更理由和人工审查，并同步更新基线 |
| `1.x.y` 及以后 | breaking change 只能进入 major；minor/patch 必须二进制兼容 |

公开 API 的计划移除应先标记 deprecated，并至少保留一个 minor 版本周期。只有安全漏洞、错误契约会造成更大风险或根本无法兼容时，才允许走明确记录的例外。

事件 wire schema、SQLite/durable codec 与诊断文件格式各自拥有独立版本和兼容规则，不能用 Maven 坐标升级代替协议迁移。Collector V2/V3 分别遵守 append-only 字段、显式 schema/media type/batch prefix 和精确 ACK 契约；durable codec V4 append occurrence 并继续读取 V1/V2/V3。

2026-08-28 的 occurrence/V3 变更按 0.1.x additive 规则落地：原 `ApmEvent`、`ApmConfig` primary constructor、`copy/copy$default` 和 `componentN` JVM 签名未变化；新增公开面限于 `Apm.init(application, config, ApmOccurrenceContext)` overload、`ApmEvent.occurrence`、`ApmEvent.withOccurrenceContext` 以及 V3 serializer/protocol/identity 类型。根 `apiCheck` 与 `tools/verify_api_baselines.py` 已验证全部 24 份基线。因为 Kotlin data-class `copy` 不包含类体中的 occurrence backing field，外部自定义管线复制 V3 event 后必须显式调用 `withOccurrenceContext`；这是新增 API 的语义约束，不是既有 ABI 的隐式变化。

2026-09-07 修复仅新增可选 `ValidatingApmUploader`/`UploadRejectionReason`、`DiscardablePendingEventStore`、V3 identity validator、HTTP shutdown 状态和 `ConsentRevocationResult.uploadWorkerStopped` getter，以及末尾追加的 drop reason。旧接口不增加必须实现的成员；原 data-class constructor/copy/component 签名保持。撤回结果的退出证据放在类体内，旧 `copy` 产生的结果将该证据重置为 null（未知）。聚合统计由 locale-dependent String 修正为 Double/Int，属于事件内容语义修复，宿主查询需按数值处理。

## 变更流程

2026-10-13 会话修复仅手工追加 `ApmContext.emitInSession(ApmEvent, Boolean)` 与带最终 handoff guard 的 overload 两项 synthetic JVM 签名，供独立发布的监控模块绑定 runtime。既有构造函数、data-class copy/component、wire、durable codec 和 SQLite schema 保持。宿主需等待 stop/revoke 清理结束再 init；清理进行中明确拒绝重启，这是避免旧清理破坏新状态的生命周期语义修复。

日常验证不修改基线：

```powershell
./gradlew.bat apiCheck --no-daemon
./gradlew.bat -p apm-plugin apiCheck --no-daemon
python tools/verify_api_baselines.py
```

只有确认是向后兼容的新增，或已经按上面的版本规则批准 breaking change 后，才能更新并审查基线：

```powershell
./gradlew.bat apiDump --no-daemon
./gradlew.bat -p apm-plugin apiDump --no-daemon
git diff -- */api/*.api
python tools/verify_ci.py
```

不得在 CI 中自动执行 `apiDump`，也不得为了让 `apiCheck` 变绿而无审查覆盖基线。ABI diff 必须与实现、迁移说明和版本变化放在同一提交中。

## 门禁边界

ABI 门禁能捕获类、方法、字段及 JVM 签名的删除或不兼容变化，但不能单独证明：

- Kotlin/Java 源码兼容、语义行为兼容或线程安全；
- Android Manifest、resource、consumer ProGuard/R8 规则兼容；
- 外部 Maven 元数据、依赖解析或真实宿主运行兼容；
- wire、持久化数据和服务端 Collector 兼容。

因此完整客户端门禁仍同时运行单元测试、独立 Gradle plugin 测试、基线完整性和文档校验；发布变更还必须运行 [发布与供应链门禁](RELEASE_PROCESS.md)，由独立候选仓库同时验证 Maven 元数据、Bundle/插件解析、依赖 checksum、制品哈希和 SBOM。

## 2026-09-12 Decimal 展开预算

BigDecimal 在 toPlainString 前用 precision/scale/signum 的 Long 算术计算精确展开长度，覆盖零、符号、极端 scale 和尾零。typed event 的十进制文本总量最多 2 Mi 字符，并受 batch byte budget 下界约束；wire 保持 plain decimal，未改 schema/codec。预算 splitter 在编码整批前拒绝超限，HttpApmUploader 返回新增 DECIMAL_BUDGET_EXCEEDED，已有 owner-aware discard 路径隔离该行并计入 UPLOAD_PROTOCOL_REJECTED，有效行继续精确 ACK。新增公开 validateDecimalFieldBudget 方法与枚举项均为 additive ABI。

2026-09-12 OkHttp：EventListener reportSummary 的默认行为修正为 true；已有参数/构造签名不变，显式 false 仍是仅阶段模式。新增 requestBodyEnd override；配套拦截器按请求所有权避免双计数，单独使用则观察 body 终态。

2026-09-12 历史退出身份：新增 `CrashModule(CrashConfig, Boolean)` overload 供宿主关闭平台摘要写入，`CrashConfig` 的既有 constructor/copy/component 保持不变。core 仅新增两个跨制品 synthetic 方法 `ApmContext.captureExitOccurrence/emitHistorical` 和末尾追加的 `HISTORICAL_OCCURRENCE_UNAVAILABLE` drop reason，手工更新对应 ABI 基线。严格 V3 不再将未知历史 app_exit 标为当前 release，改为明确拒绝并计数；这是历史归属语义修复，不能以补造身份维持旧错误事件数。wire/codec/SQLite schema 不变。

## 2026-11-26（0.2.0）弃用 API 清理记录

按 `0.x.0` minor 版本规则与 2026-11-14 弃用时间表，`0.2.0` 已集中移除此前全部 17 项运行时零消费或未接线的 `@Deprecated` 公开声明，并通过 `apiDump` 同步刷新受影响的模块 ABI 基线；`0.2.0` 发布时全仓公开面不再遗留 `@Deprecated` 兼容空壳（2026-12-04 起新弃用见文末）。

**已移除的未接线类/类型（4 项）**：`apm-memory` 的 `ReferenceChainAnalyzer`、`ReferenceChainResult`、`RefNode`、`GcRootType`。生产 Hprof 引用链分析请使用 LeakCanary/Shark 或专用离线 Hprof 解析库。

**已移除的配置属性与常量（13 项）及迁移对照**：

| 模块 | 已移除声明 | 迁移目标 |
|---|---|---|
| apm-battery / apm-fps / apm-gc-monitor / apm-render | `maxStackTraceLength`（4 项） | 各模块不采集堆栈，直接移除该命名参数 |
| apm-fps | `windowSize` | `reportIntervalMs` |
| apm-render | `viewDrawThresholdMs` | `slowFrameThresholdMs` |
| apm-render | `detectOverdraw` | 无公共 GPU overdraw API，直接移除该命名参数 |
| apm-io | `enableAutoHook` | `IoModule.wrapInputStream` / `wrapOutputStream` |
| apm-ipc | `enableBinderHook` | `IpcModule.traceBinderCall` / `onBinderCallComplete` |
| apm-webview | `enableAutoRegister` | `WebviewModule.install` / `uninstall` |
| apm-thread-monitor | `enableThreadLeakDetect` | `ThreadMonitorModule.registerThreadPool` |
| apm-thread-monitor | `threadLeakThresholdMs` | 通用线程泄漏检测不受支持，直接移除该命名参数 |
| apm-model | `ApmWireProtocol.ENVELOPE_SCHEMA_VERSION` | 显式选择 `ENVELOPE_SCHEMA_VERSION_V2` / `ENVELOPE_SCHEMA_VERSION_V3` |

## 2026-12-04 新增弃用与增量 ABI

本轮不删除任何公开声明，ABI 变化全部为新增；`apiDump` 后人工复核的 `*/api/*.api` 差异仅 4 处新增方法。

**新增弃用（计划 0.3.0 移除，至少保留一个 minor 周期）**：

| 模块 | 已弃用声明 | 迁移目标 |
|---|---|---|
| apm-core | `ProcessModuleFilter.filterModulesForProcess` | 逐模块调用 `shouldRunInCurrentProcess(moduleName, processName, strategy, customMapping)` |
| apm-core | `StackFingerprinter.check` / `StackFingerprinter.DedupResult` | 无公开替代：运行时重复 ALERT 已由 `EventAggregator` 的增量摘要处理（内部经 `fingerprintOf` 生成键），宿主无需自行去重 |
| apm-io | `NativeIoHook.IoSession` | 不再公开会话类型；wrapper 路径不依赖该类型，Native 会话由 fd table 内部管理 |

**新增 ABI（additive，二进制兼容）**：

| 模块 | 新增声明 | 用途 |
|---|---|---|
| apm-uploader | `ApmUploader.isUploadWorkerStopped(): Boolean?`（接口默认 null） | 撤回结果 `uploadWorkerStopped` 的统一取证入口。刻意不复用 `HttpApmUploader.isShutdownComplete(): Boolean` 名称：可空返回类型会覆盖已发布的 `()Z` 签名造成二进制不兼容，该既有方法保持原样 |
| apm-core | `ApmExecutors.newHandlerThread(String, Int)` | SDK 内 `HandlerThread` 统一经该工厂创建；参数为 Android OS 优先级，与 Java 优先级常量不可互换 |
| apm-core | `SdkHealthReport.outboxQueueSize`（只读 getter） | `sdk_health` 的独立 outbox 深度字段；与 dispatcher `queueSize` 分离，未知时省略 |
| apm-slow-method | `ApmSlowMethodTracer.configureSevereThreshold(Long)` | 让 ASM 插桩路径使用模块配置的 severe 阈值；`init` 的既有 JVM 签名不变 |

`ProcessSessionId` 的内部实现改为每进程固定序列号，字段均为 private，不属于 ABI。

## 2026-12-19 事件字段与遗留 API 弃用

事件 wire 字段遵守 append-only 规则：本轮不改名、不删除任何既有事件键，只为语义不准确的键新增规范键并把旧键登记为弃用别名（计划 0.3.0 移除，至少保留一个 minor 周期）。宿主/collector 查询应在此期间切换到规范键。

**新增弃用事件字段（同一事件内与规范键并存、取值相同）**：

| 模块 / 事件 | 已弃用键 | 规范键 |
|---|---|---|
| apm-trace / `<span name>` | `duration_ms`（snake_case，与全仓 camelCase 约定不一致） | `durationMs` |
| apm-memory / `native_heap_stats` | `nativeTotalAllocBytes`、`nativeTotalFreeBytes`（Debug API 下并非累计量，而是瞬时值） | `nativeAllocatedBytes`、`nativeFreeBytes` |

**新增弃用遗留 API（计划 0.3.0 移除，公开 ABI 零变化）**：

| 模块 / 接口 | 已弃用方法 | 替代方法 |
|---|---|---|
| apm-storage / `PendingEventStore` | `readPending`、`deletePending`、`markRetry` | `claimPending`、`acknowledgeClaim`、`discardClaim`、`failClaim` |

## 2026-12-27 事件字段与遗留开关/方法弃用

本轮同样遵守 append-only 与 0.2.x 二进制兼容规则，公开 ABI 零变化；下列旧键与声明标记弃用并计划于 0.3.0 移除：

**新增弃用事件字段（同一事件内与规范键并存、取值相同）**：

| 模块 / 事件 | 已弃用键 | 规范键 |
|---|---|---|
| apm-io / `io_issue`（`IoModule.onIoOperation` 路径） | `opType`（与 `NativeIoHook` 上报的 `operation` 不一致） | `operation` |

**新增弃用公开声明（计划 0.3.0 移除，公开 ABI 零变化）**：

| 模块 / 类型 | 已弃用声明 | 说明 / 替代 |
|---|---|---|
| apm-memory / `MemoryConfig` | `enableForkHprofDump` | 不依赖私有 ART 符号无法安全挂起 VM，native 层已 fail-closed 返回 `FORK_ERROR` 并自动回退直接 `Debug.dumpHprofData` |
| apm-plugin / `ApmClassTransformer` | `transformJar`、`transformDirectory` | AGP 9 生产路径统一经 `AsmClassVisitorFactory` 调用 `createClassVisitor` |
