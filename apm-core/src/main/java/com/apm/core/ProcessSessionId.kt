package com.apm.core

import java.util.UUID

/**
 * 进程级会话标识。
 *
 * 每个进程生命周期内生成一次并保持不变：同一进程的多次 Apm.init/stop 复用同一 ID。
 * 用于区分不同进程的事件与跨进程归属关联，不是每次初始化递增的会话号。
 *
 * 线程安全：sessionId 在类加载时确定，之后只读。
 */
object ProcessSessionId {

    /** 当前进程的会话 ID。格式：{processSeq}_{uuid_prefix}。 */
    private val sessionId: String = generateSessionId()

    /**
     * 获取当前进程的会话 ID。
     *
     * @return 会话 ID 字符串
     */
    fun get(): String = sessionId

    /**
     * 生成会话 ID。
     * 格式：{固定进程序列号}_{UUID 前 8 位}，保证全局唯一且可读。
     *
     * @return 格式化的会话 ID
     */
    private fun generateSessionId(): String {
        // 取 UUID 前 8 位，兼顾唯一性和可读性
        val uuidPrefix = UUID.randomUUID().toString().substring(UUID_PREFIX_START, UUID_PREFIX_END)
        return "${PROCESS_SEQUENCE}_${uuidPrefix}"
    }

    /** 进程序列号固定为 1：ID 每进程只生成一次，不存在同进程内递增。 */
    private const val PROCESS_SEQUENCE = 1L

    /** UUID 前 8 位的起始索引。 */
    private const val UUID_PREFIX_START = 0
    /** UUID 前 8 位的结束索引。 */
    private const val UUID_PREFIX_END = 8
}
