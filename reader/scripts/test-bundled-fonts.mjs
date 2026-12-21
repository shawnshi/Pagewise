import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { existsSync } from 'node:fs'
import { mkdir, readdir, readFile, stat, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { resolve } from 'node:path'
import { test } from 'node:test'
import { build, preview } from './vite-isolated.mjs'
import { chromium } from 'playwright'
import { verifyCjkFontPackBytes, CJK_FONT_PACKS } from '../src/services/cjkFontPacks.ts'

const root = fileURLToPath(new URL('../', import.meta.url))
const fontsDir = resolve(root, 'public/fonts')
const cjkPackDir = resolve(root, 'font-packs/cjk')
const distFontsDir = resolve(root, 'dist/fonts')
const out = resolve(root, '../artifacts/font-embedding/verification')
const sha = value => createHash('sha256').update(value).digest('hex')

// This is a public-domain-style synthetic fixture, not a user book or library scan.
const sample = `<!doctype html><html lang="zh-CN"><head><style>
body { margin: 28px; } p { margin-block: .4em; }
.protected { font-family: monospace !important; font-size: 17px !important; }
</style></head><body><h1>阅读字体对照 · Reading specimens</h1><h2>藏繁鬱龘 · Chapter heading</h2>
<p><span id="han">阅读閱讀藏繁鬱骨令遍直返边邊</span>，<span id="latin">Café naïve façade Ångström αβγ</span>。<span id="punct">“引号”——……</span> 保持原文与内容结构。</p>
<p lang="en"><span id="english">Reading is a conversation across time. The quick brown fox moves quietly.</span> <em id="italic">Genuine italic, not a slanted roman.</em> <strong id="bold">A bold idea.</strong> <strong><em id="bolditalic">Bold italic.</em></strong></p>
<p>代码 <code><span id="code" class="protected" style="font-family:monospace!important;font-size:17px!important">const x = 42</span></code>；注音 <ruby>漢<rt><span id="ruby" class="protected">hàn</span></rt></ruby>；音标 <span class="ipa"><span id="ipa" class="protected" style="font-family:monospace!important">əɪʃʒŋɜ</span></span>；特殊字 <span data-pw-preserve-font><span id="special" class="protected" style="font-family:monospace!important">Ω</span></span>。</p>
<p>这是普通正文中的嵌入专用字形：<span class="ipa"><span id="inline-protected" style="font-family:monospace!important;font-size:17px!important">əɪʃ</span></span>，不应被正文替换。</p>
<p><span id="fallback">𠮷𡃁𠮶𠀀𰻞 ₀₁₂₃⁰¹²³∑∫√∞</span></p>
${'<p>清晨的光落在书页上，阅读让时间慢下来。藏、繁、鬱的内部空白应当完整；字体需要在连续阅读中判断，而不是只看一个字。</p>'.repeat(8)}
</body></html>`

async function platformFonts(page, selector) {
  const session = await page.context().newCDPSession(page)
  try {
    await session.send('DOM.enable'); await session.send('CSS.enable')
    const { root: dom } = await session.send('DOM.getDocument', { depth: -1, pierce: true })
    const findFrame = node => node.nodeName === 'IFRAME' && node.contentDocument ? node.contentDocument
      : (node.children || []).map(findFrame).find(Boolean)
    const frame = findFrame(dom)
    assert.ok(frame, 'real iframe is present in CDP DOM')
    const { nodeId } = await session.send('DOM.querySelector', { nodeId: frame.nodeId, selector })
    assert.ok(nodeId, selector)
    return (await session.send('CSS.getPlatformFontsForNode', { nodeId })).fonts
  } finally { await session.detach() }
}

function customFamily(fonts, pattern) {
  return fonts.some(f => f.isCustomFont && pattern.test(f.familyName))
}

let manifest
test('two-tier font manifest, bundled Latin (< 2.5 MB), optional CJK packs and SHA-256 verification', async () => {
  const text = await readFile(resolve(fontsDir, 'manifest.json'), 'utf8')
  try { manifest = JSON.parse(text) }
  catch (error) { throw new Error('Invalid shipping font manifest JSON', { cause: error }) }
  assert.equal(manifest.fonts.length, 7)

  const bundled = manifest.fonts.filter(f => f.tier === 'bundled')
  const optional = manifest.fonts.filter(f => f.tier === 'optional-cjk-pack')
  assert.equal(bundled.length, 4, '4 Latin variable WOFF2 files stay bundled')
  assert.equal(optional.length, 3, '3 CJK WOFF2 files move to optional offline packs')

  for (const font of manifest.fonts) {
    const isBundled = font.tier === 'bundled'
    const filePath = isBundled ? resolve(fontsDir, font.file) : resolve(root, font.packPath)
    const bytes = await readFile(filePath)
    assert.equal(bytes.subarray(0, 4).toString(), 'wOF2')
    assert.equal(bytes.length, font.bytes)
    assert.equal(sha(bytes), font.sha256)
    const license = await readFile(resolve(fontsDir, font.license))
    assert.equal(sha(license), font.licenseSha256)
    assert.match(license.toString(), /SIL OPEN FONT LICENSE/i)
    if (isBundled) {
      assert.equal(sha(await readFile(resolve(distFontsDir, font.file))), font.sha256, 'dist/fonts contains exact bundled Latin bytes')
    } else {
      assert.equal(existsSync(resolve(fontsDir, font.file)), false, `${font.file} must not remain in public/fonts`)
      assert.equal(existsSync(resolve(distFontsDir, font.file)), false, `${font.file} must not be copied into dist/fonts`)
    }
  }

  let distTotal = 0
  for (const entry of await readdir(distFontsDir)) {
    distTotal += (await stat(resolve(distFontsDir, entry))).size
  }
  assert.ok(distTotal < 2.5 * 1024 * 1024, `dist/fonts must be < 2.5 MB, got ${distTotal} bytes`)

  const css = await readFile(resolve(fontsDir, 'fonts.css'), 'utf8')
  assert.doesNotMatch(css, /https?:|@import/)
  assert.doesNotMatch(css, /SourceHanSerifSC-VF|SourceHanSansSC-VF|LXGWWenKaiScreen/, 'fonts.css must use local() fallbacks for optional CJK packs')

  // Behavioral check for SHA-256 verifier
  const serifPack = CJK_FONT_PACKS.find(p => p.id === 'source-han-serif')
  const realBytes = await readFile(resolve(cjkPackDir, serifPack.file))
  const valid = await verifyCjkFontPackBytes('source-han-serif', realBytes)
  assert.equal(valid.ok, true)
  const tampered = Uint8Array.from(realBytes)
  tampered[tampered.length - 1] ^= 0xff
  const rejected = await verifyCjkFontPackBytes('source-han-serif', tampered)
  assert.equal(rejected.ok, false)
  assert.equal(rejected.error, 'sha256_mismatch')
  const wrongSize = await verifyCjkFontPackBytes('source-han-serif', new Uint8Array([0x77, 0x4f, 0x46, 0x32]))
  assert.equal(wrongSize.ok, false)
  assert.equal(wrongSize.error, 'size_mismatch')
})

test('production app + EPUB iframe use bundled Latin fonts with zero-404 CJK local fallback and offline assets', { timeout: 110000 }, async () => {
  await mkdir(out, { recursive: true })
  const browser = await chromium.launch({ channel: 'msedge', headless: true })
  const server = await preview({ root, configFile: false, preview: { host: '127.0.0.1', port: 0, strictPort: false } }).catch(async error => { await browser.close(); throw error })
  const context = await browser.newContext({ viewport: { width: 1120, height: 1120 }, deviceScaleFactor: 1 })
  const page = await context.newPage()
  const base = `http://127.0.0.1:${server.httpServer.address().port}`
  const external = [], requested = [], failures = [], pageErrors = [], notFound = []
  const testModules = new Map()
  page.on('pageerror', error => pageErrors.push(error.message))
  page.on('response', res => { if (res.status() === 404 && res.url().startsWith(base)) notFound.push(res.url()) })
  await context.route('**/*', route => {
    let url
    try { url = new URL(route.request().url()) }
    catch (error) { failures.push(`Invalid request URL: ${error.name}`); return route.abort('failed') }
    if (url.origin !== base) { external.push(url.origin); return route.abort('blockedbyclient') }
    if (url.pathname.startsWith('/__pw_font_test__/')) {
      const code = testModules.get(url.pathname.slice('/__pw_font_test__/'.length))
      if (code !== undefined) return route.fulfill({ status: 200, contentType: 'application/javascript', body: code })
      return route.fulfill({ status: 404, contentType: 'text/plain', body: 'missing test module' })
    }
    if (url.pathname.includes('/fonts/')) requested.push(url.pathname)
    return route.continue()
  })
  page.on('requestfailed', req => { if (req.url().startsWith(`${base}/fonts/`)) failures.push(req.url()) })
  const report = { specimens: [], external, requested, failures, notFound, pageErrors }
  try {
    await page.goto(base, { waitUntil: 'networkidle' })
    await page.evaluate(() => document.fonts.ready)
    report.ui = await page.evaluate(() => ({ family: getComputedStyle(document.body).fontFamily, faces: [...document.fonts].filter(f => f.status === 'loaded').map(f => f.family) }))
    assert.match(report.ui.family, /PW Source Han Sans/)
    assert.deepEqual(notFound, [], 'no 404 responses for fonts or assets on cold start')

    const entry = resolve(root, '../.cache/font-embedding/font-test-entry.ts')
    await mkdir(resolve(entry, '..'), { recursive: true })
    const src = name => JSON.stringify(resolve(root, `src/services/${name}.ts`).replaceAll('\\', '/'))
    await writeFile(entry, ['fonts', 'readerTypographyProfiles', 'readerTypographyContext', 'readerTypographyDocument', 'readerTheme'].map(name => `export * from ${src(name)};`).join('\n'))
    const compiled = await build({ root, configFile: false, logLevel: 'error', define: { 'process.env.NODE_ENV': '"production"' }, build: { write: false, minify: false, target: 'chrome105', lib: { entry, formats: ['es'] } } })
    const outputs = Array.isArray(compiled) ? compiled.flatMap(r => r.output) : compiled.output
    for (const chunk of outputs) if (chunk.type === 'chunk') testModules.set(chunk.fileName, chunk.code)
    const bundle = outputs.find(c => c.type === 'chunk' && c.isEntry)
    assert.ok(bundle)
    await page.evaluate(async file => { window.PWFontTest = await import(`/__pw_font_test__/${file}`) }, bundle.fileName)
    assert.ok(await page.evaluate(() => !!window.PWFontTest), pageErrors.join('\n'))

    const makeFrame = async () => {
      await page.evaluate(async html => {
        document.getElementById('font-fixture')?.remove()
        const iframe = document.createElement('iframe'); iframe.id = 'font-fixture'
        iframe.style.cssText = 'position:fixed;inset:0;width:100%;height:100%;border:0;background:white;z-index:2147483647'
        const loaded = new Promise(resolve => { iframe.onload = resolve })
        iframe.srcdoc = html; document.body.append(iframe); await loaded
      }, sample)
    }
    const apply = async (key, lang = 'zh-CN', mode = 'optimized', profile = 'zh') => page.evaluate(async ({ key, lang, mode, profile }) => {
      const api = window.PWFontTest
      const doc = document.getElementById('font-fixture').contentDocument
      const before = doc.body.textContent
      doc.documentElement.lang = lang
      const context = { profile, language: lang, protectedLayout: false, automaticFont: key === 'auto', fontKey: key, textScale: 1 }
      api.prepareTypographyDocument(doc, context, profile)
      api.applyTypographyDocumentMode(doc, mode)
      await api.injectBundledFontsIntoDoc(doc)
      const family = api.resolveFontFamily(key, { profile, language: lang })
      const prefs = { fontSize: 26, lineHeight: 1.7, gap: 8, fontFamily: family, justify: false, letterSpacing: 0, displayMode: mode, profile, paragraphSpacing: .2, textIndent: 0, theme: 'light' }
      let style = doc.getElementById('specimen-style')
      if (!style) { style = doc.createElement('style'); style.id = 'specimen-style'; doc.head.append(style) }
      style.textContent = api.getReaderCSS(prefs, false, undefined, prefs, context)
      await doc.fonts.load(`${api.bundledFontWeight(key)} 26px ${family}`, 'ABCéα')
      await doc.fonts.ready
      await new Promise(r => doc.defaultView.requestAnimationFrame(() => doc.defaultView.requestAnimationFrame(r)))
      const css = id => { const s = doc.defaultView.getComputedStyle(doc.getElementById(id)); return { family: s.fontFamily, weight: s.fontWeight, style: s.fontStyle, size: s.fontSize } }
      return { key, lang, textUnchanged: before === doc.body.textContent, bodyWeight: doc.defaultView.getComputedStyle(doc.body).fontWeight,
        opticalSizing: doc.defaultView.getComputedStyle(doc.body).fontOpticalSizing,
        italic: css('italic'), bold: css('bold'), bolditalic: css('bolditalic'), protected: ['code', 'ruby', 'ipa', 'special', 'inline-protected'].map(css) }
    }, { key, lang, mode, profile })

    for (const key of ['auto', 'songti', 'literata', 'source-serif4']) {
      await makeFrame()
      const r = await apply(key, /literata|source-serif4/.test(key) ? 'en' : 'zh-CN', 'optimized', /literata|source-serif4/.test(key) ? 'en' : 'zh')
      assert.ok(r.textUnchanged)
      assert.equal(r.opticalSizing, key === 'source-serif4' ? 'none' : 'auto')
      assert.ok(r.protected.every(s => /monospace/.test(s.family) && s.size === '17px'))
      assert.equal(r.italic.style, 'italic')
      assert.equal(r.bold.weight, '700')
      r.latinFonts = await platformFonts(page, '#latin')
      r.italicFonts = await platformFonts(page, '#italic')
      assert.ok(customFamily(r.latinFonts, key === 'source-serif4' ? /Source Serif/ : /Literata/), `${key} must render bundled custom Latin font`)
      assert.ok(r.italicFonts.some(f => f.isCustomFont && /Italic/i.test(f.postScriptName)), 'genuine italic font is rendered')
      report.specimens.push(r)
    }

    await makeFrame(); await apply('songti')
    await apply('songti', 'zh-CN', 'publisher')
    const restored = await page.frameLocator('#font-fixture').locator('#ipa').evaluate(el => el.style.fontFamily)
    assert.equal(restored, 'monospace', 'publisher round-trip restores author declaration')
    assert.deepEqual(pageErrors, [])
    assert.deepEqual(failures, [])
    assert.deepEqual(notFound, [])
    assert.deepEqual(external, [], 'no external font or other remote request is needed')

    const invalidSheet = () => page.evaluate(async () => {
      const source = document.querySelector('link[data-pw-bundled-fonts]')
      const old = source.href; source.href = new URL('/fonts/missing-font-sheet.css', old).href
      const iframe = document.createElement('iframe'); document.body.append(iframe)
      try { await window.PWFontTest.injectBundledFontsIntoDoc(iframe.contentDocument); return 'unexpected-success' }
      catch (e) { return e.message }
      finally { source.href = old; iframe.remove() }
    })
    assert.equal(await invalidSheet(), 'Invalid bundled font stylesheet')
    await context.route('**/fonts/missing-font-sheet.css', route => route.fulfill({ status: 404, contentType: 'text/css', body: 'missing fixture' }))
    assert.match(await invalidSheet(), /HTTP 404/)
    report.status = 'PASS'
  } finally {
    await writeFile(resolve(out, 'browser-report.json'), JSON.stringify(report, null, 2) + '\n')
    await context.close(); await browser.close()
    await new Promise(resolve => server.httpServer.close(resolve))
  }
})
