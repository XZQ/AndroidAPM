plugins {
    id("org.jetbrains.kotlin.jvm") version libs.versions.kotlin
    alias(libs.plugins.binary.compatibility.validator)
    // 发布元数据、候选/外部仓库与可选签名由共享 convention plugin 提供，与主构建同一份策略。
    id("com.apm.release-publish")
    `java-gradle-plugin`
}

group = "com.apm"
// Single source: ../gradle/libs.versions.toml [versions].apm, shared with the root build.
version = libs.versions.apm.get()

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

java {
    withSourcesJar()
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    implementation("com.android.tools.build:gradle:${libs.versions.agp.get()}")
    implementation(libs.asm)
    implementation(libs.asm.commons)
    implementation(kotlin("stdlib"))
    testImplementation(libs.junit)
}

gradlePlugin {
    plugins {
        create("apmSlowMethod") {
            id = "com.apm.slow-method"
            implementationClass = "com.apm.plugin.ApmSlowMethodPlugin"
        }
    }
}
