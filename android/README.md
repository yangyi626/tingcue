# TingCue Lite for Android

## 手机安装和使用

适用于 Android 8.0 及以上的 64 位 ARM 设备。可按下方步骤自行构建 TingCue Lite。[Hermes Probe](hermes-probe/README.md) 使用独立包名。覆盖升级时请保持包名与签名一致。历史版本的语音方案可能不同。

1. 在「设置 → 语音与模型服务」配置自己的 DeepSeek API Key。已配置的设备可沿用原密钥。选择中文或 English 作为 AI 回复语言，返回聆听页点击「试听播报」。试听需要联网，无需麦克风权限。
2. 确认已获得在场人员同意后，点击「开始聆听」并允许麦克风权限。Android 13+ 可允许通知以便从通知栏结束会话。
3. 设置发言偏好或从知识库导入 UTF-8 TXT / 含文本层的 PDF。试听和会中提示均走当前媒体输出。手机选择扬声器时会外放，选择蓝牙耳机时从耳机播放。

## 在线语音 · DeepSeek

转写、内容筛选、提示生成和语音合成共用手机上的 DeepSeek Key。首次安装和升级均使用此路径。APK 不再包含中英文 STT 和 TTS 模型。手机端继续使用 Silero VAD 分段、CAM++ 比较声音特征，并在本机检索知识与偏好。开发机密钥不会打包。

**每段检测到的人声会在内容筛选之前上传至 [DeepSeek ASR](https://api-docs.deepseek.com/zh-cn/guides/asr/)**，可能包含旁人的声音。关闭本机录音保存也会上传。手机从内存发送 16 kHz 单声道 WAV，通常在停顿后提交，连续发言约每 20 秒切段。通过筛选的文字才会显示。会中提示还会使用相关资料、会议上下文和偏好。试听及获准播放的提示通过 [DeepSeek TTS](https://api-docs.deepseek.com/zh-cn/guides/tts/) 获取 24 kHz 单声道 PCM，边接收边播放。需要联网，按量计费。断网时无法转写、生成建议或合成语音。

## 录音与诊断 · Recording and diagnostics

录音保存可按场次开启。在知识库中回听已保存的录音，也可单独删除录音。发生输入故障时，应用会尝试恢复并标记缺口，缺失的声音无法还原。会话结束后可在「设置 → 会话诊断」查看上一场的处理状态和播放时间。播放器回调不包含耳机实际传输延迟。

Recording is optional per session. Review or delete saved audio from the library. After a session, open diagnostics in Settings for input recovery and playback status. A playback callback cannot measure the time sound actually reaches the ear.

## License and source

Open Settings → License and source to read the [license](../LICENSE). For redistribution, set the corresponding source URL when [building the frontend](../CONTRIBUTING.md). See [third-party notices](../THIRD_PARTY_NOTICES.md).

## Build

Use Python 3.12, JDK 17, Android SDK platform 35 and build-tools 35.0.0, Node 24 and pnpm. From the repository root:

```sh
./android/scripts/fetch-speech.sh
(cd frontend && pnpm install --frozen-lockfile && pnpm build)
(cd android && ./gradlew :app:assembleRelease)
./android/scripts/sign-apk.sh
```

Set `ANDROID_HOME` and `JAVA_HOME` for the signing script. It creates a local release identity under `~/.local/share/tingcue/signing/` on first use. Retain the keystore and password for future in-place updates. The output and SHA-256 are in `releases/`. No server, Docker, Termux, development-machine model credentials or runtime model download is needed on the phone. Build requires network access to fetch pinned build dependencies.

The Android setup verifies the Sherpa AAR, Silero VAD and CAM++ model. It skips ASR and TTS weights. For the separate Hermes Probe package, follow the [Probe build guide](hermes-probe/README.md) after preparing these assets and the frontend.

## Android tests

Run `./gradlew :app:connectedDebugAndroidTest` from the Android directory to exercise SQLite FTS5, persistence, citations, profile changes, speech boundaries, raw PCM preservation and APK asset checks. Real-provider tests require temporary QA credentials on a dedicated emulator. Bluetooth acoustic latency requires a physical phone and earbuds.

## Reproduce the end-to-end emulator check

Use a dedicated ARM64 Android 15 emulator with a local token-authenticated emulator gRPC service. On a headless Mac, launch the AVD with `-audio none` to avoid opening a host microphone. Build `:app:assembleDebug :app:assembleDebugAndroidTest`. Install `grpcio-tools` and `grpcio` in a Python virtual environment. Set `ANDROID_HOME` and provide a test `DEEPSEEK_API_KEY` through the shell environment. The suite uses synthetic recordings, saves test credentials only in the temporary debug profile, and makes real provider calls.

```sh
python android/scripts/test-emulator.py emulator-5582 --output /tmp/tingcue-qa
```

Use `--cue-onset` to deliver the microphone onset callback immediately after the cue appears and check that the same cue starts playback. Pass `--microphone-only` to repeat just the real microphone → cloud transcript → playback integration check. Pass `--emulator-sdk /path/to/sdk` when the emulator and build tools use different SDK roots. The output directory contains the instrumentation result, the 30 generated text replies with request durations, and one microphone conversation with the recalled evidence and stage timings. The physical-earbud procedure above is a separate test.
