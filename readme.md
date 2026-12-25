<p align="center">
  <img src="reader/public/pagewise-logo.png" width="160" alt="知页阅读器 · Pagewise 项目 Logo">
</p>

# 知页阅读器 · Pagewise

面向文石（Onyx BOOX）Android 墨水屏设备的本地优先（Local-First）电子书与论文阅读器。当前版本为 **2.8.5**（`versionCode 2008005`），专为 BOOX Android 调优；浏览器仅用于前端组件开发与单元测试，不提供桌面、iOS 或 PWA 发行版。

---

## 发行版与校验（v2.8.5）

已在 **BOOX Note X3 Pro（Android API 32, Carta 1200, `9D7BC516`）** 完成静态准入、保留用户数据原位覆盖安装（`adb install -r -d`）、冷启动与双栏设置/阅读页逐屏视觉核验，以及大文件零拷贝流式读取与系统 TTS 专项延迟计时：

| 变体 | 桌面显示名称 | 包名 | 大小 / Bytes | 下载地址 |
|---|---|---|---|---|
| Release | 知页 | `io.pagewise.reader` | `27,644,528`（26.36 MiB） | [Pagewise-2.8.5-release.apk](https://github.com/shawnshi/Pagewise/releases/download/v2.8.5/Pagewise-2.8.5-release.apk) |
| Checksum | SHA-256 校验文件 | — | `93` | [Pagewise-2.8.5-release.apk.sha256](https://github.com/shawnshi/Pagewise/releases/download/v2.8.5/Pagewise-2.8.5-release.apk.sha256) |

- **Release APK SHA-256**：`b8ca75b7a42c5bbae746f79643b1889cff9a03384420fdef73952f992b0faa2f`
- **固定签名证书 SHA-256**：`2eb3f344cefb863cf1481cf643a200315fd7e26970f594dc7442b03a5272fa44`（`arm64-v8a`，`minSdk 24 / targetSdk 36`）
- **Debug APK**：仅用于本地 ADB / CDP 调试与真机性能采样，不随 GitHub Release 分发。

### NoteX3Pro 实测基线（2026-12-25，3,027 册真实书库）

| 产物 | 12-08 基线 | 12-21 基线 | 最新实测（Route P1） | 较 12-08 / 12-21 变化 |
|---|---|---|---|---|
| `libpagewise_lib.so`（arm64 release，含 `tauri/custom-protocol` 内嵌 `dist/`） | `76,658,320` B（73.10 MiB） | `19,377,992` B（18.48 MiB） | `17,533,248` B（16.72 MiB） | **-77.1%** / **-9.5%** |
| `app-arm64-release.apk`（R8 压缩） | `92,012,911` B（87.75 MiB） | `29,454,896` B（28.09 MiB） | `27,644,528` B（26.36 MiB） | **-70.0%** / **-6.1%** |

- **冷启动与稳定性（Release `io.pagewise.reader`）**：连续 3 次冷启动 `TotalTime` 为 `495 ms` / `500 ms` / `565 ms`（**中位数 `500 ms`**，`WaitTime`：`500 / 514 / 573 ms`）；Build #4 冷启动 `577 ms`；`TOTAL PSS: 245,003 KB`（`Native Heap: 49,448 KB`，`Graphics: 54,984 KB`，`Views: 260`，`WebViews: 1`）。零崩溃、零 ANR、零 `native_pages_not_ready`、零字体回退横幅；APK 内零 `pdfium*.wasm` / `pdfium*.so`、零内嵌大型 CJK 字体包。
- **专项真机延迟（同源 v3.0 代码 Debug CDP 实测）**：
  - **大 EPUB 零拷贝流式切片（`pagewise-book://` `?offset=&length=`，6/6 真实 EPUB，4.58–24.94 MB）**：`HEAD` `17.2–28.4 ms`；并发 `256 KiB` 头部 + `64 KiB` 尾部（全部验证含 ZIP EOCD）`167.6–282.1 ms`；O(1) SHA-256 指纹 `146.6–172.6 ms`；0 次 `Failed to fetch`。
  - **单引擎 MuPDF Worker**：真实 272 页 PDF《新古文观止》（`1.60 MB`，SAF）整本读取 `568.2 ms`、冷开解析 `1,201.7 ms`、首屏渲染 `184.2 ms`、热翻页 `1224×1584` **p50 `13.8 ms` / p95 `19.6 ms`**；100 页可检索 PDF `meta` `16.9 ms`、`textModel` `29.8 ms`、100 页全文检索 `344.8 ms`。
  - **Android 系统 TTS（`NativeSpeechService`，5 个离线中文音色 + 4 个网络音色）**：`begin` `69.2 ms`，`append` 累计 `74.5 ms`，`commit` 累计 `102.7 ms`，`resume → playing` 冷绑定累计 `640.0 ms`。
  - **跨库检索与 AI 制品落库（`native_library_command`）**：`searchKnowledge`（3,030 册）`41.6 ms`；`aiArtifactSave` / `List` / `Delete` SQLite 全链路往返通过。

---

## 设计体系：极简纸感（Editorial Paper & Ink）

- **16 级 Carta 安全灰阶与双场对比**：基于硬件 4-bit 灰阶步进定义纯白纸面与浓墨正文色板；禁用弥散阴影、高斯模糊与透明 `rgba` 遮罩（`--overlay: transparent`），避免 GPU 抖动网格与残影。
- **零动画响应与亚 25ms 局刷联动**：全局关闭过渡动画，点击热区支持 `pulseEpdDirtyRect` 局刷，弹窗关闭后即时触发 `Regal` 高清全刷；翻页按设置阈值触发 `GC16` 清残影，进度条拖拽切入 `DU/A2` 极速波形。
- **无框排印与发丝分割线**：主次导航收敛为基线下划线页签与单行控制导轨；列表、详情著录与 `640dp` 双栏设置页采用 `1dp` 发丝线与 `3dp` 左侧墨线标尺，去除多重套框堆叠。
- **装裱式封面与直角弹窗**：藏书封面经 `NativeEinkCoverPipeline` 生成 16 灰阶 Atkinson 抖动图并保持 `3:4` 经典比例；原生弹窗采用 `0` 动画、`0` 暗化遮罩与 `2dp` 高对比硬边框。

---

## 核心能力

### 1. Android 原生管理壳层
- **七大原生主视图**：藏书、正在阅读、书籍详情、全部笔记、阅读统计、设置（`640dp` 宽屏双栏目录 + 前光仪表原位刷新）与离线使用手册均基于 Kotlin 原生 View 与 SQLite `WAL` 构建，规避 WebView 壳层白屏与重排跳动。
- **虚拟化列表与单手控台**：基于 `NativeRecyclerList`（`ListAdapter` + `DiffUtil`、`itemAnimator = null`）与 `BookSlotHolder` 视图复用，支持列表 / 双列 / 封面网格 3 档切换、中文拼音输入法防闪烁检索、多维复合筛选、实体音量键/方向键跨页及长按快捷改标。

### 2. EPUB / PDF 正文阅读与 Wacom 手写
- **EPUB / 流式阅读引擎**：基于 `foliate-js` 支持 **EPUB、MOBI、PDF、TXT、Markdown**；接入零拷贝 `pagewise-book://` 查询切片流、中英混排光学标点压缩（`text-spacing-trim` / `text-autospace` / `chws`）、邻页预取、脚注浮层（`useEpubFootnotes`）、双语对照舞台（`useBilingualStage`）、自定义字体注入、跨章连续滚动、跳转历史栈（`↶` / `↷`）、悬浮搜索步进条与底部贴边页脚（`orphans/widows: 1`）。
- **单引擎 MuPDF Worker PDF 精读**：下线 `@embedpdf/pdfium`，统一由 `pdfRaster.worker.ts` 承担栅格渲染、分块（`tileRect`）、文本层（`textModel`）、链接/目录解析、全文检索、扫描白边裁切（`detectWhiteMarginBox`）、3 档扫描对比度及批注 PDF 导出；配套 `PdfCitationPeek` 引文速览卡片。
- **电磁笔原笔迹批注**：集成文石 `onyxsdk-pen` 与 `OnyxInkLayer`，支持二次贝塞尔平滑拟合、实时 `erase-move` 擦除、线段级/中点插值擦除、`clearScribbleRawOverlay` 叠层同步、锚点结构体 `OnyxStrokeAnchor` 及笔迹持久化。

### 3. 知识检索、AI 制品与学术 PKM 导出
- **跨库检索与 AI 制品**：通过 `native_library_command` 直连 SQLite `books_fts` / `annotations_fts` / `knowledge_fts`（在无 `fts5` 模块的 API 32 设备自动单次探测并回退至 `LIKE`）与 `ai_artifacts` 持久化表；内置 `KnowledgeOmnibox`（`Ctrl/Cmd+K`）全库检索与 `UnifiedReadingAssistant` 统一阅读助手。
- **学术导出矩阵（`academicExport.ts`）**：通过 `ExportPlugin` 原生写盘支持 `.zip` / `.md` / `.bib` / `.json` / `.tsv` / `.pdf`，覆盖 Obsidian Markdown、BibTeX、CSL-JSON、Anki TSV 与带批注 PDF。
- **本地存储与著录体系**：支持 Android SAF 授权目录只读监测、中图法十维分类与索书号生成；二级著录补全并发检索公开书目源，显式确认后以快照 CAS 原子写入（不上传正文与批注）。

### 4. 听书、硬件桥接与数据备份
- **零闪烁系统朗读**：支持 Android 系统 TTS（`appendStream` 流式提交、O(1) 128 KiB 首尾 SHA-256 `speechSourceVersion` 指纹、15s 书签节流、`MediaSession` 锁屏控制及墨水屏静态指示灯）与在线神经音色。
- **BOOX 硬件集成**：支持 `onyxsdk-device` 机型真值探测、冷暖双色温前光调节与休眠高对比封面图生成；支持含 `OnyxInkStroke` 笔迹的本地归档导出与恢复。

---

## v2.8.5 关键更新与版本脉络

### Route P1 全栈升级（D1–D6）与 BOOX 真机修复
1. **D1（纯原生读链路与封面管线）**：`NativeLibraryRepository` 新增 `SLIM_BOOK_COLUMNS`、`searchKnowledge`、`ai_artifacts`、`bookHide` 与 `statisticsSummary`；新增 `NativeEinkCoverPipeline.kt` 与 `BookSlotHolder` 复用；API 32 SQLite 无 `fts5` 模块探测改为进程级缓存（每进程仅 1 对回退日志）。
2. **D2（单引擎 MuPDF Worker 与零拷贝流）**：彻底移除 `@embedpdf/pdfium`（构建产物零 `pdfium*.wasm`），统一收口至 `pdfRaster.worker.ts`；新增 `book_stream.rs`（`pagewise-book://`）与 `rangeFile.ts` 有界 4 MiB LRU 切片适配器；保留 4 个拉丁可变 WOFF2 内置，3 个大型 CJK 包迁至 `reader/font-packs/cjk/` 离线校验安装。
3. **D3（亚 25ms 局刷 EPD 与手写加固）**：新增 `A2` 局刷 `pulseDirtyRect` / `pulseCssDirtyRect`、`repaintSurfaceImmediate`、`clearAndResyncRawDrawing` 与 `erase-move` 实时擦除；修复冷启动覆盖层在 `WryActivity.setContentView` 后被移除导致的白屏问题（`reattachOverlayIfVisible()`）。
4. **D4（瑞士纸感 UI 与精读交互）**：零 `rgba` 遮罩、CJK 光学标点、邻页预取、`640dp` 双栏设置页与前光原位刷新；新增 EPUB 脚注浮层、双语舞台与 PDF 引文速览；修复 `public/fonts/fonts.css` 中 `PW WenKai Screen` 因非法 `local("serif")` 在 BOOX 报错触发「部分字体不可用」横幅的问题。
5. **D5（O(1) 听书指纹与零闪烁）**：`speechSourceVersion` 改为首尾各 `128 KiB` + 文件大小 SHA-256 指纹；`NativeSpeechService` 新增 `appendStream` 流式下发；墨水屏禁用指示灯呼吸动画。
6. **D6（知识底座与学术导出）**：注册受白名单保护的 `native_library_command` 并对齐 `bodyMarkdown`/`content` 与 `limit`/`limitPerGroup`；落地 `KnowledgeOmnibox`、`UnifiedReadingAssistant`、`academicExport.ts` 与 `ExportPlugin` 全扩展名导出；修复 `usePagewiseCompanion.ts` 重复推入文本问题。
7. **真机稳定性专项修复**：
   - 启用 `--features tauri/custom-protocol` 构建 Release `.so`，确保 `dist/` 与 `mupdf-wasm` 完整内嵌。
   - `NativeSettingsPanel` 新增 `waitingForWebReady` / `onWebReady()` 与重试按钮，消除冷启动进入设置页时永久停留在 `native_pages_not_ready` 的竞态。
   - 针对 BOOX WebView（Chromium `157.0.8103.5`）对 `shouldInterceptRequest` 预切片流二次跳过 `Range` 偏移导致的 `net::ERR_FAILED`，`book_stream.rs`、`rangeFile.ts` 与 `pdfRaster.worker.ts` 改为 `?offset=&length=` 查询参数切片返回 `200 OK` + `X-Pagewise-Size`，并补充 `OPTIONS` CORS 头、精准 HTTP 错误码映射（`403/404/503`）及 `MonitoredFolderPlugin.rangeExecutor` 并发排队。

### 近期版本里程碑

| 版本 | 主题 | 核心交付 |
|---|---|---|
| `v2.8.5` | Route P1 全栈升级与真机修复 | D1–D6 落地、单引擎 MuPDF Worker、零拷贝流、真机 5 项关键修复与统计/纸感重塑 |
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
| 原生管理界面 | Kotlin、Android Views、`RecyclerView` | 藏书、正在阅读、详情、笔记、统计、双栏设置、手册及原生弹窗 |
| 正文阅读与排版 | Vue 3、TypeScript、Vite、`foliate-js`、`MuPDF Worker` | EPUB/PDF 渲染、中英光学混排、选词批注、脚注/引文与伴读交互 |
| 容器与本地核心 | Tauri 2、Rust、Android NDK (`aarch64`) | 生命周期、`pagewise-book://` 零拷贝流、安全 IPC 与 SAF 只读桥接 |
| 持久化与硬件桥接 | SQLite (`pagewise.db`)、Android SAF、`Onyx SDK` | 统一本地库、权限持久化、亚 25ms EPD 调度、前光与流式 TTS 控台 |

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
    ├── src/                        # Vue 页面、排版/AI/导出/阅读核心服务与样式
    ├── src-tauri/
    │   ├── src/                    # Rust 命令、book_stream 协议与字体/容器桥接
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

# 版本一致性与核心契约检查
npm run check:release
node --test scripts/test-v3-world-class-contracts.mjs
node --experimental-strip-types --test scripts/test-ux-10x-contracts.mjs
node --experimental-strip-types --test scripts/test-world-class-100x-contracts.mjs
node --test scripts/test-bundled-fonts.mjs
npm run test:system-tts
```

Windows 下若未开启开发者模式（无符号链接权限导致 `tauri android build` 末尾符号链接失败），请务必携带 `--features tauri/custom-protocol` 编译 `libpagewise_lib.so`（以确保 `dist/` 与 `mupdf-wasm` 正确内嵌），再拷贝至 `src-tauri/gen/android/app/src/main/jniLibs/arm64-v8a/libpagewise_lib.so`，并于 `reader/src-tauri/gen/android` 执行 `.\gradlew.bat :app:assembleArm64Release`（或 `:app:assembleArm64Debug`）：

```powershell
cargo build --manifest-path reader/src-tauri/Cargo.toml --target aarch64-linux-android --features tauri/custom-protocol --release
```

### 准入校验与 BOOX 侧载

```powershell
# APK 静态准入（PowerShell 7）
pwsh -NoProfile -ExecutionPolicy Bypass -File scripts/Test-ReaderApk.ps1 `
  -ApkPath reader/src-tauri/gen/android/app/build/outputs/apk/arm64/release/app-arm64-release.apk `
  -BuildKind Release -CertificateSha256 2eb3f344cefb863cf1481cf643a200315fd7e26970f594dc7442b03a5272fa44
```

```bash
# 保留用户数据覆盖安装（切勿先卸载）
adb install -r -d reader/src-tauri/gen/android/app/build/outputs/apk/arm64/release/app-arm64-release.apk

# 若受 BOOX 系统冻结策略限制，可显式启用
adb shell pm enable io.pagewise.reader
```

---

## 隐私、安全与许可

知页为本地优先的离线阅读器：书库索引、阅读进度、批注、Wacom 手写笔迹、AI 制品与统计流水账均持久化于设备本地 `pagewise.db` 与用户授权目录。启用 AI 伴读或在线书目补全时，仅向用户明确配置的端点发送当前所选书目或文本片段，本地密钥与书库数据绝不外传。

本项目基于 **AGPL-3.0-or-later** 许可开源，源码仓库：[shawnshi/Pagewise](https://github.com/shawnshi/Pagewise)。
