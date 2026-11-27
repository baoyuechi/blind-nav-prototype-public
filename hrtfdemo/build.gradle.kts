plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.hrtfdemo"
    compileSdk = 35
    // 必须显式写死：AGP 8.7.3 默认找 34.0.0 会自动下载然后失败（本项目踩过）
    buildToolsVersion = "35.0.0"
    // 必须显式写死：避免 AGP 自动下载默认 NDK
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.example.hrtfdemo"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        // 只有 arm64 的 libphonon.so，只打一个 ABI
        ndk { abiFilters += listOf("arm64-v8a") }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DHRTF_ENABLE_STEAMAUDIO=ON"
                )
            }
        }
    }

    // Oboe 以 Prefab AAR 暴露给 CMake 的 find_package(oboe REQUIRED CONFIG)
    buildFeatures { prefab = true }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"   // SDK CMake，非 Homebrew 4.4.1
        }
    }

    packaging {
        jniLibs { pickFirsts.add("**/libc++_shared.so") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.oboe:oboe:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    // 刻意不加 appcompat：用 framework Activity + 系统内置 Material 主题，少一个依赖
}
