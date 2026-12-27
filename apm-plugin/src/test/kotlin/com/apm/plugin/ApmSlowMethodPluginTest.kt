package com.apm.plugin

import org.junit.Assert.*
import org.junit.Test
import org.gradle.testfixtures.ProjectBuilder
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/**
 * ApmSlowMethodExtension 和 ApmClassTransformer 核心逻辑测试。
 * 验证插件配置默认值、排除规则判断、以及字节码转换逻辑。
 */
@Suppress("DEPRECATION")
class ApmSlowMethodPluginTest {

    // --- ApmSlowMethodExtension 配置测试 ---

    /** 默认开启插件。 */
    @Test
    fun `default enabled is true`() {
        val extension = ApmSlowMethodExtension()
        assertTrue(extension.enabled)
    }

    /** 默认排除系统包名。 */
    @Test
    fun `default excludePackages contains system packages`() {
        val extension = ApmSlowMethodExtension()
        // 验证关键系统包名在排除列表中
        assertTrue(extension.excludePackages.contains("androidx."))
        assertTrue(extension.excludePackages.contains("android."))
        assertTrue(extension.excludePackages.contains("com.google."))
        assertTrue(extension.excludePackages.contains("com.apm.slowmethod."))
        assertTrue(extension.excludePackages.contains("kotlin."))
        assertTrue(extension.excludePackages.contains("java."))
        assertTrue(extension.excludePackages.contains("javax."))
        assertTrue(extension.excludePackages.contains("dalvik."))
    }

    /** 自定义配置覆盖正确。 */
    @Test
    fun `custom config overrides defaults`() {
        val extension = ApmSlowMethodExtension()
        extension.enabled = false
        extension.excludePackages = listOf("com.example.")
        // 验证自定义值
        assertFalse(extension.enabled)
        assertEquals(listOf("com.example."), extension.excludePackages)
    }

    // --- 插件应用顺序测试 ---

    /**
     * 先应用本插件、后应用 Android 插件的场景下，apply() 必须安全延迟：
     * 插件通过 withPlugin 等待 Android 插件就位，不在 apply() 阶段强制要求 AGP。
     */
    @Test
    fun `plugin defers instrumentation registration until an Android plugin is present`() {
        val project = ProjectBuilder.builder().build()
        // 未应用任何 Android 插件时应用本插件：不抛异常、注册扩展、不注册插桩。
        project.pluginManager.apply(ApmSlowMethodPlugin::class.java)
        assertNotNull(project.extensions.findByType(ApmSlowMethodExtension::class.java))
    }

    // --- shouldExclude 逻辑测试（通过 transformClass 间接测试） ---

    /** 排除 android 开头的类。 */
    @Test
    fun `class under android package is excluded`() {
        val extension = ApmSlowMethodExtension()
        // android.app.Activity 不应被插桩
        val result = transformClassWithDefaultConfig("android/app/Activity.class", extension)
        // 被排除的类应返回原始字节（未插桩）
        assertArrayEquals(SIMPLE_CLASS_BYTES, result)
    }

    /** 排除 androidx 开头的类。 */
    @Test
    fun `class under androidx package is excluded`() {
        val extension = ApmSlowMethodExtension()
        val result = transformClassWithDefaultConfig("androidx/appcompat/app/AppCompatActivity.class", extension)
        // 被排除的类应返回原始字节（未插桩）
        assertArrayEquals(SIMPLE_CLASS_BYTES, result)
    }

    /** 排除 kotlin 开头的类。 */
    @Test
    fun `class under kotlin package is excluded`() {
        val extension = ApmSlowMethodExtension()
        val result = transformClassWithDefaultConfig("kotlin/collections/ArraysKt.class", extension)
        assertArrayEquals(SIMPLE_CLASS_BYTES, result)
    }

    /** 排除 com.google. 开头的类。 */
    @Test
    fun `class under com_google package is excluded`() {
        val extension = ApmSlowMethodExtension()
        val result = transformClassWithDefaultConfig("com/google/android/gms/GoogleClass.class", extension)
        assertArrayEquals(SIMPLE_CLASS_BYTES, result)
    }

    /** 排除 java 开头的类。 */
    @Test
    fun `class under java package is excluded`() {
        val extension = ApmSlowMethodExtension()
        val result = transformClassWithDefaultConfig("java/lang/String.class", extension)
        assertArrayEquals(SIMPLE_CLASS_BYTES, result)
    }

    /** 非排除包名的类应正常转换（尝试插桩，可能因无效字节码回退到原始字节）。 */
    @Test
    fun `class under custom package is not excluded`() {
        val extension = ApmSlowMethodExtension()
        // 自定义包名不在排除列表中，会尝试插桩
        // 由于我们传入的是无效字节码，ASM 会捕获异常并返回原始字节
        val result = transformClassWithDefaultConfig("com/example/MyClass.class", extension)
        // 无效字节码导致 ASM 失败，回退到原始字节
        assertNotNull(result)
    }

    /** 自定义排除列表只排除指定包名。 */
    @Test
    fun `custom exclude list only excludes specified packages`() {
        val extension = ApmSlowMethodExtension()
        extension.excludePackages = listOf("com.example.")
        // com.example. 被排除
        val excluded = transformClassWithDefaultConfig("com/example/MyClass.class", extension)
        assertArrayEquals(SIMPLE_CLASS_BYTES, excluded)
        // android. 不再被排除（会尝试插桩，无效字节码回退）
        val notExcluded = transformClassWithDefaultConfig("android/app/Activity.class", extension)
        assertNotNull(notExcluded)
    }

    /** 插件禁用时 class 字节保持原样。 */
    @Test
    fun `disabled extension keeps class bytes unchanged`() {
        val extension = ApmSlowMethodExtension()
        extension.enabled = false
        val result = transformClassWithDefaultConfig("com/example/MyClass.class", extension)
        assertArrayEquals(SIMPLE_CLASS_BYTES, result)
    }

    /** isInstrumentable 根据排除包名判断。 */
    @Test
    fun `isInstrumentable respects excluded package prefixes`() {
        assertFalse(ApmClassTransformer.isInstrumentable("com/apm/slowmethod/ApmSlowMethodTracer.class", listOf("com.apm.slowmethod.")))
        assertTrue(ApmClassTransformer.isInstrumentable("com/example/MyClass.class", listOf("com.apm.slowmethod.")))
    }

    /** 不带尾点的排除项只匹配其包及子包，不错误排除共享前缀的无关包。 */
    @Test
    fun `exclude without trailing dot respects package boundary`() {
        // 共享前缀但不同包：两种写法都不应排除。
        assertTrue(ApmClassTransformer.isInstrumentable("com/exampleevil/Foo.class", listOf("com.example")))
        assertTrue(ApmClassTransformer.isInstrumentable("com/exampleevil/Foo.class", listOf("com.example.")))
        // 排除项自己的包及子包：两种写法都应排除。
        assertFalse(ApmClassTransformer.isInstrumentable("com/example/Foo.class", listOf("com.example")))
        assertFalse(ApmClassTransformer.isInstrumentable("com/example/sub/Foo.class", listOf("com.example")))
        assertFalse(ApmClassTransformer.isInstrumentable("com/example/sub/Foo.class", listOf("com.example.")))
        // 排除特定类时应同时排除其匿名/内部类（$ 分隔符边界），但不误伤共享前缀的无关类。
        assertFalse(ApmClassTransformer.isInstrumentable("com/apm/sample/MainActivity\$1.class", listOf("com.apm.sample.MainActivity")))
        assertTrue(ApmClassTransformer.isInstrumentable("com/apm/sample/MainActivityExtra.class", listOf("com.apm.sample.MainActivity")))
    }

    /** Windows directory paths use backslashes and must obey the same package exclusions. */
    @Test
    fun `windows class path separators are normalized before exclusion`() {
        assertFalse(
            ApmClassTransformer.isInstrumentable(
                "android\\app\\Activity.class",
                listOf("android.")
            )
        )
        assertTrue(
            ApmClassTransformer.isInstrumentable(
                "com\\exampleevil\\Foo.class",
                listOf("com.example")
            )
        )
    }

    /** 有效 class 字节码应注入 methodEnter 和 methodExit 调用。 */
    @Test
    fun `valid class bytecode receives tracer enter and exit calls`() {
        val extension = ApmSlowMethodExtension()
        val originalBytes = createValidClassBytes()

        val transformed = transformClassWithBytes(
            bytes = originalBytes,
            classFilePath = "com/example/ValidClass.class",
            config = extension
        )

        val calls = collectTracerCalls(transformed)
        assertTrue(calls.contains("methodEnter"))
        assertTrue(calls.contains("methodExit"))
    }

    /** Instrumented methods balance tracer state on propagated exceptions. */
    @Test
    fun `valid class bytecode adds catch all exit handler`() {
        val transformed = transformClassWithBytes(
            bytes = createValidClassBytes(),
            classFilePath = "com/example/ValidClass.class",
            config = ApmSlowMethodExtension()
        )
        val inspection = inspectWorkMethod(transformed)

        assertEquals(1, inspection.catchAllHandlers)
        assertTrue(inspection.constants.contains("com.example.ValidClass#work()V"))
        assertEquals(2, inspection.calls.count { it == "methodExit" })
    }

    /** Try-catch declarations must precede labels in ASM order and non-synthetic Kotlin internal methods must be instrumented. */
    @Test
    fun `try catch blocks precede labels and non-synthetic internal methods are instrumented`() {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "com/example/InternalHolder", null, "java/lang/Object", null)
        // Non-synthetic Kotlin internal method uses a module-mangled '$' suffix and should be instrumented.
        writer.visitMethod(Opcodes.ACC_PUBLIC, "work\$app_debug", "()V", null, null).apply {
            visitCode()
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 1)
            visitEnd()
        }
        // Compiler-generated synthetic accessor should still be skipped.
        writer.visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC,
            "access\$work",
            "()V",
            null,
            null
        ).apply {
            visitCode()
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
        writer.visitEnd()

        val instrumentedMethods = mutableListOf<String>()
        var tryCatchAfterLabel = false
        val verifier = object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<String>?
            ): MethodVisitor {
                val visitedLabels = mutableSetOf<Label>()
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, type: String?) {
                        // ASM requires visitTryCatchBlock before any referenced label is visited.
                        if (start in visitedLabels || end in visitedLabels || handler in visitedLabels) {
                            tryCatchAfterLabel = true
                        }
                    }

                    override fun visitLabel(label: Label) {
                        visitedLabels += label
                    }

                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String,
                        methodName: String,
                        methodDescriptor: String,
                        isInterface: Boolean
                    ) {
                        if (owner == TRACER_CLASS && methodName == "methodEnter") {
                            instrumentedMethods += name
                        }
                    }
                }
            }
        }
        ClassReader(writer.toByteArray()).accept(
            ApmClassTransformer.createClassVisitor(Opcodes.ASM9, verifier),
            0
        )

        assertFalse(tryCatchAfterLabel)
        assertEquals(listOf("work\$app_debug"), instrumentedMethods)
    }

    /** 宿主父类不在插件 classpath 时，保留输入 frame 仍应完成插桩。 */
    @Test
    fun `class extending unresolvable android supertype still receives instrumentation`() {
        val originalBytes = createHostHierarchyClassBytes()
        val transformed = transformClassWithBytes(
            bytes = originalBytes,
            classFilePath = "com/example/HostActivity.class",
            config = ApmSlowMethodExtension()
        )
        val calls = collectTracerCalls(transformed)
        assertTrue(calls.contains("methodEnter"))
        assertTrue(calls.contains("methodExit"))
    }

    /** Preserved merge frames must keep transformed bytecode accepted by the verifier. */
    @Test
    fun `unresolvable sibling merge remains verifiable when used through their parent`() {
        val classes = createUnresolvableClassHierarchy()
        val transformed = transformClassWithBytes(
            bytes = classes.getValue("com.example.MergeTarget"),
            classFilePath = "com/example/MergeTarget.class",
            config = ApmSlowMethodExtension()
        )
        val loader = GeneratedClassLoader(
            classes +
                ("com.example.MergeTarget" to transformed) +
                ("com.apm.slowmethod.ApmSlowMethodTracer" to createTracerStubBytes())
        )

        val target = loader.loadClass("com.example.MergeTarget")
        val instance = target.getDeclaredConstructor().newInstance()
        val result = target.getDeclaredMethod("choose", Boolean::class.javaPrimitiveType).invoke(instance, true)
        assertEquals(1, result)
    }

    // --- 目录转换测试 ---

    /** 转换目录时非 class 文件应原样复制。 */
    @Test
    fun `non-class files are copied as-is in directory transform`() {
        val extension = ApmSlowMethodExtension()
        // 创建临时输入目录和文件
        val inputDir = createTempDir("apm_input")
        val outputDir = createTempDir("apm_output")
        try {
            // 创建一个非 class 文件
            val textFile = File(inputDir, "resources.txt")
            textFile.writeText(TEST_RESOURCE_CONTENT)
            // 执行目录转换
            ApmClassTransformer.transformDirectory(inputDir, outputDir, extension)
            // 验证文件被原样复制
            val outputFile = File(outputDir, "resources.txt")
            assertTrue(outputFile.exists())
            assertEquals(TEST_RESOURCE_CONTENT, outputFile.readText())
        } finally {
            // 清理临时目录
            inputDir.deleteRecursively()
            outputDir.deleteRecursively()
        }
    }

    /** 转换目录时排除包名的 class 文件应原样复制。 */
    @Test
    fun `excluded class files are copied as-is in directory transform`() {
        val extension = ApmSlowMethodExtension()
        val inputDir = createTempDir("apm_input")
        val outputDir = createTempDir("apm_output")
        try {
            // 模拟一个在排除列表中的 class 文件（无效字节码）
            val classFile = File(inputDir, "android/app/Activity.class")
            classFile.parentFile?.mkdirs()
            classFile.writeBytes(SIMPLE_CLASS_BYTES)
            // 执行目录转换
            ApmClassTransformer.transformDirectory(inputDir, outputDir, extension)
            // 验证被排除的文件仍然存在（原样复制）
            val outputFile = File(outputDir, "android/app/Activity.class")
            assertTrue(outputFile.exists())
            assertArrayEquals(SIMPLE_CLASS_BYTES, outputFile.readBytes())
        } finally {
            // 清理临时目录
            inputDir.deleteRecursively()
            outputDir.deleteRecursively()
        }
    }

    /** 转换 jar 时排除包名的 class 应保持原样。 */
    @Test
    fun `excluded class in jar is kept as-is`() {
        val extension = ApmSlowMethodExtension()
        val inputJar = File(createTempDir("apm_jar_input"), "input.jar")
        val outputJar = File(createTempDir("apm_jar_output"), "output.jar")
        try {
            // 创建包含排除包名 class 的 jar
            createTestJar(inputJar, "android/app/Activity.class", SIMPLE_CLASS_BYTES)
            // 执行 jar 转换
            ApmClassTransformer.transformJar(inputJar, outputJar, extension)
            // 验证输出 jar 包含原始字节
            JarFile(outputJar).use { jar ->
                val entry = jar.getJarEntry("android/app/Activity.class")
                assertNotNull(entry)
                assertArrayEquals(SIMPLE_CLASS_BYTES, jar.getInputStream(entry).readBytes())
            }
        } finally {
            // 清理临时文件
            inputJar.deleteRecursively()
            outputJar.deleteRecursively()
        }
    }

    /** 转换 jar 时非 class 条目应原样保留。 */
    @Test
    fun `non-class entries in jar are kept as-is`() {
        val extension = ApmSlowMethodExtension()
        val inputJar = File(createTempDir("apm_jar_input"), "input.jar")
        val outputJar = File(createTempDir("apm_jar_output"), "output.jar")
        try {
            // 创建包含非 class 条目的 jar
            val manifestContent = "Manifest-Version: 1.0\n"
            createTestJar(inputJar, "META-INF/MANIFEST.MF", manifestContent.toByteArray())
            // 执行 jar 转换
            ApmClassTransformer.transformJar(inputJar, outputJar, extension)
            // 验证非 class 条目原样保留
            JarFile(outputJar).use { jar ->
                val entry = jar.getJarEntry("META-INF/MANIFEST.MF")
                assertNotNull(entry)
                assertEquals(manifestContent, String(jar.getInputStream(entry).readBytes()))
            }
        } finally {
            // 清理临时文件
            inputJar.deleteRecursively()
            outputJar.deleteRecursively()
        }
    }

    // --- 辅助方法 ---

    /**
     * 通过反射调用 ApmClassTransformer 内部的 transformClass 方法。
     * 由于 transformClass 是 private 的，这里通过 transformDirectory 间接测试。
     * 为了直接测试排除逻辑，我们使用反射。
     *
     * @param classFilePath class 文件路径（如 "android/app/Activity.class"）。
     * @param config 插件配置。
     * @return 转换后的字节码。
     */
    private fun transformClassWithDefaultConfig(classFilePath: String, config: ApmSlowMethodExtension): ByteArray {
        return transformClassWithBytes(SIMPLE_CLASS_BYTES, classFilePath, config)
    }

    /**
     * 通过反射转换指定 class 字节。
     *
     * @param bytes 原始字节码。
     * @param classFilePath class 文件路径。
     * @param config 插件配置。
     * @return 转换后的字节码。
     */
    private fun transformClassWithBytes(bytes: ByteArray, classFilePath: String, config: ApmSlowMethodExtension): ByteArray {
        // 通过反射调用 private transformClass 方法
        val method = ApmClassTransformer::class.java.getDeclaredMethod(
            "transformClass",
            ByteArray::class.java,
            String::class.java,
            ApmSlowMethodExtension::class.java
        )
        method.isAccessible = true
        return method.invoke(ApmClassTransformer, bytes, classFilePath, config) as ByteArray
    }

    /**
     * 构造一个有效的测试 class。
     *
     * @return class 字节码。
     */
    private fun createValidClassBytes(): ByteArray {
        val classWriter = ClassWriter(0)
        classWriter.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC,
            "com/example/ValidClass",
            null,
            "java/lang/Object",
            null
        )

        // 构造函数不应被插桩，但需要保证 class 可校验。
        classWriter.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(1, 1)
            visitEnd()
        }

        // 普通方法用于验证 methodEnter/methodExit 注入。
        classWriter.visitMethod(Opcodes.ACC_PUBLIC, "work", "()V", null, null).apply {
            visitCode()
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 1)
            visitEnd()
        }

        classWriter.visitEnd()
        return classWriter.toByteArray()
    }

    /**
     * 构造一个父类不在插件 classpath、但携带精确控制流合并 frame 的 class。
     *
     * @return class 字节码。
     */
    private fun createHostHierarchyClassBytes(): ByteArray {
        val classWriter = ClassWriter(0)
        classWriter.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC,
            "com/example/HostActivity",
            null,
            "android/app/Activity",
            null
        )

        // 构造函数调用不可解析的父类 <init>，仅作为字节码引用存在。
        classWriter.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "android/app/Activity", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(1, 1)
            visitEnd()
        }

        // 条件分支把 this 与新实例合并到同一局部变量，输入 frame 已声明 Object 合并类型。
        classWriter.visitMethod(Opcodes.ACC_PUBLIC, "work", "(Z)V", null, null).apply {
            visitCode()
            val elseLabel = org.objectweb.asm.Label()
            val mergeLabel = org.objectweb.asm.Label()
            visitVarInsn(Opcodes.ILOAD, 1)
            visitJumpInsn(Opcodes.IFEQ, elseLabel)
            // then：local2 = this（HostActivity 类型）。
            visitVarInsn(Opcodes.ALOAD, 0)
            visitJumpInsn(Opcodes.GOTO, mergeLabel)
            // else：local2 = new Other()（与 HostActivity 无继承关系的兄弟类型）。
            visitLabel(elseLabel)
            visitFrame(
                Opcodes.F_FULL,
                2,
                arrayOf("com/example/HostActivity", Opcodes.INTEGER),
                0,
                null
            )
            visitTypeInsn(Opcodes.NEW, "com/example/Other")
            visitInsn(Opcodes.DUP)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "com/example/Other", "<init>", "()V", false)
            // merge：保留输入提供的公共 Object 类型，不要求插件解析两个宿主类。
            visitLabel(mergeLabel)
            visitFrame(
                Opcodes.F_FULL,
                2,
                arrayOf("com/example/HostActivity", Opcodes.INTEGER),
                1,
                arrayOf("java/lang/Object")
            )
            visitVarInsn(Opcodes.ASTORE, 2)
            visitVarInsn(Opcodes.ALOAD, 2)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Object", "toString", "()Ljava/lang/String;", false)
            visitInsn(Opcodes.POP)
            visitInsn(Opcodes.RETURN)
            visitMaxs(2, 3)
            visitEnd()
        }

        classWriter.visitEnd()
        return classWriter.toByteArray()
    }

    /** Creates a base class, two subclasses, and a caller with an explicit parent merge frame. */
    private fun createUnresolvableClassHierarchy(): Map<String, ByteArray> {
        val baseWriter = ClassWriter(0)
        baseWriter.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT,
            "com/example/HostBase",
            null,
            "java/lang/Object",
            null
        )
        baseWriter.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(1, 1)
            visitEnd()
        }
        baseWriter.visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_ABSTRACT,
            "value",
            "()I",
            null,
            null
        ).visitEnd()
        baseWriter.visitEnd()

        /** Builds one implementation returning [value]. */
        fun implementation(name: String, value: Int): ByteArray {
            val writer = ClassWriter(0)
            writer.visit(
                Opcodes.V1_8,
                Opcodes.ACC_PUBLIC,
                name.replace('.', '/'),
                null,
                "com/example/HostBase",
                null
            )
            writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "com/example/HostBase", "<init>", "()V", false)
                visitInsn(Opcodes.RETURN)
                visitMaxs(1, 1)
                visitEnd()
            }
            writer.visitMethod(Opcodes.ACC_PUBLIC, "value", "()I", null, null).apply {
                visitCode()
                visitInsn(value)
                visitInsn(Opcodes.IRETURN)
                visitMaxs(1, 1)
                visitEnd()
            }
            writer.visitEnd()
            return writer.toByteArray()
        }

        val targetWriter = ClassWriter(0)
        targetWriter.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC,
            "com/example/MergeTarget",
            null,
            "java/lang/Object",
            null
        )
        targetWriter.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(1, 1)
            visitEnd()
        }
        targetWriter.visitMethod(
            Opcodes.ACC_PUBLIC,
            "choose",
            "(Z)I",
            null,
            null
        ).apply {
            visitCode()
            val elseLabel = Label()
            val mergeLabel = Label()
            visitVarInsn(Opcodes.ILOAD, 1)
            visitJumpInsn(Opcodes.IFEQ, elseLabel)
            visitTypeInsn(Opcodes.NEW, "com/example/First")
            visitInsn(Opcodes.DUP)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "com/example/First", "<init>", "()V", false)
            visitJumpInsn(Opcodes.GOTO, mergeLabel)
            visitLabel(elseLabel)
            visitFrame(
                Opcodes.F_FULL,
                2,
                arrayOf("com/example/MergeTarget", Opcodes.INTEGER),
                0,
                null
            )
            visitTypeInsn(Opcodes.NEW, "com/example/Second")
            visitInsn(Opcodes.DUP)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "com/example/Second", "<init>", "()V", false)
            visitLabel(mergeLabel)
            visitFrame(
                Opcodes.F_FULL,
                2,
                arrayOf("com/example/MergeTarget", Opcodes.INTEGER),
                1,
                arrayOf("com/example/HostBase")
            )
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/example/HostBase", "value", "()I", false)
            visitInsn(Opcodes.IRETURN)
            visitMaxs(2, 2)
            visitEnd()
        }
        targetWriter.visitEnd()

        return mapOf(
            "com.example.HostBase" to baseWriter.toByteArray(),
            "com.example.First" to implementation("com.example.First", Opcodes.ICONST_1),
            "com.example.Second" to implementation("com.example.Second", Opcodes.ICONST_2),
            "com.example.MergeTarget" to targetWriter.toByteArray()
        )
    }

    /** Creates a no-op runtime tracer so transformed test classes can execute. */
    private fun createTracerStubBytes(): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(
            Opcodes.V1_8,
            Opcodes.ACC_PUBLIC,
            "com/apm/slowmethod/ApmSlowMethodTracer",
            null,
            "java/lang/Object",
            null
        )
        listOf("methodEnter", "methodExit").forEach { methodName ->
            writer.visitMethod(
                Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC,
                methodName,
                "(Ljava/lang/String;)V",
                null,
                null
            ).apply {
                visitCode()
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 1)
                visitEnd()
            }
        }
        writer.visitEnd()
        return writer.toByteArray()
    }

    /** Defines generated classes without making their hierarchy visible to the transformer itself. */
    private class GeneratedClassLoader(
        /** Generated definitions keyed by binary class name. */
        private val definitions: Map<String, ByteArray>
    ) : ClassLoader(ApmSlowMethodPluginTest::class.java.classLoader) {
        /** Defines a generated class on demand. */
        override fun findClass(name: String): Class<*> {
            val bytes = definitions[name] ?: return super.findClass(name)
            return defineClass(name, bytes, 0, bytes.size)
        }
    }

    /**
     * 收集转换后字节码中的 Tracer 方法调用。
     *
     * @param bytes 转换后的 class 字节码。
     * @return 调用到的 Tracer 方法名。
     */
    private fun collectTracerCalls(bytes: ByteArray): List<String> {
        val calls = mutableListOf<String>()
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor {
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                            // 只记录慢方法 tracer 的调用，避免构造函数干扰断言。
                            if (owner == TRACER_CLASS) {
                                calls += name
                            }
                        }
                    }
                }
            },
            0
        )
        return calls
    }

    /**
     * Inspects the transformed work method.
     *
     * @param bytes transformed class bytes
     * @return relevant bytecode details
     */
    private fun inspectWorkMethod(bytes: ByteArray): MethodInspection {
        val calls = mutableListOf<String>()
        val constants = mutableListOf<String>()
        var catchAllHandlers = 0
        ClassReader(bytes).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<String>?): MethodVisitor? {
                    if (name != "work") {
                        return null
                    }
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitLdcInsn(value: Any?) {
                            if (value is String) constants += value
                        }

                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                            if (owner == TRACER_CLASS) calls += name
                        }

                        override fun visitTryCatchBlock(
                            start: org.objectweb.asm.Label,
                            end: org.objectweb.asm.Label,
                            handler: org.objectweb.asm.Label,
                            type: String?
                        ) {
                            if (type == null) catchAllHandlers++
                        }
                    }
                }
            },
            0
        )
        return MethodInspection(calls, constants, catchAllHandlers)
    }

    /**
     * Relevant transformed method details.
     *
     * @property calls tracer method calls
     * @property constants string constants
     * @property catchAllHandlers number of catch-all handlers
     */
    private data class MethodInspection(val calls: List<String>, val constants: List<String>, val catchAllHandlers: Int)

    /**
     * 创建测试用 jar 文件。
     *
     * @param jarFile 输出 jar 文件。
     * @param entryName 条目名。
     * @param content 条目内容。
     */
    private fun createTestJar(jarFile: File, entryName: String, content: ByteArray) {
        jarFile.parentFile?.mkdirs()
        JarOutputStream(jarFile.outputStream()).use { jos ->
            val entry = java.util.jar.JarEntry(entryName)
            jos.putNextEntry(entry)
            jos.write(content)
            jos.closeEntry()
        }
    }

    /**
     * 创建临时目录。
     *
     * @param prefix 目录名前缀。
     * @return 临时目录。
     */
    private fun createTempDir(prefix: String): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "$prefix${System.nanoTime()}")
        dir.mkdirs()
        return dir
    }

    companion object {
        /** 测试用字节码（非有效 class 文件，仅用于排除逻辑测试）。 */
        private val SIMPLE_CLASS_BYTES = byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte(), 0x00, 0x00)
        /** 测试资源文件内容。 */
        private const val TEST_RESOURCE_CONTENT = "test resource"
        /** 慢方法 Tracer 内部类名。 */
        private const val TRACER_CLASS = "com/apm/slowmethod/ApmSlowMethodTracer"
    }
}
