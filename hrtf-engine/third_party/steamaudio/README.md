# Steam Audio 4.8.1 第三方文件

本目录保存从官方 SDK 包中取出的**文本头文件**（入库）；预编译二进制不入库，由 `fetch.sh` 复现。

| 文件 | 来源 | 字节数 |
|---|---|---|
| `include/phonon.h` | `steamaudio/include/phonon.h`（官方 SDK zip） | 199,903 |
| `include/phonon_version.h` | 官方 `fmod/include/phonon/phonon_version.h`（等价改写，见文件头注释） | — |
| （不入库）`libphonon.so` | `steamaudio/lib/android-armv8/libphonon.so` → `hrtfdemo/src/main/jniLibs/arm64-v8a/` | 21,522,384 |
| （不入库）`libphonon.dylib` | `steamaudio/lib/osx/libphonon.dylib` → `lib/osx/`，供 `hrtf-probe` 在 Mac 上做离线 HRTF 验证 | 25,456,720 |

macOS 库是 **universal binary（x86_64 + arm64）**，Apple Silicon 原生可跑；
install name 为 `@rpath/libphonon.dylib`，CMake 已为 `hrtf_probe` 设置 `BUILD_RPATH`。

官方 release：https://github.com/ValveSoftware/steam-audio/releases/tag/v4.8.1
包：`steamaudio_4.8.1.zip`，181,171,027 B，
sha256 `4a0aa5ec1176f38f0b0993a37c2259d9e86f27e22d5e24f83ec4c3cb9a1d5449`

许可证：**Apache-2.0**（商标另受官方 `TRADEMARK_RIGHTS.md` 约束）。详见 `../../THIRD_PARTY_NOTICES.md`。

## 复现方式

```bash
cd <仓库根>
bash hrtf-engine/third_party/steamaudio/fetch.sh
```

脚本会校验 sha256、只保留 `include/` 与 arm64 `.so`、删除 181 MB 临时 zip。

## 本阶段实际取包方式（记录）

本机直连 GitHub release 时，302 到 `release-assets.githubusercontent.com` 后代理返回 **502**；
`https://ghproxy.net/https://github.com/...` 可用但全量下载约 170 kB/s。

因此实际采用的是 **HTTP Range + ZIP 中央目录**精确取两个成员：

1. `Range: bytes=179073875-181171026` 取尾部 2 MiB，解析 EOCD / Central Directory（175 个条目）；
2. 按 CD 中的 `local header offset / compressed size / CRC32` 分别取
   - `steamaudio/include/phonon.h`：offset 9,574,360，压缩 33,831 B
   - `steamaudio/lib/android-armv8/libphonon.so`：offset 18,601,173，压缩 9,103,047 B
3. 用 `zlib.decompress(raw, -15)` 解压，**逐个校验 CRC32 与解压后长度**（均通过）；
4. `file` 确认 `.so` 为 `ELF 64-bit LSB shared object, ARM aarch64`。

后续为 macOS 验证工具 `hrtf-probe` 又用同样方法取了第三个成员
`steamaudio/lib/osx/libphonon.dylib`：offset 84,021,745，压缩 15,020,404 B，
解压 25,456,720 B，CRC 校验通过；`lipo -info` 确认 x86_64 + arm64 universal。

这样累计只下载约 24 MB 而非 181 MB，且每个字节都经过 ZIP CRC 校验。
`fetch.sh` 仍提供标准的全量下载 + sha256 校验路径，便于在直连正常的环境里复现。
