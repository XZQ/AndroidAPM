package com.apm.io

import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NativeIoHook 与 JNI 层（apm_io_jni.c）之间的方法契约测试。
 *
 * JNI 侧通过 GetStaticMethodID 查找回调方法，任何把回调改回实例方法、
 * 改名或改签名的重构都会让 JNI_OnLoad 失败并使 Native Hook 静默降级，
 * 因此用反射在 JVM 测试中锁定该契约；同时锁定 R8 消费规则与字节码可见性的一致性。
 */
class NativeIoHookJniContractTest {

    /** 验证 onNativeIoEvent 以 (String, String, long, long, boolean) 的静态方法形式存在。 */
    @Test
    fun onNativeIoEventIsStaticWithExpectedSignature() {
        val method = callbackMethod()

        // GetStaticMethodID 只接受静态方法
        assertTrue(
            "onNativeIoEvent must be static for JNI GetStaticMethodID lookup",
            Modifier.isStatic(method.modifiers)
        )
    }

    /**
     * consumer-rules.pro 的 keep 规则必须能命中字节码里的回调。
     *
     * Kotlin `@JvmStatic private` companion 回调编译为 `private static`；规则若写 `public static`
     * 则不命中，R8 会在压缩宿主中移除该唯一 JNI 入口并让 Native Hook 静默降级。
     */
    @Test
    fun consumerKeepRuleMatchesBytecodeVisibility() {
        val method = callbackMethod()
        val memberLine = consumerRuleMembers(CLASS_NAME).single { it.contains(JNI_CALLBACK_NAME) }
        val requiresPublic = memberLine.trimStart().startsWith("public ")

        assertEquals(
            "consumer-rules.pro visibility qualifier must match the static JNI callback visibility",
            Modifier.isPublic(method.modifiers),
            requiresPublic
        )
        assertTrue(memberLine.contains("static"))
    }

    /** Resolves the reflected callback with the exact JNI signature. */
    private fun callbackMethod(): Method = NativeIoHook::class.java.getDeclaredMethod(
        JNI_CALLBACK_NAME,
        String::class.java,
        String::class.java,
        Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType,
        Boolean::class.javaPrimitiveType
    )

    /** Returns the member specification lines of one `-keep class <className> { ... }` block. */
    private fun consumerRuleMembers(className: String): List<String> {
        val lines = locateConsumerRules().readLines()
        val header = lines.indexOfFirst { it.trim() == "-keep class $className {" }
        assertTrue("consumer-rules.pro must keep $className by name", header >= 0)
        val members = ArrayList<String>()
        for (index in header + 1 until lines.size) {
            val trimmed = lines[index].trim()
            if (trimmed == "}") break
            if (trimmed.isNotEmpty()) members += trimmed
        }
        assertTrue("consumer-rules.pro keep block for $className must declare members", members.isNotEmpty())
        return members
    }

    /** Walks up from the test working directory to the repository root's consumer rules file. */
    private fun locateConsumerRules(): File {
        var directory: File? = File(".").absoluteFile
        while (directory != null) {
            val candidate = File(directory, CONSUMER_RULES_FILE_NAME)
            if (candidate.isFile) return candidate
            directory = directory.parentFile
        }
        throw AssertionError("unable to locate $CONSUMER_RULES_FILE_NAME from the test working directory")
    }

    companion object {
        /** JNI 层查找的回调方法名，须与 apm_io_jni.c 保持一致。 */
        private const val JNI_CALLBACK_NAME = "onNativeIoEvent"

        /** 被 keep 的宿主类名，须与 apm_io_jni.c 中 FindClass 的名称一致。 */
        private const val CLASS_NAME = "com.apm.io.NativeIoHook"

        /** 发布到 AAR 的消费方混淆规则文件名。 */
        private const val CONSUMER_RULES_FILE_NAME = "consumer-rules.pro"
    }
}
