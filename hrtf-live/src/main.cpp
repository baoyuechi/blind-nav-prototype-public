#include <atomic>
#include <chrono>
#include <csignal>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <iterator>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "hrtf/hrtf_engine.h"

#include "audio_output.h"
#include "http_server.h"
#include "live_state.h"

#ifndef HRTF_LIVE_WEB_DIR
#define HRTF_LIVE_WEB_DIR ""
#endif
#ifndef HRTF_LIVE_DEFAULT_SOFA
#define HRTF_LIVE_DEFAULT_SOFA ""
#endif
#ifndef HRTF_LIVE_DEFAULT_TABLE
#define HRTF_LIVE_DEFAULT_TABLE ""
#endif

namespace fs = std::filesystem;

static volatile sig_atomic_t gQuit = 0;
static void onSignal(int) { gQuit = 1; }

namespace {

std::string jsonEscape(const std::string& s) {
    std::string o;
    for (char c : s) {
        switch (c) {
            case '"':  o += "\\\""; break;
            case '\\': o += "\\\\"; break;
            case '\n': o += "\\n"; break;
            case '\r': o += "\\r"; break;
            case '\t': o += "\\t"; break;
            default:   o += c;
        }
    }
    return o;
}

std::string readFile(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    if (!f) return {};
    return std::string(std::istreambuf_iterator<char>(f),
                       std::istreambuf_iterator<char>());
}

bool has(const HttpRequest& r, const std::string& k) {
    return r.query.find(k) != r.query.end();
}
float getF(const HttpRequest& r, const std::string& k, float fallback) {
    auto it = r.query.find(k);
    if (it == r.query.end()) return fallback;
    try { return std::stof(it->second); } catch (...) { return fallback; }
}
int getI(const HttpRequest& r, const std::string& k, int fallback) {
    auto it = r.query.find(k);
    if (it == r.query.end()) return fallback;
    try { return std::stoi(it->second); } catch (...) { return fallback; }
}

struct App {
    LiveState state;
    std::unique_ptr<hrtf::BinauralEngine> engine;
    std::vector<uint8_t> sofaBytes;
    std::vector<uint8_t> tableBytes;
    std::unique_ptr<AudioOutput> audio;
    std::string webDir = HRTF_LIVE_WEB_DIR;
    std::string sofaPath = HRTF_LIVE_DEFAULT_SOFA;
    std::string tablePath = HRTF_LIVE_DEFAULT_TABLE;
    int port = 8787;

    bool loadSofa(std::string& err) {
        if (state.sofaPath.empty()) state.sofaPath = sofaPath;
        std::ifstream f(state.sofaPath, std::ios::binary);
        if (!f) { err = "cannot open SOFA: " + state.sofaPath; return false; }
        sofaBytes.assign(std::istreambuf_iterator<char>(f),
                         std::istreambuf_iterator<char>());
        if (sofaBytes.size() < 1000) {
            err = "SOFA too small (placeholder?): " + state.sofaPath;
            return false;
        }
        return true;
    }

    bool loadTable(std::string& err) {
        std::ifstream f(tablePath, std::ios::binary);
        if (!f) { err = "cannot open HRTF table: " + tablePath; return false; }
        tableBytes.assign(std::istreambuf_iterator<char>(f),
                          std::istreambuf_iterator<char>());
        if (tableBytes.size() < 64) {
            err = "HRTF table too small; run export_hrtf_table.py";
            return false;
        }
        return true;
    }

    /** backend: 0=原始HRIR卷积(默认) 1=Steam Audio SOFA 2=Steam Audio 内置HRTF */
    bool createEngine(int backend, std::string& err) {
        hrtf::EngineConfig cfg;
        cfg.audio.sampleRate = state.sampleRate;
        cfg.audio.frameSize  = state.frameSize;
        if (backend == 0) {
            if (tableBytes.empty()) { loadTable(err); }
            if (tableBytes.empty()) return false;
            cfg.backend        = hrtf::Backend::kSofaDirect;
            cfg.hrtfTableData  = tableBytes.data();
            cfg.hrtfTableSize  = static_cast<int>(tableBytes.size());
        } else if (backend == 1) {
            cfg.backend      = hrtf::Backend::kSteamAudio;
            cfg.sofaData     = sofaBytes.data();
            cfg.sofaDataSize = static_cast<int>(sofaBytes.size());
        } else {
            cfg.backend        = hrtf::Backend::kSteamAudio;
            cfg.useDefaultHrtf = true;
        }
        hrtf::Status st = hrtf::Status::Ok;
        auto e = hrtf::BinauralEngine::create(cfg, &st);
        if (!e) {
            err = std::string("engine create failed: ") + hrtf::statusToString(st);
            return false;
        }
        engine = std::move(e);
        state.engineRaw.store(engine.get(), std::memory_order_release);
        state.backendId.store(engine->backendId(), std::memory_order_relaxed);
        state.appliedBackend = backend;

        // 后端可能没有完整的仰角覆盖（HRIR 表常常缺下半球）。让界面能如实告警，
        // 而不是让用户对着一个「静默钳位」的滑杆调到天亮。
        float elMin = -90.0f, elMax = 90.0f;
        engine->elevationRangeDeg(&elMin, &elMax);
        state.elRangeMin.store(elMin, std::memory_order_relaxed);
        state.elRangeMax.store(elMax, std::memory_order_relaxed);

        err.clear();
        return true;
    }

    std::string statusJson() const {
        std::ostringstream o;
        // 渲染仰角在控制面算，不依赖音频回调 —— 未播放时界面也要显示正确值，
        // 否则滑杆是 −12° 而读数是 0°，用户会以为校准没生效。
        const float bias = state.elevBias.load(std::memory_order_relaxed);
        const float elReq = state.el.load(std::memory_order_relaxed);
        const bool lock = state.elevLock.load(std::memory_order_relaxed);
        const float elEff = lock ? bias
                                 : std::max(-90.0f, std::min(90.0f, elReq + bias));
        o << "{"
          << "\"playing\":" << (audio && audio->running() ? "true" : "false")
          << ",\"backendId\":" << state.backendId.load(std::memory_order_relaxed)
          << ",\"backendReq\":" << state.backendReq.load(std::memory_order_relaxed)
          << ",\"az\":" << state.az.load(std::memory_order_relaxed)
          << ",\"el\":" << state.el.load(std::memory_order_relaxed)
          << ",\"dist\":" << state.dist.load(std::memory_order_relaxed)
          << ",\"gain\":" << state.gain.load(std::memory_order_relaxed)
          << ",\"blend\":" << state.blend.load(std::memory_order_relaxed)
          << ",\"src\":" << state.sourceType.load(std::memory_order_relaxed)
          << ",\"frames\":" << state.framesPerCallback.load(std::memory_order_relaxed)
          << ",\"callbacks\":" << state.callbackCount.load(std::memory_order_relaxed)
          << ",\"ild\":" << state.lastIld.load(std::memory_order_relaxed)
          << ",\"elevBias\":" << bias
          << ",\"elevLock\":" << (lock ? "true" : "false")
          << ",\"tiltDb\":" << state.tiltDb.load(std::memory_order_relaxed)
          << ",\"elEff\":" << elEff
          << ",\"elMin\":" << state.elRangeMin.load(std::memory_order_relaxed)
          << ",\"elMax\":" << state.elRangeMax.load(std::memory_order_relaxed)
          << ",\"sampleRate\":" << state.sampleRate
          << ",\"frameSize\":" << state.frameSize
          << ",\"deviceIndex\":" << state.appliedDevice
          << ",\"device\":\"" << jsonEscape(state.activeDeviceName) << "\""
          << ",\"sofa\":\"" << jsonEscape(fs::path(state.sofaPath).filename().string()) << "\""
          << ",\"error\":\"" << jsonEscape(state.lastError) << "\""
          << "}";
        return o.str();
    }

    std::string devicesJson() const {
        std::ostringstream o;
        o << "{\"devices\":[";
        o << "{\"index\":-1,\"name\":\"系统默认输出（跟随系统）\",\"channels\":2,\"default\":false}";
        for (size_t i = 0; i < state.devices.size(); ++i) {
            const auto& d = state.devices[i];
            o << ",{\"index\":" << i
              << ",\"name\":\"" << jsonEscape(d.name) << "\""
              << ",\"channels\":" << d.channels
              << ",\"default\":" << (d.isDefault ? "true" : "false") << "}";
        }
        o << "]}";
        return o.str();
    }

    /** backend / device 切换：先同步停流，再重建，最后按需恢复播放。 */
    void reconfigure(int wantBackend, int wantDevice) {
        std::lock_guard<std::mutex> lk(state.controlMutex);
        const bool needBackend = (wantBackend != state.appliedBackend);
        const bool needDevice = (wantDevice != state.appliedDevice);
        if (!needBackend && !needDevice) return;

        const bool wasPlaying = audio && audio->running();
        if (audio) audio->stop();
        state.engineRaw.store(nullptr, std::memory_order_release);

        if (needDevice) {
            std::string uid, name;
            if (wantDevice >= 0 &&
                wantDevice < static_cast<int>(state.devices.size())) {
                uid = state.devices[wantDevice].uid;
                name = state.devices[wantDevice].name;
            } else {
                name = "系统默认输出";
            }
            if (audio) audio->applyDeviceUid(uid);
            state.activeDeviceUid = uid;
            state.activeDeviceName = name;
            state.appliedDevice = wantDevice;
        }

        if (needBackend) {
            engine.reset();
            createEngine(wantBackend, state.lastError);
        }

        // 重建引擎后旧引擎的参数缓存全部作废，必须让下一块无条件重发。
        // 漏掉这一步的话，新引擎会停在 (0,0,1)，界面却继续显示旧值 ——
        // 使用者会误以为「换了后端就把设置弄丢了」。
        if (needBackend && audio) audio->invalidateParamsCache();

        if (wasPlaying && audio) audio->start();
    }

    HttpResponse handle(const HttpRequest& req) {
        HttpResponse res;
        if (req.path == "/" || req.path == "/index.html") {
            const std::string html = readFile(webDir + "/index.html");
            if (html.empty()) {
                res.status = 404;
                res.contentType = "text/plain; charset=utf-8";
                res.body = "index.html not found under " + webDir;
                return res;
            }
            res.contentType = "text/html; charset=utf-8";
            res.body = html;
            return res;
        }
        if (req.path == "/api/status") { res.body = statusJson(); return res; }
        if (req.path == "/api/devices") { res.body = devicesJson(); return res; }

        if (req.path == "/api/start") {
            std::lock_guard<std::mutex> lk(state.controlMutex);
            if (!audio || !audio->start()) {
                state.lastError = audio ? audio->lastError() : "audio not ready";
            } else {
                state.lastError.clear();
            }
            state.playing.store(audio && audio->running());
            res.body = statusJson();
            return res;
        }
        if (req.path == "/api/stop") {
            std::lock_guard<std::mutex> lk(state.controlMutex);
            if (audio) audio->stop();
            state.playing.store(false);
            res.body = statusJson();
            return res;
        }
        if (req.path == "/api/set") {
            state.az.store(getF(req, "az", state.az.load()));
            state.el.store(getF(req, "el", state.el.load()));
            state.dist.store(std::max(0.1f, getF(req, "dist", state.dist.load())));
            state.gain.store(std::max(0.0f, std::min(1.0f,
                getF(req, "gain", state.gain.load()))));
            state.blend.store(std::max(0.0f, std::min(1.0f,
                getF(req, "blend", state.blend.load()))));
            state.sourceType.store(std::max(0, std::min(3,
                getI(req, "src", state.sourceType.load()))));
            // 耳平面校准。bias 在 UI 侧限 ±20，这里只做最终兜底。
            state.elevBias.store(std::max(-30.0f, std::min(30.0f,
                getF(req, "bias", state.elevBias.load()))));
            state.tiltDb.store(std::max(-6.0f, std::min(6.0f,
                getF(req, "tilt", state.tiltDb.load()))));
            if (has(req, "lock")) state.elevLock.store(getI(req, "lock", 1) != 0);
            const int wantBackend = std::max(0, std::min(2,
                getI(req, "backend", state.backendReq.load())));
            const int wantDevice = getI(req, "device", state.deviceReq.load());
            if (has(req, "backend")) state.backendReq.store(wantBackend);
            if (has(req, "device")) state.deviceReq.store(wantDevice);
            reconfigure(state.backendReq.load(), state.deviceReq.load());
            res.body = statusJson();
            return res;
        }
        res.status = 404;
        res.body = "{\"error\":\"not found\"}";
        return res;
    }
};

void printHelp(const char* p) {
    std::cout
        << "hrtf_live — 实时双耳空间音频监听台（macOS）\n\n"
        << "用法: " << p << " [选项]\n"
        << "  --port N        本地 HTTP 端口（默认 8787，占用则自动 +1）\n"
        << "  --sofa PATH     SOFA 文件\n"
        << "  --table PATH     原始 HRIR 二进制表（默认后端使用）\n"
        << "  --web DIR       GUI 页面目录（默认编译期路径）\n"
        << "  --sr HZ         采样率（默认 48000）\n"
        << "  --frame N       音频回调块大小（默认 512）\n"
        << "  --no-browser    不自动打开浏览器\n"
        << "  --selfcheck     只做静音自检后退出（不启动服务、不播放声音）\n"
        << "  --help          帮助\n";
}

}  // namespace

int main(int argc, char** argv) {
    App app;
    bool noBrowser = false;
    bool selfcheck = false;
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        auto next = [&]() -> std::string {
            return (i + 1 < argc) ? argv[++i] : std::string{};
        };
        if (a == "--help" || a == "-h") { printHelp(argv[0]); return 0; }
        else if (a == "--port")       app.port = std::stoi(next());
        else if (a == "--sofa")       app.sofaPath = next();
        else if (a == "--table")      app.tablePath = next();
        else if (a == "--web")        app.webDir = next();
        else if (a == "--sr")         app.state.sampleRate = std::stoi(next());
        else if (a == "--frame")      app.state.frameSize = std::stoi(next());
        else if (a == "--no-browser") noBrowser = true;
        else if (a == "--selfcheck")  selfcheck = true;
        else { std::cerr << "unknown option: " << a << "\n"; return 2; }
    }

    std::string err;
    if (!app.loadSofa(err)) { std::cerr << "SOFA: " << err << "\n"; return 2; }
    if (!app.loadTable(err)) { std::cerr << "HRTF table: " << err << "\n"; return 2; }
    if (!app.createEngine(0, err)) { std::cerr << "Engine: " << err << "\n"; return 2; }

    std::string defaultName, defaultUid;
    app.state.devices = listOutputDevices(defaultName, defaultUid);
    app.state.activeDeviceName = defaultName.empty() ? "系统默认输出" : defaultName;
    app.state.activeDeviceUid = defaultUid;
    app.state.appliedDevice = -1;

    app.audio = std::make_unique<AudioOutput>(
        app.state, app.state.sampleRate, app.state.frameSize);
    const bool queueOk = app.audio->open();   // 只创建队列，不播放

    const int bid = app.state.backendId.load();
    const char* bname = bid == 3 ? "原始 HRIR 卷积（ITD 保留）" :
                        bid == 1 ? "Steam Audio SOFA（ITD 被剥离）" :
                        bid == 2 ? "Steam Audio 内置 HRTF" : "未知";
    std::cout << "== hrtf_live ==\n"
              << "  默认 SDK 后端: " << bid << " (" << bname << ")\n"
              << "  采样率/块: " << app.state.sampleRate << " Hz / "
              << app.state.frameSize << " 帧\n"
              << "  输出设备: " << app.state.activeDeviceName << "\n"
              << "  音频队列: " << (queueOk ? "就绪" : app.audio->lastError())
              << "\n  输出设备数: " << app.state.devices.size() << "\n";

    if (!queueOk) return 2;
    if (defaultName.find("扬声器") != std::string::npos ||
        defaultName.find("Speakers") != std::string::npos) {
        std::cout << "  ⚠️ 当前默认输出是外放；双耳渲染必须戴耳机，"
                     "请在界面「输出设备」里切换到耳机。\n";
    }

    if (selfcheck) {
        std::cout << "自检完成：SOFA/引擎/AudioQueue/设备枚举均就绪，"
                     "未启动服务、未播放声音。\n";
        app.state.engineRaw.store(nullptr, std::memory_order_release);
        app.engine.reset();
        return 0;
    }

    HttpServer server(app.port, [&app](const HttpRequest& r) {
        return app.handle(r);
    });
    int actualPort = app.port;
    if (!server.listenOn(actualPort)) {
        std::cerr << "无法绑定本地端口 " << app.port << "\n";
        return 2;
    }
    const std::string url = "http://127.0.0.1:" + std::to_string(actualPort);
    std::cout << "  GUI: " << url << "\n"
              << "  默认不播放；请在页面点「开始监听」并戴上耳机。Ctrl+C 退出。\n";

    if (!noBrowser) {
        std::system(("open \"" + url + "\"").c_str());
    }

    std::signal(SIGINT, onSignal);
    std::signal(SIGTERM, onSignal);
    std::thread serverThread([&server]() { server.serve(); });
    while (!gQuit) {
        std::this_thread::sleep_for(std::chrono::milliseconds(200));
    }
    server.requestStop();
    serverThread.join();

    app.audio->stop();
    app.state.engineRaw.store(nullptr, std::memory_order_release);
    app.engine.reset();
    std::cout << "已停止。\n";
    return 0;
}
