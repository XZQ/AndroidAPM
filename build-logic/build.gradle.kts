// 编译 precompiled script 约定插件：com.apm.android-library（Android library 公共配置）
// 与 com.apm.release-publish（POM/仓库/签名发布策略）。
plugins {
    `kotlin-dsl`
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    // AGP 与 KGP 需要出现在 convention plugin 的编译类路径上，版本取自共享 version catalog
    implementation("com.android.tools.build:gradle:${libs.versions.agp.get()}")
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:${libs.versions.kotlin.get()}")
}
