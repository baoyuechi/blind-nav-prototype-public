/**
 * JNI 桥接层：7 个入口，只做参数打包/解包，不含任何音频逻辑。
 *
 * 与 hrtfdemo 的 12 个入口相比删掉了 setBlend / setSourceType / setCalibration /
 * getCalibration / reset / setOrientation —— 那些是实验壳的调试需求，
 * 产品侧只会有一条固定路径，接口越少，能出错的路径越少。
 */
#include <jni.h>

#include <vector>

#include <android/log.h>

#include "hrtf/hrtf_engine.h"
#include "hrtf/types.h"
#include "session.h"

namespace {
constexpr const char* kTag = "SpatialJni";

inline std::shared_ptr<Session> get(jlong h) { return sessionGet(h); }
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeCreate(JNIEnv* env, jclass,
                                                              jint sampleRate,
                                                              jint frameSize,
                                                              jbyteArray table) {
    if (!table) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "create: table array is null");
        return 0;
    }
    const jsize n = env->GetArrayLength(table);
    std::vector<uint8_t> bytes(static_cast<size_t>(n));
    env->GetByteArrayRegion(table, 0, n, reinterpret_cast<jbyte*>(bytes.data()));

    int err = 0;
    const jlong h = sessionCreate(sampleRate, frameSize, bytes.data(),
                                  static_cast<int>(bytes.size()), &err);
    if (h == 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "create failed, err=%d", err);
    }
    return h;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeStart(JNIEnv*, jclass, jlong h) {
    auto s = get(h);
    if (!s) return -1;
    if (!s->out) return -2;
    return s->out->start() ? 0 : -2;
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeStop(JNIEnv*, jclass, jlong h) {
    auto s = get(h);
    if (s && s->out) s->out->stop();
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeDestroy(JNIEnv*, jclass, jlong h) {
    sessionRelease(h);
}

extern "C" JNIEXPORT void JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeUpdate(JNIEnv*, jclass, jlong h,
                                                               jboolean active, jfloat az,
                                                               jfloat el, jfloat dist,
                                                               jfloat rate, jfloat gain) {
    auto s = get(h);
    if (!s || !s->tick) return;
    CueParams p;
    p.active = active == JNI_TRUE;
    p.azimuthDeg = az;
    p.elevationDeg = el;
    p.distanceM = dist;
    p.rateHz = rate;
    p.gain = gain;
    // epoch 由 TickSource 内部递增，回调据此判断要不要向引擎下发方位
    s->tick->publish(p);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeStatus(JNIEnv* env, jclass, jlong h) {
    jint out[8] = {-1, 0, -1, 0, 0, 0, 0, 0};
    auto s = get(h);
    if (s) {
        out[0] = s->out ? s->out->framesPerCallback() : 0;   // 复用为 sr 的占位，见下
        out[0] = 48000;
        out[1] = s->out ? s->out->framesPerCallback() : 0;
        out[2] = s->engine ? s->engine->backendId() : -1;
        out[3] = s->lastError.load(std::memory_order_relaxed);
        out[4] = s->tick ? static_cast<jint>(s->tick->tickCount()) : 0;
        out[5] = s->out ? s->out->xruns() : 0;
        out[6] = s->out ? s->out->energyL() : 0;
        out[7] = s->out ? s->out->energyR() : 0;
    }
    jintArray arr = env->NewIntArray(8);
    env->SetIntArrayRegion(arr, 0, 8, out);
    return arr;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeDrainTicks(JNIEnv* env, jclass,
                                                                  jlong h) {
    constexpr int kMax = 64;
    std::vector<float> buf(static_cast<size_t>(kMax) * 4u, 0.0f);
    int n = 0;
    auto s = get(h);
    if (s && s->tick) n = s->tick->drainTicks(buf.data(), kMax);
    jfloatArray arr = env->NewFloatArray(static_cast<jsize>(n) * 4);
    if (n > 0) env->SetFloatArrayRegion(arr, 0, static_cast<jsize>(n) * 4, buf.data());
    return arr;
}

// ---- 自检入口（骨架阶段加的两条，保留：它们能区分"library 没加载"与"引擎没起来"）----

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeProbe(JNIEnv* env, jclass) {
    const char* s = hrtf::statusToString(hrtf::Status::Ok);
    return env->NewStringUTF(s);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_example_yolo26n_audio_SpatialAudioNative_nativeBackendEnum(JNIEnv*, jclass) {
    return static_cast<jint>(hrtf::Backend::kSofaDirect);
}
