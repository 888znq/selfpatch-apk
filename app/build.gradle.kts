import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val hotAssetsDir = layout.buildDirectory.dir("generated/hotassets").get().asFile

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

    sourceSets.getByName("main").assets.srcDir(hotAssetsDir)

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES", "META-INF/AL2.0", "META-INF/LGPL2.1",
                "META-INF/eclipse.inf", "META-INF/ECLIPSE_*", "META-INF/maven/**", "META-INF/versions/**", "about.html"
            )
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
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
    implementation("com.android.tools:r8:8.2.42")
    implementation("org.eclipse.jdt:ecj:3.18.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}

// ---- Self-build inputs: whole source tree (src.txt) + android.jar are bundled into assets ----
val selfRepoRoot: File = rootProject.projectDir
val selfSdkDir: String? = run {
    val lp = File(selfRepoRoot, "local.properties")
    val fromLocal: String? = if (lp.exists()) {
        val props = Properties()
        lp.inputStream().use { props.load(it) }
        props.getProperty("sdk.dir")
    } else null
    fromLocal ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
}

val bundleHotAssets = tasks.register("bundleHotAssets") {
    outputs.dir(hotAssetsDir)
    outputs.upToDateWhen { false }
    doLast {
        hotAssetsDir.mkdirs()
        val skipDirs = setOf(".git", ".gradle", ".idea", "build", "scripts", ".github", "node_modules")
        val exts = setOf("java", "kt", "kts", "xml", "gradle", "properties", "json", "md")
        val sb = StringBuilder()
        selfRepoRoot.walkTopDown()
            .onEnter { d -> d == selfRepoRoot || d.name !in skipDirs }
            .filter { it.isFile && it.extension in exts && it.length() < 200_000 && it.name != "local.properties" }
            .sortedBy { it.path }
            .forEach { f ->
                val rel = f.relativeTo(selfRepoRoot).path.replace('\\', '/')
                val text = f.readText(Charsets.UTF_8).replace("\r\n", "\n")
                sb.append("@@@SPFILE ").append(rel).append('\n').append(text)
                if (!text.endsWith("\n")) sb.append('\n')
            }
        File(hotAssetsDir, "src.txt").writeText(sb.toString(), Charsets.UTF_8)

        val sdk = selfSdkDir ?: throw GradleException("sdk.dir not found: set it in local.properties or ANDROID_HOME")
        val aj = File(sdk, "platforms/android-34/android.jar")
        if (!aj.exists()) throw GradleException("android.jar not found: " + aj)
        val dst = File(hotAssetsDir, "android.jar")
        if (!dst.exists() || dst.length() != aj.length()) aj.copyTo(dst, overwrite = true)

        // signing identity of this build as plain DER, so the phone can re-sign its own APK with the SAME key
        try {
            val devKs = file("dev-signing.jks")
            val ksFile: File
            val ksPass: String
            val ksAlias: String
            if (devKs.exists()) {
                ksFile = devKs
                ksPass = System.getenv("KS_PASS") ?: "selfpatch123"
                ksAlias = System.getenv("KS_ALIAS") ?: "selfpatch"
            } else {
                val home = System.getenv("ANDROID_USER_HOME") ?: (System.getProperty("user.home") + "/.android")
                ksFile = File(home, "debug.keystore")
                ksPass = "android"
                ksAlias = "androiddebugkey"
            }
            if (ksFile.exists()) {
                val ks = KeyStore.getInstance(ksFile, ksPass.toCharArray())
                val key = ks.getKey(ksAlias, ksPass.toCharArray())
                val chain = ks.getCertificateChain(ksAlias)
                val bo = ByteArrayOutputStream()
                val d = DataOutputStream(bo)
                d.writeInt(key.encoded.size)
                d.write(key.encoded)
                d.writeInt(chain.size)
                for (c in chain) {
                    d.writeInt(c.encoded.size)
                    d.write(c.encoded)
                }
                d.flush()
                File(hotAssetsDir, "sp-sign.bin").writeBytes(bo.toByteArray())
            } else {
                File(hotAssetsDir, "sp-sign.bin").delete()
                logger.warn("SelfPatch: no signing keystore at " + ksFile + " - on-device Level 2 cannot sign")
            }
        } catch (e: Exception) {
            logger.warn("SelfPatch: signing key export failed: " + e)
        }
    }
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(bundleHotAssets)
    }
}
