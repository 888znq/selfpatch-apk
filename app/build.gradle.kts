plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val verCode = (project.findProperty("verCode") as String?)?.toIntOrNull() ?: (System.currentTimeMillis() / 60000L).toInt()
val verName = (project.findProperty("verName") as String?) ?: "2.0.0-fastvoice"
val buildCommitSha = (project.findProperty("buildCommitSha") as String?)?.trim()
    ?: System.getenv("GITHUB_SHA")?.trim()
    ?: ""

android {
    namespace = "com.selfpatch.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.selfpatch.app"
        minSdk = 26
        targetSdk = 34
        versionCode = verCode
        versionName = verName
        buildConfigField("String", "BUILD_COMMIT_SHA", "\"$buildCommitSha\"")
        buildConfigField("String", "CLOUD_UPDATE_REPO", "\"selfpatch-apk\"")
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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
