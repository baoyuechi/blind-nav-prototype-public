"""断点续传下载 MobileCLIP 文本编码器。

背景：这条链路大约 40–70 KB/s，且会中途卡死触发 read timeout。
普通 urlretrieve / requests 一断就从头来，242 MB 永远下不完。
这里用 HTTP Range 从断点续，单次读超时 45 秒，失败重试，直到字节数达标。

用法：python tools/fetch_mobileclip.py
产物：项目根目录 mobileclip2_b.ts（ultralytics 的 attempt_download_asset 会优先用本地同名文件）
"""
import os
import sys
import time
import urllib.request

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
URL = "https://github.com/ultralytics/assets/releases/download/v8.4.0/mobileclip2_b.ts"
DST = os.path.join(ROOT, "mobileclip2_b.ts")
TOTAL = 242_000_000          # 官方提示 242.0 MB，仅用于进度显示
CHUNK = 256 * 1024
READ_TIMEOUT = 45
MAX_STALLS = 40              # 连续无进展重试次数上限


def size():
    return os.path.getsize(DST) if os.path.exists(DST) else 0


def main():
    stalls = 0
    while stalls < MAX_STALLS:
        have = size()
        if have >= TOTAL * 0.999:
            break
        req = urllib.request.Request(URL, headers={"Range": f"bytes={have}-"})
        try:
            with urllib.request.urlopen(req, timeout=READ_TIMEOUT) as r:
                if r.status == 416:            # 已经下完
                    break
                mode = "ab" if have else "wb"
                with open(DST, mode) as f:
                    while True:
                        buf = r.read(CHUNK)
                        if not buf:
                            break
                        f.write(buf)
                        stalls = 0
                        have += len(buf)
                        if have % (8 * 1024 * 1024) < CHUNK:
                            print(f"  {have/1048576:.1f}/{TOTAL/1048576:.0f} MB", flush=True)
        except Exception as e:
            stalls += 1
            got = size()
            print(f"  [retry {stalls}/{MAX_STALLS}] {type(e).__name__}: {e} (已 {got/1048576:.1f} MB)",
                  flush=True)
            time.sleep(min(3 * stalls, 20))

    have = size()
    if have >= TOTAL * 0.999:
        print(f"OK {have} bytes")
    else:
        print(f"INCOMPLETE {have}/{TOTAL}")
        sys.exit(1)


if __name__ == "__main__":
    main()
