#include "session.h"

#include <cstring>
#include <mutex>
#include <unordered_map>

#include <android/log.h>

namespace {

constexpr const char* kTag = "SpatialJni";

std::mutex gMutex;
std::unordered_map<jlong, std::shared_ptr<Session>> gSessions;
jlong gNextHandle = 1;

/** .bin magic："HRTFTBL1"，与 tools/export_hrtf_table.py 一致 */
constexpr char kMagic[8] = {'H', 'R', 'T', 'F', 'T', 'B', 'L', '1'};

bool looksLikeTable(const uint8_t* data, int size) {
    if (!data || size < 32) return false;
    return std::memcmp(data, kMagic, 8) == 0;
}

}  // namespace

Session::~Session() {
    // 顺序是有意的：先停流（close 会等回调返回），再放 tick/engine。
    // AudioOutput 内部持有 engine_/tick_ 裸指针，必须最先释放。
    if (out) out->stop();
    out.reset();
    tick.reset();
    engine.reset();
    tableBytes.clear();
}

jlong sessionCreate(int sampleRate, int frameSize, const uint8_t* table, int tableBytes,
                    int* outError) {
    if (outError) *outError = 0;
    if (!looksLikeTable(table, tableBytes)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "create: table missing or bad magic (size=%d)", tableBytes);
        if (outError) *outError = static_cast<int>(hrtf::Status::ErrSofaLoadFailed);
        return 0;
    }

    auto s = std::make_shared<Session>();
    s->tableBytes.assign(table, table + tableBytes);

    hrtf::EngineConfig cfg;
    cfg.audio.sampleRate = sampleRate;
    cfg.audio.frameSize = frameSize;
    cfg.audio.outChannels = 2;
    cfg.backend = hrtf::Backend::kSofaDirect;
    cfg.hrtfTableData = s->tableBytes.data();
    cfg.hrtfTableSize = static_cast<int>(s->tableBytes.size());
    // 响度恒定：紧迫度只编码在 tick 频率里。引擎的距离增益是物理响度模型，
    // 与判决边界（2.0/3.5 m）不对齐，且"远处小声"对安全提示等于漏报。
    cfg.distanceGainEnabled = false;

    hrtf::Status st = hrtf::Status::Ok;
    s->engine = hrtf::BinauralEngine::create(cfg, &st);
    if (!s->engine || st != hrtf::Status::Ok) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "create: engine failed (%s)",
                            hrtf::statusToString(st));
        if (outError) *outError = static_cast<int>(st);
        return 0;
    }

    s->tick = std::make_unique<TickSource>();
    s->tick->prepare(sampleRate);

    s->out = std::make_shared<AudioOutput>(s->engine.get(), s->tick.get(), sampleRate);

    std::lock_guard<std::mutex> lk(gMutex);
    const jlong h = gNextHandle++;
    gSessions[h] = std::move(s);
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "create: handle=%lld backendId=%d tableKB=%d", (long long)h,
                        gSessions[h]->engine->backendId(), tableBytes / 1024);
    return h;
}

std::shared_ptr<Session> sessionGet(jlong handle) {
    std::lock_guard<std::mutex> lk(gMutex);
    auto it = gSessions.find(handle);
    return it == gSessions.end() ? nullptr : it->second;
}

void sessionRelease(jlong handle) {
    std::shared_ptr<Session> s;
    {
        std::lock_guard<std::mutex> lk(gMutex);
        auto it = gSessions.find(handle);
        if (it == gSessions.end()) return;
        s = it->second;         // 先拿一份引用，出锁再停，避免持锁做 I/O
        gSessions.erase(it);    // 表里的引用消失；s 还活着
    }
    if (s && s->out) s->out->stop();
}
