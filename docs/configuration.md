# 配置与使用 · Configuration

[启动说明 / Installation](installation.md) · [Android 设置 / Android settings](../android/README.md)

## 配置位置 · Where settings live

Android 在应用内配置用户自己的 DeepSeek Key。以下服务端配置只用于浏览器部署。

The Android app uses the key configured on the phone. The web backend reads [settings](../backend/app/config.py) from the environment and `backend/.env`. Keep private values out of source control.

| 配置 / Setting | 用途 / Purpose |
| --- | --- |
| `AI_PROVIDER` | 默认 `deepseek`，可选 `openai` / Provider selection |
| `DEEPSEEK_API_KEY`, `DEEPSEEK_MODEL` | 个人密钥和模型，默认模型为 `deepseek-flash` / Personal key and model |
| `OPENAI_API_KEY`, `REALTIME_MODEL`, `NOTES_MODEL` | 可选 OpenAI 模式 / Optional OpenAI mode |
| `WEKNORA_URL`, `WEKNORA_KB_ID`, `WEKNORA_API_KEY` | 由 [连接脚本](../knowledge/configure.py) 写入 / Provisioned by the knowledge setup script |
| `LOCAL_STREAM_MODEL_DIR`, `LOCAL_SPEECH_MODEL_DIR` | 可选本地识别目录 / Optional local speech directories |

`VITE_TINGCUE_SOURCE_URL` 为前端构建时的公开源码链接。请勿在 `VITE_` 变量中填写密钥。该链接应指向所分发版本的对应源码，详见[贡献指南](../CONTRIBUTING.md)。

Set `VITE_TINGCUE_SOURCE_URL` at frontend build time to the public corresponding source for the distributed version. Never place credentials in client-side settings.

## Live coaching · 实时提示

Connect earbuds, select a scenario and start listening. With the local streaming profile, the browser sends 16 kHz mono PCM in 80 ms packets while speech is active over the same-origin WebSocket `/api/speech/stream`. Zipformer maintains a decoder per utterance and shows revisable text in the transcript panel. A short pause can trigger advance preparation with DeepSeek. The client validates the final text and context before playing the cue. Continued speech cancels a tentative cue; new speech interrupts playback. A dropped socket falls back to the existing WAV endpoint using the buffered turn.

连接耳机并开始聆听后，网页在发言期间通过 WebSocket 连续上传音频，长时间安静时暂停发包。Zipformer 边收边转写，网页在“会话转写”区显示可修订的文字。约 160 毫秒的短暂停顿可触发预生成；每段最多尝试两个候选停顿，继续发言时取消旧提示。约 400 毫秒停顿确认句末后，网页核对最终文本和参考上下文，再播放匹配的提示。预生成会使用模型调用额度。临时草稿只用于页面显示，知识库使用定稿后的发言。流式连接中断时，当句保留的音频会走原有 WAV 接口，重新开始会话可重新连接。

### Local streaming profile · 本地流式语音配置

Run `sh backend/setup-local-speech.sh` after creating the backend virtualenv. Copy both printed model directory settings into `backend/.env` and restart. `LOCAL_STREAM_MODEL_DIR` enables the bilingual Zipformer stream. `LOCAL_SPEECH_MODEL_DIR` enables SenseVoice final correction and the existing local speech profile. The Mac worker synthesizes Mandarin and English cues; unavailable voices fall back to DeepSeek. The frontend selects streaming when `/api/status` advertises `streaming_asr: true`. Leaving both directories unset uses the existing cloud turn-based path. [Zipformer model](https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20)

在后端虚拟环境建好后运行安装脚本，将打印的两个模型目录配置写入 `backend/.env` 并重启后端。Mac 构建合成语音的常驻进程需要 Xcode Command Line Tools。安卓手机只需刷新原网页。

## Knowledge library · 知识库

Open [the library](http://127.0.0.1:4173/#library) to browse local and archived notes as cards or a scenario/topic tree. Search by topic, note text or a locally available transcript. Open a note to read it, review the original transcript on the recording browser, or use it in the next session.

打开[知识库](http://127.0.0.1:4173/#library)，可以用卡片浏览笔记，或按「场景 → 主题 → 记录」逐层展开。搜索覆盖主题、正文和当前浏览器中的转写。详情里可查看同主题笔记，或将当前笔记带入下一场会话。

The browser keeps session transcripts in IndexedDB. After a session, the backend extracts a note from room speech. The browser saves it locally and queues it for WeKnora. Interrupted sync can retry on reopening, on the next session, or from the library. Only extracted session notes are automatically sent to WeKnora. Handwritten notes and prior browser-only notes can still be selected manually.

会话结束后，浏览器先保存笔记，再异步同步到 WeKnora。重复提交通过会话 ID 去重。未同步的笔记可以手动重试，重新打开网页或开始会话时也会重试。完整转写继续保存在当前浏览器。

At session start, topic lookup fetches up to three matching note titles. Without a topic it fetches recent notes from the same scenario. Live coaching uses any references already in memory and continues when the knowledge service is offline. These Markdown entries use WeKnora's draft storage and document API. This first version needs no embedding service.

开场时可选填主题，按标题匹配最多三条历史笔记；留空时按场景取最近三条。准备参考资料与开始录音并行，每轮提示只读取已到达的资料。首版使用 WeKnora 的 Markdown 草稿存储与文档接口，支持按主题和场景找回。数据库在 `knowledge/.runtime/data/weknora.db`。个人凭据和数据库均已排除在 Git 之外。

## Hermes Agent · 会前准备与会中提示

在会话设置中选择 AI 回复语言，点击「准备发言 · Hermes」。可以指定一篇参考笔记，或让 WeKnora 按主题（主题为空时按场景）找回最多三篇。Hermes 将笔记片段交给后端配置的 DeepSeek 模型，生成一段开场白和两个可能的追问，每项都可展开核对笔记原文。没有匹配笔记时，页面会提示选择资料。准备期间可随时开始聆听。

Choose the output language in Session settings and click **Prepare with Hermes**. Select a reference note or use automatic WeKnora recall by topic or scenario. The agent sends up to 850 characters per note to DeepSeek and returns an opening and two likely follow-up questions. Each item includes a source excerpt checked against the note. Live audio has its own request path.

从仓库根目录安装可选的 Hermes 运行环境，使用 Python 3.12 或 3.13。默认复用后端 Python 创建独立虚拟环境，可用 `PYTHON` 指定解释器。Install the optional runtime from the repository root after setting up the backend:

```sh
sh backend/integrations/hermes/setup.sh
```

源码作为 Git 子模块保存在 `backend/integrations/hermes/source`，固定于上游 `v2026.9.24`。后端仅在收到 `POST /api/preparation` 时启动一个独立 Hermes 进程，使用 `backend/.env` 中的 `DEEPSEEK_API_KEY` 和 `DEEPSEEK_MODEL`（默认 `deepseek-flash`）。每次准备使用临时配置目录和空工具集；进程退出后删除临时数据。

The [upstream source](https://github.com/NousResearch/hermes-agent/tree/v2026.9.24) is pinned as a Git submodule. The setup script checks it out and installs it into `backend/.runtime/hermes/venv`. FastAPI starts one tool-free Hermes turn on demand in a temporary profile. No additional listening port is required.


默认 DeepSeek 模式下，点击「开始聆听」后，如果有选中或找回的笔记，TingCue 会在后台运行一次 Hermes，根据笔记准备可能的追问及对应原文。遇到实际提问时，TingCue 在本场参考资料内按问题匹配片段，交给实时模型组织成一句回复。Hermes 还在运行或暂时不可用时，实时模型可以直接使用已就绪的原文。会后只将整理好的笔记归档到 WeKnora，Hermes 的临时会话不会形成第二份长期知识库。

In DeepSeek sessions, starting the microphone also starts an optional background Hermes preparation when reference notes are available. For each spoken question the browser prioritizes matching passages from the selected or recalled session notes. The cue model can answer from the original notes while Hermes is still working. Durable meeting notes are archived in WeKnora.

### Personal speaking preferences · 个人发言偏好

在「会话设置 → 我的发言偏好」里输入习惯，或从喜欢的一句提示中提取建议，编辑后点击「记住这个偏好」。下次打开会话时，DeepSeek 会中提示、OpenAI 实时会话以及 Hermes 会前准备都会使用已保存的表达偏好。用户可以随时编辑或忘记。发言偏好只影响措辞、语气和组织方式，输出语言仍由会话设置决定。

The single-user local backend stores explicitly saved preferences using the native Hermes user profile at `backend/.runtime/hermes/profile/memories/USER.md`. Set `TINGCUE_HERMES_HOME` to choose a dedicated profile directory. Devices connected to the same backend share this profile. Preferences are loaded before a session and cached for cue generation. Meeting transcripts and suggested preferences do not automatically update the user profile. Meeting notes are archived in WeKnora.
