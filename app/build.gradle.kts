plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tqhyg.vrlauncher"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.tqhyg.vrlauncher"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-mvp"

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

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
