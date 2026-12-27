# apm-otel-exporter 模块

> 同步日期：2026-12-27

## 真实边界

该模块是无 OTel SDK 依赖的数据映射层，不是网络 exporter。它把 `ApmEvent` 转成宿主可继续转换的 `Map<String, Any?>`；配置中的 endpoint 只作为 metadata 附加，不会创建 OTLP client。

## 路由

`OtelEventBridge.export`：

- ALERT -> `OtelSpanExporter.toSpanData`（当 exportSpans）
- METRIC -> `OtelMetricExporter.toMetricData`（当 exportMetrics）
- FILE -> 没有专门 signal；可通过通用 Log 输出
- 所有 kind -> LogRecord-compatible Map（当 exportLogs）

`exportBatch` 合并每个事件的 spans/metrics/logs，不丢中间 log；兼容属性 `log` 返回最后一条。Resource 属性在构造时预计算一次（config 不可变），不逐信号重建。Log body 有界：最多 32 个字段、单值 200 字符、总长 4000 字符，避免超大字段撑爆 LogRecord。

## 映射内容

Span/Metric/Log 带：

- service/resource attributes
- module/name/kind/severity/priority
- process/thread/scene/foreground
- fields/globalContext（`context.*`）/extras
- timestamp/duration/status（按 signal 可用字段）
- collectorEndpoint metadata（Span/Metric/Log 统一携带）

当事件没有 trace/span id 时，Span exporter 基于事件稳定 `eventId` 生成本地 ID：traceId 为 `SHA-256(eventId)` 前 16 字节、spanId 为 `SHA-256("span:" + eventId)` 前 8 字节的小写十六进制。重复导出同一事件得到相同 ID；不同事件即使来自同一 module/同一毫秒也不会被合并进同一条 trace；traceId 与 spanId 互不派生。这不等于分布式上下文传播。

OTel 数值必须有限：Metric 数据点只对有限数值生成 Gauge，宿主 `Double.NaN`/`Infinity`、可解析为非有限值的字符串（`"NaN"`、`"Infinity"`、`1e400`）以及溢出的大 `BigInteger`/`BigDecimal` 都被跳过；Span attribute 中的非有限 `Float`/`Double` 降级为其字面字符串（`"NaN"`/`"Infinity"`），既不静默丢字段也不直传非法数值。

## 默认配置

| 配置 | 默认 |
|---|---:|
| enabled | true |
| service name | `android-apm` |
| endpoint | 空 |
| spans/metrics/logs | 全开 |
| resource attributes | 空 |

## 宿主集成

```kotlin
val bridge = OtelEventBridge(OtelConfig(serviceName = "my-app"))
val mapped = bridge.export(event)

// 宿主负责把 mapped 转成自己的 OTel SDK Span/Metric/Log 对象并发送。
```

## 边界

- 不依赖 OTel SDK。
- 不发送 OTLP HTTP/gRPC。
- 不管理 BatchSpanProcessor、MetricReader、LogRecordProcessor。
- 不注入/提取 W3C trace headers。
- codec v3/v4 重放会恢复受支持标量类型；legacy v1/v2 行仍可能提供 String，宿主映射层需要兼容 schema/coercion。

## 测试

`OtelSpanExporterTest`, `OtelMetricExporterTest`, `OtelEventBridgeTest` 覆盖 signal 路由、resource、batch log 保留和配置开关。
