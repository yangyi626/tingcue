# 第三方组件与许可 · Third-party notices

TingCue 的 [AGPL-3.0-only 声明](NOTICE) 适用于项目的原创部分。第三方作品的版权和原有许可保持不变。此清单覆盖主要直接依赖、独立服务和可选组件。具体安装包的传递依赖、模型和原生库随构建而异，发布前应按实际构建产物核验。

Third-party works retain their own copyrights and licenses. This inventory covers principal components. Verify transitive dependencies, models, native libraries and applicable notices against the exact distribution. A service integration does not grant rights to redistribute the service or its models.

## Android 与 Web

| 组件 | 使用范围和条款 | 依据 |
| --- | --- | --- |
| React, React DOM | Web 与 Android 共用界面，MIT | [React 许可](android/app/src/main/assets/notices/React-LICENSE.txt) · [前端锁文件](frontend/pnpm-lock.yaml) |
| Sherpa-ONNX 2.0.3 | Android 人声检测与说话人特征，Apache-2.0 | [许可](android/app/src/main/assets/notices/sherpa-onnx-LICENSE.txt) |
| pyannote segmentation 3.0 | Android 本地重叠发言检测，MIT | [公开 ONNX 转换](https://huggingface.co/onnx-community/pyannote-segmentation-3.0) · [pyannote 许可](android/app/src/main/assets/notices/pyannote-LICENSE.txt) |
| ONNX Runtime | 移动端推理，MIT | [许可](android/app/src/main/assets/notices/onnxruntime-LICENSE.txt) |
| GTCRN | 安卓可选语音降噪。上游 MIT，构建时附带 assets/denoise/LICENSE | [模型项目](https://github.com/Xiaobin-Rong/gtcrn) · [Sherpa-ONNX 转换权重](https://github.com/k2-fsa/sherpa-onnx/releases/tag/speech-enhancement-models) · [下载及校验](android/scripts/fetch-speech.sh) |
| Silero VAD | 人声检测，MIT。构建时将许可放入 APK 的 assets/vad/LICENSE | [上游许可](https://github.com/snakers4/silero-vad/blob/v5.1.2/LICENSE) · [下载及校验脚本](android/scripts/fetch-speech.sh) |
| Alibaba 3D-Speaker CAM++ | 说话人特征模型，项目记录为 Apache-2.0。发布时核对实际权重及转换来源 | [模型卡](https://www.modelscope.cn/models/iic/speech_campplus_sv_zh-cn_16k-common) · [组件记录](android/app/src/main/assets/notices/components.txt) |
| OkHttp 4.12.0, AndroidX SQLite Bundled 2.5.2, PDFBox Android 2.0.27.0 | 网络、数据存储与文档导入，Apache-2.0。SQLite 核心为公有领域 | [构建文件](android/app/build.gradle.kts) · [OkHttp](https://github.com/square/okhttp) · [AndroidX](https://developer.android.com/jetpack/androidx/releases/sqlite) · [PDFBox Android](https://github.com/TomRoush/PdfBox-Android) |
| Marked 18.4.1 | Markdown 阅读和目录生成，MIT | [许可](android/app/src/main/assets/notices/Marked-LICENSE.txt) |
| jsoup 1.21.2 | 网页正文提取，MIT | [许可](android/app/src/main/assets/notices/jsoup-LICENSE.txt) |
| Gradle Wrapper | Android 构建工具，Apache-2.0 | [启动脚本](android/gradlew) · [版本](android/gradle/wrapper/gradle-wrapper.properties) |
| CMUdict | 早期本机语音版本保留的词典声明。0.1.18 已移除本机 STT 和 TTS 权重 | [原始声明](android/app/src/main/assets/notices/CMUdict-LICENSE.txt) |

## 智能体与知识库 · Agent and knowledge

- [Hermes Agent](https://github.com/NousResearch/hermes-agent/tree/f97608f178d1ffeca59860195ab7da295f7c8e5f) 由 Nous Research 发布，采用 [MIT](android/app/src/main/assets/notices/Hermes-LICENSE.txt)。桌面集成使用 Git 子模块。独立 [Hermes Probe](android/hermes-probe/README.md) 另行打包运行时代码、插件与 Skills，见 [打包逻辑](android/hermes-probe/package-runtime.py)。上游各文件或扩展如有独立许可，按其声明处理。
- Probe 使用 [Chaquopy](https://github.com/chaquo/chaquopy)、[CPython](https://docs.python.org/3/license.html) 和 Python 依赖，包括 [原生构建清单](android/hermes-probe/fetch-native.py) 中的 psutil、pydantic-core、jiter、cryptography、cffi 和 libffi。发布时核对各包的许可文本、版权声明、二进制及其依赖。Hermes 的 MIT 声明不覆盖整个运行环境。
- [腾讯 WeKnora v0.9.1](https://github.com/Tencent/WeKnora/tree/71c32af9273482e0dad013d0e3bea2f4d719516c) 的主体采用 MIT，上游另列第三方条款，见 [完整声明](android/app/src/main/assets/notices/WeKnora-LICENSE.txt)。[桌面安装脚本](knowledge/setup.sh) 固定版本。手机端的中文相邻双字检索参考该项目，APK 不打包 WeKnora 服务。

## 后端与可选语音 · Backend and optional speech

- [后端直接依赖](backend/pyproject.toml) 包含 FastAPI 和 pydantic-settings（MIT），HTTPX、Uvicorn 和 websockets（BSD-3-Clause）。完整版本见 [依赖锁文件](backend/requirements.lock)。
- 可选桌面语音使用 Sherpa-ONNX、NumPy 及 [安装脚本](backend/setup-local-speech.sh) 指向的 SenseVoice 和 Zipformer。NumPy 及其分发包中的库有多项声明。模型权重需另行核对各自的模型卡与条款，勿仅依据推理框架的许可分发权重。
- DeepSeek、OpenAI 等外部服务按各自的 API 条款使用。项目不授予第三方模型、账号、密钥或服务额度。

## 可选短句音频 · Optional generated speech

部分本地测试包可包含用 DeepSeek 生成的完整语音片段。仓库保留[公开台词](android/voice/replies.json)和[生成脚本](android/scripts/render-replies.py)。分发前请单独核对服务条款与音频使用条件。构建参数 `-PomitReplyAudio` 可排除这些音频。

Local test builds may include speech clips generated with DeepSeek. Review the applicable service terms and permissions for the clips before distributing a build. Use `-PomitReplyAudio` to exclude them.

## 分发复核 · Distribution checks

1. 按实际变体列出 Web 包、Gradle 运行时依赖、嵌套归档、Python 包、原生库和模型。对照锁文件与上游版本，补齐所需版权、许可全文和 NOTICE。
2. 核对 [Android 已有声明](android/app/src/main/assets/notices/)、APK、Web 产物及 Probe 内的 hermes-runtime.zip。核验压缩、裁剪和打包没有遗漏必要声明。
3. 对照 [商业使用说明](COMMERCIAL.md) 提供匹配构建的源码和脚本。遇到权利或兼容性不清楚的组件，先确认再分发。
