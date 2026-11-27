#!/usr/bin/env bash
# 一键：装机 -> 启动 -> 跑 N 秒 -> 输出 Logcat 关键日志（FPS / 耗时 / 后端 / GPU 委托比例）
#
# 用法：
#   ./tools/run-on-device.sh                                   # 不指定模型/后端，用 App 里上次的选择
#   ./tools/run-on-device.sh --model 26s-640                    # 只指定模型，后端跟随 ModelSpec（26s→GPU）
#   ./tools/run-on-device.sh --model 26s-640 --backend cpu      # 临时压回 CPU（A/B 对比用）
#   ./tools/run-on-device.sh --no-install                       # 已装过，只采日志
#   ./tools/run-on-device.sh --save                             # 启动后自动存一张无 UI 的检测图
#   ./tools/run-on-device.sh --analyze-log /tmp/yolo.log         # 只复核已有日志，不连设备
#   SECS=60 ./tools/run-on-device.sh                            # 改采样时长（默认 32 秒）
#
# 注意：--model / --backend 都是「临时覆盖」，不会写进 App 的持久化选择。
# 不传就完全交给 App 自己决定（默认 26s-640/GPU，或用户上次手动切的那个）。
set -euo pipefail

export JAVA_HOME="$HOME/android-toolchain/jdk-17.0.21+9/Contents/Home"
export ANDROID_HOME="$HOME/android-toolchain/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
PKG="com.example.yolo26n"
APK="app/build/outputs/apk/debug/app-debug.apk"

MODEL="${MODEL:-}"
BACKEND="${BACKEND:-}"
SECS="${SECS:-32}"
NO_INSTALL=0
DO_SAVE=0
LOG_FILE=""
MIN_DELEGATE_RATIO="${MIN_DELEGATE_RATIO:-0}"

while [ $# -gt 0 ]; do
    case "$1" in
        --no-install) NO_INSTALL=1 ;;
        --save) DO_SAVE=1 ;;
        --model) MODEL="$2"; shift ;;
        --backend) BACKEND="$2"; shift ;;
        --analyze-log) LOG_FILE="$2"; shift ;;
        *) echo "未知参数：$1"; exit 2 ;;
    esac
    shift
done

cd "$(dirname "$0")/.."

OUT="/tmp/yolo26-${MODEL:-auto}-${BACKEND:-auto}.log"
if [ -n "$LOG_FILE" ]; then
    [ -f "$LOG_FILE" ] || { echo "日志不存在：$LOG_FILE"; exit 2; }
    OUT="$LOG_FILE"
else
    "$ADB" get-state >/dev/null 2>&1 || { echo "没有设备：请插上手机、开 USB 调试、并在手机上点『允许调试』"; exit 1; }
    # 插电时保持常亮：屏幕一旦 dozing，CameraX 会停投帧，采到的 fps 行数为 0
    "$ADB" shell svc power stayon true >/dev/null 2>&1 || true

    if [ "$NO_INSTALL" -eq 0 ]; then
        ./gradlew :app:assembleDebug --console=plain
        if ! "$ADB" install -r "$APK" 2>&1 | tee /tmp/yolo-install.log | grep -q "Success"; then
            if grep -q "INSTALL_FAILED_USER_RESTRICTED" /tmp/yolo-install.log; then
                cat <<'EOF'
安装被系统拦下：INSTALL_FAILED_USER_RESTRICTED（小米/HyperOS 的 USB 安装限制）
  去 设置 → 更多设置 → 开发者选项 → 打开「USB 安装」（需登录小米账号 + 插 SIM 卡），
  以及「USB 调试（安全设置）」，然后重跑本脚本。
EOF
            else
                cat /tmp/yolo-install.log
            fi
            exit 1
        fi
    fi

    "$ADB" logcat -c
    "$ADB" shell am force-stop "$PKG"
    # -S 必须加：否则 am 复用已有实例，onCreate 不跑，参数不生效
    # 参数按需拼接：不传就等于让 App 用持久化选择 + ModelSpec 绑定的后端
    ARGS=()
    [ -n "$MODEL" ] && ARGS+=(--es model "$MODEL")
    [ -n "$BACKEND" ] && ARGS+=(--es backend "$BACKEND")
    [ "$DO_SAVE" -eq 1 ] && ARGS+=(--ez save true)
    "$ADB" shell am start -S -n "$PKG/.MainActivity" ${ARGS[@]+"${ARGS[@]}"}

    echo "已启动 model=${MODEL:-自动} backend=${BACKEND:-跟随模型}，采集 ${SECS} 秒..."
    sleep "$SECS"

    # tflite tag 必须一起抓：GPU 委托是否真生效，只能从它那行 Replacing 看出
    "$ADB" logcat -d -s Yolo26 tflite GpuDelegate | tee "$OUT"
fi

echo "---- 日志已存到 $OUT ----"
FPS_LINES=$(grep -c 'fps=' "$OUT" || true)
BE_LINES=$(grep -c 'fps=.*be=' "$OUT" || true)
BE_CPU=$(grep -c 'fps=.*be=cpu' "$OUT" || true)
BE_GPU=$(grep -c 'fps=.*be=gpu' "$OUT" || true)
REPLACING_LINE=$(grep -E 'Replacing [0-9]+ out of [0-9]+ node' "$OUT" | tail -1 || true)

echo "fps 行数：$FPS_LINES"
echo "后端分布：cpu=$BE_CPU gpu=$BE_GPU"
echo "GPU 委托：${REPLACING_LINE:-无 Replacing 行}"
echo "初始化行：$(grep 'loaded ' "$OUT" | tail -1 || echo '无')"

if [ "$FPS_LINES" -eq 0 ]; then
    echo "断言失败：没有采到任何 fps= 统计行" >&2
    exit 2
fi
if [ "$BE_LINES" -ne "$FPS_LINES" ]; then
    echo "断言失败：$FPS_LINES 条 fps 统计中只有 $BE_LINES 条带 be= 字段" >&2
    exit 2
fi

if [ "$BACKEND" = "cpu" ]; then
    if [ "$BE_CPU" -ne "$FPS_LINES" ] || [ "$BE_GPU" -ne 0 ]; then
        echo "断言失败：CPU 模式出现非 CPU 的实际后端" >&2
        exit 2
    fi
    exit 0
fi

if [ "$BACKEND" != "gpu" ]; then
    echo "断言失败：未知 backend=$BACKEND（仅支持 cpu / gpu）" >&2
    exit 2
fi
if grep -q 'Failed to apply delegate' "$OUT"; then
    echo "STOP GATE 失败：GPU delegate 明确拒绝应用" >&2
    exit 3
fi
if [ -z "$REPLACING_LINE" ]; then
    echo "STOP GATE 失败：没有 Replacing 统计行，不能证明 GPU delegate 生效" >&2
    exit 3
fi

read -r REPLACED DELEGATE_TOTAL <<EOF
$(printf '%s\n' "$REPLACING_LINE" | sed -E 's/.*Replacing ([0-9]+) out of ([0-9]+) node.*/\1 \2/')
EOF
if [ "$REPLACED" -eq 0 ]; then
    echo "STOP GATE 失败：$REPLACING_LINE" >&2
    exit 3
fi
DELEGATE_RATIO=$(awk -v n="$REPLACED" -v d="$DELEGATE_TOTAL" 'BEGIN { if (d == 0) print 0; else printf "%.4f", n / d }')
if [ "$BE_GPU" -eq 0 ] || [ "$BE_GPU" -lt $(( (FPS_LINES * 95 + 99) / 100 )) ]; then
    echo "断言失败：GPU 模式实际后端占比低于 95%（gpu=$BE_GPU / fps=$FPS_LINES）" >&2
    exit 2
fi
if awk -v r="$DELEGATE_RATIO" 'BEGIN { exit !(r < 0.97) }'; then
    echo "警告：GPU 委托比例 $DELEGATE_RATIO 低于 0.97，按计划记录差额后继续" >&2
fi
if awk -v r="$DELEGATE_RATIO" -v min="$MIN_DELEGATE_RATIO" 'BEGIN { exit !(r < min) }'; then
    echo "断言失败：GPU 委托比例 $DELEGATE_RATIO 低于要求的 $MIN_DELEGATE_RATIO" >&2
    exit 2
fi
echo "断言通过：be=gpu 占比达标，GPU 委托比例=$DELEGATE_RATIO"
