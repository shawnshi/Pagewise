<p align="center">
  <img src="reader/public/pagewise-logo.png" width="160" alt="知页阅读器 · Pagewise 项目 Logo">
</p>

# 知页阅读器 · Pagewise

面向文石（Onyx BOOX）Android 墨水屏设备的本地阅读应用。当前版本为 **2.8.5**，Android 版本码为 **2008005**。

项目专为 BOOX Android 设备设计与调优。浏览器仅用于前端组件开发与单元测试，不提供桌面、iOS 或 PWA 发行版。

## 当前状态

2.8.5 已完成「阅读统计」可视化重塑与全应用极简纸感（Editorial Paper & Ink）UI/交互统一，通过 `test-ux-10x-contracts.mjs`（Phase A–I，11/11）、原生 UI/布局测试（27/27）、前端构建与 Node 回归（163/163）及静态 APK 准入校验，并于 **BOOX Note X3 Pro（Android API 32, Carta 1200 墨水屏）** 完成 Release 保留数据覆盖安装与逐屏视觉核验：

| 变体 | 桌面显示名称 | 包名 | 下载 |
|---|---|---|---|
| Release | 知页 | `io.pagewise.reader` | [Pagewise-2.8.5-release.apk](https://github.com/shawnshi/Pagewise/releases/download/v2.8.5/Pagewise-2.8.5-release.apk) |
| Debug | 知页 2.8.5 测试版 | `io.pagewise.reader.debug` | [Pagewise-2.8.5-debug.apk](https://github.com/shawnshi/Pagewise/releases/download/v2.8.5/Pagewise-2.8.5-debug.apk) |

### 校验信息 (SHA-256)
- **Release APK (`Pagewise-2.8.5-release.apk`)**:
  `fa7358fddbb20942edc6cd7f4e45e95eef081643894f30b65db019289d81a3de`
- **Debug APK (`Pagewise-2.8.5-debug.apk`)**:
  `fefa9e0e0ff6e6965a3fa4271c85865e3488b2f6a5bd4a1f9aa21ca15f7ef536`

### 2.8.5 核心演进：阅读统计可视化与全应用极简纸感 UI/交互统一

1. **排版与无框 KPI 体系**：
   - 在 `NativeStatsSettingsUi` 新增 `editorialMetricHero`（`44f` 衬线主指标 + 紧凑单位缩放）、`editorialSection`（全宽纯纸分区 + `1dp` 顶部分割线与右侧摘要）及 `editorialKpiCell`（无四边框 + `1dp` 右侧垂直细线分隔）；
   - `NativeStatsPanel` 顶部 `概览 / 趋势 / 年历` 改用 `NativeUi.styleEditorialTab` 基线下划线页签，并将「ⓘ 如何计时」并入同一行右侧文字按钮。
2. **概览全宽板式与 7 日阅读节奏图**：
   - 弃用左松右挤的 2:1 栅格，改为 3 段全宽版面——① 今日主指标、目标徽标与单行快捷目标导轨（`每日目标 ▾ | 15m · 30m · 45m · 60m`）+ `3dp` 左墨线「继续阅读」横幅；② 7 日等宽竖条对比图（含目标阈值线与底部基线）；③ 4 栏/2×2 自适应阅读档案与「读得最久」直达行。
3. **趋势与 `DailyBars` 印刷级柱状图**：
   - 期段与类型筛选项整合为单行细线导轨；`DailyBars` 新增最高值/半值水平网格参考线、极值柱顶数字注记、零读日基线刻度及限宽居中柱条；本期书目排行与逐日记录去除外围套框。
4. **年历全宽热力图与双行月历**：
   - `YearHeatmap` 左侧补齐周几标尺（`一 / 三 / 五 / 日`），格尺寸动态自适应铺满宽屏并随切片自动算高；月历每格直显日期与阅读时长（如 `1m`、`16m`），修复首周空白占位格导致第 2–5 周日历行坍缩问题。
5. **原生设置、书籍详情、推荐与离线手册全端纸感重构**：
   - `NativeUi` 新增 `editorialSectionHeader`、`editorialDetailPair`、`editorialBackButton`，优化底栏选中标尺与 `NativeEinkDialog` 细线及按钮层级，并修复 `NativeActionFlow` 宽度膨胀与行内垂直居中；
   - `NativeStatsSettingsUi` 与 `NativeSettingsPanel` 落地 `editorialNavItem` 左墨线导览、`1dp` 竖向分割线、无框 `editorialSection`、单行预设/微调导轨、排版校准样张与 `editorialFrontLightGauge` 冷暖双轨前光条；
   - `NativePagesController` 与 `NativeBookRecommendationsPanel` 去双套框与封面黑底贴纸，重构详情著录区（`EX LIBRIS · 格式`、`editorialDetailPair`、主按钮前置与 `3dp` 墨线笔记行）、推荐单行控台与手册左轨及扁平表格。
6. **Web 阅读器排版与伴读面板同步升级**：
   - `TypographyPanel.vue`、`PagewiseCompanionCard.vue`、`PdfReadingAssistant.vue` 与 `main.css` 移除弥散阴影与圆角套框，落地 `3px` 左侧墨线、纯平 E-Ink 滑块、`2px` 焦点框、`@media (forced-colors: active)` 回退及 PDF 伴读全高消息区。
7. **工程契约与实机验证闭环**：
   - `test-ux-10x-contracts.mjs` 新增 Phase I 契约测试（11/11 通过），叠加原生 E-Ink/布局回归（27/27）、前端构建与 Node 测试（163/163）、静态 APK 准入及 `check-release.mjs --tag v2.8.5` 校验通过，并于 Note X3 Pro 完成无损覆盖安装与 Release 逐屏核验。

### 2.8.4 核心演进：极简纸感视觉体系与阅读 / 书库 / 笔记 10x 设计跃迁

1. **藏书 / 正在阅读 / 全部笔记原生极简纸感重构**：
   - **去方框化标签与单行细线导轨**：在 `NativeUi` 新增 `styleEditorialTab`、`styleEditorialRailItem`、`railSeparator`、`bottomRuleBackground`、`editorialSearchBackground` 与 `outlinedActionButton`；分类与状态页签回归无框基线排版，控制条收敛为单行横向细线导轨，消除高边框方块堆叠；
   - **纯净封面与克制动作层级**：移除贴在封面左上角的黑底格式贴纸，修复 `NativeBookActions` 中「继续阅读」与「笔记」按钮零间隙粘连问题，行内主按钮改用克制描边样式；`正在阅读` 去除重复状态汇总、`上次聚焦` 横幅及冗余的 `1/1` 底部分页条；
   - **纸质读书札记笔记流**：`全部笔记` 顶部收拢统计与导出/跨书矩阵入口至「更多操作」；支持按色标（重点 / 核心 / 概念 / 存疑）与时间顺序筛选，卡片内提供一键复制与色标直切，并移除四边黑框围栏与灰底矩形块，以 `3dp` 墨线标尺与眉批排版重塑摘录阅读体验。
2. **EPUB / PDF 墨水屏阅读舞台 10x 排版与操控升级**：
   - **印刷级眉脚与极简快捷条**：`ReaderView` 精细化页眉书名/章节信息及实时时钟，顶部 2px 边缘阅读进度线，快捷控制条展示实时字号读数（`A− 30 A+ | 行距 | 双栏 | 手写 | 伴读 | 前光 | 全刷`），全面切换纯黑白 E-Ink 光学色板；
   - **PDF 阅读与对比度控制台**：`PdfReaderView` 在快捷条内嵌 3 档扫描对比度循环（原版 / 加黑 / 漂白）、全宽页脚 folio 进度线及扁平 E-Ink 滑块，`TocList` 优化细线分隔与目录高亮标尺。
3. **工程契约与真机核验**：
   - 新增 Phase E–G 契约测试至 `test-ux-10x-contracts.mjs`，10 组原生/UX 回归测试合计 **130 项全部通过**；并通过 `check-release.mjs` 版本一致性校验。

### 2.8.3 核心演进：消除设置页导航锁死与统计/设置 10x 体验升级

1. **设置页 `settings_conflict` 自愈与切换防卡死根治**：
   - 补齐 `navigateBlocked` 全链路原生弹窗穿透（`nativePages.ts` → `NativePagesPlugin` → `NativeManagementHost` → `NativePagesController`），当后台围栏拦截跳转时立即在原生前景弹出核对恢复对话框，不再被不透明原生壳遮挡报错；
   - 解除设置页顶栏图标与更多菜单对「核对未保存设置 / 恢复」的隐藏限制，并在设置页打开时执行非阻塞后台状态核验与 `settingsGet` 新鲜快照渲染，`settings.ts` 补充 `readingMode.eink.*` 可重试恢复白名单；
   - `NativeSettingsPanel` 引入全路径规范快照同步（`syncPreferencesFromRaw`）与冲突自动重拉刷新（`handlePatchFailure`），切换服务商或连击开关不再触发 CAS 失步。
2. **原生设置页（`NativeSettingsPanel`）10x 操控升级**：
   - 新增跨分组实时设置搜索框（匹配中英文名称/分类/路径，支持页内直切与编辑）；
   - 左侧设置目录按钮实时展示两行摘要（如语言/外观/每日目标、E-Ink/GC16 间隔、字号/行距/翻页、AI 服务商与密钥状态）；
   - 阅读与声音分区新增 3 枚一键场景预设（`墨水屏专注`、`大字护眼`、`学术双栏`），并在「中英文混排实时校准沙盒」底部内置 `A−` / `A+` / `行距 −` / `行距 +` 实时直调。
3. **原生阅读统计页（`NativeStatsPanel`）10x 直观体验**：
   - 概览新增「目标达成 %」与「较昨日差值」徽章，支持 `15m / 30m / 45m / 60m` 一键目标预设，本周卡片增加周累计/达标率/日均汇总；
   - 趋势页新增 `全部 / 图书 / 论文` 内联切换胶囊、3 栏区间 KPI 卡片（含上期对比与活跃日均）及基于 E-Ink 前景条的书目/逐日比例条；年历页上方展示本月累计/活跃/达标三项汇总卡片。

### 2.8.2 核心演进：沉浸阅读心流、手写工作台与万卷书库操控 10x 升级

本版聚焦沉浸式连续阅读体验、Wacom 手写人体工学与大容量原生书库效率跃迁：

1. **沉浸阅读与连续导航体验**：
   - 新增有界多步非线形跳转历史（`ReadingJumpHistory`），EPUB/PDF 底栏内置 `↶` / `↷` 前后历史跳转；
   - EPUB 与 PDF 书内搜索跳转后保留悬浮步进条（`↑ / 当前序号 / ↓ / ×`），连续翻检命中无需反复开关抽屉；
   - 新增右上角直触书签角标、EPUB 快捷栏（行距循环与单双栏一键切换）及底部章节名/预计剩余时长脚标；
   - PDF 隐藏工具条时保留左下常驻微状态条（页码/进度/学术分栏/所属章节）、进度条拖拽大纲预览气泡、AI Markdown 划词卡片一键「存入本书笔记」及注释浮层内联高亮色彩切换。
2. **手写工作台打磨（`OnyxInkLayer`）**：
   - 新增工具条 `置顶 / 置底` 持久化停靠与原生禁区同步重算，新增 `隐迹 / 显迹` 一键切换，并将荧光笔半透参数同步至实时落笔预览路径。
3. **3,000+ 册原生书库与 BOOX 按键联动**：
   - 书架顶部新增「继续阅读」单步直达条（联动单遍 `lastReadBook` 摘要）与 `在读 / 想读 / 已读` 一键筛选胶囊；
   - 顶栏新增一键 `全刷`（GC16 清残影），物理翻页键/音量键接入 `NativeLibraryPanel.turnPage` 自动跨页，长按菜单支持继续阅读、详情直达与阅读状态快捷改标。

### 2.8.1 核心演进：全栈性能优化、BOOX 零闪烁阅读与 AI Markdown 笔记流

本版聚焦性能瓶颈突破、BOOX Carta 1200 交互重构与原生壳零闪动体验：

1. **SQLite WAL 引擎与书库查询加速**：
   - `CanonicalDatabase` 启用 `WAL`、`mmap_size=64MB`、`temp_store=MEMORY`、`cache_size` 等 PRAGMA，`NativeStatePlugin` 与 `NativeManagementDispatcher` 实现执行器级连接与 Repository 复用；
   - `libraryQuery` 引入 20k 上限反序列化规范化缓存，合并单遍分页与分面计数，增量扫描跳过未变化托管文件事务，首屏入口包从 `447.26 kB` 降至 `373.63 kB`（`modulepreload` 由 29 降至 14），Rust `fonts.rs`/`lib.rs` 阻塞 I/O 异步化。
2. **零闪烁翻页、高对比划线与手写引擎重构**：
   - EPUB 翻页保留旧节直至新节就绪并屏蔽 E-Ink 触摸拖拽，PDF 翻页离屏预绘、滚动节流并支持扫描白边自动裁切（`detectWhiteMarginBox`）与双栏学术论文 Z 字分块阅读；
   - `OnyxInkLayer` 实现 SVG Path 缓存、AABB 空间剪枝擦除（60 帧橡皮擦压测加速 **615x**）、Redo 重做栈与 `[细|中|粗]` 笔触预设；`MainActivity`/`OnyxSdkBridge` 异步化 EPD 调度并对 50ms 内重复 Regal 刷新去重。
3. **原生管理壳常驻体验与控台增强**：
   - `NativePagesController` 按路由保存/恢复滚动位置，从阅读器返回时保留旧偏好立即渲染并后台静默校验设置（消除“正在加载…”白屏闪动），封面解码上限提至 `420px` 且线程池采用 `DiscardOldestPolicy`；
   - 藏书页新增页码点击直跳、`+ 导入` 直达与「书单」快捷筛选（联动 `activeBooklistId`）；日常设置弹窗仅在异常恢复需求时显示「核对恢复」。
4. **EPUB/PDF E-Ink 快捷控制条与 AI Markdown 笔记闭环**：
   - 双阅读器统一 E-Ink 顶栏快捷控制条（全刷、前光预设与冷暖步进、字号/切白边/双栏、手写、伴读）与防抖 2 行划词浮条；
   - 新增 `aiMarkdown.ts` 零 DOM 白名单 HTML 消毒 Markdown 渲染器，AI 回复支持格式化排版、PDF 摘录折叠与「同步到当前第 M 页」+ 3 枚快捷提问胶囊，以及一键「存入本书笔记」。

### 2.7.0 核心演进：BOOX 原生 SDK 集成、手写持久化与藏书两行控台优化

本版在 2.6.0 基础上接入文石官方 SDK、闭环全端墨水屏体验审计项并收敛多端交互细节：

1. **BOOX 原生 SDK 集成与清单权限收敛**：
   - 引入 `onyxsdk-device:1.3.7`、`onyxsdk-pen:1.5.9` 与 `hiddenapibypass:4.3`，在 `OnyxSdkBridge` 实现真实机型探测、波形刷新调度与双色温前光并发锁控；
   - 通过 `prepare-android-project.mjs` 剥离高危传递权限，并清理 `AndroidManifest.xml` 中 `text/plain` `ACTION_SEND` 冗余声明。
2. **PDF 竖屏滚动与 Wacom 手写持久化**：
   - 解除 PDF 竖屏滚动锁并补齐 `scrollByScreen`、`onyxScribble` IndexedDB 缓存与撤销/清屏持久化；
   - 扩展 `backup.ts` 与 `boundedArchive.ts`，使书库归档支持 `OnyxInkStroke` 手写笔迹备份恢复及跨书 ID 重映射。
3. **藏书页两行控台精简与原生管理层加固**：
   - 在 `NativeLibraryPanel.kt` 与 `LibraryView.vue` 收敛筛选胶囊触发条件：选中第一行可见类别时仅保留两行控台（靠第一行高亮与 `全部` 重置），不再弹出第三行筛选胶囊；
   - 落地批量 SQL 查询与封面缓存、4 级黑白几何年历热力图、原生手册表格自动折行与英文 i18n 补齐。
4. **阅读交互与 EPD 调度统一**：
   - 统一 EPD 刷新波形编排与后台 WebView 动作静默化，移除平滑滚动并补齐点击热区、翻页手势、划词浮条、排版字号下限、`WakeLock` 与休眠封面生成。

### 2.6.0 核心演进：全端 E-Ink 体验与硬件深度治理闭环

本版在 2.5.0 基础上完成全量页面与 BOOX 硬件能力审计及工程闭环：

1. **BOOX 硬件真值探测与 UI 线程零竞态桥接**：
   - 收紧 `isBooxHardware()`、`readFrontLightSnapshot()` 与 `isEinkHardwareEnvironment()` 判定，杜绝非 BOOX 设备误开墨水屏或伪造冷暖双色温前光能力；
   - `MainActivity.InsetsBridge` 改用 `CountDownLatch` 同步 UI 线程调度，并锁定 `ReaderWindowState` 状态机，消除弹窗关闭或息屏唤醒后的 `TouchHelper` 电磁笔失灵与跨线程竞态。
2. **Native 壳层零残影弹窗与多视图加固**：
   - 抽提零动画（`setWindowAnimations(0)`）、零暗化遮罩（`setDimAmount(0f)`）、锐利直角与 `2dp` 高对比边框的 `NativeEinkDialog` 与 `NativeStatsSettingsDialog`；
   - 补齐统计热力图、设置预设模型弹窗 `subDialog`、手册 `NativeManualRenderer` GFM 表格与实时偏好失效通知，并放行原生弹窗 `DPAD_*` 焦点导航。
3. **EPUB / PDF 阅读器与双页手写批注增强**：
   - 引入 `EinkStreamAggregator` 聚合 AI 流式输出（单批 `>= 18` 字符或 `650ms` 节流并用 `Regal` 收尾）；解除音量键/方向键对 `scribbleEnabled` 的误绑定并在 TTS 播报期间自动让渡音量与媒体按键；
   - `OnyxInkLayer` 支持 PDF 双页跨栏落笔、滚动/缩放几何重同步、全浮层手写屏蔽与 Wacom 侧键橡皮擦；补齐 PDF 底栏拖拽、宽屏分栏停靠、`?loc=` 深链、EPUB 同节脚注浮卡/媒体缩放灯箱及 `PW-02` 选区草稿先行保护。
4. **外部打开存储根统一**：
   - 对齐 `externalOpen.ts`（`BaseDirectory.AppData`）与 `OnyxSdkBridge.kt`（`context.dataDir`），消除外部 PDF/EPUB 导入路径分裂。

### 2.5.0 核心演进：全页面电纸书体验审计、原生多视图交互与 BOOX 硬件深度联动

本版围绕 Android 原生管理层与 EPUB/PDF 阅读器执行了 P0–P2 全链路体验重构：

1. **P0 阅读心流与视觉硬伤清零**：
   - **EPUB 宽屏分屏伴读与底栏防裁切**：引入 `.reader-stage` 弹性工作区（宽屏右停靠挤压重排、窄屏底部半屏抽屉，toolbar `z-index: 20` 不再被侧栏遮挡）；墨水屏模式下优先启用整页分页并固化底部安全区 `typographyBottomInset`，彻底消除正文末行半截字问题；
   - **详情页 Markdown 排版与状态感知主按钮**：书籍详情简介接入紧凑版 `NativeManualRenderer` 渲染引擎；主操作按钮按阅读进度动态切换为 `开始阅读 / 继续阅读 / 再次阅读`；
   - **统计周条 7 等分与界面降噪**：阅读统计 `WeekStrip` 改造为水平 7 等分卡片条，彻底消除 4+3 折行；顶栏日常隐藏「核对恢复」图标（仅异常未决时显隐，同时保留更多菜单入口）；修复分类编辑器裸像素间距为 `dp`。
2. **P1 墨水屏原生交互范式升级**：
   - **藏书页 3 档视图与显式筛选条**：新增 `NativeBookGridLayout` 自适应网格布局，提供 `[列表 | 双列 | 封面网格]` 一键切换（封面网格挂载 E-Ink 防误触轻触过滤器）、中文拼音输入法 Composing 防闪烁防抖、可逐项关闭的已激活筛选胶囊与 `[清空筛选]`；
   - **笔记分享与设置行内直控**：统一全部笔记单行搜索框并接入 Android 原生 `ACTION_SEND` Markdown 分享；设置页为枚举项与整数步进项提供行内直接切换控件，并新增 **「墨水屏与硬件」** 独立设置专区（GC16 清残影间隔、立即全刷、冷暖前光预设与步进）；
   - **全管理页物理按键与反白微反馈**：原生管理页接入 `KEYCODE_VOLUME_UP/DOWN`（遵循设置开关）与方向键整屏翻页，全端统一 `< 30ms` 按压纯黑白反白反馈。
3. **P2 Android 原生与 BOOX 硬件深水区能力**：
   - **管理层 EPD 波形精准绑定**：`OnyxSdkBridge` 直接绑定 `NativePagesController.overlay` 为目标刷新视图并按 `GU` 波形调度；
   - **Wacom 手写平滑曲线与擦除实时预览**：`strokeToSvgPath` 升级二次贝塞尔平滑拟合，橡皮擦滑动时实时将被命中笔迹切换为虚线预览；
   - **系统词典直查、休眠封面生成与 PDF 对比度增强**：划词浮条集成 Android `ACTION_PROCESS_TEXT` 系统离线词典直查；开书后后台生成 `EX LIBRIS · PAGEWISE` 黑白高对比休眠封面图；PDF 版式控制台新增 `[原版对比度 | 扫描加黑 | 漂白去灰]` 3 档增强。

### 2.4.0 核心演进：全链路墨水屏残影消除、就近吸附交互与动态波形调度

本版深入遵循墨水屏双稳态零功耗与电泳粒子物理法则，完成了从视觉体验到硬件调度的三阶演进（P0–P2）：

1. **P0 体验底盘修复与选区高对比**：
   - 彻底修复各主题（深色、浅色、羊皮纸、护眼绿及墨水屏模式）与 PDF 选区渲染，彻底消除高对比/深色模式下的黑底黑字与纯黑块问题；
   - 废除物理墨水屏设备上的软件黑色半透明调暗遮罩，直接调控物理 LED 双色温前光；
   - 全局切断通用组件与外壳的过渡动画，消灭墨水屏高频黑白抖动与残影。
2. **P1 视觉重构与单手握持就近适配**：
   - 阅读器划词浮条（Highlight Bar）改造为基于选区几何包围盒动态计算的就近吸附气泡，单手握持触手可及；
   - 书籍详情页 Ex Libris 馆藏卡主次按钮视觉重构，主阅读动作与著录元数据补全入口层次分明。
3. **P2 深度硬件调度与文石波形联动**：
   - EPUB 与 PDF 翻页全面打通文石 `onyxEpd.notifyPageTurn()`，实现满 N 页硬件级自动全局闪黑消除残影；
   - 阅读进度条拖拽动态升降波形：滑动时切换为 DU/A2 极速无拖尾模式，松手后 180ms 自动恢复 Regal 高清无损呈现。
4. **统一双平面视觉语法与馆藏著录卡**：原生层新增 `pillBadge` 实体徽章，书籍详情页（`renderBook`）升级为双线 Ex Libris 馆藏档案卡（移除重复冗余的静态标签行），中图法索书号改为高对比度馆藏徽章，并同步补齐原生端前情提要、笔记导出与跨书对比对话框。
5. **PDF 阅读器顶栏认知减负与零合成闪烁浮层**：在顶栏版式控制台（`zoomMenu`）统一集成 `滚动/翻页` 及 `单页/双页/书籍视图`；彻底清除阅读器外围抽屉与浮层的 `backdrop-filter: blur` 高斯模糊与弥散阴影，杜绝离屏帧缓冲合成闪烁。
6. **在读页 7 段分段控制器主次解耦与原生设置原位切换**：将高频主工作流与归档流解耦，原生设置行提供 `● 开启 / ○ 关闭` 1 步原位切换；引入墨水屏静态线框骨架屏（Static Wireframe Skeleton），消除异步重排跳动。

### 2.1.0 核心演进：全系统视觉降噪、零位移渲染与排印深度重构

本版在 2.0.0 墨水屏原生化的基础上，针对真机物理呈现与复杂书籍排印做出了全方位的视觉降噪与体验升维：

1. **消除 N+1 异步列表跳变（Zero-CLS Instant Hydration）**：彻底重构藏书与在读列表加载流，分页查询直出等高完整卡片，规避了逐行替换导致的严重版面跳动（Layout Shift）与墨水屏连续全刷残影；同时清洗劣质元数据中的公元 101 年或 1970 年等无效时间戳与原始 ISO 字符串。
2. **原生 Markdown 简介格式化解析**：书籍详情页「简介」内建轻量化语法渲染器，将 AI 生成或导入摘要中的 `#` 标题、`**加粗**` 重点与列表符直接转为思源宋体加粗和层次分明的印刷版式，消除源码字符裸露。
3. **正文阅读器视口防截断与底部避让**：校准 Foliate 渲染容器的底部安全内边距（`typographyBottomInset` 保底扩充），彻底解决呼出底栏或滚动翻页时正文最后一行文字被拦腰裁切的物理缺陷。
4. **AI 伴读一键预设胶囊**：阅读助手侧栏空状态新增「提炼本页核心论点」、「梳理当前论证脉络」、「解析本页核心概念」三个高对比度实体按键，支持免打字、单手快速发起深度随页理解。
5. **工程控件静默收敛（De-cluttering）**：将常驻主界面的「核对设置提交 / 恢复」与「返回设置目录」等调试级通栏大按钮收纳为异常时才触发的自适应横幅，主界面视觉重心全面归还阅读内容。
6. **书籍详情与笔记动线重塑**：详情页重构为「简介与分类优先」阅读动线，操作按键紧凑同行排列；「全部笔记」按书分组卡片内直接预览最新高亮金句与想法，无需逐层点击深入。
7. **发丝分割线与设置双栏对齐**：列表卡片外框降噪为 1dp 细线，设置页每行增设发丝分割线（Hairline Rule），优化 10.3 英寸大屏扫视引导。

### 2.0.0 核心演进：全系统 E-ink 典藏级排印与交互重构

本版在保持 100% 既有功能与存储安全边界的前提下，全面升级为针对 300 PPI Carta 墨水屏物理特性的专属设计体系：

1. **16 级安全灰阶色板 (Carta Grayscale Palette)**：定义纯白纸面（`#FFFFFF`）、装裱浅灰（`#EEEEEE`）、轻选中灰（`#DDDDDD`）、发丝分割线（`#BBBBBB`）、次级辅助灰（`#777777`）、次要元数据（`#444444`）、正文浓墨（`#111111`）与纯黑印墨（`#000000`）。严格基于 4-bit 硬件色阶（`0x11` 步进）取值，彻底移除彩色半透明遮罩与微透明模糊，杜绝 GPU 抖动算法导致的网点麻点（Dithering Artifacts）。
2. **装裱式封面规制 (Archival Cover Plate)**：书架与在读列表封面统一规制为 3:4 经典开本比例，外围包裹纯黑细线并衬以 3dp `#EEEEEE` 浅灰衬纸装裱槽，彻底解决浅色/纯白封面融入背景或深色封面发乌的缺陷。
3. **人文衬线排印与十维索书码 (Editorial Typography & Call-Numbers)**：全系统页面标题、书名、章节标题与引文长文本升级为思源宋体粗体（`Typeface.SERIF, Typeface.BOLD`）；学科分类全面支持中西文十维索书码规范（如 `文学与语言 [LIT]`、`计算机与AI [CSI]`），数字、日期与进度强制启用等宽对齐（`tnum`）。
4. **单层平铺在读工作台 (Single-Deck Reading Queue)**：彻底消除双层嵌套 Tab，移除冗余的独立「书目」切换盒，将「推荐」作为第 7 态自然顺延至「弃读」右侧，形成 `在读 → 最近阅读 → 想读 → 暂缓 → 已读 → 弃读 → 推荐` 单层无缝切换轴；在读队列首位自动升级为双线装裱的「焦点在读主翻台（Hero Active Session）」。
5. **精装书口进度刻度规 (Fore-edge Gauge)**：详情页、在读页与书籍排行榜全面启用仿实体书切口刻度尺，内嵌 `25% / 50% / 75%` 垂直微刻度线，以实心黑块已读、纸质底色未读与等宽数字展示沉浸厚度手感。
6. **纯净度量看板与 4 宫格里程碑 (Archival Ledger & Milestones)**：阅读统计页面彻底移除视觉杂质按钮（「如何计时」与「核对恢复」隐式保留底层恢复安全契约），顶层视觉重心完整归还 `[概览 | 趋势 | 年历]` 主导航；里程碑全面升级为 2×2 规整指标卡（累计时长、活跃天数、最长连续、单日最长/读得最久）；零数据状态统一为 `INDEX // EMPTY LEDGER` 双线藏书票卡片与雕版尾花。
7. **中英文混排实时校准沙盒 (Live Typography Sandbox)**：设置页阅读排版专区首屏常驻高保真中英混排样张（*“在现代数字阅读 (Digital Typography) 中……”*），直观实时映射字号（13~24px）、行高倍率（1.3~2.2x）与盘古自动间距（CJK-Latin Spacing），无需反复进出正文即可直观调校。
8. **沉浸式阅读器与 AI 伴读硬边框规制 (Zero-Ghosting Canvas & E-Ink Companion)**：全局注入 `.pagewise-eink .bar`、`.fs-exit` 与 `.dj-card` 墨水屏规范，禁用弥散阴影与高斯模糊；伴读卡片与阅读助手采用 2px 纯黑直角实线外框配 3dp 垂直引文描边，彻底消除文石 Regal/Normal 模式下的灰阶残影。
9. **书籍详情著录与推荐链路重构**：顶部著录区统一规范为 `作者 · 出版时间` 紧随 `书名` 之后，移除冗余的监控文件夹提示条；推荐卡片统一为 `书名 · 作者` 与 `来源 → 推荐理由` 连贯链条。
10. **硬朗直角与零动画响应**：全局控件圆角收敛为 0dp 直角与 2dp 典藏微倒角，动效时长锁定为 0ms，彻底消除所有引起墨水屏残影的平滑补间。

## 功能范围

- **原生管理页**：藏书、正在阅读、书籍详情、全部笔记、阅读统计、设置、使用手册全部基于 Android 原生 View 与受控布局，避免 WebView 渲染延迟。
- **书库管理**：授权目录监测（SAF）、原生书目与封面提取、分类/书架管理、复合高级筛选、分页翻阅及批量多选管理。
- **正文阅读**：支持 EPUB、MOBI、PDF、TXT、Markdown 原生解析与阅读，包含目录（TOC / Smart TOC）、版式调节、阅读进度记忆（CFI / 页码）、全文检索与划线批注。
- **书籍简介与二级著录补全 (AI & Open Catalog CAS)**：支持并发查询 OpenLibrary、Google Books、豆瓣读书公开书目与 AI 著录推理补全；按最小书目信息请求 AI 生成简介或元数据，显式确认后以快照 CAS 原子写入，不发送正文或批注。
- **AI 原生阅读管理 (P0–P2)**：覆盖断点前情提要（Catch-up）、单书批注聚类综述与带 CFI 锚点的 Markdown 导出、跨书观点对比矩阵（Dialectical Matrix）以及本地藏书主题阅读路径规划（Syllabus Builder）。
- **本地馆藏推荐**：在正在阅读、书籍详情及书末展示相关书籍推荐，基于本地分类、主题与作者匹配，不依赖外部向量服务。
- **阅读度量与年历**：概览看板、阅读时长趋势直方图、4 级黑白几何年历热力图，保留精确到秒的本地阅读流水账。
- **伴读与助手**：章节理解、选段提问、分层阅读；支持 OpenAI、DeepSeek、Gemini、OpenRouter 等用户自有 API 端点。
- **BOOX 硬件桥接**：深度适配文石硬件翻页按键、墨水屏局部/全局刷新、手掌防误触与前光调控。

## 架构与数据

| 层级 | 主要实现 | 职责 |
|---|---|---|
| 原生管理界面 | Kotlin、Android Views | 藏书管理、阅读状态流转、详情卡片、笔记归档与设置控制 |
| 正文阅读与排版服务 | Vue 3、TypeScript、Vite、foliate-js | EPUB/PDF 正文渲染、双语混排、阅读器视窗与排版预设 |
| 应用容器与本地桥接 | Tauri 2、Rust、NDK aarch64 | Android 平台生命周期、底层 SQLite、文件 I/O 与安全 IPC |
| 存储与系统能力 | SQLite (`pagewise.db`)、Android SAF、Onyx SDK 桥接 | 统一本地数据库、只读目录监测、TTS / MediaSession 调度 |

### 项目结构

```text
Pagewise/
├── readme.md                   # 项目总说明
├── docs/                       # 架构设计与通用开发指南
│   ├── pagewise_ui_ux_design_specification_v2_1.md # 墨水屏 UI/UX 设计规范
│   ├── deployment.md           # 部署与签名全流程
│   ├── device-admission.md     # 真机准入检查项
│   ├── deployment-1.9-status.md# 1.9.0 基线回执
│   └── archive/                # 历史版本部署与修复归档
│       ├── deployments/        # 1.1 ~ 1.8 部署回执
│       ├── historical-fixes/   # 历史现场修复与临时审计
│       └── upstream-plans/     # 上游云端旧方案归档
└── reader/
    ├── package.json            # 前端依赖与 Android 构建脚本
    ├── src/                    # Vue 界面、服务与样式
    ├── src-tauri/
    │   ├── src/                # Rust 命令与容器逻辑
    │   ├── android/            # 受管 Kotlin 模板与原生 Views
    │   ├── gen/android/        # 本地生成的 Android Gradle 工程
    │   ├── Cargo.toml
    │   └── tauri.conf.json
    └── scripts/                # 准备、构建检查与测试套件
        └── archive/            # 历史过渡验证脚本归档
```

## 开发与构建

### 依赖环境
- Node.js (>= 20)、npm
- Rust (>= 1.87) 及 Android 交叉编译目标：`rustup target add aarch64-linux-android`
- OpenJDK 21 (推荐 Microsoft Build of OpenJDK 21)
- Android SDK (API 36, Build-Tools 36.0.0) 及 Android NDK (`28.2.13676358` / `30.0.16248370`)
- LLVM-MinGW 工具链 (Windows 平台下用于 proc-macro 与本地工具链接)

### 构建命令

```bash
cd reader
npm ci

# 前端构建检查
npm run build

# 准备原生模板、版本属性及两版名称
npm run android:prepare

# 构建 Debug 与 Release APK
npm run android:build
npm run android:build:release
```

编译产物生成于：
- `reader/src-tauri/gen/android/app/build/outputs/apk/arm64/release/app-arm64-release.apk`
- `reader/src-tauri/gen/android/app/build/outputs/apk/arm64/debug/app-arm64-debug.apk`
（当触发全架构打包时，通用 APK 生成于同级 `universal/` 目录）

### 侧载部署至 BOOX 设备

```bash
adb install -r <app-arm64-release.apk>
adb install -r <app-arm64-debug.apk>

# 若受 BOOX 系统冻结策略影响，可显式启用：
adb shell pm enable io.pagewise.reader
adb shell pm enable io.pagewise.reader.debug
```

## 隐私与安全

知页为纯本地优先的单机离线阅读器。所有藏书文件、阅读进度、笔记和统计数据均持久化在设备本地 SQLite 数据库或用户指定的监控目录中。启用 AI 功能时，仅发送用户明确选中的书目信息或选段文本至用户配置的私有 API 端点，本地密钥与书库绝不外传。

项目仓库：[shawnshi/Pagewise](https://github.com/shawnshi/Pagewise)。
