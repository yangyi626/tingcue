# 参与 TingCue · Contributing

欢迎提交修复、测试、文档和体验改进。请在一个 PR 内聚焦一项改动，说明场景、修改原因、验证方法和已知限制。安全问题请走[安全报告流程](SECURITY.md)。

## 贡献授权 · Contribution terms

除另有明确约定外，提交用于合入 TingCue 的原创贡献，表示你有权按 [AGPL-3.0-only](LICENSE) 提供该贡献。你保留自己的版权。这里没有版权转让、额外商业再许可授权或单独的 CLA。引入第三方代码、素材、模型或依赖时，请注明来源、版本、修改及适用许可，更新[第三方清单](THIRD_PARTY_NOTICES.md)并保留上游声明。

By intentionally submitting original work for inclusion in TingCue, you confirm that you have the right to contribute it under [AGPL-3.0-only](LICENSE), unless expressly agreed otherwise. You retain your copyright. These terms do not assign copyright, grant additional proprietary relicensing rights or require a separate CLA. Document the provenance, version, changes and license of third-party material and retain upstream notices.

## 提交前 · Before opening a pull request

1. 从当前主分支创建工作分支。改动已有文件时保留版权和许可信息，在修改版中明确记录改动及日期。为新增原创源文件使用适合该语言的注释写入 `SPDX-License-Identifier: AGPL-3.0-only`。
2. 按 [README](README.md) 准备环境，运行对应模块的检查。前端在 `frontend/` 下运行 `pnpm lint`、`pnpm build`、`pnpm test:e2e`。后端在 `backend/` 下运行 `.venv/bin/python -m unittest discover -s tests`。移动端参照 [Android 指南](android/README.md)，注明模拟器与真机分别验证了什么。
3. 只使用合成或获准公开的样例。运行 `git diff --cached --check`，检查暂存文件。排除密钥、签名文件、私人录音、会话导出、模型缓存与 APK。在线测试可能产生费用。

Keep each pull request focused. Explain the scenario, changes, tests and limitations. Preserve notices, identify modifications and dates, and use the SPDX identifier above for new original source files. Run checks for the affected modules and distinguish emulator results from device tests. Use synthetic or explicitly cleared examples. Exclude credentials, personal data, caches and binaries. Report vulnerabilities through [SECURITY.md](SECURITY.md).

## 分发构建 · Distribution builds

前端和 APK 共用设置页的许可与源码入口。构建前可通过 `VITE_TINGCUE_SOURCE_URL` 指定与实际分发版本对应的公开源码地址，例如含完整提交号的仓库链接。该值会公开，勿填入令牌、私人地址或签名链接。开发构建默认显示上游仓库。对外分发时请核对源码、脚本及下载页是否匹配实际版本，详见 [商业使用说明](COMMERCIAL.md)。

Set the public `VITE_TINGCUE_SOURCE_URL` before building the frontend for a distribution. Both the web UI and APK use this value. Point it at the corresponding source for the exact build, including modifications. Never include credentials. Verify the source offer at the distribution point as well.
