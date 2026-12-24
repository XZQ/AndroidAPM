# apm-fps 模块

> 同步日期：2026-12-24｜模块名：`fps`

## 目的与入口

`FpsModule` 通过 Activity lifecycle 在页面 resumed 时启动 `FpsMonitor`，paused 时停止。monitor 延迟到主线程生命周期创建，避免后台初始化 Android 帧回调对象。

## 双采集路径

- FrameMetrics（API 24+ 主路径）：只在 Window 实际渲染时回调，render rate 使用相邻渲染时间，jank/dropped 则按 TOTAL_DURATION 超出实际 deadline 的程度计算，并记录独立 LAYOUT_MEASURE_DURATION 等阶段耗时；API 31+ 优先 DEADLINE，旧平台/不可用时回退刷新周期
- Choreographer FrameCallback（兼容 fallback）：仅在 FrameMetrics 被禁用或注册失败时持续采样

refresh rate 从 Activity display 获取，异常时回退 60 Hz。

## 输出

单调时间窗口形成 `FrameStats`，发出 `fps_stats`：FPS、总帧、掉帧、jank/frozen、refresh rate、scene 和可用的 FrameMetrics breakdown。默认在真实回调跨过 1000ms 时间边界时形成窗口；静态页面可更久才产生下一次报告，不能据此推算缺失绘制请求。

掉帧 severity 默认按 dropped frame count 分级：moderate 4、severe 10；frozen threshold 300ms。

## 默认配置

| 配置 | 默认 |
|---|---:|
| monitor | 开 |
| jank threshold | 16ms |
| frozen threshold | 300ms |
| report interval | 1000ms |
| FPS warning | 30 |
| scene detect | 开 |
| FrameMetrics | 开 |
| drop severity | 开：4/10 |

## 线程与资源

Activity lifecycle 与传入主线程 Handler 的 FrameMetrics listener 都在主线程。API 24+ 注册成功后不会同时保留 perpetual Choreographer callback，静态页面没有真实渲染时不会被 SDK 主动按每个 VSync 唤醒；只有禁用或注册失败才进入兼容 fallback。FrameMetrics 每帧只更新固定容量 primitive ring 的滚动总量，不创建 `FrameMetricsBreakdown` 或队列节点；每个上报窗口仅创建一个 breakdown。最多保留最近 1024 帧，API 26+ 读取 actual/intended VSync timestamp，API 24-25 使用 callback 单调时间且不制造预期异常；注册/注销失败和每会话首次真实读取异常通过 internal error 记录。上报消费端的 recoverable 异常也不会中断后续帧回调，事件仍进入异步 dispatcher。

## 边界

- 这是应用 View/Window 帧近似，不是系统级 FrameTimeline/SurfaceFlinger 全链。
- FrameMetrics 空闲间隔只影响 render rate，不记为 dropped/jank/frozen，也不单凭低 render rate 告警；`jankThresholdMs`/低 FPS 阈值适用于连续 Choreographer fallback，且只有相对 VSync 周期确实丢帧（`dropped > 0`）并达到 `jankThresholdMs` 的间隔才计 jank——稳定的 60 Hz 帧间隔（16.67 ms，截断为 16 ms）不会被 16 ms 阈值误判；真实渲染 jank 使用平台 deadline。
- 采集源切换时清空窗口，避免把切换/空闲区间混进连续回调统计。
- FrameMetrics 受 API/OEM 支持影响，失败时 Choreographer 路径继续工作。

## 测试

Config、FrameStats、单调时间窗口、timestamp 回退、FrameMetrics primitive rolling accumulator 和 module lifecycle/计算有单元测试；真实 refresh-rate 切换、多窗口、主线程微开销和设备掉帧仍需要 instrumented/performance 测试。

## FPS 定义与时间语义

报告边界使用单调时间。Rendered FPS = 相邻真实渲染回调形成的实际 interval 数 / 这些 interval 的真实 elapsed nanoseconds，并按当前 refresh rate 封顶；主路径使用 FrameMetrics 的 actual VSync timestamp，兼容 fallback 使用 Choreographer frame time。事件同时输出 `windowDurationMs`，回调数不会被当成完整 interval 数，collector timestamp 仍为 epoch。

新增 Robolectric 合成输入覆盖 60/90/120 Hz 间歇绘制、实际慢帧/frozen、平台 deadline 覆盖及缺失 duration；这是算法/平台 API 本地证据，尚未刷新下面的历史真机数值。

## 物理 CPU 归因

2026-07-23 在 Redmi/Xiaomi `22041216UC` 的静态 soak Activity 上，修复前稳定区间主线程约 `26.4%` CPU，SDK-disabled control 主线程约 `0.8%`；10 events/second 的 emit P95 约 `1.7ms`，证明持续 VSync observer 是主因。改为 FrameMetrics event-driven 主路径后，两轮完整 smoke 在未改变 checked-in `20%` CPU 上限的前提下分别为 `12.928%`、`12.362%`，全部原预算通过。
