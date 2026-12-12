# TingCue 0.1.14 开发验证记录

2026-12-12 · [产品计划](tingcue-v1-plan.md) · [真机测试表](tingcue-device-trials.csv)

## TC-01　从 0.1.13 重建

GitHub main 基线为 [cdbbdb4](https://github.com/yangyi626/tingcue/commit/cdbbdb4004560e4365368fec1fa971d4cf63102b)。运行 `git diff --name-status 391840e cdbbdb4` 可列出 21 项文件改动。0.1.12、0.1.13 两个本地验证包分别核对了仓库里的校验文件。0.1.12 没有单独的源码提交，不能据此还原中间版本的逐行改动。相对 0.1.12，0.1.13 重点改动包括独立采集、故障恢复、录音队列、分段起播及校正与筛选并行。原包保持不变。

| 包 | 版本 | APK SHA-256 |
| --- | --- | --- |
| Hermes Probe 原包 | 0.1.12 | `466b5e972a1ef2ca3834161dbd3a4c4c1bc740c20937fbaa4a14182baee98496` |
| Hermes Probe 原包 | 0.1.13 | `6ea6dded17e3e5b868d024ffd5f1db8836dbb191500e5b5ba2db3b8a962560f9` |
| Lite 正式签名重建 | 0.1.13 | `790394b79d468fa8bebbd512aae75c6fb5c266dad64efb8f8eb55b00d67ff53c` |
| Hermes Probe 重建 | 0.1.13 | `004510b8d1c994ac4403ebd6938091ee8fd13986dcf0403867acfd7975f6165f` |
| Hermes Probe 本地开发包 | 0.1.14 | `af84151fa4c680ac2afe3da166f781c7d1741efd01d6a57a05e95f2ecccc6865` |

- 正式包 `io.tingcue.lite` 证书 SHA-256 为 `e43bbd4e518be6bdef7120982290a0c04fef4eb5daaaabf1249730bb99cff789`。
- 验证包 `io.tingcue.lite.hermesprobe.debug` 证书 SHA-256 为 `45b66a8f35055ae32901288ce18621ca40af2f2041b5dea64b222b6031f43cb0`。0.1.13 与 0.1.14 验证包签名匹配，versionCode 从 14 增至 15。两类包的应用数据相互隔离。
- 0.1.13 重建验证包与旧包的 208 个 ZIP 条目中有 3 个 CRC 或尺寸不同。Hermes 压缩包内 7702 个条目的名称、CRC 和大小一致。Chaquopy 的 app.imy 内两个 pyc 文件均只有头部时间戳不同，build.json 仅 app.imy 摘要不同。已验证可从干净源码构建，尚未实现逐字节复现。

### 构建条件和命令

在新目录导出基线，Hermes 使用带 Git 元数据的固定子模块 `f97608f178d1ffeca59860195ab7da295f7c8e5f`。复用已缓存的依赖、签名和 Python 环境，未做空缓存联网构建。Node 24.22.3、pnpm 11.25.0、JDK 17、Gradle 8.11.1、Android Build Tools 35.0.0。准备步骤见 [Android 构建](../android/README.md) 和 [Probe 构建](../android/hermes-probe/README.md)。下列命令在基线源码根目录执行，PROBE_DIR 为仓库外的临时目录。

```sh
sh android/scripts/fetch-speech.sh
(cd frontend && pnpm install --offline --frozen-lockfile && node node_modules/typescript/bin/tsc --noEmit && node node_modules/vite/bin/vite.js build)
(cd android && gradle --offline :app:assembleRelease :app:assembleDebugAndroidTest)
sh android/scripts/sign-apk.sh
python3 android/hermes-probe/stage.py "$PROBE_DIR"
(cd "$PROBE_DIR/android" && gradle --offline :app:assembleDebug :app:assembleDebugAndroidTest)
```

[下载脚本](../android/scripts/fetch-speech.sh) 校验模型输入。重新生成的 Melo model.mobile.onnx SHA-256 为 `371c3a3654c262aff8b1caf14823ff373a9208a5079875c050277998582171ad`。仓库内合成预算问题 budget-question.pcm SHA-256 为 `f1e35abc3e93fe946c2d8509145788d3fb41df0722404a7e377287f68d43de1e`。补充的本地合成短插话和换声问题未入库，SHA-256 分别为 `7fbc86b8b78a1470c518455eec32a925fdf0801662e7b842ec2d4b149c590fe5` 和 `49eabe954239d63ef0d7abe23554d1273009c146dbcdebe40dade724e365e0cf`。

## TC-02　会后定位没听到提示的环节

会话结束后打开「设置 → 会话诊断 → 查看上一场」。可预览 JSON、手动选择文件位置保存，或清空。诊断只保留进程内最近一场的最后 120 个已结束语段和最多 120 次麦克风恢复。新会话会覆盖旧诊断。清空诊断不删除独立保存的文件、录音和笔记。诊断不记录转写、提示原文、知识片段、设备名称、音频或密钥。测试驱动的本地 QA 文件另含合成输入对应的文本，仅在专用模拟器使用。

1. 对照 inputMs、zeroFrameMs、recordingMs、recoveries 和语段 offsetMs。偏移来自 16 kHz 采样计数，缺失的输入不会补进时间轴。SAVED 表示写入完成。ALL_ZERO 表示所有采集帧均为数字零，SIGNAL 只表示存在非零采样。均不能证明某句完整。需对照获授权的原音和参考句核实丢尾或错字。
2. 看 decision 和 result。NOTE 只记录，BACKGROUND 和 DROP 不进入笔记，WAIT 表示生成端等待，筛选、生成超时及合成和播放失败均有独立状态。没有形成语段时看输入状态，不能从空列表推断现场没人说话。
3. 对照 timings。以应用估算的句末为零点，各字段为毫秒偏移，提前检索可能为负值。ttsStartMs 取播放器经过首段非静音帧的时间，可能只说了开头几个字。output 为当时系统报告的媒体路由类别。耳机首词、关键答案和整句完成时间仍需同轨外录。

### 模拟器复测记录

ARM64 Android 15，Emulator 37.3.10.0，使用合成声音。连续录音测试每 5 秒注入一句，共 8 句，在第一句定稿后人为阻塞解码 5 秒。0.1.14 测试驱动增加送音完成确认和排空等待，保留逐句、采样数和解码检查。下列演示命令第二条需要测试环境变量 DEEPSEEK_API_KEY，调用在线服务。

```sh
python3 android/scripts/test-emulator.py emulator-5582 --hermes-probe-build "$PROBE_DIR/android" --continuity --output "$OUT/continuity"
python3 android/scripts/test-emulator.py emulator-5582 --hermes-probe-build "$PROBE_DIR/android" --microphone-only --local-asr --pending-onset --filler-suffix "$FILLER_PCM" --output "$OUT/mic"
```

| 编号 | 构建及输入 | 结果 |
| --- | --- | --- |
| C1 | 0.1.13 干净重建 | 第 8 句有效声音 2720 ms，送音超时，采集和保存均为 688640 个采样 |
| C2 | 0.1.13 重测 | 第 2 句仅 1480 ms，转写止于“一半”，采集和保存仍均为 688640 |
| C3 | 0.1.14 开发中 | 8 句均完整，采集与保存均为 670720，分段 480000 + 190720，解码后含声帧 29056 ms |
| C4 | 0.1.14 开发中 | 采集与保存均为 672000，未检测到超过阈值的语音帧，转写为空，不能据此断言输入全部为数字零 |
| M1 | 本地转写、短插话 | 末词识别成“工”，997 ms 判 NOTE，没播报，记录到 1 次麦克风重启 |
| M2 | 换声、换问法 | 预算条件识别错误，末词只剩“功”，959 ms 判 NOTE，没播报，未重启麦克风 |
| M3 | 复测 M1，保存录音 | 识别完整，命中“离线验票”，播放器 1780 ms 起播、5243 ms 播完 |
| M4 | 关闭录音、显示提示时模拟新声音 | 识别完整，播放器 1465 ms 起播、5904 ms 播完，录音关闭检查通过 |
| C5 | 0.1.14 本地包 | 8 句均完整，采集和保存均为 670080，分段 480000 + 190080，解码后含声帧 28928 ms |
| M5 | 0.1.14 本地包，复测 M1 | 采集和保存均为 8464 ms，筛选 1006 ms 通过，播放器 1350 ms 起播、3601 ms 播完，短插话单列为 NO_TEXT |

**结论与剩余风险**

- 本次 5 次在线试验涵盖开发过程中的不同构建和条件。3 次完整播报，2 次无提示。成功样本均小于 2 秒，无法推断真实耳机达标率。C1–C5 说明只核对写盘采样数会漏掉句尾或输入异常。还不能确定中途缺音发生在模拟器注入、系统驱动还是应用读取。
- 最终开发包通过 17 项 Android 定向回归、连续录音测试及 1 次在线端到端测试。前端类型检查、ESLint、Vite 构建和手机及桌面尺寸的 6 项 Playwright 测试通过。导出交互使用模拟桥接，系统文件选择器尚未在卓易通验证。WAIT、超时和播放失败等分支有状态测试，未全部完成真机故障注入。
- 下一步按同一条授权语音分别核对源 PCM、麦克风输入、已保存 AAC、最终字幕和模型判定。保留所有失败行。先验证“功能”缺字与“一半了”错词，再决定调整采集、解码或筛选。未验证 Mate 70 卓易通、原生机对照和首批 10 轮蓝牙外录，TC-02 仍在进行。
