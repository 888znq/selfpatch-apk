import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val verCode = (project.findProperty("verCode") as String?)?.toIntOrNull() ?: (System.currentTimeMillis() / 60000L).toInt()
val verName = (project.findProperty("verName") as String?) ?: "2.0.0-fastvoice"
val buildCommitSha = (project.findProperty("buildCommitSha") as String?)?.trim()
    ?: System.getenv("GITHUB_SHA")?.trim()
    ?: ""

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val localGeminiKey = (localProps.getProperty("gemini.api.key") ?: "")
    .trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

android {
    namespace = "com.selfpatch.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.selfpatch.app"
        minSdk = 26
        targetSdk = 34
        versionCode = verCode
        versionName = verName
        buildConfigField("String", "GEMINI_API_KEY", "\"$localGeminiKey\"")
        buildConfigField("String", "BUILD_COMMIT_SHA", "\"$buildCommitSha\"")
        buildConfigField("String", "CLOUD_UPDATE_REPO", "\"selfpatch-apk\"")
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            val ks = file("dev-signing.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("KS_PASS") ?: "selfpatch123"
                keyAlias = System.getenv("KS_ALIAS") ?: "selfpatch"
                keyPassword = System.getenv("KS_PASS") ?: "selfpatch123"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            isMinifyEnabled = false
            if (file("dev-signing.jks").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("tflite", "bin")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    implementation("com.alphacephei:vosk-android:0.3.47")
    implementation("com.google.flatbuffers:flatbuffers-java:24.3.25")
    implementation("com.google.mlkit:text-recognition:16.0.1")
}