#include "wav_io.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>

namespace {

uint16_t rd16(const uint8_t* p) {
    return static_cast<uint16_t>(p[0] | (p[1] << 8));
}
uint32_t rd32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0] | (p[1] << 8) | (p[2] << 16) |
                                 (static_cast<uint32_t>(p[3]) << 24));
}
void wr16(uint8_t* p, uint16_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
}
void wr32(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFF);
}

float clampSample(float v) {
    return std::max(-1.0f, std::min(1.0f, v));
}

bool writeWav16(const std::string& path, const std::vector<float>& interleaved,
                int sampleRate, int channels, std::string* error) {
    if (channels < 1 || sampleRate <= 0) {
        if (error) *error = "invalid sampleRate/channels";
        return false;
    }
    const size_t frames = interleaved.size() / static_cast<size_t>(channels);
    const uint32_t dataBytes =
        static_cast<uint32_t>(frames * channels * sizeof(int16_t));

    uint8_t hdr[44] = {};
    std::memcpy(hdr + 0, "RIFF", 4);
    wr32(hdr + 4, 36 + dataBytes);
    std::memcpy(hdr + 8, "WAVE", 4);
    std::memcpy(hdr + 12, "fmt ", 4);
    wr32(hdr + 16, 16);                 // PCM fmt chunk size
    wr16(hdr + 20, 1);                  // PCM
    wr16(hdr + 22, static_cast<uint16_t>(channels));
    wr32(hdr + 24, static_cast<uint32_t>(sampleRate));
    wr32(hdr + 28, static_cast<uint32_t>(sampleRate * channels * 2));
    wr16(hdr + 32, static_cast<uint16_t>(channels * 2));
    wr16(hdr + 34, 16);
    std::memcpy(hdr + 36, "data", 4);
    wr32(hdr + 40, dataBytes);

    std::ofstream f(path, std::ios::binary);
    if (!f) {
        if (error) *error = "cannot open for write: " + path;
        return false;
    }
    f.write(reinterpret_cast<const char*>(hdr), 44);

    std::vector<int16_t> buf(frames * channels);
    for (size_t i = 0; i < frames * channels; ++i) {
        buf[i] = static_cast<int16_t>(
            std::lround(clampSample(interleaved[i]) * 32767.0f));
    }
    f.write(reinterpret_cast<const char*>(buf.data()),
            static_cast<std::streamsize>(buf.size() * sizeof(int16_t)));
    return f.good();
}

}  // namespace

bool readWavMono(const std::string& path, std::vector<float>& outMono,
                 int& outSampleRate, std::string* error) {
    std::ifstream f(path, std::ios::binary);
    if (!f) {
        if (error) *error = "cannot open: " + path;
        return false;
    }
    std::vector<uint8_t> raw((std::istreambuf_iterator<char>(f)),
                             std::istreambuf_iterator<char>());
    if (raw.size() < 44 || std::memcmp(raw.data(), "RIFF", 4) != 0 ||
        std::memcmp(raw.data() + 8, "WAVE", 4) != 0) {
        if (error) *error = "not a RIFF/WAVE file";
        return false;
    }

    int channels = 0, bits = 0, format = 0, sampleRate = 0;
    size_t dataOff = 0, dataSize = 0;
    for (size_t p = 12; p + 8 <= raw.size();) {
        const uint32_t sz = rd32(raw.data() + p + 4);
        const char* id = reinterpret_cast<const char*>(raw.data() + p);
        if (std::memcmp(id, "fmt ", 4) == 0 && sz >= 16 && p + 8 + 16 <= raw.size()) {
            format = rd16(raw.data() + p + 8);
            channels = rd16(raw.data() + p + 10);
            sampleRate = static_cast<int>(rd32(raw.data() + p + 12));
            bits = rd16(raw.data() + p + 22);
        } else if (std::memcmp(id, "data", 4) == 0) {
            dataOff = p + 8;
            dataSize = sz;
            break;
        }
        p += 8 + sz + (sz & 1u);  // chunks 按偶数字节对齐
    }
    if (dataOff == 0 || channels < 1 || sampleRate <= 0) {
        if (error) *error = "missing/invalid fmt or data chunk";
        return false;
    }
    const bool isFloat = (format == 3 && bits == 32);
    const bool isPcm16 = (format == 1 && bits == 16);
    if (!isFloat && !isPcm16) {
        if (error) *error = "only PCM16 and IEEE float32 WAV are supported";
        return false;
    }

    const size_t bytesPerSample = bits / 8;
    const size_t frames =
        std::min(dataSize, raw.size() - dataOff) / (bytesPerSample * channels);
    outMono.assign(frames, 0.0f);
    for (size_t i = 0; i < frames; ++i) {
        float acc = 0.0f;
        for (int c = 0; c < channels; ++c) {
            const uint8_t* p = raw.data() + dataOff +
                               (i * channels + c) * bytesPerSample;
            if (isPcm16) {
                acc += static_cast<float>(static_cast<int16_t>(rd16(p))) / 32768.0f;
            } else {
                uint32_t u = rd32(p);
                float v;
                std::memcpy(&v, &u, sizeof(float));
                acc += v;
            }
        }
        outMono[i] = acc / static_cast<float>(channels);
    }
    outSampleRate = sampleRate;
    return true;
}

bool writeWavStereo16(const std::string& path, const std::vector<float>& stereo,
                      int sampleRate, std::string* error) {
    return writeWav16(path, stereo, sampleRate, 2, error);
}

bool writeWavMono16(const std::string& path, const std::vector<float>& mono,
                    int sampleRate, std::string* error) {
    return writeWav16(path, mono, sampleRate, 1, error);
}
