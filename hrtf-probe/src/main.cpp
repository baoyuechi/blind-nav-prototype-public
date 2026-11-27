#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <memory>
#include <sstream>
#include <string>
#include <vector>

#include "hrtf/hrtf_engine.h"
#include "hrtf/math.h"

#include "analysis.h"
#include "hrir_table.h"
#include "phonon_diag.h"
#include "source_gen.h"
#include "wav_io.h"

#ifndef HRTF_PROBE_DEFAULT_SOFA
#define HRTF_PROBE_DEFAULT_SOFA ""
#endif
#ifndef HRTF_PROBE_DEFAULT_TABLE
#define HRTF_PROBE_DEFAULT_TABLE ""
#endif

namespace fs = std::filesystem;

struct Options {
    std::string sofaPath;
    std::string tablePath = HRTF_PROBE_DEFAULT_TABLE;
    std::string backend = "sofa";       // sofa | direct | default
    float az = 0.0f;
    float el = 0.0f;
    float dist = 1.0f;
    float blend = 1.0f;
    std::string source = "pulse";
    std::string inputWav;
    float seconds = 1.5f;
    int sr = 48000;
    int frame = 512;
    std::string outDir = "out";
    std::string outFile;
    int sweepStep = 0;
    bool orbit = false;
    bool selftest = false;
    bool compare = false;
    bool diag = false;
    std::string reportPath;

    // ---- 耳平面校准 ----
    float biasDeg = 0.0f;      // 恒为增量的仰角偏置
    bool  planeLock = false;   // true = 忽略源仰角，只渲染 bias
    float tiltDb = 0.0f;       // 7.5 kHz peaking，±6 dB
    bool  printDir = false;    // 打印实际渲染方向与选中的 HRIR 环

    // ---- 仰角扫描 ----
    int   elSweepStep = 0;
    float elFrom = -30.0f;
    float elTo = 30.0f;
};

struct EngineWrap {
    std::vector<uint8_t> sofaBytes;   // 必须存活到 engine 析构之后
    std::vector<uint8_t> tableBytes;  // kSofaDirect 后端用
    std::unique_ptr<hrtf::BinauralEngine> engine;
    int backendId = -1;
    hrtf::Status status = hrtf::Status::Ok;
};

static void usage(const char* argv0) {
    std::cout
        << "hrtf_probe — HRTF Engine 的 macOS 离线验证工具（中间产物，非最终交付物）\n\n"
        << "用法: " << argv0 << " [选项]\n\n"
        << "  --sofa PATH       SOFA 文件（默认自动查找仓库内 MIT_KEMAR_normal_pinna.sofa）\n"
        << "  --table PATH      原始 HRIR 二进制表（--backend direct 用，默认 hrtf_table.bin）\n"
        << "  --backend NAME    sofa | direct(原始HRIR卷积) | default（默认 sofa）\n"
        << "  --az DEG          方位角，0=正前，向左为正（默认 0）\n"
        << "  --el DEG          仰角，向上为正（默认 0）\n"
        << "  --dist M          距离（默认 1）\n"
        << "  --blend V         0=干声 bypass，1=完全空间化（默认 1）\n"
        << "  --source NAME     pulse | sine | pink | white | wav（默认 pulse）\n"
        << "  --input PATH      --source wav 时的单声道 WAV\n"
        << "  --seconds SEC     时长（默认 1.5）\n"
        << "  --sr HZ           采样率（默认 48000）\n"
        << "  --frame N         渲染块大小（默认 512）\n"
        << "  --out PATH        单方向输出 WAV\n"
        << "  --outdir DIR      sweep/orbit 输出目录（默认 out）\n"
        << "  --sweep STEP      按 STEP 度扫一圈 -180..180（如 30），仰角取 --el\n"
        << "  --el-sweep STEP   固定方位角，从 --el-from 到 --el-to 按 STEP 度扫仰角\n"
        << "  --el-from DEG     仰角扫描起点（默认 -30）\n"
        << "  --el-to DEG       仰角扫描终点（默认 +30）\n"
        << "  --orbit           生成声源绕头一圈的连续旋转演示\n"
        << "  --compare         同方向对比 SOFA 与内置 HRTF，判断 SOFA 是否真生效\n"
        << "  --bias DEG        仰角偏置（增量，正=抬高）。耳平面校准时用它\n"
        << "  --lock            锁到耳平面：忽略 --el，只渲染 --bias\n"
        << "  --tilt DB         7.5 kHz peaking（Q=3），±6 dB。粗调之后的细调\n"
        << "  --printdir        打印实际渲染方向、选中的 HRIR 索引与测量点仰角\n"
        << "  --report PATH     写 Markdown 报告\n"
        << "  --selftest        只跑坐标数学断言并打印结果\n"
        << "  --diag            直接读 Steam Audio 的 peakDelays，诊断 ITD 去向\n"
        << "  --help            显示本帮助\n";
}

static bool parseArgs(int argc, char** argv, Options& o, std::string& err) {
    auto next = [&](int& i) -> std::string {
        if (i + 1 >= argc) return {};
        return argv[++i];
    };
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        if (a == "--help" || a == "-h") { usage(argv[0]); std::exit(0); }
        else if (a == "--sofa")     o.sofaPath = next(i);
        else if (a == "--table")    o.tablePath = next(i);
        else if (a == "--backend")  o.backend = next(i);
        else if (a == "--az")       o.az = std::stof(next(i));
        else if (a == "--el")       o.el = std::stof(next(i));
        else if (a == "--dist")     o.dist = std::stof(next(i));
        else if (a == "--blend")    o.blend = std::stof(next(i));
        else if (a == "--source")   o.source = next(i);
        else if (a == "--input")    o.inputWav = next(i);
        else if (a == "--seconds")  o.seconds = std::stof(next(i));
        else if (a == "--sr")       o.sr = std::stoi(next(i));
        else if (a == "--frame")    o.frame = std::stoi(next(i));
        else if (a == "--out")      o.outFile = next(i);
        else if (a == "--outdir")   o.outDir = next(i);
        else if (a == "--sweep")    o.sweepStep = std::stoi(next(i));
        else if (a == "--el-sweep") o.elSweepStep = std::stoi(next(i));
        else if (a == "--el-from")  o.elFrom = std::stof(next(i));
        else if (a == "--el-to")    o.elTo = std::stof(next(i));
        else if (a == "--bias")     o.biasDeg = std::stof(next(i));
        else if (a == "--lock")     o.planeLock = true;
        else if (a == "--tilt")     o.tiltDb = std::stof(next(i));
        else if (a == "--printdir") o.printDir = true;
        else if (a == "--orbit")    o.orbit = true;
        else if (a == "--compare")  o.compare = true;
        else if (a == "--report")   o.reportPath = next(i);
        else if (a == "--selftest") o.selftest = true;
        else if (a == "--diag")     o.diag = true;
        else { err = "unknown option: " + a; return false; }
    }
    if (o.sr <= 0 || o.frame <= 0 || o.frame > 8192) {
        err = "invalid --sr / --frame";
        return false;
    }
    if (o.backend != "sofa" && o.backend != "direct" && o.backend != "default") {
        err = "--backend must be sofa, direct or default";
        return false;
    }
    return true;
}

static std::string findDefaultSofa() {
    const std::vector<std::string> candidates = {
        HRTF_PROBE_DEFAULT_SOFA,
        "hrtfdemo/src/main/assets/MIT_KEMAR_normal_pinna.sofa",
        "../hrtfdemo/src/main/assets/MIT_KEMAR_normal_pinna.sofa",
        "../../hrtfdemo/src/main/assets/MIT_KEMAR_normal_pinna.sofa",
    };
    for (const auto& c : candidates) {
        if (!c.empty() && fs::exists(c)) return fs::weakly_canonical(c).string();
    }
    return {};
}

static bool createEngine(const Options& o, const std::string& backend,
                         EngineWrap& w, std::string& err) {
    hrtf::EngineConfig cfg;
    cfg.audio.sampleRate = o.sr;
    cfg.audio.frameSize  = o.frame;
    cfg.hrtfVolume       = 1.0f;

    if (backend == "sofa") {
        std::ifstream f(o.sofaPath, std::ios::binary);
        if (!f) { err = "cannot open SOFA: " + o.sofaPath; return false; }
        w.sofaBytes.assign(std::istreambuf_iterator<char>(f),
                           std::istreambuf_iterator<char>());
        if (w.sofaBytes.size() < 1000) {
            err = "SOFA file too small (placeholder?): " + o.sofaPath;
            return false;
        }
        cfg.sofaData     = w.sofaBytes.data();
        cfg.sofaDataSize = static_cast<int>(w.sofaBytes.size());
        cfg.backend      = hrtf::Backend::kSteamAudio;
    } else if (backend == "direct") {
        std::ifstream f(o.tablePath, std::ios::binary);
        if (!f) { err = "cannot open HRTF table: " + o.tablePath; return false; }
        w.tableBytes.assign(std::istreambuf_iterator<char>(f),
                            std::istreambuf_iterator<char>());
        cfg.hrtfTableData = w.tableBytes.data();
        cfg.hrtfTableSize = static_cast<int>(w.tableBytes.size());
        cfg.backend       = hrtf::Backend::kSofaDirect;
    } else {
        cfg.useDefaultHrtf = true;
        cfg.backend        = hrtf::Backend::kSteamAudio;
    }

    w.engine = hrtf::BinauralEngine::create(cfg, &w.status);
    if (!w.engine) {
        err = std::string("BinauralEngine::create failed: ") +
              hrtf::statusToString(w.status);
        return false;
    }
    w.backendId = w.engine->backendId();

    // 耳平面校准：必须在任何 render()/reset() 之前设置，否则首块会从默认方向滑过去。
    if (o.biasDeg != 0.0f) w.engine->setElevationBiasDeg(o.biasDeg);
    if (o.planeLock) w.engine->setHorizontalPlaneLock(true);
    if (o.tiltDb != 0.0f) w.engine->setSpectralHeightGainDb(o.tiltDb);
    return true;
}

/**
 * 打印「引擎实际渲染的方向」与「实际选中的 HRIR 测量点」。
 *
 * 这是整套校准能不能被信任的关键：ILD/ITD 对仰角完全不敏感，光看它们是看不出
 * 校准有没有生效的。必须能读出 ringEl（选中点真实仰角），并用 ringErr 判断
 * 这次请求是否被静默钳位到了表的边界。
 */
static void printDirectionDiagnostics(const Options& o, const EngineWrap& w) {
    const float effEl =
        hrtf::math::effectiveElevationDeg(o.el, o.biasDeg, !o.planeLock);
    const hrtf::Vec3 d = hrtf::math::normalize(
        hrtf::math::polarToWorld(hrtf::PolarPosition{o.az, effEl, 1.0f}));

    float elMin = -90.0f, elMax = 90.0f;
    w.engine->elevationRangeDeg(&elMin, &elMax);

    std::cout << "\n== 方向诊断 ==\n"
              << "  请求:      az=" << o.az << "° el=" << o.el
              << "°  (bias=" << o.biasDeg << "°, lock="
              << (o.planeLock ? "ON" : "off") << ", tilt=" << o.tiltDb << " dB)\n"
              << "  渲染仰角:  " << effEl << "°   <- 偏置/锁定之后真正用的仰角\n"
              << "  方向向量:  (" << d.x << ", " << d.y << ", " << d.z << ")\n"
              << "  表仰角范围: [" << elMin << "°, " << elMax << "°]\n";

    if (effEl < elMin - 0.5f || effEl > elMax + 0.5f) {
        std::cout << "  ⚠️ 渲染仰角超出表覆盖范围 —— 最近邻会静默钳位到边界，"
                     "本次校准**没有按预期生效**。\n";
    }

    if (w.backendId != 3) {
        std::cout << "  （ring 诊断仅对 --backend direct 有效）\n";
        return;
    }
    hrir::Table table;
    if (!table.loadFromMemory(w.tableBytes)) {
        std::cout << "  表解析失败: " << table.error << "\n";
        return;
    }
    const int idx = table.nearest(d);
    const float ringEl = table.elevationOf(idx);
    std::cout << "  命中测量点: idx=" << idx << "  ringEl=" << ringEl
              << "°  ringErr=" << std::fabs(ringEl - effEl) << "°"
              << (std::fabs(ringEl - effEl) > 5.5f ? "  ⚠️ 误差超过半格" : "")
              << "\n";
}

static const char* backendName(int id) {
    switch (id) {
        case 0:  return "NullRenderer (host 直通，非 HRTF)";
        case 1:  return "Steam Audio · SOFA ✅";
        case 2:  return "Steam Audio · 内置 HRTF（SOFA 未生效/降级）⚠️";
        case 3:  return "原始 HRIR 直接卷积（ITD 保留）✅";
        default: return "未知";
    }
}

/** 渲染一段单声道输入为交织立体声；尾部补零以把 HRTF tail 推干净。 */
static std::vector<float> render(EngineWrap& w, const Options& o,
                                 const std::vector<float>& mono,
                                 float az, float el, float dist, float blend,
                                 bool orbit = false) {
    w.engine->setSourcePosition(hrtf::PolarPosition{az, el, dist});
    w.engine->setListenerOrientation(hrtf::ListenerOrientation{0, 0, 0});
    w.engine->setSpatialBlend(blend);
    w.engine->reset();

    const size_t tail = static_cast<size_t>(o.frame) * 2;
    std::vector<float> padded = mono;
    padded.resize(mono.size() + tail, 0.0f);
    std::vector<float> stereo(padded.size() * 2, 0.0f);

    const int chunk = o.frame;
    for (size_t off = 0; off < padded.size(); off += static_cast<size_t>(chunk)) {
        if (orbit) {
            const float t = static_cast<float>(off) /
                            static_cast<float>(std::max<size_t>(1, mono.size()));
            const float azNow = -180.0f + 360.0f * std::min(1.0f, t);
            w.engine->setSourcePosition(
                hrtf::PolarPosition{azNow, 0.0f, dist});
        }
        const int n = static_cast<int>(
            std::min<size_t>(chunk, padded.size() - off));
        w.engine->process(padded.data() + off, n,
                          stereo.data() + off * 2);
    }
    return stereo;
}

static DirectionMetrics measure(const std::vector<float>& stereo,
                                const Options& o, float az, float el, float dist,
                                const hrir::Table* table = nullptr) {
    DirectionMetrics m = analyzeStereo(
        stereo, o.sr, static_cast<size_t>(o.frame) * 3);
    // elDeg 记录「实际渲染的仰角」而不是请求值：锁定时请求值没有意义，
    // 报告里必须显示引擎真正用了哪个仰角，否则会自欺。
    const float effEl =
        hrtf::math::effectiveElevationDeg(el, o.biasDeg, !o.planeLock);
    m.azDeg = az;
    m.elDeg = effEl;
    m.elRequestedDeg = el;
    m.distM = dist;
    if (table && table->ok) {
        const hrtf::Vec3 d = hrtf::math::normalize(
            hrtf::math::polarToWorld(hrtf::PolarPosition{az, effEl, 1.0f}));
        m.ringElDeg = table->elevationOf(table->nearest(d));
        m.ringErrDeg = std::fabs(m.ringElDeg - effEl);
        m.ringValid = true;
    }
    return m;
}

static std::string elFile(float el) {
    char buf[64];
    std::snprintf(buf, sizeof(buf), "el_%+04.0f.wav", el);
    std::string s(buf);
    std::replace(s.begin(), s.end(), ' ', '0');
    return s;
}

static std::string azFile(float az) {
    char buf[64];
    std::snprintf(buf, sizeof(buf), "az_%+04.0f.wav", az);
    std::string s(buf);
    std::replace(s.begin(), s.end(), ' ', '0');
    return s;
}

// ---------------------------------------------------------------------------

static int runSelftest() {
    using namespace hrtf;
    using namespace hrtf::math;
    auto near = [](float a, float b) { return std::fabs(a - b) < 1e-4f; };
    struct Case { const char* name; bool ok; };
    std::vector<Case> cases;

    const Basis b = orientationToBasis(ListenerOrientation{});
    cases.push_back({"恒等朝向 ahead=(0,0,-1)", near(b.ahead.z, -1)});
    cases.push_back({"恒等朝向 up=(0,1,0)", near(b.up.y, 1)});
    cases.push_back({"恒等朝向 right=(1,0,0)", near(b.right.x, 1)});
    const Vec3 front = polarToWorld(PolarPosition{0, 0, 2});
    cases.push_back({"正前 -> (0,0,-2)", near(front.z, -2)});
    const Vec3 left = polarToWorld(PolarPosition{90, 0, 1});
    cases.push_back({"az=+90 左侧 -> -X", near(left.x, -1)});
    const Vec3 up = polarToWorld(PolarPosition{0, 90, 1});
    cases.push_back({"el=+90 上方 -> +Y", near(up.y, 1)});
    const Vec3 dF = worldToHeadDirection(Vec3{0, 0, -3}, Vec3{0, 0, 0}, b);
    cases.push_back({"世界正前 -> 头部 (0,0,-1)", near(dF.z, -1)});
    const Vec3 dR = worldToHeadDirection(Vec3{3, 0, 0}, Vec3{0, 0, 0}, b);
    cases.push_back({"世界正右 -> 头部 (1,0,0)", near(dR.x, 1)});
    const Vec3 back = headDirToWorld(dR, b);
    cases.push_back({"头部->世界 往返一致", near(back.x, 1)});
    EngineConfig cfg;
    cases.push_back({"距离 0.5m 不衰减", near(distanceGain(0.5f, cfg), 1.0f)});
    cases.push_back({"距离增益单调下降",
                     distanceGain(10.f, cfg) < distanceGain(2.f, cfg)});
    cases.push_back({"maxDistance 处淡出为 0",
                     near(distanceGain(cfg.maxDistanceM, cfg), 0.0f)});

    // 仰角策略：偏置是增量、锁定只置零源项。这四条决定了「校准」到底有没有生效。
    cases.push_back({"仰角策略：bias=0/follow 与原行为一致",
                     near(effectiveElevationDeg(7.0f, 0.0f, true), 7.0f)});
    cases.push_back({"仰角策略：bias 是增量（30+8=38）",
                     near(effectiveElevationDeg(30.0f, 8.0f, true), 38.0f)});
    cases.push_back({"仰角策略：锁定时忽略源仰角",
                     near(effectiveElevationDeg(45.0f, 6.0f, false), 6.0f)});
    cases.push_back({"仰角策略：锁定+bias=0 即耳平面",
                     near(effectiveElevationDeg(45.0f, 0.0f, false), 0.0f)});
    cases.push_back({"仰角策略：锁定后三组源仰角结果相同",
                     near(effectiveElevationDeg(45.0f, 6.0f, false),
                          effectiveElevationDeg(-45.0f, 6.0f, false)) &&
                         near(effectiveElevationDeg(0.0f, 6.0f, false), 6.0f)});
    cases.push_back({"仰角策略：bias=+10 确实抬高（dir.y>0）",
                     polarToWorld(PolarPosition{
                         0.0f, effectiveElevationDeg(0.0f, 10.0f, false), 1.0f})
                             .y > 0.0f});

    // ITD 互相关自检：构造 R = L 延迟 24 样本的信号，期望测出 +0.5 ms。
    // 只有这条也通过，才能把「实测 ITD=0」归因于渲染/数据而非工具 bug。
    {
        constexpr int kSr = 48000;
        constexpr int kDelay = 24;
        constexpr int kFrames = kSr;  // 1 s
        std::vector<float> sig(kFrames * 2, 0.0f);
        uint32_t rng = 0xA5A5A5A5u;
        std::vector<float> l(kFrames, 0.0f);
        for (int i = 0; i < kFrames; ++i) {
            rng ^= rng << 13; rng ^= rng >> 17; rng ^= rng << 5;
            l[i] = (static_cast<float>(rng & 0xFFFFFFu) / 8388608.0f) - 1.0f;
            sig[i * 2 + 0] = l[i];
            if (i >= kDelay) sig[i * 2 + 1] = l[i - kDelay];
        }
        const DirectionMetrics m = analyzeStereo(sig, kSr, 1000);
        const float expectedMs =
            static_cast<float>(kDelay) * 1000.0f / static_cast<float>(kSr);
        cases.push_back({"ITD 互相关自检：已知 24 样本延迟 ≈ +0.5 ms",
                         std::fabs(m.itdMs - expectedMs) < 0.05f});
        std::cout << "  [info] ITD 自检实测 " << m.itdMs
                  << " ms，期望 " << expectedMs << " ms\n";
    }

    int failures = 0;
    std::cout << "== 坐标数学自检 ==\n";
    for (const auto& c : cases) {
        std::cout << (c.ok ? "  [OK]   " : "  [FAIL] ") << c.name << "\n";
        if (!c.ok) ++failures;
    }
    std::cout << "结论: " << (cases.size() - failures) << "/" << cases.size()
              << " 通过\n";
    return failures == 0 ? 0 : 1;
}

int main(int argc, char** argv) {
    Options o;
    std::string err;
    if (!parseArgs(argc, argv, o, err)) {
        std::cerr << "参数错误: " << err << "\n";
        usage(argv[0]);
        return 2;
    }
    if (o.selftest) return runSelftest();

#ifdef HRTF_PROBE_HAS_PHONON
    std::cout << "构建后端: Steam Audio 4.8.1 真 HRTF (macOS universal)\n";
#else
    std::cout << "构建后端: NullRenderer（未找到 libphonon.dylib，非真 HRTF）\n";
#endif

    if (o.sofaPath.empty()) {
        o.sofaPath = findDefaultSofa();
        if (o.sofaPath.empty() && (o.backend == "sofa" || o.diag)) {
            std::cerr << "找不到 SOFA 文件，请用 --sofa 指定。\n";
            return 2;
        }
    }
    if (o.diag) return runPhononDiag(o.sofaPath, o.sr, o.frame);

    // 单声道输入
    std::vector<float> mono;
    int wavSr = 0;
    SourceType st = SourceType::kPulse;
    if (o.source == "sine") st = SourceType::kSine;
    else if (o.source == "pink") st = SourceType::kPink;
    else if (o.source == "white") st = SourceType::kWhite;
    else if (o.source == "pulse") st = SourceType::kPulse;
    else if (o.source == "wav") {
        st = SourceType::kWav;
        if (!readWavMono(o.inputWav, mono, wavSr, &err)) {
            std::cerr << "读 WAV 失败: " << err << "\n";
            return 2;
        }
        if (wavSr != o.sr) {
            std::cout << "提示: 输入 WAV 采样率 " << wavSr << " != --sr " << o.sr
                      << "，未做重采样，分析结果请按源采样率理解。\n";
        }
    } else {
        std::cerr << "未知 --source: " << o.source << "\n";
        return 2;
    }
    if (st != SourceType::kWav) {
        mono = generateMono(st, o.sr, o.seconds);
    }

    fs::create_directories(o.outDir);
    if (o.reportPath.empty()) o.reportPath = (fs::path(o.outDir) / "report.md").string();

    std::ostringstream report;
    report << "# HRTF Probe 报告\n\n"
           << "- 工具：macOS 离线验证中间产物（非最终交付物）\n"
           << "- 采样率 / 块大小：" << o.sr << " Hz / " << o.frame << " 帧\n"
           << "- 音源：" << sourceTypeName(st) << "，时长约 " << o.seconds << " s\n"
           << "- SOFA：`" << o.sofaPath << "`\n"
           << "- 分析口径：跳过前 " << (o.frame * 3)
           << " 帧（引擎 FIFO 延迟），取稳态窗口计算 RMS / ILD / ITD / 谱量\n"
           << "- 耳平面校准：bias=" << o.biasDeg << "° · lock="
           << (o.planeLock ? "ON（忽略源仰角）" : "off") << " · tilt="
           << o.tiltDb << " dB\n\n";

    // ---- 后端对比：三种渲染内核的 ITD / ILD ----
    struct CompareRow {
        std::string name;
        int backendId = -1;
        DirectionMetrics m;
    };
    std::vector<CompareRow> compareRows;
    if (o.compare) {
        std::cout << "\n== 后端对比（az=+90°）==\n";
        for (const std::string bname :
             {std::string("sofa"), std::string("direct"), std::string("default")}) {
            EngineWrap w;
            if (!createEngine(o, bname, w, err)) {
                std::cout << "  " << bname << " 创建失败: " << err << "\n";
                continue;
            }
            const auto stereo = render(w, o, mono, 90.0f, 0.0f, 1.0f, 1.0f);
            auto m = measure(stereo, o, 90.0f, 0.0f, 1.0f);
            compareRows.push_back(CompareRow{bname, w.backendId, m});
            std::cout << "  backend=" << bname << " -> backendId=" << w.backendId
                      << " (" << backendName(w.backendId) << ")  ILD="
                      << m.ildDb << " dB, ITD=" << m.itdMs << " ms\n";
            const std::string path =
                (fs::path(o.outDir) / ("compare_" + bname + ".wav")).string();
            writeWavStereo16(path, stereo, o.sr, &err);
        }
        report << "## 后端对比（az=+90°，pulse 宽带源）\n\n"
               << "| backend | backendId | ILD (dB) | ITD (ms) |\n|---|---:|---:|---:|\n";
        for (const auto& r : compareRows) {
            report << "| " << r.name << " | " << r.backendId << " | "
                   << r.m.ildDb << " | " << r.m.itdMs << " |\n";
        }
        report << "\n- `direct` 为原始 HRIR 直接卷积，不做峰值对齐，因此 ITD 应明显非零；"
                  "`sofa` / `default` 由 Steam Audio 加载，ITD 被剥离（见诊断报告）。\n"
                  "- backendId 来自运行时 `BinauralEngine::backendId()`，"
                  "绝不依据文件名或请求参数推断。\n\n";
    }

    // ---- 主渲染 ----
    EngineWrap w;
    if (!createEngine(o, o.backend, w, err)) {
        std::cerr << "引擎创建失败: " << err << "\n";
        return 2;
    }
    std::cout << "\n== 主渲染 ==\n"
              << "  请求后端: " << o.backend << " | 实际 backendId="
              << w.backendId << " (" << backendName(w.backendId) << ")\n"
              << "  位置: az=" << o.az << "° el=" << o.el
              << "° r=" << o.dist << "m | blend=" << o.blend << "\n";

    if (o.backend == "sofa" && w.backendId == 2) {
        std::cout << "  ⚠️ SOFA 未被接受，已降级到内置 HRTF。\n";
    } else if (o.backend == "sofa" && w.backendId == 1) {
        std::cout << "  ✅ SOFA 已被 Steam Audio 接受并生效（但该后端会剥离 ITD）。\n";
    } else if (o.backend == "direct" && w.backendId == 3) {
        std::cout << "  ✅ 原始 HRIR 直接卷积已启用，ITD 与耳廓谱线索保留。\n";
    }

    const auto mainStereo =
        render(w, o, mono, o.az, o.el, o.dist, o.blend, /*orbit=*/false);
    hrir::Table table;
    const bool haveTable =
        (w.backendId == 3) && table.loadFromMemory(w.tableBytes);
    const auto mainMetrics =
        measure(mainStereo, o, o.az, o.el, o.dist, haveTable ? &table : nullptr);
    std::cout << "  ILD=" << mainMetrics.ildDb << " dB | ITD="
              << mainMetrics.itdMs << " ms | RMS_L=" << mainMetrics.rmsL
              << " RMS_R=" << mainMetrics.rmsR
              << " | H=" << mainMetrics.spectralHeightDb << " dB"
              << " | N1=" << mainMetrics.notchFreqHz << " Hz\n";

    const std::string mainOut = o.outFile.empty()
        ? (fs::path(o.outDir) / azFile(o.az)).string() : o.outFile;
    if (!writeWavStereo16(mainOut, mainStereo, o.sr, &err)) {
        std::cerr << "写 WAV 失败: " << err << "\n";
        return 2;
    }
    std::cout << "  输出: " << mainOut << "\n";

    if (o.printDir) printDirectionDiagnostics(o, w);

    {
        float elMin = -90.0f, elMax = 90.0f;
        w.engine->elevationRangeDeg(&elMin, &elMax);
        const float effEl = hrtf::math::effectiveElevationDeg(
            o.el, o.biasDeg, !o.planeLock);
        report << "## 本次渲染的实际方向\n\n"
               << "- 请求 az=" << o.az << "° el=" << o.el << "°\n"
               << "- **渲染仰角 = " << effEl << "°**（偏置与锁定之后）\n"
               << "- 表覆盖仰角范围：[" << elMin << "°, " << elMax << "°]\n";
        if (effEl < elMin - 0.5f || effEl > elMax + 0.5f) {
            report << "- ⚠️ **渲染仰角超出表覆盖范围**，最近邻已静默钳位到边界。"
                      "本次结果不能用来评价该仰角上的表现。\n";
        }
        report << "\n";
    }

    // ---- 方向扫描 ----
    if (o.sweepStep > 0) {
        std::cout << "\n== 方向扫描 (step=" << o.sweepStep << "°, el=" << o.el
                  << "°) ==\n";
        std::vector<DirectionMetrics> rows;
        for (int az = -180; az < 180; az += o.sweepStep) {
            const auto s = render(w, o, mono, static_cast<float>(az), o.el,
                                  o.dist, 1.0f);
            const auto m = measure(s, o, static_cast<float>(az), o.el, o.dist,
                                   haveTable ? &table : nullptr);
            rows.push_back(m);
            const std::string path = (fs::path(o.outDir) / azFile(az)).string();
            writeWavStereo16(path, s, o.sr, &err);
            std::cout << "  az=" << std::setw(4) << az << "°  ILD="
                      << std::setw(7) << m.ildDb << " dB  ITD="
                      << std::setw(7) << m.itdMs << " ms  H="
                      << std::setw(6) << m.spectralHeightDb << " dB\n";
        }
        report << "## 方向扫描\n\n" << metricsTable(rows) << "\n"
               << sweepConclusion(rows) << "\n";
    }

    // ---- 仰角扫描：固定方位角，改仰角。这是判断「偏置是否真的改变了渲染方向」的主要手段 ----
    if (o.elSweepStep > 0) {
        if (o.planeLock) {
            std::cout << "\n⚠️ --el-sweep 与 --lock 同时使用：锁定后渲染仰角恒等于 bias "
                      << o.biasDeg << "°，所有行会完全相同。想扫仰角请去掉 --lock。\n";
        }
        std::cout << "\n== 仰角扫描 (az=" << o.az << "°, step="
                  << o.elSweepStep << "°) ==\n";
        std::vector<DirectionMetrics> rows;
        const int from = static_cast<int>(std::lround(o.elFrom));
        const int to = static_cast<int>(std::lround(o.elTo));
        for (int el = from; el <= to; el += o.elSweepStep) {
            const auto s = render(w, o, mono, o.az, static_cast<float>(el),
                                  o.dist, 1.0f);
            const auto m = measure(s, o, o.az, static_cast<float>(el), o.dist,
                                   haveTable ? &table : nullptr);
            rows.push_back(m);
            const std::string path =
                (fs::path(o.outDir) / elFile(static_cast<float>(el))).string();
            writeWavStereo16(path, s, o.sr, &err);
            std::cout << "  el=" << std::setw(4) << el << "°  H="
                      << std::setw(7) << m.spectralHeightDb << " dB  N1="
                      << std::setw(5) << m.notchFreqHz << " Hz  ringEl="
                      << std::setw(4) << m.ringElDeg << "°\n";
        }
        report << "## 仰角扫描（az=" << o.az << "°）\n\n" << metricsTable(rows)
               << "\n- 判读口径（**优先看 ringEl**）：\n"
                  "  - `ringEl` 直接来自 HRIR 表，无歧义，是「引擎到底渲染了哪个方向」的唯一硬证据。\n"
                  "  - `N1` 在 el >= −10° 区间随仰角单调上移（6680→8180→9023→9492→10102 Hz），"
                  "可作交叉验证；**下半球不单调**（两个竞争陷波会互跳），不要用它判「偏低」。\n"
                  "  - `H` 趋势同向，但底部有 ~0.8 dB 起伏，且加 `--tilt` 也能让它动，只能作辅证。\n"
                  "- **ILD/ITD 在本表里基本是常数**，不要用它们判断仰角。\n"
                  "- `ringEl` 与 `el渲染` 的差就是最近邻量化误差（当前表 10° 网格，最大 5°）。"
                  "若 `ringErr` 明显大于 5.5°，说明请求超出了表的覆盖范围、被静默钳位了。\n\n";
    }

    // ---- 绕头旋转演示 ----
    if (o.orbit) {
        const auto s = render(w, o, mono, 0.0f, 0.0f, o.dist, 1.0f,
                              /*orbit=*/true);
        const std::string path = (fs::path(o.outDir) / "orbit.wav").string();
        writeWavStereo16(path, s, o.sr, &err);
        std::cout << "\n== 绕头旋转演示 ==\n  输出: " << path
                  << "（az 从 -180° 连续转到 +180°）\n";
        report << "## 绕头旋转演示\n\n生成 `orbit.wav`：方位角随时间从 -180° 连续变化到 "
                  "+180°，用于主观感受声像移动与参数平滑。\n\n";
    }

    report << "## 未验证项与合规提醒\n\n"
           << "- 本报告只说明**离线数值方向性**，不能替代真机听音与延迟/CPU 测量。\n"
           << "- Android 侧的 Oboe 输出、HyperOS 静音、SOFA 在 Android assets 内存加载路径"
              "仍需用户插手机后验证。\n"
           << "- ⚠️ **许可**：当前 SOFA 文件自身的 `License` 属性写的是 "
              "`\"No license provided, ask the author for permission\"`，"
              "与「仅需署名」的通行表述冲突。本机技术验证可用，"
              "**正式分发前必须取得授权或替换为 SADIE II（Apache-2.0）**。"
              "详见 `hrtf-engine/THIRD_PARTY_NOTICES.md`。\n";

    std::ofstream rf(o.reportPath);
    if (rf) rf << report.str();
    std::cout << "\n报告: " << o.reportPath << "\n";
    std::cout << "试听: afplay " << mainOut << "\n";
    return 0;
}
