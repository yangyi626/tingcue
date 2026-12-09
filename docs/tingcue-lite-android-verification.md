# TingCue Lite 0.1.0 安卓内测记录

2026-12-10。本机生成单一签名 APK，并在 ARM64 Android 15 模拟器上安装、更新和启动。手机内运行流式语音识别、会话 Agent、个人偏好、知识检索和系统语音合成。会中回复与会后整理调用 DeepSeek。桌面 Hermes 与 WeKnora 仍可按原服务部署。

[下载 APK](https://github.com/yangyi626/tingcue/releases/download/v0.1.0/TingCue-Lite-0.1.0-arm64.apk) · [SHA-256](../releases/TingCue-Lite-0.1.0-arm64.apk.sha256) · [安装、构建和真机测试步骤](../android/README.md) · [完整开发方案](tingcue-lite-android-plan.md)

## 拿到手机以后能做什么

1. 首装后录入自己的 API Key，分别设置界面语言与 AI 输出语言，连接耳机并授权麦克风。资料与偏好可稍后添加。
2. 聆听期间看流式转写。停顿期间预检索和预生成，话轮确认后才准许提交短句播报。继续说话会撤销旧生成。系统语音未就绪或设备未检测到耳机时，界面显示文字提示。
3. 在知识库查看笔记、导入 TXT 或文字 PDF、搜索片段并打开对应原文。添加、编辑或忘记发言偏好。会后把定稿发言整理为本机笔记，下一场可按主题及发言检索；整理失败可手动重试。

## 哪条链路已经跑通

在 Android 测试进程中，先把合成的上一场发言“会议决定：预算减半时仅保留蓝鹭离线验票功能”交给归档流程，等待真实模型整理并写入 SQLite。第二场由可见 Activity 启动前台录音服务，模拟器的虚拟麦克风收到测试语音“预算减少一半，你建议先保留什么功能？”。第二场没有手动钉选上一场资料。

| Android 设备测试结果 | 此次观测 |
| --- | --- |
| 识别定稿 | “预算减少一半你建议先保留什么功能” |
| 历史证据 | 自动取回上一场归档的《试点预算》，来源带页码、偏移和片段 |
| 屏幕提示 | “预算减半的话，我建议先只保留蓝鹭离线验票功能。” |
| 本轮阶段耗时 | 相对最后一帧检测到的人声，检索结果就绪 158 ms，话轮确认 407 ms，首句可展示 570 ms。单次样本，输入为虚拟麦克风的合成语音 |
| 会后 | 结束后新笔记写入知识库，测试核对文档数增加 |
| 语音输出 | 此轮设备没有可用耳机路由，所以显示文字；单独用系统英文 TTS 合成非静音语音文件通过 |

检索回归覆盖了“多场旧记录重复提问，较新的记录给出答案”。在匹配片段中兼顾全文相关性、用户钉选和近期证据，去除相同片段，最多向模型提供三段。用户在界面看到的是检索到的参考资料。首版以全文关键词和中文双字组合检索，跨词义召回仍需扩大语料评测。

## 设备与模型验证

| 检查项 | 结果 |
| --- | --- |
| Android 仪器测试 | 8 项通过。覆盖两场会议的归档与自动找回、真实中文音频的中间结果、本地检索与偏好持久化、重复问题对新决定的影响、真实 PDF 第二页与 UTF-8 导入、带偏好和专有事实的线上模型调用、30 例中英提示、系统英文语音合成 |
| 单轮文字质量 | 相同的一组 30 个合成案例送入手机 Lite 和桌面 Hermes AIAgent 的限定单轮配置。两个版本均有 30/30 条命中预设关键词或等待条件。覆盖资料事实、纠正、缺资料、风格和主动等待；没有做用户盲评，也没有评估上游多工具 Agent 的全部能力 |
| 手机模型请求 | 30 次完整文字生成耗时，中位数 513 ms，P95 为 1,328 ms，最长 1,342 ms。计时起点是发送已组装的文字请求，不含收音、检索、断句或 TTS |
| 既有网页回归 | Playwright 的桌面及移动视口共 14 项通过 |
| 交付物 | 242,920,509 字节（231.7 MiB），其中三个随包 ONNX 权重合计 189.0 MiB；ARM64，最低 Android 8.0（API 26），目标 API 35。APK v2/v3 签名及 zipalign 检查通过；解包扫描确认构建机的 DeepSeek 密钥未进入发布包 |

[合成测试输入](../android/qa/cue-cases.json) · [本轮模型输出、麦克风实测和各阶段耗时](tingcue-lite-android-qa.json) · [测试代码](../android/app/src/androidTest/java/io/tingcue/lite)

## 真机验收尚待完成

两秒指标从讲话人最后一个字计到耳机实际出声。当前只有模拟器，没有物理手机与耳机测量结果。发布前在明确的手机、耳机、TTS 引擎及网络组合上录制至少 30 轮，统计 P50、P95、漏答和超过 2 秒的轮次，单列冷启动。还需验证蓝牙断连与外放、锁屏 30 分钟、来电打断、厂商后台限制、多人或嘈杂场地，以及设备实际耗电与温升。当前 APK 用于侧载内测。

**English summary.** The signed ARM64 APK was installed on an Android 15 emulator. A real DeepSeek call answered a synthetic microphone question using an automatically retrieved previous meeting note. The screen cue appeared 570 ms after the last detected speech frame in one run. Physical Bluetooth earbud latency and long-session device behavior still require field testing.
