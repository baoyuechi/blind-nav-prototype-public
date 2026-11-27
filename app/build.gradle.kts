plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.yolo26n"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.example.yolo26n"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    /**
     * 唯一一处 native 相关配置，且是**必需的降级**，不是 NDK 构建配置：
     * :audio 用 Oboe，而 Oboe 的 prefab 强制共享 STL，于是 :audio 会产出
     * libc++_shared.so；:app 自身的依赖（litert-gpu）也可能带同名库，重复打包会失败。
     * 这里只做去重，不引入任何 NDK/CMake/abiFilters 配置（那些全在 :audio 里）。
     */
    packaging {
        jniLibs {
            pickFirsts.add("**/libc++_shared.so")

            /*
             * 必须解压 .so（useLegacyPackaging=true）。
             *
             * QNN 的 HTP 后端要把 libQnnHtpV73Skel.so **按文件路径**推给 DSP 侧的
             * transport。默认（AGP 4.2+）是把 .so 直接 mmap 进 APK、没有真实路径，
             * 于是报 "Failed to load skel, error: 1002" —— 编译能过、运行必挂。
             * 解压后有 nativeLibraryDir，skel 才找得到。
             */
            useLegacyPackaging = true

            /*
             * qnn-runtime 自带 18 个 .so、241 MB。我们只用 HTP（NPU），且只在
             * 一台 8 Gen 2（Hexagon V73）上跑，所以：
             *   - 剔除 DSP / GPU 两个后端（不用）
             *   - 剔除 V68/69/75/79/81/85 的 stub+skel（别的芯片才用）
             * 保留：libQnnHtp / libQnnHtpPrepare / libQnnSystem / V73 的 stub+skel
             *
             * 换机型时要改这一行——不是"优化"，是这份配置只对 V73 成立。
             */
            excludes.add("**/libQnnDsp*.so")
            excludes.add("**/libQnnGpu*.so")
            for (v in listOf("V68", "V69", "V75", "V79", "V81", "V85")) {
                excludes.add("**/libQnnHtp" + v + "*.so")
            }
        }
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")

    // 写 EXIF：把模型 / 芯片 / 实时指标塞进 JPEG 的元数据，方便事后按图分析
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // LiteRT（原 TensorFlow Lite），Interpreter API 与 TFLite 完全一致
    implementation("com.google.ai.edge.litert:litert:1.4.2")
    // GPU delegate：走 OpenCL/OpenGL ES，跨 Adreno / Mali / Xclipse，不锁厂商
    implementation("com.google.ai.edge.litert:litert-gpu:1.4.2")
    /**
     * 高通 QNN（AI Engine Direct）delegate：把图编译到 Hexagon NPU 上跑。
     *
     * 为什么需要它：litert 自带只有 CPU(XNNPACK) 和 GPU 两个后端。GPU 那条路在
     * SegFormer 上实测是静默算错（输出与输入无关），CPU 是 328 ms。而高通官方给
     * 8 Gen 3 的 SegFormer-B0 数据是 float 16 ms / w8a8 3.96 ms（NPU）——
     * 差的是后端，不是硬件。
     *
     * 注意：AAR 只带 arm64-v8a 的 .so，32 位机器上会退化（本项目只跑 64 位机）。
     */
    implementation("com.qualcomm.qti:qnn-litert-delegate:2.52.0")
    /**
     * QNN 运行时本体（libQnnHtp.so + 各代 Hexagon 的 stub/skel）。
     *
     * 只加 delegate 那个包是不够的：它只有两层 JNI 壳，缺 libQnnHtp.so 时运行期报
     * "Cannot Open QNN library libQnnHtp.so"，然后静默回落到 CPU。
     * 这个包 241 MB（18 个 .so），所以下面用 packaging 剔掉用不到的架构与后端。
     */
    implementation("com.qualcomm.qti:qnn-runtime:2.52.0")

    // 空间判决层是纯 Kotlin（无 Android 依赖），所以能在 JVM 上直接跑单测——
    // 这是本项目唯一能脱离真机验证的部分，值得单独把依赖列在这里
    testImplementation("junit:junit:4.13.2")

    // 空间音频（HRTF + Oboe）。所有 native 配置都在 :audio 里，这里只多一行依赖，
    // 这样 :app 的四 ABI（litert-gpu 带的）不会被裁掉。
    implementation(project(":audio"))

    // 深度探针（.probe.ProbeActivity）。版本必须与机内系统组件同 minor：
    // 装的是 com.google.ar.core 1.56.262080393，用 1.57 会抬高 min_apk_version，
    // 反而触发 UnavailableApkTooOldException。
    implementation("com.google.ar:core:1.56.0")
}

/**
 * ARCore 1.56.0 的 POM 传递依赖 `kotlin-stdlib-jdk8:1.8.0` / `jdk7:1.8.0`，这两个版本在
 * 本机 Gradle 缓存里没有、也拉不下来（离线/镜像限制），会让整个依赖图解析失败。
 *
 * 不用 force 降到 1.8.20——那会把工程实际用的 stdlib 一起降级，运行时风险更大。
 * 这两个 artifact 从 Kotlin 1.8 起就只是转发到 kotlin-stdlib 的空壳，直接 exclude 最干净。
 */
configurations.all {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk8")
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib-jdk7")
}
