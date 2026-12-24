package com.apm.storage

import com.apm.model.ApmEvent
import com.apm.model.ApmEventKind
import com.apm.model.ApmSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * FileEventStore 单元测试（Robolectric 提供应用私有目录）。
 * 验证环形缓冲、文件持久化、跨实例重载与清空。
 */
@RunWith(RobolectricTestRunner::class)
class FileEventStoreTest {

    /** 追加的事件以单行 line protocol 落盘，readRecent 最新在前。 */
    @Test
    fun `append persists one line per event and readRecent returns newest first`() {
        val context = RuntimeEnvironment.getApplication()
        val store = FileEventStore(context)

        appendNamed(store, "e1", "e2", "e3")

        val recent = store.readRecent(10)
        assertEquals(listOf("e3", "e2", "e1"), recent.map(::eventName))
        val persisted = eventFile(context).readLines()
        // 环形缓冲按行分割：每条事件恰好占一行，line protocol 自身不得含换行
        assertEquals(recent.size, persisted.size)
        assertEquals(recent, persisted.reversed())
    }

    /** 超过 maxLines 后内存环形缓冲淘汰最旧事件，周期性重写同步裁剪文件。 */
    @Test
    fun `ring buffer evicts the oldest lines beyond maxLines`() {
        val context = RuntimeEnvironment.getApplication()
        val store = FileEventStore(context, maxLines = SMALL_RING_CAPACITY)

        appendNamed(store, "e1", "e2", "e3", "e4", "e5")
        assertEquals(listOf("e5", "e4", "e3"), store.readRecent().map(::eventName))

        // 文件重写按追加次数触发；再追加到恰好满一个重写周期后，文件只剩环形缓冲内的行
        val untilRewrite = FILE_REWRITE_INTERVAL - INITIAL_APPEND_COUNT
        for (index in 1..untilRewrite) {
            appendNamed(store, "bulk$index")
        }
        val persisted = eventFile(context).readLines()
        assertEquals(SMALL_RING_CAPACITY, persisted.size)
        assertEquals(store.readRecent(), persisted.reversed())
    }

    /** 新实例在首次访问时从文件尾部重载最近 maxLines 行。 */
    @Test
    fun `new instance reloads the most recent lines from the file`() {
        val context = RuntimeEnvironment.getApplication()
        appendNamed(FileEventStore(context), "e1", "e2", "e3")

        val reloaded = FileEventStore(context, maxLines = SMALL_RING_CAPACITY - 1)

        assertEquals(listOf("e3", "e2"), reloaded.readRecent().map(::eventName))
    }

    /** clear 同时清空内存与文件，之后 readRecent 为空。 */
    @Test
    fun `clear truncates memory and the backing file`() {
        val context = RuntimeEnvironment.getApplication()
        val store = FileEventStore(context)
        appendNamed(store, "e1", "e2")
        assertTrue(eventFile(context).length() > 0L)

        store.clear()

        assertTrue(store.readRecent().isEmpty())
        assertEquals(0L, eventFile(context).length())
    }

    /** 非正数 limit 不返回任何行；无参调用使用接口默认 limit。 */
    @Test
    fun `readRecent rejects non positive limits and supports the default limit`() {
        val context = RuntimeEnvironment.getApplication()
        val store = FileEventStore(context)
        appendNamed(store, "e1", "e2")

        assertTrue(store.readRecent(0).isEmpty())
        assertTrue(store.readRecent(-1).isEmpty())
        assertEquals(listOf("e2", "e1"), store.readRecent().map(::eventName))
    }

    /** 追加若干带名称的测试事件。 */
    private fun appendNamed(store: FileEventStore, vararg names: String) {
        for (name in names) {
            store.append(testEvent(name))
        }
    }

    /** 从 line protocol 中取回事件名称（`name=<值>|`，字段值不带引号）。 */
    private fun eventName(line: String): String = line.substringAfter("name=").substringBefore('|')

    /** 事件文件路径，与 FileEventStore 的常量保持一致。 */
    private fun eventFile(context: android.content.Context): File =
        File(context.filesDir, "apm/events.log")

    /** 构造一个最小 METRIC 事件。 */
    private fun testEvent(name: String): ApmEvent = ApmEvent(
        module = "test",
        name = name,
        kind = ApmEventKind.METRIC,
        severity = ApmSeverity.INFO,
        processName = "com.test",
        threadName = "main",
        fields = mapOf("key" to "value")
    )

    companion object {
        /** 小环形缓冲容量，便于用少量事件触发淘汰。 */
        private const val SMALL_RING_CAPACITY = 3

        /** 淘汰测试在触发重写前先追加的事件数。 */
        private const val INITIAL_APPEND_COUNT = 5

        /** FileEventStore 每多少次追加重写一次文件。 */
        private const val FILE_REWRITE_INTERVAL = 50
    }
}
