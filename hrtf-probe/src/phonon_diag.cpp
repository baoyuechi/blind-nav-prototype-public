#include "phonon_diag.h"

#ifdef HRTF_PROBE_HAS_PHONON

#include <phonon.h>
#include <phonon_version.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <iterator>
#include <vector>

#include "hrtf/math.h"

int runPhononDiag(const std::string& sofaPath, int sampleRate, int frameSize) {
    std::ifstream f(sofaPath, std::ios::binary);
    if (!f) {
        std::cerr << "diag: cannot open SOFA: " << sofaPath << "\n";
        return 2;
    }
    std::vector<uint8_t> bytes((std::istreambuf_iterator<char>(f)),
                               std::istreambuf_iterator<char>());

    IPLContextSettings cs{};
    cs.version = STEAMAUDIO_VERSION;
    IPLContext ctx = nullptr;
    if (iplContextCreate(&cs, &ctx) != IPL_STATUS_SUCCESS) return 2;

    IPLAudioSettings as{};
    as.samplingRate = sampleRate;
    as.frameSize    = frameSize;

    IPLHRTFSettings hs{};
    hs.type         = IPL_HRTFTYPE_SOFA;
    hs.sofaData     = bytes.data();
    hs.sofaDataSize = static_cast<int>(bytes.size());
    hs.volume       = 1.0f;
    hs.normType     = IPL_HRTFNORMTYPE_NONE;
    IPLHRTF hrtf = nullptr;
    const IPLerror hr = iplHRTFCreate(ctx, &as, &hs, &hrtf);
    std::cout << "diag: iplHRTFCreate(SOFA) -> " << static_cast<int>(hr)
              << ", handle=" << (hrtf ? "OK" : "NULL") << "\n";
    if (hr != IPL_STATUS_SUCCESS || !hrtf) {
        iplContextRelease(&ctx);
        return 2;
    }

    IPLBinauralEffectSettings es{};
    es.hrtf = hrtf;
    IPLBinauralEffect effect = nullptr;
    iplBinauralEffectCreate(ctx, &as, &es, &effect);

    std::vector<float> mono(frameSize, 0.0f);
    mono[0] = 1.0f;  // 单个脉冲，直接观察 HRIR
    float* inPtrs[1] = {mono.data()};
    IPLAudioBuffer in{};
    in.numChannels = 1;
    in.numSamples  = frameSize;
    in.data        = inPtrs;

    IPLAudioBuffer out{};
    iplAudioBufferAllocate(ctx, 2, frameSize, &out);

    std::cout << "\n== peakDelays 诊断（单位：样本，按 " << sampleRate
              << " Hz 换算 ms）==\n";
    std::cout << "  az(°)   peakL(samp)  peakR(samp)   ΔITD(ms)   "
                 "IR峰值L  IR峰值R\n";
    for (int az = -180; az < 180; az += 30) {
        const hrtf::Vec3 w = hrtf::math::polarToWorld(
            hrtf::PolarPosition{static_cast<float>(az), 0.0f, 1.0f});
        const float n = std::sqrt(hrtf::math::dot(w, w));
        IPLBinauralEffectParams p{};
        p.direction     = IPLVector3{w.x / n, w.y / n, w.z / n};
        p.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
        p.spatialBlend  = 1.0f;
        p.hrtf          = hrtf;
        float peak[2] = {0.0f, 0.0f};
        p.peakDelays    = peak;
        iplBinauralEffectApply(effect, &p, &in, &out);

        int ipl = 0, ipr = 0;
        float ml = 0, mr = 0;
        for (int i = 0; i < frameSize; ++i) {
            if (std::fabs(out.data[0][i]) > ml) { ml = std::fabs(out.data[0][i]); ipl = i; }
            if (std::fabs(out.data[1][i]) > mr) { mr = std::fabs(out.data[1][i]); ipr = i; }
        }
        std::printf("  %+4d    %8.1f     %8.1f    %+8.3f      %4d    %4d\n",
                    az, peak[0], peak[1],
                    (peak[0] - peak[1]) * 1000.0f / static_cast<float>(sampleRate),
                    ipl, ipr);
        iplBinauralEffectReset(effect);
        std::fill(mono.begin(), mono.end(), 0.0f);
        mono[0] = 1.0f;
    }

    std::cout << "\n说明：peakDelays 是 Steam Audio 报告的左/右耳峰值延迟，"
                 "输出缓冲的 IR 峰值位置另列于右侧两列。\n";

    iplAudioBufferFree(ctx, &out);
    iplBinauralEffectRelease(&effect);
    iplHRTFRelease(&hrtf);
    iplContextRelease(&ctx);
    return 0;
}

#else

#include <iostream>
int runPhononDiag(const std::string&, int, int) {
    std::cerr << "--diag 需要链接 libphonon.dylib（当前为 NullRenderer 构建）\n";
    return 2;
}

#endif
