import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Keys and URLs live in local.properties (not committed). See README.md.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun localString(name: String, default: String = ""): String =
    "\"" + localProps.getProperty(name, default).replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "au.trainplanner.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "au.trainplanner.app"
        minSdk = 26
        targetSdk = 35
        // GitHub builds pass the run number, so each test release installs over the last one.
        versionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("APP_VERSION_NAME") ?: "0.1.0"

        buildConfigField("String", "TRANSPORT_VIC_API_KEY", localString("transportVicApiKey"))
        buildConfigField(
            "String",
            "GTFS_SCHEDULE_URL",
            localString(
                "gtfsScheduleUrl",
                "https://opendata.transport.vic.gov.au/dataset/3f4e292e-7f8a-4ffe-831f-1953be0fe448/" +
                    "resource/8af7737c-5c9e-4022-aa98-911aa04370a7/download/gtfs.zip",
            ),
        )
        buildConfigField("String", "GTFSR_TRIP_UPDATES_URL", localString("gtfsrTripUpdatesUrl"))
    }

    // The map library is 10-13 MB of native code per CPU type, so build one APK per type
    // (app-arm64-v8a-release.apk for most phones, x86_64 for the emulator) and compress it.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }
    packaging {
        jniLibs.useLegacyPackaging = true
    }

    // GitHub builds sign with a fixed test key (repository secrets), so updates install over
    // each other on a phone. Local builds use the debug key.
    val ciKeystore = System.getenv("ANDROID_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (ciKeystore != null) {
            create("ci") {
                storeFile = ciKeystore
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "trainplanner"
                keyPassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed so the faster release build installs from a file. Use a real upload key
            // instead before publishing to a store.
            signingConfig = signingConfigs.getByName(if (ciKeystore != null) "ci" else "debug")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

ksp {
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(project(":gtfs"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.gtfs.realtime.bindings)
    implementation(libs.maplibre.android)

    testImplementation(libs.junit)
}
