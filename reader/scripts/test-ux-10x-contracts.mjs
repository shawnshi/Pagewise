import assert from 'node:assert/strict'
import { test } from 'node:test'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const ROOT = resolve(import.meta.dirname, '..')
const read = rel => readFileSync(resolve(ROOT, rel), 'utf8')

const { ReadingJumpHistory } = await import('../src/services/readingJumpHistory.ts')

test('Phase A1: ReadingJumpHistory tracks bounded back/forward steps and clears forward on branch', () => {
  const hist = new ReadingJumpHistory(3)
  assert.equal(hist.canBack(), false)
  assert.equal(hist.canForward(), false)

  hist.push({ loc: 'cfi-1', label: 'P1' })
  hist.push({ loc: 'cfi-1', label: 'P1 dup' })
  assert.equal(hist.backCount(), 1, 'consecutive duplicate locations should be deduplicated')

  hist.push({ loc: 'cfi-2', label: 'P2' })
  hist.push({ loc: 'cfi-3', label: 'P3' })
  hist.push({ loc: 'cfi-4', label: 'P4' })
  assert.equal(hist.backCount(), 3, 'history must obey maxSize bound')
  assert.equal(hist.peekBack().loc, 'cfi-4')

  const back1 = hist.goBack({ loc: 'cfi-5', label: 'P5' })
  assert.equal(back1.loc, 'cfi-4')
  assert.equal(hist.canForward(), true)
  assert.equal(hist.forwardCount(), 1)
  assert.equal(hist.peekForward().loc, 'cfi-5')

  const fwd1 = hist.goForward({ loc: 'cfi-4', label: 'P4' })
  assert.equal(fwd1.loc, 'cfi-5')
  assert.equal(hist.canForward(), false)

  hist.goBack({ loc: 'cfi-5', label: 'P5' })
  hist.push({ loc: 'cfi-branch', label: 'P6' })
  assert.equal(hist.canForward(), false, 'new jump must discard forward stack')

  hist.clear()
  assert.equal(hist.canBack(), false)
  assert.equal(hist.canForward(), false)
})

test('Phase A2: EPUB ReaderView exposes quick typography, corner bookmark, stepper, ETA, and history', () => {
  const src = read('src/views/ReaderView.vue')
  for (const token of [
    'ReadingJumpHistory',
    'cycleQuickLineHeight',
    'toggleQuickColumns',
    'corner-bookmark-btn',
    'search-stepper-bar',
    'reader-footer-eta',
    'goEpubBack',
    'goEpubForward',
    'stepSearchHit',
    'dismissSearchStepper',
  ]) {
    assert.ok(src.includes(token), `ReaderView.vue missing ${token}`)
  }
})

test('Phase A3: PDF ReaderView exposes persistent status, scrub preview, stepper, Markdown card, and color switcher', () => {
  const src = read('src/views/PdfReaderView.vue')
  for (const token of [
    'renderAiMarkdown',
    'pdf-mini-status',
    'pdf-corner-bookmark',
    'pdf-search-stepper',
    'pdf-scrub-bubble',
    'changeActivePdfAnnotationColor',
    'saveSelTrToNote',
    'activeAcademicQuadLabel',
    'chapterTitleForPage',
    'dismissPdfSearchStepper',
  ]) {
    assert.ok(src.includes(token), `PdfReaderView.vue missing ${token}`)
  }
  assert.match(src, /if\s*\(\s*scribbleEnabled\.value\s*\)\s*return/, 'scribble gesture guard must remain intact')
})

test('Phase B: OnyxInkLayer exposes ink hide toggle, persistent toolbar dock, and marker draft opacity', () => {
  const src = read('src/components/OnyxInkLayer.vue')
  for (const token of [
    'inkHidden',
    'toolbarDock',
    'pw-ink-toolbar-dock',
    'toggleInkHidden',
    'toggleToolbarDock',
    'is-bottom',
    "tool === 'marker' ? 0.38 : 1",
    '隐迹',
    '显迹',
    '置顶',
    '置底',
  ]) {
    assert.ok(src.includes(token), `OnyxInkLayer.vue missing ${token}`)
  }
})

test('Phase C: Native Android library ergonomics preserve architectural boundary and EN map coverage', () => {
  const actionsSrc = read('src/services/nativeLibraryActions.ts')
  assert.ok(actionsSrc.includes('lastReadBook'), 'nativeLibraryActions.ts must emit lastReadBook')

  const panelSrc = read('src-tauri/android/NativeLibraryPanel.kt')
  for (const token of ['fun turnPage', 'lastReadBook', '"statusFilter"']) {
    assert.ok(panelSrc.includes(token), `NativeLibraryPanel.kt missing ${token}`)
  }
  for (const forbidden of ['SharedPreferences', 'SQLiteDatabase', 'WebView(', 'android.webkit']) {
    assert.ok(!panelSrc.includes(forbidden), `NativeLibraryPanel.kt must not contain ${forbidden}`)
  }

  const ctrlSrc = read('src-tauri/android/NativePagesController.kt')
  for (const token of [
    'libraryPanel?.turnPage',
    'label("全刷")',
    'repaintManagementNow("gc")',
    '"全刷" to "Full refresh"',
    '"标记为在读" to "Mark as reading"',
    '"标记为想读" to "Mark as want to read"',
    '"标记为暂缓" to "Mark as paused"',
    '"标记为已读" to "Mark as finished"',
  ]) {
    assert.ok(ctrlSrc.includes(token), `NativePagesController.kt missing ${token}`)
  }
})

test('Phase D (Settings & Stats 10x + Recovery Fix): eliminate conflict/nav deadlock and enforce architectural boundaries', () => {
  const settingsTs = read('src/stores/settings.ts')
  assert.ok(settingsTs.includes("p.path[0] === 'readingMode' && p.path[1] === 'eink'"), 'settings.ts must allow retrying eink scalar drafts')

  const nativePagesTs = read('src/services/nativePages.ts')
  assert.ok(nativePagesTs.includes("action: 'navigateBlocked'"), 'nativePages.ts must notify native host when navigation is blocked')

  const pluginKt = read('src-tauri/android/NativePagesPlugin.kt')
  assert.ok(pluginKt.includes('"navigateBlocked"'), 'NativePagesPlugin.kt must route navigateBlocked')

  const nativePagesRs = read('src-tauri/src/native_pages.rs')
  assert.ok(nativePagesRs.includes('"navigateBlocked"'), 'native_pages.rs must allow navigateBlocked IPC action')

  const vaultKt = read('src-tauri/android/NativeCredentialVault.kt')
  assert.ok(vaultKt.includes('copy.remove(KEY_VERSION_MARKER)'), 'NativeCredentialVault.kt must strip aiVaultVersion from hydrated runtime JSON')

  const hostKt = read('src-tauri/android/NativeManagementHost.kt')
  assert.ok(hostKt.includes('fun navigateBlocked('), 'NativeManagementHost.kt must forward navigateBlocked')

  const ctrlKt = read('src-tauri/android/NativePagesController.kt')
  for (const token of [
    'fun onNavigateBlocked(',
    'private fun applyPreferencesRaw(',
    'onPreferencesSynced = ::applyPreferencesRaw',
    'listOf(label("核对未保存设置 / 恢复") to ::showSettingsRecovery)',
  ]) {
    assert.ok(ctrlKt.includes(token), `NativePagesController.kt missing ${token}`)
  }

  const settingsKt = read('src-tauri/android/NativeSettingsPanel.kt')
  for (const token of [
    'syncPreferencesFromRaw',
    'handlePatchFailure',
    'markRecoveryRequired',
    'inspectRecoveryStateQuietly',
    'applyReadingPreset',
    'stepReadingSetting',
    'groupSummaryText',
    'rebuildSearchResults',
    'showSaveConfirmation',
  ]) {
    assert.ok(settingsKt.includes(token), `NativeSettingsPanel.kt missing ${token}`)
  }

  const statsKt = read('src-tauri/android/NativeStatsPanel.kt')
  for (const token of [
    'quickPatchGoal',
    'weekTotalSec',
    'periodKpiRow',
    'maxBookSec',
    'monthTotalSec',
    'foreEdgeProgressBar',
  ]) {
    assert.ok(statsKt.includes(token), `NativeStatsPanel.kt missing ${token}`)
  }

  for (const [name, src] of [
    ['NativeSettingsPanel.kt', settingsKt],
    ['NativeStatsPanel.kt', statsKt],
  ]) {
    for (const forbidden of ['SharedPreferences', 'SQLiteDatabase', 'WebView(', 'android.webkit']) {
      assert.ok(!src.includes(forbidden), `${name} must not contain ${forbidden}`)
    }
  }
})

test('Phase E (Library, Reading & All Notes 10x UX): sort/color filters, reading workbench, note quick actions & contracts', () => {
  const actionsTs = read('src/services/nativeLibraryActions.ts')
  assert.ok(actionsTs.includes("state.sortBy === 'recent'"), 'nativeLibraryActions.ts must keep recent reading order by default while enabling canonical reading sorts')
  assert.ok(actionsTs.includes('pinnedFirst: !_reading'), 'nativeLibraryActions.ts must map canonical sorts uniformly')

  const repoKt = read('src-tauri/android/NativeLibraryRepository.kt')
  assert.ok(repoKt.includes('setOf("query", "bookId", "offset", "limit", "filter", "color", "sort")'), 'NativeLibraryRepository.kt must allowlist color and sort on annotations')
  assert.ok(repoKt.includes('if (sort == "oldest") " ORDER BY a.created_at ASC,a.id"'), 'NativeLibraryRepository.kt must support oldest/newest sort')

  const libKt = read('src-tauri/android/NativeLibraryPanel.kt')
  for (const token of [
    'var readingViewMode = "list"',
    'private val openBookNotes: ((JSONObject) -> Unit)? = null',
    'private fun buildTopPagerBar(',
    'private fun buildResumeCard(',
    'totalPageCount > 1',
    'private fun sortShortLabel(',
    'private fun activeAdvancedFilterCount(',
    'toggleManage()',
    'userAction("importBooks")',
  ]) {
    assert.ok(libKt.includes(token), `NativeLibraryPanel.kt missing ${token}`)
  }
  assert.ok(!libKt.includes('buildReadingDeskSummary'), 'NativeLibraryPanel.kt must not duplicate reading status summary')
  assert.ok(!libKt.includes('isReadingHero'), 'NativeLibraryPanel.kt must not render resume hero on Reading page')
  for (const forbidden of ['SharedPreferences', 'SQLiteDatabase', 'WebView(', 'android.webkit']) {
    assert.ok(!libKt.includes(forbidden), `NativeLibraryPanel.kt must not contain ${forbidden}`)
  }

  const ctrlKt = read('src-tauri/android/NativePagesController.kt')
  for (const token of [
    'private var noteColorFilter = ""',
    'private var noteSort = "newest"',
    'private var noteViewMode = "grouped"',
    'private var activeNotesMenuActions:',
    'private fun updateNotesSummary(',
    'private fun noteTextAction(',
    'private fun openNotesFilterDialog(',
    'private fun copyNoteToClipboard(',
    '"library.annotationPatch"',
    'openBookNotes = { book ->',
    'label("笔记")',
    '"笔记" to "Notes"',
    '"全部色标" to "All colors"',
    '"按书分组" to "By book"',
    '"时间线" to "Timeline"',
    '"最新优先" to "Newest first"',
    '"最早优先" to "Oldest first"',
    '"清空筛选" to "Reset filters"',
    '"复制" to "Copy"',
    '"切换色标" to "Change role"',
    '"写想法" to "Write thought"',
    '"筛选与排序" to "Filter & sort"',
    '"全部记录" to "All records"',
  ]) {
    assert.ok(ctrlKt.includes(token), `NativePagesController.kt missing ${token}`)
  }
})

test('Phase F (E-Ink Reading Stage & Editorial Design 10x): marginals, hairline quick rail, edge progress, monochrome & PDF folio', () => {
  const readerVue = read('src/views/ReaderView.vue')
  for (const token of [
    'readerClock',
    'epub-edge-progress',
    'eink-font-readout',
    'eink-quick-sep',
    'eink-light-gauge',
    'panel-head',
    'panel-close-btn',
    '.reader.eink-reduced-motion',
    '--brand: var(--text)',
  ]) {
    assert.ok(readerVue.includes(token), `ReaderView.vue missing ${token}`)
  }

  const pdfVue = read('src/views/PdfReaderView.vue')
  for (const token of [
    'cyclePdfContrast',
    'pdfContrastLabel',
    'pdfClock',
    'pdf-folio-progress',
    'eink-light-gauge',
    '.paper.eink-reduced-motion',
    '--brand: var(--text)',
    'background: var(--bg);',
  ]) {
    assert.ok(pdfVue.includes(token), `PdfReaderView.vue missing ${token}`)
  }

  const tocVue = read('src/components/TocList.vue')
  assert.ok(tocVue.includes('border-inline-start-color: var(--text)'), 'TocList.vue must use crisp monochrome active indicator')
  assert.ok(tocVue.includes('border-bottom: 1px solid'), 'TocList.vue must include editorial hairline separator rhythm')

  for (const token of [
    "setAttribute('max-block-size', '4096px')",
    'watch(barsVisible, () => updateMarginals())',
    "alignItems = 'flex-end'",
    "if (effectiveFlow.value !== 'scrolled') return 0",
  ]) {
    assert.ok(readerVue.includes(token), `ReaderView.vue missing EPUB bottom margin fix: ${token}`)
  }

  const readerThemeTs = read('src/services/readerTheme.ts')
  const readerTypoTs = read('src/services/readerTypography.ts')
  for (const fileText of [readerThemeTs, readerTypoTs]) {
    assert.ok(fileText.includes('orphans: 1'), 'EPUB typography CSS must include orphans: 1')
    assert.ok(fileText.includes('widows: 1'), 'EPUB typography CSS must include widows: 1')
  }
})

test('Phase G (Native Editorial Design System 10x): borderless underline tabs, single hairline control rails, outlined row CTAs & commonplace book notes', () => {
  const uiKt = read('src-tauri/android/NativeUi.kt')
  for (const token of [
    'fun styleEditorialTab(',
    'fun styleEditorialRailItem(',
    'fun railSeparator(',
    'fun bottomRuleBackground(',
    'fun editorialSearchBackground(',
    'fun outlinedActionButton(',
    'marginStart = if (vertical) 0 else NativeUi.dp(context, 8)',
  ]) {
    assert.ok(uiKt.includes(token), `NativeUi.kt missing ${token}`)
  }

  const libKt = read('src-tauri/android/NativeLibraryPanel.kt')
  for (const token of [
    'NativeUi.styleEditorialTab(',
    'NativeUi.styleEditorialRailItem(',
    'NativeUi.railSeparator(',
    'NativeUi.editorialSearchBackground(',
    'NativeUi.outlinedActionButton(',
    'if (pages > 1) {',
  ]) {
    assert.ok(libKt.includes(token), `NativeLibraryPanel.kt missing ${token}`)
  }
  assert.ok(!libKt.includes('类别（全库数量）'), 'NativeLibraryPanel.kt must omit redundant category header noise')

  const ctrlKt = read('src-tauri/android/NativePagesController.kt')
  for (const token of [
    'NativeUi.styleEditorialTab(',
    'NativeUi.styleEditorialRailItem(',
    'NativeUi.editorialSearchBackground(',
    'NativeUi.outlinedActionButton(',
    'NativeUi.bottomRuleBackground(',
  ]) {
    assert.ok(ctrlKt.includes(token), `NativePagesController.kt missing ${token}`)
  }
  const noteRowStart = ctrlKt.indexOf('private fun noteRow(')
  const noteRowEnd = ctrlKt.indexOf('private fun editNote(', noteRowStart)
  assert.ok(noteRowStart >= 0 && noteRowEnd > noteRowStart, 'NativePagesController.kt must define noteRow before editNote')
  const noteRowBlock = ctrlKt.slice(noteRowStart, noteRowEnd)
  assert.ok(
    !noteRowBlock.includes('NativeUi.card('),
    'NativePagesController.kt noteRow must not wrap entries in boxed NativeUi.card',
  )
})

test('Phase H (Reading Statistics Editorial Design 10x): underline tabs, broadsheet KPIs, 7-day visual bars, Tufte DailyBars & full-width heatmap', () => {
  const statsUiKt = read('src-tauri/android/NativeStatsSettingsUi.kt')
  for (const token of [
    'fun editorialSection(',
    'fun editorialKpiCell(',
    'fun editorialMetricHero(',
  ]) {
    assert.ok(statsUiKt.includes(token), `NativeStatsSettingsUi.kt missing ${token}`)
  }

  const statsKt = read('src-tauri/android/NativeStatsPanel.kt')
  for (const token of [
    'NativeUi.styleEditorialTab(',
    'NativeUi.styleEditorialRailItem(',
    'ui.editorialSection(',
    'ui.editorialKpiCell(',
    'ui.editorialMetricHero(',
    'leftLabelWidthPx(',
    'compactDuration(',
  ]) {
    assert.ok(statsKt.includes(token), `NativeStatsPanel.kt missing ${token}`)
  }

  const ctrlKt = read('src-tauri/android/NativePagesController.kt')
  const barsStart = ctrlKt.indexOf('private inner class DailyBars(')
  const barsEnd = ctrlKt.indexOf('private fun clearSectionScrollListener(', barsStart)
  assert.ok(barsStart >= 0 && barsEnd > barsStart, 'NativePagesController.kt must define DailyBars')
  const barsBlock = ctrlKt.slice(barsStart, barsEnd)
  assert.ok(barsBlock.includes('NativeUi.divider('), 'DailyBars must render subtle E-Ink reference gridlines')
  assert.ok(barsBlock.includes('dp(26).toFloat()'), 'DailyBars must clamp bar width for proportional clarity')
})

test('Phase I (Full-App Editorial Paper & Ink Unification): borderless settings, detail, recommendations, manual & Web reader panels', () => {
  const statsUiKt = read('src-tauri/android/NativeStatsSettingsUi.kt')
  for (const token of [
    'fun editorialNavItem(',
    'fun updateEditorialNavItem(',
    'fun editorialFrontLightGauge(',
  ]) {
    assert.ok(statsUiKt.includes(token), `NativeStatsSettingsUi.kt missing ${token}`)
  }

  const settingsKt = read('src-tauri/android/NativeSettingsPanel.kt')
  for (const token of [
    'ui.editorialSection(',
    'ui.editorialNavItem(',
    'NativeUi.editorialSearchBackground(',
    'NativeUi.styleEditorialRailItem(',
    'ui.editorialFrontLightGauge(',
  ]) {
    assert.ok(settingsKt.includes(token), `NativeSettingsPanel.kt missing ${token}`)
  }
  assert.ok(!settingsKt.includes('ui.card('), 'NativeSettingsPanel.kt must not wrap groups/search in boxed ui.card')

  const ctrlKt = read('src-tauri/android/NativePagesController.kt')
  const bookStart = ctrlKt.indexOf('private fun renderBook(')
  const bookEnd = ctrlKt.indexOf('private fun bookToc(', bookStart)
  assert.ok(bookStart >= 0 && bookEnd > bookStart, 'NativePagesController.kt must define renderBook')
  const bookBlock = ctrlKt.slice(bookStart, bookEnd)
  for (const token of [
    'NativeUi.styleEditorialTab(',
    'NativeUi.editorialSectionHeader(',
    'NativeUi.editorialDetailPair(',
  ]) {
    assert.ok(bookBlock.includes(token), `renderBook missing ${token}`)
  }
  assert.ok(!bookBlock.includes('NativeUi.card('), 'renderBook must not wrap detail tabs in boxed NativeUi.card')
  assert.ok(!bookBlock.includes('setBackgroundColor(Color.BLACK)'), 'renderBook must not stamp black format stickers over cover art')

  const manualStart = ctrlKt.indexOf('private fun manual()')
  const manualEnd = ctrlKt.indexOf('private fun manualLink(', manualStart)
  assert.ok(manualStart >= 0 && manualEnd > manualStart, 'NativePagesController.kt must define manual')
  const manualBlock = ctrlKt.slice(manualStart, manualEnd)
  assert.ok(manualBlock.includes('NativeUi.styleEditorialTab('), 'manual must use underline editorial tabs on narrow viewports')
  assert.ok(!manualBlock.includes('NativeUi.card('), 'manual must not wrap article body in boxed NativeUi.card')

  const recKt = read('src-tauri/android/NativeBookRecommendationsPanel.kt')
  for (const token of [
    'NativeUi.editorialSectionHeader(',
    'NativeUi.bottomRuleBackground(',
    'NativeUi.outlinedActionButton(',
  ]) {
    assert.ok(recKt.includes(token), `NativeBookRecommendationsPanel.kt missing ${token}`)
  }
  assert.ok(!recKt.includes('NativeUi.card('), 'NativeBookRecommendationsPanel.kt must not wrap items in boxed NativeUi.card')

  const typoVue = read('src/components/TypographyPanel.vue')
  assert.ok(typoVue.includes('outline: 2px solid var(--border-strong)'), 'TypographyPanel.vue must use explicit outline focus ring')
  assert.ok(typoVue.includes('box-shadow: none'), 'TypographyPanel.vue preview must omit drop/inset shadows')

  const cardVue = read('src/components/PagewiseCompanionCard.vue')
  assert.ok(!cardVue.includes('box-shadow: var(--shadow-lg)'), 'PagewiseCompanionCard.vue must not use shadow-lg')
  assert.ok(cardVue.includes('border-inline-start: 3px solid var(--border-strong)'), 'PagewiseCompanionCard.vue translation must use editorial ink rule')

  const pdfAiVue = read('src/components/PdfReadingAssistant.vue')
  assert.ok(pdfAiVue.includes('flex: 1 1 auto'), 'PdfReadingAssistant.vue docked messages must fill available height')
  assert.ok(pdfAiVue.includes('box-shadow: none'), 'PdfReadingAssistant.vue must omit box-shadow')
})
