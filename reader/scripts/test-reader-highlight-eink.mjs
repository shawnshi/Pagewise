import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import test from 'node:test'
import { getReaderCSS } from '../src/services/readerTheme.ts'

const readerRoot = resolve(import.meta.dirname, '..')
const read = rel => readFileSync(resolve(readerRoot, rel), 'utf8')

test('OnyxSdkBridge disables WebView CSS inject conflict and clears raw drawing render layer', () => {
  const bridge = read('src-tauri/android/OnyxSdkBridge.kt')
  assert.match(bridge, /fun attachWebView\(webView: WebView\)[\s\S]*?EpdController\.setWebViewContrastOptimize\(webView,\s*false\)/)
  assert.doesNotMatch(bridge, /EpdController\.setWebViewContrastOptimize\(webView,\s*true\)/)
  assert.match(
    bridge,
    /private fun setNativeRawDrawingEnabled\(enabled: Boolean\)[\s\S]*?if\s*\(!enabled\)\s*\{[\s\S]*?helper\.setRawDrawingRenderEnabled\(false\)[\s\S]*?helper\.setRawDrawingEnabled\(enabled\)/,
  )
})

test('ReaderView clears native selection, coalesces selectionchange, renders E-Ink SVG in host document, and syncs EPD', () => {
  const reader = read('src/views/ReaderView.vue')

  const addStart = reader.indexOf('async function addHighlight(')
  const addEnd = reader.indexOf('const noteSaving = ref', addStart)
  assert.ok(addStart > 0 && addEnd > addStart)
  const addBody = reader.slice(addStart, addEnd)
  assert.match(addBody, /if \(typeof clearSelection === 'function'\) clearSelection\(\)/)
  assert.match(addBody, /removeAllRanges\(\)/)
  assert.doesNotMatch(addBody, /if \(selection\.value\?\.cfi === selected\.cfi\) selection\.value = null/)

  assert.match(reader, /doc\.addEventListener\('selectionchange'[\s\S]*?e\.stopImmediatePropagation\(\)[\s\S]*?selectionTimer = setTimeout\(/)
  assert.match(reader, /watch\(\(\)\s*=>\s*Boolean\(selection\.value\)[\s\S]*?onyxEpd\.repaintAfterOverlayClose\('gu',\s*80\)[\s\S]*?onyxEpd\.repaintAfterOverlayClose\('regal',\s*32\)/)

  const drawStart = reader.indexOf('function drawEinkAnnotation(')
  const drawEnd = reader.indexOf('function drawStoredAnnotations(', drawStart)
  assert.ok(drawStart > 0 && drawEnd > drawStart)
  const drawBody = reader.slice(drawStart, drawEnd)
  assert.match(drawBody, /document\.createElementNS\(ns,\s*'g'\)/)
  assert.match(drawBody, /document\.createElementNS\(ns,\s*'line'\)/)
  assert.doesNotMatch(drawBody, /\bdoc\.createElementNS\(/)

  const barStart = reader.indexOf('const highlightBarStyle = computed')
  const barEnd = reader.indexOf('let highlightSaving = false', barStart)
  assert.ok(barStart > 0 && barEnd > barStart)
  const barBody = reader.slice(barStart, barEnd)
  assert.match(barBody, /if\s*\(window\.innerWidth\s*<=\s*600\)\s*\{\s*return\s*\{\s*top:/)
})

test('Paginator View applies pending overlayer geometry on attach', () => {
  const paginator = read('src/vendor/foliate/paginator.js')
  assert.match(paginator, /#overlayerLayout = null/)
  assert.match(paginator, /#applyOverlayerLayout\(\)\s*\{[\s\S]*?this\.#overlayer\.redraw\(\)/)
  assert.match(paginator, /set overlayer\(overlayer\)\s*\{[\s\S]*?this\.#applyOverlayerLayout\(\)/)
})

test('protectedLayout retains E-Ink highlight styling, non-eink overlay stays translucent, and PDF E-Ink selection skips multiply', () => {
  const prefs = { theme: 'light', fontSize: 20, fontFamily: '', lineHeight: 1.6, gap: 5, justify: false, letterSpacing: 0 }
  const verticalCss = getReaderCSS(prefs, false, { eink: true }, undefined, { protectedLayout: 'vertical' })
  assert.match(verticalCss, /::highlight\(lr-annotation\)\s*\{\s*background-color:\s*#e0e0e0;/)

  const mainCss = read('src/styles/main.css')
  assert.match(mainCss, /:root\s*\{[\s\S]*?--overlay:\s*rgba\(17,\s*17,\s*17,\s*0\.35\);/)
  assert.match(mainCss, /:root\[data-theme='dark'\]\s*\{[\s\S]*?--overlay:\s*rgba\(0,\s*0,\s*0,\s*0\.55\);/)
  assert.match(mainCss, /:root\.pagewise-eink,\s*\.lr-eink[\s\S]*?--overlay:\s*#ffffff;/)

  const pdf = read('src/views/PdfReaderView.vue')
  assert.match(pdf, /\.paper\.lr-eink \.p-sel-rect\s*\{[\s\S]*?mix-blend-mode:\s*normal;/)
})
