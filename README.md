<p align="center">
  <img src="img/logo.svg" width="120" height="120" alt="Fantastic-Android Logo" />
</p>

<h1 align="center">Fantastic-Android</h1>

<p align="center">
  <strong><a href="https://github.com/kid141252010/Fantastic">Fantastic</a> 的 Android 客户端</strong> — 在手机上搜歌、听歌、看歌词，一个无比简洁的播放器。
</p>

<p align="center">
  <a href="https://github.com/kid141252010/Fantastic-Android/releases/latest"><img src="https://img.shields.io/github/v/release/kid141252010/Fantastic-Android?style=flat-square&color=B0C1D5&labelColor=1C1C1C" alt="Latest Release" /></a>
  <img src="https://img.shields.io/badge/Android-12%2B-EFEBE0?style=flat-square&logo=android&logoColor=EFEBE0" alt="Android 12+" />
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-B0C1D5?style=flat-square&logo=kotlin&logoColor=B0C1D5&labelColor=1C1C1C" alt="Kotlin & Jetpack Compose" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-AGPL--3.0--only-EFEBE0?style=flat-square&amp;labelColor=1C1C1C" alt="AGPL-3.0-only License" /></a>
</p>

<p align="center">
  <a href="#安装">下载安装</a> ·
  <a href="#亮点">功能亮点</a> ·
  <a href="docs/usage.md">使用指南</a> ·
  <a href="docs/fonts.md">字体说明</a> ·
  <a href="CHANGELOG.md">更新日志</a>
</p>

<p align="center">
  <img src="img/player.jpg" width="45%" alt="播放器与歌词界面" />
  &nbsp;
  <img src="img/library.jpg" width="45%" alt="资料库界面" />
</p>

## 亮点

- **一个搜索，三个音源和本机资料库** — 在 QQ 音乐、Apple Music、网易云音乐中查找歌曲、专辑、艺人和歌单，同时支持搜索本机资料库中的歌曲、艺人和专辑。
- **歌词跟着唱** — 支持逐词高亮、辉光效果、翻译、音译、对唱以及背景人声。
- **播放器随手展开** — 封面、歌词与待播清单集中在一处，收起后音乐继续后台播放；重开应用自动保留播放队列与进度，等待手动继续。
- **资料库与离线听** — 收藏音乐、建立歌单与文件夹、导入导出资料库，也可将歌曲下载至本地离线播放。

## 安装

- **系统要求**：Android 12（API 31）及以上。
- **首次安装、换机或从旧版迁移**：在 [Releases](https://github.com/kid141252010/Fantastic-Android/releases/latest) 选择 **Full 完整版**。打开一次，等待准备字体完成。已有安装请直接覆盖，不要卸载。
- **日常更新**：用 **Lite 升级包** 覆盖安装。它不含字体，复用 Full 保存的资源。若提示修复，请用同一渠道、同版本或更新的 Full 覆盖安装。

## 文档与相关项目

- [使用指南](docs/usage.md) — 设置说明与日常操作指南
- [字体说明](docs/fonts.md) — Full 和 Lite 的安装、修复与打包
- [更新日志](CHANGELOG.md) — 版本迭代记录
- [Fantastic（Web / 桌面端）](https://github.com/kid141252010/Fantastic) · [在线版](https://music.1412520.xyz)

## 技术栈

- **界面与架构**：Kotlin、Jetpack Compose、Material 3、Haze 毛玻璃动效、Coil 3
- **音频与歌词**：AndroidX Media3（ExoPlayer / MediaSession）、原生 JNI（ALAC 解码）、Canvas 逐词歌词渲染

## 许可证

本项目整体以 [AGPL-3.0-only](LICENSE) 发行（SPDX: `AGPL-3.0-only`），版权人为 kid141252010。包含 Hiro 协议移植的组合程序同样受 AGPLv3 约束，修改声明及固定第三方源版本见 [Hiro/Kotone 许可说明](app/src/main/assets/licenses/hiro-notice.txt)，Hiro 完整许可文本见 [hiro-agpl-3.0-only.txt](app/src/main/assets/licenses/hiro-agpl-3.0-only.txt)。

第三方组件保留各自许可：Temari（MIT）、ALAC（Apache-2.0）、Kotone（MIT）、BudouX（Apache-2.0）等，见 `app/src/main/assets/licenses/`。这些组件的原始许可不因本项目采用 AGPLv3 而改变。内置 SF／苹方等字体仍受 Apple 字体使用条件约束，项目许可不向第三方字体授予分发许可。

历史版本曾以 Apache-2.0 发布原有代码；自本次变更起，仓库整体许可为 AGPL-3.0-only，Git 历史中的旧许可文本仍保留供追溯。安装包对应源码随同任务分支提供。
