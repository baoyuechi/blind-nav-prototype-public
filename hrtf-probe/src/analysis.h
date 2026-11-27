#pragma once

#include <string>
#include <vector>

struct DirectionMetrics {
    float azDeg = 0.0f;
    float elDeg = 0.0f;           // 实际渲染的仰角（偏置/锁定之后）
    float elRequestedDeg = 0.0f;  // 调用方请求的仰角；锁定时与 elDeg 不同
    float distM = 1.0f;
    double rmsL = 0.0;   // linear
    double rmsR = 0.0;   // linear
    float ildDb = 0.0f;  // 20*log10(rmsL/rmsR)：>0 左耳更强
    float itdMs = 0.0f;  // >0 表示 L 领先 R（左方声源应 >0）
    float peakL = 0.0f;
    float peakR = 0.0f;
    size_t analyzedFrames = 0;

    // ---- 与仰角相关的谱量。ILD/ITD 在 az=0 时对仰角完全无感，必须靠这些判断 ----

    /**
     * 谱高度代理量 H = 10·log10( 7–11 kHz 平均功率 / 1.5–3.6 kHz 平均功率 )，左右耳先平均。
     *
     * 依据 Shaw (1972) 与 Lee 的「音高效应」：7–8 kHz 能量越强，越倾向被听成更高。
     * **只能在同方位、同数据集内做相对比较**：az=±90 时头部遮挡会污染高频，
     * 不同数据集的麦克风/耳道频响也不同；且 EQ 能让 H 上升却不改变方向。
     * 它永远不能单独作为「方向正确」的证据，必须与 ringElDeg 联读。
     */
    float spectralHeightDb = 0.0f;

    /** 4–14 kHz 内最深凹陷的中心频率与相对深度（耳廓 N1 的粗测）。 */
    float notchFreqHz = 0.0f;
    float notchDepthDb = 0.0f;

    /** 实际选中的 HRIR 测量点仰角与它相对请求方向的误差（仅 direct 后端可算）。 */
    float ringElDeg = 0.0f;
    float ringErrDeg = 0.0f;
    bool  ringValid = false;
};

/**
 * 分析交织立体声的方向线索。
 * @param skipFrames 跳过开头（引擎 FIFO 会引入 <=1 个 frameSize 的延迟）
 * @param windowFrames 只取稳态窗口（默认 0.5 s）
 */
DirectionMetrics analyzeStereo(const std::vector<float>& stereo, int sampleRate,
                               size_t skipFrames, size_t windowFrames = 0);

/** 依据 ILD/ITD 单调性与对称性给出可读结论（不做 PASS/FAIL 伪装）。 */
std::string sweepConclusion(const std::vector<DirectionMetrics>& rows);

/** Markdown 表格。 */
std::string metricsTable(const std::vector<DirectionMetrics>& rows);
