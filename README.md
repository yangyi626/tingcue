# TingCue

TingCue listens to a conversation and gives you a short spoken suggestion through your earbuds. The first implementation runs in a browser. Choose Chinese or English independently for the interface and AI responses.

TingCue 聆听现场对话，在耳机里给出一句可以直接说出口的建议。首版为网页，界面和 AI 回复可分别选择中文或英文。

TingCue 安卓 0.1.18 内测版使用 DeepSeek 在线转写、生成建议和播报，手机负责收音、分段、偏好与知识检索。关闭录音保存时也会上传检测到的人声。Android 0.1.18 uses DeepSeek for transcription, replies and speech. Audio capture, segmentation, preferences and retrieval run on the phone. Detected speech is uploaded even when recording is off.

[1.0 产品开发计划 · Product roadmap](docs/tingcue-v1-plan.md) · [离线任务看板 · Offline checklist](docs/tingcue-v1-plan.html) · [真机验收表 · Device trials](docs/tingcue-device-trials.csv)

[APK 安装与构建 · Android setup](android/README.md) · [分模块实现计划 · Implementation plan](docs/tingcue-lite-android-plan.md) · [设备验证记录 · Verification](docs/tingcue-lite-android-verification.md)

## Services · 三个服务

| Directory / 目录 | Responsibility / 职责 | Local address / 本地端口 |
| --- | --- | --- |
| `frontend/` | Browser UI, audio capture and playback, local transcripts, same-origin API proxy · 浏览器界面、收音、播放、本地转写、API 转发 | http://127.0.0.1:4173 |
| `backend/` | DeepSeek voice and coaching, note extraction and WeKnora integration · 语音、回复、笔记提炼及知识库接入 | http://127.0.0.1:4174/api/status |
| `knowledge/` | Local WeKnora Lite service and SQLite storage · 本地知识服务和 SQLite 数据 | http://127.0.0.1:4185/health |

## Run locally · 本地启动

Run these commands from the repository root in separate terminals. The frontend runs on Node.js 24 LTS and pnpm 11. The backend runs on Python 3.12+ with FastAPI and Uvicorn. Configure `DEEPSEEK_API_KEY` in `backend/.env`. The existing OpenAI mode supports `AI_PROVIDER=openai` plus `OPENAI_API_KEY`.

从仓库根目录运行。前端使用 Node.js 24 LTS 和 pnpm 11，后端使用 Python 3.12+、FastAPI 和 Uvicorn。密钥保存在 Git 忽略的 `backend/.env` 中。首次部署知识库先执行 `sh knowledge/setup.sh`（需要 Git、Go 1.26+ 和 C 编译工具），本机已构建的服务可直接启动。

```sh
# Knowledge service / 知识库
sh knowledge/start.sh
```

```sh
# Connect a fresh installation once / 新环境首次连接
python3 knowledge/configure.py
# Backend / 后端
# First installation / 首次安装（已创建的虚拟环境可复用）
python3.12 -m venv backend/.venv
backend/.venv/bin/python -m pip install -r backend/requirements.lock
# Start from the repository root / 从仓库根目录启动
backend/.venv/bin/python -m uvicorn app.main:create_app --factory --app-dir backend --host 127.0.0.1 --port 4174
```

```sh
# Frontend / 前端
cd frontend
pnpm install --frozen-lockfile
pnpm build
pnpm start
```

Open http://127.0.0.1:4173 on the same computer. Phone microphone access needs HTTPS or a USB-forwarded localhost. All three services listen on loopback for personal development.

在本机打开 http://127.0.0.1:4173 。手机通过 HTTPS 或 USB 转发的 localhost 访问麦克风。三个服务默认只监听本机。

## React frontend · 前端工程

The same React + TypeScript client serves both screen sizes. On phones the session controls stack above the settings, with navigation at the bottom. On desktop the settings sit next to the live console. Both views share one session controller across hash-route changes.

前端按功能组织。页面组件负责展示和交互，设备生命周期独立于页面挂载。路由保留 `#session` 和 `#library`，原有浏览器笔记继续使用同一来源的 IndexedDB。

| Directory | Responsibility / 职责 |
| --- | --- |
| `src/app/` | App composition, hash navigation and layout · 应用装配、导航、布局 |
| `src/features/session/` | Session UI, microphone lifecycle, playback, DeepSeek and WebRTC transports · 会话界面、收音和播放 |
| `src/features/library/` | Browsing, search, topic tree and note reader · 浏览、搜索、主题树与笔记详情 |
| `src/entities/note/` | Local records, extraction and retryable archive sync · 笔记状态、提炼与归档重试 |
| `src/shared/` | Typed API, IndexedDB, bilingual messages and common components · 公共类型、接口、存储与双语资源 |
| `tests/` | Playwright regressions for desktop and mobile · 双端浏览器回归测试 |

From `frontend/`, run `pnpm dev` for hot reload at port 5173, `pnpm lint` for ESLint, and `pnpm build` for strict type checking and the Vite build. Run `pnpm exec playwright install chromium` once, then `pnpm test:e2e`. A local Chrome installation can be selected with `CHROMIUM_PATH`. Use port 4173 for existing personal notes because browser storage is origin-specific.

在 `frontend/` 下执行上述命令。日常使用和安卓 USB 调试继续打开 4173 端口。Vite 开发服务器和构建后的 Node 服务都转发同源 `/api` 请求。

## Backend development · 后端开发

FastAPI publishes the active provider’s API contract at [OpenAPI](http://127.0.0.1:4174/openapi.json) and [interactive docs](http://127.0.0.1:4174/docs). Handlers in `backend/app/routes.py` validate typed request/response schemas. Coaching instructions live in `coaching.py`; HTTP calls and provider response parsing live in `providers/`. Add provider-specific mappings there, wire them in `main.py`, then run the contract tests. Environment variables override `backend/.env`. For a different knowledge host, set `WEKNORA_URL`, `WEKNORA_KB_ID` and `WEKNORA_API_KEY`.

路由和数据结构定义对客户端的契约；提示词在 `coaching.py`，模型及知识库调用在 `providers/`。切换模型适配器时在 `main.py` 装配，前端继续使用同一组接口。当前知识库写入去重面向单个后端进程；扩展到多副本时需要共享的幂等记录或知识库唯一约束。迁移服务主机时，分别迁移知识库数据和服务端环境配置，浏览器里的转写仍按站点来源保存。

```sh
cd backend
.venv/bin/python -m unittest discover -s tests -v
# Install the optional style checker / 安装代码检查工具
.venv/bin/python -m pip install ruff==0.17.6
.venv/bin/ruff check app tests
.venv/bin/ruff format --check app tests
```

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

## Device trial · 真机验证

Ask three related questions in one session. Try an English interface with Mandarin cues, then Mandarin UI with English cues. Measure the time from each question ending to the first audible cue (initial target: two seconds). Verify which microphone picks up a partner across the table, how playback behaves during an interruption or earbud disconnect, and whether the extracted note can inform a later session.

在同一场会话中连续提三个相关问题，分别测试英文界面配中文提示、中文界面配英文提示。记录从问题结束到耳机首音的时间（初始目标为两秒），检查隔桌收音、打断、耳机断连后的播放行为，以及知识笔记能否在下一场会话被引用。

Streaming benchmark on Apple M6 and Chrome, with five synthesized Mandarin/English questions repeated twice through a simulated microphone. All ten showed a draft before the question ended (0.41–0.78 s from playback of the test input). The warm local backend and real DeepSeek calls reached Web Audio playback scheduling 0.70–1.31 s after the last detected speech, median 0.86 s. This excludes Bluetooth output; cloud generation time varies.

本机用同一组五个中英文问题各测两次。10 次均在问题说完前显示临时转写，第一条文字在测试音频开始后 0.41–0.78 秒出现。热启动后，句末到浏览器启动播放为 0.70–1.31 秒，中位数约 0.86 秒。蓝牙耳机首音需按下方步骤实测。云端出字速度会影响单次结果。

### Android over USB · 安卓 USB 实测

1. Start the services on the Mac. Connect the Android phone using a data cable, enable Developer options and USB debugging, unlock the phone, and accept the computer authorization.
2. In **desktop Chrome**, open `chrome://inspect/#devices`, enable **Discover USB devices**, open **Port forwarding**, and enable a rule from device port `4173` to `localhost:4173`. With Android Platform Tools installed, `adb reverse tcp:4173 tcp:4173` is an alternative.
3. Connect the earbuds **to the phone** and open `http://localhost:4173` in Android Chrome. Grant microphone access. Keep the page in the foreground.
4. Ask ten distinct questions, including the first turn. Count missed and interrupted cues. The delay under the cue measures the last detected speech frame to Web Audio playback scheduling. To include Bluetooth, use a second device to record the speaker and one earbud together, then measure the gap between the two waveforms. Count how many of the ten produce an audible, useful cue within two seconds.

Mac 保持服务运行。手机开启 USB 调试，用数据线连接 Mac 并授权。电脑 Chrome 按上述端口转发，手机连接耳机并打开 `http://localhost:4173`，允许使用麦克风。请另一人正常提问，测试普通话、句中停顿和中途插话。页面显示“句末到播放器启动”。要测耳机首音，用另一台设备同时录下提问声和靠近录音麦克风的一只耳机，量出问题结束到首个提示字的波形间隔。保留冷启动、漏答和打断记录。[Chrome USB port forwarding](https://developer.chrome.com/docs/devtools/remote-debugging/local-server)

## Android packaging · Android 封装

The browser client lives in `frontend/src/`. A future Android shell can share the interface and library logic and call a hosted session broker. Device-specific work includes microphone permissions, Bluetooth routing, background capture and migrating local notes between origins. The API key belongs on the backend.

浏览器客户端位于 `frontend/src/`。后续 Android 壳可复用界面和知识库逻辑，并对接已部署的会话服务。需要单独适配麦克风权限、蓝牙路由、后台采集和不同来源间的笔记迁移。密钥保留在后端。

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
