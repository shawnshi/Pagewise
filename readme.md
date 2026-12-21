<p align="center">
  <img src="reader/public/pagewise-logo.png" width="160" alt="知页阅读器 · Pagewise 项目 Logo">
</p>

# 知页阅读器 · Pagewise

面向文石（Onyx BOOX）Android 墨水屏设备的本地优先（Local-First）电子书与论文阅读器。当前版本为 **2.8.5**（`versionCode 2008005`），专为 BOOX Android 调优；浏览器仅用于前端组件开发与单元测试，不提供桌面、iOS 或 PWA 发行版。

---

## 发行版与校验（v2.8.5）

已在 **BOOX Note X3 Pro（Android API 32, Carta 1200）** 完成双包静态准入、保留用户数据覆盖安装（`adb install -r`），以及 Release 版阅读统计、全应用极简纸感界面的逐屏核验与 EPUB 底部留白实测复核：

| 变体 | 桌面显示名称 | 包名 | 大小 / Bytes | 下载地址 |
|---|---|---|---|---|
| Release | 知页 | `io.pagewise.reader` | `92,012,911` | [Pagewise-2.8.5-release.apk](https://github.com/shawnshi/Pagewise/releases/download/v2.8.5/Pagewise-2.8.5-release.apk) |
| Debug | 知页 2.8.5 测试版 | `io.pagewise.reader.debug` | `361,738,361` | [Pagewise-2.8.5-debug.apk](https://github.com/shawnshi/Pagewise/releases/download/v2.8.5/Pagewise-2.8.5-debug.apk) |

- **Release APK SHA-256**：`760eb68cdff37003c610c5f77d036e3f63988a3e937454e2c8f03865ff13e4b3`
- **Debug APK SHA-256**：`d115ea83a421e45c605413ee388b48fada318da36a7517b116737b6bc5a5621c`
- **固定签名证书 SHA-256**：`2eb3f344cefb863cf1481cf643a200315fd7e26970f594dc7442b03a5272fa44`（`arm64-v8a`，`minSdk 24 / targetSdk 36`）

### 最新 `main` 构建与 NoteX3Pro 实测（2026-12-21，3,022 册真实书库）

以下为当前 `main` 分支本地重建产物在 **BOOX Note X3 Pro（Android 12, `9D7BC516`）** 原位覆盖安装后的实测结果（保留用户数据，未覆盖上方已发布的 `v2.8.5` GitHub Release 附件）：

| 产物 | 12-08 基线 | 最新实测 | 变化 | 本地产物 SHA-256 |
|---|---|---|---|---|
| `libpagewise_lib.so`（arm64 release） | `76,658,320` B（73.10 MiB） | `19,377,992` B（18.48 MiB） | **-74.7%** | — |
| `app-arm64-release.apk`（R8 压缩） | `92,012,911` B（87.75 MiB） | `29,454,896` B（28.09 MiB） | **-68.0%** | `b8d53cd81416f11a3d7fba0907323bb70857e2be38aadb239d6a2cccfa2d8b33` |
| `app-arm64-debug.apk` | `361,738,361` B（344.98 MiB） | `101,458,512` B（96.76 MiB） | **-72.0%** | `75471dac721383ff17f89b82c61e85c942169c900e4d75cf9fd3eada2cacb8dd` |

- **冷启动与运行状态**：Release 原生冷启动 `TotalTime: 557 ms`（`WaitTime: 571 ms`，`RecyclerView=1`，零崩溃、零 R8 异常、零 `JSONException`、零 `native_pages_not_ready`、零字体 404）；Debug 冷启动 `TotalTime: 1313 ms`，5/5 底部标签 `ErrCount=0`；APK 内 `pdfium_so_count=0`、`cjk_font_count=0`。

---

## 设计体系：极简纸感（Editorial Paper & Ink）

- **16 级 Carta 安全灰阶与双场对比**：基于硬件 4-bit 灰阶步进定义纯白纸面与浓墨正文色板，禁用弥散阴影、高斯模糊与透明遮罩，避免 GPU 抖动网格与残影。
- **零动画响应与文石波形联动**：全局关闭过渡动画，翻页按设置阈值触发文石 `GC16` 全刷清残影，进度条拖拽时切入 `DU/A2` 极速波形并在松手后恢复 `Regal` 高清刷新。
- **无框排印与发丝分割线**：主次导航收敛为基线下划线页签与单行控制导轨；列表、详情著录与设置分区采用 `1dp` 发丝线与 `3dp` 左侧墨线标尺，去除多重套框堆叠。
- **装裱式封面与直角弹窗**：藏书封面保持 `3:4` 经典比例配浅灰衬纸装裱槽；原生弹窗采用 `0` 动画、`0` 暗化遮罩与 `2dp` 高对比硬边框。

---

## 核心能力

### 1. Android 原生管理壳层
- **七大原生主视图**：藏书、正在阅读、书籍详情、全部笔记、阅读统计、设置与离线使用手册均基于 Kotlin 原生 View 与 SQLite `WAL` 查询构建，规避 WebView 壳层白屏与重排跳动。
- **书库列表与单手控台**：支持列表 / 双列 / 封面网格 3 档切换、中文拼音输入法防闪烁检索、多维复合筛选、实体音量键/方向键跨页及长按快捷改标。

### 2. EPUB / PDF 正文阅读与 Wacom 手写
- **EPUB / 流式阅读引擎**：基于 `foliate-js` 支持 EPUB、MOBI、AZW/AZW3、FB2、TXT、HTML、Markdown 解析；内置中英混排自动间距、自定义字体注入、跨章连续滚动、跳转历史栈（`↶` / `↷`）、悬浮搜索步进条、右上角书签与底部进度细线；分页模式下页脚贴边排布并通过 `orphans/widows: 1` 消除段末踢行导致的底部大块空洞。
- **PDF 精读与双渲染器**：支持 `MuPDF` / `PDFium` 切换、单页/对页/连续滚动、扫描白边自动裁切（`detectWhiteMarginBox`）、3 档扫描对比度（原版 / 加黑 / 漂白）、学术双栏 Z 字分块与常驻微状态条。
- **电磁笔原笔迹批注**：集成文石 `onyxsdk-pen` 与 `OnyxInkLayer`，支持二次贝塞尔平滑拟合、AABB 空间剪枝擦除与虚线预览、SVG Path 缓存、`[细 | 中 | 粗]` 笔触切换及笔迹持久化。

### 3. 书库治理与 AI 阅读工作流
- **本地存储与著录体系**：支持 Android SAF 授权目录只读监测、中图法十维分类与索书号生成；二级著录补全并发检索 OpenLibrary、Google Books、豆瓣读书公开书目，并在显式确认后以快照 CAS 原子写入（不上传正文与批注）。
- **AI 阅读辅助与本地推荐**：内置断点前情提要、单书批注聚类与带 CFI 锚点的 Markdown 导出、跨书观点对比矩阵、主题阅读路径规划，以及基于本地分类和作者匹配的馆藏推荐；支持 OpenAI、DeepSeek、Gemini、OpenRouter 等用户自有 API 端点。

### 4. 听书、硬件桥接与数据备份
- **朗读与媒体控制**：支持 Android 系统 TTS 与在线神经音色，集成 `MediaSession` 锁屏控制及音量键让渡策略。
- **BOOX 硬件集成**：支持 `onyxsdk-device` 机型真值探测、冷暖双色温前光并发调节与休眠高对比封面图生成；支持含 `OnyxInkStroke` 笔迹的本地归档导出与恢复。

---

## v2.8.5 关键更新与版本脉络

### 最新 `main` 架构与性能更新（D1 + D2 + D3）
1. **D1（移除 `pdfiumandroid`）**：新增纯 JVM 有界 PDF Info/XMP 解析器 `NativePdfInfoParser.kt` 替代 `io.legere:pdfiumandroid`，封面渲染保留平台 `PdfRenderer`，APK 内零 `pdfium` `.so`。
2. **D2（双层字体架构）**：保留 4 个拉丁可变 WOFF2 随包内置（`dist/fonts/` 共 `1,801,510` 字节 / `1.718 MiB`）；3 个大型 CJK WOFF2（`45,364,568` 字节）迁至 `reader/font-packs/cjk/`，通过 `cjkFontPacks.ts` 支持离线导入与 SHA-256 校验，未安装时 `fonts.css` 以零 404 `local(...)` 回退系统字体。
3. **D3（`RecyclerView` 与原生冷启动）**：新增 `NativeRecyclerList.kt`（`ListAdapter` + `DiffUtil`、`itemAnimator = null`）接入书架、笔记与目录；`MainActivity` / `NativeManagementHost` / `NativePagesPlugin` 解耦 WebView `ready`，实现原生冷启动与 `pendingWebNavigation` 路由回放（依赖离线固定为本地缓存的 `androidx.recyclerview:recyclerview:1.2.1`）。
4. **全栈 UI/交互与性能加固**：`paginator.js` 新增 `batchAttributes()` 属性合批与不变短路；PDF Worker 低分辨率 `detectCrop` 消除主线程 GPU 回读并补齐链接缓存；手写层改用 `shallowRef` 与线段级/中点插值橡皮擦；夜间深色统一 `#181818`、48dp 触控热区与 `< 132mm` 窄屏双栏防挤压；SQLite 增加复合索引与 `mmap_size=32MB`；Rust `[profile.release]` 启用 `opt-level = "s"`、`lto = "thin"`、`codegen-units = 1`、`strip = true`。

### v2.8.5 重点交付
1. **阅读统计可视化重塑**：`NativeStatsPanel` 与 `NativeStatsSettingsUi` 落地 `editorialMetricHero`、无框分栏 KPI 单元、7 日等宽竖条节奏图、带网格参考线的 `DailyBars` 柱状图与全宽自适应 `YearHeatmap` 年历月格。
2. **全应用极简纸感 UI/交互统一**：完成原生设置、书籍详情、馆藏推荐、离线手册及 Web 排版/伴读面板纸感化改造，统一单行导轨、左墨线导览与无阴影 E-Ink 控件；同步修复 `NativeActionFlow` 行宽膨胀与垂直居中缺陷。
3. **EPUB 底部留白收敛**：取消分页模式外层 `.content` 的 `56px` 额外底距并收紧未校准分页 `margin`（平板 `34–36px` / 手机 `28px`），放开 `foliate-js` 默认 `1440px` `max-block-size` 限制，设置 `#footer` 贴底并在工具栏展开时自动隐藏，同时声明 `orphans: 1; widows: 1` 消除踢行空洞。

### 近期版本里程碑

| 版本 | 主题 | 核心交付 |
|---|---|---|
| `v2.8.5` | 统计可视化与全应用纸感统一 | 阅读统计重塑、全端极简纸感重构、EPUB 底部留白与孤寡行修复 |
| `v2.8.4` | 阅读/书库/笔记极简纸感 | 去方框标签、单行细线导轨、笔记 `3dp` 眉批流与 EPUB/PDF 纯黑白舞台 |
| `v2.8.3` | 设置冲突自愈与统计交互 | `settings_conflict` 原生穿透恢复、跨分组检索、设置预设与统计对比卡 |
| `v2.8.2` | 沉浸心流与大容量书库 | 跳转历史栈、悬浮搜词步进、手写工具条停靠、3,000+ 册物理翻页键联动 |
| `v2.8.1` | 全栈性能与零闪烁翻页 | SQLite `WAL`、20k 书库查询缓存、橡皮擦 615x 加速、AI Markdown 笔记流 |
| `v2.7.0` | BOOX SDK 与手写持久化 | `onyxsdk-device`/`pen` 接入、PDF 滚动与笔迹备份恢复、权限收敛 |
| `v2.5.0–2.6.0` | 全页面审计与硬件治理 | UI 线程无竞态桥接、零动画弹窗、3 档书库网格、双栏伴读与对比度增强 |
| `v2.0.0–2.4.0` | 原生纸感基座与著录体系 | `16` 级灰阶色板、`pagewise.db` 迁移、两层元数据补全与 AI 阅读管理 |

---

## 架构与项目结构

| 层级 | 技术栈 | 职责 |
|---|---|---|
| 原生管理界面 | Kotlin、Android Views | 藏书、正在阅读、详情、笔记、统计、设置、手册及原生弹窗 |
| 正文阅读与排版 | Vue 3、TypeScript、Vite、`foliate-js`、`MuPDF` / `PDFium` | EPUB/PDF 渲染、中英混排、选词批注与伴读交互 |
| 容器与本地核心 | Tauri 2、Rust、Android NDK (`aarch64`) | 生命周期管理、文件 I/O、安全 IPC 与只读目录桥接 |
| 持久化与硬件桥接 | SQLite (`pagewise.db`)、Android SAF、`Onyx SDK` | 统一本地库、权限持久化、EPD 波形调度、前光与 TTS 控台 |

```text
Pagewise/
├── readme.md                       # 项目说明与发版摘要
├── LICENSE                         # AGPL-3.0-or-later 开源许可
├── Pagewise_menu_icons/            # 菜单图标规范与矢量源
├── docs/                           # 架构、部署与 UI/UX 设计文档
│   ├── pagewise_ui_ux_design_specification_v2_1.md
│   ├── deployment.md               # Android 单机签名与部署规范
│   ├── device-admission.md         # 真机准入检查规范
│   └── archive/                    # 历史发版回执与归档记录
├── scripts/                        # 真机与 APK 准入 PowerShell 脚本
├── tests/                          # PowerShell 准入测试集
└── reader/
    ├── package.json                # 前端依赖与构建/测试脚本
    ├── font-packs/
    │   └── cjk/                    # 可选离线 CJK WOFF2 字体包（SHA-256 校验）
    ├── src/                        # Vue 页面、排版/AI/阅读核心服务与样式
    ├── src-tauri/
    │   ├── src/                    # Rust 命令与字体/容器桥接
    │   ├── android/                # 受管 Kotlin 原生视图与硬件桥接模板
    │   └── gen/android/            # 本地生成的 Android Gradle 工程
    └── scripts/                    # 原生模板准备、发版检查与全量契约测试
```

---

## 开发、构建与侧载部署

### 依赖环境
- Node.js (`>= 20`) 与 npm
- Rust (`>= 1.87`) 及目标平台：`rustup target add aarch64-linux-android`
- OpenJDK 21（推荐 Microsoft Build of OpenJDK 21）
- Android SDK（API 36, Build-Tools `36.0.0`）与 Android NDK（`28.2.13676358`）
- Windows 宿主构建环境需配置 LLVM-MinGW 工具链

### 构建与校验命令

```bash
cd reader
npm ci

# 前端类型检查与生产构建
npm run build

# 生成原生工程模板、应用变体名与版本属性
npm run android:prepare

# 构建 Debug 与 Release ARM64 APK
npm run android:build
npm run android:build:release

# 版本一致性与契约检查
npm run check:release
node --experimental-strip-types --test scripts/test-ux-10x-contracts.mjs
node --experimental-strip-types --test scripts/test-world-class-100x-contracts.mjs
```

Windows 下若未开启开发者模式（无符号链接权限导致 `tauri android build` 末尾符号链接失败），可在编译出 `src-tauri/target/aarch64-linux-android/{release,debug}/libpagewise_lib.so` 后，将其拷贝至 `src-tauri/gen/android/app/src/main/jniLibs/arm64-v8a/libpagewise_lib.so`，再于 `reader/src-tauri/gen/android` 执行 `.\gradlew.bat :app:assembleArm64Release` 或 `:app:assembleArm64Debug`。

### 准入校验与 BOOX 侧载

```powershell
# 设备与 APK 静态准入（PowerShell 7）
pwsh -NoProfile -ExecutionPolicy Bypass -File scripts/Test-NoteX3Pro.ps1
pwsh -NoProfile -ExecutionPolicy Bypass -File scripts/Test-ReaderApk.ps1 `
  -ApkPath reader/src-tauri/gen/android/app/build/outputs/apk/arm64/release/app-arm64-release.apk `
  -BuildKind Release -CertificateSha256 2eb3f344cefb863cf1481cf643a200315fd7e26970f594dc7442b03a5272fa44
```

```bash
# 保留用户数据覆盖安装（切勿先卸载）
adb install -r reader/src-tauri/gen/android/app/build/outputs/apk/arm64/release/app-arm64-release.apk
adb install -r reader/src-tauri/gen/android/app/build/outputs/apk/arm64/debug/app-arm64-debug.apk

# 若受 BOOX 系统冻结策略限制，可显式启用
adb shell pm enable io.pagewise.reader
adb shell pm enable io.pagewise.reader.debug
```

---

## 隐私、安全与许可

知页为本地优先的离线阅读器：书库索引、阅读进度、批注、Wacom 手写笔迹与统计流水账均持久化于设备本地 `pagewise.db` 与用户授权目录。启用 AI 伴读或在线书目补全时，仅向用户明确配置的端点发送当前所选书目或文本片段，本地密钥与书库数据绝不外传。

本项目基于 **AGPL-3.0-or-later** 许可开源，源码仓库：[shawnshi/Pagewise](https://github.com/shawnshi/Pagewise)。
