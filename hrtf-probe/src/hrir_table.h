#pragma once

#include <string>
#include <vector>

#include "hrtf/types.h"

/**
 * HRIR 表诊断解析器 —— 只读、只用于验证，不属于 SDK 公共面。
 *
 * 存在意义：引擎内部的最近邻查表是「静默」的 —— 请求 el=−60 但表只到 −40 时，
 * 它会照常返回 Ok，界面照常显示 −60。要判断「校准到底有没有生效」，必须能独立
 * 复算出「这次实际选中了哪个测量点、那个点真实仰角是多少」。
 *
 * 这里刻意复刻 sofa_direct_renderer 的 max-dot 最近邻（同样严格 `>`、同样遍历顺序），
 * 以便两边结论可对齐；一旦渲染器改了查表策略，这里必须同步，否则诊断会骗人。
 */
namespace hrir {

struct Table {
    int numPos = 0;
    int numTaps = 0;
    int sampleRate = 0;
    std::vector<float> dirs;  // numPos*3，单位方向向量
    float elMinDeg = 0.0f;
    float elMaxDeg = 0.0f;
    bool ok = false;
    std::string error;

    /** 读入 export_hrtf_table.py 生成的 HRTFTBL1 表头与方向向量（不读 IR）。 */
    bool load(const std::string& path);
    bool loadFromMemory(const std::vector<uint8_t>& bytes);

    /** 复算最近邻索引（与渲染器同策略）。返回 -1 表示表未加载。 */
    int nearest(const hrtf::Vec3& d) const;

    /** 该索引对应的测量点仰角（由方向向量 y 分量反解）。 */
    float elevationOf(int idx) const;
};

}  // namespace hrir
