import com.android.build.api.dsl.LibraryExtension
import kotlinx.validation.KotlinApiBuildTask
import kotlinx.validation.KotlinApiCompareTask
import org.gradle.api.component.SoftwareComponent
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.plugins.signing.SigningExtension

plugins {
    // 统一走 version catalog 的插件别名，激活 libs.versions.toml 的 [plugins] 配置
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.androidx.benchmark) apply false
    alias(libs.plugins.binary.compatibility.validator)
}

group = "com.apm"
// Single source: gradle/libs.versions.toml [versions].apm, shared with the apm-plugin included build.
version = libs.versions.apm.get()

val releaseRepositoryPath = providers.gradleProperty("apmReleaseRepository")
    .orElse(
        layout.buildDirectory.dir("release-candidate/repository")
            .map { it.asFile.absolutePath },
    )
val requireReleaseSigning = providers.gradleProperty("apmRequireSigning")
    .map(String::toBoolean)
    .orElse(false)
val hasSigningKey = providers.gradleProperty("signing.keyId").isPresent ||
    !System.getenv("SIGNING_KEY").isNullOrBlank()
val externalReleaseRepositoryUrl = providers.gradleProperty("apmExternalRepositoryUrl")
    .orElse(providers.environmentVariable("APM_RELEASE_REPOSITORY_URL"))
    .orNull
val externalReleaseRepositoryUsername = providers.gradleProperty("apmExternalRepositoryUsername")
    .orElse(providers.environmentVariable("APM_RELEASE_REPOSITORY_USERNAME"))
    .orNull
val externalReleaseRepositoryPassword = providers.environmentVariable(
    "APM_RELEASE_REPOSITORY_PASSWORD",
).orNull

if (requireReleaseSigning.get() && !hasSigningKey) {
    throw GradleException(
        "apmRequireSigning=true requires signing.keyId Gradle properties or " +
            "SIGNING_KEY/SIGNING_PASSWORD environment variables.",
    )
}
if (externalReleaseRepositoryUrl != null) {
    require(externalReleaseRepositoryUrl.startsWith("https://")) {
        "External release repository URLs must use HTTPS."
    }
    require(
        !externalReleaseRepositoryUsername.isNullOrBlank() &&
            !externalReleaseRepositoryPassword.isNullOrBlank(),
    ) {
        "External release publishing requires repository username and password."
    }
    require(hasSigningKey) {
        "External release publishing requires PGP signing configuration."
    }
}

apiValidation {
    ignoredProjects.addAll(listOf("apm-benchmark", "apm-sample-app"))
}

/** 项目主页地址，写入所有发布产物的 POM。 */
val projectUrl = "https://github.com/XZQ/AndroidAPM"

/** Git SCM 连接串，写入 POM 的 scm 段。 */
val projectScmConnection = "scm:git:git://github.com/XZQ/AndroidAPM.git"

/**
 * 为一个 Maven 发布产物填充 Maven Central 要求的 POM 元数据
 * （name/description/url/license/developer/scm）。
 */
fun MavenPublication.configureApmPom(moduleName: String) {
    pom {
        name.set(moduleName)
        description.set("AndroidAPM $moduleName module, part of a modular Android application performance monitoring SDK")
        url.set(projectUrl)
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("XZQ")
                name.set("XZQ")
            }
        }
        scm {
            url.set(projectUrl)
            connection.set(projectScmConnection)
            developerConnection.set(projectScmConnection)
        }
    }
}

subprojects {
    group = rootProject.group
    version = rootProject.version

    // 对所有应用了 maven-publish 的模块统一补 POM 元数据与可选签名
    pluginManager.withPlugin("maven-publish") {
        extensions.configure<PublishingExtension>("publishing") {
            publications.withType<MavenPublication>().configureEach {
                // 每个发布产物都带上完整 POM 元数据，满足 Maven Central 校验
                configureApmPom(this@subprojects.name)
            }
            repositories {
                maven {
                    name = "releaseCandidate"
                    url = uri(releaseRepositoryPath.get())
                }
                if (externalReleaseRepositoryUrl != null) {
                    maven {
                        name = "externalRelease"
                        url = uri(externalReleaseRepositoryUrl)
                        credentials {
                            username = externalReleaseRepositoryUsername
                            password = externalReleaseRepositoryPassword
                        }
                    }
                }
            }
        }

        // 仅当存在签名配置（gradle 属性或环境变量）时才启用签名，
        // 本地开发与无密钥 CI 的 publishToMavenLocal 不受影响
        if (hasSigningKey) {
            pluginManager.apply("signing")
            extensions.configure<SigningExtension>("signing") {
                val inMemoryKey = System.getenv("SIGNING_KEY")
                if (inMemoryKey != null) {
                    // CI 场景：从环境变量注入内存中的 PGP 私钥
                    useInMemoryPgpKeys(inMemoryKey, System.getenv("SIGNING_PASSWORD"))
                }
                sign(extensions.getByType(PublishingExtension::class.java).publications)
            }
        }
    }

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

        pluginManager.apply("maven-publish")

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
        pluginManager.apply("maven-publish")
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
