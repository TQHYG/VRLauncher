import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStoreFilePath: String? = System.getenv("SIGNING_STORE_FILE")?.takeIf { it.isNotBlank() }
val releaseStoreFile = releaseStoreFilePath?.let { file(it) }?.takeIf { it.exists() }
val hasReleaseSigning = releaseStoreFile != null &&
    !System.getenv("SIGNING_STORE_PASSWORD").isNullOrBlank() &&
    !System.getenv("SIGNING_KEY_ALIAS").isNullOrBlank() &&
    !System.getenv("SIGNING_KEY_PASSWORD").isNullOrBlank()

// Load semantic base version and monotonic rolling versionCode offset from root version.properties
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.exists()) {
        f.inputStream().use { load(it) }
    }
}

fun gitCommandOutput(vararg args: String, fallback: String): String = try {
    val proc = ProcessBuilder(*args)
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
    val out = proc.inputStream.bufferedReader().readText().trim()
    if (proc.waitFor() == 0 && out.isNotBlank()) out else fallback
} catch (_: Throwable) {
    fallback
}

val baseMajor = versionProps.getProperty("VERSION_MAJOR", "1").trim()
val baseMinor = versionProps.getProperty("VERSION_MINOR", "0").trim()
val basePatch = versionProps.getProperty("VERSION_PATCH", "0").trim()
val versionCodeOffset = versionProps.getProperty("VERSION_CODE_OFFSET", "100").trim().toIntOrNull() ?: 100

val gitCommitCount = gitCommandOutput("git", "rev-list", "--count", "HEAD", fallback = "1").toIntOrNull() ?: 1
val gitShortSha = gitCommandOutput("git", "rev-parse", "--short=7", "HEAD", fallback = "local")

val resolvedVersionCode = (project.findProperty("versionCode") as? String)?.toIntOrNull()
    ?: (versionCodeOffset + gitCommitCount)
val resolvedVersionName = (project.findProperty("versionName") as? String)?.takeIf { it.isNotBlank() }
    ?: "$baseMajor.$baseMinor.$basePatch-r$gitCommitCount.$gitShortSha"

android {
    namespace = "com.tqhyg.vrlauncher"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tqhyg.vrlauncher"
        minSdk = 31
        targetSdk = 35
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        ndkVersion = "29.0.14206865"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            pickFirsts += listOf("**/libGfxPluginCardboard.so")
        }
    }
}

dependencies {
    // Google Cardboard OSS SDK (built into app/libs/cardboard-sdk.aar)
    implementation(files("libs/cardboard-sdk.aar"))
    implementation("com.google.protobuf:protobuf-javalite:3.19.4")
    implementation("com.google.android.gms:play-services-vision:20.1.3")
    implementation("org.jspecify:jspecify:1.0.0")

    // AndroidX & Material
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Shizuku & Sui (Shell / Root IPC)
    val shizukuVersion = "13.1.5"
    implementation("dev.rikka.shizuku:api:$shizukuVersion")
    implementation("dev.rikka.shizuku:provider:$shizukuVersion")

    // Magisk & KernelSU Root (libsu core + RootService)
    val libsuVersion = "6.0.0"
    implementation("com.github.topjohnwu.libsu:core:$libsuVersion")
    implementation("com.github.topjohnwu.libsu:service:$libsuVersion")

    // LSPosed / Xposed API (compileOnly; provided at runtime by LSPosed in system_server)
    compileOnly("de.robv.android.xposed:api:82")
}
