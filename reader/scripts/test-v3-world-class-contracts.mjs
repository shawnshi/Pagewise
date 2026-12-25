// Pagewise v3.0 (Route P1, D1-D6) structural contract verification suite.
import assert from 'node:assert/strict'
import { existsSync, readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

const READER_ROOT = fileURLToPath(new URL('..', import.meta.url))
const read = rel => readFileSync(join(READER_ROOT, rel), 'utf8')

test('D1: pure-Kotlin read authority, FTS5 indexes, cover pipeline, and ViewHolder recycling', () => {
  const repo = read('src-tauri/android/NativeLibraryRepository.kt')
  for (const token of ['books_fts', 'annotations_fts', 'knowledge_fts', 'ai_artifacts', 'SLIM_BOOK_COLUMNS', 'searchKnowledge', 'bookHide', 'statisticsSummary']) {
    assert.ok(repo.includes(token), `NativeLibraryRepository.kt missing ${token}`)
  }
  assert.ok(existsSync(join(READER_ROOT, 'src-tauri/android/NativeEinkCoverPipeline.kt')))
  const prep = read('scripts/prepare-android-project.mjs')
  assert.match(prep, /NativeEinkCoverPipeline\.kt/)
  for (const panel of ['src-tauri/android/NativeLibraryPanel.kt', 'src-tauri/android/NativeStatsPanel.kt', 'src-tauri/android/NativeSettingsPanel.kt']) {
    const src = read(panel)
    assert.doesNotMatch(src, /SharedPreferences|SQLiteDatabase|WebView\(|android\.webkit/, `${panel} must stay pure UI`)
  }
  const libPanel = read('src-tauri/android/NativeLibraryPanel.kt')
  assert.match(libPanel, /NativeEinkCoverPipeline\.bindCover/)
  assert.match(libPanel, /BookSlotHolder/)
  const statsPanel = read('src-tauri/android/NativeStatsPanel.kt')
  assert.match(statsPanel, /library\.statisticsSummary/)
})

test('D2: Route P1 single-engine MuPDF Worker, zero-spool pagewise-book:// streaming, and dead-weight pruning', () => {
  const pkg = JSON.parse(read('package.json'))
  assert.equal('@embedpdf/pdfium' in (pkg.dependencies ?? {}), false, '@embedpdf/pdfium must be retired')
  assert.equal('test:paper-context' in (pkg.scripts ?? {}), false, 'dead paper-context script removed')
  const worker = read('src/services/pdfRaster.worker.ts')
  for (const cap of ['fetchUrlRangeBuffer', 'textModel', 'links', 'outline', 'search', 'exportAnnotatedPdf', 'tileRect', 'bytes = null']) {
    assert.ok(worker.includes(cap), `pdfRaster.worker.ts missing ${cap}`)
  }
  const bookStream = read('src-tauri/src/book_stream.rs')
  assert.match(bookStream, /PARTIAL_CONTENT/)
  assert.match(bookStream, /\/local\//)
  assert.match(bookStream, /\/saf\//)
  assert.match(bookStream, /"OPTIONS"/)
  assert.match(bookStream, /Access-Control-Allow-Headers/)
  assert.match(bookStream, /X-Pagewise-Size/)
  assert.match(bookStream, /map_saf_error/)
  const libRs = read('src-tauri/src/lib.rs')
  assert.match(libRs, /native_pages::native_library_command/)
  const nativePagesRs = read('src-tauri/src/native_pages.rs')
  assert.match(nativePagesRs, /pub async fn native_library_command/)
  const nativeStatePlugin = read('src-tauri/android/NativeStatePlugin.kt')
  assert.match(nativeStatePlugin, /fun library\(invoke: Invoke\)/)
  assert.match(nativeStatePlugin, /ALLOWED_LIBRARY_COMMANDS/)
  assert.ok(existsSync(join(READER_ROOT, 'src/storage/rangeFile.ts')))
  const settings = read('src/stores/settings.ts')
  assert.match(settings, /merged\.pdf\.renderer = 'mupdf'/)
  assert.match(settings, /observeTimer = setTimeout\(drainObserved, 250\)/)
  const wordGuide = read('src/services/readingModes/wordGuide.ts')
  assert.match(wordGuide, /import\('\.\/zhMergeWords\.ts'\)/)
  const readingModes = read('src/composables/useReadingModes.ts')
  assert.match(readingModes, /!settings\.readingMode\.wordGuide\.enabled \|\| settings\.pagewiseCompanion\.level !== 'basic'/)
  const distAssets = join(READER_ROOT, 'dist/assets')
  if (existsSync(distAssets)) {
    const pdfiumFiles = readdirSync(distAssets).filter(f => /pdfium/i.test(f))
    assert.deepEqual(pdfiumFiles, [], 'dist/assets must contain zero pdfium artifacts')
  }
})

test('D3: sub-25ms dirty-rect EPD, immediate REGAL overlay repaint, live erase-move, and stroke anchors', () => {
  const bridge = read('src-tauri/android/OnyxSdkBridge.kt')
  for (const token of ['UpdateMode.valueOf("A2")', 'fun pulseDirtyRect', 'fun pulseCssDirtyRect', 'fun repaintSurfaceImmediate', 'fun clearAndResyncRawDrawing', '"erase-move"']) {
    assert.ok(bridge.includes(token), `OnyxSdkBridge.kt missing ${token}`)
  }
  const mainAct = read('src-tauri/android/MainActivity.kt')
  assert.match(mainAct, /repaintSurfaceImmediate\(nativeBackView, "regal"\)/)
  assert.match(mainAct, /fun pulseEpdDirtyRect/)
  assert.match(mainAct, /fun clearScribbleRawOverlay/)
  const mainTs = read('src/main.ts')
  assert.match(mainTs, /pulsePressRect/)
  const scribble = read('src/services/onyxScribble.ts')
  assert.match(scribble, /interface OnyxStrokeAnchor/)
  assert.match(scribble, /'erase-move'/)
  const inkLayer = read('src/components/OnyxInkLayer.vue')
  assert.match(inkLayer, /clearScribbleRawOverlay/)
})

test('D4: Swiss editorial UI, zero-rgba E-Ink overlay, CJK optical punctuation, footnotes, bilingual stage, and citation peek', () => {
  const css = read('src/styles/main.css')
  assert.match(css, /--overlay:\s*transparent;/)
  assert.doesNotMatch(css, /\.lr-eink\[data-reader-theme="dark"\][\s\S]*?--overlay:\s*rgba/)
  const typo = read('src/services/readerTypography.ts')
  for (const prop of ['text-spacing-trim: trim-start;', 'text-autospace: normal;', '"halt" 1, "vhal" 1, "chws" 1']) {
    assert.ok(typo.includes(prop), `readerTypography.ts missing ${prop}`)
  }
  const paginator = read('src/vendor/foliate/paginator.js')
  assert.match(paginator, /#schedulePrefetchAdjacent/)
  const settingsUi = read('src-tauri/android/NativeStatsSettingsUi.kt')
  assert.match(settingsUi, /wide = width >= NativeUi\.dp\(context, 640\)/)
  const settingsPanel = read('src-tauri/android/NativeSettingsPanel.kt')
  assert.match(settingsPanel, /fun updateLightGaugeInPlace/)
  assert.match(settingsPanel, /fun onWebReady\(\)/)
  const mgmtHost = read('src-tauri/android/NativeManagementHost.kt')
  assert.match(mgmtHost, /pages\.onWebReady\(\)/)
  const fontsCss = read('public/fonts/fonts.css')
  assert.doesNotMatch(fontsCss, /local\("(?:serif|sans-serif)"\)/)
  assert.match(fontsCss, /"PW WenKai Screen"[\s\S]*?local\("Noto Serif CJK SC"\)/)
  for (const rel of [
    'src/composables/useEpubFootnotes.ts',
    'src/composables/useBilingualStage.ts',
    'src/composables/usePdfCitationPeek.ts',
    'src/components/PdfCitationPeek.vue',
  ]) {
    assert.ok(existsSync(join(READER_ROOT, rel)), `Missing D4 module ${rel}`)
  }
})

test('D5: O(1) speechSourceVersion fingerprint, streaming appendStream, and zero-flash E-Ink TTS', () => {
  const session = read('src/services/nativeSpeechSession.ts')
  assert.match(session, /STREAM_FINGERPRINT_WINDOW = 128 \* 1024/)
  assert.match(session, /appendStream/)
  const service = read('src-tauri/android/NativeSpeechService.kt')
  assert.match(service, /"appendStream"/)
  const reader = read('src/views/ReaderView.vue')
  assert.match(reader, /\.lr-eink \.tts-mini-dot[\s\S]*?animation:\s*none\s*!important/)
  assert.match(reader, /BOOKMARK_THROTTLE_MS = 15_000/)
  assert.match(reader, /flushListenBookmark/)
})

test('D6: grounded AI artifacts, omnibox, ExportPlugin extensions, academic PKM matrix, and companion fix', () => {
  const exportPlugin = read('src-tauri/android/ExportPlugin.kt')
  assert.match(exportPlugin, /\\.\(\?:zip\|md\|bib\|json\|tsv\|pdf\)\$/)
  const archiveExport = read('src/services/archiveExport.ts')
  assert.match(archiveExport, /exportTextToDevice/)
  assert.match(archiveExport, /exportBytesToDevice/)
  for (const rel of [
    'src/services/aiArtifacts.ts',
    'src/components/UnifiedReadingAssistant.vue',
    'src/components/KnowledgeOmnibox.vue',
    'src/services/academicExport.ts',
  ]) {
    assert.ok(existsSync(join(READER_ROOT, rel)), `Missing D6 module ${rel}`)
  }
  const academic = read('src/services/academicExport.ts')
  for (const fn of ['formatObsidianMarkdown', 'formatBibTeX', 'formatCslJson', 'formatAnkiTsv', 'exportAnnotatedPdfFile']) {
    assert.ok(academic.includes(fn), `academicExport.ts missing ${fn}`)
  }
  const detail = read('src/views/BookDetailView.vue')
  assert.match(detail, /theme\.annotationIds/)
  assert.match(detail, /exportTextToDevice/)
  assert.doesNotMatch(detail, /a\.download =/)
  const manager = read('src/components/ReadingManagerDialog.vue')
  assert.match(manager, /exportTextToDevice/)
  assert.doesNotMatch(manager, /a\.download =/)
  const companion = read('src/composables/usePagewiseCompanion.ts')
  assert.doesNotMatch(companion, /agg\.push\(raw\.text\.trim\(\)\)/)
})
