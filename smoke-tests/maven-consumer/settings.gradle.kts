val apmRepositoryPath = providers.gradleProperty("apmRepositoryPath").orNull

pluginManagement {
    val apmPluginRepositoryPath = providers.gradleProperty("apmRepositoryPath").orNull
    val apmPluginVersion = providers.gradleProperty("apmVersion").orNull
        ?: Regex("""^apm\s*=\s*"([^"]+)"\s*$""", RegexOption.MULTILINE)
            .find(file("../../gradle/libs.versions.toml").readText())
            ?.groupValues
            ?.get(1)
        ?: error("Unable to resolve apm version from ../../gradle/libs.versions.toml")
    repositories {
        if (apmPluginRepositoryPath != null) {
            // Use exclusiveContent so missing plugin/marker artifacts fail closed instead of querying upstream repos.
            exclusiveContent {
                forRepository {
                    maven {
                        name = "androidApmReleaseCandidate"
                        url = uri(file(apmPluginRepositoryPath))
                    }
                }
                filter {
                    includeGroup("com.apm.slow-method")
                    includeGroup("com.apm")
                }
            }
        } else {
            mavenLocal()
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        id("com.apm.slow-method") version apmPluginVersion
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (apmRepositoryPath != null) {
            exclusiveContent {
                forRepository {
                    maven {
                        name = "androidApmReleaseCandidate"
                        url = uri(file(apmRepositoryPath))
                    }
                }
                filter {
                    includeGroup("com.apm")
                }
            }
        } else {
            mavenLocal()
        }
        google()
        mavenCentral()
    }
    versionCatalogs {
        // 复用主仓库的版本目录，消除 AGP/Kotlin 版本的硬编码重复
        create("libs") {
            from(files("../../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "android-apm-maven-consumer"
