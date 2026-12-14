# TingCue

[![License AGPL-3.0-only](https://img.shields.io/badge/license-AGPL--3.0--only-006B59)](LICENSE) · [贡献指南 / Contributing](CONTRIBUTING.md) · [安全 / Security](SECURITY.md) · [商业使用 / Commercial use](COMMERCIAL.md)

TingCue 在多人讨论、工作汇报和即兴发言中聆听现场对话，结合相关笔记，给出一句可以直接说出口的建议。界面和 AI 回复可分别选择中文或英文。

TingCue listens during group discussions, presentations and impromptu talks. It uses relevant notes to suggest a short reply you can say aloud. Choose Chinese or English independently for the interface and the reply.

## 开始使用 · Get started

| 方式 / Platform | 运行方式 / How it works | 从这里开始 / Guide |
| --- | --- | --- |
| Android | 手机收音、存储和检索，联网使用 DeepSeek 转写、生成建议和播报。The phone runs independently and uses DeepSeek online. | [安装与构建 / Android](android/README.md) |
| Web | 浏览器配合本地 Python 服务和 WeKnora Lite。Run the browser client, FastAPI and knowledge service locally. | [本地启动 / Local setup](docs/installation.md) |

**隐私与费用**　请在获得参与者同意后开始聆听。Android 即使关闭录音保存，也会在内容筛选前将检测到的人声发送给 DeepSeek。在线调用可能产生费用。提示跟随手机当前媒体输出，耳机断开后可能外放。

**Privacy and cost**　Obtain participants’ consent before listening. Android sends detected speech to DeepSeek before filtering even when local audio saving is off. Provider charges may apply. Disconnecting headphones may switch playback to the speaker.

## 文档 · Documentation

- [运行架构与接口 / Architecture and API](docs/architecture.md)
- [配置、语音与知识库 / Configuration, speech and knowledge](docs/configuration.md)
- [独立 Hermes 验证包 / Hermes Probe build](android/hermes-probe/README.md)
- [贡献与测试 / Contributing and testing](CONTRIBUTING.md)

## 开源许可 · License

Copyright (C) 2026 yangyi626 · **SPDX-License-Identifier: AGPL-3.0-only**

除另有标注外，TingCue 的原创代码和文档采用 [GNU Affero 通用公共许可证第 3 版](LICENSE)，仅适用该版本。允许使用、修改和商用。分发 APK 等二进制文件时，须按协议提供对应源码。如果修改后的程序支持用户通过网络远程交互，须向这些用户显著提供免费获取该版本对应源码的途径。软件不提供任何担保。

Original TingCue code and documentation are licensed under the [GNU Affero General Public License, version 3 only](LICENSE), unless otherwise marked. Use, modification and commercial use are permitted under its terms. When distributing binaries, provide the corresponding source as required by the license. If your modified version supports remote network interaction, prominently offer those users free access to its corresponding source. TingCue comes without warranty.

[版权声明 / Copyright](NOTICE) · [第三方组件及许可 / Third-party notices](THIRD_PARTY_NOTICES.md) · [源码与构建 / Source and builds](https://github.com/yangyi626/tingcue)
