# 安装与启动 · Installation

[Android 独立应用 / Standalone Android](../android/README.md) · [配置参考 / Configuration](configuration.md) · [架构和接口 / Architecture and API](architecture.md)

以下步骤用于浏览器版。请从仓库根目录运行，三个服务分别使用独立终端。首次使用先安装知识库，待服务就绪后再执行连接脚本。

These instructions are for the web client. Use separate terminals and start from the repository root. Install the knowledge service before its first launch. Wait for it to start before running the configuration script.

## Services · 三个服务

| Directory / 目录 | Responsibility / 职责 | Local address / 本地端口 |
| --- | --- | --- |
| `frontend/` | Browser UI, audio capture and playback, local transcripts, same-origin API proxy · 浏览器界面、收音、播放、本地转写、API 转发 | http://127.0.0.1:4173 |
| `backend/` | DeepSeek voice and coaching, note extraction and WeKnora integration · 语音、回复、笔记提炼及知识库接入 | http://127.0.0.1:4174/api/status |
| `knowledge/` | Local WeKnora Lite service and SQLite storage · 本地知识服务和 SQLite 数据 | http://127.0.0.1:4185/health |

## 首次运行 · First run

Prepare Python 3.12+, Node.js 24, pnpm 11, Git, Go 1.26+ and a C compiler. Set your own `DEEPSEEK_API_KEY` in `backend/.env` using a local editor. Preserve any existing entries. See [provider configuration](configuration.md).

使用本地编辑器在 `backend/.env` 中填写自己的 DeepSeek 密钥，保留已有的其他配置。请勿在前端或仓库中存储密钥。

### 1. WeKnora Lite

```sh
# 首次安装 / First installation
sh knowledge/setup.sh
sh knowledge/start.sh
```

### 2. FastAPI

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

### 3. React

```sh
# Frontend / 前端
cd frontend
pnpm install --frozen-lockfile
pnpm build
pnpm start
```

Open http://127.0.0.1:4173 on the same computer. Phone microphone access needs HTTPS or a USB-forwarded localhost. All three services listen on loopback for personal development.

在本机打开 http://127.0.0.1:4173 。手机通过 HTTPS 或 USB 转发的 localhost 访问麦克风。三个服务默认只监听本机。

## 再次启动 · Restart

已有环境可跳过安装、建库与连接步骤。启动 `knowledge/start.sh`、上面的 Uvicorn 命令以及前端的 `pnpm start` 即可。前端源码变化后先运行 `pnpm build`。

For an existing installation, restart the three services without repeating installation or provisioning. Rebuild the frontend after changing its source. Check [backend status](http://127.0.0.1:4174/api/status) and [knowledge service health](http://127.0.0.1:4185/health).

## 手机浏览器访问 · Android Chrome over USB

1. Start the services on the Mac. Connect the Android phone using a data cable, enable Developer options and USB debugging, unlock the phone, and accept the computer authorization.
2. In **desktop Chrome**, open `chrome://inspect/#devices`, enable **Discover USB devices**, open **Port forwarding**, and enable a rule from device port `4173` to `localhost:4173`. With Android Platform Tools installed, `adb reverse tcp:4173 tcp:4173` is an alternative.
3. Connect the earbuds **to the phone** and open `http://localhost:4173` in Android Chrome. Grant microphone access. Keep the page in the foreground.

在电脑 Chrome 的 USB 设备设置中，将手机端口 4173 转发到电脑的 localhost:4173。手机 Chrome 打开 `http://localhost:4173`，允许使用麦克风并保持页面在前台。详见 [Chrome 端口转发](https://developer.chrome.com/docs/devtools/remote-debugging/local-server)。
