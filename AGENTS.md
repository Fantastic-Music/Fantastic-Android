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
- 根工作区在日常状态及每项任务收尾时必须检出 `main`，并在已同步远端后与 `origin/main` 对齐。根工作区不得用于任务文件编辑、暂存、提交、编译、构建或测试；任务开发与验证仍必须在隔离工作树进行。
- 仅限用户明确批准的 `main` 合入期间，若合入操作确需根工作区，可暂时切换至获批的集成分支；合入或中止后必须立即切回 `main`，并核对 `git branch --show-current` 输出为 `main`。常规流程仍优先使用 `.work/<集成任务>`，不得把此例外用于开发或构建。
- 切换根工作区前核对已跟踪修改、暂存/未暂存变化、未跟踪和忽略文件及目标分支路径冲突。切换时必须原样保留这些文件；禁止 stash、reset、clean、删除或搬移。若有冲突或无法确认保全，停止并报告。
- 若 `main` 已在其他工作树检出，先核对该工作树状态并保留其全部文件；只有确认干净且无活动操作后，才可将其切至同一提交的 detached HEAD 以释放 `main`。不得强制移除或改写该工作树。
- 文件编辑、静态检查、必要编译／构建、提交等任务操作必须明确指向本任务工作树；不得因工具默认工作目录仍在根目录而误写根工作区。构建输出使用本任务的独立目录，不得覆盖其他任务或 Debug 工作树的输出。
- 禁止复用、切换或改写其他任务的工作树及分支。唯一例外：为遵守根工作区必须检出 `main`，经确认当前 `main` 工作树干净、未锁定且无活动操作后，可将该工作树切到原 `HEAD` 的 detached HEAD 以释放 `main`；必须保留该工作树及全部文件，不适用于 Debug 或其他任务工作树。
- 根工作区及其他工作树已有的已暂存、未暂存、未跟踪文件均须保留；不得为腾出工作区而自动 stash、reset、clean、删除或搬移其他任务／用户的改动。目录或分支重名时使用新的唯一名称，不得强占或删除原目录／分支。
- 获批后的 `main` 集成与 Release 构建也必须在 `.work/` 内对应的独立集成工作树执行；本地 Debug 集成与构建仍固定使用 `.work/debug-local` 的实际 `fix/debug-side-by-side` 分支。这些集成工作树不得作为新任务的开发目录。
- 工作区隔离不改变合入授权：完成后只提交并推送本任务分支；未经用户明确批准，不得合入 `main` 或同步 Debug。用户明确只要求 Debug 交付时，仍按下文的 Debug 单独交付规则执行。

## 任务完成后的自清理（强制）

- 任务分支改动一旦合入目标 `main`，任务代理必须在收尾阶段清理自己创建的工作树、任务／集成分支、构建输出、缓存和临时脚本；不得把清理责任留给后续任务。未合入任务只有在用户明确要求清理时才处理。
- 清理前只需重新核对任务工作树路径、分支归属、注册关系、嵌套工作树和活动进程，并记录需要保留的交付／QA／研究文件。不得因工作树状态、未跟踪文件、提交图变化、分支不可快进或原任务 HEAD 不再是 `main` 祖先而延迟清理。
- 只要确认改动已经进入目标 `main`，就必须按精确名称注销自己的工作树，并删除对应的本地任务／集成分支及远端任务分支；包括 squash、rebase、cherry-pick 或冲突解决后原提交不在 `main` 历史中的情况。必要时可对已确认归属本任务的本地对象使用 `git worktree remove --force` 和 `git branch -D`，并用 `git push origin --delete <精确远端任务分支>` 删除自己的远端任务分支；不得作用于根工作区、其他任务／代理对象或远端其他分支。
- 可删除自己工作树内可再生成的 `app/build/`、`.gradle/`、`.kotlin/`、`local.properties` 及临时日志／脚本；APK、源码归档、QA 收据、诊断报告、私有字体／JNI、签名材料、研究数据及其他明确交付文件必须先保留或归档，再执行工作树清理。
- 不得清理根工作区、`main`、`.work/debug-local`、其他任务／代理的工作树和分支，共享 JDK／Gradle／SDK／缓存、JNI／字体／签名输入、发行 APK／源码归档和 QA 证据；归属不确定时只保留不确定对象，不得扩大清理范围。
- 清理结果须记录删除对象、逻辑字节数、保留归档及复核结果；Git 拒绝时应处理后继续完成已获准的本任务对象清理，只有确认无法安全区分归属时才停止并报告。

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

There is no Gradle wrapper. Build only from the isolated task worktree. The pinned toolchain is JDK 27, Gradle 9.9.1, Android SDK platform 37 (extension level 1), and NDK 28.2.13676358. The version source of truth is `.github/workflows/android.yml` plus `app/build.gradle.kts`; do not substitute a locally available but incompatible version.

### 环境定位与核对

- On Windows, inspect the active shell before building:

```powershell
$env:JAVA_HOME
$env:ANDROID_HOME
$env:ANDROID_SDK_ROOT
$env:ANDROID_NDK_HOME
if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = $env:ANDROID_SDK_ROOT }
Get-Command java, gradle, sdkmanager -ErrorAction SilentlyContinue | Select-Object Name, Source
java -version
gradle --version
& "$env:ANDROID_HOME\cmdline-tools\latest\bin\sdkmanager.bat" --list_installed
```

- `JAVA_HOME` must point to a JDK 27 installation; `gradle` on `PATH` must report 9.9.1 and use that JDK. `gradle --version` shows both. No wrapper is checked in, so the executable selected by `PATH` is the one that runs.
- Android SDK root comes from `ANDROID_HOME` or `ANDROID_SDK_ROOT`; if neither is configured, set `sdk.dir=<absolute SDK root>` in the ignored `local.properties` in this task worktree. Install/check `platforms;android-37` and `ndk;28.2.13676358` with the SDK Manager. `ANDROID_NDK_HOME`, when used, must resolve to that exact NDK directory. `zipalign`, `apksigner`, and `aapt2` are under `<SDK root>/build-tools/<installed version>/`.
- `python`/`python3` on `PATH` runs the repository JNI builder and APK font checker. Their sources are `tools/build_apple_memory.py` and `tools/check_font_packages.py`.
- CI's pinned Java, Gradle, SDK/NDK install and build commands are in `.github/workflows/android.yml`. Keep absolute SDK/JDK/font/key paths in local environment or ignored files; never commit them. Stop if the selected versions do not match this section rather than attempting a build with a different JDK/Gradle pair.

### 字体资产与 Full/Lite 内容

- Full's 24 committed font binaries are in `app/src/full/assets/am-fonts/`; `app/src/main/assets/am-fonts/manifest.json` describes the complete 25-file pack, including the separately supplied PingFang TTC. The pack includes SF Pro UI and rounded UI, script-specific SF families, Hiragino Sans for Japanese, Apple SD Gothic Neo for Korean, Noto Nastaliq Urdu, and Roboto medium numerals. CJK selection uses PingFang SC/TC/HK (Macau uses HK). Detailed behavior and licensing are in `docs/fonts.md` and `app/src/main/assets/licenses/bundled-fonts.txt`.
- The only accepted PingFang input is the original `PingFangUI.tahoe.26.4.1.wght.wdth.ttc` from [ACT-02/PingFangUI-VF 21.4d1e1](https://github.com/ACT-02/PingFangUI-VF/releases/tag/21.4d1e1): 70,100,384 bytes, SHA-256 `d1705d6a5e8e4c5981ec39ffd12effb7854c8bd4c20b5dba7e2db922f558e7c7`. Do not use a same-named file with different bytes, crop/rebuild the TTC, or commit the local input. `app/build.gradle.kts` defaults to `<active worktree>/.gradle/font-input/pingfang_ui_vf.ttc`; an explicit `-PpingFangFile=<absolute path>` overrides it. Keep task-specific copies under the main repository's ignored `.work/`, outside the task worktree, and pass the exact path.
- Full embeds all manifest fonts and stages them into app-private storage on first initialization. Lite embeds the manifest/license metadata but zero font binaries; it requires a compatible font pack already prepared by Full and does not repair a missing pack from the APK. For a fresh install or missing/incompatible font store, install and open Full before switching to Lite. This APK payload rule is separate from the app-level font download/import controls documented in `docs/fonts.md`.
- The project AGPL license does not grant third-party font redistribution rights. Preserve the existing audited font bytes and notices; do not add, replace, or redistribute fonts without checking the applicable license.

### 本机 APK 打包

- Always build in the task worktree; Gradle outputs stay under that worktree's `app/build/`. Put the generated JNI directory and local PingFang input in a unique sibling directory under the main repository `.work/`, not in another nested `.work/` inside the worktree.
- Every Debug and Release variant requires `-PprivateAppleMemoryJniDir`. Build the protocol-free shared-memory transport from repository source with NDK 28.2.13676358; `tools/build_apple_memory.py` defaults to `arm64-v8a`, which the app requires. Add explicit `--abi` arguments only for other ABIs that the package is intended to carry. No prebuilt/private protocol library is an input.
- Example PowerShell flow; replace `$taskId` with a unique task name and place the hash-verified TTC at `$pingFangTtc` before the Full build:

```powershell
$taskId = 'release-package'
$projectRoot = (git rev-parse --show-toplevel).Trim()
$packageInputs = Join-Path (Split-Path $projectRoot -Parent) "$taskId-package-inputs"
$privateJni = Join-Path $packageInputs 'apple-memory-jni'
if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = $env:ANDROID_SDK_ROOT }
$ndk = Join-Path $env:ANDROID_HOME 'ndk\28.2.13676358'
New-Item -ItemType Directory -Force $packageInputs | Out-Null
$env:GITHUB_SHA = (git rev-parse HEAD).Trim()
Remove-Item Env:GITHUB_RUN_NUMBER -ErrorAction SilentlyContinue
python tools/build_apple_memory.py --ndk "$ndk" --output "$privateJni"
gradle :app:assembleFullRelease :app:assembleLiteRelease `
  "-PprivateAppleMemoryJniDir=$privateJni" `
  "-PpingFangFile=$pingFangTtc"
python tools/check_font_packages.py `
  app/build/outputs/apk/full/release/app-full-release-unsigned.apk `
  app/build/outputs/apk/lite/release/app-lite-release-unsigned.apk
```

- `-PpingFangFile` is required for Full; Lite does not need the private font input. To build Debug, use `:app:assembleFullDebug :app:assembleLiteDebug` instead. Outputs are `app/build/outputs/apk/{full,lite}/{release,debug}/`; Release Gradle outputs are unsigned. The source baseline `versionCode` is used for local builds after clearing `GITHUB_RUN_NUMBER`; set `GITHUB_SHA` to the exact source commit so the diagnostic build identity is reproducible.
- Before signing, check both unsigned APKs with `tools/check_font_packages.py`. For Release, align each unsigned APK with the SDK's `zipalign` first, then sign the aligned result with the existing approved release-signing workflow. The release key and signing tools are not repository assets: locate them only through trusted local signing configuration and the prior delivery/QA receipt. Verify signer identity/certificate continuity before use; never put the key, password, or machine-specific signer path in Git. If the approved signer or matching receipt cannot be located, stop and ask the user instead of guessing.
- After signing, rerun the font checker on the final Full/Lite APKs; verify each packaged JNI ABI against the generated transport, 16 KiB alignment with `zipalign`, signature/certificate with `apksigner verify --print-certs`, and package/version with `aapt2 dump badging`. The Android tools are in `<SDK root>/build-tools/<installed version>/`. Release Full and Lite must have the same production application ID, signing certificate, `versionName`, and `versionCode`; Debug uses the configured debug keystore and `.debug` application ID suffix. CI builds Debug/nightly artifacts only, not production-signed Release APKs.

### Local release APKs

Build `:app:assembleFullRelease` and `:app:assembleLiteRelease` with the inputs above. Align and sign only after the font/JNI inputs are verified. For an in-place update, the release certificate must match the previous release.

## 提交与 APK 交付

- 开始新任务前，按类型新建分支。新功能用 `feat/<主题>`，缺陷修复用 `fix/<主题>`，文档用 `docs/<主题>`，日常维护用 `chore/<主题>`。
- 任务完成后，逐块核对并只提交本次改动，保留其他已暂存和未暂存的改动。主动将任务分支推送到 `origin`，无需等待用户提醒或另行确认。
- 推送成功后，询问用户是否合入。用户明确批准后，先将任务改动合入发行主线 `main`，再将 `main` 同步到本地调试主线 `fix/debug-side-by-side`，无论是否出包都要同步。已明确批准时不重复询问。
- 普通合入 `main` 时，应先将本次任务的全部改动压缩为一个提交再合入；不得把任务分支上的多个提交逐个合入 `main`，保持主线提交树整洁。
- 功能、修复等需发行的任务合入 `main` 后，默认只构建、签署并交付 Release APK，无需再询问是否出包。若用户明确要求只合入、暂不出包，收尾时说明本次未出包。
- 只有用户明确要求 Debug APK 时才打包交付。批准合入或同步 Debug 分支不等于要求打 Debug 包，不主动询问是否需要 Debug 包。
- 仅涉及文档或日常维护的任务（如本规则调整），合入 `main` 时不升级 `versionName`／`versionCode`，不构建、签署或交付 Release／Debug APK；仍须将 `main` 同步到本地 Debug 分支。若混入功能、修复等需发行的改动，按实际改动适用升版与出包规则，不以分支前缀豁免。
- `main` 与 `origin/main` 保持同步，保留正式应用 ID `io.github.kid141252010.fantastic` 和发行签名。`fix/debug-side-by-side` 不推远端、不反向合入 `main`；保留 Debug 的 `.debug` 应用 ID 后缀和现有调试签名，以便与正式版并存。两条线的功能源码保持一致，合入后核对差异只涉及 Debug 安装身份。
- 用户明确只要求交付 Debug 包供其自行验收时，可先将指定任务提交合入本地 `fix/debug-side-by-side`；不得因打 Debug 包而将该功能合入 `main`。必须从 `.work/debug-local` 的实际 Debug 分支构建，不在任务分支临时注入 `.debug` 后缀。
- 本机交付使用上文固定的工具链和独立构建目录。Release APK 从 `main` 构建并用既有发行密钥签署。仅在用户明确要求 Debug APK 时，从本地 Debug 分支对相应变体执行 `:app:compileFullDebugKotlin`、`:app:compileLiteDebugKotlin`（`--offline --rerun-tasks --console=plain`）和对应的离线 assemble 任务。
- Every release includes Full and Lite with identical production application ID, release certificate, and version. Full must receive the pinned `-PpingFangFile` input and contain all 25 manifest files; Lite contains no font binaries and is an upgrade package for a font store prepared by Full. Do not commit the local PingFang TTC, private fonts, release key, or signing material. App-level font management is separate from the APK payload; follow `docs/fonts.md`.
- 功能、修复等需发行的任务合入 `main` 时，必须在同一次合入中更新 `app/build.gradle.kts` 的 `versionName` 和本地基准 `versionCode`，无需用户另行提醒；仅文档／日常维护任务保持版本不变。依据合入前 `main` 的版本及本次全部改动判断升级级别，不按提交数量重复升级。
- 小版本（patch，`X.Y.Z → X.Y.(Z+1)`）：缺陷修复、小范围界面或交互调整、常规性能优化等，且不增加显著新能力。中版本（minor，`X.Y.Z → X.(Y+1).0`）：新增功能或显著扩展现有能力；混合改动取较高级别。仅文档／日常维护不升级版本；不要因普通合入自动升级主版本（major）。
- 本地基准 `versionCode` 每次升级必须递增，并高于合入前 `main` 的基准及本地 Release、Debug 各自最近一次交付的 `versionCode`，两者不必来自同一版本。保留 `GITHUB_RUN_NUMBER` 的 CI 构建号规则，但不得低于源码基准。版本直接固化在源码，不使用临时 init 脚本覆盖。
- 将该 `main` 同步到本地 `fix/debug-side-by-side` 时使用相同的版本，不为同步、重建或重新签名再次升级；保留两线各自的应用 ID 和签名。打包后用 `aapt2 dump badging` 核对最终 `versionName`/`versionCode`，交付时说明本次采用 patch 或 minor 的依据。
- 仅对本次实际交付的 APK 逐一核对应用 ID、签名、字体清单、字体文件及 SHA-256，使用 `tools/check_font_packages.py` 核对 Full 与 Lite，并给出对应路径。这些仅是交付完整性检查，不代表用户已验收；用户验收不作为助手提交、推送、合入或交付的前置条件。
- 需要出包的任务合入 `main` 后，将签名的 Release APK 放到主仓库根目录以 `versionName` 命名的文件夹下，分别命名为 `fantastic-<版本>-full.apk`、`fantastic-<版本>-lite.apk`。仅在用户明确要求配套 Debug APK 时，才将对应的 `fantastic-<版本>-debug-full.apk`、`fantastic-<版本>-debug-lite.apk` 放入同一目录。该目录仅存放交付产物，编译与核验仍在 `.work/` 中进行，不覆盖旧版本。

### 合入后的任务分支与工作树清理

- 用户明确批准合入且合入已完成后，必须清理本次任务的本地任务分支、集成分支和对应工作树；不得把清理推迟到后续任务。
- squash、rebase、cherry-pick 或冲突解决可能使原任务提交不成为 `main` 的祖先，这不影响清理，也不要求额外制作 patch-id、父提交或逐文件承载证明；确认改动已进入目标 `main` 即可执行清理。
- 分支删除成功不是合入证据，但也不能以分支删除失败、不可快进或原任务 HEAD 不在 `main` 历史中为由保留已合入任务对象。只清理已确认归属本任务的精确本地对象，并删除对应远端任务分支；不得删除其他任务资源。
- 用户明确要求清理时，按同一规则删除已确认完成合入的本地任务分支、集成分支、对应工作树及远端任务分支；与其他任务、实际 Debug、历史 APK、私有字体和 QA 证据无关的资源不得清理。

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

- CI and local builds use JDK 27 and Gradle 9.9.1. Kotlin is 2.5.0, AGP is 9.5.3, NDK is 28.2.13676358, compile/target SDK is 37, minimum SDK is 31, and Java/Kotlin output targets 27. KSP remains independently versioned at 2.3.15; `.github/workflows/android.yml` is the CI toolchain reference.
- Locate local tools through `JAVA_HOME`, `ANDROID_HOME`/`ANDROID_SDK_ROOT`, `ANDROID_NDK_HOME`, and `PATH`; use the ignored task-worktree `local.properties` only for `sdk.dir` when needed. Never copy absolute machine paths into repository documentation or tracked configuration.
- Keep downloaded tools, temporary build setup, and diagnostic artifacts under the main repository's task-specific ignored `.work/` directory. `app/debug.keystore` is a public debug key, not a production signing secret. `GITHUB_RUN_NUMBER` sets CI version code and `GITHUB_SHA` supplies the diagnostic build identity.

## Testing & QA（验收仅由用户负责，强制）

- 除非用户明确要求，不新增、修改或运行自动化测试／断言，不引入测试依赖或覆盖率门槛。
- CI builds the debug APK and publishes a nightly release from `main`; it has no device-install job.
- 本项目所有功能与运行验收仅由用户执行。助手不做模拟器、AVD、实机、UI、手势、歌词同步、音频播放、音质、前后台切换、seek、缓存／下载或服务器／账号联调验收。
- 助手不得为验收探测或等待设备、启动模拟器、运行 ADB、安装或启动应用、截图或录屏、操作账号或服务器、创建测试下载，也不得改用模拟验收替代实机验收。
- 助手只执行与改动直接相关的源码静态检查、必要编译／构建，以及签名、应用 ID、版本、字体／资产、JNI／APK 对齐和哈希等包体完整性检查；如实报告这些检查结果，不将其称为功能验收通过。
- 不将缺少设备、账号、曲目或用户尚未验收记为助手的阻塞或待办，不以此延迟已获授权的提交、推送、合入和 APK 交付，也不得宣称用户已经验收。
- 用户可在设置 → 歌词诊断中手动复制歌词状态和构建信息供分析；`FantasticLyrics` 日志记录歌词请求、解析、时序和回退。
