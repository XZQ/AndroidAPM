import com.android.build.api.dsl.LibraryExtension
import kotlinx.validation.KotlinApiBuildTask
import kotlinx.validation.KotlinApiCompareTask
import org.gradle.api.component.SoftwareComponent
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

plugins {
    // 统一走 version catalog 的插件别名，激活 libs.versions.toml 的 [plugins] 配置
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.androidx.benchmark) apply false
    alias(libs.plugins.binary.compatibility.validator)
    // 发布元数据、候选/外部仓库与可选签名统一由 build-logic 的 convention plugin 提供，
    // 与 apm-plugin included build 共用同一份策略。
    id("com.apm.release-publish") apply false
}

group = "com.apm"
// Single source: gradle/libs.versions.toml [versions].apm, shared with the apm-plugin included build.
version = libs.versions.apm.get()

apiValidation {
    ignoredProjects.addAll(listOf("apm-benchmark", "apm-sample-app"))
}

subprojects {
    group = rootProject.group
    version = rootProject.version

    if (name != "apm-benchmark") pluginManager.withPlugin("com.android.library") {
        extensions.configure<LibraryExtension>("android") {
            defaultConfig {
                consumerProguardFiles(rootProject.file("consumer-rules.pro"))
            }
            publishing {
                singleVariant("release") {
                    withSourcesJar()
                }
            }
        }

        pluginManager.apply("com.apm.release-publish")

        extensions.configure<PublishingExtension>("publishing") {
            publications {
                register<MavenPublication>("release") {
                    groupId = project.group.toString()
                    artifactId = project.name
                    version = project.version.toString()
                }
            }
        }

        components.configureEach {
            if (name == "release") {
                val releaseComponent: SoftwareComponent = this
                extensions.configure<PublishingExtension>("publishing") {
                    publications.named<MavenPublication>("release") {
                        from(releaseComponent)
                    }
                }
            }
        }

        // AGP 9 内置 Kotlin 不再应用旧 `kotlin-android` 插件 ID，而 BCV 0.18.2 仅监听 `kotlin-android`；
        // 显式将已发布 Android Library 的 Release classes.jar 接入 apiBuild/apiCheck/apiDump，
        // 防止 22 个 Android 模块与 apm-bundle 在 ABI 门禁中被静默跳过。
        dependencies.add(
            "bcv-rt-jvm-cp",
            "org.jetbrains.kotlin:kotlin-metadata-jvm:${libs.versions.kotlin.get()}",
        )
        val apiBuild = tasks.register<KotlinApiBuildTask>("apiBuild") {
            dependsOn("bundleLibRuntimeToJarRelease")
            inputJar.set(
                layout.buildDirectory.file(
                    "intermediates/runtime_library_classes_jar/release/bundleLibRuntimeToJarRelease/classes.jar",
                ),
            )
            outputApiFile.set(layout.buildDirectory.file("api/${project.name}.api"))
            runtimeClasspath.from(configurations.named("bcv-rt-jvm-cp-resolver"))
        }
        val apiCheck = tasks.register<KotlinApiCompareTask>("apiCheck") {
            group = "verification"
            description = "Checks signatures of public API against the golden value in API folder for ${project.name}"
            projectApiFile.set(layout.projectDirectory.file("api/${project.name}.api"))
            generatedApiFile.set(apiBuild.flatMap { it.outputApiFile })
        }
        tasks.register("apiDump") {
            group = "other"
            description = "Syncs API from build dir to api/ dir for ${project.name}"
            val generated = apiBuild.flatMap { it.outputApiFile }
            val target = layout.projectDirectory.file("api/${project.name}.api")
            inputs.files(generated)
            outputs.file(target)
            doLast {
                val sourceFile = generated.get().asFile
                val targetFile = target.asFile
                targetFile.parentFile.mkdirs()
                if (sourceFile.exists()) {
                    sourceFile.copyTo(targetFile, overwrite = true)
                } else {
                    targetFile.writeText("")
                }
            }
        }
        tasks.named("check") {
            dependsOn(apiCheck)
        }
    }

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension>("java") {
            withSourcesJar()
        }
        pluginManager.apply("com.apm.release-publish")
        extensions.configure<PublishingExtension>("publishing") {
            publications {
                register<MavenPublication>("release") {
                    groupId = project.group.toString()
                    artifactId = project.name
                    version = project.version.toString()
                }
            }
        }
        components.configureEach {
            if (name == "java") {
                val javaComponent: SoftwareComponent = this
                extensions.configure<PublishingExtension>("publishing") {
                    publications.named<MavenPublication>("release") {
                        from(javaComponent)
                    }
                }
            }
        }
    }
}
