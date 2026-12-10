# TingCue Lite for Android

## 手机安装和使用

将 [TingCue Lite 0.1.2 arm64 APK](https://github.com/yangyi626/tingcue/releases/download/v0.1.2/TingCue-Lite-0.1.2-arm64.apk) 传到 Android 8.0 或更高版本的 64 位 ARM 手机。已安装 0.1.0 或 0.1.1 的设备可以直接覆盖安装。0.1.1 发布页沿用的旧 APK 文件名也提供同一份 0.1.2 修复包。

1. 在「会话设置 → AI 回复语言」选择中文或 English，回到上方点击「试听播报」。试听使用内置语音，无需填写 Key、打开麦克风或下载语音包。
2. 实时会话需要自己的 DeepSeek API Key。填好后点击「开始聆听」并允许麦克风权限。Android 13+ 可允许通知以便从通知栏结束会话。
3. 设置发言偏好或从知识库导入 UTF-8 TXT / 含文本层的 PDF。试听和会中提示均走当前媒体输出。手机选择扬声器时会外放，选择蓝牙耳机时从耳机播放。

TingCue Lite 的 Agent 在手机组织证据、偏好和当前问题，通过 HTTPS 调用 DeepSeek。应用只在用户开启的会话中采集环境音。Zipformer 在设备上实时转写，随包的量化 MeloTTS 和 VITS LJS 分别在手机合成中文和英文，AudioTrack 使用系统当前媒体输出，录音 PCM 仅在内存中处理。相关转写、笔记或表达偏好会发送给所选云模型。会后抽取失败时本机保留定稿转写，可在知识库点击重试。应用私有存储随卸载或清除数据而移除。此版不含跨设备同步。

## Build

Use JDK 17, Android SDK platform 35 and build-tools 35.0.0, Node 24 and pnpm. From the repository root:

```sh
./android/scripts/fetch-speech.sh
(cd frontend && pnpm install --frozen-lockfile && pnpm build)
(cd android && ./gradlew :app:assembleRelease)
./android/scripts/sign-apk.sh
```

Set `ANDROID_HOME` and `JAVA_HOME` for the signing script. It creates a local release identity under `~/.local/share/tingcue/signing/` on first use. Retain the keystore and password for future in-place updates. The output and SHA-256 are in `releases/`. No server, Docker, Termux, development-machine model credentials or runtime model download is needed on the phone. Build requires network access to fetch pinned build dependencies.

## Android tests

`./gradlew :app:connectedDebugAndroidTest` exercises SQLite FTS5, persistence, citation positions, user-profile changes native streaming recognition on Mandarin PCM, bilingual synthesis and audio playback. The optional real-provider test reads a temporary QA key on the test device. No provider key is built into the test or production application. Debug uses a distinct application ID. Bluetooth acoustic latency requires a physical phone and earbud pair.


## 在安卓手机上测实时耳机提示

1. 打开「知识库」新增笔记，填入“试点预算减半时，决定先保留蓝鹭离线验票”。在「会话设置」填写 DeepSeek Key，主题填“试点预算”，AI 回复语言选中文。界面语言可以单独切换。
2. 连接日常使用的蓝牙耳机，把手机放在讲话人旁边，点「开始聆听」。等状态进入聆听，让对方说“预算减少一半，先保留什么功能？”观察中途是否出现草稿，听耳机中的首句是否提到离线验票，再点来源核对。
3. 让对方在同一轮话中停半拍后改口，再接着讲话。检查旧提示有没有继续播。结束会话，在知识库查看保存的笔记，再重启应用按同一主题追问。
4. 验两秒时，用第二台设备的同一条音轨录下对方尾音与靠近其麦克风的耳机首音。至少测 30 个需要回答的轮次，记录机型、耳机、网络、P50、P95 和漏答。屏幕显示的播放器读到首段语音的耗时可用于定位问题，外录用于声学验收。断开蓝牙或切换系统媒体输出后，再试听一次以核对声音去向。

## Reproduce the end-to-end emulator check

Use a dedicated ARM64 Android 15 emulator with a local token-authenticated emulator gRPC service. On a headless Mac, launch the AVD with `-audio none` to avoid opening a host microphone. Build `:app:assembleDebug :app:assembleDebugAndroidTest`. Install `grpcio-tools` and `grpcio` in a Python virtual environment. Set `ANDROID_HOME` and provide a test `DEEPSEEK_API_KEY` through the shell environment. The suite uses synthetic recordings, saves test credentials only in the temporary debug profile, and makes real provider calls.

```sh
python android/scripts/test-emulator.py emulator-5582 --output /tmp/tingcue-qa
```

Pass `--emulator-sdk /path/to/sdk` when the emulator and build tools use different SDK roots. The output directory contains the instrumentation result, the 30 generated text replies with request durations, and one microphone conversation with the recalled evidence and stage timings. The physical-earbud procedure above is a separate test.
