# TingCue 0.1.18 语音与包体验证

2026-12-14 · Android 15 ARM64 模拟器 · Hermes Probe debug · versionCode 19

两个包的包名、签名证书与 ABI 相同。字节数按本地 APK 文件统计，1 MiB 为 1,048,576 字节。

| 版本 | 字节 | MiB |
| --- | ---: | ---: |
| 0.1.17 | 509,886,076 | 486.27 |
| 0.1.18 | 134,056,178 | 127.85 |

减少 358.42 MiB（73.71%）。用 apksigner 验证签名，zipalign 检查对齐，核对 [SHA-256](../releases/TingCue-Hermes-Probe-0.1.18-arm64.apk.sha256)。解包检查未找到本地环境中的服务密钥。新版移除 assets/asr、asr-en、tts 和 tts-en。保留的两个 ONNX 文件为 Silero VAD 和 CAM++，分别用于断句和声音特征比较。Hermes 运行包、Chaquopy、知识库和录音功能仍在。

## 测试

前端类型检查、ESLint、构建和 22 项 Playwright 测试通过。Android 回归组返回 OK，覆盖安装包资产、静音恢复、原始 PCM、尾帧、录音、知识库和筛选。独立连续性测试注入 8 遍合成提问，覆盖录音分片边界及消费端阻塞 5 秒，检查输入和保存样本数一致、回放语音及送往转写的语段数。另用临时密钥运行 DeepSeekVoiceTest，验证在线中英文播放、PCM 解析与失败诊断。可选测试按各自前置条件执行。

麦克风注入合成提问，使用真实 DeepSeek 接口。应用依据先前的合成笔记建议保留蓝鹭离线验票。计时起点为人声检测最后一帧，终点为 Android 播放器起播回调，不含蓝牙声学延迟。

| 场景 | 句末至起播 | 结果 |
| --- | ---: | --- |
| 冷启动后首次注入，叠加嗡声 | 2.497 s | **失败**。模拟器驱动报 I/O 错误，连续全零 3 秒，在 3.16 秒重开麦克风。仅转出“保留什么功能？”，录音标记中断 |
| 不保存录音，筛选中触发下一次发言开始事件 | 2.994 s | 完整转写并引用笔记，播完，无本机录音 |
| 保存录音，叠加嗡声，提示出现时触发下一次发言开始事件 | 2.725 s | 完整转写并引用笔记，播完，录音保存成功 |

没有达到 2 秒目标。模拟器输入故障的丢音风险仍存在。Mate 70 卓易通和实际蓝牙耳机尚未验证。

按 [Hermes Probe 指南](../android/hermes-probe/README.md) 在新构建目录生成 debug 和 androidTest APK，安装至专用模拟器。以下命令在仓库根目录执行，后两条使用环境变量 DEEPSEEK_API_KEY 并产生调用费用。

```bash
args=(emulator-5582 --emulator-sdk "$EMULATOR_SDK" --hermes-probe-build "$PROBE_DIR/android" --installed)
python3 android/scripts/test-emulator.py "${args[@]}" --continuity --output "$OUT/continuity"
python3 android/scripts/test-emulator.py "${args[@]}" --microphone-only --expect-half --without-recording --pending-onset --output "$OUT/nosave"
python3 android/scripts/test-emulator.py "${args[@]}" --microphone-only --expect-half --steady-hum --cue-onset --output "$OUT/hum"
```
