# apm-thread-monitor 模块

> 同步日期：2026-12-24｜模块名：`thread_monitor`

## 目的

`ThreadMonitorModule` 每 30s 沿根 `ThreadGroup` 层级枚举存活线程（只读 name/state/id，不抓取全栈，避免周期性 VM safepoint 全线程堆栈快照的停顿与分配），检查活动线程数量、同名线程数量和 `Thread.State.BLOCKED` 状态。

## 已实现检测

- total thread count >= 100 -> `thread_count_spike`
- same thread name count >= 5 -> `duplicate_thread`
- 连续 3 个采样周期仍 BLOCKED 的线程 -> `blocked_thread`（过滤瞬时锁竞争；恰在达到阈值那次上报一次）
- 报告名称、状态和截断 stack（堆栈仅对确需上报的 BLOCKED 线程按线程抓取）；`threadInfo` 总长不超过 `maxStackTraceLength`，堆栈预算按线程数均分、边构建边截断，每个 BLOCKED 线程都能出现在字段里，不再出现先拼接全部堆栈再截断导致只剩首个线程的情况
- `registerThreadPool(name, ThreadPoolExecutor)` 后读取真实 pool/active/max/queue/completed；queue ≥ threshold -> `thread_pool_backlog`。注册表跨 stop/start 保留，宿主显式 `unregister` 才释放强引用；`onStop` 不再清空注册表，避免同一模块实例重启后已注册的线程池静默失去监控

## 默认配置

| 配置 | 默认 |
|---|---:|
| monitor | 开 |
| thread count | 100 |
| duplicate name | 5 |
| interval | 30s |
| stack max | 4000 chars |
| `enableThreadPoolMonitor` | true；只扫描显式注册池 |
| `queueBacklogThreshold` | 100 |

## 线程与资源

通过 `ApmExecutors` scheduled background executor 串行采样。采样只读取线程数量/名称/状态，仅为连续 BLOCKED 的线程抓取堆栈（不抓全线程栈）；堆栈格式化仍可能产生分配，周期和阈值应按应用规模调优。

## 边界

- BLOCKED 不等于已经证明的死锁；代码没有构建 wait-for graph/cycle。
- 同名线程只是泄漏候选，不证明资源泄漏。
- 不 Hook 任意 Executor；宿主显式注册，`unregister` 释放强引用，`onStop` 保留注册表以便重启后继续监控。
- 单凭线程存活时长不能证明 leak，因此不提供基于存活时间的通用线程泄漏开关。

## 测试

Config、数量/同名/BLOCKED 分类及真实 ThreadPoolExecutor queue snapshot 有测试；大规模线程开销和死锁根因仍需设备/系统 trace。
