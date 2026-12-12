# Repository Guidelines

## 第一要点（强制）：以既定设计规格为准

- 界面、交互、歌词、动画、排版和时序以产品既定设计规格及已确认的项目行为为准，不以个人偏好替代。
- 需求描述不等于精确参数。修改前核对相关设计文档与现有实现；描述与规格冲突时指出差异，再按确认后的规格执行。
- 参数缺少依据时保留现状并说明缺失项，不猜测数值，不将经验值冒充已确认规格。
- 不得提交第三方应用的分析或拆包资料、内部类名／方法名／资源名、样本哈希及抓包证据；参数只写数值与行为，不写内部出处。

## 工作区隔离（强制）

- 所有涉及文件修改的任务（功能、修复、文档、维护）都必须先新建任务分支和独立 Git 工作树，再开始修改。一任务一分支一工作树，不得在根工作区开展开发；仅在根目录执行 `git switch -c` 不算工作区隔离。
- 任务工作树统一放在主仓库根目录的 `.work/<任务名>/` 下，通过 `git worktree add -b <类型>/<主题> <工作区路径> <基准提交>` 创建。这里的 `.work/` 始终指主仓库根目录下的目录，不得随当前目录嵌套创建另一层 `.work/`，也不得将新任务工作树建到仓库外。
- 开工前先核对现有工作树、分支和已暂存／未暂存／未跟踪改动，明确任务基准。用户未指定基准时，从更新后的 `origin/main` 创建；不得直接沿用根工作区当前分支或其他任务分支作为基准。开始编辑前报告任务工作树路径、任务分支及基准提交。
- 根工作区必须保留现状：禁止在其中修改、暂存或提交任务文件、编译或构建；禁止为开展任务而切换其分支、合并、变基、重置或清理。读取仓库状态、更新远端引用和在 `.work/` 内创建隔离工作树不属于修改根工作区文件。
- 文件编辑、静态检查、必要编译／构建、提交等任务操作必须明确指向本任务工作树；不得因工具默认工作目录仍在根目录而误写根工作区。构建输出使用本任务的独立目录，不得覆盖其他任务或 Debug 工作树的输出。
- 禁止复用、切换或改写其他任务的工作树及分支。同一任务续作时，只可复用已确认归属本任务的工作树和分支；发现目录或分支不符时，先停止写入并切换到正确的任务工作树，不得继续在错误位置修改。
- 根工作区及其他工作树已有的已暂存、未暂存、未跟踪文件均须保留；不得为腾出工作区而自动 stash、reset、clean、删除或搬移其他任务／用户的改动。目录或分支重名时使用新的唯一名称，不得强占或删除原目录／分支。
- 获批后的 `main` 集成与 Release 构建也必须在 `.work/` 内对应的独立集成工作树执行；本地 Debug 集成与构建仍固定使用 `.work/debug-local` 的实际 `fix/debug-side-by-side` 分支。这些集成工作树不得作为新任务的开发目录。
- 工作区隔离不改变合入授权：完成后只提交并推送本任务分支；未经用户明确批准，不得合入 `main` 或同步 Debug。用户明确只要求 Debug 交付时，仍按下文的 Debug 单独交付规则执行。

### 任务工作树自动回收（强制）

- 任务已按授权完成合入或交付、且确定不再需要本地工作树时，代理须在收尾时主动回收本任务创建的临时工作树，无需另行确认。待合入、待构建或交付、仍可能续作、用户要求保留、或归属不明的工作树不回收；不得借此遍历清理其他任务或历史工作树。
- 回收前用 `git worktree list --porcelain` 核对路径、分支和锁定状态；仅处理主仓库 `.work/` 下归属明确的临时工作树。确认没有进程或其他任务使用，没有嵌套工作树，并核实任务提交已合入获授权的目标分支或已推送到对应远端分支；若还要删除本地任务分支，必须先将该分支推送到对应远端并核实推送成功，未获授权不得删除远端分支。交付物及仍需保留的文件必须已存放到工作树之外。根工作区、检出 `main` 的工作树、`.work/debug-local` 和其他共享工作树一律不自动移除。
- 用 `git -C <工作树路径> status --porcelain --untracked-files=all --ignored` 检查暂存、未暂存、未跟踪及忽略文件。若发现未提交改动、不明文件或唯一副本，保留工作树并说明原因；仅可先清理确认属于本任务、可重建且无人依赖的临时产物。然后从工作树外执行不带 `--force` 的 `git worktree remove <工作树路径>`，再核对工作树已注销。移除失败则保留并报告，不强制删除；删除本地分支前必须完成上述推送核对，默认不删除任何分支。

## Project Overview

Fantastic Android is a Kotlin and Jetpack Compose client for a user-configured Fantastic server. It supports Apple Music, QQ Music, and NetEase Cloud Music, with library, discovery, and radio screens. Home provides the settings entry point. [Features and setup](README.md), [Usage guide](docs/usage.md)

## Architecture & Data Flow

- `FantasticApp` is the process-wide manual dependency container. It creates shared `Prefs` and `FantasticApi` instances and lazily provides API clients, `PlayerConnection`, and `LyricsController`; reuse them instead of adding a DI framework.
- `MainActivity` hosts `FantasticTheme` and `AppShell`. Compose state and overlays drive navigation. `SearchScreen` debounces queries and uses the source catalog clients to populate results.
- `PlayerConnection` routes source-tagged queue items to the service-owned `FantasticSessionPlayer`. QQ Music, NetEase Cloud Music, and local audio use Media3. Online Apple songs and full-track export use in-process FairPlay/Widevine decryption with Media3 or ALAC AudioTrack; session state remains exposed through `PlayerConnection`.
- `MusicLibrary` serializes mutations on an IO coroutine scope and stores versioned local-library and account-scoped online-library JSON documents in Room/SQLite; legacy `AtomicFile` sources remain intact after import. Both expose immutable state through `StateFlow`.
- `LyricParser` parses Apple TTML and provider lyrics in native Kotlin on `Dispatchers.Default`. `NativeLyricsView` and `LyricInkView` render the playback surface. Apple online playback and full-track export use in-process FairPlay/Widevine decryption with Media3 or ALAC AudioTrack; media-page WebViews remain.

## Key Directories

Paths below are relative to `app/src/main/java/io/github/kid141252010/fantastic/` unless stated otherwise:

- `data/` owns preferences, source catalog clients, DTOs, and `Track` conversion.
- `playback/`: service-owned player, Media3 session, and UI-facing connection/state.
- `lyrics/`: lyric loading/parsing lifecycle, synchronization, RecyclerView layout, Canvas renderer, and motion curves.
- `ui/`: Compose shell, search, player, settings, and theme.
- `app/src/main/assets/lyrics/README.md` documents the lyric parser and playback surface.

## Development Commands

There is no Gradle wrapper. Use Gradle 9.6.0, JDK 25, and Android SDK 37 from the repository root:

```sh
gradle :app:assembleDebug
```

The debug APK is `app/build/outputs/apk/debug/app-debug.apk`. Set `sdk.dir` in ignored `local.properties` or configure the Android SDK through the environment; do not commit machine-specific paths.

### Local release APKs

Build the unsigned release APK with `gradle :app:assembleRelease`. Align `app/build/outputs/apk/release/app-release-unsigned.apk` with `zipalign`, then sign it with `apksigner` and the existing release key. The signing certificate must match the previous release for an in-place update.

For local SF/other language assets and runtime PingFang downloads, see [Fonts and local packaging](docs/fonts.md). Keep local font assets and private catalog-signing keys out of Git; public CI retains system-font fallback and may download PingFang only at runtime with user confirmation.

## 提交与 APK 交付

- 开始新任务前，按类型新建分支。新功能用 `feat/<主题>`，缺陷修复用 `fix/<主题>`，文档用 `docs/<主题>`，日常维护用 `chore/<主题>`。
- 任务完成后，逐块核对并只提交本次改动，保留其他已暂存和未暂存的改动。主动将任务分支推送到 `origin`，无需等待用户提醒或另行确认。
- 推送成功后，询问用户是否合入。用户明确批准后，同一个任务改动先合入发行主线 `main`，再将 `main` 同步到本地调试主线 `fix/debug-side-by-side`。已明确批准时不重复询问。
- `main` 与 `origin/main` 保持同步，保留正式应用 ID `io.github.kid141252010.fantastic` 和发行签名。`fix/debug-side-by-side` 不推远端、不反向合入 `main`；保留 Debug 的 `.debug` 应用 ID 后缀和现有调试签名，以便与正式版并存。两条线的功能源码保持一致，合入后核对差异只涉及 Debug 安装身份。
- 用户明确只要求交付 Debug 包供其自行验收时，可先将指定任务提交合入本地 `fix/debug-side-by-side`；不得因打 Debug 包而将该功能合入 `main`。必须从 `.work/debug-local` 的实际 Debug 分支构建，不在任务分支临时注入 `.debug` 后缀。
- 双线交付使用上文固定的工具链和独立构建目录：从 `main` 构建并用既有发行密钥签署 Release APK，从本地 Debug 分支执行 `:app:compileDebugKotlin --offline --rerun-tasks --console=plain` 与 `:app:assembleDebug --offline --console=plain`。两边本机交付均显式传 `-PincludeLocalAmFonts=true`，缺少 SF／日文／韩文必需字体则停止交付；苹方仅运行时下载，必须从 APK 排除。其余本地字体打包方式不变；不提交私有字体、目录签名私钥和发行签名材料，公开 CI 继续使用系统字体回退。
- 每次将任务更新合入 `main`，必须在同一次合入中更新 `app/build.gradle.kts` 的 `versionName` 和本地基准 `versionCode`，无需用户另行提醒。依据合入前 `main` 的版本及本次全部改动判断升级级别，不按提交数量重复升级。
- 小版本（patch，`X.Y.Z → X.Y.(Z+1)`）：缺陷修复、小范围界面或交互调整、常规性能优化、依赖维护及文档更新，且不增加显著新能力。中版本（minor，`X.Y.Z → X.(Y+1).0`）：新增功能或显著扩展现有能力；混合改动取较高级别。不要因普通合入自动升级主版本（major）。
- 本地基准 `versionCode` 每次升级必须递增，并高于合入前 `main` 的基准及上次交付的本地正式版/Debug APK；保留 `GITHUB_RUN_NUMBER` 的 CI 构建号规则，但不得低于源码基准。版本直接固化在源码，不使用临时 init 脚本覆盖。
- 将该 `main` 同步到本地 `fix/debug-side-by-side` 时使用相同的版本，不为同步、重建或重新签名再次升级；保留两线各自的应用 ID 和签名。打包后用 `aapt2 dump badging` 核对最终 `versionName`/`versionCode`，交付时说明本次采用 patch 或 minor 的依据。
- 交付前核对两种应用 ID、APK 签名、其余本地字体资产、苹方未入包、可信苹方目录及 SHA-256，分别给出 Release 和 Debug 路径。这些仅是交付完整性检查，不代表用户已验收；用户验收不作为助手提交、推送、合入或交付的前置条件。
- 合入 `main` 后，将最终签名的 Release APK 和配套 Debug APK 放到主仓库根目录以 `versionName` 命名的文件夹下（如 `2.1.5/`），文件分别命名为 `fantastic-2.1.5.apk`、`fantastic-2.1.5-debug.apk`；该目录仅存放交付产物，编译与核验仍在 `.work/` 中进行，不覆盖旧版本。

## Code Conventions & Common Patterns

- Follow Kotlin official style (`kotlin.code.style=official`): four-space indentation, `PascalCase` types/composables, and `camelCase` functions/properties. User-visible strings and existing comments are predominantly Chinese.
- Keep screen-local Compose state in `remember`/`rememberSaveable`; collect shared flows with `collectAsStateWithLifecycle`. Keep playback ownership in the service.
- Use `LaunchedEffect` for keyed UI work and cancellable jobs for lyric loads. Rethrow `CancellationException` before handling other failures; run blocking HTTP work on `Dispatchers.IO`.
- Close OkHttp responses with `use`; report HTTP and empty-body errors explicitly. DTOs use kotlinx.serialization and tolerate unknown response keys. Preserve existing error/status state and `FantasticLyrics` diagnostics instead of silently returning empty content.
- Reuse `ui/Design.kt` dimensions, motion, and composition locals. Lyrics intentionally extend beyond player horizontal padding to avoid clipping scaled text.
- Keep lyric-provider parsing in native Kotlin and preserve the `LyricSong` cache contract. Candidate `source: "amll"` identifies provenance.

## Important Files

- `app/src/main/AndroidManifest.xml`: application, launcher activity, playback service, permissions, and cleartext-server support.
- `FantasticApp.kt`, `MainActivity.kt`, `ui/AppShell.kt`: dependency container and app entry points.
- `data/Prefs.kt`, `data/FantasticApi.kt`, `data/AppleCatalogApi.kt`: settings and server/API access.
- `playback/PlaybackService.kt`, `playback/PlayerConnection.kt`, `playback/FantasticSessionPlayer.kt`, `playback/ApplePlaybackEngine.kt`: Media3 session ownership and source-specific playback adapters.
- `lyrics/LyricsController.kt`, `lyrics/LyricParser.kt`: lyric loading, caching, and the native parser entry point.
- `lyrics/NativeLyricsView.kt`, `lyrics/LyricInkView.kt`, `lyrics/LyricMotion.kt`: native lyric list, Canvas rendering, and animation curves.
- Root `LICENSE` is AGPL-3.0-only and `app/build.gradle.kts` copies it into the APK assets during `preBuild`.
- `app/build.gradle.kts`, root `build.gradle.kts`, `settings.gradle.kts`, and `gradle.properties`: Android and Kotlin build configuration.
- `.github/workflows/android.yml`: CI APK build and nightly publication.
- The [lyrics renderer guide](app/src/main/assets/lyrics/README.md) describes the parser contract, timing and layout.
- `data/MusicLibrary.kt`, `ui/library/MusicLibraryScreen.kt`: local catalog library state and UI.
- `ui/player/AppleMediaScreen.kt` and `ui/browse/AppleDiscoveryScreen.kt` handle media pages and discovery. [Player behavior and device acceptance](docs/player-behavior.md)

## Runtime/Tooling Preferences

- CI and local development use Temurin JDK 25 and Gradle 9.6.0. Kotlin is 2.4.21, AGP is 9.4.1, compile/target SDK is 37, minimum SDK is 31, and Java/Kotlin output targets 25.
- Android builds and runtime require only the Android and Gradle toolchain.
- Keep downloaded tools, temporary build setup, and diagnostic artifacts under ignored `.work/`. `app/debug.keystore` is a public debug key, not a production signing secret. `GITHUB_RUN_NUMBER` sets version code and `GITHUB_SHA` supplies the diagnostic build identity.

## Testing & QA（验收仅由用户负责，强制）

- 除非用户明确要求，不新增、修改或运行自动化测试／断言，不引入测试依赖或覆盖率门槛。
- CI builds the debug APK and publishes a nightly release from `main`; it has no device-install job.
- 本项目所有功能与运行验收仅由用户执行。助手不做模拟器、AVD、实机、UI、手势、歌词同步、音频播放、音质、前后台切换、seek、缓存／下载或服务器／账号联调验收。
- 助手不得为验收探测或等待设备、启动模拟器、运行 ADB、安装或启动应用、截图或录屏、操作账号或服务器、创建测试下载，也不得改用模拟验收替代实机验收。
- 助手只执行与改动直接相关的源码静态检查、必要编译／构建，以及签名、应用 ID、版本、字体／资产、JNI／APK 对齐和哈希等包体完整性检查；如实报告这些检查结果，不将其称为功能验收通过。
- 不将缺少设备、账号、曲目或用户尚未验收记为助手的阻塞或待办，不以此延迟已获授权的提交、推送、合入和 APK 交付，也不得宣称用户已经验收。
- 用户可在设置 → 歌词诊断中手动复制歌词状态和构建信息供分析；`FantasticLyrics` 日志记录歌词请求、解析、时序和回退。
