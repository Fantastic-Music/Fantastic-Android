# Fantastic Android UI 重构计划（参照 MeiloX / Glasmio）

> 编写日期：2026-12-10
> 基准：本仓库 `main` 工作区（许可证已切换为 AGPL-3.0-only，见根 `LICENSE`）
> 参考仓库：MeiloX 只读克隆于 `/data/MeiloX`（`a407e48`，GPLv3）；其上游组件库 Glasmio 0.1.6（Apache-2.0，`io.github.neoruaa.glasmio`）
> 本文只做方案与决策，不改任何 UI 代码。

---

## 1. 现状盘点（代码证据）

### 1.1 技术栈与构建

| 项 | 当前值 | 证据 |
| --- | --- | --- |
| UI 框架 | Jetpack Compose + Material 3，无 XML 布局 | `app/build.gradle.kts:120`（BOM `2024.12.01`） |
| Kotlin / AGP | 2.1.0 / 8.7.3 | `build.gradle.kts:2-5` |
| minSdk / compileSdk / targetSdk | 26 / 35 / 35 | `app/build.gradle.kts:14,47-48` |
| 玻璃材质 | Haze 1.1.1 | `app/build.gradle.kts:151` |
| 图片 / 播放 | Coil 3.0.4 / Media3 1.5.1 | `app/build.gradle.kts:134-149` |
| CI | JDK 17 + Gradle 8.11.1 | `.github/workflows/android.yml` |
| DI | 手写容器 `FantasticApp` | `FantasticApp.kt` |

### 1.2 设计系统

- `ui/Design.kt`：集中式 token。`Dimens.Page = 20dp`、`Dimens.Player = 32dp`、`MiniPlayerHeight = 48dp`、`TabBarHeight = 60dp`、`BarGap = 8dp`、`BarBottom = 12dp`（`Design.kt:59-69`）；`Motion` 用 Material emphasized 曲线，Enter 400ms / Exit 250ms（`Design.kt:71-77`）；`LocalBarsPadding` 给悬浮条留白（`Design.kt:80`）。`Glass()` 是唯一玻璃入口，基于 `LocalHaze`，全仓约 9 处引用。
- `ui/theme/Theme.kt`：`FantasticTheme`，品牌红 `AppleRed #FA2D48`；`LocalFontWeights` 支持用户字重覆盖；Material You 动态色仅用于标签栏强调。
- `ui/theme/LocalAmFonts.kt` + `fonts/`：Full 与 Lite 共用持久化字体，打包方式与许可边界见 `docs/fonts.md`。
- 形状：Material 默认圆角；`Glass()` 用 `MaterialTheme.shapes.extraLarge`。

### 1.3 导航与页面

- `ui/AppShell.kt`：自建导航状态机，**没有 Navigation Compose**。`enum class Tab(Home, New, Radio, Library, Search)`（`AppShell.kt:92-98`）共 5 个根标签；私有 `TabBar`（`AppShell.kt:347`）为悬浮胶囊玻璃条；设置、目录详情、播放器用全局 overlay 叠加（`settings` / `catalog` / `nowPlaying` 状态 + `BackHandler` 所有权，`AppShell.kt:280,329`）。
- 页面清单（`ui/` 约 17k 行）：

| 页面 | 文件 | 规模 |
| --- | --- | --- |
| 外壳/标签栏/迷你条宿主 | `ui/AppShell.kt` | 372 行 |
| 主页 | `ui/HomeScreen.kt` | 531 行 |
| 新发现/广播 | `ui/browse/AppleDiscoveryScreen.kt` | 1170 行 |
| 资料库 | `ui/library/MusicLibraryScreen.kt` + `LibraryBrowse.kt` | 1142 行 + 分类模型 |
| 搜索 | `ui/search/SearchScreen.kt` | 609 行 |
| 专辑/歌单/艺人详情 | `ui/search/CatalogDetails.kt` | 1701 行 |
| 设置 | `ui/settings/SettingsScreen.kt` | 771 行 |
| 播放器 | `ui/player/PlayerSheetMotion.kt` 等 17 个文件 | 1145 行（运动引擎） |

- 资料库分类：`LibraryCategory`（Playlists/Artists/Albums/Songs/Downloads/Videos，`ui/library/LibraryBrowse.kt:85`）；`RecentCollection`（`LibraryBrowse.kt:168`）已提供"最近添加"数据。
- 设置分类：`SettingsSection`（Server/Playback/Appearance/Library/Application/Diagnostics，`ui/settings/SettingsScreen.kt:738-744`），子页用 `settingsSection` 状态模拟整页 overlay（`SettingsScreen.kt:124`）。
- 播放器：`PlayerSheetHost` + 封面节点交接 + 三页（封面/歌词/待播）；歌词为原生 Canvas（`lyrics/NativeLyricsView.kt`），行为规格见 `docs/player-behavior.md` 与 `app/src/main/assets/lyrics/README.md`。
- 数据能力边界：`playback/PlaybackStore.kt` 持久化队列与进度，**没有播放历史模型**；主页内容重构只能用"继续播放（队列）+ 最近添加（资料库）"，不造假历史。
- 弹层现状：M3 `AlertDialog` 约 14 处、`DropdownMenu`、自建 `ui/GlassSheet.kt`、`SnackbarHost`。
- 应用内许可 UI：仅 `ui/AppleRuntimeSection.kt` 的 Hiro/Kotone 对话框，无项目级"关于"页。

### 1.4 可复用资产

1. token 已集中（`Design.kt` / `Theme.kt`），换底座影响面可控。
2. `Glass()` 单入口，替换材质只需改一处实现 + 调用点。
3. SF Pro 字体系统可直接接入新主题的 typography。
4. 播放器/歌词引擎有完整行为文档，数据层与 UI 基本分离，改造集中在 `ui/`。

---

## 2. 目标架构与视觉方向

### 2.1 MeiloX 是怎么组织的（只读考察结论）

| 维度 | MeiloX 做法 | 证据（`/data/MeiloX`） |
| --- | --- | --- |
| 设计底座 | `MusicTheme` 包装 Glasmio 的 `GlasmioTheme`，形状用 kyant capsule `ContinuousRoundedRectangle`（2/4/8/16/32），overscroll 用 miuix | `app/src/main/java/com/ljyh/mei/ui/theme/Theme.kt:44-80` |
| 动态强调色 | 封面取色 `ColorExtractionUtils.themeAccentColor`，种子色 `animateColorAsState(tween(600))` 平滑过渡，避免换歌瞬间闪色 | 同上 `Theme.kt:74-80` |
| 导航 | Navigation3 `NavBackStack` + 自定义 `MeiNavigator`；`MeiRoute(route, tab, occurrence, level)` 实现**每标签独立栈**；搜索是独立 tab，记录 `searchReturnTabState` 返回原标签 | `ui/navigation/MeiNavigation.kt:30-120` |
| 标签栏 | Glasmio `GlasmioNavigationBarWithTrailingItem`：主胶囊 + 尾部独立悬浮搜索按钮，支持合并/分离材质与紧凑进度 | `app/src/glasmioMaven/kotlin/.../MeiloXBottomNavigationBar.kt` |
| 标签可配置 | `NavigationLayout` 允许用户调整标签顺序、把资料库子页提升为根标签 | `ui/navigation/MeloXNavigation.kt:113-140` |
| 页面 chrome | 每个挂载页面通过 `MeiloXPageHeader` 发布 `GlasmioHeaderSpec`（标题/返回/视口），导航宿主只拥有按钮表面——页面与外壳解耦 | `ui/navigation/MeiloXPage.kt:48-60` |
| Glasmio 接入方式 | Maven 依赖 `glasmio-scaffold/preference:0.1.6`，或 `glasmio.source=true` 切源码集成（`glasmioMaven`/`glasmioSource` 两个 srcDir） | `app/build.gradle.kts:96-101,200-202` |
| 平台下限 | minSdk 31、compile/target 37、AGP 9.4.1、Kotlin 2.5.0、BOM 2026.12.00 | `app/build.gradle.kts:107` 等 |
| 测试 | 导航/播放器动效/歌词策略均有 JVM 单测 + instrumented 测试（如 `MeloXNavigationTest.kt`、`PlayerSheetMotionTest.kt`） | `app/src/test/`、`app/src/androidTest/` |

### 2.2 采纳的 MeiloX 实践（独立实现，不搬代码）

1. **4 根标签 + 尾部悬浮搜索**的信息架构：主页 / 发现 / 资料库 / 设置，搜索升级为全局入口（对应 Glasmio `GlasmioNavigationBarWithTrailingItem` 形态）。
2. **每标签独立导航栈**：借鉴 `MeiRoute` 的 `tab + route` 建模思想，但用 Fantastic 自己的轻量 sealed Route + `List<Route>` 实现（见 D6），不引入 Navigation3。
3. **页面发布 chrome、外壳拥有按钮**的解耦模式（`MeiloXPageHeader` 思路）：详情页折叠标题由页面声明，外壳统一渲染。
4. **封面动态强调色只影响播放器**，且种子色动画过渡（tween 600ms）防闪色；全局保持品牌红。
5. **主题包装模式**：新建 `GlasmioFantasticTheme` 包装 `GlasmioTheme`，如同 `MusicTheme` 之于 MeiloX；保留 `LocalFontWeights` 与 SF Pro。
6. **连续曲率圆角**（capsule 思路；直接用 Glasmio `GlasmioShapes` 默认 8/16/26/38/44，不额外引 kyant capsule 依赖）。
7. **动效/导航行为写 JVM 单测**的工程习惯（MeiloX 的 `*MotionTest` 模式）。

### 2.3 不复制的部分及原因

| 不复制 | 原因 |
| --- | --- |
| MeiloX 任何源码/资源 | GPLv3（`/data/MeiloX/LICENSE`）。法律上 GPLv3 §13 与 AGPLv3 §13 允许组合（本仓库已是 AGPL-3.0-only），**不是"不能抄"**；但复制即形成衍生作品，须承担完整对应源码、同许可、声明保留等义务，且会把更多代码拉进 copyleft 义务面。本项目选择 clean-room：参考公开界面与文档独立实现，版权保护表达、不保护布局与交互思路。 |
| Navigation3 依赖 | MeiloX 的 `MeiNavigator` 与 Navigation3 runtime 深耦合；Fantastic 现有自建状态机已覆盖需求，升级为每标签栈即可，避免新增实验性依赖（D6）。 |
| 可配置标签栏（`NavigationLayout`） | 功能好但超出本期范围；Fantastic 只有 4 个固定根标签，先不做用户自定义（见"不做的边界"）。 |
| SF Symbols 图标资产 | `glasmio-icons` 的几何来自 Apple CoreGlyphs，**不随 Apache-2.0 授权**；默认保留 Material Rounded（D5）。 |
| MeiloX 内置字体/模型/脚本素材 | 各有独立许可，不随 GPLv3 获得。 |
| 播客/听歌排行/多音源插件市场等业务页 | 与 Fantastic 数据能力不符，无对应后端。 |
| miuix overscroll、kyant capsule 额外依赖 | Glasmio 自带形状与回弹已够用，控制依赖面。 |

### 2.4 Glasmio 硬约束（采用与否的前提）

| 项 | Glasmio 0.1.6 要求 | Fantastic 当前 |
| --- | --- | --- |
| minSdk | **31**（AAR manifest 写死） | 26 |
| Kotlin | 2.4.21 | 2.1.0 |
| Compose BOM | 2026.09.00（foundation 1.12.1 / M3 1.4.0） | 2024.12.01 |
| compileSdk | 37.1 | 35 |
| Gradle / AGP | 9.6.0 / 9.4.1 | 8.11.1（CI）/ 8.7.3 |
| JDK | 21 | 17（CI） |

版本历史仅 0.1.0–0.1.6，无兼容旧 Compose 的版本。**采用 Glasmio = 平台下限 + 工具链 + Compose 三层升级**，这是 D1/D2 两个前置决策。

### 2.5 目标视觉规格（建议稿）

- 颜色：Glasmio 语义色——groupedBackground `#F2F2F6`/`#000000`、elevatedBackground `#FFFFFF`/`#1C1C1E`、separator `#E6E6E6`/白 17%、destructive `#FF383C`/`#FF4245`、switch on `#34C759`/`#30D158`；全局 accent 保持 `AppleRed #FA2D48`（`ui/theme/Theme.kt`）。
- 字体：Glasmio iOS 语义字号表（LargeTitle 34/41 … Caption2 11/13），字体族接现有 SF Pro，字重套 `LocalFontWeights`。
- 形状/间距：Glasmio 连续曲率 8/16/26/38/44；页边距 16（Glasmio `IosPageHorizontalPadding`，现 `Dimens.Page = 20dp` 调整）；播放器内部维持 `Dimens.Player = 32dp` 规格。
- 材质：根节点 `GlasmioBackdropHost`，导航栏/迷你条共享 `BottomNavigationContact`；`Glass()` 的 Haze 实现替换为 `GlassSurface`；提供"降低透明度"映射 `GlassAppearance.reduceTransparency`。
- 动效：控件用 `GlasmioMotion.spring`；导航/菜单/Sheet 用 Glasmio 原生曲线；**播放器 `PlayerSheetMotion` 与歌词动画参数一律不动**。

### 2.6 信息架构与页面内容重构（已按授权定稿）

**根结构：4 标签 + 悬浮搜索**

| 位置 | 根标签 | 内容 |
| --- | --- | --- |
| 1 | 主页 | 问候语、继续播放卡（`PlaybackStore` 队列）、快捷入口、按音源推荐、编辑推荐、最近添加 |
| 2 | 发现 | 页内 Segmented：新发现 / 广播（原 `Tab.New`/`Tab.Radio` 合并，数据仍来自 `AppleDiscoveryScreen` 现有接口） |
| 3 | 资料库 | 落地页（最近添加网格 + 文件夹/歌单/在线资料库分组行）+ 可滚动 Segmented 分类（`LibraryCategory`） |
| 4 | 设置 | 原主页齿轮入口提升为根标签，沿用 `SettingsSection` 6 分类 |
| 尾部 | 搜索 | 独立玻璃胶囊 → 全屏搜索层（自动聚焦、音源/类型分段、IME 避让、最近搜索） |

- 每标签独立栈；返回优先级：播放器 sheet > 搜索/弹层 > 当前标签栈 > 根页 > 退出。
- 设置子页与目录详情从全局 overlay 迁入各标签栈；播放器与登录 WebView 仍为全局 overlay。
- 页面内容规则（已定稿）：
  - 不伪造播放历史；无账号音源整组隐藏；空态必须给下一步动作。
  - 详情页：封面头图 + 渐变过渡 + 折叠标题 + 操作区 + 曲目分组列表，Disc 分组保留。
  - 播放器保持三页结构与全部现有手势语义，只换 chrome。
  - 新增文案进 `strings.xml` 与 `localization/AppText.kt`，保持多语言。
- 最大结构性改动：`CatalogDetails` 的 `history` 从全局单栈迁到标签内栈；`rootNavigationRequest` 重置语义改为"分段内回顶部"。

---

## 3. 分阶段拆分

> 按仓库 `AGENTS.md` 约定：开发在 `.work/ui-refactor` 工作树、分支 `feat/ui-glasmio-refactor` 进行，根工作区保持干净；每阶段独立构建、独立提交、独立请用户设备验收。本计划文档本身按用户指令直接写入根工作区。

### Phase 0 — 工具链可行性 spike（前置闸门）

- 范围：Gradle 9.6.0、AGP 9.4.1、Kotlin 2.4.21+、KSP/Room 2.8.5 配套、compileSdk/targetSdk 37.1、minSdk 31（若 D1=A）、BOM 2026.09.00、JDK 21；CI（`.github/workflows/android.yml`）同步。
- 文件：`build.gradle.kts`、`app/build.gradle.kts`、`settings.gradle.kts`、`gradle/wrapper/*`（仓库当前无 wrapper，需补）、CI。
- 验收：`:app:assembleDebug` 通过、APK 可安装、体积/启动基线记录；不改任何 UI。
- 风险：AGP 9 内置 Kotlin 与现有插件/`kotlinOptions` 冲突；JNI（`native/`）构建链；本沙箱无 Android SDK，需装 SDK 37.1 或依赖 CI。
- **失败即停**，回到 D1-B 替代方案，不带着失败继续。

### Phase 1 — 设计底座

- 范围：引入 `glasmio-core/ui/scaffold/preference`（icons 视 D5）；新建 `ui/theme/GlasmioFantasticTheme.kt` 包装现有颜色/字体/字重；根节点接 `GlasmioBackdropHost`；`Glass()` 内部实现换成 `GlassSurface`（保留函数名做薄包装）；建立 `ui/components/` 薄封装（列表行/Section/按钮/搜索框/空态/Loading）。
- 文件：`ui/Design.kt`、`ui/theme/Theme.kt`、`MainActivity.kt`、新增 `ui/theme/GlasmioFantasticTheme.kt`、`ui/components/`。
- 验收：全部页面可构建可打开；仅底色/圆角/字体变化，零功能改动。
- 风险：Glasmio 与现有 M3 组件混排的 token 冲突；动态字重回归。

### Phase 2 — 外壳、导航与搜索层

- 范围：`AppShell` 改 4 根标签 + 尾部悬浮搜索 + 每标签独立栈；迷你条并入 `BottomNavigationContact`；全局搜索层（聚焦/分段/IME 避让/结果分组）；大标题折叠与滚动边缘模糊；设置与详情迁入标签栈。
- 文件：`ui/AppShell.kt`（`Tab` 枚举、`TabBar`、overlay 状态机）、`ui/player/MiniPlayer.kt`、`ui/search/SearchScreen.kt`、`ui/settings/SettingsScreen.kt`（子页路由）、`ui/search/CatalogDetails.kt`（history 迁移）。
- 验收：标签切换保状态、各栈返回、搜索开合/跳转、播放器开合、IME 避让、`BackHandler` 所有权全部不回归；为导航状态机补 JVM 单测（借鉴 MeiloX `MeloXNavigationTest` 模式）。
- 风险：本方案最大结构性改动集中在此；返回所有权与 `PlayerSheetHost` 联动易回归。

### Phase 3 — 页面批次（每批独立验收）

- **批次 A（风险最低，先做）**：资料库、设置、搜索结果页。
  - 文件：`ui/library/MusicLibraryScreen.kt`、`LibraryBrowse.kt`、`LibraryAlbumScreen.kt`、`DownloadedMusicScreen.kt`、`OnlineLibraryScreen.kt`、`LibraryPlaylistActions.kt`、`LibrarySearch.kt`；`ui/settings/SettingsScreen.kt`、`FontManagementScreen.kt`、`LyricPhraseDictionaryScreen.kt`、`OnlineLibrarySettingsSection.kt`、`ui/ProviderAccountsSection.kt`；`ui/CollectionComponents.kt`、`ui/AmListComponents.kt`、`ui/Md3ListComponents.kt`。
  - 验收：分类/文件夹/歌单层级、导入导出、侧滑插播/入队、即时保存、诊断入口全保留。
- **批次 B**：主页、发现、详情。
  - 文件：`ui/HomeScreen.kt`、`ui/browse/AppleDiscoveryScreen.kt`、`ui/search/CatalogDetails.kt`、`ui/SongCreditsDialog.kt`、`ui/MediaActions.kt`、`ui/AppleRegionPicker.kt`。
  - 验收：推荐/刷新/缓存、地区选择、详情动作（播放/收藏/下载/音质）不回归。
- **批次 C**：播放器外观、队列、歌词周边。
  - 文件：`ui/player/NowPlaying.kt`、`PlayerChrome.kt`、`PlayerPanels.kt`、`PlayerPanes.kt`、`TransportControls.kt`、`QueuePane.kt`、`ui/GlassSheet.kt`、`ui/QueueSwipeActions.kt`、`ui/player/AppleArtworkBackdrop.kt`、`PlayerMotionBackdrop.kt`。
  - **不动**：`PlayerSheetMotion.kt` 运动参数、`lyrics/` 全部引擎。
  - 验收：按 `docs/player-behavior.md` 逐条对照，用户设备验收。

### Phase 4 — 弹层与控件收口

- 范围：约 14 处 M3 `AlertDialog` → `GlasmioAlertDialog`；`DropdownMenu`/长按菜单 → Glasmio 菜单；`GlassSheet` → `GlasmioBottomSheet`；Switch/Checkbox/Radio/Slider/TextField → Glasmio 控件；空态/加载/错误/Snackbar 统一；无障碍（对比度、44dp 触控、contentDescription、减少动效）。
- 验收：全部弹层路径可走通，深色/浅色/大字号校验。

### Phase 5 — 动效与性能

- 范围：导航/Sheet/菜单/搜索合并用 Glasmio 原生曲线；测量 API 31–32 模糊与 33+ AGSL 折射的帧率/功耗；"降低透明度/减少动效"开关。
- 验收：目标机型 60/120Hz 无明显掉帧；低端可降级。

### Phase 6 — 清理与交付

- 范围：移除 Haze 依赖与 `LocalHaze` 残留；更新 `docs/player-behavior.md` 中 API 26–30 描述（minSdk 31 后失效）、README 技术栈与截图；按 AGENTS 流程合入 `main`、同步 Debug 线、版本按 minor（2.5.0）评估。

---

## 4. 决策点

> ★ 必须开工前定；其余已按用户授权（"页面布局和内容听你的感觉来"）给出定稿，可随时推翻。

### ★ D1. minSdk 26 → 31

- **A. 升到 31（推荐）**：完整获得 Glasmio/Liquid Glass；代价是放弃 Android 8.0–11 用户。
- B. 保持 26，自研视觉层：M3 + Haze + 连续圆角模仿外观；无镜头/折射/原生 sheet，工作量大、效果打折。
- C. 双 UI（31+ Glasmio / 26–30 旧 UI）：维护成本最高，不推荐。
- 推荐理由：Glasmio AAR manifest 写死 31，`tools:overrideLibrary` 强降不安全；Android 12 以下存量占比持续萎缩，音乐类 App 可接受。

### ★ D2. 整套工具链升级（D1=A 时必选）

- **A. 接受，先做 Phase 0 spike（推荐）**：Gradle 9.6 / AGP 9.4.1 / Kotlin 2.4.21 / BOM 2026.09 / compileSdk 37.1 / JDK 21，CI 同步改。
- B. 暂不升级，放弃 Glasmio（等同 D1-B）。
- 推荐理由：升级不可绕过且连锁面大（KSP/Room/Media3/JNI），必须用独立 spike 验证，失败即停，风险可控。

### ✅ D3. 导航信息架构（定稿 C）

- A. 保持 5 标签只换皮；B. MeiloX 式可配置标签；**C. 4 根标签（主页/发现/资料库/设置）+ 尾部悬浮搜索**。
- 理由：搜索是核心动作应一键可达而非占根标签；新发现/广播同为浏览内容应合并；设置升根标签让主页首屏更干净。B 超出本期范围。

### ✅ D4. 保真度与首批范围（定稿 A + 分批）

- A. 完整 iOS 27 化分批交付；B. 只做视觉层不动导航；C. 只改个别页面。
- 理由：只换皮会在导航/弹层/列表留下"半 iOS"断层；完整做但按批次 A→B→C 控制风险。播放器引擎与歌词渲染除外（D7/D12）。

### ✅ D5. 图标体系（暂定 B，保留切换权）

- A. Glasmio `SfIcon`（SF Symbols）；**B. 保留 Material Rounded**；C. 自绘等价线性图标。
- 理由：SF Symbols 几何来自 Apple CoreGlyphs，`glasmio-icons` 明确不随 Apache-2.0 授权，许可未确认前不引入。若用户明确接受风险，可单独切 A，只换图标层不影响布局。

### ✅ D6. 导航实现（定稿 A）

- **A. 自建状态机升级为每标签一个栈**（sealed Route + `List<Route>` + `rememberSaveableStateHolder`）；B. 引入 Navigation3（MeiloX 方案）；C. Navigation Compose 2.x。
- 理由：现有 `AppShell` 状态机已覆盖需求且与 `PlayerSheetHost` 返回所有权深耦合；Navigation3 尚新、迁移面大；借鉴 `MeiRoute` 建模思想即可，不必搬依赖。

### ✅ D7. 播放器容器（定稿 A）

- **A. 保留 `PlayerSheetHost`/`PlayerSheetMotion` 引擎，只换 chrome**；B. 换成 `GlasmioBottomSheet`。
- 理由：1145 行运动引擎有精确行为规格（拖动接管、释放速度、600ms 上限、五次减速）与封面节点交接，重写回归风险远大于收益。

### ✅ D8. 强调色（定稿 A）

- **A. 全局固定品牌红 `#FA2D48`，播放器内封面动态色**；B. 全局封面动态色（MeiloX 行为）；C. 全局 Material You。
- 理由：保持品牌识别；动态色只在播放器/歌词背景生效并做 600ms 种子过渡，不污染设置等页面。

### ✅ D9. 边距/圆角（定稿 C）

- A. 全部保留现值（20/32）；B. 全部按 Glasmio 默认；**C. 页边距 16、播放器 32、圆角 Glasmio 连续曲率**。
- 理由：列表页对齐 iOS 16dp 惯例；播放器已有对齐规格（`Dimens.Player`）不动。

### ✅ D10. 平板/横屏（定稿 A）

- **A. 本期只做手机竖屏**；B. 同步做自适应侧边栏。
- 理由：17k 行 UI 重构范围已大，自适应布局另立任务。

### ✅ D11. 交付节奏（定稿 B）

- A. 全量完成后一次合入；**B. 按阶段/批次合入 `main`**，完整重构按 minor 2.5.0 评估。
- 理由：每批可独立验收、独立回滚，符合 AGENTS 的用户设备验收流程。

### ✅ D12. 歌词页（定稿 A）

- **A. 只换背景/周边 chrome**；B. 重写为 Compose 渲染。
- 理由：Canvas 逐词/辉光/翻译/音译与精确时序有完整规格（`app/src/main/assets/lyrics/README.md`），重写等于重做歌词引擎。

**待用户确认：仅 D1、D2。** 其余按上表执行，用户可随时改。

---

## 5. 不做的边界

1. **不改数据/播放层**：`data/`、`playback/`（含 `PlaybackStore`、`PlaybackService`、Apple DRM 链路）、`apple/`、`lyrics/` 引擎、`native/` JNI 一律不动；不新增播放历史模型、不新增后端接口。
2. **不重写播放器运动与歌词渲染**：`PlayerSheetMotion.kt` 参数、封面节点交接、Canvas 歌词全部保留（D7/D12）。
3. **不复制 MeiloX 源码/资源**，不引入其内部类名/资源名；不引入 Navigation3、kyant capsule、miuix 依赖。
4. **不引入 SF Symbols 图标资产**（D5=B 期间）；不扩大内置 Apple 字体的分发范围（既有状态，见 `docs/fonts.md`）。
5. **不做**：可配置标签栏、播客/排行/插件市场等无数据支撑的业务页、平板/横屏自适应、假"最近播放"分区。
6. **不改偏好键与语义**：设置重构保留即时保存、校验、全部现有键。
7. **不做模拟器/实机功能验收**（按 AGENTS 由用户设备验收）；助手侧只做静态检查与构建。
8. **本文档阶段不 commit/push、不改 UI 代码**；后续开发按 AGENTS 在 `.work` 工作树 + 任务分支进行。

---

## 附：风险登记

| 风险 | 等级 | 缓解 |
| --- | --- | --- |
| 工具链跳级（AGP 9/Gradle 9.6/Kotlin 2.4/KSP/Room/Media3/JNI 连锁） | 高 | Phase 0 独立 spike，版本锁定，失败即停 |
| minSdk 26→31 放弃 Android 8–11 | 高（产品） | D1 用户决策；替代方案 D1-B |
| 播放器/歌词回归 | 高 | 只换 chrome；按 `docs/player-behavior.md` 对照验收 |
| 导航状态机重构（标签栈/返回所有权） | 中高 | Phase 2 补 JVM 单测；保留自建状态机不引新框架 |
| 玻璃性能（逐帧采样/折射） | 中高 | 实测帧率功耗；reduceTransparency 降级 |
| 许可（MeiloX GPLv3 / CoreGlyphs / Apple 字体） | 中 | clean-room；图标单独决策；保留 NOTICE |
| 构建环境（沙箱无 SDK 37.1，CI 旧） | 中 | 先改 CI 或装 SDK |
| 范围蔓延（17k 行 UI） | 高 | 三批交付，每批可回滚 |