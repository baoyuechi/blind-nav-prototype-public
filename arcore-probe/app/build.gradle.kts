plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/**
 * 一次性探针工程。**故意不接入根 settings.gradle.kts**：
 * 那边已有一行未提交的 include(":hrtfdemo")（另一条工作流），再加一行会制造同文件冲突，
 * 而 :app 的构建文件是 11/28 演示资产，演示前不允许被动到。
 *
 * 构建：gradle -p arcore-probe :app:assembleDebug
 */
android {
    namespace = "com.example.arcoreprobe"
    compileSdk = 35

    // 必须显式写：AGP 8.7.3 会去找 34.0.0，本机只装了 35.0.0（hrtfdemo 已踩过这个坑）
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.example.arcoreprobe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        // 不设 ndk { abiFilters }：本工程没有 NDK，加了会让 AGP 去解析 NDK 路径并在
        // checkDebugAarMetadata 里抛 NPE（"path is null"）。探针只装一台 arm64 机，
        // 多带几个 ABI 的 so 无害。
    }

    buildTypes {
        release {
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
}

dependencies {
    // 与机内 APK 1.56.262080393 同 minor。不要用 1.57：它可能抬高 min_apk_version，
    // 反而触发 UnavailableApkTooOldException。
    implementation("com.google.ar:core:1.56.0")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
}

/**
 * ARCore 1.56.0 的 POM 传递依赖 `kotlin-stdlib-jdk8:1.8.0`，这个版本在本机解析失败
 * （缓存里只有 1.8.20 / 1.9.20，且 Gradle 拿不到它）。顶到缓存里已有的版本即可——
 * 探针只跑一台机，不追求依赖图的"原样"。
 */
configurations.all {
    resolutionStrategy {
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.20")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.20")
    }
}
