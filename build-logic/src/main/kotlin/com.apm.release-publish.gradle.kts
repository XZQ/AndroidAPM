// Shared release publishing for every AndroidAPM Gradle root: POM metadata, candidate/external
// repositories, and optional PGP signing. The root subprojects and the apm-plugin included build
// both apply it so the ~50 lines of signing/repository policy live in one place.

import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.plugins.signing.SigningExtension

plugins {
    `maven-publish`
    `signing`
}

val projectUrl = "https://github.com/XZQ/AndroidAPM"
val projectScmConnection = "scm:git:git://github.com/XZQ/AndroidAPM.git"

val releaseRepositoryPath = providers.gradleProperty("apmReleaseRepository")
    .orElse(
        rootProject.layout.buildDirectory.dir("release-candidate/repository")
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
        val inMemoryKey = System.getenv("SIGNING_KEY")
        if (inMemoryKey != null) {
            // CI injects the PGP key pair through environment variables.
            useInMemoryPgpKeys(inMemoryKey, System.getenv("SIGNING_PASSWORD"))
        }
        sign(extensions.getByType(PublishingExtension::class.java).publications)
    }
}
