# TingCue + Hermes 端侧验证

独立调试包 `io.tingcue.lite.hermesprobe.debug` 使用当前 TingCue 的原生界面、Web 前端、端侧人声检测与说话人特征模型。转写、回复与播报均使用 DeepSeek。启动页从同一 APK 加载 Chaquopy 17.2.0 和 CPython 3.12.15，在应用私有目录执行 Hermes 子模块的原版 Python 代码。可点击“打开 TingCue”进入应用。

自测使用临时生成的发言偏好、会话和文件。Agent 测试在手机回环地址启动一个固定响应的模型端点。端点要求调用 `skill_view`，收到实际 Skill 正文才返回成功。测试另行核对新建 Agent 的模型请求是否含有之前写入偏好的随机标记。这个端点可以验证工具调用和上下文传递；真实 DeepSeek 的网络耗时、回复质量以及听觉体验需单独实测。

## 会后表达偏好 · Post-meeting preferences

在 TingCue 设置中，可开启「让 Hermes 会后提取偏好」。此功能默认关闭。归档后，应用在空闲时挑选明确提到发言习惯的语句，由原版 Hermes AIAgent 通过已配置的 DeepSeek API 提取候选偏好。手动从上一句提示提取时也会调用该服务。每次调用都可能计费。当前对话关闭工具和自主记忆写入。发言人可能是其他人，请在保存前核对候选内容。修改或停用来源会移除相应候选项，已确认的偏好可在设置中单独忘记。

The optional post-meeting extractor uses the bundled Hermes agent and your configured DeepSeek account. It makes a separate model request with tools and automatic memory writes disabled. The local SQLite profile contains only confirmed preferences. The live assistant reads this profile without waiting for Python or Hermes. The launch screen’s synthetic self-test is separate.

仅对开启后新开始的会议自动提取。会后原句从通过筛选的现场转写中选择，不读助手提示。遇到下一场正在进行时，待提取任务留在本地，空闲时再处理。每条任务在请求前标记为已领取，网络出错或应用中途退出不会自动重复提交，可能没有候选结果。关闭后会清除排队任务和未确认项，已发出的请求无法撤回，迟到的结果会被丢弃。

可以在设置中展开候选的转写原句。新候选默认沿用来源会议的场景和提示语言，旧候选缺少来源信息时采用当前设置。可在确认前调整。混合转写可能包含他人的偏好，原句筛选也可能遗漏表达或误选内容。

Only meetings started after opt-in qualify. The app selects an explicit statement from accepted room speech. If another meeting is active, queued tasks wait locally until the app is idle. Each task is claimed before the request. An interrupted request or crash can leave no suggestion and will not trigger an automatic resubmission. Opting out clears queued tasks and pending suggestions. Requests already sent cannot be recalled, and their late results are discarded.

Review the original transcript in Settings. Drafts default to the source meeting’s scenario and cue language, falling back to the current settings for legacy drafts. Both are editable before confirmation. The statement may belong to another speaker.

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

## 会后偏好离线测试

在已准备好原生依赖的验证包构建目录中，编译并安装主包和测试包，指定测试用模拟器。以下示例假定已按上文设置 stage 和 ANDROID_SERIAL。

```bash
(cd "$stage/android" && gradle :app:assembleDebug :app:assembleDebugAndroidTest)
adb -s "$ANDROID_SERIAL" install -r "$stage/android/app/build/outputs/apk/debug/app-debug.apk"
adb -s "$ANDROID_SERIAL" install -r "$stage/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class io.tingcue.lite.HermesOfflineTest io.tingcue.lite.hermesprobe.debug.test/androidx.test.runner.AndroidJUnitRunner
```

测试用独立临时数据库和合成样例运行原版 AIAgent，测试包在 HTTP 层提供固定响应，无需配置密钥。覆盖中英文偏好确认、异常清理、无可用偏好、下一场恢复和临时目录隔离。只在同一进程复用运行文件，每次创建独立的 Agent 和临时目录。提取期间会暂时关闭嵌入式 Python 的标准日志，退出后恢复。耗时仅供核对本地处理开销。
