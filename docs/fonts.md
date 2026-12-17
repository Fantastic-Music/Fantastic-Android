# 字体与本地打包

本文面向本机构建与字体维护；日常设置见[使用指南](usage.md#字体字重)。

## 本机 Apple Music 发行包

登录、授权和 sample 解密由隔离进程内的 Kotlin Hiro 实现提供，不再需要私有认证运行库、客户端 JSON 或随包证书。Debug 和 Release 均要求显式传入 `-PprivateAppleMemoryJniDir`；该目录只能包含纯共享缓冲运输库 `libfantastic_apple_memory.so`，必须至少有 `arm64-v8a`。缺少运输层时构建停止，不退回 Binder 大数组或明文临时文件。

Use the project-pinned Android NDK 28.2.13676358 to build this library from source; Gradle and CI use the same NDK version.

Run from the active isolated task worktree. Choose a unique `TASK_ID`; the input directory below is a sibling under the main repository's `.work/`, not a nested `.work/` inside the worktree. Place the exact hash-verified TTC there before building.

```sh
TASK_ID='unique-task-id'
PACKAGE_INPUTS="$(dirname "$PWD")/${TASK_ID}-package-inputs"
PRIVATE_MEMORY_JNI_DIR="$PACKAGE_INPUTS/apple-memory-jni"
PINGFANG_TTC="$PACKAGE_INPUTS/pingfang_ui_vf.ttc"
ANDROID_HOME="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/28.2.13676358}"
python tools/build_apple_memory.py --ndk "$ANDROID_NDK_HOME" --output "$PRIVATE_MEMORY_JNI_DIR"
gradle :app:assembleFullRelease :app:assembleLiteRelease \
  -PprivateAppleMemoryJniDir="$PRIVATE_MEMORY_JNI_DIR" \
  -PpingFangFile="$PINGFANG_TTC"
python tools/check_font_packages.py app/build/outputs/apk/full/release/app-full-release-unsigned.apk app/build/outputs/apk/lite/release/app-lite-release-unsigned.apk
```

`PINGFANG_TTC` 指向下文指定的原始 TTC。仅构建 Lite 时只需 `:app:assembleLiteRelease` 和运输库。Debug 对应 `:app:assembleFullDebug`、`:app:assembleLiteDebug`。每个渠道的两包使用相同的应用 ID、证书、版本名和版本号，不加 `.lite` 后缀。交付前对签名后的两包再运行同一检查，核对每个 ABI 的运输库。Hiro/Kotone 的固定源版本和许可见 `app/src/main/assets/licenses/hiro-source.json`。

## 项目字体打包

Full 包含 `app/src/full/assets/am-fonts/` 下 24 个既有字体，以及构建时提供的苹方。构建会核对 `app/src/main/assets/am-fonts/manifest.json` 中的文件名、字节数和 SHA-256。不要把本机苹方文件提交到 Git。Lite 只包含清单和许可说明，不含字体二进制。`tools/check_font_packages.py` 检查整个 APK，包括依赖库合并的资源。

按 [Apple 的 CJK 字体建议](https://support.apple.com/zh-cn/guide/pages/tanfbd4156e/mac)，界面和歌词共用 SF Pro 与 CJK 回退链：简体中文用苹方-简、台湾繁体用苹方-繁、香港和澳门用苹方-港，日文用无衬线 Hiragino Sans，韩文用 Apple SD Gothic Neo。应用语言决定汉字字形与回退顺序；苹方 UI 使用自身的 `wght`（100–900）和固定 `wdth=100`，不传 SF 的 `opsz`。请求字重优先，并补齐真实 400/700 实例供常规/粗体 run 选择；日文和韩文保留完整静态字重家族。

苹方固定为 [ACT-02/PingFangUI-VF 21.4d1e1](https://github.com/ACT-02/PingFangUI-VF/releases/tag/21.4d1e1)原始附件 `PingFangUI.tahoe.26.4.1.wght.wdth.ttc`，70,100,384 bytes（66.85 MiB），SHA-256 为 `d1705d6a5e8e4c5981ec39ffd12effb7854c8bd4c20b5dba7e2db922f558e7c7`。手机保留原始集合，使用 SC0／TC1／HK2，澳门使用 HK；MO3／JA4 不启用，不在手机上裁剪或重建集合。原先移除 MO 的本地文件不是同一身份，不能作为同版原始文件导入。来源说明沿用[固定版本 README](https://raw.githubusercontent.com/ACT-02/PingFangUI-VF/8a901f9d8820bf8752fa20ca9903a33c9f225bbc/README.md)；项目 AGPL-3.0-only 不替代字体使用条件。SF 的公开下载也不等于开源或新增分发授权。

打包前请确认分发授权，见 `app/src/main/assets/licenses/bundled-fonts.txt`。公开下载不等于取得再分发权。

## 安装与升级

首次安装、旧版迁移、换机或清除应用数据后，请先打开 Full 并等到主页出现。全套字体另占约 158 MiB 应用私有空间。升级到 Lite 后不再保留 APK 中的额外副本。清理缓存不影响私有字体。资源不兼容或损坏时，用同渠道、同版或更新的 Full 覆盖安装，不要卸载有数据的应用。

字体按 SHA-256 存入 `noBackupFilesDir/fonts/objects/`，不参与 Android 自动备份。旧版已下载的同一份苹方通过校验后直接复用。Full 只补齐缺失或损坏的文件；完成字体加载校验后才原子提交 `index.json`。Lite 需要兼容的已提交索引和全部文件，不会联网补齐。

清单 `version` 表示字体资源版本，与应用版本无关。字体或 TTC 字形索引变动时同步更新清单、资源版本和发行说明，提示用户用 Full 升级。普通应用更新保持字体版本不变。

## 字重映射与布局

正文、标题和歌词的自定义字重范围为 100–900，按整数保存；拖动时只更新设置页数值，松手后才保存并应用字体，避免沿途每个字重都重建字体与布局。未设置或恢复默认时沿用各处既有样式，不改变字号、行高或字宽轴。操作入口见[使用指南](usage.md#字体字重)。

- 正文：正文/标签、列表文字、说明和播放器艺人等；标题：页面/分区/卡片标题及播放器曲名。显式加粗或中黑的标题也服从标题设置，不被固定的 `FontWeight` 覆盖。
- 歌词：主词、伴唱、译文和音译共用该值；修改时重建文本布局，但不重新加载歌词、不重置播放时钟。创作者署名与来源说明保留原有常规/粗体区分。
- 默认仍使用原有 `500→510`、`600→590`、`900→1000` 映射；自定义值按原值请求 SF 和苹方 VF，不再套用该映射。苹方的地区与字重缓存继续共享同一只读 TTC 映射；日文、韩文和系统字体按实际可用字重匹配，旧系统不保证连续字重显示。字体自然字宽或轮廓变化可能影响折行，不用改字号或压扁文字掩盖。
