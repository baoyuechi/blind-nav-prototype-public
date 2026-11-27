plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

/**
 * 空间音频模块：HRTF 引擎 + Oboe 输出 + tick 发生器。
 *
 * 设计约束（详见 PLAN）：只编 `kSofaDirect` 后端，**不引入 phonon**。
 * 该后端在 `#ifdef HRTF_HAVE_STEAMAUDIO` 之前就分流，零第三方依赖，
 * 只吃一份 3.28 MB 的 `hrtf_table.bin`——省掉 21.5 MB 不入库的 libphonon.so。
 */
android {
    namespace = "com.example.yolo26n.audio"
    compileSdk = 35
    // 必须显式写：AGP 8.7.3 默认找 34.0.0，本机只装了 35.0.0
    buildToolsVersion = "35.0.0"
    // 必须显式写：ANDROID_NDK_HOME 未设置，AGP 会尝试在线下载默认版本
    ndkVersion = "27.0.12077973"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")

        // 只约束本模块编哪些 ABI。绝不能写进 :app——那边的 litert-gpu 带四个 ABI，
        // 裁掉另外三个会让 32 位设备上的 GPU 委托崩掉。
        ndk { abiFilters += "arm64-v8a" }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += listOf(
                    // 必须是 c++_shared：实测 Oboe 1.9.3 的 prefab AAR 声明依赖共享 STL，
                    // 用 c++_static 会在 configureCMake 阶段直接失败
                    // （"User is using a static STL but library requires a shared STL"）。
                    // 代价是产出 libc++_shared.so，:app 侧需 pickFirsts 去重。
                    "-DANDROID_STL=c++_shared",
                    // 关键：关掉 Steam Audio 后端，整个 phonon 依赖消失
                    "-DHRTF_ENABLE_STEAMAUDIO=OFF"
                )
            }
        }
    }

    buildFeatures { prefab = true }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            // 必须用 SDK 自带 CMake。Homebrew 的 4.4.1 会拒绝 cmake_minimum_required 老策略
            version = "3.22.1"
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
    implementation("com.google.oboe:oboe:1.9.3")
    testImplementation("junit:junit:4.13.2")
}
