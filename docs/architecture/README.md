# AndroidAPM 架构文档索引

> 同步日期：2026-12-24。当前源码与测试优先于历史文档。

构建基线统一为 Java 21 toolchain 和 Java 21 字节码，构建链为 Gradle 9.6.0 / AGP 9.5.2 / Kotlin 2.2.21（AGP 9 内置 Kotlin），`compileSdk` 36；主构建、included builds 与独立 Maven consumer 均使用 JDK 21 运行 Gradle daemon。发布 AAR 的 `minCompileSdk=36` 与插件的 AGP 9.5.2 依赖共同决定接入方下限：必须使用 AGP 9.x、JDK 21 与 `compileSdk ≥ 36`。

当前性能准入状态：历史三项 AndroidX microbenchmark 预算曾通过真机门禁，FPS 静态页面 VSync observer 修复后两轮端到端 smoke 在原 `20%` CPU 上限下以 `12.928%`、`12.362%` 全项通过；当前五项 microbenchmark gate 因新增 Dispatcher 方法尚无完整真机 JSON，不能声明通过。device-soak schema v2 已把 control/enabled/delta CPU 归因与原绝对门禁分开；当前 schema v3 进一步绑定 APK/source/matrix/budget/runner/lane/device provenance，三 API lane、六工件和 OEM/device/reset 多样性汇总门禁已固化，旧 schema v1/v2 仍可做历史单工件验证。矩阵 plan 校验不代表 24h/72h 已执行；详细证据与 OEM 安装器边界见 [apm-benchmark](22_apm-benchmark.md)。

## 推荐阅读顺序

1. [整体架构](00_整体架构.md)
2. [apm-core](01_apm-core.md)
3. [model / storage / uploader](02_apm-model-storage-uploader.md)
4. [签名远程配置](20_apm-remote-config.md)
5. [单依赖分发 Bundle](21_apm-bundle.md)
6. [性能预算门](22_apm-benchmark.md)
7. 当前任务对应的监控或扩展模块

## 基础架构

| 文档 | 内容 |
|---|---|
| [00_整体架构](00_整体架构.md) | 产品边界、模块依赖、事件管线、生命周期、线程与交付语义 |
| [01_apm-core](01_apm-core.md) | 初始化、模块生命周期、dispatcher、多进程、自监控、降级 |
| [02_model-storage-uploader](02_apm-model-storage-uploader.md) | 事件模型、codec、SQLite outbox、HTTP、重试和确认 |
| [20_apm-remote-config](20_apm-remote-config.md) | 短期鉴权、HTTPS/ETag、Ed25519、LKG、kill switch、采样/限流/endpoint |
| [21_apm-bundle](21_apm-bundle.md) | 单依赖完整客户端分发、传递依赖边界与模块化取舍 |
| [22_apm-benchmark](22_apm-benchmark.md) | AndroidX 热路径测量、固定发布预算与物理设备失败门 |

## 15 个监控模块

| # | 模块文档 | 主要信号 | 接入类型 |
|---:|---|---|---|
| 1 | [Memory](03_apm-memory.md) | Heap/PSS、泄漏、OOM、Hprof | 自动采样 + 部分手动 API |
| 2 | [Crash](04_apm-crash.md) | Java/Native crash、退出原因 | 自动；Native opt-in |
| 3 | [ANR](05_apm-anr.md) | SIGQUIT、Watchdog、分类 | 自动 + 降级 |
| 4 | [Launch](06_apm-launch.md) | 冷/热/温、首帧、阶段 | Lifecycle + 阶段 callback |
| 5 | [Network](07_apm-network.md) | OkHttp 全阶段、慢/错请求 | Interceptor/Listener/手动 |
| 6 | [FPS](08_apm-fps.md) | VSync、FrameMetrics、掉帧 | Lifecycle 自动 |
| 7 | [Slow Method](09_apm-slow-method.md) | Looper、采样、ASM | runtime + Gradle plugin |
| 8 | [IO](10_apm-io.md) | 流、FD、Closeable、PLT Hook | wrapper + optional native |
| 9 | [Battery](11_apm-battery.md) | 电量、CPU、WakeLock/GPS/Alarm | 自动 + host callback |
| 10 | [SQLite](12_apm-sqlite.md) | 慢 SQL、主线程、QueryPlan | wrapper/手动 |
| 11 | [WebView](13_apm-webview.md) | 页面、JS、白屏、资源 | explicit install/wrapper/callback |
| 12 | [IPC](14_apm-ipc.md) | Binder 调用耗时与聚合 | explicit trace/callback |
| 13 | [Thread](15_apm-thread-monitor.md) | 数量、同名、BLOCKED、pool backlog | 定时采样 + pool registration |
| 14 | [GC](16_apm-gc-monitor.md) | 次数、耗时、Heap、分配 | 定时采样 |
| 15 | [Render](17_apm-render.md) | View 数量/层级、FrameMetrics | Lifecycle 自动 |

## 扩展模块

| 文档 | 内容 |
|---|---|
| [Trace](18_apm-trace.md) | 手动 Span/Trace API |
| [OTel exporter](19_apm-otel-exporter.md) | OTel-compatible 数据映射，不负责网络发送 |

## 生成图谱

`generated-diagrams/` 包含五组同步维护的 SVG 和 PNG：

- `android-apm-overview`
- `android-apm-event-pipeline`
- `android-apm-module-dependencies`
- `android-apm-monitoring-modules`
- `android-apm-slow-method-instrumentation`

`docs/generate_diagrams.py` 是可维护源，SVG 和 PNG 都是派生产物。修改架构拓扑后，在仓库根目录运行：

```bash
python docs/generate_diagrams.py
python docs/generate_report.py
python docs/verify_docs.py
```

第二条命令会把最新 PNG 一并嵌入两份 DOCX 报告；第三条命令检查全部 Markdown 的 UTF-8 编码和本地链接。

## 历史与报告产物

- `../archive/APM_Review_2026-07-08.md`：历史评审及当前处置状态
- `../archive/APM_Optimization_2026-07-08.md`：历史优化建议及当前落地状态
- `../archive/`：日期化历史评审文档归档目录
- `../generate_report.py`：两份 DOCX 报告的可维护生成源（产物 `APM_对比报告.docx`、`APM_框架对比报告.docx` 不入库，按需生成）
- 历史原始附件已移除；当前事实来源为源码和维护中的 Markdown 文档

## 文档规则

- 代码事实优先。
- 明确区分自动采集与宿主接线。
- 明确区分实现存在与默认开启。
- 明确区分客户端 SDK 与外部后台。
- 模块文档的同步日期表示该模块行为最后一次源码复核；全局构建与真机证据只进入项目、交接和 benchmark 文档，不机械复制到无关模块。
- 不使用“exactly-once”描述当前上传；当前是 acknowledged at-least-once。
- 不把 `.github/` 描述为跟踪中的云端 CI；该目录按项目策略忽略。
