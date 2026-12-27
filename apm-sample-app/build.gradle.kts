plugins {
    alias(libs.plugins.android.application)
    id("com.apm.slow-method")
}

apmSlowMethod {
    // Exclude the A/B device-soak control bootstrap and driver so zero-SDK control runs never
    // load ApmSlowMethodTracer; interactive slow-method dogfooding remains instrumented via
    // SampleSlowMethodWorkload and LeakActivity.
    excludePackages = excludePackages + listOf(
        "com.apm.sample.SampleApplication",
        "com.apm.sample.MainActivity"
    )
}

java {
    // Gradle 可由兼容的新 JDK 启动，应用编译仍固定使用 Java 21 toolchain。
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

android {
    namespace = "com.apm.sample"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.apm.sample"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Override via -Papm.endpoint / -Papm.ingestKey when pointing at a live collector.
        // The path is required: HttpApmUploader posts to the endpoint as-is and the collector
        // only accepts event batches on POST /v1/events.
        val strictEndpoint = (project.findProperty("apm.endpoint") as String?)
            ?: "https://collector.example.com/v1/events"
        val ingestKey = (project.findProperty("apm.ingestKey") as String?) ?: ""
        val escapedEndpoint = strictEndpoint.replace("\\", "\\\\").replace("\"", "\\\"")
        val escapedIngestKey = ingestKey.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "APM_STRICT_ENDPOINT", "\"$escapedEndpoint\"")
        buildConfigField("String", "APM_INGEST_KEY", "\"$escapedIngestKey\"")
    }

    buildTypes {
        getByName("release") {
            // Dogfood R8 with the SDK consumer rules so keep-rule drift is caught at build time;
            // the debug build stays unminified for the device-soak control flow.
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(project(":apm-core"))
    implementation(project(":apm-memory"))
    implementation(project(":apm-crash"))
    implementation(project(":apm-anr"))
    implementation(project(":apm-launch"))
    implementation(project(":apm-network"))
    implementation(project(":apm-fps"))
    implementation(project(":apm-slow-method"))
    implementation(project(":apm-io"))
    implementation(project(":apm-thread-monitor"))
    implementation(project(":apm-battery"))
    implementation(project(":apm-sqlite"))
    implementation(project(":apm-webview"))
    implementation(project(":apm-ipc"))
    implementation(project(":apm-gc-monitor"))
    implementation(project(":apm-render"))
    implementation(project(":apm-trace"))
    implementation(project(":apm-otel-exporter"))
    implementation(libs.android.appcompat)
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.ext.junit.ktx)
    androidTestImplementation(libs.androidx.test.uiautomator)
    androidTestImplementation(libs.androidx.test.runner)
}
