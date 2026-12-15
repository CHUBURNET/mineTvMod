# Сторонние компоненты / Third-party notices

MineTV распространяется по лицензии **GPL-3.0-only** (см. [LICENSE](LICENSE)). В jar мода встроены компоненты ниже;
у каждого своя лицензия. Ничего из этого не скачивается во время работы.

MineTV is licensed under **GPL-3.0-only**. The mod jar bundles the components below, each under its own license.

| Компонент | Версия | Как встроен | Лицензия |
|---|---|---|---|
| FFmpeg (libavutil, libavcodec, libavformat, libswscale, libswresample, libavfilter) | **8.1.2** | DLL для windows-x86_64 в `natives/windows-x86_64/` | **LGPL-3.0-or-later** (сборка без `--enable-gpl`, с `--enable-version3`) |
| mingw-w64 winpthreads (`libwinpthread-1.dll`) | из сборки FFmpeg | DLL рядом с FFmpeg | MIT-подобная лицензия mingw-w64 (файл `COPYING` winpthreads) |
| NewPipeExtractor | v0.27.1 | вложенный jar | GPL-3.0-or-later |
| nanojson (форк TeamNewPipe) | коммит `e9d656ddb49a412a5a0a5d5ef20ca7ef09549996` | вложенный jar | Apache-2.0 |
| jsoup | 1.24.1 | вложенный jar | MIT |
| protobuf-javalite | 4.36.2 | вложенный jar | BSD-3-Clause |
| Rhino, rhino-engine | 1.8.1 | вложенные jar | MPL-2.0 |
| fabric-permissions-api | 0.7.2 | вложенный jar | MIT |

Не встроены (ставятся отдельно или входят в игру): Minecraft, Fabric Loader, Fabric API, Mod Menu (только API
при компиляции), Gson, LWJGL/OpenAL, SLF4J.

## FFmpeg

- **Версия:** FFmpeg 8.1.2 (`av_version_info()` = `8.1.2`; libavutil 60.26.102, libavcodec 62.28.102,
  libavformat 62.12.102, libswscale 9.5.102, libswresample 6.3.102, libavfilter 11.14.102).
- **Откуда сборка:** артефакт Maven Central `org.bytedeco:ffmpeg:8.1.2-1.5.14:windows-x86_64` проекта
  [JavaCPP Presets](https://github.com/bytedeco/javacpp-presets) (bytedeco). Из него взяты только DLL FFmpeg и
  `libwinpthread-1.dll`; JNI-обёртки JavaCPP не используются: MineTV вызывает FFmpeg напрямую через Java FFM.
  Скрипт сборки с версиями всех библиотек: [`ffmpeg/cppbuild.sh` в теге 1.5.14](https://github.com/bytedeco/javacpp-presets/blob/1.5.14/ffmpeg/cppbuild.sh).
- **Лицензия:** `avcodec_license()` и остальные `*_license()` этой сборки возвращают
  `LGPL version 3 or later`. Сборка сконфигурирована с `--enable-version3` и **без** `--enable-gpl` и
  `--enable-nonfree`, поэтому действует [GNU LGPL v3](https://www.gnu.org/licenses/lgpl-3.0.html) (вместе с
  [GNU GPL v3](https://www.gnu.org/licenses/gpl-3.0.html), на которую она ссылается). Библиотеки FFmpeg
  подключаются динамически (отдельные DLL), их можно заменить своей сборкой с теми же основными версиями.
- **Исходный код именно этой версии:** <https://ffmpeg.org/releases/ffmpeg-8.1.2.tar.xz>
  (подпись: <https://ffmpeg.org/releases/ffmpeg-8.1.2.tar.xz.asc>), репозиторий:
  <https://git.ffmpeg.org/ffmpeg.git>, тег `n8.1.2`. Исходный код сборки (скрипты и патчи bytedeco):
  <https://github.com/bytedeco/javacpp-presets/tree/1.5.14/ffmpeg>.
- **Строка конфигурации** (`avcodec_configuration()`):

  ```
  --prefix=.. --disable-iconv --disable-opencl --disable-sdl2 --disable-bzlib --disable-lzma --disable-linux-perf
  --disable-xlib --enable-shared --enable-version3 --enable-runtime-cpudetect --enable-zlib --enable-libmp3lame
  --enable-libspeex --enable-libopencore-amrnb --enable-libopencore-amrwb --enable-libvo-amrwbenc --enable-openssl
  --enable-libopenh264 --enable-libvpx --enable-libfreetype --enable-libharfbuzz --enable-libopus --enable-libxml2
  --enable-libsrt --enable-libwebp --enable-libaom --enable-libsvtav1 --enable-libzimg --enable-vulkan
  --enable-hwaccel=h264_vulkan --enable-hwaccel=hevc_vulkan --enable-hwaccel=av1_vulkan --enable-cuda
  --enable-cuvid --enable-nvenc --enable-libmfx --enable-w32threads --enable-indev=dshow --target-os=mingw32 ...
  ```

- **Библиотеки, статически собранные внутрь этих DLL** (по флагам выше; версии — из `cppbuild.sh` тега 1.5.14, где
  `FFMPEG_VERSION=8.1.2`). GPL-библиотеки x264/x265 в эту LGPL-сборку не входят:

  | Библиотека | Версия | Лицензия |
  |---|---|---|
  | zlib | 1.3.2 | zlib |
  | LAME (libmp3lame) | 3.100 | LGPL-2.0-or-later |
  | Speex | 1.2.1 | BSD-3-Clause |
  | opencore-amr (amrnb, amrwb) | 0.1.6 | Apache-2.0 |
  | vo-amrwbenc | 0.1.3 | Apache-2.0 |
  | OpenSSL | 3.5.7 | Apache-2.0 |
  | OpenH264 | 2.6.0 | BSD-2-Clause |
  | libvpx | 1.16.0 | BSD-3-Clause (+ патентная лицензия WebM) |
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

На Linux и macOS мод FFmpeg не содержит и использует установленные в системе библиотеки; их лицензия зависит от
вашей сборки.

## NewPipeExtractor

- <https://github.com/TeamNewPipe/NewPipeExtractor>, версия v0.27.1 (через JitPack,
  `com.github.TeamNewPipe:NewPipeExtractor:v0.27.1`).
- Лицензия: GNU GPL v3 или новее. Из-за этой зависимости MineTV распространяется по GPL-3.0.
- Используется на клиенте для получения ссылок на потоки YouTube.

Зависимости NewPipeExtractor, встроенные явно (версии из POM v0.27.1):

- **nanojson** — <https://github.com/TeamNewPipe/nanojson>, форк <https://github.com/mmastrac/nanojson>,
  коммит `e9d656ddb49a412a5a0a5d5ef20ca7ef09549996`. Apache License 2.0
  (<https://www.apache.org/licenses/LICENSE-2.0>). Copyright 2011 The nanojson Authors.
- **jsoup** 1.24.1 — <https://jsoup.org>. MIT License. Copyright (c) 2009-2026 Jonathan Hedley.
- **protobuf-javalite** 4.36.2 — <https://github.com/protocolbuffers/protobuf>. BSD-3-Clause.
  Copyright 2008 Google Inc.
- **Rhino** и **rhino-engine** 1.8.1 — <https://github.com/mozilla/rhino>. Mozilla Public License 2.0
  (<https://mozilla.org/MPL/2.0/>). Исходный код: <https://github.com/mozilla/rhino/tree/Rhino1_8_1_Release>.

## fabric-permissions-api

- <https://github.com/lucko/fabric-permissions-api>, `me.lucko:fabric-permissions-api:0.7.2`.
- MIT License (лицензия указана в POM артефакта). Автор — lucko (Luck).
- Встроен как вложенный jar; через него работают права LuckPerms и других провайдеров.

## Тексты лицензий

- GPL-3.0: [LICENSE](LICENSE), <https://www.gnu.org/licenses/gpl-3.0.html>
- LGPL-3.0: <https://www.gnu.org/licenses/lgpl-3.0.html>
- Apache-2.0: <https://www.apache.org/licenses/LICENSE-2.0>
- MPL-2.0: <https://mozilla.org/MPL/2.0/>
- MIT: <https://opensource.org/license/mit>
- BSD-3-Clause: <https://opensource.org/license/bsd-3-clause>
