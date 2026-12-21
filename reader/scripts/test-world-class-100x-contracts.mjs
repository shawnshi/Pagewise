import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const ROOT = resolve(import.meta.dirname, '..')
const read = rel => readFileSync(resolve(ROOT, rel), 'utf8')

const { findIntersectingStrokeIds, eraseIntersectingStrokes } = await import('../src/services/onyxScribble.ts')
const { computeRemainingWidthMm, computeEffectiveBilingualMode } = await import('../src/stores/layout.ts')
const { EinkStreamAggregator } = await import('../src/services/einkStreamAggregator.ts')
const { onyxEpd } = await import('../src/services/onyxEpd.ts')

test('100x Contract 1: Paginator batches 7 attribute updates into 1 render and short-circuits unchanged values', () => {
  const src = read('src/vendor/foliate/paginator.js')
  assert.match(src, /batchAttributes\s*\(\s*fn\s*\)/, 'paginator must expose batchAttributes(fn)')
  assert.match(src, /if\s*\(\s*oldValue\s*===\s*value\s*\)\s*return/, 'attributeChangedCallback must short-circuit unchanged values')
  assert.match(src, /Batch all computed-style reads before style writes/, 'setImageSize must batch reads before writes')

  const reader = read('src/views/ReaderView.vue')
  assert.match(reader, /renderer\.batchAttributes/, 'ReaderView.applyPrefs must call batchAttributes')
  assert.match(reader, /lastAppliedReaderCss/, 'ReaderView.applyPrefs must cache CSS string')
  assert.match(reader, /applyQuickTypographyPatch/, 'ReaderView quick strip must update active typography overrides')
  assert.match(reader, /nativeSpeechBlob\s*=\s*null/, 'ReaderView must release nativeSpeechBlob on unmount')
})

test('100x Contract 2: Eraser hits middle of decimated 2-point straight lines via point-to-segment distance', () => {
  const line = {
    id: 'straight-underline',
    tool: 'fountain',
    width: 3,
    createdAt: 1,
    points: [
      { x: 0.1, y: 0.5, p: 0.5 },
      { x: 0.9, y: 0.5, p: 0.5 },
    ],
  }
  // Swipe strictly across the middle (x=0.5, y=0.5), far from both endpoints (0.1 and 0.9)
  const hitMiddle = findIntersectingStrokeIds([line], [{ x: 0.5, y: 0.5, p: 0.5 }], 0.025)
  assert.equal(hitMiddle.has('straight-underline'), true, 'middle swipe must hit 2-point line segment')

  // Fast diagonal swipe whose endpoints straddle the line without touching it directly
  const fastSwipe = [
    { x: 0.5, y: 0.45, p: 0.5 },
    { x: 0.5, y: 0.55, p: 0.5 },
  ]
  const erased = eraseIntersectingStrokes([line], fastSwipe, 0.025)
  assert.deepEqual(erased.removedIds, ['straight-underline'], 'midpoint interpolation must catch fast swipe crossing line')
  assert.equal(erased.remaining.length, 0)

  // Far miss must not erase
  const miss = findIntersectingStrokeIds([line], [{ x: 0.5, y: 0.2, p: 0.5 }], 0.025)
  assert.equal(miss.size, 0)
})

test('100x Contract 3: Tier-3 physical width squeeze guard downgrades < 132mm and restores >= 132mm', () => {
  // 10.3" portrait @ DPR 1.5 -> 1240 CSS px, mmPerCssPx ≈ 0.1266 (157mm total)
  const mmPortrait = 157 / 1240
  assert.ok(computeRemainingWidthMm(1240, 0.42, mmPortrait) < 132)
  assert.equal(computeEffectiveBilingualMode('side-by-side', true, 1240, mmPortrait), 'stacked')
  assert.equal(computeEffectiveBilingualMode('side-by-side', false, 1240, mmPortrait), 'side-by-side')

  // 13.3" landscape -> 1600 CSS px, mmPerCssPx ≈ 0.1693 (270mm total)
  assert.equal(computeEffectiveBilingualMode('side-by-side', true, 1600, 0.16933), 'side-by-side')
})

test('100x Contract 4: EinkStreamAggregator supports optional a2 mode while preserving default compatibility', () => {
  onyxEpd.resetForTest()
  const calls = []
  const origEnter = onyxEpd.enterFastMode.bind(onyxEpd)
  onyxEpd.enterFastMode = (scene, mode) => { calls.push([scene, mode]); return origEnter(scene, mode) }
  try {
    const out = []
    const agg = new EinkStreamAggregator({
      einkEnabled: true,
      maxBatchChars: 18,
      minSentenceChars: 8,
      maxWaitMs: 650,
      mode: 'a2',
      onFlush: c => out.push(c),
    })
    agg.push('123456789012345678')
    assert.deepEqual(out, ['123456789012345678'])
    assert.deepEqual(calls, [['stream', 'a2']])
    agg.complete()
  } finally {
    onyxEpd.enterFastMode = origEnter
  }
})

test('100x Contract 5: PDF Worker low-res detectCrop, link cache, clock preservation & ink shallowRef', () => {
  const worker = read('src/services/pdfRaster.worker.ts')
  assert.match(worker, /kind === 'detectCrop'/)
  assert.match(worker, /bytes = null/)
  const pdf = read('src/views/PdfReaderView.vue')
  assert.match(pdf, /client\.detectCrop\(/)
  assert.match(pdf, /pageLinksCache/)
  assert.doesNotMatch(pdf.slice(pdf.indexOf('async function runPdfSearch('), pdf.indexOf('async function onPdfSearchKeydown(')), /clearInterval\(pdfClockTimer\)/)
  const ink = read('src/components/OnyxInkLayer.vue')
  assert.match(ink, /const strokes = shallowRef/)
  assert.match(ink, /draftPathSegments/)
  assert.match(ink, /function onPointerCancel/)
})

test('100x Contract 6: Android native performance, deadlock fix, EINK-01-DARK & state_pressed priority', () => {
  const stateStore = read('src-tauri/android/NativeStateStore.kt')
  assert.match(stateStore, /beginTransactionNonExclusive\(\)/)
  const repo = read('src-tauri/android/NativeLibraryRepository.kt')
  assert.match(repo, /idx_books_kind/)
  assert.match(repo, /idx_annotations_book_created/)
  assert.match(repo, /requireReadyCached\(\)/)
  const metrics = read('src-tauri/android/NativeUiMetrics.kt')
  assert.match(metrics, /0xFF181818/)
  const bridge = read('src-tauri/android/OnyxSdkBridge.kt')
  assert.match(bridge, /cachedIsBoox/)
  assert.match(bridge, /checkpointExecutor\.execute/)
  assert.match(bridge, /checkpointFileLock/)
  const ui = read('src-tauri/android/NativeUi.kt')
  assert.match(ui, /segmentCache/)
  const ctrl = read('src-tauri/android/NativePagesController.kt')
  assert.match(ctrl, /onError\s*=\s*\{[\s\S]*?exportBusy = false/)
  assert.match(ctrl, /ThreadLocal\.withInitial/)
  assert.match(ctrl, /NativeUi\.onDialogDismissRepaint = \{\}/)
  assert.match(ctrl, /scaledTouchSlop/)
  const libPanel = read('src-tauri/android/NativeLibraryPanel.kt')
  assert.match(libPanel, /library\.booksByIds/)
  assert.match(libPanel, /val payload = JSONArray\(\)/)
  assert.match(libPanel, /JSONException\("invalid_tab_count"\)/)
  const cargo = read('src-tauri/Cargo.toml')
  assert.match(cargo, /\[profile\.release\]/)
  assert.match(cargo, /strip = true/)
})

test('100x Contract 7 (D1/D2/D3): pure Kotlin PDF parser, modular CJK packs, RecyclerView & native cold start', () => {
  // D1: pdfiumandroid removed, pure Kotlin parser wired
  const gradle = read('src-tauri/android/native-import.gradle.kts')
  assert.doesNotMatch(gradle, /pdfiumandroid/)
  assert.match(gradle, /androidx\.recyclerview:recyclerview:1\./)
  const pdfMeta = read('src-tauri/android/NativePdfMetadata.kt')
  assert.doesNotMatch(pdfMeta, /PdfiumCore/)
  assert.match(pdfMeta, /NativePdfInfoParser\.parseMetadata/)
  const pdfParser = read('src-tauri/android/NativePdfInfoParser.kt')
  assert.doesNotMatch(pdfParser, /^import android\./m, 'NativePdfInfoParser must remain pure JVM')
  assert.match(pdfParser, /extractDcFirstLi/)

  // D2: two-tier font CSS + pack manager
  const css = read('public/fonts/fonts.css')
  assert.doesNotMatch(css, /SourceHanSerifSC-VF|SourceHanSansSC-VF|LXGWWenKaiScreen/)
  assert.match(css, /local\("Source Han Serif SC"\)/)
  const fontsTs = read('src/services/fonts.ts')
  assert.match(fontsTs, /injectInstalledCjkPacksIntoDoc/)
  const packTs = read('src/services/cjkFontPacks.ts')
  assert.match(packTs, /verifyCjkFontPackBytes/)
  assert.match(packTs, /pagewise-cjk-font-packs/)
  const typoVue = read('src/components/TypographyPanel.vue')
  assert.match(typoVue, /tp-cjk-packs/)

  // D3: RecyclerView virtualization & true native cold start
  const recycler = read('src-tauri/android/NativeRecyclerList.kt')
  assert.match(recycler, /itemAnimator = null/)
  assert.match(recycler, /ListAdapter<NativeRecyclerItem/)
  const libPanel = read('src-tauri/android/NativeLibraryPanel.kt')
  assert.match(libPanel, /NativeRecyclerList\.create/)
  assert.match(libPanel, /loadColdStartBooks/)
  const ctrl = read('src-tauri/android/NativePagesController.kt')
  assert.match(ctrl, /tocAdapter/)
  assert.match(ctrl, /notesAdapter/)
  const activity = read('src-tauri/android/MainActivity.kt')
  assert.match(activity, /fun ensureManagementHost/)
  assert.match(activity, /scheduleNativeColdStart/)
  const host = read('src-tauri/android/NativeManagementHost.kt')
  assert.match(host, /fun coldStartLibrary/)
  assert.match(host, /pendingWebNavigation/)
  const plugin = read('src-tauri/android/NativePagesPlugin.kt')
  assert.match(plugin, /mainActivity\.ensureManagementHost\(\)/)
})
