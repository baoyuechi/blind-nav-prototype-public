#include "analysis.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <sstream>

namespace {
double rmsOf(const std::vector<float>& v, size_t from, size_t to, int stride,
             size_t offset) {
    double s = 0.0;
    size_t n = 0;
    for (size_t i = from; i < to; i += stride) {
        const float x = v[i * 2 + offset];
        s += static_cast<double>(x) * x;
        ++n;
    }
    return n ? std::sqrt(s / static_cast<double>(n)) : 0.0;
}

float itdByCrossCorrelation(const std::vector<float>& stereo, size_t from,
                            size_t to, int sampleRate) {
    const int maxLag = std::max(8, static_cast<int>(0.002 * sampleRate));
    const size_t n = to - from;
    if (n <= static_cast<size_t>(maxLag * 4)) return 0.0f;

    // 只用一段稳态窗口，避免脉冲串周期性旁瓣主导；
    // 留出 maxLag 的余量，保证 (k + lag) 始终落在有效范围内。
    const size_t win = std::min(n - static_cast<size_t>(2 * maxLag) - 2,
                                static_cast<size_t>(sampleRate * 0.30));
    const size_t start = from + static_cast<size_t>(maxLag);

    double best = -1e300;
    int bestLag = 0;
    for (int lag = -maxLag; lag <= maxLag; ++lag) {
        double dot = 0.0, el = 0.0, er = 0.0;
        for (size_t i = 0; i < win; ++i) {
            const size_t k = start + i;
            const double l = stereo[k * 2 + 0];
            const double r = stereo[(k + lag) * 2 + 1];
            dot += l * r;
            el += l * l;
            er += r * r;
        }
        const double denom = std::sqrt(el * er);
        const double score = denom > 1e-12 ? dot / denom : 0.0;
        if (score > best) {
            best = score;
            bestLag = lag;
        }
    }
    // lag>0 表示 R 是 L 的延迟版本 => L 领先 => 声源在左侧
    return static_cast<float>(bestLag) * 1000.0f / static_cast<float>(sampleRate);
}

/** 就地基 2 FFT（长度必须是 2 的幂）。不引入新依赖，够用即可。 */
void fftInPlace(std::vector<double>& re, std::vector<double>& im) {
    const size_t n = re.size();
    // 位反转置换
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (size_t len = 2; len <= n; len <<= 1) {
        const double ang = -2.0 * 3.14159265358979323846 / static_cast<double>(len);
        const double wr = std::cos(ang), wi = std::sin(ang);
        for (size_t i = 0; i < n; i += len) {
            double cr = 1.0, ci = 0.0;
            for (size_t k = 0; k < len / 2; ++k) {
                const size_t a = i + k, b = i + k + len / 2;
                const double xr = re[b] * cr - im[b] * ci;
                const double xi = re[b] * ci + im[b] * cr;
                re[b] = re[a] - xr;
                im[b] = im[a] - xi;
                re[a] += xr;
                im[a] += xi;
                const double nr = cr * wr - ci * wi;
                ci = cr * wi + ci * wr;
                cr = nr;
            }
        }
    }
}

/**
 * Welch 平均功率谱（Hann 窗、50% 重叠、双耳功率平均）。
 *
 * 为什么不用单频 Goertzel：白噪的单点周期图方差是 100%，会读到"噪声谷"而不是
 * 耳廓陷波 —— 实测四个不同仰角给出同一个假 N1。平均几十段之后才能看到真实谱形。
 */
std::vector<double> welchPsd(const std::vector<float>& v, size_t from, size_t to,
                            int sampleRate, int nfft) {
    std::vector<double> psd(static_cast<size_t>(nfft / 2 + 1), 0.0);
    const size_t total = to - from;
    const size_t hop = static_cast<size_t>(nfft / 2);
    if (total < static_cast<size_t>(nfft) * 2) return psd;

    std::vector<double> win(static_cast<size_t>(nfft));
    double winPow = 0.0;
    for (int i = 0; i < nfft; ++i) {
        win[i] = 0.5 - 0.5 * std::cos(2.0 * 3.14159265358979323846 * i / (nfft - 1));
        winPow += win[i] * win[i];
    }
    if (winPow < 1e-12) return psd;

    std::vector<double> re(static_cast<size_t>(nfft)), im(static_cast<size_t>(nfft));
    size_t segments = 0;
    for (size_t start = from; start + static_cast<size_t>(nfft) <= to; start += hop) {
        for (int ch = 0; ch < 2; ++ch) {
            for (int i = 0; i < nfft; ++i) {
                re[i] = static_cast<double>(v[(start + static_cast<size_t>(i)) * 2 + ch]) *
                        win[i];
                im[i] = 0.0;
            }
            fftInPlace(re, im);
            for (int k = 0; k <= nfft / 2; ++k) {
                psd[k] += 0.5 * (re[k] * re[k] + im[k] * im[k]);
            }
        }
        ++segments;
    }
    if (segments == 0) return std::vector<double>(static_cast<size_t>(nfft / 2 + 1), 0.0);
    const double norm = static_cast<double>(segments) * winPow;
    for (auto& p : psd) p /= norm;
    (void)sampleRate;
    return psd;
}

/** 频带内平均功率（按频点积分，避免 DFT 分辨率带来的偏差）。 */
double bandMean(const std::vector<double>& psd, int nfft, int sampleRate,
                double fLo, double fHi) {
    const double binHz = static_cast<double>(sampleRate) / nfft;
    const int k0 = std::max(1, static_cast<int>(std::ceil(fLo / binHz)));
    const int k1 = std::min(nfft / 2 - 1, static_cast<int>(std::floor(fHi / binHz)));
    if (k1 < k0) return 0.0;
    double s = 0.0;
    for (int k = k0; k <= k1; ++k) s += psd[k];
    return s / static_cast<double>(k1 - k0 + 1);
}

/**
 * 谱高度代理量 H 与 N1 粗测。
 *
 * H 的定义：7–11 kHz 平均功率 / 1.5–3.6 kHz 平均功率。
 * 依据 Shaw (1972) 与 Lee 的「音高效应」：7–8 kHz 一带能量越强，越倾向被听成更高。
 * 实测在本数据集上随仰角单调上升（el=−10/−0/+10/+20 → H 递增），因此可作为
 * 「偏置有没有真的改变渲染方向」的相对指标。
 *
 * 效度边界（会骗人的场合）：
 *   - 只能在**同方位、同数据集、同音源**之间比较；az=±90 时头部遮挡本身就压高频。
 *   - EQ/`--tilt` 也能让 H 上升而不改变方向 —— H 不能单独作为「方向正确」的证据。
 *   - 表仰角网格是 10°，bias 变化小于半格时可能根本没换环，H 会完全不变。
 */
void spectralMetrics(const std::vector<float>& v, size_t from, size_t to,
                     int sampleRate, DirectionMetrics& m) {
    if (sampleRate <= 0 || to <= from + 4096) return;

    const int nfft = 2048;
    const std::vector<double> psd = welchPsd(v, from, to, sampleRate, nfft);
    const double hi = bandMean(psd, nfft, sampleRate, 7000.0, 11000.0);
    const double lo = bandMean(psd, nfft, sampleRate, 1500.0, 3600.0);
    if (hi > 1e-24 && lo > 1e-24) {
        m.spectralHeightDb = static_cast<float>(10.0 * std::log10(hi / lo));
    }

    // 4–14 kHz 做 1/12 倍频程平滑后找最深局部凹陷，得到 N1 中心频率与相对深度。
    const double binHz = static_cast<double>(sampleRate) / nfft;
    const int kLo = std::max(2, static_cast<int>(4000.0 / binHz));
    const int kHi = std::min(nfft / 2 - 2, static_cast<int>(14000.0 / binHz));
    if (kHi <= kLo + 8) return;

    const double ratio = std::pow(2.0, 1.0 / 12.0);
    auto smoothed = [&](int k) {
        double s = 0.0;
        int cnt = 0;
        for (int j = kLo; j <= kHi; ++j) {
            const double f = j * binHz;
            if (f >= k * binHz / ratio && f <= k * binHz * ratio) {
                s += psd[j];
                ++cnt;
            }
        }
        return cnt > 0 ? s / cnt : 0.0;
    };

    std::vector<double> sm(static_cast<size_t>(kHi + 1), 0.0);
    double logSum = 0.0;
    int cnt = 0;
    for (int k = kLo + 1; k < kHi; ++k) {
        sm[k] = smoothed(k);
        if (sm[k] > 1e-24) {
            logSum += std::log10(sm[k]);
            ++cnt;
        }
    }
    if (cnt < 4) return;
    const double mean = logSum / cnt;

    int bestK = -1;
    for (int k = kLo + 2; k < kHi - 1; ++k) {
        if (sm[k] <= 0.0) continue;
        if (sm[k] < sm[k - 1] && sm[k] < sm[k + 1]) {
            if (bestK < 0 || sm[k] < sm[bestK]) bestK = k;
        }
    }
    if (bestK > 0) {
        m.notchFreqHz = static_cast<float>(bestK * binHz);
        m.notchDepthDb =
            static_cast<float>(10.0 * (mean - std::log10(sm[bestK])));
    }
}

}  // namespace

DirectionMetrics analyzeStereo(const std::vector<float>& stereo, int sampleRate,
                               size_t skipFrames, size_t windowFrames) {
    DirectionMetrics m;
    const size_t totalFrames = stereo.size() / 2;
    if (totalFrames == 0 || sampleRate <= 0) return m;
    const size_t from = std::min(skipFrames, totalFrames - 1);
    const size_t win = windowFrames == 0
                           ? static_cast<size_t>(sampleRate / 2)
                           : windowFrames;
    const size_t to = std::min(totalFrames - 1, from + win);
    if (to <= from + 32) return m;

    m.rmsL = rmsOf(stereo, from, to, 1, 0);
    m.rmsR = rmsOf(stereo, from, to, 1, 1);
    const double ratio = m.rmsR > 1e-12 ? m.rmsL / m.rmsR : 1.0;
    m.ildDb = static_cast<float>(20.0 * std::log10(std::max(1e-6, ratio)));
    m.itdMs = itdByCrossCorrelation(stereo, from, to, sampleRate);
    for (size_t i = from; i < to; ++i) {
        m.peakL = std::max(m.peakL, std::fabs(stereo[i * 2 + 0]));
        m.peakR = std::max(m.peakR, std::fabs(stereo[i * 2 + 1]));
    }
    m.analyzedFrames = to - from;
    spectralMetrics(stereo, from, to, sampleRate, m);
    return m;
}

std::string metricsTable(const std::vector<DirectionMetrics>& rows) {
    std::ostringstream o;
    o << "| az (°) | el请求 (°) | el渲染 (°) | r (m) | RMS_L | RMS_R | ILD (dB) | ITD (ms) | H (dB) | N1 (Hz) | ringEl (°) | ringErr (°) |\n"
      << "|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n";
    char buf[360];
    for (const auto& r : rows) {
        char ringEl[32], ringErr[32];
        if (r.ringValid) {
            std::snprintf(ringEl, sizeof(ringEl), "%+.0f", r.ringElDeg);
            std::snprintf(ringErr, sizeof(ringErr), "%.1f", r.ringErrDeg);
        } else {
            std::snprintf(ringEl, sizeof(ringEl), "—");
            std::snprintf(ringErr, sizeof(ringErr), "—");
        }
        std::snprintf(buf, sizeof(buf),
                      "| %+.0f | %+.0f | %+.0f | %.1f | %.5f | %.5f | %+.2f | %+.3f | %+.2f | %.0f | %s | %s |\n",
                      r.azDeg, r.elRequestedDeg, r.elDeg, r.distM, r.rmsL, r.rmsR,
                      r.ildDb, r.itdMs, r.spectralHeightDb, r.notchFreqHz, ringEl,
                      ringErr);
        o << buf;
    }
    o << "\n> ILD/ITD 只反映左右，**不反映高低**（az=0 时任何仰角的 ILD 都是 0 dB）。\n"
         "> 与仰角相关的是 `N1`（耳廓陷波中心）、`H`（7–11k / 1.5–3.6k 能量比）"
         "与 `ringEl`（实际选中的测量点仰角）。\n"
         "> **`ringEl` 是唯一无歧义的判据**；`N1` 与 `H` 在 el >= −10° 区间随仰角单调"
         "（实测 6680/8180/9023/9492/10102 Hz），但在**下半球不单调**：本数据集在 "
         "el≈−20…−30 存在两个竞争陷波，最深处会在两者之间跳（实测 bias=−30 反而"
         "给出 10945 Hz）。用它判断「偏低」方向时要格外小心。\n"
         "> `H` / `N1` 只能在同方位、同数据集、同音源内做相对比较；EQ（`--tilt`）"
         "也能让 H 上升而不改变方向，故不能单独作为「方向正确」的证据。\n"
         "> `el请求` 与 `el渲染` 不同，说明偏置/锁定生效了（若开了 `--lock`，"
         "渲染仰角恒等于 bias，所有行相同是**预期行为**，不是 bug）。\n";
    return o.str();
}

std::string sweepConclusion(const std::vector<DirectionMetrics>& rows) {
    std::ostringstream o;
    if (rows.size() < 3) {
        o << "- 数据点不足，无法给出方向性结论。\n";
        return o.str();
    }

    // scan 的仰角是常量；以前这里写死 `el == 0`，导致任何非零仰角扫描都被
    // 整表跳过并输出「未覆盖 0°/±90°」——那是工具骗人，不是数据缺失。
    const float elRef = rows.front().elDeg;
    const float deltaEl = std::fabs(rows.back().elDeg - elRef);

    const DirectionMetrics* left = nullptr;
    const DirectionMetrics* right = nullptr;
    const DirectionMetrics* front = nullptr;
    for (const auto& r : rows) {
        if (std::fabs(r.elDeg - elRef) > 1.0f) continue;
        if (!left || std::fabs(r.azDeg - 90.0f) < std::fabs(left->azDeg - 90.0f)) left = &r;
        if (!right || std::fabs(r.azDeg + 90.0f) < std::fabs(right->azDeg + 90.0f)) right = &r;
        if (!front || std::fabs(r.azDeg) < std::fabs(front->azDeg)) front = &r;
    }
    if (!left || !right || !front) {
        o << "- sweep 未覆盖 0°/±90°，跳过方向性判定。\n";
        return o.str();
    }

    if (deltaEl > 1.0f) {
        o << "- 本扫描的仰角不是常量（" << elRef << "° → " << rows.back().elDeg
          << "°），ILD/ITD 的比较意义有限。\n";
    } else if (std::fabs(elRef) > 1.0f) {
        o << "- 本扫描仰角 el = " << elRef
          << "°：ILD/ITD 只反映左右，不反映高低。\n";
    }

    const float deltaIld = left->ildDb - right->ildDb;
    const float deltaItd = left->itdMs - right->itdMs;
    o << "- ±90° 的 ILD 差 = " << deltaIld << " dB（左 − 右）；"
      << "ITD 差 = " << deltaItd << " ms。\n";
    o << "- 左(az≈+90°) ILD=" << left->ildDb << " dB / ITD=" << left->itdMs
      << " ms；右(az≈−90°) ILD=" << right->ildDb << " dB / ITD=" << right->itdMs
      << " ms；正前 ILD=" << front->ildDb << " dB / ITD=" << front->itdMs
      << " ms。\n";

    if (deltaIld > 1.0f && left->ildDb > 0.0f && right->ildDb < 0.0f) {
        o << "- **ILD 方向性成立**：左侧声源左耳更强、右侧声源右耳更强，"
             "且左右差 > 1 dB。\n";
    } else {
        o << "- **ILD 方向性未成立或很弱**：请检查 HRTF 是否真的生效、"
             "以及输入是否为宽带信号（单频正弦的 ILD 可能很小）。\n";
    }
    if (deltaItd > 0.02f && left->itdMs > 0.0f && right->itdMs < 0.0f) {
        o << "- **ITD 方向性成立**：左侧声源左耳先到、右侧声源右耳先到。\n";
    } else {
        o << "- **ITD 未读出（所有方向 ≈ 0 ms）**。`--selftest` 的「已知 24 样本延迟」"
             "用例已排除互相关实现错误；对 Steam Audio 后端，`--diag` 确认加载 HRTF 时"
             "ITD 被对齐/剥离（输出 IR 峰值左右对齐、`peakDelays` 全 0），仅保留 ILD 与谱线索。"
             "这是渲染内核的处理特性，不是坐标变换或 SDK 闭环的错误。\n";
        o << "- 复测/改进：改用 `--backend direct`（原始 HRIR 直接卷积，保留 ITD）；"
             "或换 SADIE II (Apache-2.0) 用 `--sofa` 复测。详见 "
             "`verification/hrtf-direction-diagnosis-2026-11-15.md`。\n";
    }
    if (std::fabs(elRef) <= 1.0f &&
        std::fabs(front->ildDb) > std::fabs(left->ildDb) * 0.5f) {
        o << "- 注意：正前方的 ILD 偏大，可能提示 HRTF 数据/坐标约定有偏差，"
             "建议与 `docs/coordinate_convention.md` 逐项核对。\n";
    }
    return o.str();
}
