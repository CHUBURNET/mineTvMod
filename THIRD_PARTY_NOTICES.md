# Third-party notices

🇷🇺 Русская версия → [docs/ru/THIRD_PARTY_NOTICES.md](docs/ru/THIRD_PARTY_NOTICES.md)

MineTV is licensed under **GPL-3.0-only** (see [LICENSE](LICENSE)). The mod jar bundles the components below, each
under its own license. None of them is downloaded at runtime.

| Component | Version | How it is bundled | License |
|---|---|---|---|
| FFmpeg (libavutil, libavcodec, libavformat, libswscale, libswresample, libavfilter) | **8.1.2** | DLLs for windows-x86_64 in `natives/windows-x86_64/` | **LGPL-3.0-or-later** (built without `--enable-gpl`, with `--enable-version3`) |
| mingw-w64 winpthreads (`libwinpthread-1.dll`) | from the FFmpeg build | DLL next to FFmpeg | MIT-style mingw-w64 license (winpthreads `COPYING`) |
| NewPipeExtractor | v0.27.1 | nested jar | GPL-3.0-or-later |
| nanojson (TeamNewPipe fork) | commit `e9d656ddb49a412a5a0a5d5ef20ca7ef09549996` | nested jar | Apache-2.0 |
| jsoup | 1.24.1 | nested jar | MIT |
| protobuf-javalite | 4.36.2 | nested jar | BSD-3-Clause |
| Rhino, rhino-engine | 1.8.1 | nested jars | MPL-2.0 |
| fabric-permissions-api | 0.7.2 | nested jar | MIT |

Not bundled (installed separately or part of the game): Minecraft, Fabric Loader, Fabric API, Mod Menu (compile-time
API only), Gson, LWJGL/OpenAL, SLF4J.

## FFmpeg

- **Version:** FFmpeg 8.1.2 (`av_version_info()` = `8.1.2`; libavutil 60.26.102, libavcodec 62.28.102,
  libavformat 62.12.102, libswscale 9.5.102, libswresample 6.3.102, libavfilter 11.14.102).
- **Build origin:** the Maven Central artifact `org.bytedeco:ffmpeg:8.1.2-1.5.14:windows-x86_64` of the
  [JavaCPP Presets](https://github.com/bytedeco/javacpp-presets) project (bytedeco). Only the FFmpeg DLLs and
  `libwinpthread-1.dll` are taken from it; the JavaCPP JNI wrappers are not used: MineTV calls FFmpeg directly
  through Java FFM. Build script with the versions of all libraries:
  [`ffmpeg/cppbuild.sh` at tag 1.5.14](https://github.com/bytedeco/javacpp-presets/blob/1.5.14/ffmpeg/cppbuild.sh).
- **License:** `avcodec_license()` and the other `*_license()` functions of this build return
  `LGPL version 3 or later`. The build is configured with `--enable-version3` and **without** `--enable-gpl` and
  `--enable-nonfree`, so the [GNU LGPL v3](https://www.gnu.org/licenses/lgpl-3.0.html) applies (together with the
  [GNU GPL v3](https://www.gnu.org/licenses/gpl-3.0.html) it refers to). The FFmpeg libraries are linked
  dynamically (separate DLLs) and can be replaced with your own build of the same major versions.
- **Source code of exactly this version:** <https://ffmpeg.org/releases/ffmpeg-8.1.2.tar.xz>
  (signature: <https://ffmpeg.org/releases/ffmpeg-8.1.2.tar.xz.asc>), repository:
  <https://git.ffmpeg.org/ffmpeg.git>, tag `n8.1.2`. Source of the build (bytedeco scripts and patches):
  <https://github.com/bytedeco/javacpp-presets/tree/1.5.14/ffmpeg>.
- **Configuration** (`avcodec_configuration()`):

  ```
  --prefix=.. --disable-iconv --disable-opencl --disable-sdl2 --disable-bzlib --disable-lzma --disable-linux-perf
  --disable-xlib --enable-shared --enable-version3 --enable-runtime-cpudetect --enable-zlib --enable-libmp3lame
  --enable-libspeex --enable-libopencore-amrnb --enable-libopencore-amrwb --enable-libvo-amrwbenc --enable-openssl
  --enable-libopenh264 --enable-libvpx --enable-libfreetype --enable-libharfbuzz --enable-libopus --enable-libxml2
  --enable-libsrt --enable-libwebp --enable-libaom --enable-libsvtav1 --enable-libzimg --enable-vulkan
  --enable-hwaccel=h264_vulkan --enable-hwaccel=hevc_vulkan --enable-hwaccel=av1_vulkan --enable-cuda
  --enable-cuvid --enable-nvenc --enable-libmfx --enable-w32threads --enable-indev=dshow --target-os=mingw32 ...
  ```


- **Libraries built statically into these DLLs** (from the flags above; versions from `cppbuild.sh` at tag 1.5.14,
  where `FFMPEG_VERSION=8.1.2`). The GPL libraries x264/x265 are not part of this LGPL build:

  | Library | Version | License |
  |---|---|---|
  | zlib | 1.3.2 | zlib |
  | LAME (libmp3lame) | 3.100 | LGPL-2.0-or-later |
  | Speex | 1.2.1 | BSD-3-Clause |
  | opencore-amr (amrnb, amrwb) | 0.1.6 | Apache-2.0 |
  | vo-amrwbenc | 0.1.3 | Apache-2.0 |
  | OpenSSL | 3.5.7 | Apache-2.0 |
  | OpenH264 | 2.6.0 | BSD-2-Clause |
  | libvpx | 1.16.0 | BSD-3-Clause (+ WebM patent license) |
  | FreeType | 2.14.3 | FreeType License (FTL) |
  | HarfBuzz | 14.3.0 | MIT |
  | Opus | 1.3.1 | BSD-3-Clause |
  | libxml2 | 2.9.12 | MIT |
  | SRT | 1.5.6 | MPL-2.0 |
  | libwebp | 1.6.0 | BSD-3-Clause |
  | libaom | 3.14.1 | BSD-2-Clause + AOMedia Patent License 1.0 |
  | SVT-AV1 | 4.2.0 | BSD-3-Clause-Clear + AOMedia Patent License 1.0 |
  | zimg | 3.0.6 | WTFPL |
  | Intel Media SDK dispatcher (libmfx) | 1.35.1 | MIT |
  | nv-codec-headers (CUDA/NVDEC/NVENC) | 13.1.15.0 | MIT |
  | Vulkan headers | — | Apache-2.0 / MIT |

FFmpeg is a trademark of Fabrice Bellard, originator of the FFmpeg project.

On Linux and macOS the mod contains no FFmpeg and uses the libraries installed in the system; their license depends
on your build.

## NewPipeExtractor

- <https://github.com/TeamNewPipe/NewPipeExtractor>, version v0.27.1 (through JitPack,
  `com.github.TeamNewPipe:NewPipeExtractor:v0.27.1`).
- License: GNU GPL v3 or later. Because of this dependency MineTV is distributed under GPL-3.0.
- Used on the client to get YouTube stream links.

NewPipeExtractor dependencies bundled explicitly (versions from the v0.27.1 POM):

- **nanojson** — <https://github.com/TeamNewPipe/nanojson>, a fork of <https://github.com/mmastrac/nanojson>,
  commit `e9d656ddb49a412a5a0a5d5ef20ca7ef09549996`. Apache License 2.0
  (<https://www.apache.org/licenses/LICENSE-2.0>). Copyright 2011 The nanojson Authors.
- **jsoup** 1.24.1 — <https://jsoup.org>. MIT License. Copyright (c) 2009-2026 Jonathan Hedley.
- **protobuf-javalite** 4.36.2 — <https://github.com/protocolbuffers/protobuf>. BSD-3-Clause.
  Copyright 2008 Google Inc.
- **Rhino** and **rhino-engine** 1.8.1 — <https://github.com/mozilla/rhino>. Mozilla Public License 2.0
  (<https://mozilla.org/MPL/2.0/>). Source code: <https://github.com/mozilla/rhino/tree/Rhino1_8_1_Release>.

## fabric-permissions-api

- <https://github.com/lucko/fabric-permissions-api>, `me.lucko:fabric-permissions-api:0.7.2`.
- MIT License (as stated in the artifact's POM). Author: lucko (Luck).
- Bundled as a nested jar; LuckPerms and other providers' permissions work through it.

## License texts

- GPL-3.0: [LICENSE](LICENSE), <https://www.gnu.org/licenses/gpl-3.0.html>
- LGPL-3.0: <https://www.gnu.org/licenses/lgpl-3.0.html>
- Apache-2.0: <https://www.apache.org/licenses/LICENSE-2.0>
- MPL-2.0: <https://mozilla.org/MPL/2.0/>
- MIT: <https://opensource.org/license/mit>
- BSD-3-Clause: <https://opensource.org/license/bsd-3-clause>
