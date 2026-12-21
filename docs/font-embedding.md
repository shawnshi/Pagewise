# 内置阅读字体与首版默认

日期：2026-10-18。本文记录软件侧方案；按本轮授权不构建 APK、不做 Note X3 Pro 实机校准。

## 默认与可选组合

| 位置／选项 | 字体与实际字重 |
|---|---|
| 中文默认正文 | 思源宋体 SC 完整可变字体，400；段内拉丁字母优先 Literata 400 |
| 中文偏淡对照 | 思源宋体 500；拉丁字母仍用 400，避免同时改变两种文字的浓淡 |
| 文学式标题 | 思源宋体／Literata 600 |
| 知识类组合 | 宋体正文＋思源黑体标题：主标题 700，次级标题 500 |
| 英文正文 | Literata 400，独立 Italic 文件；700／Bold Italic 使用真实可变字重 |
| 界面 | 思源黑体完整可变字体，常规 400／选中 500；既有其他字重由真实变体轴提供 |
| 可选中文风格 | 霞鹜文楷屏幕版原生 Regular；不合成粗体，强调回退到真实宋体粗字重 |
| 英文备选 | Source Serif 4 Text，保留默认 `opsz=20`，关闭自动光学尺寸以免大字号切到 Display |

首版默认保留 400。500 和文楷是对照选项，不代表已在墨水屏上获得更好的长读结论。

## 版本、格式与来源

自 D2 起采用**双层字体架构**，避免将约 45 MB 中文字体打入基础安装包：

1. **基础内置层（`reader/public/fonts/`，4 个拉丁 WOFF2，合计 1,765,244 字节 / 1.68 MiB）**
   - Literata 3.103，正体与斜体两个可变文件。
   - Source Serif 4 4.005，正体与斜体两个可变文件。
2. **可选离线中文包（`reader/font-packs/cjk/`，3 个 CJK WOFF2，合计 45,364,568 字节 / 43.26 MiB）**
   - Source Han Serif SC VF 2.003；Source Han Sans SC VF 2.005。
   - LXGW WenKai Screen 1.522，静态 Regular。

原始地址、分层标签（`tier`）、文件 SHA-256、许可证 SHA-256、字体内部版本、字重／光学尺寸轴和缺字样例均见 `reader/public/fonts/manifest.json`。未导入离线中文包时，`fonts.css` 以零 404 的 `local(...)` 系统字体回退；通过 `reader/src/services/cjkFontPacks.ts` 导入时强制执行 SHA-256 与文件头校验（桌面／Android 存入 `$APPDATA/font-packs/`，Web 存入 IndexedDB `pagewise-cjk-font-packs`），并以 `FontFace` 注入主文档及 EPUB iframe。

7 个 WOFF2 合计 47,129,812 字节（约 44.95 MiB），不使用在线字体服务。思源字体直接保留上游完整 WOFF2，其余仅转换容器，不裁剪字形，不更改内部字体名称。5 份上游 OFL 许可证随 `reader/public/fonts/` 分发。`.gitattributes` 禁止 Git 转换字体与许可证行尾，以保持收据与分发字节一致；上游许可证原有尾空格原样保留，清单与 CSS 使用 LF。

官方原件：

- https://github.com/adobe-fonts/source-han-serif
- https://github.com/adobe-fonts/source-han-sans
- https://github.com/googlefonts/literata
- https://github.com/lxgw/LxgwWenKai-Screen
- https://github.com/adobe-fonts/source-serif

## 混排、地区字形与保护边界

- 拉丁别名通过 `unicode-range` 明确分配，避免思源自带拉丁字形截获 Literata；中文引号、破折号、省略号保留在中文字体。
- 完整思源字体包含 ZHS／ZHT／ZHH 的 `locl` 替换。使用原书语言标记选择地区字形；浏览器对相同文字的 `zh-CN`、`zh-TW`、`zh-HK` 样张产生不同渲染。未标明地区时采用产品的 SC 默认，不伪造原书地区元数据。
- 文楷作为 SC 风格选项，不保证台湾／香港专属字形。
- 真实斜体、粗体、粗斜体保留；代码、MathML／常见数学类、ruby、音标及显式保护字形运行不参与普通正文 span 的字体归一化。特殊设计无法可靠识别时应使用原书模式。
- 固定版式与竖排继续由原书布局处理。本轮不改写 EPUB 正文、原书文件或真实书库。
- 缺字顺序为正文主字体、内置文楷补充、系统扩展字库。完整思源编码约 4.4 万码位，仍不是全部 Unicode；例如 `𠀀` 不在内置字体覆盖内。Windows 样例使用 SimSun-ExtB 回退，不能据此保证 Android 也有相同覆盖。未逐本扫描约 4000 本 EPUB。

## 验证与复现

```sh
cd reader
npm run build
node --test scripts/test-bundled-fonts.mjs
node --experimental-strip-types --test scripts/test-pdf-open-lifecycle.mjs
npm run test:typography-auto
```

字体专项（`test-bundled-fonts.mjs`）检查双层清单与 7 个字体及 5 份 OFL 许可证 SHA-256、4 个基础拉丁字体精确进入 `dist/fonts/`（且总大小 `< 2.5 MiB`）、3 个可选中文包仅存于 `reader/font-packs/cjk/` 而未打入基础包、`verifyCjkFontPackBytes()` 对合法与篡改／错尺寸数据的校验、生产应用冷启动零 404 与零外联请求、EPUB iframe 中 `PW Literata` / `PW Source Serif 4` 与真实斜体命中、受保护运行（code/ruby/ipa/special）与出版原貌恢复、HTTP 404 与错误返回 HTML 报错。

字体打包工具 `reader/scripts/prepare-bundled-fonts.py` 只读取任务缓存，不自动联网。工具依赖 `fonttools==4.63.0`、`brotli==1.2.0`；输入及许可证哈希漂移会拒绝打包，已匹配资源只校验不重复转封装。应用正常构建不依赖 Python 或这些开发工具。

当前完整整合测试回执、浏览器样张与已修复问题见 `docs/mainline-integration-20261018.md` 及本地 `artifacts/mainline-integration-20261018/`。实机阶段另测正常刷新／文字增强、400 对 500、宋体对文楷、Literata 对 Source Serif 4，并保持其它参数不变后连续阅读。
