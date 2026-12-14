# TingCue + Hermes 端侧验证

独立调试包 `io.tingcue.lite.hermesprobe.debug` 使用当前 TingCue 的原生界面、Web 前端、端侧人声检测与说话人特征模型。转写、回复与播报均使用 DeepSeek。启动页从同一 APK 加载 Chaquopy 17.2.0 和 CPython 3.12.15，在应用私有目录执行 Hermes 子模块的原版 Python 代码。可点击“打开 TingCue”进入应用。

自测使用临时生成的发言偏好、会话和文件。Agent 测试在手机回环地址启动一个固定响应的模型端点。端点要求调用 `skill_view`，收到实际 Skill 正文才返回成功。测试另行核对新建 Agent 的模型请求是否含有之前写入偏好的随机标记。这个端点可以验证工具调用和上下文传递；真实 DeepSeek 的网络耗时、回复质量以及听觉体验需单独实测。

## 在开发机重建

本次构建环境为 Apple Silicon、JDK 17、Gradle 8.11.1、Android SDK 35、NDK 27.3.13750724 和带 `aarch64-linux-android` target 的 Rust。先按 TingCue Android 工程准备前端 dist、语音资产和 AAR，按 `backend/integrations/hermes/setup.sh` 以 CPython 3.12 初始化上游子模块和 Python 依赖。

从 TingCue 仓库根目录执行。示例中的构建目录和 SDK 路径可按本机调整。首次 assembleDebug 会将 Chaquopy 的目标 Python 头文件压缩包下载到 Gradle 缓存。

```bash
export HERMES_CROSS_DIR="$HOME/.cache/tingcue-android/hermes-cross"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.3.13750724"
export PYO3_PYTHON="$PWD/backend/.runtime/hermes/venv/bin/python"
stage="$HOME/.cache/tingcue-android/hermes-probe"
python3 android/hermes-probe/stage.py "$stage"
(cd "$stage/android" && gradle :app:assembleDebug)
target_zip=$(find "$HOME/.gradle/caches/modules-2/files-2.1/com.chaquo.python/target/3.12.15-0" -name '*-arm64-v8a.zip' -print -quit)
"$PYO3_PYTHON" android/hermes-probe/fetch-native.py "$HERMES_CROSS_DIR"
unzip -oq "$target_zip" -d "$HERMES_CROSS_DIR/target-python"
for package in pydantic_core jiter psutil cffi cryptography; do
    bash android/hermes-probe/build-native.sh "$package" || exit 1
done
export TINGCUE_HERMES_NATIVE="$HERMES_CROSS_DIR/android-deps"
python3 android/hermes-probe/stage.py "$stage"
(cd "$stage/android" && gradle :app:assembleDebug)
```

APK 位于构建目录的 `android/app/build/outputs/apk/debug/app-debug.apk`。可通过卓易通安装。结果会显示在启动页，也会写入该验证包的私有 `files/probe-report.txt`。使用常规 ADB 的测试机可用 `adb shell run-as io.tingcue.lite.hermesprobe.debug cat files/probe-report.txt` 读取。

## 验证范围

上游版本固定为 `f97608f178d1ffeca59860195ab7da295f7c8e5f`（v2026.9.24）。验证包携带运行模块、插件、内置 Skill 源文件、Python 依赖和已构建的 arm64 扩展。各项工具仍取决于 Android 沙箱、系统命令和第三方服务。自测只在独立应用配置内运行。TingCue 会中处理逻辑沿用现有实现。

## Mate 70 卓易通实测

2026-12-11，独立验证包 13 项自测通过。设备界面返回的逐项结果保存在同目录的 `mate70-results.txt`。通过项包括用户偏好持久化、会话 SQLite 重开读取、消息检索、Skill 列表和正文、私有文件读取、Agent 调用 Skill 后完成回复，以及新 Agent 自动带入已存偏好。此轮使用手机回环模型端点。尚待验证真实 DeepSeek 会中链路与耳机首音延迟，以及桌面工具、网关和后台任务的适配范围。

本次 APK 为 536,387,879 字节，SHA-256 为 `caffd65985e7ec44cf011843c8894e69883f873eb184e25c88115f99d7718fce`。APK 内各语音模型资产的压缩大小合计约 386 MiB，其中流式 Paraformer 占 226.2 MiB。Hermes 源码和依赖归档占 35.5 MiB，Python 运行时另计。
