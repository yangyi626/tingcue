# 0.1.17 全程 DeepSeek 语音验证

2026-12-14 · Android 15 ARM64 模拟器 · Hermes Probe 调试版 · versionCode 18

本地测试使用一把 DeepSeek Key，未使用真实会议内容。手机端独立使用自身已配置的 Key。全程 DeepSeek 复用原有的发言筛选、知识库检索和在线回答。只有获准播放的建议及用户主动发起的试听才请求合成。停止或替换播报会取消对应的语音请求。按正常停顿或最长约 20 秒分段上传，连续说话期间没有逐字草稿。应用仍打包本机语音模型以支持其他模式。

| 合成提问测试 | 句末至播放器起播 | 句末至播完 | 结果 |
| --- | ---: | ---: | --- |
| 首次注入 | 2.522 s | 5.763 s | 失败。模拟器出现音频驱动 I/O 错误，连续全零，3.20 秒处重开麦克风，只听到问题后半句 |
| 带持续背景嗡声 | 2.635 s | 6.560 s | 预算条件及句尾正确，引用离线验票并播完 |
| 不保留录音 | 2.877 s | 6.189 s | 同样保留条件和句尾，播完后确认无本地录音文件 |
| 最终包，提示出现时模拟新发言开始 | 3.133 s | 6.105 s | 完整播报，未被新发言开始事件打断 |

前三轮后修正了空转写被标记成本地回退的诊断显示。三条完整样例的起播均超过 2 秒。播放器回调没有计入实际耳机传输和听觉延迟，尚未在 Mate 70 卓易通验证。开发机一次英文 HTTP 试听出现断流，安卓端两轮中英文联网合成与播放均通过。网络中断和部分音频缺失仍有风险。

前端通过类型检查、ESLint、构建及 22 项 Playwright 测试。DeepSeekVoiceTest 验证 PCM 拆包、缺失半个采样、云端空结果和失败诊断，以及配置临时测试密钥后的中英文播放。APK 已检验签名、对齐和 [SHA-256](../releases/TingCue-Hermes-Probe-0.1.17-arm64.apk.sha256)，解包后未检出本地两把服务密钥。

复测使用专用模拟器与合成音频。按 Android 构建说明生成 Probe 和测试 APK，进程环境中准备 DEEPSEEK_API_KEY，测试会调用计费接口。

```sh
python3 android/scripts/test-emulator.py emulator-5582 --emulator-sdk "$EMULATOR_SDK" --hermes-probe-build "$PROBE_DIR/android" --microphone-only --deepseek-voice --expect-half --cue-onset --output "$OUT/deepseek"
```
