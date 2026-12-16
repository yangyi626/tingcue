# TingCue + Hermes 端侧验证

独立调试包 `io.tingcue.lite.hermesprobe.debug` 使用当前 TingCue 的原生界面、Web 前端、端侧人声检测与说话人特征模型。转写、回复与播报均使用 DeepSeek。默认打开聆听首页，旧桌面快捷方式也会转到首页。会后提取偏好时才按需加载内置的 Chaquopy 17.2.0、CPython 3.12.15 和 Hermes。

自测使用临时生成的发言偏好、会话和文件。Agent 测试在手机回环地址启动一个固定响应的模型端点。端点要求调用 `skill_view`，收到实际 Skill 正文才返回成功。测试另行核对新建 Agent 的模型请求是否含有之前写入偏好的随机标记。这个端点可以验证工具调用和上下文传递；真实 DeepSeek 的网络耗时、回复质量以及听觉体验需单独实测。

## 会后表达偏好 · Post-meeting preferences

在「我的 → 表达习惯」中，可开启「让 Hermes 会后提取偏好」。此功能默认关闭。归档后，应用在空闲时挑选明确提到发言习惯的语句，由原版 Hermes AIAgent 通过已配置的 DeepSeek API 提取候选偏好。手动从上一句提示提取时也会调用该服务。每次调用都可能计费。当前对话关闭工具和自主记忆写入。发言人可能是其他人，请在保存前核对候选内容。修改或停用来源会移除相应候选项，已确认的偏好可在「我的 → 表达习惯」中单独忘记。

The optional post-meeting extractor uses the bundled Hermes agent and your configured DeepSeek account. It makes a separate model request with tools and automatic memory writes disabled. The local SQLite profile contains only confirmed preferences. The live assistant reads this profile without waiting for Python or Hermes. The developer self-test requires an explicit build option. A normal launch opens TingCue directly.

自动提取只接受开启后新会议中可验证的本人发言。当前声纹匹配仅供测试，不产生本人标注。可在会议详情核对原句、标为「我」，再单独请求分析。遇到下一场正在进行时，待提取任务留在本地，空闲时再处理。发送前会核对授权、发言人和原句修订。仅当系统在发送前确认离线时，才会在空闲时再试两次，分别等待 15 秒和 60 秒。重启保留剩余次数。已发送或无法判断发送状态的任务不自动重发，可能没有候选结果。关闭后会清除排队任务和未确认项，已发出的请求无法撤回，迟到的结果会被丢弃。

可以在「我的 → 表达习惯」中展开候选的转写原句。新候选默认沿用来源会议的场景和提示语言，旧候选缺少来源信息时采用当前设置。可在确认前调整。混合转写可能包含他人的偏好，原句筛选也可能遗漏表达或误选内容。

Automatic extraction requires verified user speech in a meeting started after opt-in. Test-mode voice matches never establish ownership. Review a turn in the meeting details, select Me and explicitly request analysis. If another meeting is active, queued tasks wait locally until the app is idle. The app verifies consent, speaker and source revision immediately before sending. Only a confirmed offline state before dispatch permits two further checks, after 15 and 60 seconds. Restarting preserves this limit. Sent requests and uncertain outcomes are never automatically resubmitted. Opting out clears queued tasks and pending suggestions. Requests already sent cannot be recalled, and their late results are discarded.

Review the original transcript in Me → Speaking style. Drafts default to the source meeting’s scenario and cue language, falling back to the current settings for legacy drafts. Both are editable before confirmation. The statement may belong to another speaker.

## 交付评审实验 · Delivery review lab

普通版和默认 Hermes 包关闭此实验。仅在隔离测试设备上向下文的 `stage.py` 传入 `--delivery-lab`。实验包和默认 Hermes 包使用相同包名，安装可能覆盖现有版本。请用虚构资料和离线替身验证。

在会议记录中手动核对他人的交付计划和本人紧接着的追问。会后学习开启后，每对发言仍需预览和单独授权。实际提交会将这两句文字发往 DeepSeek，可能计费。同项目、场景和语言下，至少两场独立会议的证据才可形成经验候选。在「我的经验」核对来源后可确认、暂停或忘记。

实验包在启用会后学习、允许个人资料且本场未跳过个人化时，后台准备已确认经验。对常规助手已批准回答的显式问句，本机检查是否匹配默认适用条件的经验。命中只在诊断中标记 `deliveryShadowMatch`，不把经验卡加入模型输入或播报。没有标记也可能表示快照未就绪、来源失效或该轮未参与。此实验不启用主动提醒。

The optional `--delivery-lab` build shares the default Hermes package ID. Use an isolated device. Each pair of manually verified turns requires separate approval before online analysis, which may incur charges. Review methods supported by at least two independent meetings. The live check records only a local match flag for eligible approved questions. It does not send methods to the model, change replies or play proactive reminders.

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

APK 位于构建目录的 `android/app/build/outputs/apk/debug/app-debug.apk`。可通过卓易通安装。默认构建不会运行自测。仅供开发者在独立测试设备上验证端侧环境时，使用单独的构建目录，执行 `python3 android/hermes-probe/stage.py "$stage" --self-test-launcher` 并重新构建。该模式的结果会显示在自测页，也会写入该验证包的私有 `files/probe-report.txt`。使用常规 ADB 的测试机可用 `adb shell run-as io.tingcue.lite.hermesprobe.debug cat files/probe-report.txt` 读取。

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
