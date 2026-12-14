# TingCue Lite for Android

## 手机安装和使用

0.1.18 为本地构建的 [Hermes Probe 验证包](hermes-probe/README.md)，适用于 Android 8.0 及以上的 64 位 ARM 设备。可覆盖安装同包名、同签名的 0.1.17。GitHub Releases 里的历史版本可能使用不同的语音方案。

1. 在「设置 → 语音与模型服务」配置自己的 DeepSeek API Key。已配置的设备可沿用原密钥。选择中文或 English 作为 AI 回复语言，返回聆听页点击「试听播报」。试听需要联网，无需麦克风权限。
2. 确认已获得在场人员同意后，点击「开始聆听」并允许麦克风权限。Android 13+ 可允许通知以便从通知栏结束会话。
3. 设置发言偏好或从知识库导入 UTF-8 TXT / 含文本层的 PDF。试听和会中提示均走当前媒体输出。手机选择扬声器时会外放，选择蓝牙耳机时从耳机播放。

## 0.1.18 全程 DeepSeek

转写、内容筛选、提示生成和语音合成共用手机上的 DeepSeek Key。首次安装和升级均使用此路径。APK 不再包含中英文 STT 和 TTS 模型。手机端继续使用 Silero VAD 分段、CAM++ 比较声音特征，并在本机检索知识与偏好。开发机密钥不会打包。

**每段检测到的人声会在内容筛选之前上传至 [DeepSeek ASR](https://api-docs.deepseek.com/zh-cn/guides/asr/)**，可能包含旁人的声音。关闭本机录音保存也会上传。手机从内存发送 16 kHz 单声道 WAV，通常在停顿后提交，连续发言约每 20 秒切段。通过筛选的文字才会显示。会中提示还会使用相关资料、会议上下文和偏好。试听及获准播放的提示通过 [DeepSeek TTS](https://api-docs.deepseek.com/zh-cn/guides/tts/) 获取 24 kHz 单声道 PCM，边接收边播放。需要联网，按量计费。断网时无法转写、生成建议或合成语音。

[包体和模拟器验证记录](../docs/tingcue-0.1.18-verification.md)

## 历史版本

下列记录仅适用于对应版本。0.1.17 曾支持切换本机、混合和全程 DeepSeek 模式，见 [0.1.17 验证记录](../docs/tingcue-0.1.17-verification.md)。

## 0.1.16 本地验证版

本地与云校正模式都使用内置 Silero VAD 区分说话和稳定背景音。关闭云校正时，语音识别留在本机。对疑似漏答的提问，应用会用文字向 DeepSeek 额外请求一次判断。初判需要回应但预生成选择等待时，可基于定稿重试一次。这两种复核都可能增加用时和费用。

在聆听页查看麦克风状态与上一段的处理结果。人声检测到声音后，波形才会动。连续全零、麦克风数据中断、转写落后会单独提示。会后「设置 → 会话诊断 → 查看上一场」增加人声累计时长、最后人声位置和复核记录。复测结果与限制见 [0.1.16 验证记录](../docs/tingcue-0.1.16-verification.md)。

## 0.1.15 本地验证版

这版让录音和转写分别处理积压，保留停止时正在读取的音频，并在本地复核部分普通话句尾。录音出现麦克风重启时，知识库的录音详情会显示重启位置，可从附近回听。具体测试结果、复现命令和遗留问题见[0.1.15 验证记录](../docs/tingcue-0.1.15-verification.md)。

手机知识库由 Kotlin 和 SQLite FTS5 实现，[Library.kt](app/src/main/java/io/tingcue/lite/Library.kt) 移植了 WeKnora 的中文双字分词逻辑。APK 不包含独立的 WeKnora Lite 服务，手机和网页知识库也未自动同步。Hermes Probe 使用独立包名，手机上使用的本地知识库与 Lite 正式包分开。

## 0.1.14 本地开发版

会话结束后，在「设置 → 会话诊断 → 查看上一场」查看保存状态、麦克风恢复位置、每段未回复的原因和起播时间。可预览后手动导出脱敏 JSON。开始下一场或进程退出前请保存需要的报告。详见[构建与复测记录](../docs/tingcue-0.1.14-verification.md)。

## 0.1.13 录音与起播验证版

采集线程按 40 毫秒读取，先交给录音写入器，再交给独立的转写线程。时间戳取自麦克风读取完成时，转写积压时间计入延迟。写入器按 30 秒拼段，最多缓存三个等待编码的完整片段，结束时排空队列并保存最后不足一段的部分。0.1.15 起转写缓冲约 30 秒。持续过载、磁盘满和进程被强制终止仍可能中断录音。

如果系统报告录音对象失效，应用会尝试重新打开。针对部分驱动发生 I/O 错误后持续返回全零的情况，0.1.16 在启动阶段连续全零 3 秒、强信号后连续全零 2 秒，或已有至少 1 秒非零帧后连续全零 8 秒时尝试重开。每段连续全零只检查一次，重试间隔至少 30 秒。检测到系统麦克风静音或 Android 报告客户端被静音时跳过。未收到的原音无法恢复，普通低音量不触发此逻辑。

中文语音继续使用本地 MeloTTS。对于以完整动作短语开头、后接较长对象的句子，可以先播动作，再接对象。起播计时可能只对应“先保留”，完整播报结束另记为 `ttsFinishedMs`。可选云端校正会和 AI 筛选并行。仅补部分中文标点时复用判断，改字后重新判断，可能多一次模型调用。始终等到 AI 允许回应才播放。

在专用的 ARM64 模拟器运行以下测试，不需要 API Key。它连续注入八条相同的合成问题，第一次转写定稿后故意阻塞转写线程五秒，检查原始人声、每句结尾、保存的采样数以及跨段解码后的有效声音。运行前按下方说明构建 debug 和 androidTest APK 并安装 gRPC 依赖。

```sh
python3 android/scripts/test-emulator.py emulator-5582 --continuity --output /tmp/tingcue-continuity
```

0.1.13 Hermes 验证包在 ARM64 Android 15 模拟器上的结果如下。录音与播放等 13 个回归测试通过。连续录音测试中，采集、保存均为 688640 个采样，两个分段分别为 480000 和 208640 个采样。8 句均保留句尾，解码两段 AAC 后有 29.06 秒包含人声的音频帧。另有单独的故障模拟验证输入恢复的触发条件，未验证 Mate 70 驱动实际恢复能力。

| 合成预算问题测试 | 本地转写起播 | 可选云端校正起播 |
| --- | ---: | ---: |
| 筛选期间有新声音，追加短插话 | 1.598 秒 | 未测 |
| 文字显示时出现新声音 | 1.454 秒 | 未测 |
| 筛选期间有新声音 | 1.661 秒 | 未测 |
| 广告和会议决定后提问 | 未测 | 2.804 秒 |
| 换问法并加快语速 | 1.914 秒 | 未测 |
| 换说话声音，预算只有一半了 | 录音完整，误识别后未给建议 | 首次未观测到含“预算”的本地草稿，已出建议但未计时。去掉模拟插话后重测 2.682 秒 |

以上为一次小样本回归，均由 Android 播放头计时，无法代替蓝牙耳机实测。云端重测识别出完整问题，本地误识别尚未解决。

## 0.1.12 实时提示验证版

默认仍用本地转写。聆听开始时预热语音模型，短暂停顿时尝试生成回复。流式文本出现可分段的开头时，先在内存中合成，得到完整回复并通过会中筛选后才播。后续内容与播放并行合成。转写改动会触发重新作答，同一轮只有语言和起始片段完全一致才复用音频。声纹特征与云端校正并行，筛选等待特征最多 400 毫秒，超时按未知说话人处理。

模拟器结果的 `timings` 以最后一帧被判为人声的时间为零点。`approvedMs` 是允许回复的时刻，`synthesisQueuedMs` 和 `audioReadyMs` 分别表示首段排队和合成完成，`shownMs` 是提示文字提交给界面的时刻。界面播放延迟 `ttsStartMs` 取 AudioTrack 播放头越过首个超过振幅阈值的采样点时的读数，不能测到蓝牙链路或耳机的实际出声时间。

ARM64 Android 15 模拟器上用同一条合成预算问题、真实 DeepSeek 请求和 0.1.12 Hermes 验证包测试。以下均为单次读数，起播可能只到“先保留”，不代表听完整个答案。还需在 Mate 70 卓易通和蓝牙耳机上验证首音、分段停顿与播报完整性。

| 测试条件 | 文字提交 | 播放器首音 |
| --- | ---: | ---: |
| 本地转写，筛选中有新声音，追加“嗯” | 1.09 秒 | 1.95 秒 |
| 本地转写，文字出现时触发新声音 | 1.41 秒 | 2.39 秒 |
| 本地转写，筛选中有新声音 | 未生成 | 录音仅收到前半句，约 1.6 秒人声 |
| 云端校正，先有广告和会议决定 | 2.48 秒 | 4.04 秒 |
| 本地转写，筛选中有新声音，重试 | 0.92 秒 | 1.76 秒 |

## 0.1.11 转写与提示

本机草稿在语段结束后显示“正在筛选”，接纳后原位定稿。筛选失败时文字标为未保存，会话结束后清除。每个问题独立等待筛选结果；新的声音起点和孤立填充音会保留已结束的问题，新接纳的相关发言可取代仍在生成的老建议。

[Hermes 验证包](hermes-probe/README.md) 使用独立包名，包含原版 Hermes 自测和 TingCue 界面。会中由 Kotlin Agent 调用 DeepSeek。模拟器使用合成预算提问和短插话，默认本地转写一次测得从句末到文字显示 1.52 秒、播放器启动 4.28 秒。含广告和会议决定的云端定稿样例分别为 3.55 秒、6.10 秒。两组输入不同，均需在真机测量耳机首音。本地混合样例仍出现过漏记和“周五”误识别。

## 0.1.10 会中自动判断

开始聆听后无需点选说话人。TingCue 在端侧为足够长的语段计算临时声音特征，结合本场近期特征得到相似性提示。DeepSeek 结合这个提示、发言和近期讨论决定是否提示、只记转写或跳过；相似性不足时只用上下文。声音特征只在本场内存中使用。短句、首次出现的声音和多人重叠可能被误判，系统无法确认声音来自哪张桌子。完整原音仍由录音设置控制。

## 0.1.9 会话内容筛选

会话主题和最近已接纳的发言用于判断候选转写是否属于本场讨论。单独的填充音在本机跳过，其他候选文字由 DeepSeek 判断相关性。只保留通过筛选的转写；待判断的文字可以作为实时草稿短暂出现。会中提示可提前生成，通过筛选后才播出。云端筛选失败或队列已满时跳过该段并提示。勾选「保留本场录音」保存的是包含环境声的完整录音。此版本按内容判断相关性，无法验证说话人的身份。

## 0.1.7 本地录音与回听

开始聆听前勾选「保留本场录音」，仅对这一次会话生效。会后从「知识库」打开对应会议，可播放整场录音或点一句转写前的时间跳转。选择「仅删除录音」可保留转写和笔记，删除整场会议会一并清理录音。

音频保存在应用私有目录 `files/recordings/<会议 ID>/` 中，以 AAC-LC 单声道 M4A 文件分段写入，每段最多 30 秒。本地 SQLite 保存分段索引和逐句采样位置。应用意外退出时可以找回已完整写入的分段，正在写入的一段可能丢失。云端定稿开关独立于录音保留开关。

## 0.1.6 会中播报修复

麦克风在提示文字出现后再次检测到声音时，已提交的播报会继续。下一条已确认的提示可替换它，结束会话或失去音频焦点会停止播放。在耳机里复测时，等第一条文字出现后立即再发出一声短音，观察这条提示能否起播，随后点结束确认播放停止。

## 0.1.4 云端逐句定稿

在「会话设置 → 转写方式」选择「本机实时字幕 + DeepSeek 逐句定稿」。首次安装和升级都保留本机转写作为默认值。云端模式复用已有 DeepSeek Key，按音频时长计费，界面语言、现场发言语言和 AI 回复语言可分别设置。

云端模式用 Silero VAD 检测人声，同时在手机显示草稿、检索笔记。每个语段结束时，手机将包含句首缓冲的 16 kHz 原始单声道 PCM 封装为 WAV，从内存发给 [DeepSeek ASR](https://api-docs.deepseek.com/zh-cn/guides/asr/)。默认关闭本地录音保存。定稿会替换对应行，笔记使用替换后的文字。耳机提示可以先用本地文字生成，云端改词若在提示提交播放前到达，会用修正后的问题重新生成。已提交播放的提示不会因同一句的修订再次播报。

网络失败、单次请求超时（6 秒）或等待队列已满时，该行使用本机草稿并显示状态。用户可立即开始下一场会话，上一场的定稿完成或回落到本机结果后再归档。如果应用进程意外退出，下次启动会从已写入的文字恢复归档。

按下文相同的 24 段普通话测试音频在开发机逐个提交完整文件，DeepSeek 返回的文字共 60 个编辑错误 / 783 个参考字（7.7%），本地 0.1.3 为 75 个（9.6%）。这组结果衡量单人朗读，不衡量手机断句、多人重叠说话或蓝牙播放延迟。

## 0.1.3 端侧转写基线

「会话设置 → 现场发言语言」独立于「AI 回复语言」。普通话会议可保留默认值，使用流式 Paraformer 识别普通话和夹杂的英文术语。全英文会议可选择 English，使用英语专用的流式 Zipformer。切换在下次开始聆听时生效。

0.1.6 及更早版本的麦克风原音只经过内存缓冲区，不能在会后回放。定稿文字、提示和笔记保存在 TingCue 应用私有目录的 `databases/tingcue.db`，归档笔记可在「知识库」中阅读。

用 sherpa-onnx 2.0.3 在开发机逐帧回放同一批公开录音，按增、删、替换计算错误率，忽略大小写和标点。下表是朗读样本的结果。多人重叠说话、现场噪声和卓易通的麦克风采集质量仍需真机验证。

| 测试集 | 0.1.2 | 0.1.3 |
| --- | ---: | ---: |
| 普通话，24 段 / 783 字 | 48.0% 字错率 | 9.6% 字错率 |
| 同一批普通话，振幅降至 5% | 99.6% 字错率，23 段空白 | 10.7% 字错率，0 段空白 |
| 英语，8 段 / 205 词 | 26.8% 词错率 | 15.6% 词错率 |

普通话样本来自 [THCHS-30 测试集](https://huggingface.co/datasets/FluidInference/THCHS-30-tests/tree/cb125be05c3059f5ef7ad796dfd460a026508dff)，按原始 metadata 顺序用 Python 的 `random.Random(626).sample(rows, 24)` 抽取。英文使用 [LibriSpeech dummy](https://huggingface.co/datasets/hf-internal-testing/librispeech_asr_dummy) 的 clean 验证集前 8 段。结果衡量转写质量，不含耳机播报延迟。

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


## 在安卓手机上测实时耳机提示

1. 打开「知识库」新增笔记，填入“试点预算减半时，决定先保留蓝鹭离线验票”。在「会话设置」填写 DeepSeek Key，主题填“试点预算”，AI 回复语言选中文。界面语言可以单独切换。
2. 连接日常使用的蓝牙耳机，把手机放在讲话人旁边，点「开始聆听」。等状态进入聆听，让对方说“预算减少一半，先保留什么功能？”观察停顿后转写是否包含预算条件和句尾，听耳机中的首句是否提到离线验票，再点来源核对。
3. 让对方在同一轮话中停半拍后改口，再接着讲话。检查旧提示有没有继续播。结束会话，在知识库查看保存的笔记，再重启应用按同一主题追问。
4. 验两秒时，用第二台设备的同一条音轨录下对方尾音与靠近其麦克风的耳机首音。至少测 30 个需要回答的轮次，记录机型、耳机、网络、P50、P95 和漏答。屏幕显示的播放器读到首段语音的耗时可用于定位问题，外录用于声学验收。断开蓝牙或切换系统媒体输出后，再试听一次以核对声音去向。

## Reproduce the end-to-end emulator check

Use a dedicated ARM64 Android 15 emulator with a local token-authenticated emulator gRPC service. On a headless Mac, launch the AVD with `-audio none` to avoid opening a host microphone. Build `:app:assembleDebug :app:assembleDebugAndroidTest`. Install `grpcio-tools` and `grpcio` in a Python virtual environment. Set `ANDROID_HOME` and provide a test `DEEPSEEK_API_KEY` through the shell environment. The suite uses synthetic recordings, saves test credentials only in the temporary debug profile, and makes real provider calls.

```sh
python android/scripts/test-emulator.py emulator-5582 --output /tmp/tingcue-qa
```

Use `--cue-onset` to deliver the microphone onset callback immediately after the cue appears and check that the same cue starts playback. Pass `--microphone-only` to repeat just the real microphone → cloud transcript → playback integration check. Pass `--emulator-sdk /path/to/sdk` when the emulator and build tools use different SDK roots. The output directory contains the instrumentation result, the 30 generated text replies with request durations, and one microphone conversation with the recalled evidence and stage timings. The physical-earbud procedure above is a separate test.
