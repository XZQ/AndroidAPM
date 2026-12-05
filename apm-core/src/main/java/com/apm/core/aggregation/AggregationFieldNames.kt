package com.apm.core.aggregation

/**
 * 聚合输出字段名与统计后缀的唯一来源。
 *
 * [EventAggregator] 用它识别保留维度，[AggregatedEvent.toApmEvent] 用它生成输出字段；
 * 两处共用同一组常量可避免保留名检查与实际输出字段漂移。
 */
internal object AggregationFieldNames {
    /** 窗口内事件总数。 */
    const val COUNT = "count"
    /** 聚合窗口起始时间戳（毫秒）。 */
    const val WINDOW_START_MS = "window_start_ms"
    /** 聚合窗口结束时间戳（毫秒）。 */
    const val WINDOW_END_MS = "window_end_ms"
    /** 中位数后缀。 */
    const val P50_SUFFIX = "_p50"
    /** P90 后缀。 */
    const val P90_SUFFIX = "_p90"
    /** P99 后缀。 */
    const val P99_SUFFIX = "_p99"
    /** 最小值后缀。 */
    const val MIN_SUFFIX = "_min"
    /** 最大值后缀。 */
    const val MAX_SUFFIX = "_max"
    /** 总和后缀。 */
    const val SUM_SUFFIX = "_sum"
    /** 样本数后缀。 */
    const val SAMPLE_COUNT_SUFFIX = "_sample_count"
    /** 聚合事件名后缀。 */
    const val AGGREGATED_NAME_SUFFIX = "_aggregated"

    /** 生成后缀不得覆盖非数值维度。 */
    val STAT_SUFFIXES = listOf(
        P50_SUFFIX,
        P90_SUFFIX,
        P99_SUFFIX,
        MIN_SUFFIX,
        MAX_SUFFIX,
        SUM_SUFFIX,
        SAMPLE_COUNT_SUFFIX
    )

    /** 描述聚合窗口的固定字段。 */
    val WINDOW_FIELD_NAMES = setOf(COUNT, WINDOW_START_MS, WINDOW_END_MS)
}
