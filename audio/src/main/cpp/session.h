#pragma once

#include <jni.h>

#include <atomic>
#include <memory>
#include <vector>

#include "audio_output.h"
#include "hrtf/hrtf_engine.h"
#include "tick_source.h"

/**
 * 一个音频会话 = 表字节 + 引擎 + tick 源 + Oboe 输出。
 *
 * 句柄表用 `shared_ptr`：`getHolder()` 在锁内拷一份强引用返回，
 * `nativeDestroy` 只做 stop + erase，真正的析构由最后一个引用触发。
 * 这样修掉了 hrtfdemo 里"解锁后返回裸指针、并发 destroy 即 use-after-free"的缺陷。
 * 句柄单调递增、永不复用，天然免疫 ABA。
 */
struct Session {
    std::vector<uint8_t> tableBytes;   // 必须比 engine 活得久
    std::unique_ptr<hrtf::BinauralEngine> engine;
    std::unique_ptr<TickSource> tick;
    std::shared_ptr<AudioOutput> out;  // 持 engine/tick 裸指针，必须最先析构
    std::atomic<int> lastError{0};

    ~Session();
};

/** 注册一个新会话，返回非零句柄；失败返回 0 并置 error。 */
jlong sessionCreate(int sampleRate, int frameSize, const uint8_t* table, int tableBytes,
                    int* outError);

std::shared_ptr<Session> sessionGet(jlong handle);

/** stop + 从表里摘除。幂等。 */
void sessionRelease(jlong handle);
