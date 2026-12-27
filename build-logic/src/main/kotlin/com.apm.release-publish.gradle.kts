// Shared release publishing for every AndroidAPM Gradle root: POM metadata, candidate/external
// repositories, and optional PGP signing. The root subprojects and the apm-plugin included build
// both apply it so the ~50 lines of signing/repository policy live in one place.

import java.io.File
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.plugins.signing.SigningExtension

plugins {
    `maven-publish`
    `signing`
}

val projectUrl = "https://github.com/XZQ/AndroidAPM"
val projectScmConnection = "scm:git:git://github.com/XZQ/AndroidAPM.git"

// Both the root build and the included apm-plugin build resolve to the same repository root
// candidate directory when -PapmReleaseRepository is omitted.
val repositoryRootDir = if (rootProject.projectDir.name == "apm-plugin") {
    rootProject.projectDir.parentFile
} else {
    rootProject.projectDir
}
val releaseRepositoryPath = providers.gradleProperty("apmReleaseRepository")
    .orElse(File(repositoryRootDir, "build/release-candidate/repository").absolutePath)
val requireReleaseSigning = providers.gradleProperty("apmRequireSigning")
    .map(String::toBoolean)
    .orElse(false)
val inMemorySigningKey = providers.environmentVariable("SIGNING_KEY")
    .orNull
    ?.takeIf(String::isNotBlank)
val inMemorySigningPassword = providers.environmentVariable("SIGNING_PASSWORD").orNull
val hasSigningKey = providers.gradleProperty("signing.keyId").isPresent ||
    inMemorySigningKey != null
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

extensions.configure<PublishingExtension>("publishing") {
    publications.withType<MavenPublication>().configureEach {
        // Derived lazily: artifactId of plugin publications is only known after their creation.
        val displayName = providers.provider {
            val artifactId = artifactId.takeIf { it.isNotBlank() } ?: name
            if (artifactId.endsWith(".gradle.plugin")) "$artifactId Gradle plugin marker" else artifactId
        }
        pom {
            name.set(displayName)
            description.set(
                displayName.map {
                    "AndroidAPM $it, part of a modular Android application " +
                        "performance monitoring SDK"
                },
            )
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

// Sign only when a key is configured: local development and keyless CI publishToMavenLocal stay unsigned.
if (hasSigningKey) {
    extensions.configure<SigningExtension>("signing") {
        if (inMemorySigningKey != null) {
            // CI injects the PGP key pair through environment variables; blank SIGNING_KEY falls back to keyring.
            useInMemoryPgpKeys(inMemorySigningKey, inMemorySigningPassword)
        }
        sign(extensions.getByType(PublishingExtension::class.java).publications)
    }
}
