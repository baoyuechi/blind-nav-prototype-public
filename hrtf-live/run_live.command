#!/bin/bash
# 双击本文件（或终端执行）即可启动实时双耳监听台。
# 只使用系统自带框架与已编译的 SDK，不安装任何东西。
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

echo "编译 hrtf_live ..."
cmake -S hrtf-live -B hrtf-live/build -DCMAKE_BUILD_TYPE=Release >/dev/null
cmake --build hrtf-live/build -j >/dev/null

case " $* " in
  *" --selfcheck "*)
    echo "静音自检模式：不打开浏览器、不启动服务、不播放声音。"
    ;;
  *)
    echo "启动实时监听台，浏览器会自动打开。"
    echo "请戴上耳机，在页面里选择耳机输出，再点「开始监听」。Ctrl+C 退出。"
    ;;
esac
echo ""
exec ./hrtf-live/build/hrtf_live "$@"
