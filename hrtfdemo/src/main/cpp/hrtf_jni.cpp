#include <jni.h>

#include <android/log.h>

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

#include "hrtf/hrtf_engine.h"
#include "mono_source.h"
#include "oboe_stream.h"

namespace {
constexpr const char* kTag = "HrtfJni";
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, kTag, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, kTag, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, kTag, __VA_ARGS__)

struct Holder {
    // Steam Audio 可能在 iplHRTFCreate 时读取这块数据；保守持有到 destroy。
    std::vector<uint8_t> sofaBytes;
    std::vector<uint8_t> tableBytes;
    std::unique_ptr<hrtf::BinauralEngine> engine;
    MonoSource source;
    std::shared_ptr<OboeStream> stream;
    std::atomic<int> framesPerCallback{0};
    std::atomic<int> lastError{0};
    std::atomic<bool> started{false};
};

std::mutex gMutex;
std::unordered_map<jlong, std::unique_ptr<Holder>> gHolders;
jlong gNextHandle = 1;

Holder* getHolder(jlong handle) {
    std::lock_guard<std::mutex> lock(gMutex);
    auto it = gHolders.find(handle);
    return it == gHolders.end() ? nullptr : it->second.get();
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeCreate(
    JNIEnv* env, jobject /* thiz */, jint sampleRate, jint frameSize,
    jbyteArray sofa, jbyteArray table, jint backend) {
    auto holder = std::unique_ptr<Holder>(new Holder());

    auto readBytes = [&](jbyteArray src, std::vector<uint8_t>& dst) {
        if (src == nullptr) return;
        const jsize len = env->GetArrayLength(src);
        if (len <= 0) return;
        dst.resize(static_cast<size_t>(len));
        env->GetByteArrayRegion(src, 0, len,
                                reinterpret_cast<jbyte*>(dst.data()));
    };
    readBytes(sofa, holder->sofaBytes);
    readBytes(table, holder->tableBytes);

    hrtf::EngineConfig cfg;
    cfg.audio.sampleRate = sampleRate;
    cfg.audio.frameSize  = frameSize;
    // backend: 0=原始 HRIR 卷积 1=Steam Audio SOFA 2=Steam Audio 内置 HRTF
    if (backend == 0) {
        cfg.backend        = hrtf::Backend::kSofaDirect;
        cfg.hrtfTableData  = holder->tableBytes.data();
        cfg.hrtfTableSize  = static_cast<int>(holder->tableBytes.size());
    } else if (backend == 1) {
        cfg.backend      = hrtf::Backend::kSteamAudio;
        cfg.sofaData     = holder->sofaBytes.data();
        cfg.sofaDataSize = static_cast<int>(holder->sofaBytes.size());
    } else {
        cfg.backend        = hrtf::Backend::kSteamAudio;
        cfg.useDefaultHrtf = true;
    }

    hrtf::Status st = hrtf::Status::Ok;
    holder->engine = hrtf::BinauralEngine::create(cfg, &st);
    if (!holder->engine) {
        LOGE("BinauralEngine::create failed: %s", hrtf::statusToString(st));
        return 0;
    }
    holder->lastError.store(static_cast<int>(st), std::memory_order_relaxed);

    const int runtimeBackend = holder->engine->backendId();
    if (runtimeBackend == 3) {
        LOGI("Raw HRIR convolution active (backendId=3), table bytes=%d",
             cfg.hrtfTableSize);
    } else if (runtimeBackend == 2) {
        // 绝不谎报：SOFA 未被接受（或用户主动选了内置 HRTF）时明确告警。
        LOGW("SOFA HRTF NOT in use -> built-in HRTF (backendId=2). "
             "Steam Audio's supported SOFA conventions are not documented; "
             "verify on device.");
    } else if (runtimeBackend == 1) {
        LOGI("Steam Audio SOFA active (backendId=1, ITD stripped), bytes=%d",
             cfg.sofaDataSize);
    }

    holder->source.init(sampleRate);
    holder->stream = std::make_shared<OboeStream>(
        holder->engine.get(), &holder->source, &holder->framesPerCallback,
        sampleRate);
    // 注意：此时只构造 OboeStream，不 openStream。HRTF/effect/buffer 已在
    // BinauralEngine::create 中全部创建完毕，满足「重活在音频线程之前」的约束。

    std::lock_guard<std::mutex> lock(gMutex);
    const jlong handle = gNextHandle++;
    gHolders.emplace(handle, std::move(holder));
    LOGI("engine created: handle=%ld sr=%d frameSize=%d requestedBackend=%d runtimeBackend=%d",
         static_cast<long>(handle), sampleRate, frameSize, backend, runtimeBackend);
    return handle;
}

JNIEXPORT jint JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeStart(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(gMutex);
    auto it = gHolders.find(handle);
    if (it == gHolders.end()) return -1;
    Holder* h = it->second.get();
    if (h->started.load(std::memory_order_relaxed)) return 0;
    if (!h->stream->start()) return -2;
    h->started.store(true, std::memory_order_relaxed);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeStop(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(gMutex);
    auto it = gHolders.find(handle);
    if (it == gHolders.end()) return;
    Holder* h = it->second.get();
    h->stream->stop();
    h->engine->reset();   // 先停流再 reset，避免与音频回调并发
    h->source.reset();
    h->started.store(false, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeReset(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(gMutex);
    auto it = gHolders.find(handle);
    if (it != gHolders.end()) it->second->engine->reset();
}

JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(gMutex);
    auto it = gHolders.find(handle);
    if (it == gHolders.end()) return;
    it->second->stream->stop();
    gHolders.erase(it);   // 触发 engine / OboeStream / sofaBytes 的析构与 IPL 句柄释放
    LOGI("engine destroyed: handle=%ld", static_cast<long>(handle));
}

JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeSetSource(
    JNIEnv*, jobject, jlong handle, jfloat azimuthDeg, jfloat elevationDeg,
    jfloat distanceM) {
    Holder* h = getHolder(handle);
    if (h) h->engine->setSourcePosition(
        hrtf::PolarPosition{azimuthDeg, elevationDeg, distanceM});
}

JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeSetOrientation(
    JNIEnv*, jobject, jlong handle, jfloat yawDeg, jfloat pitchDeg,
    jfloat rollDeg) {
    Holder* h = getHolder(handle);
    if (h) h->engine->setListenerOrientation(
        hrtf::ListenerOrientation{yawDeg, pitchDeg, rollDeg});
}

JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeSetBlend(
    JNIEnv*, jobject, jlong handle, jfloat blend) {
    Holder* h = getHolder(handle);
    if (h) h->engine->setSpatialBlend(blend);
}

JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeSetSourceType(
    JNIEnv*, jobject, jlong handle, jint type) {
    Holder* h = getHolder(handle);
    if (h) h->source.setType(type);
}

/**
 * 耳平面校准：biasDeg 为增量（正=抬高），followSource=false 时锁到耳平面。
 * 另带一个可选的谱高度微调（7.5 kHz peaking，±6 dB）。
 */
JNIEXPORT void JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeSetCalibration(
    JNIEnv*, jobject, jlong handle, jfloat biasDeg, jboolean followSource,
    jfloat tiltDb) {
    Holder* h = getHolder(handle);
    if (!h || !h->engine) return;
    h->engine->setElevationBiasDeg(biasDeg);
    h->engine->setElevationFollowSource(followSource == JNI_TRUE);
    h->engine->setSpectralHeightGainDb(tiltDb);
    LOGI("calibration: bias=%.1f follow=%d tilt=%.1f dB", biasDeg,
         followSource == JNI_TRUE ? 1 : 0, tiltDb);
}

/** 回读 [bias, follow(0/1), tilt, elMin, elMax]，供 UI 显示与越界告警。 */
JNIEXPORT jfloatArray JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeGetCalibration(JNIEnv* env, jobject,
                                                          jlong handle) {
    jfloat out[5] = {0.0f, 1.0f, 0.0f, -90.0f, 90.0f};
    Holder* h = getHolder(handle);
    if (h && h->engine) {
        float lo = -90.0f, hi = 90.0f;
        h->engine->elevationRangeDeg(&lo, &hi);
        out[3] = lo;
        out[4] = hi;
    }
    jfloatArray arr = env->NewFloatArray(5);
    if (arr) env->SetFloatArrayRegion(arr, 0, 5, out);
    return arr;
}

JNIEXPORT jintArray JNICALL
Java_com_example_hrtfdemo_HrtfNative_nativeGetStatus(JNIEnv* env, jobject,
                                                     jlong handle) {
    jint out[4] = {0, 0, -1, -1};  // [sr, framesPerCallback, backendId, lastError]
    Holder* h = getHolder(handle);
    if (h && h->engine) {
        out[0] = h->engine->audioConfig().sampleRate;
        out[1] = h->framesPerCallback.load(std::memory_order_relaxed);
        out[2] = h->engine->backendId();
        out[3] = h->lastError.load(std::memory_order_relaxed);
    }
    jintArray arr = env->NewIntArray(4);
    if (arr) env->SetIntArrayRegion(arr, 0, 4, out);
    return arr;
}

}  // extern "C"
