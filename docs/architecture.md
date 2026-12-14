# 运行架构与接口 · Architecture and API

[安装 / Installation](installation.md) · [配置 / Configuration](configuration.md) · [Android](../android/README.md)

## Android

安卓应用加载打包的 React 界面，通过 [MainActivity](../android/app/src/main/java/io/tingcue/lite/MainActivity.kt) 与原生代码交互。[Capture](../android/app/src/main/java/io/tingcue/lite/Capture.kt) 采集人声并分段。[Meeting](../android/app/src/main/java/io/tingcue/lite/Meeting.kt) 协调内容筛选、建议生成与播放。[Library](../android/app/src/main/java/io/tingcue/lite/Library.kt) 管理手机上的笔记、转写、偏好及录音索引。

The Android app loads a bundled React UI. Native Kotlin handles microphone capture, segmentation, local retrieval and media playback. DeepSeek provides online transcription, response generation and speech synthesis. No local FastAPI or WeKnora server is required on the phone.

## 浏览器服务 · Web services

```text
Browser → React / same-origin proxy :4173 → FastAPI :4174 → AI provider
                                                ├── WeKnora Lite :4185
                                                └── Hermes worker (optional)
```

浏览器版和手机独立版各自管理会话数据。浏览器笔记按站点来源保存，归档到 WeKnora 的笔记通过后端读取。两个客户端之间没有默认的数据同步。

Web sessions and Android sessions have separate storage. The browser uses origin-specific IndexedDB and retrieves archived notes through the backend. The clients do not synchronize directly.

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

## API 索引 · HTTP and WebSocket routes

| 接口 / Route | 用途 / Purpose |
| --- | --- |
| `GET /api/status` | 当前提供商和可用能力 / Provider capabilities |
| `POST /api/transcribe`, `/api/cue`, `/api/speak` | 逐段转写、建议、语音合成 / Turn-based speech and coaching |
| `WS /api/speech/stream` | 可选本地流式识别 / Optional local streaming recognition |
| `POST /api/session` | 可选实时会话 / Realtime session negotiation |
| `POST /api/extract`, `/api/knowledge/save`, `/api/knowledge/recall` | 提炼、归档与召回 / Extract, archive and recall |
| `GET /api/knowledge/notes` | 浏览归档 / Browse archived notes |
| `POST /api/preparation` | 会前准备 / Meeting preparation |
| `GET` / `POST /api/preferences`, `POST /api/preferences/suggest` | 读取、更新与建议偏好 / Read, update and suggest preferences |

具体可用接口取决于当前配置。参见 [路由](../backend/app/routes.py)、[数据结构](../backend/app/schemas.py) 和 [WebSocket 实现](../backend/app/speech_socket.py)。
