#pragma once

#include <cstdint>
#include <string>
#include <vector>

// 最小 RIFF/WAVE 读写：只读 PCM16 与 IEEE float32，只写 PCM16。
// 不引入 libsndfile 等额外依赖，保证 macOS 上 cmake 一条命令即可构建。

struct WavData {
    int sampleRate = 0;
    int channels = 0;
    std::vector<float> samples;  // 交织；范围 [-1, 1]
};

/** 读 WAV。支持 16-bit PCM 与 32-bit float；多声道会下混为单声道。 */
bool readWavMono(const std::string& path, std::vector<float>& outMono,
                 int& outSampleRate, std::string* error = nullptr);

/** 写 16-bit PCM 立体声 WAV（interleaved）。 */
bool writeWavStereo16(const std::string& path, const std::vector<float>& stereo,
                      int sampleRate, std::string* error = nullptr);

/** 写 16-bit PCM 单声道 WAV（用于对比 / 试听干声）。 */
bool writeWavMono16(const std::string& path, const std::vector<float>& mono,
                    int sampleRate, std::string* error = nullptr);
