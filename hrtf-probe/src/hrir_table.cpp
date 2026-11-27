#include "hrir_table.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <iterator>

namespace hrir {
namespace {

constexpr char kMagic[8] = {'H', 'R', 'T', 'F', 'T', 'B', 'L', '1'};
constexpr float kRadToDeg = 57.29577951308232f;

uint32_t readU32(const uint8_t* p) {
    uint32_t v = 0;
    std::memcpy(&v, p, 4);
    return v;
}

}  // namespace

bool Table::load(const std::string& path) {
    std::ifstream f(path, std::ios::binary);
    if (!f) {
        error = "cannot open table: " + path;
        return false;
    }
    std::vector<uint8_t> bytes{std::istreambuf_iterator<char>(f),
                               std::istreambuf_iterator<char>()};
    return loadFromMemory(bytes);
}

bool Table::loadFromMemory(const std::vector<uint8_t>& bytes) {
    if (bytes.size() < 32 || std::memcmp(bytes.data(), kMagic, 8) != 0) {
        error = "bad magic (not a HRTFTBL1 table)";
        return false;
    }
    const uint32_t version = readU32(bytes.data() + 8);
    numPos = static_cast<int>(readU32(bytes.data() + 12));
    numTaps = static_cast<int>(readU32(bytes.data() + 16));
    const uint32_t channels = readU32(bytes.data() + 20);
    sampleRate = static_cast<int>(readU32(bytes.data() + 24));

    if (version != 1 || numPos <= 0 || numTaps <= 0 || channels != 2) {
        error = "invalid header";
        return false;
    }
    const size_t dirBytes = static_cast<size_t>(numPos) * 3u * 4u;
    const size_t irBytes = static_cast<size_t>(numPos) * 2u * numTaps * 4u;
    if (bytes.size() < 32 + dirBytes + irBytes) {
        error = "truncated table (need " +
                std::to_string(32 + dirBytes + irBytes) + " bytes)";
        return false;
    }

    dirs.resize(static_cast<size_t>(numPos) * 3u);
    std::memcpy(dirs.data(), bytes.data() + 32, dirBytes);

    elMinDeg = 90.0f;
    elMaxDeg = -90.0f;
    for (int i = 0; i < numPos; ++i) {
        const float y = std::max(-1.0f, std::min(1.0f, dirs[3 * i + 1]));
        const float el = std::asin(y) * kRadToDeg;
        elMinDeg = std::min(elMinDeg, el);
        elMaxDeg = std::max(elMaxDeg, el);
    }
    ok = true;
    return true;
}

int Table::nearest(const hrtf::Vec3& d) const {
    if (!ok) return -1;
    int best = 0;
    float bestDot = -2.0f;
    for (int i = 0; i < numPos; ++i) {
        const float v = d.x * dirs[3 * i + 0] + d.y * dirs[3 * i + 1] +
                        d.z * dirs[3 * i + 2];
        if (v > bestDot) {  // 与渲染器一致：严格 >，平局保留先遍历到的
            bestDot = v;
            best = i;
        }
    }
    return best;
}

float Table::elevationOf(int idx) const {
    if (!ok || idx < 0 || idx >= numPos) return 0.0f;
    const float y = std::max(-1.0f, std::min(1.0f, dirs[3 * idx + 1]));
    return std::asin(y) * kRadToDeg;
}

}  // namespace hrir
