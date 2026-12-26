<script setup lang="ts">
import { computed, defineAsyncComponent, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { blocksReaderTurn, createReaderContext, createReaderSession, isReaderInteractive, readerBackTarget } from '../services/readerSession'
import { getStorage, type AnnotationRec, type BookMeta } from '../storage'
import { RangeBackedFile, probeBookStreamSize } from '../storage/rangeFile'
import { useSettings, resolveEffectiveTypography, prepareTypographyCommit, isEinkHardwareEnvironment } from '../stores/settings'
import { computeRemainingWidthMm, mmPerCssPx } from '../stores/layout'
import { useLibrary } from '../stores/library'
import { isSupportedBookFormat, isTextLike } from '../services/format'
import { convertToEpub, TEXT_EPUB_LAYOUT } from '../services/textToEpub'
import { layoutWitness, sameLayoutWitness } from '../services/performanceLayout'
import { readerActivityKey } from '../services/readerActivity'
import { getReaderCSS, resolveReaderColors, resolveReaderTheme, HIGHLIGHT_COLORS, annotationLineStyle, annotationLabelKey, annotationSwatchStyle, listenMarkStyle, type ListenMarkStyle } from '../services/readerTheme'
import { resolvedTheme } from '../services/appearance'
import { setPageBarsDark, setSystemBarsHidden, setKeepScreenOn } from '../services/systemBars'
import { injectFontIntoDoc, injectBundledFontsIntoDoc, resolveFontFamily, measureTextScale } from '../services/fonts'
import { isTauri } from '../storage/types'
import { listVoicesSorted, warmUpSpeech, resetEdgeFailure } from '../services/tts'
import { systemTts, isNativeSystemTts, systemVoiceHintKey, systemTtsErrorKey } from '../services/systemTts'
import { speechSourceVersion, type NativeSpeechSnapshot } from '../services/nativeSpeechSession'
import { ListenPlayer, type ListenFeed } from '../services/listenPlayer'
import { SentenceCursor, loadListenBookmark, saveListenBookmark, agoBucket, type CursorPos, type ListenBookmark } from '../services/readAloud'
import { readingArea, followTarget, jumpLine, isOnScreen, followHeld, scrollMotion, type Area } from '../services/readingFocus'
import { EDGE_VOICES, edgeAvailable, playAudio } from '../services/edgeTts'
import type { KokoroVoice } from '../services/kokoroVoices'
import { localPack, localTtsSynthesize, refreshLocalPack, localTtsAvailable } from '../services/localTts'
const LocalTtsPack = defineAsyncComponent(() => import('../components/LocalTtsPack.vue'))
const KOKORO_VOICES = ref<readonly KokoroVoice[]>([])
const DEFAULT_KOKORO_SID = ref(0)
let kokoroLabelFn: ((v: KokoroVoice, lang: 'zh' | 'en') => string) | null = null
const kokoroVoiceLabel = (v: KokoroVoice, lang: 'zh' | 'en') => kokoroLabelFn ? kokoroLabelFn(v, lang) : v.name
async function ensureKokoroCatalog() {
  if (kokoroLabelFn || !localTtsAvailable()) return
  const mod = await import('../services/kokoroVoices')
  KOKORO_VOICES.value = mod.KOKORO_VOICES
  DEFAULT_KOKORO_SID.value = mod.DEFAULT_KOKORO_SID
  kokoroLabelFn = mod.kokoroVoiceLabel
}
import LevelSlider from '../components/LevelSlider.vue'
import { useReadingTimer } from '../composables/useReadingTimer'
import { usePortraitView } from '../composables/usePortraitView'
import { effectiveReaderLayout, portraitSpacing } from '../services/portraitLayout'
import { autoSpeedKey, stepAutoSpeed } from '../services/autoReadSpeed'
import { TTS_RATE_MAX, TTS_RATE_MIN, TTS_RATE_STOPS, rateText } from '../services/ttsRate'
import { toast } from '../services/toast'
import { t } from '../i18n'
import { searchBook, type SearchHit } from '../services/bookSearch'
import { chatStream, aiConfigured, buildReaderMessages, readerRangeExcerpt, explainPrompt, READER_QUESTION_LIMIT, type ReaderAssistantContext, type ReaderAssistantMessage } from '../services/ai'
import { renderAiMarkdown } from '../services/aiMarkdown'
import { ReadingJumpHistory } from '../services/readingJumpHistory'
import TocList, { type TocItem } from '../components/TocList.vue'
import ReadingModePanel from '../components/ReadingModePanel.vue'
import TypographyPanel, { type TypographySection } from '../components/TypographyPanel.vue'
import { getTypographyAnchor, typographyPageMetrics, type TypographyApplyPayload } from '../services/readerTypography'
import { resolveBookTypographyContext, createTypographyBookOwner, prepareTypographyDocument, UNKNOWN_TYPOGRAPHY_CONTEXT, type BookTypographyContext } from '../services/readerTypographyContext'
import { TYPOGRAPHY_POLICY_VERSION } from '../services/readerTypographyProfiles'
import { applyTypographyDocumentMode } from '../services/readerTypographyDocument'
import { restorableView } from '../services/navigationSession'
import { annotationIdForDraft, createDebouncedDraftSaver, listDrafts, loadNoteDraft, removeNoteDraft, saveNoteDraft, type DebouncedDraftSaver } from '../services/noteDrafts'
import ReadingModeMini from '../components/ReadingModeMini.vue'
import { useReadingModes } from '../composables/useReadingModes'
import ReadingModeLayer from '../components/ReadingModeLayer.vue'
import OnyxInkLayer from '../components/OnyxInkLayer.vue'
import { onyxEpd } from '../services/onyxEpd'
import { onyxFrontLight, type OnyxLightPresetId } from '../services/onyxFrontLight'
import { onyxNativeAccelerator } from '../services/onyxNativeAccelerator'
import { EinkStreamAggregator } from '../services/einkStreamAggregator'
import { useEpubFootnotes } from '../composables/useEpubFootnotes'
import { useBilingualStage } from '../composables/useBilingualStage'
import { useEpdLifecycleCoordinator } from '../composables/useEpdLifecycleCoordinator'
import FootnoteCitationPopover from '../components/FootnoteCitationPopover.vue'
import EditorialMarginColumn from '../components/EditorialMarginColumn.vue'
import { semanticGesturePrompt, type SemanticGestureResult } from '../services/semanticInk'
import { buildContextualIntentChips } from '../services/aiContextChips'
import { effectiveBookPrivacyLevel, privacyLevelLabel, type BookAiPrivacyLevel } from '../services/aiPrivacyFence'
import { saveAiArtifact } from '../services/aiArtifacts'
import { chunkTextBlocks, knowledgeIndex } from '../services/knowledgeIndex'
import { formatRetrievedEvidenceBlocks, verifyAndSanitizeCitations, type GroundedEvidenceRef } from '../services/citationGuard'
import { shouldShowCatchUpBanner, createDwellPrefetchController } from '../services/predictivePrefetch'
import { enqueueOfflineAiTask, drainOfflineAiQueue } from '../services/aiTaskQueue'
import PagewiseCompanionToggle from '../components/PagewiseCompanionToggle.vue'
import PagewiseCompanionConsent from '../components/PagewiseCompanionConsent.vue'
import PagewiseCompanionCard from '../components/PagewiseCompanionCard.vue'
import PagewiseCompanionChapterCard from '../components/PagewiseCompanionChapterCard.vue'
import PagewiseCompanionOutline from '../components/PagewiseCompanionOutline.vue'
import PagewiseCompanionSkim from '../components/PagewiseCompanionSkim.vue'
import PagewiseCompanionStatus from '../components/PagewiseCompanionStatus.vue'
import AppIcon from '../components/AppIcon.vue'
import BookEndRecommendationsDialog from '../components/BookEndRecommendationsDialog.vue'
import { createReaderEndRecommendationGate } from '../services/readerEndRecommendations.ts'
import { usePagewiseCompanion } from '../composables/usePagewiseCompanion'
import { companionThemeName } from '../services/PagewiseCompanion/theme'
import type { ReadingModeProgress } from '../services/readingModes/progress'
import { buildSmartToc, findCurrentSmartItem, flattenToc } from '../services/smartToc'
import {
  sectionSizes, sectionPageCounts, fallbackBytesPerPage, pagePosition, pageToFraction, fractionToPage, parseJumpInput,
  type PageMeasure, type PagePosition,
} from '../services/readerPages'
import { countSpeechChars, recordPace, paceCps, humanizeDuration, finishClock, type SpeechPace } from '../services/listenEta'

const route = useRoute()
const router = useRouter()
const settings = useSettings()
watch(() => settings.ttsEngine, engine => { if (engine === 'local') void ensureKokoroCatalog() }, { immediate: true })
const library = useLibrary()
const bookId = String(route.params.id)

const container = ref<HTMLElement>()
const meta = ref<BookMeta>()
const scribbleEnabled = ref(false)
const pendingTypography = ref<TypographyApplyPayload | null>(null)
const typographyApplying = ref(false)
const typographyFontWarning = ref(false)
// Scene refs exist before typography getters so mode initialization cannot hit a TDZ.
const lateModes = shallowRef<ReturnType<typeof useReadingModes>>()
const lateCompanion = shallowRef<ReturnType<typeof usePagewiseCompanion>>()
const bookTypographyContext = shallowRef<BookTypographyContext>({ ...UNKNOWN_TYPOGRAPHY_CONTEXT })
const typographyDpr = ref(globalThis.devicePixelRatio || 1)
const typographyTextScale = ref(measureTextScale(document) ?? 1)
const typographyViewport = ref({ width: window.innerWidth, height: window.innerHeight })
const wideReaderViewport = computed(() => typographyViewport.value.width > 820)
const effectiveTypography = computed(() => {
  const context = bookTypographyContext.value
  const pending = pendingTypography.value
  const candidate = pending ? prepareTypographyCommit(settings, { ...pending, textLayoutProtected: !!context.protectedLayout }) : settings
  const resolved = resolveEffectiveTypography({ baseReaderPrefs: settings.reader, language: context.language, bookId,
    languagesMap: candidate.typographyLanguages, booksMap: candidate.typographyBooks,
    profile: context.profile, protectedLayout: !!context.protectedLayout,
    calibration: settings.typographyCalibration, dpr: typographyDpr.value, textScale: typographyTextScale.value,
    viewportWidth: Math.min(typographyViewport.value.width, window.screen.width || Infinity, window.screen.height || Infinity),
    einkDevice: lateModes.value?.einkDevice ?? (isEinkHardwareEnvironment() || !!settings.readingMode.eink.enabled) })
  if (resolved.source === 'base' && lateModes.value?.largeTextOn.value) {
    return { ...resolved, fontSize: settings.reader.fontSize, lineHeight: settings.reader.lineHeight }
  }
  return resolved
})
const publicationBaseline = computed(() => !!effectiveTypography.value.publicationBaseline && !bookTypographyContext.value.protectedLayout)
const effectiveReader = computed(() => ({ ...settings.reader, ...effectiveTypography.value,
  theme: publicationBaseline.value ? 'light' as const : effectiveTypography.value.theme ?? settings.reader.theme }))
const loading = ref(true)
const error = ref('')
const isTouchDevice = typeof window !== 'undefined' && ('ontouchstart' in window || (typeof navigator !== 'undefined' && navigator.maxTouchPoints > 0))
const epubQuickLightOpen = ref(false)
const frontLightState = ref(onyxFrontLight.getState())
function applyEpubLightPreset(preset: OnyxLightPresetId) {
  frontLightState.value = onyxFrontLight.applyPreset(preset)
}
function stepEpubLight(kind: 'cold' | 'warm', delta: number) {
  const cur = kind === 'cold' ? frontLightState.value.cold : frontLightState.value.warm
  frontLightState.value = kind === 'cold' ? onyxFrontLight.setCold(cur + delta) : onyxFrontLight.setWarm(cur + delta)
}
function applyQuickTypographyPatch(patch: Partial<{ fontSize: number; lineHeight: number; maxColumnCount: 1 | 2 }>) {
  const bookOverrides = settings.typographyBooks?.[bookId]
  const lang = bookTypographyContext.value.language || ''
  const langOverrides = lang ? settings.typographyLanguages?.[lang] : undefined
  const hasBookOverrides = !!(bookOverrides && Object.keys(bookOverrides).length > 0)
  const hasLangOverrideForPatch = !!(langOverrides && Object.keys(patch).some(k => Object.prototype.hasOwnProperty.call(langOverrides, k)))
  const baseFontDiffers = 'fontSize' in patch && effectiveTypography.value.fontSize !== settings.reader.fontSize
  const baseLineDiffers = 'lineHeight' in patch && Math.abs(effectiveTypography.value.lineHeight - Number(settings.reader.lineHeight)) > 0.01
  if (hasBookOverrides || hasLangOverrideForPatch || baseFontDiffers || baseLineDiffers) {
    settings.typographyBooks = {
      ...settings.typographyBooks,
      [bookId]: { ...(bookOverrides ?? {}), ...patch },
    }
  } else {
    Object.assign(settings.reader, patch)
  }
  applyPrefs()
}
function stepQuickFontSize(delta: number) {
  const current = Math.round(effectiveTypography.value.fontSize || settings.reader.fontSize)
  const next = Math.max(12, Math.min(48, current + delta))
  if (next === current) return
  applyQuickTypographyPatch({ fontSize: next })
}
const QUICK_LINE_HEIGHTS = [1.45, 1.7, 1.95] as const
const quickLineHeightLabel = computed(() => `行距 ${Number(effectiveTypography.value.lineHeight || settings.reader.lineHeight).toFixed(2).replace(/\.?0+$/, '')}`)
function cycleQuickLineHeight() {
  const cur = Number(effectiveTypography.value.lineHeight || settings.reader.lineHeight) || 1.7
  const idx = QUICK_LINE_HEIGHTS.findIndex(v => Math.abs(v - cur) < 0.08)
  const next = QUICK_LINE_HEIGHTS[(idx + 1) % QUICK_LINE_HEIGHTS.length]
  applyQuickTypographyPatch({ lineHeight: next })
}
function toggleQuickColumns() {
  const cur = effectiveReader.value.maxColumnCount === 2 ? 2 : 1
  applyQuickTypographyPatch({ maxColumnCount: cur === 2 ? 1 : 2 })
}
async function changeActiveAnnotationColor(color: string) {
  const active = activeAnnotation.value
  if (!active || active.color === color) return
  active.color = color
  if (active.id) {
    try {
      const storage = await getStorage()
      await storage.updateAnnotation(active.id, { color })
      const stored = annotations.value.find(a => a.id === active.id)
      if (stored) stored.color = color
      drawStoredAnnotations()
    } catch {
      toast(t('reader.noteSaveFailed'), 'error')
    }
  }
}
const reportReaderFailure = inject(readerActivityKey, () => () => {})()
watch(error, value => { if (value) reportReaderFailure() })
const toc = ref<TocItem[]>([])
/** 书本身无目录时由正文识别生成 (见 services/smartToc); 章节定位改按 CFI 判定 */
const tocAuto = ref(false)
let smartTocFlat: Array<{ label: string; href: string }> = []
const currentTocHref = ref<string>()
const fraction = ref(0)
const chapterLabel = ref('')
type PanelName = 'toc' | 'annotations' | 'search' | 'ai'
type PrimaryPanel = PanelName | 'settings' | 'tts' | 'more' | 'none'
const primaryPanel = ref<PrimaryPanel>('none')
const endRecommendationsOpen = ref(false)
const endRecommendationsDialog = ref<InstanceType<typeof BookEndRecommendationsDialog> | null>(null)
const endRecommendationGate = createReaderEndRecommendationGate(bookId)
let recommendationRenderer: EventTarget | null = null
let recommendationRelocateRange: unknown = null
let recommendationRelocateReason: unknown = null
function captureRecommendationRelocate(event: Event) {
  if (event.currentTarget !== recommendationRenderer) return
  const detail = (event as CustomEvent).detail
  recommendationRelocateRange = detail?.range
  recommendationRelocateReason = typeof detail?.reason === 'string' ? detail.reason : null
}
function setPrimaryPanel(name: PrimaryPanel) {
  if (name !== 'none' && typeof endRecommendationsOpen !== 'undefined' && endRecommendationsOpen.value) {
    if (typeof endRecommendationsDialog !== 'undefined' && endRecommendationsDialog.value?.isWriting()) return
    endRecommendationsOpen.value = false
  }
  if (name !== 'none') {
    modes.closePanel()
    dj.closeOverlays()
  }
  primaryPanel.value = name
}
const panel = computed<'none' | PanelName>({
  get: () => ['toc', 'annotations', 'search', 'ai'].includes(primaryPanel.value) ? primaryPanel.value as PanelName : 'none',
  set: name => { if (name !== 'none' || panel.value !== 'none') setPrimaryPanel(name) },
})
function primaryToggle(name: 'settings' | 'tts' | 'more') {
  return computed({
    get: () => primaryPanel.value === name,
    set: (open: boolean) => { if (open) setPrimaryPanel(name); else if (primaryPanel.value === name) primaryPanel.value = 'none' },
  })
}
const panelEl = ref<HTMLElement>()
const settingsOpen = primaryToggle('settings')
const readerMoreOpen = primaryToggle('more')

// ---- 沉浸式阅读: 工具栏悬浮, 自动隐藏, 正文占满全窗 ----
const barsVisible = ref(true)
let barsTimer: ReturnType<typeof setTimeout> | undefined

// 脚注内联浮卡与大图/大表缩放预览模态框 (E-Ink 零遮罩零动画)
const epubFootnotes = useEpubFootnotes()
const epubFootnote = ref<{ text: string; href: string } | null>(null)
const epubMediaModal = ref<{ kind: 'image' | 'table'; src?: string; alt?: string; html?: string; zoom: number } | null>(null)
const activeFootnotePopover = computed(() => {
  if (epubFootnotes.activeFootnote.value) return epubFootnotes.activeFootnote.value
  if (epubFootnote.value) return { href: epubFootnote.value.href, label: settings.language === 'en' ? 'Footnote' : '脚注', text: epubFootnote.value.text, loading: false }
  return null
})
const requestedBilingualMode = computed(() => (settings.reader.maxColumnCount === 2 ? 'side-by-side' : 'stacked'))
const companionSplitOpen = computed(() => wideReaderViewport.value && (panel.value === 'ai' || (panel.value === 'none' && Boolean(lateCompanion.value?.outlineOpen.value))))
const stageViewportWidth = computed(() => typographyViewport.value.width || 0)
const bilingualStage = useBilingualStage(stageViewportWidth, requestedBilingualMode, companionSplitOpen)
const epdLifecycle = useEpdLifecycleCoordinator(() => modes.einkActive.value)
const readerAiChips = computed(() => buildContextualIntentChips({
  format: meta.value?.format || 'epub',
  category: meta.value?.classification?.category?.value || meta.value?.tags?.[0] || '',
  language: settings.language === 'en' ? 'en' : 'zh',
  hasSelection: Boolean(selection.value?.text),
}))
const readerAiPrivacyLevel = computed<BookAiPrivacyLevel>(() => effectiveBookPrivacyLevel(settings, bookId))
const readerAiPrivacyText = computed(() => privacyLevelLabel(readerAiPrivacyLevel.value, settings.language === 'en' ? 'en' : 'zh'))
const readerAiPrivacyMenuOpen = ref(false)
const READER_PRIVACY_ORDER: readonly BookAiPrivacyLevel[] = ['L0', 'L1', 'L2', 'L3']

function setReaderPrivacyLevel(lv: BookAiPrivacyLevel) {
  settings.setBookAiPrivacy(bookId, lv)
  readerAiPrivacyMenuOpen.value = false
}

async function saveAiReplyToArtifact(content: string) {
  if (!content.trim()) return
  await saveAiArtifact({
    id: `art-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    bookId,
    kind: 'qa',
    title: `${meta.value?.title || bookId} · ${settings.language === 'en' ? 'Q&A' : '问答'}`,
    bodyMarkdown: content,
    citationsJson: '[]',
    updatedAt: Date.now(),
  })
  toast(settings.language === 'en' ? 'Saved to AI cards' : '已存为 AI 卡片', 'success')
}

const epubMarginOpen = ref(false)
async function handleEpubSemanticGesture(payload: { gesture: SemanticGestureResult }) {
  const { gesture } = payload
  if (gesture.kind === 'none') return
  const shown = displayedContent()
  const visible = view?.lastLocation?.range as Range | undefined
  const excerptObj = readerRangeExcerpt(visible?.startContainer.ownerDocument === shown?.doc ? visible : undefined)
  const excerpt = excerptObj.text || ''
  const lang = settings.language === 'en' ? 'en' : 'zh'
  if (gesture.kind === 'margin_bracket') {
    const snippet = excerpt.replace(/\s+/g, ' ').trim().slice(0, 360)
    await saveAiArtifact({
      id: `brk-${bookId}-${Date.now()}`,
      bookId,
      kind: 'card',
      title: `${meta.value?.title || bookId} · 摘录`,
      bodyMarkdown: snippet || (chapterLabel.value || '括号标出区域'),
      citationsJson: '[]',
      updatedAt: Date.now(),
    })
    if (snippet) {
      const chunks = chunkTextBlocks({
        bookId,
        format: meta.value?.format || 'epub',
        spineIndex: activeSpineIndex.value,
        chapter: chapterLabel.value || '',
        locatorBase: `spine:${activeSpineIndex.value}`,
        text: snippet,
      })
      if (chunks.length) void knowledgeIndex.upsert(chunks)
    }
    toast(lang === 'en' ? 'Captured excerpt card' : '已静默摘录本段论点', 'info')
    return
  }
  epubMarginOpen.value = false
  panel.value = 'ai'
  showBars()
  void sendAi(semanticGesturePrompt(gesture.kind, excerpt.slice(0, 400), lang), excerptObj)
}

function closeActiveFootnote() {
  epubFootnote.value = null
  epubFootnotes.closeFootnote()
  epdLifecycle.afterOverlayClose('regal')
}

const anyOverlayOpen = (blockingOnly = false) => {
  const dockedSidePanel = blockingOnly && panel.value !== 'none' && (container.value?.clientWidth ?? 9999) >= 680
  return (panel.value !== 'none' && !dockedSidePanel) || settingsOpen.value || ttsPanel.value || modes.panelOpen.value || !!activeAnnotation.value || jumpOpen.value || Boolean(lateCompanion.value?.overlayOpen.value) || readerMoreOpen.value || endRecommendationsOpen.value || !!activeFootnotePopover.value || !!epubMediaModal.value
}

/** 显示工具栏; autoHide 时若几秒内无交互且无面板打开则自动隐去 */
function showBars(autoHide = false) {
  barsVisible.value = true
  clearTimeout(barsTimer)
  if (autoHide) {
    barsTimer = setTimeout(() => {
      if (!anyOverlayOpen()) barsVisible.value = false
    }, 3000)
  }
}

function hideBars() {
  clearTimeout(barsTimer)
  if (!anyOverlayOpen()) barsVisible.value = false
}

const cancelBarsTimer = () => clearTimeout(barsTimer)

// ---- 面板开关: 同一时间只开一个浮层 (手机端它们都是底部抽屉, 叠在一起会互相遮挡) ----
function closeOverlays() {
  if (endRecommendationsDialog.value?.isWriting()) return
  endRecommendationsOpen.value = false
  readerMoreOpen.value = false
  panel.value = 'none'
  settingsOpen.value = false
  ttsPanel.value = false
  modes.closePanel()
  dj.closeOverlays()
  if (!activeAnnotation.value || noteDraft.value === (activeAnnotation.value.note ?? '')) activeAnnotation.value = null
  jumpOpen.value = false
  epubFootnote.value = null
  epubFootnotes.closeFootnote()
  epubMediaModal.value = null
}

function togglePanel(name: PanelName) {
  const next = panel.value === name ? 'none' : name
  closeOverlays()
  panel.value = next
}

function toggleSettings() {
  if (loading.value || typographyApplying.value) { toast(t('reader.typographyNotReady')); return }
  const next = !settingsOpen.value
  closeOverlays()
  typoFocus.value = null
  settingsOpen.value = next
}

function toggleReaderMore() {
  if (readerMoreOpen.value) {
    readerMoreOpen.value = false
    return
  }
  closeOverlays()
  // Dirty editors stay open until the existing draft-safe close path succeeds.
  if (activeAnnotation.value) return
  readerMoreOpen.value = true
}

/** 从「模式」的场景详情跳到排版的对应分区 (docs/reader-panels.md §2) */
const typoFocus = ref<TypographySection | null>(null)
function openTypography(section?: TypographySection) {
  closeOverlays()
  typoFocus.value = section ?? null
  settingsOpen.value = true
}

/** 手机端抽屉打开时显示遮罩 (桌面端遮罩由 CSS 隐藏) */
const sheetOpen = computed(() => panel.value !== 'none' || settingsOpen.value || ttsPanel.value || modes.panelOpen.value)

// ---- 一键全屏沉浸 ----
const isFullscreen = ref(false)

async function toggleFullscreen() {
  try {
    if (isTauri()) {
      const { getCurrentWindow } = await import('@tauri-apps/api/window')
      const win = getCurrentWindow()
      const next = !(await win.isFullscreen())
      await win.setFullscreen(next)
      isFullscreen.value = next
    } else if (document.fullscreenElement) {
      await document.exitFullscreen()
      isFullscreen.value = false
    } else {
      await document.documentElement.requestFullscreen()
      isFullscreen.value = true
    }
    // 进入全屏后稍候隐去工具栏, 直接进入纯文字状态
    if (isFullscreen.value) setTimeout(hideBars, 400)
  } catch { /* 平台拒绝全屏时忽略 */ }
}

/** Web 端用户可能按 Esc 或系统手势退出全屏, 同步状态 */
const syncFullscreenState = () => {
  if (!isTauri()) isFullscreen.value = !!document.fullscreenElement
}

// 打开目录时把当前章节滚到可视区中间
watch(panel, async p => {
  if (p !== 'toc') return
  await nextTick()
  panelEl.value?.querySelector('.toc-item.active')?.scrollIntoView({ block: 'center' })
})

// 高亮选区
const selection = ref<{ cfi: string; text: string } | null>(null)
const annotations = ref<AnnotationRec[]>([])
type EditableAnnotation = Omit<AnnotationRec, 'id'> & { id?: string; draftContextId?: string }
const activeAnnotation = ref<EditableAnnotation | null>(null)
const noteDraft = ref('')
const annoTab = ref<'highlight' | 'bookmark'>('highlight')
const highlights = computed(() => annotations.value.filter(a => a.kind !== 'bookmark'))
const bookmarks = computed(() => annotations.value.filter(a => a.kind === 'bookmark'))

// 书签
const currentCfi = ref('')
function isBookmarkAtCurrentPage(bmCfi: string): boolean {
  if (!bmCfi || !currentCfi.value) return false
  if (bmCfi === currentCfi.value) return true
  const visible = view?.lastLocation?.range as Range | undefined
  if (!visible) return false
  try {
    const resolved = view?.resolveNavigation?.(bmCfi)
    const shown = resolved ? loadedContent(resolved.index) : null
    if (!shown || shown.doc !== visible.startContainer.ownerDocument) return false
    const targetRange = typeof resolved.anchor === 'function' ? resolved.anchor(shown.doc) : null
    if (!isRange(targetRange)) return false
    const visEnd = visible.cloneRange()
    visEnd.collapse(false)
    return targetRange.compareBoundaryPoints(Range.START_TO_START, visible) >= 0
      && targetRange.compareBoundaryPoints(Range.START_TO_START, visEnd) <= 0
  } catch {
    return false
  }
}
const isBookmarked = computed(() => bookmarks.value.some(b => isBookmarkAtCurrentPage(b.cfi)))

// 听书
const ttsPanel = primaryToggle('tts')
const ttsState = ref<'stopped' | 'playing' | 'paused'>('stopped')
watch(() => systemTts.focusLoss, () => {
  if (ttsState.value !== 'playing') return
  pauseTTS()
  toast(t('tts.focusPaused'), 'info')
}, { flush: 'sync' })
const ttsVoices = ref<{ name: string; lang: string }[]>([])
const nativeVoiceOptions = computed(() => {
  const zh = systemTts.voices.filter(v => /^zh/i.test(v.locale))
  return zh
    .slice()
    .sort((a, b) => Number(!!a.network) - Number(!!b.network) || a.locale.localeCompare(b.locale) || a.name.localeCompare(b.name))
    .map((v, i) => ({
      name: v.name,
      label: `${v.locale} · ${v.network ? t('tts.voiceOnline') : t('tts.voiceOffline')} ${i + 1}`,
    }))
})
const ttsHint = computed(() => {
  if (!edgeAvailable()) return t('tts.hintSystem')
  if (settings.ttsEngine === 'edge') return t('tts.hintEdge')
  if (settings.ttsEngine === 'local') return t('tts.hintLocal')
  return t(isNativeSystemTts() ? systemVoiceHintKey(settings.ttsVoice) : 'tts.hintSystem')
})
let sectionLoadResolvers: Array<() => void> = []

// 翻页 / 位置变化 / 朗读推进时 ping: 正文在 iframe 里, 其中的操作不会冒泡到 window
const { ping: pingReading, pingAuto: pingReadingAuto } = useReadingTimer(bookId, { enabled: () => !endRecommendationsOpen.value })

// 书内搜索 (VSCode 风格: 多关键词 / 正则 / 大小写 / 全词)
const searchQuery = ref('')
const searchResults = ref<SearchHit[]>([])
const searchProgress = ref(0)
const searching = ref(false)
const searchTruncated = ref(false)
const searchOpts = reactive({ caseSensitive: false, wholeWord: false, regex: false })
const activeSearchIdx = ref(-1)
let searchSession = 0

// ---- AI 阅读助手 ----
const aiMessages = ref<ReaderAssistantMessage[]>([])
const aiInput = ref('')
const aiInputOpen = ref(true)
const aiScope = ref('')
let aiAbort: AbortController | undefined
const readerContext = createReaderContext()
const aiStreaming = ref(false)
const aiListEl = ref<HTMLElement>()
let aiSession = 0

const aiReady = () => aiConfigured()

function aiScrollToEnd() {
  nextTick(() => {
    if (aiListEl.value) aiListEl.value.scrollTop = aiListEl.value.scrollHeight
  })
}

function guardImeEnter(e: KeyboardEvent) {
  if (e.isComposing || e.keyCode === 229) e.preventDefault()
}

function onAiInputEnter(e: KeyboardEvent) {
  if (e.isComposing || e.keyCode === 229) return
  e.preventDefault()
  void sendAi()
}

const aiCitationsByMsg = reactive<Record<number, GroundedEvidenceRef[]>>({})
const activeSpineIndex = ref(0)
const catchUpDismissed = ref(false)
const catchUpOpen = ref(false)
const catchUpBanner = computed(() => {
  if (catchUpDismissed.value) return { show: false, idleDays: 0 }
  return shouldShowCatchUpBanner(meta.value)
})
const indexedSpineSet = new Set<number>()
const pendingIndexDocs = new Map<number, { doc: Document; chapter: string }>()
let pendingIndexTimer: ReturnType<typeof setTimeout> | null = null
function flushPendingSpineIndex() {
  pendingIndexTimer = null
  const nextEntry = pendingIndexDocs.entries().next()
  if (nextEntry.done) return
  const [spineIndex, payload] = nextEntry.value
  pendingIndexDocs.delete(spineIndex)
  if (!indexedSpineSet.has(spineIndex) && payload.doc?.body?.isConnected) {
    const rawText = (payload.doc.body.textContent ?? '').trim()
    if (rawText) {
      indexedSpineSet.add(spineIndex)
      const chunks = chunkTextBlocks({
        bookId,
        format: meta.value?.format || 'epub',
        spineIndex,
        chapter: payload.chapter,
        locatorBase: `spine:${spineIndex}`,
        text: rawText,
      })
      if (chunks.length) void knowledgeIndex.upsert(chunks)
    }
  }
  if (pendingIndexDocs.size > 0) schedulePendingSpineIndex(800)
}
function schedulePendingSpineIndex(delayMs = 1500) {
  if (pendingIndexTimer !== null) clearTimeout(pendingIndexTimer)
  pendingIndexTimer = setTimeout(() => {
    const ric = (globalThis as { requestIdleCallback?: (cb: () => void, opts?: { timeout: number }) => void }).requestIdleCallback
    if (typeof ric === 'function') ric(() => flushPendingSpineIndex(), { timeout: 1000 })
    else flushPendingSpineIndex()
  }, delayMs)
}
const dwellPrefetch = createDwellPrefetchController({
  canPrefetch: () =>
    readerAiPrivacyLevel.value === 'L3'
    && (typeof navigator === 'undefined' || navigator.onLine !== false)
    && !loading.value,
  onPrefetch: async key => {
    const nextIdx = activeSpineIndex.value + 1
    if (indexedSpineSet.has(nextIdx)) return
    const sec = view?.book?.sections?.[nextIdx]
    if (!sec?.createDocument) return
    try {
      const doc = await sec.createDocument()
      const rawText = (doc?.body?.textContent ?? '').trim()
      if (!rawText) return
      const chunks = chunkTextBlocks({
        bookId,
        format: meta.value?.format || 'epub',
        spineIndex: nextIdx,
        chapter: chapterLabel.value || key,
        locatorBase: `spine:${nextIdx}`,
        text: rawText,
      })
      if (chunks.length) {
        indexedSpineSet.add(nextIdx)
        await knowledgeIndex.upsert(chunks)
      }
    } catch { /* ignore prefetch failure */ }
  },
})

function onOnlineDrainQueue() {
  void drainOfflineAiQueue(async task => {
    const payload = JSON.parse(task.payloadJson || '{}') as { question?: string; chapter?: string }
    const q = (payload.question || '').trim()
    if (!q || !aiConfigured()) throw new Error('offline_drain_skipped')
    const msgs = buildReaderMessages({
      book: { title: meta.value?.title, author: meta.value?.author },
      chapter: payload.chapter || chapterLabel.value,
      lang: settings.language,
      question: q,
    })
    let text = ''
    for await (const delta of chatStream(msgs, undefined, { bookId: task.bookId, scope: 'excerpt' })) {
      text += delta
    }
    if (text.trim()) {
      await saveAiArtifact({
        id: `off-${task.id}`,
        bookId: task.bookId,
        kind: 'qa',
        title: `${meta.value?.title || task.bookId} · 离线补答`,
        bodyMarkdown: `Q: ${q}\n\n${text.trim()}`,
        citationsJson: '[]',
        updatedAt: Date.now(),
      })
    }
  })
}

async function queueCurrentOfflineQuestion() {
  const q = aiInput.value.trim()
  if (!q) return
  await enqueueOfflineAiTask({
    bookId,
    kind: 'question',
    payload: { question: q, chapter: chapterLabel.value || '', spineIndex: activeSpineIndex.value },
  })
  aiInput.value = ''
  toast(settings.language === 'en' ? 'Queued for when online' : '已加入离线待问队列', 'info')
}

function jumpToEvidenceLocator(locator: string) {
  if (!locator) return
  if (locator.startsWith('epubcfi(')) {
    recordJumpOrigin()
    void view?.goTo(locator).catch(() => {})
    return
  }
  const m = /^spine:(\d+)/.exec(locator)
  if (m) {
    recordJumpOrigin()
    const idx = Number(m[1])
    void view?.goTo(idx).catch(() => {})
  }
}

async function sendAi(text?: string, suppliedContext?: ReaderAssistantContext) {
  const content = (text ?? aiInput.value).trim()
  if (!content || aiStreaming.value) return
  if (typeof navigator !== 'undefined' && navigator.onLine === false) {
    await enqueueOfflineAiTask({
      bookId,
      kind: 'question',
      payload: { question: content, chapter: chapterLabel.value || '', spineIndex: activeSpineIndex.value },
    })
    toast(settings.language === 'en' ? 'Offline: queued question' : '当前离线：已加入待问队列', 'info')
    return
  }
  const session = ++aiSession
  const context = readerContext.capture()
  aiAbort = new AbortController()
  aiScope.value = chapterLabel.value || meta.value?.title || ''
  aiMessages.value.push({ role: 'user', content })
  aiMessages.value.push({ role: 'assistant', content: '', complete: false })
  const user = aiMessages.value[aiMessages.value.length - 2]
  const replyIdx = aiMessages.value.length - 1
  const reply = aiMessages.value[replyIdx]
  aiStreaming.value = true
  aiScrollToEnd()
  const streamAgg = new EinkStreamAggregator({
    einkEnabled: modes.einkActive.value,
    mode: 'a2',
    targetEl: () => aiListEl.value,
    signal: aiAbort.signal,
    onFlush: chunk => {
      if (session !== aiSession || !readerContext.current(context)) return
      reply.content += chunk
      aiScrollToEnd()
    },
  })
  try {
    const shown = displayedContent()
    const visible = view?.lastLocation?.range as Range | undefined
    user.context = suppliedContext ?? readerRangeExcerpt(visible?.startContainer.ownerDocument === shown?.doc ? visible : undefined)
    const hits = await knowledgeIndex.search({
      query: content,
      bookId,
      horizon: { maxSpineIndex: activeSpineIndex.value },
      limit: 4,
    })
    const evidenceRefs = formatRetrievedEvidenceBlocks(hits, 4)
    const messages = buildReaderMessages({
      book: { title: meta.value?.title, author: meta.value?.author }, chapter: chapterLabel.value,
      lang: settings.language, question: content, context: user.context, history: aiMessages.value.slice(0, -2),
      retrievedChunks: evidenceRefs,
    })
    for await (const delta of chatStream(messages, aiAbort.signal, { bookId, scope: 'excerpt' })) {
      if (session !== aiSession || !readerContext.current(context)) {
        streamAgg.abort()
        return
      }
      streamAgg.push(delta)
    }
    if (session === aiSession && readerContext.current(context)) {
      streamAgg.complete()
      const checked = verifyAndSanitizeCitations(reply.content, evidenceRefs)
      reply.content = checked.sanitizedAnswer
      aiCitationsByMsg[replyIdx] = checked.verifiedRefs
      reply.complete = !!reply.content.trim()
      if (!reply.complete) reply.content = t('ai.emptyReply')
      else if (text === undefined && aiInput.value.trim() === content) aiInput.value = ''
    } else {
      streamAgg.abort()
    }
  } catch (e: any) {
    streamAgg.abort()
    if (session === aiSession && readerContext.current(context)) {
      if (!reply.content) reply.content = `${t('ai.requestFailed')}: ${e?.message ?? e}`
      reply.complete = false
    }
  } finally {
    if (session === aiSession) aiStreaming.value = false
  }
}

/** 划词 → AI 解读 */
function aiExplainSelection() {
  if (!selection.value) return
  const selected = selection.value.text
  clearSelection()
  panel.value = 'ai'
  showBars()
  sendAi(explainPrompt(settings.language), { kind: 'selection', text: selected.slice(0, 1500), truncated: selected.length > 1500, chapter: '' })
}

function clearAi() {
  stopAi()
  aiMessages.value = []
}

function stopAi() {
  aiSession++
  aiAbort?.abort()
  aiAbort = undefined
  aiStreaming.value = false
}

async function saveAiReplyToBookNote(replyText: string) {
  const note = replyText.trim()
  if (!note) return
  try {
    const storage = await getStorage()
    const rec: Omit<AnnotationRec, 'id'> = {
      bookId,
      kind: 'highlight',
      cfi: currentCfi.value || view?.lastLocation?.cfi || 'ai-note',
      text: (aiScope.value || chapterLabel.value || meta.value?.title || 'AI 笔记').slice(0, 200),
      note,
      color: 'yellow',
      createdAt: Date.now(),
    }
    const id = await storage.addAnnotation(rec)
    annotations.value.push({ ...rec, id })
    toast(settings.language === 'en' ? 'Saved to book notes' : '已存入本书笔记', 'success')
  } catch (err) {
    toast(`${t('common.saveFailed')}: ${err instanceof Error ? err.message : String(err)}`, 'error')
  }
}

// 关闭任一入口都同步撤销请求，避免隐藏面板的旧回答续写、清空草稿或进入历史。
watch(panel, (next, previous) => { if (previous === 'ai' && next !== 'ai') stopAi() }, { flush: 'sync' })

// 自动阅读: 翻页模式每隔 N 秒翻一页; 滚动模式 (含竖屏单页滚动) 匀速平滑滚动, 约 N 秒滚过一屏。
// autoReading 表示开着 (含暂停中), autoPaused 为用户暂停 (轻点正文 / 迷你条)
const autoReading = ref(false)
const autoPaused = ref(false)
let autoTimer: ReturnType<typeof setInterval> | undefined

let view: any = null
const typographyBookOwner = createTypographyBookOwner()
let Overlayer: any = null
const inspectionTick = ref(0)
const sourceError = ref('')
type InspectionContext = { restore: () => Promise<void> }
const readerSession = createReaderSession<InspectionContext>({
  save: location => library.saveProgress(bookId, location.cfi, location.fraction),
  navigate: target => navigateReader(target),
  onChange: () => { inspectionTick.value++ },
  onSaveError: () => toast(t('reader.progressSaveFailed'), 'error'),
})
const inspecting = computed(() => { void inspectionTick.value; return readerSession.inspecting })
const sourceNavigating = computed(() => { void inspectionTick.value; return readerSession.navigating })

function sourceContext(): InspectionContext {
  const sourcePanel = panel.value
  const sourceScroll = panelEl.value?.querySelector('.panel-body')?.scrollTop ?? 0
  // Inspection snapshots outlive the card's request owner; never restore its busy state.
  dj.cancelTranslation()
  const card = dj.card.value
  const outline = dj.outlineOpen.value
  const skim = dj.skimOpen.value
  return { restore: async () => {
    closeOverlays()
    if (sourcePanel !== 'none') panel.value = sourcePanel
    dj.card.value = card
    dj.outlineOpen.value = outline
    if (skim) dj.openSkim()
    await nextTick()
    const body = panelEl.value?.querySelector('.panel-body')
    if (body) body.scrollTop = sourceScroll
  } }
}

/** Source viewing is temporary; only the explicit promotion action changes primary progress. */
async function jumpSource(target: string) {
  if (readerSession.navigating) return
  const token = readerContext.capture()
  const context = sourceContext()
  sourceError.value = ''
  stopAutoRead()
  modes.stopForExternal('auto')
  if (ttsState.value === 'playing') pauseTTS()
  interruptTTSForReposition()
  closeOverlays()
  try { await readerSession.inspect(target, context); return true }
  catch (error) {
    if (!readerContext.current(token)) return
    sourceError.value = t('reader.sourceUnavailable')
    console.warn('Source navigation failed', error)
    if (!readerSession.inspecting) await context.restore()
    return false
  }
}

async function returnFromInspection() {
  const token = readerContext.capture()
  sourceError.value = ''
  try {
    const context = await readerSession.returnFromInspection()
    if (readerContext.current(token)) await context?.restore()
  } catch (error) {
    if (!readerContext.current(token)) return
    sourceError.value = t('reader.sourceUnavailable')
    console.warn('Source return failed', error)
  }
}

function continueFromInspection() {
  if (readerSession.promote()) { sourceError.value = ''; pingReading() }
}

function inspectPagewiseCompanionCard() {
  const card = dj.card.value
  if (!card) return
  try { void jumpSource(view.getCFI(card.target.section, card.target.range)) }
  catch { sourceError.value = t('reader.sourceUnavailable') }
}

const appDark = computed(() => resolvedTheme.value === 'dark')
// 竖屏 (手机 / iPad / Surface 竖着拿): 「竖屏时单页滚动」开启时改为单栏连续滚动, 横过来恢复用户自己的翻页 / 分栏。
// 只算生效值, 不改写保存的 settings.reader.flow; 页码、手势等凡按 flow 分支的地方都用 effectiveFlow
const portraitView = usePortraitView()
const readerLayout = computed(() => effectiveReaderLayout({
  flow: effectiveReader.value.flow,
  maxColumnCount: effectiveReader.value.maxColumnCount,
  portraitScroll: effectiveReader.value.portraitScroll,
  portrait: portraitView.value,
  einkActive: lateModes.value?.einkActive.value,
}))
const effectiveFlow = computed(() => readerLayout.value.flow)
// 阅读模式与伴读在下方声明, 二者初始化时会互相 / 回头读取这里的值;
// 先用响应式占位, 声明完再填入, 避免初始化顺序问题 (TDZ), 填入后依赖它们的 computed 自动重算
// 墨水屏等阅读模式会改写正文配色 (纯黑白)
const themeColors = computed(() => resolveReaderColors(effectiveReader.value.theme, appDark.value, lateModes.value?.readerStyle.value))
// 正文主题铺满全屏 (含状态栏下方), 安卓系统栏图标按正文深浅切换
watch(
  () => resolveReaderTheme(effectiveReader.value.theme, appDark.value) === 'dark',
  dark => setPageBarsDark(dark),
  { immediate: true },
)

/** 当前选中的自定义字体 (settings.reader.fontFamily 为 custom:Name 时) */
function selectedCustomFont() {
  const m = effectiveReader.value.fontFamily.match(/^custom:(.+)$/)
  return m ? settings.customFonts.find(f => f.name === m[1]) : undefined
}

const typographyPage = computed(() => {
  const p = effectiveTypography.value
  if (!portraitView.value || p.displayMode !== 'optimized' || p.profile === 'original' || bookTypographyContext.value.protectedLayout) return null
  return typographyPageMetrics({ profile: p.profile, width: typographyViewport.value.width, height: typographyViewport.value.height,
    calibration: settings.typographyCalibration, dpr: typographyDpr.value, textScale: typographyTextScale.value })
})
const typographyBottomInset = computed(() => {
  if (effectiveFlow.value !== 'scrolled') return 0
  return (lateModes.value?.einkActive.value || portraitView.value) ? 20 : 12
})

/** Portrait flowable pages use page edges; explicit percent margins take precedence over ruler defaults. */
let typographyLineMeasure = { key: '', width: 0 }
function typographyMeasureKey() {
  const p = effectiveTypography.value
  return JSON.stringify([TYPOGRAPHY_POLICY_VERSION, p.profile, bookTypographyContext.value.language, p.fontSize, p.fontFamily, p.maxLineLength, p.letterSpacing, typographyTextScale.value, selectedCustomFont()?.file])
}
function runtimeFontFamily() {
  return resolveFontFamily(effectiveReader.value.fontFamily, { profile: effectiveTypography.value.profile, language: bookTypographyContext.value.language })
}
function injectCurrentFont(doc: Document) {
  if (!bookTypographyContext.value.protectedLayout && effectiveTypography.value.displayMode !== 'publisher') {
    void injectBundledFontsIntoDoc(doc).catch(() => { typographyFontWarning.value = true })
  }
  const custom = selectedCustomFont()
  if (custom) void injectFontIntoDoc(doc, custom).catch(() => {
    if (effectiveReader.value.fontFamily === `custom:${custom.name}`) typographyFontWarning.value = true
  })
}

function layoutGeometry() {
  const prefs = effectiveReader.value
  const width = container.value?.clientWidth || window.innerWidth
  const portrait = portraitView.value
  const spacing = portrait ? portraitSpacing(width, prefs.gap) : null
  const phone = window.innerWidth <= 600
  const page = typographyPage.value
  const inlineEdge = page && (effectiveTypography.value.overriddenFields.includes('gap') || settings.reader.gap !== 6)
    ? width * prefs.gap / 100 : page?.inline ?? 0
  const margin = page
    ? `${page.calibrated ? page.top : Math.max(24, Math.min(36, Math.round(page.top * 0.72)))}px`
    : portrait && readerLayout.value.flow === 'scrolled'
      ? (phone ? '12px' : '20px')
      : (phone ? '28px' : '34px')
  return {
    gap: page ? '0%' : `${spacing ? spacing.gapPercent : prefs.gap}%`,
    maxInline: `${Math.min(page ? Math.max(120, width - inlineEdge * 2) : spacing?.maxInlineSize ?? 720,
      effectiveTypography.value.displayMode === 'optimized' && !bookTypographyContext.value.protectedLayout && (effectiveTypography.value.maxLineLength ?? 0) > 0
        ? Math.max(120, typographyLineMeasure.key === typographyMeasureKey() ? typographyLineMeasure.width
          : (effectiveTypography.value.maxLineLength ?? 0) * prefs.fontSize * (effectiveTypography.value.profile === 'en' ? 0.5 : 1))
        : Infinity)}px`,
    margin,
  }
}
let appliedGeometry = ''
/** 竖排书 (vertical-rl 等) 暂不启用跨章连续滚动; 首个分节加载后才知道 */
let bookVertical = false
/** 渲染器处于跨章连续滚动 (多槽) 模式: 同时活着多个分节文档, getContents() 主章 (阅读线所在) 排第一 */
const isContinuous = () => !!view?.renderer?.continuous

// Typography integration: resolve effective per-book settings here and in layoutGeometry/readerLayout;
// transactional TypographyPanel apply must capture/restore currentCfi via navigateReader, not scene presets.
let lastAppliedReaderCss = ''
const docWritingModeCache = new WeakMap<Document, string>()
const lastMarginalKeyByEl = new WeakMap<HTMLElement, string>()
function applyPrefs(strict = false) {
  if (!view) {
    if (strict === true) throw new Error('Reader unavailable')
    return
  }
  const prefs = effectiveReader.value
  try {
    const renderer = view.renderer
    const runAttrs = () => {
      // 墨水屏: 去掉翻页动画 (残影)
      if (modes.einkActive.value || modes.einkDevice) view.renderer.removeAttribute('animated')
      else view.renderer.setAttribute('animated', '')
      const layout = readerLayout.value
      // 跨章连续滚动 (docs/continuous-scroll.md §11): 滚动模式、非固定版式、非竖排时开启; 先于 flow 设置,
      // 切到滚动时渲染器直接进多槽模式。旧版 paginator 不认这个属性, 照常单章滚动
      renderer.toggleAttribute('continuous', layout.flow === 'scrolled' && prefs.continuousScroll && !view.isFixedLayout && !bookVertical)
      renderer.setAttribute('flow', layout.flow)
      const geo = layoutGeometry()
      appliedGeometry = JSON.stringify(geo)
      renderer.setAttribute('gap', geo.gap)
      renderer.setAttribute('max-inline-size', geo.maxInline)
      // Tier-3 复合分屏防挤压 (Spec v2.1 §2.2 / GAP-05): 同时计入侧边面板与宽屏伴读大纲分屏，
      // 剩余物理宽度 < 132mm 时强制降级为单栏，关闭或横屏自动恢复。
      const splitOpen = panel.value !== 'none' || (!!lateCompanion.value?.outlineOpen.value && wideReaderViewport.value)
      const hostWidth = container.value?.clientWidth ?? typographyViewport.value.width
      const remainingMm = splitOpen ? computeRemainingWidthMm(hostWidth, 0, mmPerCssPx.value) : Infinity
      const dockedNarrow = splitOpen && remainingMm < 132.0
      renderer.setAttribute('max-column-count', String((modes.forceSingleColumn.value || dockedNarrow) ? 1 : layout.maxColumnCount))
      renderer.setAttribute('margin', geo.margin)
      renderer.setAttribute('max-block-size', '4096px')
    }
    if (typeof renderer.batchAttributes === 'function') renderer.batchAttributes(runAttrs)
    else runAttrs()
    const typoSig = `${effectiveTypography.value.profile}:${prefs.displayMode}`
    for (const { doc } of renderer.getContents?.() ?? []) {
      const root = doc?.documentElement
      if (strict || !root || root.dataset.pwTypoSig !== typoSig) {
        prepareTypographyDocument(doc, bookTypographyContext.value, effectiveTypography.value.profile)
        applyTypographyDocumentMode(doc, prefs.displayMode)
        if (root) root.dataset.pwTypoSig = typoSig
      }
    }
    if (strict === true && !view.isFixedLayout && typeof renderer.setStyles !== 'function') throw new Error('Reader styles unavailable')
    const css = getReaderCSS({ ...prefs, fontFamily: runtimeFontFamily() }, appDark.value, modes.readerStyle.value, { ...effectiveTypography.value, fontFamily: runtimeFontFamily() }, { ...bookTypographyContext.value, profile: effectiveTypography.value.profile, automaticFont: prefs.fontFamily === 'auto', fontKey: prefs.fontFamily, userAlignment: effectiveTypography.value.overriddenFields.includes('justify'), userLineHeight: effectiveTypography.value.overriddenFields.includes('lineHeight'), textScale: typographyTextScale.value })
    if (strict || css !== lastAppliedReaderCss) {
      renderer.setStyles?.(css)
      lastAppliedReaderCss = css
    }
    for (const content of renderer.getContents?.() ?? []) injectCurrentFont(content.doc)
    drawStoredAnnotations()
  } catch (error) {
    if (strict === true) throw error
  }
}

async function typographyLayoutReady(currentView: typeof view, strictFonts = true) {
  let cancelled = false
  const work = async () => {
    if (cancelled || currentView !== view) throw new Error('Reader context changed')
    const protectedLayout = !!bookTypographyContext.value.protectedLayout
    const contents = currentView?.renderer?.getContents?.() ?? []
    if (!contents.length && !protectedLayout) throw new Error('Reader layout unavailable')
    if (!protectedLayout) await Promise.all(contents.map(async (content: { doc: Document }) => {
      const doc = content.doc
      try {
        if (effectiveTypography.value.displayMode !== 'publisher') await injectBundledFontsIntoDoc(doc)
        const custom = selectedCustomFont()
        if (effectiveReader.value.fontFamily.startsWith('custom:') && !custom) throw new Error('Saved font unavailable')
        if (custom) await injectFontIntoDoc(doc, custom)
        if (doc.fonts) {
          const family = doc.defaultView?.getComputedStyle(doc.body).fontFamily || runtimeFontFamily() || 'serif'
          const bodyStyle = doc.defaultView?.getComputedStyle(doc.body)
          await doc.fonts.load(`${bodyStyle?.fontWeight || 400} ${effectiveReader.value.fontSize}px ${family}`, '知頁閱讀ABCéα')
          await doc.fonts.ready
        }
      } catch (error) {
        if (strictFonts) throw error
        if (!cancelled && currentView === view) typographyFontWarning.value = true // Explicit startup fallback; saved family is not rewritten.
      }
    }))
    if (cancelled || currentView !== view) throw new Error('Reader context changed')
    if (!protectedLayout && effectiveTypography.value.displayMode === 'optimized') {
      const scale = measureTextScale(contents[0].doc, effectiveTypography.value.fontSize)
      if (scale && Math.abs(scale - typographyTextScale.value) > 0.005) {
        typographyTextScale.value = scale
        await nextTick()
        applyPrefs(true)
      }
    }
    const p = effectiveTypography.value
    if (p.displayMode === 'optimized' && (p.maxLineLength ?? 0) > 0 && !bookTypographyContext.value.protectedLayout) {
      const doc = contents[0].doc as Document
      const style = doc.defaultView?.getComputedStyle(doc.body)
      const canvas = doc.createElement('canvas').getContext('2d')
      if (style && canvas) {
        canvas.font = `${style.fontStyle} ${style.fontWeight} ${style.fontSize} ${style.fontFamily}`
        const unit = canvas.measureText(p.profile === 'en' ? '0000000000' : '水水水水水水水水水水').width / 10
        const width = unit * (p.maxLineLength ?? 0)
        const key = typographyMeasureKey()
        if (Number.isFinite(width) && width > 0 && (typographyLineMeasure.key !== key || Math.abs(typographyLineMeasure.width - width) > 1)) {
          typographyLineMeasure = { key, width }
          applyPrefs(true)
        }
      }
    }
    // A bounded quiet-layout observation follows real font promises and renderer navigation;
    // merely waiting two animation frames is not a layout-completion oracle.
    await new Promise<void>((resolve, reject) => {
      let signature = '', unchangedAt = performance.now(), frames = 0
      const check = () => {
        if (cancelled || currentView !== view) { reject(new Error('Reader context changed')); return }
        const next = JSON.stringify((currentView.renderer.getContents?.() ?? []).map((c: { doc: Document }) =>
          [c.doc.documentElement.scrollWidth, c.doc.documentElement.scrollHeight, c.doc.body?.getBoundingClientRect().width, c.doc.body?.getBoundingClientRect().height, c.doc.fonts?.status]))
        if (next !== signature) { signature = next; unchangedAt = performance.now(); frames = 0 }
        if (++frames >= 2 && performance.now() - unchangedAt >= 50) resolve()
        else requestAnimationFrame(check)
      }
      requestAnimationFrame(check)
    })
  }
  let timer: ReturnType<typeof setTimeout> | undefined
  try {
    await Promise.race([work(), new Promise<never>((_, reject) => { timer = setTimeout(() => reject(new Error('Font/layout timeout')), 6000) })])
  } finally { cancelled = true; clearTimeout(timer) }
}

async function applyTypography(payload: TypographyApplyPayload): Promise<{ success: boolean; error?: string }> {
  if (typographyApplying.value || readerSession.inspecting || payload.bookId !== bookId) return { success: false, error: t('reader.typographyFailed') }
  const anchor = getTypographyAnchor(readerSession.reading?.cfi || currentCfi.value)
  const currentView = view
  if (!anchor || !currentView?.renderer) return { success: false, error: t('reader.typographyNotReady') }
  const token = readerContext.capture()
  const previousMeasure = { ...typographyLineMeasure }
  const previousFontWarning = typographyFontWarning.value
  typographyApplying.value = true
  clearTimeout(prefsTimer)
  try {
    await readerSession.flush()
    prepareTypographyCommit(settings, { ...payload, textLayoutProtected: !!bookTypographyContext.value.protectedLayout })
    pendingTypography.value = payload
    await nextTick()
    await applyPrefs(true)
    const docsBeforeNav = new Set((currentView.renderer.getContents?.() ?? []).map((c: { doc: Document }) => c.doc))
    await typographyLayoutReady(currentView)
    await navigateReader(anchor)
    const docsAfterNav = currentView.renderer.getContents?.() ?? []
    const chapterSwitched = docsAfterNav.length !== docsBeforeNav.size || docsAfterNav.some((c: { doc: Document }) => !docsBeforeNav.has(c.doc))
    if (chapterSwitched) await typographyLayoutReady(currentView)
    if (view !== currentView || !readerContext.current(token)) throw new Error('Reader context changed')
    await settings.commitTypography({ ...payload, textLayoutProtected: !!bookTypographyContext.value.protectedLayout })
    typographyFontWarning.value = false
    pendingTypography.value = null
    await nextTick()
    return { success: true }
  } catch (error) {
    pendingTypography.value = null
    typographyLineMeasure = previousMeasure
    typographyFontWarning.value = previousFontWarning
    let message = error instanceof Error ? error.message : t('reader.typographyFailed')
    if (view === currentView && readerContext.current(token)) {
      try {
        await nextTick()
        applyPrefs(true)
        await typographyLayoutReady(currentView, !previousFontWarning)
        await navigateReader(anchor)
      } catch (rollbackError) {
        message += `; ${t('reader.typographyRollbackFailed')}: ${rollbackError instanceof Error ? rollbackError.message : ''}`
      }
    }
    return { success: false, error: message }
  } finally {
    typographyApplying.value = false
  }
}

let prefsTimer: ReturnType<typeof setTimeout> | undefined
watch([() => effectiveReader.value, appDark, readerLayout, portraitView], () => {
  if (typographyApplying.value) return
  clearTimeout(prefsTimer)
  prefsTimer = setTimeout(applyPrefs, 120)
}, { deep: true })
// 侧栏开关时重算分屏宽度并重排正文, 避免分屏面板遮挡或双栏挤压
watch([panel, () => Boolean(lateCompanion.value?.outlineOpen.value && wideReaderViewport.value)], () => {
  void nextTick(() => {
    if (view && !typographyApplying.value) applyPrefs()
  })
})
// 拖动窗口 / 分屏改变宽度: 竖屏留白按像素算, 跨过手机宽度时边带也变; 几何没变就不重排
let geometryTimer: ReturnType<typeof setTimeout> | undefined
function onWindowResize() {
  typographyDpr.value = globalThis.devicePixelRatio || 1
  typographyViewport.value = { width: window.innerWidth, height: window.innerHeight }
  typographyTextScale.value = measureTextScale(document) ?? typographyTextScale.value
  clearTimeout(geometryTimer)
  geometryTimer = setTimeout(() => {
    if (view && JSON.stringify(layoutGeometry()) !== appliedGeometry) applyPrefs()
  }, 200)
}
window.addEventListener('resize', onWindowResize)
window.addEventListener('online', onOnlineDrainQueue)
onBeforeUnmount(() => {
  window.removeEventListener('resize', onWindowResize)
  window.removeEventListener('online', onOnlineDrainQueue)
  dwellPrefetch.dispose()
  if (pendingIndexTimer !== null) { clearTimeout(pendingIndexTimer); pendingIndexTimer = null }
  pendingIndexDocs.clear()
  clearTimeout(geometryTimer)
})

function onRelocate(e: CustomEvent) {
  const { cfi, fraction: frac, tocItem } = e.detail
  const rendererEvent = e.currentTarget === view && e.detail?.range === recommendationRelocateRange
  const capturedReason = typeof recommendationRelocateReason === 'string' ? recommendationRelocateReason : null
  const reason = rendererEvent ? (pageTurning || autoReading.value ? 'page' : capturedReason) : null
  const primary = !loading.value && !typographyApplying.value && readerSession.relocate({ cfi: cfi ?? '', fraction: frac ?? 0 })
  if (primary) {
    dwellPrefetch.notifyLocationChange(`${activeSpineIndex.value}:${Math.round((frac ?? 0) * 100)}`)
    if (pendingIndexDocs.size > 0) schedulePendingSpineIndex(1500)
    modes.onRelocate({ ...e.detail, reason: reason ?? (typeof e.detail?.reason === 'string' ? e.detail.reason : undefined) })
    dj.onRelocate(e.detail)
    if (ttsState.value === 'playing' || modes.progressActive.value) pingReadingAuto()
    else pingReading()
  }
  fraction.value = frac ?? 0
  chapterLabel.value = tocItem?.label?.trim() ?? ''
  currentTocHref.value = tocItem?.href
  currentCfi.value = cfi ?? ''
  if (primary) {
    onyxNativeAccelerator.stageReadingCheckpoint(bookId, currentCfi.value, fraction.value, 0)
  }
  if (tocAuto.value) syncSmartTocPosition()
  updatePages(e.detail)
  updateMarginals()
  const atEnd = view?.renderer?.atEnd
  if (typeof atEnd === 'boolean' && endRecommendationGate.observe({
    bookId: String(route.params.id || ''), atEnd, primary, loading: loading.value,
    unstable: typographyApplying.value, navigating: readerSession.navigating, inspecting: readerSession.inspecting,
    blocked: recommendationOfferBlocked(), reason,
  })) endRecommendationsOpen.value = true
}

/**
 * 翻页模式的页眉页脚: 淡色显示章节名与阅读进度, 工具栏收起时也知道读到哪。
 * foliate 每次重排都会重建这些节点, 所以随 relocate 一起刷新。
 */
const formatReaderClock = () => {
  try {
    return new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false })
  } catch {
    return ''
  }
}
const readerClock = ref(formatReaderClock())
const readerClockTimer = setInterval(() => {
  const next = formatReaderClock()
  if (next && next !== readerClock.value) {
    readerClock.value = next
    if (!loading.value) updateMarginals()
  }
}, 30000)

function updateMarginals() {
  const r = view?.renderer
  if (!r?.heads?.length || !r?.feet?.length) return
  // 沉浸等模式可要求页眉 / 页脚留白
  const policy = modes.marginalsPolicy.value
  const marginalSize = `${Math.max(12, Math.round(effectiveTypography.value.fontSize * 0.66 * 10) / 10)}px`
  const titleText = meta.value?.title || ''
  const chapterText = chapterLabel.value || ''
  r.heads.forEach((el: HTMLElement, i: number) => {
    const text = !policy.head
      ? ''
      : r.heads.length >= 2
        ? (i === 0 ? titleText : (chapterText || titleText))
        : (i === 0
          ? (chapterText && titleText && chapterText !== titleText ? `${titleText} · ${chapterText}` : (chapterText || titleText))
          : '')
    const key = `${marginalSize}|${policy.head ? 1 : 0}|${text}`
    if (lastMarginalKeyByEl.get(el) === key) return
    lastMarginalKeyByEl.set(el, key)
    el.style.fontSize = marginalSize
    el.style.fontVariantNumeric = 'tabular-nums'
    el.style.letterSpacing = '0.02em'
    el.style.opacity = '0.62'
    el.style.paddingBottom = '3px'
    el.style.borderBottom = policy.head ? '1px solid color-mix(in srgb, currentColor 14%, transparent)' : 'none'
    el.textContent = text
  })
  // 左下: 本章剩余; 右下: 页码 / 百分比 + 静默时钟。双栏时分居左右两栏, 单栏时同一行两端对齐
  const feet: HTMLElement[] = r.feet
  // 打字机 / 歌词或底栏工具条展开时让出页脚, 避免与底部工具条重叠或截半
  const suppressFoot = modes.progressActive.value || barsVisible.value
  const left = policy.footLeft && !suppressFoot ? chapterLeftText.value : ''
  const rawRight = policy.footRight && !suppressFoot ? progressText.value : ''
  const right = rawRight && readerClock.value ? `${rawRight} · ${readerClock.value}` : rawRight
  feet.forEach((el, idx) => {
    const wantLeft = idx === 0 && left
    const wantRight = idx === feet.length - 1 && right
    const key = `${marginalSize}|${wantLeft ? left : ''}|${wantRight ? right : ''}`
    if (lastMarginalKeyByEl.get(el) === key) return
    lastMarginalKeyByEl.set(el, key)
    if (el.parentElement) el.parentElement.style.alignItems = 'flex-end'
    el.style.display = 'flex'
    el.style.fontSize = marginalSize
    el.style.fontVariantNumeric = 'tabular-nums'
    el.style.opacity = '0.68'
    el.style.paddingTop = '4px'
    el.style.paddingBottom = '6px'
    el.style.gap = '1em'
    el.style.borderTop = (wantLeft || wantRight) ? '1px solid color-mix(in srgb, currentColor 14%, transparent)' : 'none'
    if (!wantLeft && !wantRight) {
      if (el.childNodes.length) el.replaceChildren()
      return
    }
    const needCount = (wantLeft ? 1 : 0) + (wantRight ? 1 : 0)
    if (el.childElementCount !== needCount) {
      el.replaceChildren()
      const mk = (end: boolean) => {
        const span = document.createElement('span')
        span.style.cssText = end ? 'margin-inline-start:auto;flex-shrink:0' : 'min-width:0;overflow:hidden;text-overflow:ellipsis'
        return span
      }
      if (wantLeft) el.append(mk(false))
      if (wantRight) el.append(mk(true))
    }
    let childIdx = 0
    if (wantLeft) {
      const node = el.children[childIdx++] as HTMLElement
      if (node.textContent !== left) node.textContent = left
      node.style.cssText = 'min-width:0;overflow:hidden;text-overflow:ellipsis'
    }
    if (wantRight) {
      const node = el.children[childIdx] as HTMLElement
      if (node.textContent !== right) node.textContent = right
      node.style.cssText = 'margin-inline-start:auto;flex-shrink:0'
    }
  })
}

// ---- 页码 ----
// 重排书的页数随排版变化: 读到的章记实测页数, 其余按密度推算 (见 services/readerPages)。
// 同一排版下的实测按书存本地, 下次打开总页数直接稳定。
const pageInfo = ref<PagePosition | null>(null)
const currentSectionPos = ref<{ index: number; screen: number }>({ index: 0, screen: 1 })
/** 固定版式 (漫画 / 版式 EPUB): 页数固定, 不需要「随排版变化」的提示 */
const fixedLayout = ref(false)
/** EPUB 自带纸书页码 (page-list) 时的当前页标签 */
const printPage = ref('')
/** 本章 (按目录) 剩余页; null 为未知 */
const chapterLeft = ref<number | null>(null)
let secSizes: number[] = []
let secCounts: number[] = []
let pagesPerScreen = 1
let pageMeasure: PageMeasure = { key: '', pages: {} }
let pageSaveTimer: ReturnType<typeof setTimeout> | undefined
const PAGE_MEASURE_KEY = `lightread-pages:${bookId}`
/** 目录项落点, 用于算「本章剩几页」(TXT 等一个分节会装多章, 不能按分节算) */
let tocAnchors: Array<{ index: number; label: string; anchor?: (doc: Document) => Element | Range | null }> = []
let tocFractions: Array<{ fraction: number; label: string }> = []
/** tocFractions 是普通数组, 用它通知依赖方重算 */
const tocFractionsReady = ref(0)
let tocFractionTimer: ReturnType<typeof setTimeout> | undefined

const showPage = computed(() => !!pageInfo.value && effectiveReader.value.progressDisplay !== 'percent')
const showPercent = computed(() => !pageInfo.value || effectiveReader.value.progressDisplay !== 'page')
const percentText = computed(() => `${(fraction.value * 100).toFixed(1)}%`)
const pageRangeText = computed(() => {
  const p = pageInfo.value
  if (!p) return ''
  return p.last > p.current ? `${p.current}–${p.last}` : String(p.current)
})
/** 页脚右侧 / 底栏的进度文案 */
const progressText = computed(() => {
  const parts: string[] = []
  if (showPage.value) parts.push(`${pageRangeText.value} / ${pageInfo.value!.total}`)
  if (showPercent.value) parts.push(percentText.value)
  return parts.join(' · ')
})
const chapterLeftText = computed(() => {
  if (!showPage.value || chapterLeft.value == null) return ''
  return chapterLeft.value > 0 ? t('reader.chapterPagesLeft', { n: chapterLeft.value }) : t('reader.chapterLastPage')
})
watch(() => effectiveReader.value.progressDisplay, () => updateMarginals())
watch(barsVisible, () => updateMarginals())

function loadPageMeasure() {
  try {
    const saved = JSON.parse(localStorage.getItem(PAGE_MEASURE_KEY) || 'null')
    if (saved && typeof saved.key === 'string' && saved.pages && typeof saved.pages === 'object') pageMeasure = saved
  } catch { /* 存储不可用: 本次现测 */ }
}

function savePageMeasure() {
  clearTimeout(pageSaveTimer)
  pageSaveTimer = setTimeout(() => {
    try { localStorage.setItem(PAGE_MEASURE_KEY, JSON.stringify(pageMeasure)) } catch { /* 忽略 */ }
  }, 1500)
}

/** 排版指纹: 影响分页的设置与版面尺寸; 取整到 8px, 避免亚像素抖动让测量反复作废 */
function layoutSignature(per: number, scrolled: boolean) {
  const p = effectiveReader.value
  const rect = container.value?.getBoundingClientRect()
  const q = (n = 0) => Math.round(n / 8)
  return [TYPOGRAPHY_POLICY_VERSION, bookTypographyContext.value.protectedLayout, effectiveTypography.value.overriddenFields.includes('justify'), effectiveTypography.value.overriddenFields.includes('lineHeight'), bookTypographyContext.value.language, effectiveTypography.value.profile, p.displayMode, p.fontSize, p.lineHeight, p.gap, p.fontFamily, p.letterSpacing, p.paragraphSpacing, p.textIndent, p.maxLineLength, typographyLineMeasure.width, selectedCustomFont()?.file, p.justify ? 1 : 0, scrolled ? 's' : 'p', per, q(rect?.width), q(rect?.height)].join('|')
}

async function buildTocAnchors() {
  const v = view
  const items = tocAuto.value ? smartTocFlat : flattenToc(toc.value)
  const out: typeof tocAnchors = []
  for (const item of items) {
    if (!item.href) continue
    try {
      const resolved = await v.resolveNavigation(item.href)
      if (typeof resolved?.index === 'number') {
        out.push({
          index: resolved.index,
          label: item.label?.trim() ?? '',
          anchor: typeof resolved.anchor === 'function' ? resolved.anchor : undefined,
        })
      }
    } catch { /* 解析不了的目录项跳过 */ }
  }
  if (v !== view) return
  // 按分节排序 (稳定排序保留同一分节内的目录顺序)
  tocAnchors = out.sort((a, b) => a.index - b.index)
  tocFractions = []
  tocFractionsReady.value = 0
  clearTimeout(tocFractionTimer)
  tocFractionTimer = setTimeout(() => void buildTocFractions(v), 1200)
}

/**
 * 每个目录项在全书中的进度位置, 供拖动进度条时显示「将跳到哪一章」。
 * TXT 等一个分节装多章, 不能按分节取章名, 需要在分节文档里按字数定位标题。
 * 打开书后空闲时算一次; 算不出 (格式不支持单独解析分节) 时退回按分节取章名。
 */
const yieldToMain = (): Promise<void> => {
  const sched = (globalThis as { scheduler?: { yield?: () => Promise<void> } }).scheduler
  if (sched?.yield) return sched.yield()
  return new Promise(resolve => setTimeout(resolve, 0))
}
async function buildTocFractions(v: any) {
  const sizeTotal = secSizes.reduce((a, b) => a + b, 0)
  if (!sizeTotal || !tocAnchors.length) return
  // 前缀和只算一次; 同一分节的多条目录共享一个 Document, 换分节时释放。
  const prefix: number[] = [0]
  for (const size of secSizes) prefix.push(prefix[prefix.length - 1] + size)
  let loadedIndex = -1
  let loaded: { doc: Document; length: number } | null = null
  const out: typeof tocFractions = []
  let lastYield = performance.now()
  for (const a of tocAnchors) {
    if (v !== view) return
    if (!secSizes[a.index]) continue
    let ratio = 0
    if (a.index !== loadedIndex) {
      loadedIndex = a.index
      loaded = null
      if (a.anchor) {
        try {
          if (performance.now() - lastYield >= 8) {
            await yieldToMain()
            lastYield = performance.now()
            if (v !== view) return
          }
          const doc: Document = await v.book.sections[a.index].createDocument()
          loaded = { doc, length: doc.body?.textContent?.length ?? 0 }
        } catch { /* 分节不可解析: 本章所有目录项按分节开头算 */ }
      }
    }
    if (a.anchor) {
      const entry = loaded
      if (entry?.length) {
        try {
          const target = a.anchor(entry.doc)
          if (target) {
            const r = entry.doc.createRange()
            r.setStart(entry.doc.body, 0)
            if (isRange(target)) r.setEnd(target.startContainer, target.startOffset)
            else r.setEndBefore(target)
            ratio = Math.min(1, r.toString().length / entry.length)
          }
        } catch { /* 定位失败按分节开头算 */ }
      }
    }
    out.push({ fraction: (prefix[a.index] + ratio * secSizes[a.index]) / sizeTotal, label: a.label })
  }
  if (v === view) {
    tocFractions = out.sort((x, y) => x.fraction - y.fraction)
    tocFractionsReady.value++
  }
}

/** 全书进度所在章名 */
function chapterAtFraction(value: number, index: number): string {
  if (tocFractions.length) {
    let label = ''
    for (const item of tocFractions) {
      if (item.fraction <= value + 1e-6) label = item.label
      else break
    }
    return label
  }
  try { return view?.getProgressOf?.(index)?.tocItem?.label?.trim() ?? '' } catch { return '' }
}

function updatePages(detail: any) {
  const r = view?.renderer
  const index: number | undefined = detail?.section?.current
  printPage.value = detail?.pageItem?.label?.trim?.() ?? ''
  if (!r || typeof index !== 'number') return
  // 固定版式 (漫画 / 版式 EPUB): 一个分节就是一页
  fixedLayout.value = !!view.isFixedLayout
  if (view.isFixedLayout) {
    const total = view.book?.sections?.length || 1
    currentSectionPos.value = { index, screen: 1 }
    pageInfo.value = { current: index + 1, last: index + 1, total, sectionLeft: total - index - 1 }
    chapterLeft.value = null
    return
  }
  if (!secSizes.length) return
  const scrolled = !!r.scrolled
  const per = scrolled ? 1 : Math.max(1, Number(r.columnCount) || 1)
  const size = Number(r.size) || 0
  let screens = 0
  let screen = 1
  if (scrolled) {
    screens = size > 0 ? Math.max(1, Math.ceil(r.viewSize / size - 0.01)) : 0
    screen = size > 0 ? Math.min(screens, Math.max(1, Math.ceil((r.start + size) / size - 0.01))) : 1
  } else {
    screens = Math.max(0, Number(r.pages) - 2)
    screen = Math.min(screens, Math.max(1, Number(r.page) || 1))
  }
  if (!screens) return
  const key = layoutSignature(per, scrolled)
  if (pageMeasure.key !== key) pageMeasure = { key, pages: {} }
  if (secSizes[index] && pageMeasure.pages[index] !== screens * per) {
    pageMeasure.pages[index] = screens * per
    savePageMeasure()
  }
  const rect = container.value?.getBoundingClientRect()
  const fallback = fallbackBytesPerPage({
    width: (rect?.width ?? 360) / per * 0.85,
    height: (rect?.height ?? 640) - 96,
    fontSize: effectiveReader.value.fontSize,
    lineHeight: effectiveReader.value.lineHeight,
    cjk: !!view.language?.isCJK,
  })
  secCounts = sectionPageCounts(secSizes, pageMeasure.pages, fallback)
  pagesPerScreen = per
  currentSectionPos.value = { index, screen }
  const pos = pagePosition(secCounts, index, (screen - 1) * per + 1, per)
  pageInfo.value = pos
  calibrateCharsPerPage(index)
  chapterLeft.value = computeChapterLeft(index, pos, detail?.range, per, scrolled, size)
}

/**
 * 本章还剩几页: 当前分节里位于可见区之后的下一个目录项决定本章终点;
 * 本分节没有后续目录项时, 本章延续到下一个有目录项的分节之前。
 */
function computeChapterLeft(index: number, pos: PagePosition, range: Range | undefined, per: number, scrolled: boolean, size: number): number | null {
  if (!tocAnchors.length || !secCounts[index]) return null
  const before = secCounts.slice(0, index).reduce((a, b) => a + b, 0)
  const localLast = pos.last - before
  const r = view.renderer
  const doc: Document | undefined = r.getContents?.()?.find((c: any) => c.index === index)?.doc
  let writingMode = ''
  if (doc) {
    writingMode = docWritingModeCache.get(doc) ?? ''
    if (!writingMode && doc.body) {
      writingMode = doc.defaultView?.getComputedStyle(doc.body).writingMode || 'horizontal-tb'
      docWritingModeCache.set(doc, writingMode)
    }
  }
  // 横排从左到右才能由坐标直接换算页; 竖排 / 从右到左只按分节估算
  const plain = scrolled || (r.getAttribute?.('dir') !== 'rtl' && !writingMode.startsWith('vertical'))
  if (doc && range && plain && size > 0) {
    const start = range.cloneRange()
    start.collapse(true)
    const colSize = scrolled ? size : size / per
    const lineBox = effectiveReader.value.fontSize * effectiveReader.value.lineHeight * 1.5
    for (const a of tocAnchors) {
      if (a.index !== index || !a.anchor) continue
      let target: Element | Range | null = null
      try { target = a.anchor(doc) } catch { continue }
      if (!target) continue
      const node = isRange(target) ? target.startContainer : target
      const offset = isRange(target) ? target.startOffset : 0
      try { if (start.comparePoint(node, offset) <= 0) continue } catch { continue }
      const box = target.getBoundingClientRect()
      const at = scrolled ? box.top : box.left
      let page = Math.floor(at / colSize) + 1
      // 章标题正好在页首: 本章到上一页结束
      const topInPage = scrolled ? box.top - (page - 1) * colSize : box.top
      if (topInPage < lineBox && page > 1) page--
      return Math.max(0, page - localLast)
    }
  }
  let left = pos.sectionLeft
  const next = tocAnchors.find(a => a.index > index)
  const end = next ? next.index : secCounts.length
  for (let i = index + 1; i < end; i++) left += secCounts[i]
  return left
}

/** 智能目录不经 foliate 的 TOC 进度, 按当前 CFI 自行判定所在章节 */
function syncSmartTocPosition() {
  const item = findCurrentSmartItem(smartTocFlat, currentCfi.value)
  chapterLabel.value = item?.label ?? ''
  currentTocHref.value = item?.href
}

/** 书没有目录 (或只有一项) 时, 扫描正文识别章节; 失败静默, 不影响阅读 */
async function applySmartToc() {
  const v = view
  try {
    const { items, flat } = await buildSmartToc(v)
    if (v !== view || !items.length) return
    smartTocFlat = flat
    toc.value = items
    tocAuto.value = true
    syncSmartTocPosition()
    void buildTocAnchors()
  } catch (e) {
    console.warn('smart toc failed', e)
  }
}

/**
 * 手动翻页 / 跳转与听书的协调: 朗读不中断 (连续播放的体验最重要), 只是不再把视图拉回朗读位置;
 * 胶囊和面板上给出「回到朗读位置」「从这页开始听」两个去处。
 */
function interruptTTSForReposition() {
  if (ttsState.value === 'stopped') return
  listenDetached.value = true
}

let pageTurning = false
async function turnPage(dir: 'left' | 'right') {
  if (pageTurning || blocksReaderTurn({ panel: anyOverlayOpen(true), selection: !!selection.value, navigating: readerSession.navigating })) return
  clearFlashMark()
  interruptTTSForReposition()
  hideBars()
  pageTurning = true
  try {
    await (dir === 'left' ? view?.goLeft() : view?.goRight())
  }
  catch { toast(t('reader.cantGoto'), 'error') }
  finally { pageTurning = false; consumeEndRecommendationOffer() }
}

async function readerBack(source: 'system' | 'toolbar' = 'system') {
  if (typographyApplying.value) return
  const target = readerBackTarget({
    editor: !!activeAnnotation.value, selection: !!selection.value,
    inspection: readerSession.inspecting, panel: anyOverlayOpen(), toolbar: source === 'system' && barsVisible.value,
  })
  if (target === 'editor') {
    closeAnnotation()
  } else if (target === 'selection') clearSelection()
  else if (target === 'inspection') await returnFromInspection()
  else if (target === 'panel') closeOverlays()
  else if (autoReading.value) stopAutoRead()
  else if (isFullscreen.value) await toggleFullscreen()
  else if (target === 'toolbar') barsVisible.value = false
  else {
    // router.back() returns before its async leave guards; retain Back ownership
    // until progress is acknowledged, including failed saves and rapid presses.
    await readerSession.flush()
    if (!nativeBackAlive || nativeBackHost.__pagewiseReaderBack !== handleNativeReaderBack) return
    // The save barrier may outlive chrome changes. Do not let the route guard
    // consume the same navigation Back a second time as a toolbar dismissal.
    barsVisible.value = false
    const origin = restorableView(window.history.state?.back)
    if (origin && origin !== route.path) router.back()
    else await router.replace('/library')
  }
}

const nativeBackHost = window as Window & { __pagewiseReaderBack?: () => boolean }
let nativeBackPending = false
let nativeBackAlive = true
function handleNativeReaderBack(source: 'system' | 'toolbar' = 'system'): boolean {
  if (!nativeBackAlive || nativeBackHost.__pagewiseReaderBack !== handleNativeReaderBack) return false
  if (nativeBackPending) return true
  nativeBackPending = true
  void readerBack(source)
    .catch(error => {
      if (!nativeBackAlive || nativeBackHost.__pagewiseReaderBack !== handleNativeReaderBack) return
      console.error('Pagewise: native Back failed', error)
      toast(t('reader.progressSaveFailed'), 'error')
    })
    .finally(() => { nativeBackPending = false })
  return true
}
let unbindHardwareKeys: (() => void) | null = null
onMounted(() => {
  nativeBackHost.__pagewiseReaderBack = handleNativeReaderBack
  unbindHardwareKeys = onyxNativeAccelerator.bindHardwarePageTurn(dir => {
    if (anyOverlayOpen(true) || selection.value) return
    turnPage(dir === 'next' ? 'right' : 'left')
  })
})
onBeforeUnmount(() => {
  nativeBackAlive = false
  unbindHardwareKeys?.()
  unbindHardwareKeys = null
  if (nativeBackHost.__pagewiseReaderBack === handleNativeReaderBack) delete nativeBackHost.__pagewiseReaderBack
})

function handleKeydown(e: KeyboardEvent) {
  // 在输入框里打字 (跳页 / 搜索 / AI) 时, 方向键和空格属于输入框
  const el = e.target as HTMLElement | null
  if (e.key !== 'Escape' && el && (el.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(el.tagName))) return
  if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); void readerBack(); return }
  if (blocksReaderTurn({ panel: anyOverlayOpen(), selection: !!selection.value, navigating: readerSession.navigating, interactive: isReaderInteractive(e.target) })) {
    if (!isReaderInteractive(e.target) && /^(ArrowLeft|ArrowRight|PageUp|PageDown| )$/.test(e.key)) e.preventDefault()
    return
  }
  if (/^(ArrowLeft|ArrowRight|PageUp|PageDown| )$/.test(e.key)) e.preventDefault()
  // 阅读模式快捷键 (M 面板 / Shift+T 打字机; 打字机运行中空格暂停等)
  if (modes.handleKey(e)) return
  if (dj.handleKey(e)) return
  if (e.key === 'ArrowLeft' || e.key === 'PageUp') turnPage('left')
  else if (e.key === 'ArrowRight' || e.key === 'PageDown' || e.key === ' ') turnPage('right')
}

function startAutoRead() {
  modes.stopForExternal('auto')
  // 带读同一时间只运行一个: 自动翻页开始时暂停听书 (听书会自己跟着翻页, 两者抢位置)
  if (ttsState.value === 'playing') pauseTTS()
  stopAutoRead()
  autoReading.value = true
  autoPaused.value = false
  runAutoEngine()
  // 开始后收起工具栏, 把屏幕留给正文 (轻点正文暂停时再呼出)
  hideBars()
}

/** 按当前生效的翻页 / 滚动方式开动 (暂停后继续、切换方式时也走这里) */
function runAutoEngine() {
  clearInterval(autoTimer)
  cancelAnimationFrame(autoRaf)
  if (!autoReading.value || autoPaused.value) return
  if (effectiveFlow.value === 'scrolled' && !view?.isFixedLayout) {
    autoLastTs = 0
    autoRaf = requestAnimationFrame(autoScrollFrame)
    return
  }
  autoTimer = setInterval(() => {
    if (autoHeld()) return
    if (fraction.value >= 0.999) {
      stopAutoRead()
      return
    }
    turnPage('right')
  }, settings.autoReadSeconds * 1000)
}

function stopAutoRead() {
  autoReading.value = false
  autoPaused.value = false
  clearInterval(autoTimer)
  cancelAnimationFrame(autoRaf)
}

function pauseAutoRead() {
  if (!autoReading.value) return
  autoPaused.value = true
  runAutoEngine()
}

function resumeAutoRead() {
  if (!autoReading.value) return
  autoPaused.value = false
  runAutoEngine()
}

/** 快一档 (dir = 1) / 慢一档 (dir = -1): 很慢 … 很快 五档, 见 services/autoReadSpeed */
function adjustAutoSpeed(dir: 1 | -1) {
  settings.autoReadSeconds = stepAutoSpeed(settings.autoReadSeconds, dir)
}

// ---- 滚动模式的匀速滚动 ----
let autoRaf = 0
let autoLastTs = 0
/** 浮点滚动位置 (scrollTop 会被取整, 慢速时每帧不足 1px, 需自己累计) */
let autoPos = -1
/** 手指按住 / 滚轮拨动正文后暂缓到这个时间, 松手后接着滚 */
let autoHoldUntil = 0
/** 上次让 foliate 报告位置 (relocate) 的时间: 连续滚动时它的 scroll 防抖永远等不到停顿 */
let autoReportTs = 0
let autoCrossing = false

/** 面板 / 抽屉打开、手指按住正文时暂缓 (不算暂停, 收起后自动继续) */
function autoHeld() {
  return Date.now() < autoHoldUntil || panel.value !== 'none' || settingsOpen.value || ttsPanel.value
    || readerMoreOpen.value || jumpOpen.value || !!activeAnnotation.value || !!selection.value
}

function holdAutoScroll(ms: number) {
  autoHoldUntil = Math.max(autoHoldUntil, Date.now() + ms)
  autoPos = -1
  autoCarry = 0
}

/** 跨章连续滚动时尚未推进的零头像素 (scrollBy 按整像素走, 慢速时每帧不足 1px) */
let autoCarry = 0

function autoScrollFrame(ts: number) {
  if (!autoReading.value || autoPaused.value) return
  autoRaf = requestAnimationFrame(autoScrollFrame)
  const dt = autoLastTs ? Math.min(100, ts - autoLastTs) : 0
  autoLastTs = ts
  const r = view?.renderer
  if (!r || !dt || loading.value || autoCrossing || !r.scrolled || autoHeld()) {
    if (autoHeld()) {
      autoPos = -1
      autoCarry = 0
    }
    return
  }
  const size = Number(r.size) || 0
  const viewSize = Number(r.viewSize) || 0
  if (!size) return
  // 跨章连续滚动: 在连续容器上按帧匀速推进, 章与章之间不停顿; 进度由渲染器滚动中节流派发的 relocate 更新
  if (r.continuous) {
    if (r.atEnd) {
      stopAutoRead()
      return
    }
    autoCarry += size / Math.max(3, settings.autoReadSeconds) * dt / 1000
    const step = Math.floor(autoCarry)
    if (step >= 1) {
      autoCarry -= step
      r.scrollBy(0, step)
    }
    pingReadingAuto()
    return
  }
  // 本节滚到底: 进入下一节 (foliate 的 next 在节尾切到下一节顶部); 全书读完则停
  if (viewSize - (r.start + size) <= 2) {
    if (fraction.value >= 0.999 || r.atEnd) {
      stopAutoRead()
      return
    }
    autoCrossing = true
    autoPos = -1
    Promise.resolve(r.next()).finally(() => {
      autoCrossing = false
      autoLastTs = 0
    })
    return
  }
  const speed = size / Math.max(3, settings.autoReadSeconds) // px/s
  const cur = Number(r.containerPosition) || 0
  // 用户手动滚过 (位置与自己累计的差太多) 就从当前位置接着走
  if (autoPos < 0 || Math.abs(autoPos - cur) > 4) autoPos = cur
  autoPos += speed * dt / 1000
  const delta = autoPos - cur
  // delta 必须为正: foliate 的 next(0) 会当成「翻一整屏」
  if (ts - autoReportTs > 1000 && delta >= 1) {
    // 每秒让 foliate 正常走一次「滚动到 + 报告位置」(关掉动画即刻完成), 进度、页码、自动保存照常更新
    autoReportTs = ts
    const animated = r.hasAttribute('animated')
    if (animated) r.removeAttribute('animated')
    void r.next(delta)
    if (animated) r.setAttribute('animated', '')
  } else {
    r.containerPosition = autoPos
  }
  pingReadingAuto()
}

watch(() => settings.autoReadSeconds, () => {
  if (autoReading.value && !autoPaused.value) runAutoEngine()
})
// 旋转屏幕等导致翻页 / 滚动方式改变: 换对应的推进方式
watch(effectiveFlow, () => {
  if (autoReading.value) runAutoEngine()
})

// ---- 听书 ----

// ---- 听书胶囊: 默认停在页眉留白处 (不挡正文), 可拖到任意位置并记住 ----
const MINI_POS_KEY = 'lightread-tts-mini-pos'
/** 胶囊中心点占阅读区宽高的比例; null 为默认停靠位置 */
const miniPos = ref<{ x: number; y: number } | null>(null)
try {
  const saved = JSON.parse(localStorage.getItem(MINI_POS_KEY) || 'null')
  if (saved && Number.isFinite(saved.x) && Number.isFinite(saved.y)) miniPos.value = saved
} catch { /* 用默认位置 */ }
const miniEl = ref<HTMLElement>()
let miniDrag: { id: number; sx: number; sy: number; moved: boolean; dx: number; dy: number } | null = null
const miniStyle = computed(() => miniPos.value
  ? { left: `${miniPos.value.x * 100}%`, top: `${miniPos.value.y * 100}%` }
  : undefined)

/** 浮动胶囊: 沉浸阅读时停在页眉留白; 用户拖过则一直停在那里 */
const ttsMiniFloating = computed(() => !ttsPanel.value && ttsState.value !== 'stopped' && (!barsVisible.value || !!miniPos.value))
/** 工具栏显示且胶囊未被拖走时, 改为嵌在顶栏中间 */
const ttsChipInBar = computed(() => ttsState.value !== 'stopped' && barsVisible.value && !miniPos.value)

function onMiniDown(e: PointerEvent) {
  if (e.button !== 0 || !miniEl.value) return
  const r = miniEl.value.getBoundingClientRect()
  miniDrag = {
    id: e.pointerId, sx: e.clientX, sy: e.clientY, moved: false,
    dx: e.clientX - (r.left + r.width / 2), dy: e.clientY - (r.top + r.height / 2),
  }
  miniEl.value.setPointerCapture?.(e.pointerId)
}

function onMiniMove(e: PointerEvent) {
  const d = miniDrag
  const el = miniEl.value
  const host = el?.offsetParent as HTMLElement | null
  if (!d || !el || !host || e.pointerId !== d.id) return
  if (!d.moved && Math.hypot(e.clientX - d.sx, e.clientY - d.sy) < 6) return
  d.moved = true
  const h = host.getBoundingClientRect()
  const halfW = el.offsetWidth / 2 + 6
  const halfH = el.offsetHeight / 2 + 6
  const cx = Math.min(h.width - halfW, Math.max(halfW, e.clientX - d.dx - h.left))
  const cy = Math.min(h.height - halfH, Math.max(halfH, e.clientY - d.dy - h.top))
  miniPos.value = { x: cx / h.width, y: cy / h.height }
}

function onMiniUp(e: PointerEvent) {
  const d = miniDrag
  if (!d || e.pointerId !== d.id) return
  miniDrag = null
  if (!d.moved) {
    ttsPanel.value = true
    return
  }
  try { localStorage.setItem(MINI_POS_KEY, JSON.stringify(miniPos.value)) } catch { /* 忽略 */ }
}

/** 双击胶囊回到默认停靠位置 */
function resetMiniPos() {
  miniPos.value = null
  try { localStorage.removeItem(MINI_POS_KEY) } catch { /* 忽略 */ }
}

// ---- 听书进度与剩余时间 (见 services/listenEta) ----
/** 每页字数 (只数文字), 由当前分节正文字数 / 页数得出; 0 为未知 */
const charsPerPage = ref(0)
const sectionChars = new Map<number, number>()
const bookCjk = ref(true)
/** 按引擎分别记语速: 在线 / 离线 / 系统语音快慢差别很大 */
const paceKey = () => `lightread-tts-pace:${settings.ttsEngine}`
const pace = ref<SpeechPace>({ cps: 0, samples: 0 })
let pausedAt = 0
let pausedTotal = 0
/** 每分钟刷新一次「几点听完」 */
const nowTick = ref(Date.now())
let nowTimer: ReturnType<typeof setInterval> | undefined

function loadPace() {
  try {
    const saved = JSON.parse(localStorage.getItem(paceKey()) || 'null')
    pace.value = saved && saved.cps > 0 ? { cps: saved.cps, samples: Math.min(saved.samples, 5) } : { cps: 0, samples: 0 }
  } catch { pace.value = { cps: 0, samples: 0 } }
}
loadPace()
watch(() => settings.ttsEngine, loadPace)

function notePace(text: string, seconds: number) {
  const next = recordPace(pace.value, countSpeechChars(text), seconds, settings.ttsRate)
  if (next === pace.value) return
  pace.value = next
  try { localStorage.setItem(paceKey(), JSON.stringify(next)) } catch { /* 忽略 */ }
}

function calibrateCharsPerPage(index: number) {
  if (!sectionChars.has(index)) {
    const doc: Document | undefined = view?.renderer?.getContents?.()?.find((c: any) => c.index === index)?.doc
    if (!doc?.body) return
    sectionChars.set(index, countSpeechChars(doc.body.textContent))
  }
  const chars = sectionChars.get(index) ?? 0
  // 只有插图的分节 (封面等) 字数太少, 用它算每页字数会严重偏低
  if (chars >= 200 && secCounts[index]) charsPerPage.value = chars / secCounts[index]
}

/** 本章 / 全书还要听多少秒 */
const listenEta = computed(() => {
  const p = pageInfo.value
  if (!p || fixedLayout.value || !charsPerPage.value) return null
  const cps = paceCps(pace.value, settings.ttsRate, bookCjk.value)
  // 当前这一屏按读了一半算
  const chapterPages = (chapterLeft.value ?? p.sectionLeft) + (p.last - p.current + 1) / 2
  const bookPages = p.total - p.last + (p.last - p.current + 1) / 2
  return {
    chapter: chapterPages * charsPerPage.value / cps,
    book: bookPages * charsPerPage.value / cps,
  }
})

function humanTime(seconds: number) {
  const d = humanizeDuration(seconds)
  if (d.kind === 'lessThanMinute') return t('tts.lessThanMinute')
  if (d.kind === 'minutes') return t('tts.aboutMinutes', { n: d.m })
  if (d.kind === 'hours') return t('tts.aboutHours', { n: d.h })
  return t('tts.aboutHoursMinutes', { h: d.h, m: d.m })
}

function clockText(seconds: number, kind: 'listen' | 'read' = 'listen') {
  const c = finishClock(seconds, new Date(nowTick.value))
  if (!c) return ''
  const clock = `${c.hh}:${c.mm}`
  if (kind === 'read') return c.dayOffset > 0 ? t('readingMode.finishTomorrow', { clock }) : t('readingMode.finishAt', { clock })
  return c.dayOffset > 0 ? t('tts.finishTomorrow', { clock }) : t('tts.finishAt', { clock })
}

const chapterEtaText = computed(() => listenEta.value ? t('tts.chapterLeft', { time: humanTime(listenEta.value.chapter) }) : '')
const chapterFinishText = computed(() => listenEta.value ? clockText(listenEta.value.chapter) : '')
const bookFinishText = computed(() => listenEta.value ? clockText(listenEta.value.book) : '')

/** 本章进度 (0–1): 按目录项在全书的位置; 目录位置还没算出时为 null */
const chapterProgress = computed(() => {
  const f = fraction.value
  if (!tocFractionsReady.value || !tocFractions.length) return null
  let start = 0
  let end = 1
  for (const item of tocFractions) {
    if (item.fraction <= f + 1e-6) start = item.fraction
    else { end = item.fraction; break }
  }
  return end > start ? Math.min(1, Math.max(0, (f - start) / (end - start))) : null
})

watch(() => ttsState.value !== 'stopped' || ttsPanel.value, on => {
  clearInterval(nowTimer)
  if (on) {
    nowTick.value = Date.now()
    nowTimer = setInterval(() => { nowTick.value = Date.now() }, 30000)
  }
})

// ---- 本地离线语音包 ----
/** 语音包已装好且可用 (未因闪退暂停); 下载 / 恢复由 LocalTtsPack 处理 */
const localInstalled = computed(() => localPack.installed && !localPack.crashed)
const refreshLocalStatus = () => refreshLocalPack()

async function auditionLocal() {
  try {
    await playAudio(await localTtsSynthesize(t('tts.sampleText'), settings.localVoiceId, settings.ttsRate))
  } catch (e: any) {
    toast(e?.message ?? t('tts.auditionFailed'), 'error')
  }
}

async function openTTSPanel() {
  const next = !ttsPanel.value
  closeOverlays()
  ttsPanel.value = next
  if (ttsPanel.value) {
    refreshLocalStatus()
    // 离线模型首次加载需 10–20s, 打开面板时就在后台加载
    warmUpSpeech()
    void refreshBookmarkOnPage()
  }
  if (ttsPanel.value && !ttsVoices.value.length) {
    ttsVoices.value = (await listVoicesSorted()).map(v => ({ name: v.name, lang: v.lang }))
  }
}

// ---- 听书主流程: 句子游标定位 + 连续播放器出声 (见 services/readAloud, services/listenPlayer) ----
// 句子键 "分节:段:句"; 播放器在某句开始出声时回调, 这里负责高亮、跟随翻页、记断点。
const ttsBuffering = ref(false)
const nativeListening = ref<NativeSpeechSnapshot | null>(null)
const nativePreparing = computed(() => settings.ttsEngine === 'system' && isNativeSystemTts() && ttsBuffering.value)
let nativeSpeechBlob: Blob | null = null
let nativeSpeechVersion: Promise<string> | null = null
/** 用户在朗读中翻页 / 跳转: 继续朗读但不再拉回视图, 提供「回到朗读位置 / 从这页听」 */
const listenDetached = ref(false)
const currentListenKey = ref('')
/** 每个已渲染分节文档一个句子游标 (跨章连续滚动时同时有多个文档) */
const slotCursors = new WeakMap<Document, SentenceCursor>()
const offscreenDocs = new Map<number, Document>()
const listenTexts = new Map<string, string>()
/** 本次会话离线合成跟不上的次数; 达到 2 次在面板上给出「改用在线模型」 */
let localStutters = 0
const localTooSlow = ref(false)

function switchToOnline() {
  localTooSlow.value = false
  localStutters = 0
  resetEdgeFailure()
  settings.ttsEngine = 'edge'
}
let listenChain: Promise<void> = Promise.resolve()
let lastSentenceStart: { key: string; at: number; pausedBefore: number } | null = null

const listenPlayer = new ListenPlayer({
  onSentenceStart: key => {
    // 定时到了句子边界 (听完本章 / 系统语音读完这句): 下一句一开口就停, 不读半句
    if (!listenPlayer.nativeActive && sleepStopsBefore(key)) sleepPause()
    // 定时器在后台 / 熄屏时可能被节流: 每句开头也对一下表
    else if (!listenPlayer.nativeActive && sleepAt.value && !sleepFading.value && Date.now() >= sleepAt.value - SLEEP_FADE_SECONDS * 1000) void sleepNow()
    listenChain = listenChain.then(() => onListenSentence(key)).catch(() => {})
  },
  onEnd: (reason, error) => {
    ttsBuffering.value = false
    if (reason === 'error') toast(t(systemTtsErrorKey(error)), 'error')
    if (reason === 'finished') toast(t('tts.bookFinished'), 'success')
    finishListenSession() // Includes Stop from native notification/media controls.
  },
  onNativeState: snapshot => {
    const previous = nativeListening.value
    nativeListening.value = snapshot
    if (snapshot.committed && snapshot.key) currentListenKey.value = snapshot.key
    if (snapshot.state === 'paused' && ['timer', 'chapter'].includes(snapshot.reason)) { sleepMode.value = 0; sleepAt.value = 0 }
    if (snapshot.state === 'paused' && snapshot.reason.startsWith('focus_') && previous?.reason !== snapshot.reason) toast(t('tts.focusPaused'), 'info')
    if (snapshot.state === 'playing' || (snapshot.state === 'preparing' && ttsState.value !== 'paused')) ttsState.value = 'playing'
    else if (snapshot.state === 'paused') ttsState.value = 'paused'
  },
  onBuffering: waiting => {
    ttsBuffering.value = waiting
    // 已经出声后又缓冲 = 合成跟不上播放; 离线模型连续两次即提示改用在线模型
    if (waiting && currentListenKey.value && settings.ttsEngine === 'local') {
      localStutters++
      if (localStutters === 2) {
        localTooSlow.value = true
        toast(t('tts.localSlow'), 'info', 5000)
      }
    }
  },
}, async () => {
  if (!nativeSpeechBlob) throw Object.assign(new Error('source_unavailable'), { code: 'source_unavailable' })
  nativeSpeechVersion ??= speechSourceVersion(nativeSpeechBlob, `foliate-${TEXT_EPUB_LAYOUT}-sentences-v1`)
  return { owner: bookId, sourceVersion: await nativeSpeechVersion }
})

/**
 * 正在显示的分节 (阅读线所在的主章)。跨章连续滚动时 getContents() 返回所有已载分节,
 * 按最近一次 relocate 的分节号挑; 单章渲染时只有一个
 */
function displayedContent(): { doc: Document; index: number } | null {
  const list: any[] = view?.renderer?.getContents?.() ?? []
  const current = view?.lastLocation?.section?.current
  const c = (typeof current === 'number' ? list.find(x => x.index === current && x.doc) : null) ?? list[0]
  return c?.doc ? { doc: c.doc, index: c.index } : null
}

/** 已渲染在屏上 (含连续滚动预载在上下方) 的某一分节 */
function loadedContent(index: number): { doc: Document; index: number } | null {
  const c = (view?.renderer?.getContents?.() ?? []).find((x: any) => x.index === index && x.doc)
  return c ? { doc: c.doc, index: c.index } : null
}

function cursorForDoc(doc: Document): SentenceCursor {
  let c = slotCursors.get(doc)
  if (!c) {
    c = new SentenceCursor(doc)
    slotCursors.set(doc, c)
  }
  return c
}

function cursorForDisplayed(): { cursor: SentenceCursor; index: number } | null {
  const shown = displayedContent()
  if (!shown) return null
  return { cursor: cursorForDoc(shown.doc), index: shown.index }
}

/** 预读后续分节用离屏文档, 与显示文档同源同结构, 句子编号一致 */
async function docForSection(index: number, strict = false): Promise<Document | null> {
  const shown = strict ? null : loadedContent(index)
  if (shown) return shown.doc
  const cached = offscreenDocs.get(index)
  if (cached) return cached
  try {
    const doc: Document = await view.book.sections[index].createDocument()
    if (offscreenDocs.size >= 3) offscreenDocs.delete(offscreenDocs.keys().next().value!)
    offscreenDocs.set(index, doc)
    return doc
  } catch (error) {
    if (strict) throw Object.assign(new Error('extraction_failed'), { code: 'extraction_failed', cause: error })
    return null
  }
}

function rememberText(key: string, text: string) {
  listenTexts.set(key, text)
  if (listenTexts.size > 400) listenTexts.delete(listenTexts.keys().next().value!)
}

/** 从 (分节, 位置) 起依次产出句子; 本节读完自动续下一节, 书末返回 null */
function makeFeed(startIndex: number, startPos: CursorPos | null, strict = settings.ttsEngine === 'system' && isNativeSystemTts()): ListenFeed & { expectedUnits: number; drainCoverage(): number[] } {
  let index = startIndex
  let cur: SentenceCursor | null = null
  let fresh = false
  const total = view.book?.sections?.length ?? 0
  let covered: number[] = []
  return {
    expectedUnits: strict ? total : 0,
    drainCoverage() { const result = covered; covered = []; return result },
    nativeFull: () => makeFeed(0, null, true),
    async next() {
      for (let guard = 0; guard < 100000; guard++) {
        if (!cur) {
          if (index >= total) return null
          const excluded = strict ? view.book.sections[index].linear === 'no' : !secSizes[index]
          if (excluded) { if (strict) covered.push(index); index++; continue }
          const doc = await docForSection(index, strict)
          if (!doc) { index++; continue }
          cur = new SentenceCursor(doc)
          if (startPos && index === startIndex) {
            cur.pos = startPos
            fresh = !!cur.current() || cur.first()
          } else fresh = cur.first()
          startPos = null
          if (!fresh) { if (strict) covered.push(index); cur = null; index++; continue }
        } else if (!fresh && !cur.next()) {
          if (strict) covered.push(index)
          cur = null
          index++
          continue
        }
        fresh = false
        const { block, sentence } = cur.pos
        const text = cur.text()
        const paragraphEnd = sentence === cur.sentencesOf(block).length - 1
        const sectionEnd = paragraphEnd && cur.peek(1).length === 0
        const key = `${index}:${block}:${sentence}`
        rememberText(key, text)
        return { key, text, paragraphEnd, sectionEnd }
      }
      return null
    },
  }
}

const parseKey = (key: string) => {
  const [index, block, sentence] = key.split(':').map(Number)
  return { index, pos: { block, sentence } as CursorPos }
}

/** iframe 里的 Range 来自另一个全局, instanceof Range 不成立, 按特征判断 */
const isRange = (x: unknown): x is Range => !!x && typeof (x as Range).startContainer === 'object' && typeof (x as Range).collapse === 'function'

/** 当前朗读句的 Range (仅当它所在的分节已渲染; 跨章连续滚动时可以是主章上下方预载好的分节) */
function listenRange(key = currentListenKey.value): Range | null {
  if (!key) return null
  const { index, pos } = parseKey(key)
  const shown = loadedContent(index)
  if (!shown) return null
  const cursor = cursorForDoc(shown.doc)
  cursor.pos = pos
  return cursor.current()
}

/**
 * 朗读句高亮画在 foliate 的标注叠层上, 不借用文档选区: 否则每读一句都会冲掉用户正在划的词,
 * 听书时没法划线、写想法、「从这里听」。
 */
const TTS_MARK = 'lr-tts-sentence'
/** 朗读句标记随正文主题取色 (墨水屏为下划线), 句内文字对比度 ≥ 4.5:1, 见 readerTheme.LISTEN_MARKS */
const listenMark = computed(() => listenMarkStyle(effectiveReader.value.theme, appDark.value, lateModes.value?.readerStyle.value))
const SVG_NS = 'http://www.w3.org/2000/svg'
/** overlayer 绘制函数: 色块 (按主题透明度) 或下划线; rects 是 foliate 给出的行框 */
function drawListenMark(rects: Array<{ left: number; top: number; width: number; height: number }>, opts: { mark: ListenMarkStyle; padding?: number }) {
  const { mark, padding = 0 } = opts
  const g = document.createElementNS(SVG_NS, 'g')
  g.setAttribute('fill', mark.color)
  g.style.opacity = String(mark.opacity)
  for (const r of rects) {
    const el = document.createElementNS(SVG_NS, 'rect')
    if (mark.underline) {
      const thick = Math.max(2, Math.round(r.height * 0.09))
      el.setAttribute('x', String(r.left))
      el.setAttribute('y', String(r.top + r.height - thick / 2))
      el.setAttribute('width', String(r.width))
      el.setAttribute('height', String(thick))
    } else {
      el.setAttribute('x', String(r.left - padding))
      el.setAttribute('y', String(r.top - padding))
      el.setAttribute('width', String(r.width + padding * 2))
      el.setAttribute('height', String(r.height + padding * 2))
    }
    g.append(el)
  }
  return g
}
/**
 * 画朗读高亮并让视图跟上。scroll: true = 跟随 (在舒适区就不动, 读者刚滑过就先不抢);
 * 'force' = 读者主动要看这句 (跳句 / 回到朗读位置): 不管刚才滑没滑过, 不在舒适区就挪过来
 */
function highlightListen(range: Range, scroll: boolean | 'force' = true) {
  const isEink = Boolean(lateModes.value?.einkActive.value || lateModes.value?.einkDevice || settings.readingMode.eink.enabled)
  // D5: Suppress per-sentence DOM highlight flashes while actively playing on E-Ink;
  // page-turn-only REGAL keeps the display calm. Show static underline when paused or explicitly jumped.
  if (isEink && ttsState.value === 'playing' && scroll !== 'force') {
    if (scroll) followText(range, false)
    return
  }
  clearListenHighlight()
  const doc = range.startContainer.ownerDocument
  const target = view.renderer.getContents?.()?.find((c: any) => c.doc === doc)
  try { target?.overlayer?.add(TTS_MARK, range, drawListenMark, { mark: listenMark.value, padding: 1 }) } catch { /* 叠层未就绪 */ }
  if (scroll) followText(range, scroll === 'force')
}

// ---- 阅读焦点 (services/readingFocus.ts): 程序把视图移到一段文字时, 落在可读区 38% 的焦点线,
// 不贴顶边、不钻到顶栏下面; 跟随时在 25%–65% 舒适区里就不动。只管滚动模式, 翻页模式照旧翻到目标所在页 ----
const prefersReducedMotion = () => {
  if (lateModes.value?.einkActive.value || lateModes.value?.einkDevice || settings.readingMode.eink.enabled) return true
  try { return !!window.matchMedia?.('(prefers-reduced-motion: reduce)').matches } catch { return false }
}
/** 滚动模式且渲染器支持阅读焦点 (fork 的 rangeBox / scrollToRange) */
function focusFlow(): boolean {
  const r = view?.renderer
  return !!r && effectiveFlow.value === 'scrolled' && !!r.scrolled && !view.isFixedLayout && typeof r.scrollToRange === 'function'
}
/**
 * 可读区: 渲染器视口减去此刻盖在正文上的东西 — 显示中的顶栏 / 底栏, 手机上的听书抽屉。
 * 工具栏有 0.25s 的位移过渡, 用 offsetTop/offsetHeight (不受 transform 影响) 量它们停稳后的位置
 */
function focusArea(): Area {
  const r = view.renderer
  const host: DOMRect = r.getBoundingClientRect()
  const viewport = Number(r.size) || host.height
  const shell = container.value?.closest('.reader') as HTMLElement | null
  let insetTop = 0
  let insetBottom = 0
  if (shell && barsVisible.value) {
    const top0 = shell.getBoundingClientRect().top
    const bar = (sel: string) => shell.querySelector<HTMLElement>(`:scope > ${sel}`)
    const head = bar('.bar.top')
    const foot = bar('.bar.bottom')
    if (head) insetTop = top0 + head.offsetTop + head.offsetHeight - host.top
    if (foot) insetBottom = host.top + viewport - (top0 + foot.offsetTop)
  }
  const sheet = ttsPanel.value ? shell?.querySelector<HTMLElement>(':scope > .tts-panel') : null
  if (sheet) {
    // 只有铺满宽度、贴着底边的抽屉才算遮挡 (桌面上的听书面板是右上角的小卡片)
    const rect = sheet.getBoundingClientRect()
    if (rect.width >= host.width * 0.9 && rect.bottom >= host.bottom - 2) insetBottom = Math.max(insetBottom, host.bottom - rect.top)
  }
  return readingArea(viewport, insetTop, insetBottom)
}
/** 一次性跳转的落点 (相对视口顶边 px) */
const focusJumpOptions = () => ({ at: jumpLine(focusArea()), behavior: prefersReducedMotion() ? 'auto' : 'smooth' })

/** 跟随一段文字 (听书当前句): 在舒适区就不动, 否则平稳挪到焦点线; 读者 4 秒内滑过则不抢 (force 除外) */
function followText(range: Range, force = false) {
  const r = view?.renderer
  if (!r) return
  if (!focusFlow()) {
    // 翻页模式: 翻到这句所在的页 (原行为)
    r.scrollToAnchor?.(range)
    return
  }
  if (!force && followHeld(listenSteerAt, performance.now())) return
  const box = r.rangeBox(range)
  if (!box) {
    r.scrollToAnchor?.(range)
    return
  }
  const at = followTarget(box, focusArea())
  if (at == null) return
  const motion = scrollMotion(box.top - at, box.viewport, prefersReducedMotion())
  void r.scrollToRange(range, { at, ...motion })
}

/**
 * 跳到书里的一段文字 (搜索结果、划线、伴读要句、听书断点): 滚动模式下目标首行落在焦点线, 近处平滑滚过去。
 * 书签 / 续读 / 「回到第 N 页」记的是当时屏幕顶上那一行, 照旧顶端对齐还原屏幕 — 若也挪到焦点线,
 * 每打开一次记下的位置就往前退一截。章节 / 目录跳转也照旧, 章首在顶上。
 */
async function navigateReader(target: string, focus = false) {
  const currentView = view
  if (!currentView?.renderer) throw new Error('Reader unavailable')
  const resolved = await currentView.resolveNavigation(target)
  if (!resolved || !Number.isInteger(resolved.index) || !currentView.book?.sections?.[resolved.index]) throw new Error('Source unavailable')
  // foliate view.goTo catches renderer failures; inspection must keep Return available on failure.
  await currentView.renderer.goTo(focus && focusFlow() ? { ...resolved, focus: focusJumpOptions() } : resolved)
  if (currentView !== view) throw new Error('Reader context changed')
  if (typeof resolved.anchor === 'function') {
    const content = currentView.renderer.getContents?.().find((item: { index: number }) => item.index === resolved.index)
    if (!content?.doc || resolved.anchor(content.doc) == null) throw new Error('Source anchor unavailable')
  }
}

async function goToText(target: string) {
  await navigateReader(target, true)
  view.history?.pushState?.(target)
}

/**
 * 听书时读者自己滑动 / 拖滚动条: 4 秒内不自动跟随; 停手后若朗读句已滑出屏幕, 转为「回到朗读位置」;
 * 滑回来、朗读句又出现在屏上, 就接着跟。只在滚动模式下 (翻页模式的手动翻页本来就会转为「回到朗读位置」)
 */
let listenSteerAt = -Infinity
let steerCheckTimer: ReturnType<typeof setTimeout> | undefined
function noteReaderSteer() {
  if (ttsState.value === 'stopped' || !focusFlow()) return
  listenSteerAt = performance.now()
  clearTimeout(steerCheckTimer)
  steerCheckTimer = setTimeout(checkListenOnScreen, 450)
}
function checkListenOnScreen() {
  if (ttsState.value === 'stopped' || !focusFlow() || !currentListenKey.value) return
  const range = listenRange()
  const box = range ? view.renderer.rangeBox(range) : null
  const onScreen = !!box && isOnScreen(box, box.viewport)
  if (!onScreen) listenDetached.value = true
  else if (listenDetached.value) listenDetached.value = false
}

watch(ttsState, (next, prev) => {
  if (prev === 'playing' && next !== 'playing') flushListenBookmark()
})
watch(listenMark, () => {
  if (ttsState.value === 'stopped' || listenDetached.value) return
  const range = listenRange()
  if (range) highlightListen(range, false)
})

function clearListenHighlight() {
  for (const c of view?.renderer?.getContents?.() ?? []) {
    try { c.overlayer?.remove(TTS_MARK) } catch { /* 忽略 */ }
  }
}

async function onListenSentence(key: string) {
  measurePace(key)
  pingReadingAuto()
  currentListenKey.value = key
  const { index } = parseKey(key)
  if (!listenDetached.value) {
    // 朗读进入下一分节: 翻过去 (跨章连续滚动时它多半已预载在下方, 直接滚过去, 不重新加载);
    // 滚动模式下直接把这句放到焦点线, 不先停在章首再挪一次。读者刚滑过 (4 秒内) 就不去拽
    if (!loadedContent(index) && !(focusFlow() && followHeld(listenSteerAt, performance.now()))) {
      await goToListenSection(index, parseKey(key).pos)
    }
    const range = listenRange(key)
    if (range) {
      highlightListen(range)
    }
  }
  saveBookmarkFor(key)
  updateMediaSession()
}

/** 两句起点的时间差 ÷ 上一句字数 = 实际语速 (扣除暂停) */
function measurePace(key: string) {
  const now = performance.now()
  const prev = lastSentenceStart
  lastSentenceStart = { key, at: now, pausedBefore: pausedTotal }
  if (!prev || ttsBuffering.value) return
  const text = listenTexts.get(prev.key)
  if (text) notePace(text, (now - prev.at - (pausedTotal - prev.pausedBefore)) / 1000)
}

// ---- 断点续读: 每句开始时记下位置 (CFI), 下次从这句接着听 ----
const listenBookmark = ref<ListenBookmark | null>(loadListenBookmark(bookId))
let bookmarkTimer: ReturnType<typeof setTimeout> | undefined
let pendingBookmarkKey = ''
let lastBookmarkSavedAt = 0
const BOOKMARK_THROTTLE_MS = 15_000

async function persistBookmarkNow(key: string) {
  if (!key) return
  lastBookmarkSavedAt = Date.now()
  const { index, pos } = parseKey(key)
  const doc = await docForSection(index)
  if (!doc) return
  const c = new SentenceCursor(doc)
  c.pos = pos
  const range = c.current()
  if (!range) return
  let cfi = ''
  try { cfi = view.getCFI(index, range) } catch { return }
  // 翻到别处时页面上的章名不是朗读处的, 沿用上一次的
  const chapter = listenDetached.value ? (listenBookmark.value?.chapter ?? chapterLabel.value) : chapterLabel.value
  const mark: ListenBookmark = { cfi, chapter, snippet: c.text(range).slice(0, 28), at: Date.now() }
  listenBookmark.value = mark
  saveListenBookmark(bookId, mark)
}

function flushListenBookmark() {
  clearTimeout(bookmarkTimer)
  bookmarkTimer = undefined
  if (pendingBookmarkKey) {
    const key = pendingBookmarkKey
    pendingBookmarkKey = ''
    void persistBookmarkNow(key)
  }
}

function saveBookmarkFor(key: string) {
  pendingBookmarkKey = key
  clearTimeout(bookmarkTimer)
  const elapsed = Date.now() - lastBookmarkSavedAt
  const waitMs = ttsState.value === 'playing' && lastBookmarkSavedAt > 0
    ? Math.max(400, BOOKMARK_THROTTLE_MS - elapsed)
    : 400
  bookmarkTimer = setTimeout(() => {
    bookmarkTimer = undefined
    const target = pendingBookmarkKey
    pendingBookmarkKey = ''
    void persistBookmarkNow(target)
  }, waitMs)
}

/** 断点所在句的位置; 断点在显示中的分节时同时给出 Range */
async function resolveBookmark(mark: ListenBookmark): Promise<{ index: number; pos: CursorPos; range: Range | null } | null> {
  try {
    const { index, anchor } = await view.resolveNavigation(mark.cfi)
    const doc = await docForSection(index)
    if (!doc || typeof anchor !== 'function') return null
    const target: Range | Element | null = anchor(doc)
    if (!target) return null
    const c = new SentenceCursor(doc)
    const node = isRange(target) ? target.startContainer : target
    const offset = isRange(target) ? target.startOffset : 0
    if (!c.seek(node, offset)) return null
    return { index, pos: c.pos, range: loadedContent(index) ? c.current() : null }
  } catch { return null }
}

/** 断点就在当前页上: 「开始」直接从断点那句接着读 */
const bookmarkOnPage = ref(false)
async function refreshBookmarkOnPage() {
  const mark = listenBookmark.value
  const visible: Range | undefined = view?.lastLocation?.range
  if (!mark || !visible) { bookmarkOnPage.value = false; return }
  const hit = await resolveBookmark(mark)
  // 跨章连续滚动时断点可能在另一个分节文档里, 跨文档 comparePoint 会抛 WrongDocumentError
  const range = hit?.range
  try {
    bookmarkOnPage.value = !!range && range.startContainer.ownerDocument === visible.startContainer.ownerDocument
      && visible.comparePoint(range.startContainer, range.startOffset) === 0
  } catch { bookmarkOnPage.value = false }
}

const bookmarkAgo = computed(() => {
  const mark = listenBookmark.value
  if (!mark) return ''
  const b = agoBucket(mark.at, nowTick.value)
  if (b.kind === 'justNow') return t('tts.agoJustNow')
  if (b.kind === 'minutes') return t('tts.agoMinutes', { n: b.n })
  if (b.kind === 'hours') return t('tts.agoHours', { n: b.n })
  if (b.kind === 'yesterday') return t('tts.agoYesterday')
  return t('tts.agoDays', { n: b.n })
})

type ListenFrom = 'auto' | 'page' | 'bookmark' | { range: Range }

/** 开始朗读: auto = 断点在本页则接着断点, 否则从本页第一句 */
async function startTTS(from: ListenFrom = 'auto') {
  if (!view) return
  modes.stopForExternal('tts')
  stopAutoRead()
  if (view.isFixedLayout) {
    toast(t('tts.fixedLayoutUnsupported'), 'error')
    return
  }
  resetEdgeFailure()
  let index: number
  let pos: CursorPos | null = null
  const savedNative = settings.ttsEngine === 'system' && isNativeSystemTts() ? nativeListening.value : null
  const nativeComplete = !!savedNative?.committed && savedNative.owner === bookId && savedNative.index >= savedNative.count
  const useBookmark = from === 'bookmark' || (from === 'auto' && !nativeComplete && bookmarkOnPage.value && !!listenBookmark.value)
  if (from === 'bookmark' && nativeComplete) { toast(t('tts.bookFinished'), 'success'); return }
  if (useBookmark) {
    if (savedNative?.committed && savedNative.owner === bookId && savedNative.key && savedNative.index < savedNative.count) {
      const nativePos = parseKey(savedNative.key); index = nativePos.index; pos = nativePos.pos
    } else {
      const hit = listenBookmark.value ? await resolveBookmark(listenBookmark.value) : null
      if (hit) {
        index = hit.index
        pos = hit.pos
        if (displayedContent()?.index !== index) await goToText(listenBookmark.value!.cfi).catch(() => {})
      } else return startTTS('page')
    }
  } else {
    const visible: Range | undefined = typeof from === 'object' ? undefined : view.lastLocation?.range
    // 跨章连续滚动时屏上有多个分节文档: 以选区 / 可见范围所在的文档为准
    const ownerDoc = typeof from === 'object' ? from.range.startContainer.ownerDocument : visible?.startContainer.ownerDocument
    const owner = ownerDoc ? (view.renderer.getContents?.() ?? []).find((x: any) => x.doc === ownerDoc) : null
    const shown = owner ? { cursor: cursorForDoc(owner.doc), index: owner.index as number } : cursorForDisplayed()
    if (!shown) return
    index = shown.index
    const c = shown.cursor
    if (typeof from === 'object') {
      if (!c.seek(from.range.startContainer, from.range.startOffset)) return
    } else {
      if (!visible || !c.seek(visible.startContainer, visible.startOffset)) c.first()
      // 本页第一句若始于上一页, 从本页完整的第一句开始, 免得视图被拉回上一页
      const cur = c.current()
      if (cur && visible && cur.startContainer.ownerDocument === visible.startContainer.ownerDocument
        && cur.compareBoundaryPoints(Range.START_TO_START, visible) < 0 && c.pos.sentence > 0) c.next()
    }
    pos = c.pos
  }
  listenDetached.value = false
  lastSentenceStart = null
  localStutters = 0
  localTooSlow.value = false
  restartOnResume = false
  reanchorSleep()
  ttsState.value = 'playing'
  if (settings.ttsEngine === 'system' && isNativeSystemTts()) listenPlayer.setNativeSleep({ deadline: sleepAt.value, stopAtSection: sleepMode.value === 'chapter' }, false)
  const feed = makeFeed(index!, pos)
  feed.nativeResume = useBookmark
  listenPlayer.play(feed)
  setupMediaSession()
}

function pauseTTS() {
  if (ttsState.value !== 'playing') return
  ttsState.value = 'paused'
  pausedAt = performance.now()
  listenPlayer.pause()
  updateMediaSession()
}

function resumeTTS() {
  if (ttsState.value !== 'paused') return
  ttsState.value = 'playing'
  if (pausedAt) pausedTotal += performance.now() - pausedAt
  pausedAt = 0
  // 定时淡出停下的 / 暂停时改了语速音色: 从这一句开头重读, 不接着半句
  if (restartOnResume && currentListenKey.value) {
    restartOnResume = false
    restartCurrentSentence()
  } else listenPlayer.resume()
  updateMediaSession()
}

function stopTTS() {
  if (pausedAt) pausedTotal += performance.now() - pausedAt
  pausedAt = 0
  listenPlayer.stop()
  finishListenSession()
}

/** 从当前朗读句的开头重新合成、播放 (换了语速 / 音色, 或定时停止后继续) */
function restartCurrentSentence() {
  const key = currentListenKey.value
  if (!key || ttsState.value === 'stopped') return
  const { index, pos } = parseKey(key)
  lastSentenceStart = null
  listenPlayer.play(makeFeed(index, pos))
}
/** 下次「继续」时从当前句开头读 */
let restartOnResume = false

function finishListenSession() {
  restartOnResume = false
  ttsState.value = 'stopped'
  ttsBuffering.value = false
  if (!nativeListening.value?.committed) nativeListening.value = null
  listenDetached.value = false
  currentListenKey.value = ''
  clearListenHighlight()
  setSleep(0)
  clearMediaSession()
  void refreshBookmarkOnPage()
}

// ---- 跳句 / 跳段: 立即移到目标句并高亮, 连按时合并为一次重新合成 ----
let skipTimer: ReturnType<typeof setTimeout> | undefined
let skipTarget: { index: number; pos: CursorPos } | null = null

async function skipListen(kind: 'sentence' | 'paragraph', dir: 1 | -1) {
  if (settings.ttsEngine === 'system' && isNativeSystemTts()) {
    if (!nativePreparing.value) listenPlayer.nativeSeek(dir, undefined, kind)
    return
  }
  const key = skipTarget ? `${skipTarget.index}:${skipTarget.pos.block}:${skipTarget.pos.sentence}` : currentListenKey.value
  if (ttsState.value === 'stopped' || !key) return
  let { index, pos } = parseKey(key)
  let doc = await docForSection(index)
  if (!doc) return
  let c = new SentenceCursor(doc)
  c.pos = pos
  let moved = kind === 'sentence' ? (dir > 0 ? c.next() : c.prev()) : (dir > 0 ? c.nextBlock() : c.prevBlock())
  // 跨分节
  for (let i = index + dir; !moved && i >= 0 && i < (view.book?.sections?.length ?? 0); i += dir) {
    if (!secSizes[i]) continue
    doc = await docForSection(i)
    if (!doc) continue
    c = new SentenceCursor(doc)
    moved = dir > 0 ? c.first() : (kind === 'paragraph' ? c.last() && c.prevBlock() || c.last() : c.last())
    if (moved) index = i
  }
  if (!moved) return
  skipTarget = { index, pos: c.pos }
  listenDetached.value = false
  restartOnResume = false
  reanchorSleep()
  const nextKey = `${index}:${c.pos.block}:${c.pos.sentence}`
  currentListenKey.value = nextKey
  listenSteerAt = -Infinity
  if (!loadedContent(index)) await goToListenSection(index, c.pos)
  const range = listenRange(nextKey)
  if (range) highlightListen(range, 'force')
  clearTimeout(skipTimer)
  skipTimer = setTimeout(() => {
    const target = skipTarget
    skipTarget = null
    if (!target || ttsState.value === 'stopped') return
    ttsState.value = 'playing'
    lastSentenceStart = null
    listenPlayer.play(makeFeed(target.index, target.pos))
  }, 350)
}

/** 回到正在朗读的那一句 (翻页走开后) */
async function returnToListening() {
  listenDetached.value = false
  const key = currentListenKey.value
  if (!key) return
  const { index, pos } = parseKey(key)
  listenSteerAt = -Infinity
  if (!loadedContent(index)) await goToListenSection(index, pos)
  const range = listenRange(key)
  if (range) highlightListen(range, 'force')
}

/** 朗读句所在分节没在屏上: 打开它; 滚动模式下顺带把这句放到焦点线 (翻页模式照旧打开章首, 随后翻到句子所在页) */
async function goToListenSection(index: number, pos: CursorPos) {
  const target: Record<string, unknown> = { index }
  if (focusFlow()) {
    target.anchor = (doc: Document) => {
      const c = cursorForDoc(doc)
      c.pos = pos
      return c.current() ?? 0
    }
    target.focus = focusJumpOptions()
  }
  try { await view.renderer.goTo(target) } catch { /* 留在原处, 继续读 */ }
}

/** 从朗读中翻到 / 跳到的这一页重新开始读 */
function listenFromHere() {
  void startTTS('page')
}

/** 划词时记下的选区 (点浮条按钮时 iframe 选区可能已变) */
let selectionRange: Range | null = null

/** 选中文字 → 从这里开始听 */
function listenFromSelection() {
  const range = selectionRange
  selection.value = null
  selectionRange = null
  range?.startContainer.ownerDocument?.getSelection()?.removeAllRanges()
  if (range) void startTTS({ range })
}

// 换音色 / 倍速 / 引擎: 从正在读的这一句开头按新设置重读 (拖语速滑条时停手 0.4 秒再重读一次);
// 暂停中改的, 继续时从这句开头读
let settingsRestartTimer: ReturnType<typeof setTimeout> | undefined
watch(() => [settings.ttsEngine, settings.ttsRate, settings.edgeVoice, settings.localVoiceId, settings.ttsVoice], () => {
  if (ttsState.value === 'stopped') return
  clearTimeout(settingsRestartTimer)
  if (ttsState.value === 'paused') {
    restartOnResume = true
    return
  }
  // 先作废预合成, 免得等待期间读到旧设置的下一块
  listenPlayer.invalidate()
  settingsRestartTimer = setTimeout(() => {
    if (ttsState.value === 'playing') restartCurrentSentence()
  }, 400)
})

/** 语速显示: 1.0× / 1.25× / 0.75× (用乘号, 不用字母 x) */
/** 语速档位: 1.0× 标「正常」; 其余两档之间可以拖 (步长 0.05) */
const rateStops = computed(() => TTS_RATE_STOPS.map(v => ({ value: v, label: v === 1 ? t('tts.rateNormal') : rateText(v) })))

// ---- 定时关闭: 15 / 30 分钟、1 小时, 或听完本章 ----
// 到点前 3 秒开始淡出, 到点停在暂停 (不是停止, 进度和断点都在), Toast 可一键「再听 15 分钟」。
// 系统语音调不了音量: 读完这句再停。只在本次听书内有效, 不记住 (默认「不定时」)
type SleepMode = 0 | 15 | 30 | 60 | 'chapter'
const SLEEP_CHOICES: Array<{ mode: SleepMode; key: string }> = [
  { mode: 0, key: 'tts.sleepOff' },
  { mode: 15, key: 'tts.sleep15' },
  { mode: 30, key: 'tts.sleep30' },
  { mode: 60, key: 'tts.sleep60' },
  { mode: 'chapter', key: 'tts.sleepChapter' },
]
const SLEEP_FADE_SECONDS = 3
/** 系统语音等句末最多等这么久 (一句再长也该读完了), 到了直接停 */
const SLEEP_SENTENCE_WAIT_MS = 20000
const sleepMode = ref<SleepMode>(0)
const sleepAt = ref(0)
/** 正在淡出 (最后 3 秒) */
const sleepFading = ref(false)
let sleepTimer: ReturnType<typeof setTimeout> | undefined
let sleepChapter: string | undefined
/** 「听完本章」开始时朗读所在分节; 读进不是新章开头的续篇分节 (被拆开的长章) 时跟着更新 */
let sleepSection: number | undefined
/** 读完这一句就停 (系统语音的定时到点) */
let sleepAtSentenceEnd = false

function setSleep(mode: SleepMode) {
  clearTimeout(sleepTimer)
  sleepMode.value = mode
  sleepAt.value = 0
  sleepChapter = undefined
  sleepSection = undefined
  sleepAtSentenceEnd = false
  if (settings.ttsEngine === 'system' && isNativeSystemTts()) {
    sleepAt.value = typeof mode === 'number' && mode > 0 ? Date.now() + mode * 60000 : 0
    listenPlayer.setNativeSleep({ deadline: sleepAt.value, stopAtSection: mode === 'chapter' })
    return
  }
  if (typeof mode === 'number' && mode > 0) {
    sleepAt.value = Date.now() + mode * 60000
    sleepTimer = setTimeout(() => void sleepNow(), mode * 60000 - SLEEP_FADE_SECONDS * 1000)
  } else if (mode === 'chapter' && currentListenKey.value && ttsState.value !== 'stopped') {
    sleepChapter = currentTocHref.value ?? chapterLabel.value
    sleepSection = parseKey(currentListenKey.value).index
  }
  // 还没开始听: 从听到的第一句所在的章算起 (sleepStopsBefore 里补上)
}

/** 读者换了朗读位置 (开始 / 从这里听 / 跳句): 「听完本章」改为听完新位置所在的这一章 */
function reanchorSleep() {
  sleepSection = undefined
  sleepChapter = undefined
}

/** 点定时徽标: 取消定时 */
function cancelSleep() {
  if (!sleepMode.value && !sleepAt.value) return
  setSleep(0)
  toast(t('tts.sleepCancelled'))
}

/** 时长定时到点: 淡出后暂停; 系统语音则等这句读完 */
async function sleepNow() {
  setSleep(0)
  if (ttsState.value !== 'playing') return
  sleepFading.value = true
  const result = await listenPlayer.fadeOut(SLEEP_FADE_SECONDS)
  sleepFading.value = false
  if (result === 'done') sleepPause()
  else if (result === 'unsupported' && ttsState.value === 'playing') {
    sleepAtSentenceEnd = true
    sleepTimer = setTimeout(() => {
      if (sleepAtSentenceEnd && ttsState.value === 'playing') sleepPause()
      sleepAtSentenceEnd = false
    }, SLEEP_SENTENCE_WAIT_MS)
  }
}

/** 分节 → 是否是目录里某一章的开头 (算一次; 目录为空时每个分节都算新章) */
let chapterStartCache: Set<number> | null = null
function isChapterStart(index: number): boolean {
  if (!chapterStartCache) {
    const set = new Set<number>()
    const walk = (items: any[] | undefined) => {
      for (const item of items ?? []) {
        try {
          const r = item?.href ? view?.book?.resolveHref?.(item.href) : null
          if (typeof r?.index === 'number') set.add(r.index)
        } catch { /* 无法解析的目录项 */ }
        walk(item?.subitems)
      }
    }
    walk(view?.book?.toc)
    chapterStartCache = set
  }
  return !chapterStartCache.size || chapterStartCache.has(index)
}

/** 某句开始出声时: 是否该在它开口前停下 (听完本章 / 系统语音的句末) */
function sleepStopsBefore(key: string): boolean {
  if (ttsState.value !== 'playing') return false
  if (sleepAtSentenceEnd) return true
  if (sleepMode.value !== 'chapter') return false
  const { index } = parseKey(key)
  if (sleepSection == null) {
    sleepSection = index
    sleepChapter = currentTocHref.value ?? chapterLabel.value
    return false
  }
  if (index === sleepSection) return false
  if (isChapterStart(index)) return true
  sleepSection = index
  return false
}

/** 定时停下: 暂停 (不是停止), 下次继续从这一句开头读; 提示可以再听 15 分钟 */
function sleepPause() {
  setSleep(0)
  if (ttsState.value !== 'playing') return
  pauseTTS()
  restartOnResume = true
  toast(t('tts.sleepDone'), 'info', 8000, {
    label: t('tts.sleepMore'),
    run: () => {
      resumeTTS()
      setSleep(15)
    },
  })
}

// 同一分节里换了章 (一个文件里有好几章): 视图跟着朗读进入新章时停下, 继续时从新章这句开头读
watch([currentTocHref, chapterLabel], () => {
  if (sleepMode.value !== 'chapter' || ttsState.value !== 'playing' || listenDetached.value || sleepChapter === undefined) return
  if ((currentTocHref.value ?? chapterLabel.value) !== sleepChapter) sleepPause()
})

/** 定时徽标: 「23:40 停止」/「听完本章停止」 */
const sleepText = computed(() => {
  if (sleepMode.value === 'chapter') return t(settings.ttsEngine === 'system' && isNativeSystemTts() ? 'tts.sleepNativeSection' : 'tts.sleepAfterChapter')
  if (!sleepAt.value) return ''
  const d = new Date(sleepAt.value)
  return t('tts.sleepAtClock', { clock: `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}` })
})
/** 胶囊上的短写: 「23:40」/「本章完」 */
const sleepShort = computed(() => {
  if (sleepMode.value === 'chapter') return t(settings.ttsEngine === 'system' && isNativeSystemTts() ? 'tts.sleepNativeSection' : 'tts.sleepChapterShort')
  if (!sleepAt.value) return ''
  const d = new Date(sleepAt.value)
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
})

// ---- 系统媒体控制: 锁屏 / 耳机键 / 键盘媒体键 ----
function setupMediaSession() {
  const ms = (navigator as any).mediaSession
  if (!ms) return
  const on = (action: string, fn: () => void) => { try { ms.setActionHandler(action, fn) } catch { /* 不支持的动作 */ } }
  on('play', () => (ttsState.value === 'paused' ? resumeTTS() : void startTTS()))
  on('pause', pauseTTS)
  on('stop', stopTTS)
  on('previoustrack', () => void skipListen('paragraph', -1))
  on('nexttrack', () => void skipListen('paragraph', 1))
  on('seekbackward', () => void skipListen('sentence', -1))
  on('seekforward', () => void skipListen('sentence', 1))
  updateMediaSession()
}

function updateMediaSession() {
  const ms = (navigator as any).mediaSession
  if (!ms) return
  try {
    const MM = (window as any).MediaMetadata
    if (MM) ms.metadata = new MM({ title: chapterLabel.value || meta.value?.title || '', artist: meta.value?.author ?? '', album: meta.value?.title ?? '' })
    ms.playbackState = ttsState.value === 'playing' ? 'playing' : ttsState.value === 'paused' ? 'paused' : 'none'
  } catch { /* 忽略 */ }
}

function clearMediaSession() {
  const ms = (navigator as any).mediaSession
  if (!ms) return
  try {
    ms.playbackState = 'none'
    ms.metadata = null
    for (const a of ['play', 'pause', 'stop', 'previoustrack', 'nexttrack', 'seekbackward', 'seekforward']) ms.setActionHandler(a, null)
  } catch { /* 忽略 */ }
}

/** 跨章连续滚动: 主章 (阅读线所在的分节) 切换 */
function onRendererSectionChange(e: Event) {
  modes.onSectionChange((e as CustomEvent).detail)
}

/** 跨章连续滚动: 远处的分节被卸载 (文档随后销毁), 释放挂在上面的图层 */
function onRendererUnload(e: Event) {
  const detail = (e as CustomEvent).detail
  if (typeof detail?.index === 'number') pendingIndexDocs.delete(detail.index)
  modes.onSectionUnload(detail)
  dj.onSectionUnload(detail)
}

function onSectionLoad(e: CustomEvent) {
  // 打字机: 在新章节首次绘制前隐藏未打出的文字
  if (!readerSession.inspecting) {
    modes.onSectionLoad(e.detail)
    dj.onSectionLoad(e.detail)
  }
  const { doc, index } = e.detail
  if (typeof index === 'number' && index >= 0) {
    activeSpineIndex.value = index
    if (!indexedSpineSet.has(index) && doc) {
      pendingIndexDocs.set(index, { doc, chapter: chapterLabel.value || '' })
      schedulePendingSpineIndex(1500)
    }
  }
  for (const resolve of sectionLoadResolvers.splice(0)) resolve()
  // 竖排书不启用跨章连续滚动 (docs/continuous-scroll.md §9): 第一次见到竖排分节时撤掉 continuous
  if (!bookVertical) {
    try {
      if (doc.defaultView?.getComputedStyle(doc.body).writingMode?.startsWith('vertical')) {
        bookVertical = true
        bookTypographyContext.value = { ...bookTypographyContext.value, profile: 'original', protectedLayout: 'vertical' }
        if (view?.renderer?.hasAttribute?.('continuous')) setTimeout(applyPrefs, 0)
      }
    } catch { /* 忽略 */ }
  }
  prepareTypographyDocument(doc, bookTypographyContext.value, effectiveTypography.value.profile)
  applyTypographyDocumentMode(doc, effectiveReader.value.displayMode)
  if (effectiveReader.value.displayMode !== 'publisher' || selectedCustomFont()) injectCurrentFont(doc)
  const context = readerContext.capture()
  let pointerStartedAt = 0
  let selectionGesture = false
  const nativeSelection = () => !!doc.getSelection() && !doc.getSelection()!.isCollapsed
  const blocked = (target: EventTarget | null) => blocksReaderTurn({
    panel: anyOverlayOpen(), selection: nativeSelection() || !!selection.value,
    navigating: readerSession.navigating, interactive: isReaderInteractive(target), selectionGesture,
  })
  let selectionTimer: ReturnType<typeof setTimeout> | null = null
  const clearSelectionTimer = () => {
    if (selectionTimer !== null && typeof clearTimeout === 'function') {
      clearTimeout(selectionTimer)
      selectionTimer = null
    }
  }
  const updateSelection = () => {
    if (!readerContext.current(context)) return
    const sel = doc.getSelection()
    if (!sel || sel.isCollapsed) {
      selection.value = null
      return
    }
    const text = sel.toString().trim()
    if (!text) {
      selection.value = null
      return
    }
    try {
      const cfi = view.getCFI(index, sel.getRangeAt(0))
      selectionRange = sel.getRangeAt(0).cloneRange()
      if (selection.value && selection.value.cfi === cfi && selection.value.text === text) return
      selection.value = cfi ? { cfi, text } : null
      dj.onSelection(index, selectionRange)
    } catch {
      selection.value = null
    }
  }
  doc.addEventListener('contextmenu', (event: Event) => {
    // PW-04: the selection toolbar owns these actions without suppressing links or media.
    if (nativeSelection() && !isReaderInteractive(event.target)) event.preventDefault()
  })
  doc.addEventListener('selectionchange', (e: Event) => {
    if (nativeSelection()) {
      selectionGesture = true
      // foliate's selectionchange handler can navigate at the page edge.
      e.stopImmediatePropagation()
      clearSelectionTimer()
      if (typeof setTimeout === 'function') {
        selectionTimer = setTimeout(() => {
          selectionTimer = null
          updateSelection()
        }, 40)
      } else {
        updateSelection()
      }
    } else {
      clearSelectionTimer()
      updateSelection()
    }
  }, true)
  doc.addEventListener('mouseup', () => {
    clearSelectionTimer()
    updateSelection()
    if (selectionGesture || nativeSelection() || Date.now() - pointerStartedAt > 350) suppressClickUntil = Date.now() + 700
  }, true)
  doc.addEventListener('mousedown', () => {
    pointerStartedAt = Date.now()
    selectionGesture = nativeSelection()
    overlayDismissed = anyOverlayOpen()
    if (overlayDismissed) closeOverlays()
  }, true)
  doc.addEventListener('click', (e: MouseEvent) => {
    if (overlayDismissed || anyOverlayOpen()) {
      overlayDismissed = false
      closeOverlays()
      e.preventDefault()
      e.stopImmediatePropagation()
    }
  }, true)
  doc.addEventListener('click', (e: MouseEvent) => {
    if (typeof handleEpubFootnoteEvent === 'function' && handleEpubFootnoteEvent(e, doc)) return
    // 触屏轻点已在 touchend 处理过, 吞掉其后的合成 click
    if (Date.now() < suppressClickUntil) return
    onContentClick(e.clientX, doc, e.target as Element, e.clientY)
  })

  // 触屏轻点: 触摸设备上合成 click 与 foliate 的 touch 吸附赛跑, 时有丢失/弹回
  // (Windows 触屏的"点击翻不动/翻了又弹回")。轻点在 touchend 直接判定并翻页,
  // 与滑动走同一条触摸管线; 之后的合成 click 一律吞掉。
  let touchStart: TouchTrack | null = null
  doc.addEventListener('touchstart', (e: TouchEvent) => {
    // 自动滚动中手指按住正文: 先停住, 让人能自己拖着看 (松手后接着滚)
    if (autoReading.value) holdAutoScroll(60_000)
    selectionGesture = nativeSelection()
    if (blocked(e.target)) {
      touchStart = null
      e.stopImmediatePropagation()
      return
    }
    touchStart = beginTouch(e)
    pointerTs = Date.now()
  }, { passive: true, capture: true })
  doc.addEventListener('touchmove', (e: TouchEvent) => {
    const st = touchStart
    const t0 = e.changedTouches[0]
    if (blocked(e.target)) { e.stopImmediatePropagation(); return }
    if (!st || !t0) return
    const { dx, dy } = trackTouch(st, t0)
    crossSectionBySwipe(st, dx, dy, doc)
  }, { passive: true, capture: true })
  // 捕获阶段先于 foliate 的 touchend 监听: 轻点时阻断其"吸附回当前页"动画,
  // 否则吸附动画与我们的翻页动画并发抢写滚动位置, 随机弹回 (Windows 触屏的病根)
  doc.addEventListener('touchend', (e: TouchEvent) => {
    if (autoReading.value) {
      autoHoldUntil = Date.now() + 1200
      autoPos = -1
    }
    const t0 = e.changedTouches[0]
    const st = touchStart
    touchStart = null
    clearSelectionTimer()
    updateSelection()
    if (blocked(e.target) || (st && Date.now() - st.t > 350 && st.moved <= 10)) {
      suppressClickUntil = Date.now() + 700
      // Preserve the native default (selection/links), but do not let foliate snap/turn.
      e.stopImmediatePropagation()
      return
    }
    if (!st || !t0) return
    const { dx, dy } = trackTouch(st, t0)
    // 翻页模式下明显的上下滑动也翻页 (上滑下一页 / 下滑上一页), 单手竖向阅读更顺手;
    // 正在选字 (长按后拖动) 不算。foliate 对竖向滑动本无动作, 但其 touchend 会做
    // 吸附动画, 与翻页动画抢滚动位置, 先拦掉
    if (effectiveFlow.value === 'paginated' && Math.abs(dy) >= 60 && Math.abs(dy) >= Math.abs(dx) * 1.5) {
      const sel = doc.getSelection()
      if (sel && !sel.isCollapsed) return
      e.stopImmediatePropagation()
      suppressClickUntil = Date.now() + 700
      turnPage(dy < 0 ? 'right' : 'left')
      return
    }
    if (effectiveFlow.value === 'paginated' && Math.abs(dx) >= 60 && Math.abs(dx) >= Math.abs(dy) * 1.5) {
      const sel = doc.getSelection()
      if (sel && !sel.isCollapsed) return
      e.stopImmediatePropagation()
      suppressClickUntil = Date.now() + 700
      turnPage(dx < 0 ? 'right' : 'left')
      return
    }
    if (st.crossed) return
    // 滚动模式也能「翻页」: 明显的左右横滑按一屏滚动 (左滑下一屏 / 右滑上一屏)
    if (effectiveFlow.value === 'scrolled' && Math.abs(dx) >= 60 && Math.abs(dx) >= Math.abs(dy) * 1.5) {
      const sel = doc.getSelection()
      if (sel && !sel.isCollapsed) return
      suppressClickUntil = Date.now() + 700
      turnPage(dx < 0 ? 'right' : 'left')
      return
    }
    // 有位移是滑动 (途中移动过也算, 哪怕松手时回到原处), 长按是选字, 都交给原有流程
    if (st.moved > 10) return
    if (Date.now() - st.t > 350) return
    e.stopImmediatePropagation()
    onContentClick(t0.clientX, doc, e.target as Element, t0.clientY)
    // 吞掉这次轻点随后的合成 click (必须在处理之后设置)
    suppressClickUntil = Date.now() + 700
  }, { passive: true, capture: true })

  // 自动滚动中拨滚轮 / 触控板: 暂缓一会儿再接着滚, 不和用户抢
  doc.addEventListener('wheel', () => { if (autoReading.value) holdAutoScroll(1500) }, { passive: true })
  // 听书时读者自己滑动正文: 暂不跟随朗读句 (见 noteReaderSteer)
  doc.addEventListener('wheel', noteReaderSteer, { passive: true })
  doc.addEventListener('touchmove', noteReaderSteer, { passive: true })
  doc.addEventListener('keydown', (e: KeyboardEvent) => {
    if (e.key === 'Escape') { handleKeydown(e); return }
    if (blocked(e.target)) {
      if (!isReaderInteractive(e.target) && /^(ArrowLeft|ArrowRight|PageUp|PageDown| )$/.test(e.key)) e.preventDefault()
      return
    }
    if (/^(ArrowUp|ArrowDown|PageUp|PageDown|Home|End| )$/.test(e.key)) noteReaderSteer()
    handleKeydown(e)
  })

  // 指针/触摸引发的 focusin 会让 foliate 回滚到旧锚点 (表现为翻页弹回), 拦掉;
  // 键盘 Tab 导航的 focusin 不受影响
  doc.addEventListener('pointerdown', () => { pointerTs = Date.now() }, true)
  doc.addEventListener('focusin', (e: FocusEvent) => {
    if (Date.now() - pointerTs < 1000) e.stopImmediatePropagation()
  }, true)
}

let pointerTs = 0
let suppressClickUntil = 0

// ---- 触摸手势 ----
// 位移一律按屏幕坐标算。iframe 里的 clientX/Y 以正文文档为参照: 正文跟着手指滚动
// (滚动模式上下、分页模式左右) 时两者同步移动, clientY 几乎不变, 一次快速上滑会被
// 当成轻点, 落在左 / 右三分之一就整屏往回 / 往前翻, 与惯性滚动抢位置 (Surface 竖屏
// "滑着滑着往回跳")。screenX/Y 不受正文滚动影响。
interface TouchTrack {
  sx: number
  sy: number
  t: number
  /** 起手时已停在本节顶 / 底 (滚动模式) */
  atTop: boolean
  atBottom: boolean
  /** 途中离起点的最大距离 */
  moved: number
  crossed?: boolean
}

function beginTouch(e: TouchEvent): TouchTrack | null {
  const t0 = e.changedTouches[0]
  if (!t0) return null
  // 滚动模式下记下起手时是否已停在本节顶 / 底: 只有停稳后再滑才跨章, 避免惯性一滑到底就跳走
  const r = view?.renderer
  const scrolled = effectiveFlow.value === 'scrolled' && r
  return {
    sx: t0.screenX,
    sy: t0.screenY,
    t: Date.now(),
    atTop: !!scrolled && r.start <= 1,
    atBottom: !!scrolled && r.viewSize - r.end <= 2,
    moved: 0,
  }
}

function trackTouch(st: TouchTrack, t0: Touch): { dx: number; dy: number } {
  const dx = t0.screenX - st.sx
  const dy = t0.screenY - st.sy
  st.moved = Math.max(st.moved, Math.abs(dx), Math.abs(dy))
  return { dx, dy }
}

// 滚动模式: foliate 只在一节内滚动, 滑到头就停住。停在节尾继续上滑 (手指不用抬起)
// 即进入下一节, 停在节首继续下滑回到上一节末尾; renderer.next / prev 在边界处切换分节
function crossSectionBySwipe(st: TouchTrack, dx: number, dy: number, doc: Document | null) {
  // 跨章连续滚动时章与章首尾相接, 原生滚动就能滑过去
  if (blocksReaderTurn({ panel: anyOverlayOpen(), selection: !!selection.value || !!doc?.getSelection()?.toString(), navigating: readerSession.navigating })) return
  if (st.crossed || effectiveFlow.value !== 'scrolled' || isContinuous()) return
  if (Math.abs(dy) < 48 || Math.abs(dy) < Math.abs(dx) * 1.5) return
  const sel = doc?.getSelection()
  if (sel && !sel.isCollapsed) return
  if (dy < 0 && st.atBottom) {
    st.crossed = true
    interruptTTSForReposition()
    view?.renderer?.next()
  } else if (dy > 0 && st.atTop) {
    st.crossed = true
    interruptTTSForReposition()
    view?.renderer?.prev()
  }
}

// 短章节 (只有标题的分部页等) 撑不满一屏, 下方空白在 iframe 之外, 触摸落在 foliate-view 上;
// 这里同样要能滑进下一节, 否则手指按在空白处怎么滑都过不去
let marginTouch: TouchTrack | null = null
function onMarginTouchStart(e: TouchEvent) {
  marginTouch = e.target === view ? beginTouch(e) : null
}
function onMarginTouchMove(e: TouchEvent) {
  const t0 = e.changedTouches[0]
  if (!marginTouch || !t0) return
  const { dx, dy } = trackTouch(marginTouch, t0)
  crossSectionBySwipe(marginTouch, dx, dy, null)
}

// 点正文左/右侧翻页
let overlayDismissed = false

function sanitizeTableHtml(table: HTMLTableElement): string {
  const clone = table.cloneNode(true) as HTMLTableElement
  const allowedTags = new Set(['TABLE', 'THEAD', 'TBODY', 'TFOOT', 'TR', 'TH', 'TD', 'CAPTION', 'COLGROUP', 'COL'])
  const allowedAttrs = new Set(['colspan', 'rowspan', 'scope'])
  const walk = (node: Element) => {
    for (const child of Array.from(node.children)) {
      if (!allowedTags.has(child.tagName.toUpperCase())) {
        child.replaceWith(document.createTextNode(child.textContent ?? ''))
        continue
      }
      for (const attr of Array.from(child.attributes)) {
        if (!allowedAttrs.has(attr.name.toLowerCase())) child.removeAttribute(attr.name)
      }
      walk(child)
    }
  }
  for (const attr of Array.from(clone.attributes)) clone.removeAttribute(attr.name)
  walk(clone)
  return clone.outerHTML
}

function handleEpubFootnoteEvent(e: MouseEvent, doc: Document): boolean {
  const target = e.target as Element | null
  const link = target?.closest?.('a[href]') as HTMLAnchorElement | null
  if (!link) return false
  const sel = doc.getSelection?.()
  if (sel && !sel.isCollapsed && sel.toString().trim()) return false
  const rawHref = (link.getAttribute('href') || '').trim()
  const hashIdx = rawHref.indexOf('#')
  if (hashIdx < 0) return false
  const frag = rawHref.slice(hashIdx + 1)
  const isNoteref = link.matches('[epub\\:type~="noteref"], [role="doc-noteref"], .footnote-ref, .noteref, sup a, a.footnote')
    || /^(?:fn|note|footnote|endnote|ftn|ref)/i.test(frag)
  if (!isNoteref) return false
  const base = rawHref.slice(0, hashIdx)
  if (base && (!doc.location?.href || !doc.location.href.endsWith(base))) {
    e.preventDefault()
    e.stopImmediatePropagation()
    epubFootnote.value = null
    void epubFootnotes.resolveFootnote(view, rawHref, link.textContent ?? '').then(resolved => {
      if (!resolved) {
        recordJumpOrigin()
        void view?.goTo(rawHref).catch(() => toast(t('reader.cantGoto'), 'error'))
      }
    })
    return true
  }
  let decoded = frag
  try { decoded = decodeURIComponent(frag) } catch { /* keep raw */ }
  const noteEl = decoded ? doc.getElementById(decoded) : null
  if (!noteEl) {
    e.preventDefault()
    e.stopImmediatePropagation()
    epubFootnote.value = null
    void epubFootnotes.resolveFootnote(view, rawHref, link.textContent ?? '').then(resolved => {
      if (!resolved) {
        recordJumpOrigin()
        void view?.goTo(rawHref).catch(() => toast(t('reader.cantGoto'), 'error'))
      }
    })
    return true
  }
  const text = (noteEl.textContent ?? '').replace(/\s+/g, ' ').trim()
  if (!text || text.length > 1500) {
    recordJumpOrigin()
    return false
  }
  e.preventDefault()
  e.stopImmediatePropagation()
  epubFootnotes.closeFootnote()
  epubFootnote.value = { text, href: rawHref }
  return true
}

function jumpToFootnoteSource() {
  const fn = activeFootnotePopover.value
  epubFootnote.value = null
  epubFootnotes.closeFootnote()
  if (!fn?.href) return
  recordJumpOrigin()
  interruptTTSForReposition()
  view?.goTo(fn.href).catch(() => toast(t('reader.cantGoto'), 'error'))
}

function handleEpubRichMediaTap(target: Element | null | undefined): boolean {
  if (view?.isFixedLayout || fixedLayout.value) return false
  if (!target || target.closest?.('a[href]')) return false
  const img = target.closest?.('img') as HTMLImageElement | null
  if (img && (img.naturalWidth >= 100 || img.getBoundingClientRect().width >= 80)) {
    const src = img.currentSrc || img.src
    if (src) {
      epubMediaModal.value = { kind: 'image', src, alt: img.alt || '', zoom: 1 }
      return true
    }
  }
  const table = target.closest?.('table') as HTMLTableElement | null
  if (table && (table.rows.length >= 2 || (table.textContent?.trim().length ?? 0) > 20)) {
    epubMediaModal.value = { kind: 'table', html: sanitizeTableHtml(table), zoom: 1 }
    return true
  }
  return false
}

function resolveTapAction(x: number, y: number, width: number, height: number): 'prev' | 'next' | 'bars' {
  const layout = settings.readingMode.eink.tapZoneLayout
    ?? (settings.readingMode.eink.oneHandedTapZones ? 'right' : 'standard')
  if (layout === 'left' || layout === 'right') {
    const inCenter = x >= width * 0.35 && x <= width * 0.65 && y >= height * 0.35 && y <= height * 0.65
    if (inCenter) return 'bars'
    if (y < height / 3) return 'prev'
    if (layout === 'right' && x < width * 0.25) return 'prev'
    if (layout === 'left' && x > width * 0.75) return 'prev'
    return 'next'
  }
  if (x < width * 0.30) return 'prev'
  if (x > width * 0.70) return 'next'
  return 'bars'
}

function onContentClick(clientX: number, doc: Document, target?: Element | null, clientY = 0) {
  if (overlayDismissed) {
    overlayDismissed = false
    return
  }
  // 开书未就绪时点击会被 view.init 的落点覆盖, 表现为翻过去又弹回
  if (loading.value) return
  // 正在选字或点了链接时不翻页 (滚动模式下左右区同样生效: 按一屏平滑滚动)
  if (selection.value) return
  const sel = doc.getSelection()
  if (sel && !sel.isCollapsed) return
  if (blocksReaderTurn({ panel: anyOverlayOpen(), selection: !!selection.value, navigating: readerSession.navigating, interactive: isReaderInteractive(target) })) return
  // iframe 内坐标换算到窗口坐标 (分页模式下 iframe 比可视区宽且随翻页平移)
  const frameRect = doc.defaultView?.frameElement?.getBoundingClientRect()
  const contentRect = container.value?.getBoundingClientRect()
  const action = frameRect && contentRect
    ? resolveTapAction(
        frameRect.left + clientX - contentRect.left,
        frameRect.top + clientY - contentRect.top,
        contentRect.width,
        contentRect.height,
      )
    : 'bars'
  if (action === 'bars' && handleEpubRichMediaTap(target)) return
  if (!frameRect || !contentRect) return
  // 伴读: 点到概念 / 注释时弹出解释卡, 不翻页
  if (dj.onContentTap(doc, clientX, clientY)) return
  // 打字机运行时轻点切换暂停或菜单, 不翻页
  const tap = modes.onContentTap()
  if (tap) {
    if (tap === 'paused') showBars()
    else hideBars()
    return
  }
  // 自动翻页 / 滚动中: 轻点暂停并呼出工具栏, 再点继续 (滚动时整屏都可点; 翻页时左右两侧仍可手动翻)
  const middle = action === 'bars'
  if (autoReading.value && (middle || effectiveFlow.value === 'scrolled')) {
    if (autoPaused.value) {
      resumeAutoRead()
      hideBars()
    } else {
      pauseAutoRead()
      showBars()
    }
    return
  }
  if (action === 'prev') turnPage('left')
  else if (action === 'next') turnPage('right')
  // 中间区域: 呼出 / 隐藏工具栏 (沉浸式)
  else if (barsVisible.value) hideBars()
  else showBars()
}

/**
 * 页眉页脚 (章节名 / 进度那条带) 在正文 iframe 之外, 点这里的事件落在 foliate-view 上,
 * 原本什么也不发生; 手机上拇指常点到页面最下沿, 按同样的点按分区处理
 */
function onMarginClick(e: MouseEvent) {
  if (e.target !== view || loading.value) return
  if (anyOverlayOpen()) { closeOverlays(); return }
  if (selection.value || readerSession.navigating || Date.now() < suppressClickUntil) return
  const rect = container.value?.getBoundingClientRect()
  if (!rect) return
  const action = resolveTapAction(e.clientX - rect.left, e.clientY - rect.top, rect.width, rect.height)
  if (action === 'prev') turnPage('left')
  else if (action === 'next') turnPage('right')
  else if (barsVisible.value) hideBars()
  else showBars()
}

function clearSelection() {
  selection.value = null
  selectionRange = null
  for (const { doc } of view?.renderer?.getContents?.() ?? []) doc.getSelection()?.removeAllRanges()
}

const annotationRanges = new WeakMap<Document, Map<string, Range>>()

function setAnnotationBackground(doc: Document, key: string, range?: Range) {
  const win = doc.defaultView as (Window & typeof globalThis) | null
  if (!win?.Highlight || !win.CSS?.highlights) return
  const ranges = annotationRanges.get(doc) ?? new Map<string, Range>()
  if (range) ranges.set(key, range)
  else ranges.delete(key)
  annotationRanges.set(doc, ranges)
  if (ranges.size) win.CSS.highlights.set('lr-annotation', new win.Highlight(...ranges.values()))
  else win.CSS.highlights.delete('lr-annotation')
}

function drawEinkAnnotation(rects: Array<{ left: number; right: number; top: number; bottom: number }>, color: string, doc: Document) {
  const ns = 'http://www.w3.org/2000/svg'
  const group = document.createElementNS(ns, 'g')
  group.setAttribute('fill', 'none')
  group.setAttribute('stroke', themeColors.value.fg)
  group.setAttribute('stroke-width', '2')
  const style = annotationLineStyle(color)
  if (style === 'dashed') group.setAttribute('stroke-dasharray', '6 3')
  if (style === 'dotted') {
    group.setAttribute('stroke-dasharray', '1 4')
    group.setAttribute('stroke-linecap', 'round')
  }
  const vertical = doc.defaultView?.getComputedStyle(doc.documentElement).writingMode.startsWith('vertical')
  for (const rect of rects) for (const gap of style === 'double' ? [2, 6] : [2]) {
    const line = document.createElementNS(ns, 'line')
    const coordinates = vertical
      ? { x1: rect.right + gap, x2: rect.right + gap, y1: rect.top, y2: rect.bottom }
      : { x1: rect.left, x2: rect.right, y1: rect.bottom + gap, y2: rect.bottom + gap }
    for (const [name, value] of Object.entries(coordinates)) line.setAttribute(name, String(value))
    group.append(line)
  }
  return group
}

function drawStoredAnnotations() {
  const contents = view?.renderer?.getContents?.() ?? []
  const loadedIndices = new Set<number>(contents.map((c: { index?: number }) => c.index).filter((i: unknown): i is number => typeof i === 'number'))
  for (const { doc } of contents) {
    doc.defaultView?.CSS?.highlights?.delete('lr-annotation')
    annotationRanges.delete(doc)
  }
  const sections = view?.book?.sections as Array<{ id?: string }> | undefined
  for (const a of highlights.value) {
    if (loadedIndices.size && sections?.length) {
      const m = /^epubcfi\(\/6\/(\d+)/.exec(a.cfi)
      if (m) {
        const step = Number(m[1])
        const idx = Math.floor(step / 2) - 1
        if (Number.isInteger(idx) && idx >= 0 && idx < sections.length && !loadedIndices.has(idx)) continue
      }
    }
    try {
      view.addAnnotation({ value: a.cfi, color: a.color })
    } catch { /* 不属于当前分节的标注忽略 */ }
  }
}

async function copySelectedText() {
  const selected = selection.value
  if (!selected) return
  try {
    await navigator.clipboard.writeText(selected.text)
    toast(t('reader.selectionCopied'), 'success')
  } catch { toast(t('common.copyFailed'), 'error') }
}
const hasNativeDictionary = typeof window !== 'undefined' && typeof (window as Window & { LightReadInsets?: { lookupSystemDictionary?: (word: string) => boolean } }).LightReadInsets?.lookupSystemDictionary === 'function'
function lookupSelectedDictionary() {
  const selected = selection.value
  if (!selected) return
  const ok = (window as Window & { LightReadInsets?: { lookupSystemDictionary?: (word: string) => boolean } }).LightReadInsets?.lookupSystemDictionary?.(selected.text)
  if (!ok) toast(settings.language === 'en' ? 'No system dictionary app found' : '未检测到系统词典应用', 'info')
}
function selectSectionText() {
  const doc = selectionRange?.startContainer.ownerDocument
  if (doc?.body) doc.getSelection()?.selectAllChildren(doc.body)
}

const highlightBarRef = ref<HTMLElement | null>(null)
const highlightBarHeight = ref(56)
const highlightBarWidth = ref(280)
const highlightMoreOpen = ref(false)
watch(selection, async val => {
  highlightMoreOpen.value = false
  if (!val) return
  await nextTick()
  const el = highlightBarRef.value
  if (el) {
    highlightBarHeight.value = Math.max(48, el.offsetHeight)
    highlightBarWidth.value = Math.max(120, el.offsetWidth)
  }
})
watch(highlightMoreOpen, async () => {
  if (!selection.value) return
  await nextTick()
  const el = highlightBarRef.value
  if (el) {
    highlightBarHeight.value = Math.max(48, el.offsetHeight)
    highlightBarWidth.value = Math.max(120, el.offsetWidth)
  }
})

/** 划词浮条就近吸附在当前选区上方/下方，单手握持触手可及 */
const highlightBarStyle = computed(() => {
  if (!selection.value || !selectionRange) return {}
  try {
    const rangeRect = selectionRange.getBoundingClientRect()
    if (rangeRect.width === 0 && rangeRect.height === 0) return {}
    const doc = selectionRange.startContainer?.ownerDocument
    const iframe = doc?.defaultView?.frameElement as HTMLIFrameElement | null
    const iframeRect = iframe?.getBoundingClientRect() ?? { left: 0, top: 0 }
    const x = iframeRect.left + rangeRect.left + rangeRect.width / 2
    const barHeight = highlightBarHeight.value || 56
    const safeTop = parseInt(getComputedStyle(document.documentElement).getPropertyValue('--safe-top') || '0', 10) || 0
    const minTop = 56 + safeTop
    const topAbove = iframeRect.top + rangeRect.top - barHeight - 10
    const topBelow = iframeRect.top + rangeRect.bottom + 10
    const rawTop = topAbove >= minTop ? topAbove : topBelow
    const top = Math.min(Math.max(minTop, rawTop), Math.max(minTop, window.innerHeight - barHeight - 16))
    const halfWidth = Math.min(window.innerWidth / 2 - 12, Math.max(20, (highlightBarWidth.value || 240) / 2 + 12))
    const clampedX = Math.max(halfWidth, Math.min(window.innerWidth - halfWidth, x))
    const resolvedTop = Math.max(minTop, top)
    if (window.innerWidth <= 600) {
      return { top: `${resolvedTop}px` }
    }
    return {
      left: `${clampedX}px`,
      top: `${resolvedTop}px`,
      transform: 'translateX(-50%)',
    }
  } catch {
    return {}
  }
})

let highlightSaving = false

async function addHighlight(color: string, withNote = false) {
  // 在第一个 await 前拍快照: 存储打开期间改选区不能改变待保存的划线。
  const selected = selection.value
  if (!selected || highlightSaving) return
  const rec: Omit<AnnotationRec, 'id'> = {
    bookId,
    kind: 'highlight',
    cfi: selected.cfi,
    text: selected.text.slice(0, 300),
    color,
    createdAt: Date.now(),
  }
  // PW-02: opening the editor must not commit a highlight before the user saves.
  if (withNote) {
    let draftContextId: string
    try {
      const previous = listDrafts(bookId).filter(draft => draft.contextId.startsWith('sel:') && draft.sourceLoc === rec.cfi && draft.quote === rec.text)
        .sort((a, b) => b.updatedAt - a.updatedAt)[0]
      draftContextId = previous?.contextId ?? `sel:${crypto.randomUUID()}`
    } catch {
      localDraftError.value = t('reader.ideaDraftUnavailable')
      toast(localDraftError.value, 'error')
      return
    }
    noteDraft.value = ''
    activeAnnotation.value = { ...rec, draftContextId }
    if (selection.value?.cfi === selected.cfi) {
      if (typeof clearSelection === 'function') clearSelection()
      else {
        selection.value = null
        for (const { doc } of view?.renderer?.getContents?.() ?? []) doc?.getSelection?.()?.removeAllRanges()
      }
    }
    return
  }
  highlightSaving = true
  try {
    const storage = await getStorage()
    const id = await storage.addAnnotation(rec)
    const saved = { ...rec, id }
    annotations.value.push(saved)
    try {
      view.addAnnotation({ value: rec.cfi, color })
    } catch { /* 绘制失败不影响保存 */ }
    // 仅在选区仍是同一条时清理; 用户已选别的文字则保留新选区。
    if (selection.value?.cfi === selected.cfi) {
      if (typeof clearSelection === 'function') clearSelection()
      else {
        selection.value = null
        for (const { doc } of view?.renderer?.getContents?.() ?? []) doc?.getSelection?.()?.removeAllRanges()
      }
    }
    toast(t('reader.highlighted'), 'success')
  } catch (error) {
    toast(`${t('reader.highlightSaveFailed')} ${error instanceof Error ? error.message : ''}`.trim(), 'error')
  } finally {
    highlightSaving = false
  }
}

const noteSaving = ref(false)
let noteDraftSaver: DebouncedDraftSaver | null = null
const localDraftError = ref('')
const noteWriteUnconfirmed = ref(false)
const annotationRecoveryNotice = ref('')
watch(activeAnnotation, active => {
  noteDraftSaver?.cancel()
  noteDraftSaver = null
  localDraftError.value = ''
  noteWriteUnconfirmed.value = false
  annotationRecoveryNotice.value = ''
  if (!active) return
  const context = { bookId, contextId: active.draftContextId ?? (active.id ? `anno:${active.id}` : `sel:${active.cfi}`), quote: active.text, sourceLoc: active.cfi }
  const restored = loadNoteDraft(context)
  if (restored.success) {
    noteDraft.value = restored.draft.text
    if (active.draftContextId) {
      const token = readerContext.capture()
      void annotationIdForDraft(context).then(id => {
        if (!readerContext.current(token) || activeAnnotation.value !== active) return
        const committed = annotations.value.find(item => item.id === id)
        if (committed && committed.cfi === active.cfi && committed.text === active.text) {
          active.id = committed.id
          active.note = committed.note
          active.color = committed.color
          annotationRecoveryNotice.value = t('reader.selectionDraftAlreadySaved')
        }
      }).catch(() => {
        if (readerContext.current(token) && activeAnnotation.value === active) localDraftError.value = t('reader.draftRestoreFailed')
      })
    }
  } else {
    noteDraft.value = active.note ?? ''
    if (restored.error !== 'not_found') localDraftError.value = restored.message
  }
  noteDraftSaver = createDebouncedDraftSaver(context, { delayMs: 300, onSaved: result => {
    localDraftError.value = result.success ? '' : result.message
  } })
}, { flush: 'sync' })

async function restoreSelectionDraft(contextId: string) {
  if (!contextId.startsWith('sel:')) return
  const token = readerContext.capture()
  const previous = activeAnnotation.value
  const previousText = noteDraft.value
  const restored = loadNoteDraft({ bookId, contextId })
  if (!restored.success) {
    toast(t('reader.draftRestoreFailed'), 'error')
    return
  }
  try {
    const draft = restored.draft
    if (!draft.sourceLoc) throw new Error('Draft source unavailable')
    const id = await annotationIdForDraft(draft)
    const committed = annotations.value.find(item => item.id === id)
    if (committed && (committed.cfi !== draft.sourceLoc || committed.text !== (draft.quote ?? ''))) throw new Error('Draft identity conflict')
    await navigateReader(draft.sourceLoc)
    if (!readerContext.current(token) || activeAnnotation.value !== previous || noteDraft.value !== previousText || !preserveReaderNote()) return
    closeOverlays()
    activeAnnotation.value = {
      ...(committed ?? { bookId, kind: 'highlight', cfi: draft.sourceLoc, text: draft.quote ?? '', color: 'yellow', createdAt: Date.now() }),
      draftContextId: contextId,
    }
    noteDraft.value = draft.text
  } catch {
    if (readerContext.current(token)) toast(t('reader.draftRestoreFailed'), 'error')
  }
}

function captureNoteDraft() { noteDraftSaver?.save(noteDraft.value) }
function preserveReaderNote(): boolean {
  if (noteSaving.value) return false
  const result = noteDraftSaver?.flush()
  if (result && !result.success) { localDraftError.value = result.message; return false }
  return true
}
function closeAnnotation(): boolean {
  if (!preserveReaderNote()) return false
  activeAnnotation.value = null
  return true
}
function discardAnnotationDraft() {
  const active = activeAnnotation.value
  if (!active || active.id || noteSaving.value) return
  const result = removeNoteDraft({ bookId, contextId: active.draftContextId ?? `sel:${active.cfi}` })
  if (!result.success) { localDraftError.value = result.message ?? ''; return }
  noteDraftSaver?.cancel()
  activeAnnotation.value = null
}
function protectReaderUnload(event: BeforeUnloadEvent) {
  if (typographyApplying.value || !preserveReaderNote()) { event.preventDefault(); event.returnValue = '' }
}
let sleepCoverBookReady = false
let lastSleepCoverKey = ''
function syncSleepCoverIfEnabled(): void {
  if (!settings.readingMode.eink.sleepCover || !sleepCoverBookReady || !meta.value) return
  const rawProgress = fraction.value > 0 ? fraction.value : (meta.value.progress ?? 0)
  const pct = Math.max(0, Math.min(100, Math.round(rawProgress * 100)))
  const title = meta.value.title ?? ''
  const author = meta.value.author ?? ''
  const key = `${bookId}:${pct}:${title}:${author}`
  if (key === lastSleepCoverKey) return
  lastSleepCoverKey = key
  try {
    const bridge = (window as Window & { LightReadInsets?: { updateSleepCover?: (t: string, a: string, p: number, c: string) => string } }).LightReadInsets
    bridge?.updateSleepCover?.(title, author, pct, `covers/${bookId}.jpg`)
  } catch { /* 休眠封面生成失败不阻塞阅读 */ }
}

// 移动 WebView 切后台后可能被回收, beforeunload 不保证执行: 隐藏时显式冲账进度与草稿。
function onVisibilityCheckpoint() {
  if (document.visibilityState !== 'hidden') return
  void readerSession.flush().catch(() => { /* 仍有下次退出重试机会 */ })
  noteDraftSaver?.flush()
  syncSleepCoverIfEnabled()
}
window.addEventListener('beforeunload', protectReaderUnload)
onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', protectReaderUnload)
  document.removeEventListener('visibilitychange', onVisibilityCheckpoint)
  noteDraftSaver?.flush()
  noteDraftSaver?.cancel()
})

async function inspectSavedNotes() {
  if (!preserveReaderNote()) return
  try { await router.push({ path: '/notes', query: { bookId } }) }
  catch { toast(t('reader.sourceUnavailable'), 'error') }
}

async function saveNote() {
  const active = activeAnnotation.value
  if (!active || noteSaving.value) return
  const draft = noteDraft.value
  const token = readerContext.capture()
  noteSaving.value = true
  let writeStarted = false
  try {
    const storage = await getStorage()
    const note = draft.trim() || undefined
    const contextId = active.draftContextId ?? (active.id ? `anno:${active.id}` : `sel:${active.cfi}`)
    const context = { bookId, contextId, quote: active.text, sourceLoc: active.cfi }
    const isNew = !active.id
    const id = active.id ?? await annotationIdForDraft(context)
    const known = annotations.value.find(item => item.id === id)
    if (isNew && known && (known.bookId !== bookId || known.cfi !== active.cfi || known.text !== active.text)) throw new Error('Draft identity conflict')
    if (isNew) {
      const prepared = saveNoteDraft(context, draft)
      if (!prepared.success) { localDraftError.value = prepared.message; return }
    }
    const { draftContextId: _draftContextId, ...record } = active
    const saved: AnnotationRec = { ...record, id, createdAt: known?.createdAt ?? record.createdAt, color: known?.color ?? record.color, note }
    // PW-02: a lost write receipt or failed cleanup must reuse the same identity after restart.
    writeStarted = true
    if (isNew && !known) {
      if (await storage.addAnnotation(saved) !== id) throw new Error('Annotation receipt mismatch')
    } else await storage.updateAnnotation(id, { note: note ?? '' })
    if (!readerContext.current(token)) return
    if (activeAnnotation.value === active) noteWriteUnconfirmed.value = false
    const item = annotations.value.find(a => a.id === id)
    if (item) item.note = note
    else if (isNew) {
      annotations.value.push(saved)
      try { view.addAnnotation({ value: saved.cfi, color: saved.color }) }
      catch { /* PW-02: rendering failure does not roll back an acknowledged note write. */ }
    }
    active.id = id
    active.note = note
    if (activeAnnotation.value !== active) return
    if (noteDraft.value !== draft) {
      captureNoteDraft()
      const preserved = noteDraftSaver?.flush()
      if (preserved && !preserved.success) localDraftError.value = preserved.message
      toast(t('reader.noteSavedNewerDraft'), 'success')
      return
    }
    noteDraftSaver?.cancel()
    const cleanup = removeNoteDraft(context)
    if (!cleanup.success) {
      localDraftError.value = t('reader.noteSavedDraftCleanupFailed')
      toast(localDraftError.value, 'error')
      return
    }
    activeAnnotation.value = null
    toast(t('reader.noteSaved'), 'success')
  } catch {
    if (readerContext.current(token)) {
      if (activeAnnotation.value === active) noteWriteUnconfirmed.value = writeStarted
      toast(t(writeStarted ? 'reader.noteSaveUnconfirmed' : 'reader.noteSaveFailed'), 'error')
    }
  } finally { noteSaving.value = false }
}

async function toggleBookmark() {
  if (!currentCfi.value) return
  const existing = bookmarks.value.find(b => isBookmarkAtCurrentPage(b.cfi))
  const storage = await getStorage()
  if (existing) {
    await storage.deleteAnnotation(existing.id)
    annotations.value = annotations.value.filter(a => a.id !== existing.id)
    toast(t('reader.bookmarkRemoved'))
    return
  }
  const rec: Omit<AnnotationRec, 'id'> = {
    bookId,
    kind: 'bookmark',
    cfi: currentCfi.value,
    text: `${chapterLabel.value || meta.value?.title || t('reader.position')} · ${(fraction.value * 100).toFixed(1)}%`,
    color: 'bookmark',
    createdAt: Date.now(),
  }
  const id = await storage.addAnnotation(rec)
  annotations.value.push({ ...rec, id })
  toast(t('reader.bookmarkAdded'), 'success')
}

async function removeAnnotation(a: EditableAnnotation) {
  if (!a.id || noteSaving.value) return
  const storage = await getStorage()
  await storage.deleteAnnotation(a.id)
  annotations.value = annotations.value.filter(x => x.id !== a.id)
  for (const { doc } of view?.renderer?.getContents?.() ?? []) setAnnotationBackground(doc, a.cfi)
  try {
    view.deleteAnnotation({ value: a.cfi })
  } catch { /* 当前分节未绘制时忽略 */ }
  activeAnnotation.value = null
}

const epubHistory = new ReadingJumpHistory<string>(24)
const epubHistoryRev = ref(0)
const epubHistoryCounts = computed(() => {
  void epubHistoryRev.value
  return {
    back: epubHistory.backCount(),
    forward: epubHistory.forwardCount(),
  }
})

function formatEpubHistoryLabel(): string {
  return pageInfo.value && effectiveReader.value.progressDisplay !== 'percent'
    ? t('reader.jumpBack', { page: pageInfo.value.current })
    : `${t('common.back')} ${percentText.value}`
}

function recordJumpOrigin() {
  const from = currentCfi.value
  if (!from) return
  const label = formatEpubHistoryLabel()
  epubHistory.push({ loc: from, label })
  epubHistoryRev.value++
  jumpBack.value = { cfi: from, label }
  clearTimeout(jumpBackTimer)
  jumpBackTimer = setTimeout(() => { jumpBack.value = null }, 20000)
}

async function gotoAnnotation(a: AnnotationRec) {
  panel.value = 'none'
  interruptTTSForReposition()
  await untilLoaded()
  recordJumpOrigin()
  // 划线 / 想法: 落在焦点线; 书签记的是当时的屏幕顶, 照旧顶端对齐还原那一屏
  const go = a.kind === 'bookmark' ? view?.goTo(a.cfi) : goToText(a.cfi)
  go?.catch(() => toast(t('reader.cantGotoAnnotation'), 'error'))
}

async function runSearch() {
  const query = searchQuery.value.trim()
  if (!query || !view) return
  clearFlashMark()
  const session = ++searchSession
  const context = readerContext.capture()
  const searchView = view
  searching.value = true
  searchResults.value = []
  searchTruncated.value = false
  searchProgress.value = 0
  try {
    for await (const ev of searchBook(searchView, query, searchOpts)) {
      if (session !== searchSession || !readerContext.current(context)) return
      searchProgress.value = ev.progress
      if (ev.hits.length) searchResults.value.push(...ev.hits)
      if (ev.truncated) searchTruncated.value = true
    }
  } catch (e) {
    console.error(e)
    if (session === searchSession && readerContext.current(context)) toast(searchOpts.regex ? t('reader.invalidRegex') : t('reader.searchFailed'), 'error')
  } finally {
    if (session === searchSession && readerContext.current(context)) searching.value = false
  }
}

/** 切换搜索选项后, 若已有关键词则立即重搜 */
function toggleSearchOpt(key: 'caseSensitive' | 'wholeWord' | 'regex') {
  searchOpts[key] = !searchOpts[key]
  if (searchQuery.value.trim()) runSearch()
}

function gotoSearchHit(hit: SearchHit, idx?: number) {
  const resolvedIdx = typeof idx === 'number' ? idx : searchResults.value.indexOf(hit)
  if (resolvedIdx >= 0) activeSearchIdx.value = resolvedIdx
  panel.value = 'none'
  interruptTTSForReposition()
  recordJumpOrigin()
  goToText(hit.cfi).then(() => flashText(hit.cfi), () => toast(t('reader.cantGoto'), 'error'))
}

function stepSearchHit(delta: number) {
  const count = searchResults.value.length
  if (!count) return
  const base = activeSearchIdx.value >= 0 ? activeSearchIdx.value : 0
  const nextIdx = ((base + delta) % count + count) % count
  const hit = searchResults.value[nextIdx]
  if (!hit) return
  gotoSearchHit(hit, nextIdx)
}

function dismissSearchStepper() {
  activeSearchIdx.value = -1
  clearFlashMark()
}

/**
 * 跳到搜索结果后把命中的字标出来: 墨水屏下持久高亮至清除搜索 / 翻页 / 重搜,
 * 非墨水屏下约 2 秒淡出。
 */
const FLASH_MARK = 'lr-search-flash'
let flashTimer: ReturnType<typeof setTimeout> | undefined
let activeFlashOverlayer: any = null
function clearFlashMark() {
  clearTimeout(flashTimer)
  flashTimer = undefined
  if (activeFlashOverlayer) {
    try { activeFlashOverlayer.remove(FLASH_MARK) } catch { /* 分节已卸载 */ }
    activeFlashOverlayer = null
  }
  for (const c of view?.renderer?.getContents?.() ?? []) {
    try { c.overlayer?.remove(FLASH_MARK) } catch { /* 分节已卸载 */ }
  }
}
function flashText(cfi: string) {
  try {
    const resolved = view?.resolveNavigation?.(cfi)
    const shown = resolved ? loadedContent(resolved.index) : null
    const range = shown && typeof resolved.anchor === 'function' ? resolved.anchor(shown.doc) : null
    if (!shown || !isRange(range)) return
    const overlayer = (view.renderer.getContents?.() ?? []).find((c: any) => c.doc === shown.doc)?.overlayer
    if (!overlayer) return
    clearFlashMark()
    const persistEink = Boolean(lateModes.value?.einkActive.value || lateModes.value?.einkDevice || settings.readingMode.eink.enabled)
    const still = prefersReducedMotion() || persistEink
    activeFlashOverlayer = overlayer
    overlayer.add(FLASH_MARK, range, (rects: any[], opts: any) => {
      const g = drawListenMark(rects, opts)
      // 停留 0.8 秒后 1.2 秒渐隐 (墨水屏下常驻直至翻页/关闭搜索)
      if (!still) try { g.animate([{ opacity: g.style.opacity }, { opacity: g.style.opacity, offset: 0.4 }, { opacity: 0 }], { duration: 2000, fill: 'forwards' }) } catch { /* 无 Web Animations: 到时直接撤下 */ }
      return g
    }, { mark: listenMark.value, padding: 1 })
    if (!persistEink) {
      flashTimer = setTimeout(() => { try { overlayer.remove(FLASH_MARK) } catch { /* 分节已卸载 */ } }, still ? 1500 : 2000)
    }
  } catch { /* 定位失败: 不标也能看 */ }
}

function closeSearch() {
  searchSession++
  searching.value = false
  panel.value = 'none'
  activeSearchIdx.value = -1
  searchResults.value = []
  clearFlashMark()
}

/** 打开书的瞬间 view.init 尚未归位, 此时跳转会被 init 落点覆盖 — 等它完成 */
async function untilLoaded() {
  for (let i = 0; i < 50 && loading.value; i++) {
    await new Promise(r => setTimeout(r, 100))
  }
}

async function navigateToc(href: string) {
  panel.value = 'none'
  interruptTTSForReposition()
  await untilLoaded()
  recordJumpOrigin()
  view?.goTo(href).catch(() => toast(t('reader.cantGoto'), 'error'))
}

/** 上一章 / 下一章: 按目录条目跳转; 书无目录时退回按分节跳 */
function gotoChapter(dir: -1 | 1) {
  interruptTTSForReposition()
  recordJumpOrigin()
  const flat = flattenToc(toc.value).filter(item => item.href)
  const i = flat.findIndex(item => item.href === currentTocHref.value)
  if (flat.length && i >= 0) {
    const target = flat[i + dir]
    if (target) view?.goTo(target.href).catch(() => toast(t('reader.cantGoto'), 'error'))
    return
  }
  // 当前位置在首个目录项之前 (如扉页): 下一章即第一项
  if (flat.length && dir > 0 && !currentTocHref.value) {
    view?.goTo(flat[0].href).catch(() => toast(t('reader.cantGoto'), 'error'))
    return
  }
  if (dir < 0) view?.renderer?.prevSection?.()
  else view?.renderer?.nextSection?.()
}

function onSlide(e: Event) {
  const value = parseFloat((e.target as HTMLInputElement).value)
  slidePreview.value = null
  onyxEpd.scheduleExitFastMode(180)
  void jumpTo({ fraction: value })
}

// ---- 拖动进度条预览: 松手前就知道会跳到哪一章、第几页 ----
const slidePreview = ref<{ fraction: number; label: string; text: string } | null>(null)

function onSlideInput(e: Event) {
  onyxEpd.enterFastMode('slider', 'du')
  onyxEpd.scheduleExitFastMode(300)
  const value = parseFloat((e.target as HTMLInputElement).value)
  let label = ''
  let page = 0
  let total = 0
  if (view?.isFixedLayout) {
    total = pageInfo.value?.total ?? 0
    page = total ? Math.min(total, Math.floor(value * total) + 1) : 0
  } else {
    const hit = fractionToPage(secSizes, secCounts, value)
    if (hit) {
      page = hit.page
      total = pageInfo.value?.total ?? 0
      label = chapterAtFraction(value, hit.index)
    }
  }
  const parts: string[] = []
  if (page && total && effectiveReader.value.progressDisplay !== 'percent') parts.push(`${page} / ${total}`)
  if (!parts.length || effectiveReader.value.progressDisplay !== 'page') parts.push(`${(value * 100).toFixed(1)}%`)
  slidePreview.value = { fraction: value, label, text: parts.join(' · ') }
}

// ---- 跳页: 点底栏页码输入页码或百分比; 跳转后可一键回到原来的位置 ----
const jumpOpen = ref(false)
const jumpText = ref('')
const jumpError = ref('')
const jumpInputEl = ref<HTMLInputElement>()
const jumpPopEl = ref<HTMLElement>()
/** 跳转前的位置; 有值时底栏上方出现「回到第 N 页」 */
const jumpBack = ref<{ cfi: string; label: string } | null>(null)
let jumpBackTimer: ReturnType<typeof setTimeout> | undefined

const jumpMeta = computed(() => {
  const p = pageInfo.value
  const parts: string[] = []
  if (p) parts.push(t('reader.pageOfTotal', { page: pageRangeText.value, total: p.total }))
  if (printPage.value) parts.push(t('reader.printPage', { n: printPage.value }))
  return parts.join(' · ')
})

function toggleJump() {
  const next = !jumpOpen.value
  closeOverlays()
  jumpOpen.value = next
  if (!next) return
  jumpText.value = ''
  jumpError.value = ''
  showBars()
  void nextTick(() => jumpInputEl.value?.focus())
}

/** 点浮层以外的地方收起 (桌面端没有遮罩) */
function onJumpOutside(e: PointerEvent) {
  const el = e.target as Node
  if (jumpPopEl.value?.contains(el) || (el as HTMLElement).closest?.('.progress-label')) return
  jumpOpen.value = false
}
watch(jumpOpen, open => {
  if (open) document.addEventListener('pointerdown', onJumpOutside, true)
  else document.removeEventListener('pointerdown', onJumpOutside, true)
})

async function jumpTo(target: { fraction: number } | number) {
  if (!view) return
  const from = currentCfi.value
  const label = pageInfo.value && effectiveReader.value.progressDisplay !== 'percent'
    ? t('reader.jumpBack', { page: pageInfo.value.current })
    : `${t('common.back')} ${percentText.value}`
  interruptTTSForReposition()
  try {
    await view.goTo(target)
  } catch {
    toast(t('reader.cantGoto'), 'error')
    return
  }
  if (!from || from === currentCfi.value) return
  epubHistory.push({ loc: from, label })
  epubHistoryRev.value++
  jumpBack.value = { cfi: from, label }
  clearTimeout(jumpBackTimer)
  jumpBackTimer = setTimeout(() => { jumpBack.value = null }, 12000)
  showBars(true)
}

async function confirmJump() {
  const total = pageInfo.value?.total ?? 0
  const parsed = parseJumpInput(jumpText.value, total)
  if (!parsed) {
    jumpError.value = t('reader.jumpInvalid', { total: total || 1 })
    return
  }
  let target: { fraction: number } | number | null
  if ('fraction' in parsed) target = { fraction: parsed.fraction }
  else if (view?.isFixedLayout) target = parsed.page - 1
  else {
    const f = pageToFraction(secSizes, secCounts, parsed.page, {
      perScreen: pagesPerScreen,
      scrolled: effectiveFlow.value === 'scrolled',
    })
    target = f == null ? null : { fraction: f }
  }
  if (target == null) return
  jumpOpen.value = false
  await jumpTo(target)
}

function goJumpBack() {
  const back = jumpBack.value
  jumpBack.value = null
  clearTimeout(jumpBackTimer)
  if (!back) return
  if (goEpubBack()) return
  interruptTTSForReposition()
  view?.goTo(back.cfi).catch(() => toast(t('reader.cantGoto'), 'error'))
}

function goEpubBack(): boolean {
  const curCfi = currentCfi.value
  if (!curCfi) return false
  const prev = epubHistory.goBack({ loc: curCfi, label: formatEpubHistoryLabel() })
  if (!prev) return false
  epubHistoryRev.value++
  jumpBack.value = null
  clearTimeout(jumpBackTimer)
  interruptTTSForReposition()
  view?.goTo(prev.loc).catch(() => toast(t('reader.cantGoto'), 'error'))
  return true
}

function goEpubForward(): boolean {
  const curCfi = currentCfi.value
  if (!curCfi) return false
  const next = epubHistory.goForward({ loc: curCfi, label: formatEpubHistoryLabel() })
  if (!next) return false
  epubHistoryRev.value++
  jumpBack.value = null
  clearTimeout(jumpBackTimer)
  interruptTTSForReposition()
  view?.goTo(next.loc).catch(() => toast(t('reader.cantGoto'), 'error'))
  return true
}

// ---- 阅读模式 (打字机等, 见 docs/reading-modes.md); 选项都是闭包, 用到时才取值 ----
const modes = useReadingModes({
  getView: () => view,
  getColors: () => themeColors.value,
  pingReadingAuto,
  appDark: () => appDark.value,
  presentationSuppressed: () => publicationBaseline.value,
  onExclusiveStart: () => {
    stopAutoRead()
    if (ttsState.value === 'playing') pauseTTS()
  },
  isAutoReading: () => autoReading.value,
  pauseWhen: () => panel.value !== 'none' || settingsOpen.value || ttsPanel.value || jumpOpen.value
    || readerMoreOpen.value || !!activeAnnotation.value || !!lateCompanion.value?.overlayOpen.value,
  beforePanelOpen: closeOverlays,
  // 沉浸: 安卓隐藏系统栏 + 常亮 (墨水屏仅在主动自动翻页/听书时保持唤醒), 并收起工具栏
  onImmersiveChange: on => {
    setSystemBarsHidden(on)
    syncKeepScreenOn()
    if (on) hideBars()
  },
  refreshMarginals: () => updateMarginals(),
  onReminder: () => stopAutoRead(),
})
lateModes.value = modes
function syncKeepScreenOn() {
  const eink = Boolean(modes.einkActive.value || modes.einkDevice || settings.readingMode.eink.enabled)
  const activePlayback = (autoReading.value && !autoPaused.value) || ttsState.value === 'playing'
  const keepOn = eink ? activePlayback : Boolean(modes.immersive.value || activePlayback)
  void setKeepScreenOn(keepOn)
}
watch(() => [modes.einkActive.value, modes.immersive.value, autoReading.value, autoPaused.value, ttsState.value] as const, () => {
  syncKeepScreenOn()
})
watch(anyOverlayOpen, (open, prev) => {
  if (prev && !open && (modes.einkActive.value || modes.einkDevice)) {
    onyxEpd.repaintAfterOverlayClose('regal')
  }
})
watch(() => Boolean(selection.value), (open, prev) => {
  if (!(modes.einkActive.value || modes.einkDevice)) return
  if (open && !prev) onyxEpd.repaintAfterOverlayClose('gu', 80)
  else if (!open && prev) onyxEpd.repaintAfterOverlayClose('regal', 32)
})

// ---- 伴读 (docs/pagewise-companion.md) ----
const dj = usePagewiseCompanion({
  getView: () => view,
  presentationSuppressed: () => publicationBaseline.value,
  goToText: async cfi => {
    if (!await jumpSource(cfi)) throw new Error(t('reader.sourceUnavailable'))
  },
  bookId,
  getMeta: () => meta.value && {
    title: meta.value.title,
    author: meta.value.author,
    language: (meta.value as any).language,
    tags: (meta.value as any).tags,
    // EPUB 只有一个 dc:subject 时 foliate 给的是单个值而不是数组
    subjects: ([] as any[]).concat(view?.book?.metadata?.subject ?? []).map((x: any) => (typeof x === 'string' ? x : x?.name ?? '')),
  },
  getThemeName: () => companionThemeName(resolveReaderTheme(effectiveReader.value.theme, appDark.value), !!lateModes.value?.einkActive.value),
  isEink: () => !!lateModes.value?.einkActive.value,
  // 「我也觉得」: 收为自己的划线 (与划词划线同一份存储, 会随同步)
  adoptHighlight: async ({ index, range, text, withNote }) => {
    let cfi = ''
    try { cfi = view.getCFI(index, range) } catch { return }
    const rec: Omit<AnnotationRec, 'id'> = { bookId, kind: 'highlight', cfi, text: text.slice(0, 300), color: 'yellow', createdAt: Date.now() }
    if (withNote) {
      let draftContextId: string
      try {
        const previous = listDrafts(bookId).filter(draft => draft.contextId.startsWith('sel:') && draft.sourceLoc === rec.cfi && draft.quote === rec.text)
          .sort((a, b) => b.updatedAt - a.updatedAt)[0]
        draftContextId = previous?.contextId ?? `sel:${crypto.randomUUID()}`
      } catch {
        localDraftError.value = t('reader.ideaDraftUnavailable')
        toast(localDraftError.value, 'error')
        return
      }
      noteDraft.value = ''
      activeAnnotation.value = { ...rec, draftContextId }
      return
    }
    const storage = await getStorage()
    const id = await storage.addAnnotation(rec)
    const saved = { ...rec, id }
    annotations.value.push(saved)
    try { view.addAnnotation({ value: cfi, color: 'yellow' }) } catch { /* 绘制失败不影响保存 */ }
    toast(t('reader.highlighted'), 'success')
  },
  openAi: (prompt, context) => {
    closeOverlays()
    panel.value = 'ai'
    void sendAi(prompt, context)
  },
  beforeOverlay: closeOverlays,
  // 伴读基础版 = 按词着色 (绘制在阅读模式里)
  basic: {
    isOn: () => settings.readingMode.wordGuide.enabled,
    set: on => modes.setWordGuide(on),
    supported: () => modes.supported.value && modes.wordGuideSupported.value,
    keyWordsSupported: () => modes.keyWordsSupported.value,
  },
  // 智能版的 AI 重点词到了: 「重点词」层重新取词 (逐块替换离线结果)
  onKeyWords: () => modes.refreshKeyWords(),
})
lateCompanion.value = dj
watch(
  () => [settings.readingMode.eink.volumeKeysEnabled, anyOverlayOpen(true), Boolean(selection.value)] as const,
  ([volEnabled, overlayOpen, hasSel]) => {
    onyxNativeAccelerator.setHardwareKeyCapture(!overlayOpen && !hasSel, volEnabled !== false)
  },
  { immediate: true },
)
onBeforeUnmount(() => {
  onyxNativeAccelerator.setHardwareKeyCapture(false, settings.readingMode.eink.volumeKeysEnabled !== false)
})

// 「重点词」(伴读): 书的分节 (后台全书统计)、体裁 (小说不剧透)、智能版的 AI 词
modes.setKeyWordSource({
  bookId,
  fiction: () => dj.fiction.value,
  smart: (doc, section) => dj.engine.keyWordInput(section, doc),
  sectionCount: () => view?.book?.sections?.length ?? 0,
  sectionLinear: i => view?.book?.sections?.[i]?.linear !== 'no',
  sectionDoc: async i => {
    const sec = view?.book?.sections?.[i]
    return sec?.createDocument ? await sec.createDocument() : null
  },
})

// 排版相关的阅读模式 (大字 / 墨水屏 / 歌词等) 切换后重排正文; 放在 modes 声明之后 (watch 立即求值)
watch(() => modes.renderKey.value, () => {
  clearTimeout(prefsTimer)
  prefsTimer = setTimeout(applyPrefs, 60)
})
const readingModeActive = computed(() => modes.panelOpen.value || autoReading.value || modes.progressActive.value)

/**
 * 打字机的进度与剩余时间: 与听书同一套页码模型 (每页字数 × 剩余页数), 速度取设定值;
 * 西文按词/分换算为字母/分 (约 5 个字母一个词), 开了标点停顿再放宽一成。
 */
const typewriterProgress = computed<ReadingModeProgress | null>(() => {
  if (!modes.progressActive.value) return null
  const p = pageInfo.value
  let eta: { chapter: number; book: number } | null = null
  if (p && charsPerPage.value && !fixedLayout.value) {
    const perMinute = modes.speedUnit.value === 'cpm' ? modes.speed.value : modes.speed.value * 5
    const factor = settings.readingMode.typewriter.punctuationPause ? 1.1 : 1
    const secondsPerPage = charsPerPage.value / (perMinute / 60) * factor
    const halfScreen = (p.last - p.current + 1) / 2
    eta = {
      chapter: ((chapterLeft.value ?? p.sectionLeft) + halfScreen) * secondsPerPage,
      book: (p.total - p.last + halfScreen) * secondsPerPage,
    }
  }
  return {
    chapter: chapterLabel.value || meta.value?.title || '',
    chapterProgress: chapterProgress.value ?? fraction.value,
    chapterLeft: eta ? t('tts.chapterLeft', { time: humanTime(eta.chapter) }) : '',
    chapterLeftShort: eta ? humanTime(eta.chapter) : '',
    finish: eta ? clockText(eta.chapter, 'read') : '',
    book: eta ? t('tts.bookSummary', { pct: percentText.value, time: humanTime(eta.book) }) : t('readingMode.bookPercent', { pct: percentText.value }),
    percent: percentText.value,
  }
})

// 「几点读完」随时间刷新
let twClockTimer: ReturnType<typeof setInterval> | undefined
// 打字机 / 歌词开始: 收起工具栏, 页脚让给状态条; 结束后恢复页脚
watch(() => modes.progressActive.value, on => {
  if (on) hideBars()
  updateMarginals()
})

watch(() => modes.progressActive.value, on => {
  clearInterval(twClockTimer)
  if (on) {
    nowTick.value = Date.now()
    twClockTimer = setInterval(() => { nowTick.value = Date.now() }, 30000)
  }
})

const textConversion = new AbortController()
onMounted(async () => {
  const context = readerContext.capture()
  let bookOpened = false
  window.addEventListener('keydown', handleKeydown)
  document.addEventListener('fullscreenchange', syncFullscreenState)
  document.addEventListener('visibilitychange', onVisibilityCheckpoint)
  if (!(modes.einkActive.value || modes.einkDevice || settings.readingMode.eink.enabled)) {
    showBars(true)
  }
  try {
    const storage = await getStorage()
    const book = await storage.getBook(bookId)
    if (!readerContext.current(context)) return
    meta.value = book
    if (!meta.value) {
      error.value = t('reader.bookNotFound')
      return
    }
    if (!isSupportedBookFormat(meta.value.format)) {
      error.value = t('book.unsupportedFormat', { format: meta.value.format })
      return
    }
    if (meta.value.format === 'pdf') {
      router.replace(`/read-paper/${bookId}`)
      return
    }
    const storedAnnotations = await storage.listAnnotations(bookId)
    if (!readerContext.current(context)) return
    annotations.value = storedAnnotations

    let file: File
    const streamUrl = !isTextLike(meta.value.format) && storage.getBookStreamUrl
      ? await storage.getBookStreamUrl(bookId).catch(() => undefined)
      : undefined
    const probedSize = streamUrl ? await probeBookStreamSize(streamUrl) : null
    if (!readerContext.current(context)) return
    if (streamUrl && probedSize && probedSize > 0) {
      const ranged = new RangeBackedFile(streamUrl, probedSize, meta.value.fileName)
      nativeSpeechBlob = ranged as unknown as Blob
      file = ranged as unknown as File
    } else {
      const blob = await storage.getBookFile(bookId)
      if (!readerContext.current(context)) return
      nativeSpeechBlob = blob
      if (isTextLike(meta.value.format)) {
        const { epub } = await convertToEpub(blob, meta.value.fileName, meta.value.format as 'txt' | 'md', textConversion.signal)
        file = new File([epub], `${meta.value.title}.epub`, { type: 'application/epub+zip' })
      } else {
        file = new File([blob], meta.value.fileName)
      }
    }

    await import('foliate-js/view.js')
    Overlayer = (await import('foliate-js/overlayer.js')).Overlayer

    if (!readerContext.current(context)) return
    view = document.createElement('foliate-view')
    view.style.width = '100%'
    view.style.height = '100%'
    container.value!.append(view)

    view.addEventListener('relocate', onRelocate)
    view.addEventListener('link', (e: CustomEvent<{ href: string }>) => {
      e.preventDefault()
      void jumpSource(e.detail.href)
    })
    const guardRendererTouch = (e: TouchEvent) => {
      if (blocksReaderTurn({ panel: anyOverlayOpen(), selection: !!selection.value, navigating: readerSession.navigating })) e.stopImmediatePropagation()
    }
    for (const type of ['touchstart', 'touchmove', 'touchend']) view.addEventListener(type, guardRendererTouch, { capture: true, passive: true })
    view.addEventListener('click', onMarginClick)
    view.addEventListener('touchstart', onMarginTouchStart, { passive: true })
    view.addEventListener('touchmove', onMarginTouchMove, { passive: true })
    // 正文两侧留白处滚轮 / 滑动、鼠标拖滚动条 (滚动容器在渲染器的 shadow DOM 里, 事件落在 foliate-view 上)
    view.addEventListener('wheel', noteReaderSteer, { passive: true })
    view.addEventListener('touchmove', noteReaderSteer, { passive: true })
    view.addEventListener('pointerdown', (e: PointerEvent) => { if (e.pointerType === 'mouse') noteReaderSteer() })
    view.addEventListener('load', onSectionLoad)
    view.addEventListener('create-overlay', () => drawStoredAnnotations())
    view.addEventListener('draw-annotation', (e: CustomEvent) => {
      const { draw, annotation, doc, range } = e.detail
      if (modes.einkActive.value) {
        // Foliate's normal overlay covers glyphs; one CSS Highlight paints overlapping ranges behind them.
        setAnnotationBackground(doc, annotation.value, range)
        draw((rects: Parameters<typeof drawEinkAnnotation>[0]) => drawEinkAnnotation(rects, annotation.color, doc))
      } else {
        setAnnotationBackground(doc, annotation.value)
        draw(Overlayer.highlight, { color: HIGHLIGHT_COLORS[annotation.color] ?? annotation.color })
      }
    })
    view.addEventListener('show-annotation', (e: CustomEvent) => {
      const found = annotations.value.find(a => a.cfi === e.detail.value)
      if (found) {
        if (activeAnnotation.value && noteDraft.value !== (activeAnnotation.value.note ?? '')) return
        closeOverlays()
        noteDraft.value = found.note ?? ''
        activeAnnotation.value = found
      }
    })

    const { makeFoliateBook } = await import('../services/foliateBook')
    const foliateBook = await makeFoliateBook(file)
    if (!typographyBookOwner.adopt(foliateBook)) return
    if (!readerContext.current(context)) { typographyBookOwner.release(); return }
    const ctxCacheKey = isTextLike(meta.value.format)
      ? undefined
      : `${bookId}:${meta.value.language ?? ''}:${foliateBook.sections?.length ?? 0}:${foliateBook.rendition?.layout ?? ''}`
    bookTypographyContext.value = await resolveBookTypographyContext(foliateBook, { languageHint: meta.value.language, generatedText: isTextLike(meta.value.format), cacheKey: ctxCacheKey, current: () => readerContext.current(context) })
    if (!readerContext.current(context)) { typographyBookOwner.release(); return }
    const openedView = view
    lastAppliedReaderCss = ''
    await openedView.open(foliateBook)
    if (readerContext.current(context) && openedView === view && openedView.renderer) {
      recommendationRenderer = openedView.renderer as EventTarget
      recommendationRenderer.addEventListener('relocate', captureRecommendationRelocate, true)
    }
    bookOpened = true
    sleepCoverBookReady = true
    if (!readerContext.current(context)) { sleepCoverBookReady = false; openedView.close?.(); return }
    syncSleepCoverIfEnabled()
    // 跨章连续滚动的渲染器事件 (view 不转发): 主章切换、远处分节卸载。旧版渲染器不会派发
    view.renderer?.addEventListener?.('section-change', onRendererSectionChange)
    view.renderer?.addEventListener?.('section-unload', onRendererUnload)
    toc.value = view.book?.toc ?? []
    secSizes = sectionSizes(view.book?.sections ?? [])
    bookCjk.value = /^(zh|ja|ko)(-|$)/i.test(bookTypographyContext.value.language) || (bookTypographyContext.value.language === 'und' && (view.language?.isCJK ?? true))
    loadPageMeasure()
    void buildTocAnchors()
    applyPrefs()
    const recoveredCheckpoint = onyxNativeAccelerator.consumeReadingCheckpoint()
    if (recoveredCheckpoint && recoveredCheckpoint.bookId === bookId && recoveredCheckpoint.readingDeltaSeconds > 0) {
      void library.addReadingTime(bookId, recoveredCheckpoint.readingDeltaSeconds, recoveredCheckpoint.updatedAtMs || undefined)
    }
    // 文本类书籍的内存 EPUB 版式变过 (v2: 多章合为一个分节), 旧版式下存的 CFI 指向别处;
    // 这类书首次用新版式打开时按阅读进度比例定位, 之后照常用 CFI
    const layoutKey = `lightread-text-layout:${bookId}`
    let staleTextLocation = false
    if (isTextLike(meta.value.format) && meta.value.location) {
      try { staleTextLocation = localStorage.getItem(layoutKey) !== TEXT_EPUB_LAYOUT } catch { /* 存储不可用时按新版式处理 */ }
    }
    const useCheckpointLocation = Boolean(
      !staleTextLocation
      && recoveredCheckpoint
      && recoveredCheckpoint.bookId === bookId
      && recoveredCheckpoint.cfi
      && recoveredCheckpoint.updatedAtMs > (meta.value.lastReadAt ?? 0),
    )
    const rawSavedLocation = useCheckpointLocation ? recoveredCheckpoint!.cfi : meta.value.location
    const savedTypographyAnchor = !staleTextLocation && rawSavedLocation ? getTypographyAnchor(rawSavedLocation) : undefined
    if (useCheckpointLocation && recoveredCheckpoint) {
      void library.saveProgress(bookId, recoveredCheckpoint.cfi, recoveredCheckpoint.progress || meta.value.progress || 0)
    }
    // 只有进度比例、没有位置的书 (如由 MOBI 等转换来的 EPUB): 按比例定位
    if (staleTextLocation || (!meta.value.location && meta.value.progress)) {
      await view.init({})
      if (meta.value.progress) await view.goToFraction(meta.value.progress)
    } else {
      await view.init({ lastLocation: savedTypographyAnchor })
    }
    if (!readerContext.current(context)) return
    if (isTextLike(meta.value.format)) {
      try { localStorage.setItem(layoutKey, TEXT_EPUB_LAYOUT) } catch { /* 忽略 */ }
    }
    applyPrefs(true) // A chapter may reveal vertical layout only after its stylesheet loads.
    const initialAnchor = savedTypographyAnchor || getTypographyAnchor(view.lastLocation?.cfi || '')
    await typographyLayoutReady(openedView, false)
    const revision = () => JSON.stringify([effectiveTypography.value, layoutGeometry(), typographyTextScale.value, typographyLineMeasure])
    const settled = layoutWitness(openedView, revision())
    let mutated = false
    const observers = (openedView.renderer.getContents?.() ?? []).map(({ doc }: { doc: Document }) => {
      const observer = new MutationObserver(() => { mutated = true })
      observer.observe(doc, { attributes: true, childList: true, characterData: true, subtree: true })
      return observer
    })
    try {
      if (initialAnchor && !bookTypographyContext.value.protectedLayout) await navigateReader(initialAnchor)
    } finally {
      for (const observer of observers) { mutated ||= observer.takeRecords().length > 0; observer.disconnect() }
    }
    if (mutated || !sameLayoutWitness(settled, layoutWitness(openedView, revision()))) await typographyLayoutReady(openedView, false)
    if (!readerContext.current(context)) return
    loading.value = false
    if (view.lastLocation?.cfi) onRelocate(new CustomEvent('relocate', { detail: view.lastLocation }))
    if (modes.einkActive.value || modes.einkDevice) {
      requestAnimationFrame(() => {
        if (readerContext.current(context)) onyxEpd.repaint('regal')
      })
    }
    if (flattenToc(toc.value).length <= 1) void applySmartToc()
    // Reconcile the listening panel without navigating or overwriting reading progress.
    listenDetached.value = true
    try {
      const native = await listenPlayer.attachNative()
      if (native && readerContext.current(context)) {
        settings.ttsEngine = 'system'; settings.ttsVoice = native.voice; settings.ttsRate = native.rate
        currentListenKey.value = native.key
        sleepMode.value = native.stopAtSection ? 'chapter' : 0
        sleepAt.value = native.deadline > Date.now() ? native.deadline : 0
        listenPlayer.setNativeSleep({ deadline: sleepAt.value, stopAtSection: native.stopAtSection }, false)
        ttsPanel.value = true
      } else listenDetached.value = false
    } catch (nativeError) { toast(t(systemTtsErrorKey(nativeError)), 'error') }
    if (typeof route.query.loc === 'string' && route.query.loc.trim()) {
      try { await navigateReader(route.query.loc.trim(), true) } catch { /* ignore invalid deep-link loc */ }
    }
    if (typeof route.query.draft === 'string') await restoreSelectionDraft(route.query.draft)
  } catch (e: any) {
    if (!bookOpened) typographyBookOwner.release()
    if (readerContext.current(context)) {
      console.error(e)
      error.value = e?.message === 'busy' ? t('reader.folderBusy') : (e?.message ?? t('reader.cantOpenBook'))
    }
  } finally {
    if (readerContext.current(context)) loading.value = false
  }
})

watch(() => route.query.loc, async loc => {
  if (typeof loc === 'string' && loc.trim() && view && !loading.value) {
    try { await navigateReader(loc.trim(), true) } catch { /* ignore invalid deep-link loc */ }
  }
})

onBeforeUnmount(() => {
  syncSleepCoverIfEnabled()
  sleepCoverBookReady = false
  endRecommendationGate.dispose()
  recommendationRenderer?.removeEventListener('relocate', captureRecommendationRelocate, true)
  recommendationRenderer = null
  textConversion.abort()
  setPageBarsDark(null)
  void setKeepScreenOn(false)
  window.removeEventListener('keydown', handleKeydown)
  document.removeEventListener('fullscreenchange', syncFullscreenState)
  document.removeEventListener('visibilitychange', onVisibilityCheckpoint)
  // 回藏书页时恢复窗口状态
  if (isFullscreen.value) toggleFullscreen()
  searchSession++
  stopAi()
  readerContext.dispose()
  void readerSession.flush().catch(() => toast(t('reader.progressSaveFailed'), 'error'))
  readerSession.dispose()
  clearTimeout(pageSaveTimer)
  clearFlashMark()
  clearTimeout(prefsTimer)
  clearTimeout(barsTimer)
  clearTimeout(jumpBackTimer)
  clearTimeout(tocFractionTimer)
  clearInterval(nowTimer)
  clearInterval(twClockTimer)
  clearInterval(readerClockTimer)
  document.removeEventListener('pointerdown', onJumpOutside, true)
  if (pageMeasure.key) {
    try { localStorage.setItem(PAGE_MEASURE_KEY, JSON.stringify(pageMeasure)) } catch { /* 忽略 */ }
  }
  stopAutoRead()
  if (listenPlayer.nativeActive) { listenPlayer.detach(); ttsState.value = 'stopped' }
  else stopTTS()
  modes.dispose()
  dj.dispose()
  try { view?.close?.() }
  finally {
    nativeSpeechBlob = null
    lastAppliedReaderCss = ''
    typographyBookOwner.dispose(); view?.remove(); view = null
  }
})

let traversingBack = false
const stopHistoryTracking = router.options.history.listen((_to, _from, info) => { traversingBack = info.direction === 'back' })
onBeforeUnmount(stopHistoryTracking)
function recommendationOfferBlocked(): boolean {
  return anyOverlayOpen() || !!selection.value || readerSession.inspecting || readerSession.navigating ||
    typographyApplying.value || loading.value || pageTurning || ttsState.value === 'playing' || modes.progressActive.value || autoReading.value
}
function consumeEndRecommendationOffer() {
  const atEnd = view?.renderer?.atEnd
  if (typeof atEnd === 'boolean' && endRecommendationGate.consume(String(route.params.id || ''), atEnd, recommendationOfferBlocked())) endRecommendationsOpen.value = true
}
function navigateEndRecommendation(id: string) {
  if (endRecommendationsDialog.value?.isWriting()) return
  void router.push(`/book/${encodeURIComponent(id)}`)
}
watch(() => [primaryPanel.value, modes.panelOpen.value, dj.overlayOpen.value, !!selection.value, typographyApplying.value, loading.value, ttsState.value, modes.progressActive.value, autoReading.value], consumeEndRecommendationOffer)

onBeforeRouteLeave(async () => {
  if (endRecommendationsDialog.value?.isWriting()) return false
  const wasBack = traversingBack
  traversingBack = false
  if (typographyApplying.value || noteSaving.value) return false
  if (activeAnnotation.value && !preserveReaderNote()) {
    toast(t('reader.unsavedNote'), 'error')
    return false
  }
  if (wasBack && (anyOverlayOpen() || selection.value || readerSession.inspecting || barsVisible.value)) {
    await readerBack()
    return false
  }
  try { await readerSession.flush() }
  catch { toast(t('reader.progressSaveFailed'), 'error'); return false }
})
</script>

<template>
  <div class="reader" :class="[{ 'bars-on': barsVisible, 'portrait-scroll': portraitView && effectiveFlow === 'scrolled', 'eink-reduced-motion': modes.einkActive.value || modes.einkDevice }, modes.shellClass.value]" :data-reader-theme="['#000000', '#181818', '#17181a'].includes(themeColors.bg.toLowerCase()) ? 'dark' : 'light'" :style="{ background: themeColors.bg, color: themeColors.fg }">
    <!-- 工具栏隐藏时: 桌面端鼠标/笔轻点上下边缘呼出；触屏与墨水屏让位给拇指翻页热区 -->
    <div v-if="!barsVisible && !modes.einkActive.value && !modes.einkDevice && !isTouchDevice" class="bar-peek top" aria-hidden="true" @mouseenter="showBars()" @click="showBars()" @pointerdown.stop="showBars()" />
    <div v-if="!barsVisible && !modes.einkActive.value && !modes.einkDevice && !isTouchDevice" class="bar-peek bottom" aria-hidden="true" @mouseenter="showBars()" @click="showBars()" @pointerdown.stop="showBars()" />

    <!-- 全屏时右上角悬浮退出按钮 -->
    <button
      v-if="isFullscreen && !barsVisible"
      class="fs-exit"
      :title="t('reader.exitFullscreen')"
      :aria-label="t('reader.exitFullscreen')"
      @click="toggleFullscreen"
    >
      <svg viewBox="0 0 24 24" width="16" height="16"><path fill="currentColor" d="M8 3a1 1 0 0 1 1 1v3a2 2 0 0 1-2 2H4a1 1 0 0 1 0-2h3V4a1 1 0 0 1 1-1zm8 0a1 1 0 0 1 1 1v3h3a1 1 0 1 1 0 2h-3a2 2 0 0 1-2-2V4a1 1 0 0 1 1-1zM4 15h3a2 2 0 0 1 2 2v3a1 1 0 1 1-2 0v-3H4a1 1 0 0 1 0-2zm13 0h3a1 1 0 1 1 0 2h-3v3a1 1 0 1 1-2 0v-3a2 2 0 0 1 2-2z"/></svg>
    </button>

    <!-- 顶栏 -->
    <header class="bar top" :class="{ hidden: !barsVisible }" @mouseenter="cancelBarsTimer">
      <button class="icon-btn reader-back-btn" :title="t('common.back')" :aria-label="t('common.back')" @click="handleNativeReaderBack('toolbar')">
        <AppIcon name="back" :size="20" aria-hidden="true" />
        <span class="btn-text">{{ t('common.back') }}</span>
      </button>
      <div class="book-title">
        <strong>{{ meta?.title }}</strong>
        <span v-if="chapterLabel" class="chapter">{{ chapterLabel }}</span>
      </div>
      <!-- 听书中且工具栏显示时, 胶囊收进顶栏中间 -->
      <div v-if="ttsChipInBar" class="tts-chip" role="group" :aria-label="t('tts.title')">
        <button class="tts-chip-main" :title="t('tts.expandPanel')" :aria-expanded="ttsPanel" @click="openTTSPanel">
          <span class="tts-mini-dot" :class="{ paused: ttsState === 'paused' }" />
          <span class="tts-chip-text">{{ ttsBuffering ? t('tts.buffering') : listenEta ? humanTime(listenEta.chapter) : (ttsState === 'playing' ? t('tts.reading') : t('tts.paused')) }}</span>
          <span v-if="settings.ttsRate !== 1" class="tts-chip-rate">{{ rateText(settings.ttsRate) }}</span>
          <span v-if="sleepShort" class="tts-chip-sleep" :title="sleepText"><svg viewBox="0 0 24 24" width="12" height="12" aria-hidden="true"><path fill="currentColor" d="M12 4a8 8 0 1 1 0 16 8 8 0 0 1 0-16zm0 2a6 6 0 1 0 0 12 6 6 0 0 0 0-12zm0 1.5a1 1 0 0 1 1 1v3.09l2.2 1.27a1 1 0 0 1-1 1.73l-2.7-1.56A1 1 0 0 1 11 12V8.5a1 1 0 0 1 1-1z"/></svg>{{ sleepShort }}</span>
        </button>
        <button v-if="listenDetached" class="tts-mini-btn" :title="t('tts.backToListening')" :aria-label="t('tts.backToListening')" @click="returnToListening"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M12 2a1 1 0 0 1 1 1v1.06A8 8 0 0 1 19.94 11H21a1 1 0 1 1 0 2h-1.06A8 8 0 0 1 13 19.94V21a1 1 0 1 1-2 0v-1.06A8 8 0 0 1 4.06 13H3a1 1 0 1 1 0-2h1.06A8 8 0 0 1 11 4.06V3a1 1 0 0 1 1-1zm0 4a6 6 0 1 0 0 12 6 6 0 0 0 0-12zm0 3a3 3 0 1 1 0 6 3 3 0 0 1 0-6z"/></svg></button>
        <button
          class="tts-mini-btn"
          :title="ttsState === 'playing' ? t('common.pause') : t('common.resume')"
          :aria-label="ttsState === 'playing' ? t('common.pause') : t('common.resume')"
          @click="ttsState === 'playing' ? pauseTTS() : resumeTTS()"
        >
          <template v-if="ttsState === 'playing'"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8 5a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 8 5zm8 0a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 16 5z"/></svg></template>
          <template v-else><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8.5 5.2a1 1 0 0 1 1.02.03l9 5.95a1 1 0 0 1 0 1.66l-9 5.95A1 1 0 0 1 8 17.95V6.05a1 1 0 0 1 .5-.85z"/></svg></template>
        </button>
      </div>
      <div class="bar-actions">
        <button class="icon-btn reader-action-btn" :class="{ 'auto-on': panel === 'toc' }" :title="t('reader.toc')" :aria-label="t('reader.toc')" :aria-expanded="panel === 'toc'" @click="togglePanel('toc')">
          <AppIcon name="toc" :size="28" :emphasis="panel === 'toc'" aria-hidden="true" />
          <span class="btn-text">{{ t('reader.toc') }}</span>
        </button>
        <button class="icon-btn reader-action-btn" :class="{ 'auto-on': panel === 'search' }" :title="t('reader.searchInBook')" :aria-label="t('reader.searchInBook')" :aria-expanded="panel === 'search'" @click="togglePanel('search')">
          <AppIcon name="searchInBook" :size="28" :emphasis="panel === 'search'" aria-hidden="true" />
          <span class="btn-text">{{ t('common.search') }}</span>
        </button>
        <button
          class="icon-btn reader-action-btn"
          :class="{ 'auto-on': isBookmarked }"
          :title="isBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
          :aria-label="isBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
          :aria-pressed="isBookmarked"
          @click="toggleBookmark"
        >
          <AppIcon :name="isBookmarked ? 'bookmark' : 'bookmarkBorder'" :size="28" :emphasis="isBookmarked" aria-hidden="true" />
          <span class="btn-text">{{ t('reader.bookmark') }}</span>
        </button>
        <button class="icon-btn reader-action-btn" :class="{ 'auto-on': panel === 'annotations' }" :title="t('reader.annotationsBookmarks')" :aria-label="t('reader.annotationsBookmarks')" :aria-expanded="panel === 'annotations'" @click="togglePanel('annotations')">
          <AppIcon name="annotations" :size="28" :emphasis="panel === 'annotations'" aria-hidden="true" />
          <span class="btn-text">{{ t('reader.dockNotes') }}</span>
        </button>
        <button class="icon-btn reader-action-btn" :class="{ 'auto-on': panel === 'ai' }" :title="t('ai.title')" :aria-label="t('ai.title')" :aria-expanded="panel === 'ai'" @click="togglePanel('ai')">
          <AppIcon name="ai" :size="28" :emphasis="panel === 'ai'" aria-hidden="true" />
          <span class="btn-text">{{ t('ai.title') }}</span>
        </button>
        <button
          class="icon-btn reader-action-btn"
          :class="{ 'auto-on': ttsPanel || ttsState !== 'stopped' }"
          :title="t('tts.title')"
          :aria-label="t('tts.title')"
          :aria-expanded="ttsPanel"
          @click="openTTSPanel"
        >
          <AppIcon name="audio" :size="28" :emphasis="ttsPanel || ttsState !== 'stopped'" aria-hidden="true" />
          <span class="btn-text">{{ t('tts.title') }}</span>
        </button>
        <button class="icon-btn reader-action-btn" :class="{ 'auto-on': settingsOpen }" :title="t('reader.typography')" :aria-label="t('reader.typography')" :aria-expanded="settingsOpen" @click="toggleSettings">
          <AppIcon name="typography" :size="28" :emphasis="settingsOpen" aria-hidden="true" />
          <span class="btn-text">{{ t('reader.dockTypography') }}</span>
        </button>
        <div class="reader-more-wrap">
          <button
            class="icon-btn reader-action-btn reader-more-btn"
            :class="{ 'auto-on': readerMoreOpen || readingModeActive || scribbleEnabled }"
            :title="t('common.moreActions')"
            :aria-label="t('common.moreActions')"
            :aria-expanded="readerMoreOpen"
            @click="toggleReaderMore"
          >
            <AppIcon name="more" :size="28" :emphasis="readerMoreOpen || readingModeActive || scribbleEnabled" aria-hidden="true" />
            <span class="btn-text">{{ t('common.more') }}</span>
          </button>
          <div v-if="readerMoreOpen" class="reader-more-menu card" role="menu">
            <button
              role="menuitem"
              class="reader-more-item"
              :class="{ 'auto-on': readingModeActive }"
              @click="modes.togglePanel(); readerMoreOpen = false"
            >
              <AppIcon name="readingModes" :size="28" :emphasis="readingModeActive || modes.panelOpen.value" aria-hidden="true" />
              <span>{{ t('readingMode.title') }}</span>
            </button>
            <button
              role="menuitem"
              class="reader-more-item"
              :class="{ 'auto-on': scribbleEnabled }"
              @click="scribbleEnabled = !scribbleEnabled; readerMoreOpen = false"
            >
              <AppIcon name="notes" :size="28" :emphasis="scribbleEnabled" aria-hidden="true" />
              <span>{{ t('reader.scribble') }}</span>
            </button>
            <button
              role="menuitem"
              class="reader-more-item"
              :class="{ 'auto-on': isFullscreen }"
              @click="toggleFullscreen(); readerMoreOpen = false"
            >
              <AppIcon :name="isFullscreen ? 'fullscreenExit' : 'fullscreen'" :size="28" aria-hidden="true" />
              <span>{{ isFullscreen ? t('reader.exitFullscreen') : t('reader.fullscreen') }}</span>
            </button>
          </div>
        </div>
      </div>
      <div v-if="modes.einkActive.value || modes.einkDevice" class="eink-quick-strip" role="toolbar" aria-label="墨水屏快捷控制">
        <button type="button" class="eink-quick-btn" :aria-label="t('reader.fontSize') + ' -'" @click="stepQuickFontSize(-1)">A−</button>
        <span class="eink-font-readout" :title="t('reader.fontSize')">{{ Math.round(effectiveTypography.fontSize) }}</span>
        <button type="button" class="eink-quick-btn" :aria-label="t('reader.fontSize') + ' +'" @click="stepQuickFontSize(1)">A+</button>
        <span class="eink-quick-sep" aria-hidden="true" />
        <button type="button" class="eink-quick-btn" @click="cycleQuickLineHeight">{{ quickLineHeightLabel }}</button>
        <button
          type="button"
          class="eink-quick-btn"
          :class="{ active: effectiveReader.maxColumnCount === 2 }"
          :aria-pressed="effectiveReader.maxColumnCount === 2"
          @click="toggleQuickColumns"
        >{{ effectiveReader.maxColumnCount === 2 ? '双栏' : '单栏' }}</button>
        <span class="eink-quick-sep" aria-hidden="true" />
        <button
          type="button"
          class="eink-quick-btn"
          :class="{ active: scribbleEnabled }"
          :aria-pressed="scribbleEnabled"
          @click="scribbleEnabled = !scribbleEnabled"
        >手写</button>
        <button
          type="button"
          class="eink-quick-btn"
          :class="{ active: dj.outlineOpen.value }"
          @click="dj.openOutline()"
        >伴读</button>
        <span class="eink-quick-sep" aria-hidden="true" />
        <button
          v-if="frontLightState.supported"
          type="button"
          class="eink-quick-btn"
          :class="{ active: epubQuickLightOpen }"
          @click="frontLightState = onyxFrontLight.refresh(); epubQuickLightOpen = !epubQuickLightOpen"
        >前光</button>
        <button type="button" class="eink-quick-btn" @click="onyxEpd.repaint('gc')">全刷</button>
      </div>
      <div v-if="(modes.einkActive.value || modes.einkDevice) && epubQuickLightOpen && frontLightState.supported" class="eink-light-popover card">
        <div class="eink-light-presets segmented">
          <button type="button" @click="applyEpubLightPreset('daylight')">日间</button>
          <button type="button" @click="applyEpubLightPreset('eyecare')">护眼</button>
          <button type="button" @click="applyEpubLightPreset('night')">夜间</button>
          <button type="button" @click="applyEpubLightPreset('off')">关闭</button>
        </div>
        <div class="eink-light-steppers">
          <span class="eink-light-label">冷光</span>
          <button type="button" class="eink-quick-btn" @click="stepEpubLight('cold', -10)">−</button>
          <span class="eink-light-gauge" aria-hidden="true"><span :style="{ width: `${Math.max(0, Math.min(100, frontLightState.cold))}%` }" /></span>
          <button type="button" class="eink-quick-btn" @click="stepEpubLight('cold', 10)">+</button>
          <span class="eink-light-pct">{{ frontLightState.cold }}%</span>
          <template v-if="frontLightState.ctmSupported">
            <span class="eink-quick-sep" aria-hidden="true" />
            <span class="eink-light-label">暖光</span>
            <button type="button" class="eink-quick-btn" @click="stepEpubLight('warm', -10)">−</button>
            <span class="eink-light-gauge" aria-hidden="true"><span :style="{ width: `${Math.max(0, Math.min(100, frontLightState.warm))}%` }" /></span>
            <button type="button" class="eink-quick-btn" @click="stepEpubLight('warm', 10)">+</button>
            <span class="eink-light-pct">{{ frontLightState.warm }}%</span>
          </template>
        </div>
      </div>
    </header>

    <!-- 正文与宽屏分屏工作区 -->
    <div class="reader-stage" :class="{ 'has-panel': panel !== 'none' || (dj.outlineOpen.value && wideReaderViewport), 'bilingual-squeezed': bilingualStage.isSqueezed.value }" :data-bilingual-mode="bilingualStage.effectiveMode.value">
      <div v-if="catchUpBanner.show" class="catchup-strip" role="region" aria-label="断点前情提要">
        <button type="button" class="catchup-strip-btn" @click="catchUpOpen = !catchUpOpen">
          {{ settings.language === 'en'
            ? `Paused ${catchUpBanner.idleDays} days · Quick catch-up`
            : `距上次阅读已 ${catchUpBanner.idleDays} 天 · 查看 30 秒前情提要` }}
        </button>
        <button type="button" class="btn btn-sm" @click="catchUpDismissed = true">{{ t('common.close') }}</button>
        <p v-if="catchUpOpen" class="catchup-strip-body">
          {{ settings.language === 'en'
            ? `Current progress ${Math.round((meta?.progress ?? 0) * 100)}% · Chapter: ${chapterLabel || meta?.title}. Use the assistant for spoiler-safe recap.`
            : `当前进度 ${Math.round((meta?.progress ?? 0) * 100)}% · 当前章节：${chapterLabel || meta?.title}。点击“阅读助手”可基于前序已读内容生成防剧透前情提要。` }}
        </p>
      </div>
      <div v-if="bilingualStage.isSqueezed.value" class="bilingual-squeeze-banner" role="status">
        {{ settings.language === 'en' ? 'Narrow split width: switched to stacked layout' : '已自动切换为上下对照' }}
      </div>
      <button
        v-if="!loading && !error && !scribbleEnabled"
        type="button"
        class="corner-bookmark-btn"
        :class="{ 'is-bookmarked': isBookmarked }"
        :title="isBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
        :aria-label="isBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
        :aria-pressed="isBookmarked"
        @pointerdown.stop
        @click.stop="toggleBookmark"
      >
        <AppIcon :name="isBookmarked ? 'bookmark' : 'bookmarkBorder'" :size="22" :emphasis="isBookmarked" aria-hidden="true" />
      </button>
      <div ref="container" class="content" :style="{ '--pw-extra-bottom': `${typographyBottomInset}px` }" :class="{ 'typography-loading': loading }" :aria-busy="loading" />
      <p v-if="typographyFontWarning" class="typography-font-warning" role="status">{{ t('reader.typographyFontFallback') }}</p>

      <div v-if="loading" class="state">{{ t('reader.opening') }}</div>
      <div v-if="error" class="state">
        <p>{{ error }}</p>
        <button class="btn" @click="router.push('/library')">{{ t('reader.backToLibrary') }}</button>
      </div>

      <!-- 翻页按钮 -->
      <button v-if="!loading && !error" class="nav prev" :title="t('reader.prevPage')" @click="turnPage('left')">
        <svg viewBox="0 0 24 24" width="22" height="22"><path fill="currentColor" d="M14.7 5.3a1 1 0 0 1 0 1.4L9.42 12l5.3 5.3a1 1 0 0 1-1.42 1.4l-6-6a1 1 0 0 1 0-1.4l6-6a1 1 0 0 1 1.42 0z"/></svg>
      </button>
      <button v-if="!loading && !error" class="nav next" :title="t('reader.nextPage')" @click="turnPage('right')">
        <svg viewBox="0 0 24 24" width="22" height="22"><path fill="currentColor" d="M9.3 5.3a1 1 0 0 1 1.4 0l6 6a1 1 0 0 1 0 1.4l-6 6a1 1 0 0 1-1.4-1.4l5.29-5.3-5.3-5.3a1 1 0 0 1 0-1.4z"/></svg>
      </button>

      <!-- 侧栏面板 (宽屏右侧分屏不遮挡正文, 窄屏底部半屏抽屉) -->
      <aside v-if="panel !== 'none'" ref="panelEl" class="panel card">
        <template v-if="panel === 'toc'">
          <div class="panel-head">
            <h3>{{ t('reader.toc') }}</h3>
            <button type="button" class="icon-btn panel-close-btn" :title="t('common.close')" :aria-label="t('common.close')" @click="panel = 'none'">×</button>
          </div>
          <div class="panel-body">
            <p v-if="tocAuto" class="panel-tip">{{ t('reader.tocAuto') }}</p>
            <TocList :items="toc" :current-href="currentTocHref" @navigate="navigateToc" />
            <p v-if="!toc.length" class="panel-empty">{{ t('reader.noToc') }}</p>
          </div>
        </template>

        <template v-else-if="panel === 'annotations'">
          <div class="panel-head">
            <div class="anno-tabs" style="flex: 1">
              <button :class="{ active: annoTab === 'highlight' }" @click="annoTab = 'highlight'">
                {{ t('reader.highlightsTab') }} ({{ highlights.length }})
              </button>
              <button :class="{ active: annoTab === 'bookmark' }" @click="annoTab = 'bookmark'">
                {{ t('reader.bookmarksTab') }} ({{ bookmarks.length }})
              </button>
            </div>
            <button type="button" class="icon-btn panel-close-btn" :title="t('common.close')" :aria-label="t('common.close')" @click="panel = 'none'">×</button>
          </div>
          <div class="panel-body">
            <template v-if="annoTab === 'highlight'">
              <div v-for="a in highlights" :key="a.id" class="anno-item" @click="gotoAnnotation(a)">
                <span class="anno-dot" :style="annotationSwatchStyle(a.color, modes.einkActive.value)" :title="t(annotationLabelKey(a.color, modes.einkActive.value))"><span v-if="modes.einkActive.value">{{ t(annotationLabelKey(a.color, true)) }}</span></span>
                <span class="anno-body">
                  <span class="anno-text">{{ a.text }}</span>
                  <span v-if="a.note" class="anno-note"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M5 4h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H10l-4.3 3.4A1 1 0 0 1 4 19.6V6a2 2 0 0 1 1-2zm1 2v11.5L9.3 15H19V6H6zm2 2.5h8a1 1 0 1 1 0 2H8a1 1 0 1 1 0-2zm0 3h5a1 1 0 1 1 0 2H8a1 1 0 1 1 0-2z"/></svg>{{ a.note }}</span>
                </span>
              </div>
              <p v-if="!highlights.length" class="panel-empty">{{ t('reader.highlightEmptyHint') }}</p>
            </template>
            <template v-else>
              <div v-for="a in bookmarks" :key="a.id" class="anno-item" @click="gotoAnnotation(a)">
                <svg viewBox="0 0 24 24" width="14" height="14" style="flex-shrink: 0; margin-top: 3px"><path fill="var(--brand)" d="M6 3h12a1 1 0 0 1 1 1v16.2a.8.8 0 0 1-1.24.67L12 17.6l-5.76 3.27A.8.8 0 0 1 5 20.2V4a1 1 0 0 1 1-1z"/></svg>
                <span class="anno-body">
                  <span class="anno-text">{{ a.text }}</span>
                </span>
                <button class="icon-btn anno-del" :title="t('common.delete')" :aria-label="t('common.delete')" @click.stop="removeAnnotation(a)"><svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M6.3 6.3a1 1 0 0 1 1.4 0L12 10.58l4.3-4.3a1 1 0 1 1 1.4 1.42L13.42 12l4.3 4.3a1 1 0 0 1-1.42 1.4L12 13.42l-4.3 4.3a1 1 0 0 1-1.4-1.42L10.58 12l-4.3-4.3a1 1 0 0 1 0-1.4z"/></svg></button>
              </div>
              <p v-if="!bookmarks.length" class="panel-empty">{{ t('reader.bookmarkEmptyHint') }}</p>
            </template>
          </div>
        </template>

        <template v-else-if="panel === 'ai'">
          <div class="panel-head">
            <h3 class="ai-title"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M10 3a1 1 0 0 1 .95.68l1.3 3.9a3 3 0 0 0 1.9 1.9l3.9 1.3a1 1 0 0 1 0 1.9l-3.9 1.3a3 3 0 0 0-1.9 1.9l-1.3 3.9a1 1 0 0 1-1.9 0l-1.3-3.9a3 3 0 0 0-1.9-1.9l-3.9-1.3a1 1 0 0 1 0-1.9l3.9-1.3a3 3 0 0 0 1.9-1.9l1.3-3.9A1 1 0 0 1 10 3zm8-1a1 1 0 0 1 .95.68l.4 1.2.97.32a1 1 0 0 1 0 1.9l-.97.32-.4 1.2a1 1 0 0 1-1.9 0l-.4-1.2-.97-.32a1 1 0 0 1 0-1.9l.97-.32.4-1.2A1 1 0 0 1 18 2z"/></svg>{{ t('ai.title') }}</h3>
            <button type="button" class="icon-btn panel-close-btn" :title="t('common.close')" :aria-label="t('common.close')" @click="panel = 'none'">×</button>
          </div>
          <div v-if="!aiReady()" class="ai-setup">
            <p>{{ t('ai.setupHint') }}</p>
            <ol class="ai-steps">
              <li>{{ t('ai.step1') }}</li>
              <li>{{ t('ai.step2') }}</li>
              <li>{{ t('ai.step3') }}</li>
            </ol>
            <div class="ai-setup-actions">
              <button class="btn btn-sm btn-primary" @click="router.push('/settings')">{{ t('ai.goSettings') }}</button>
            </div>
            <p class="ai-setup-alt">{{ t('ai.setupAlt') }}</p>
          </div>
          <template v-else>
            <div ref="aiListEl" class="panel-body ai-list">
              <div class="reader-ai-privacy-row">
                <button type="button" class="btn btn-sm reader-privacy-pill" :aria-expanded="readerAiPrivacyMenuOpen" @click="readerAiPrivacyMenuOpen = !readerAiPrivacyMenuOpen">{{ readerAiPrivacyText }}</button>
                <div v-if="readerAiPrivacyMenuOpen" class="reader-privacy-options" role="group">
                  <button
                    v-for="lv in READER_PRIVACY_ORDER"
                    :key="lv"
                    type="button"
                    class="btn btn-sm"
                    :class="{ 'btn-primary': readerAiPrivacyLevel === lv }"
                    @click="setReaderPrivacyLevel(lv)"
                  >{{ privacyLevelLabel(lv, settings.language === 'en' ? 'en' : 'zh') }}</button>
                </div>
              </div>
              <template v-if="!aiMessages.length">
                <p class="panel-empty">{{ t('ai.intro') }}</p>
                <div class="ai-quick-prompts">
                  <button
                    v-for="chip in readerAiChips"
                    :key="chip.id"
                    type="button"
                    class="btn btn-sm ai-quick-chip"
                    :disabled="aiStreaming || readerAiPrivacyLevel === 'L0'"
                    @click="sendAi(chip.prompt)"
                  >{{ chip.label }}</button>
                </div>
              </template>
              <div v-for="(m, i) in aiMessages" :key="i" class="ai-msg" :class="m.role">
                <div v-if="m.role === 'assistant'" class="ai-bubble ai-md">
                  <div v-html="renderAiMarkdown(m.content)" />
                  <span v-if="aiStreaming && i === aiMessages.length - 1" class="ai-cursor">▍</span>
                </div>
                <div v-else class="ai-bubble">{{ m.content }}</div>
                <div
                  v-if="m.role === 'assistant' && m.complete !== false && m.content.trim() && (!aiStreaming || i !== aiMessages.length - 1)"
                  class="ai-reply-actions"
                >
                  <button
                    v-for="cite in (aiCitationsByMsg[i] || [])"
                    :key="cite.ref"
                    type="button"
                    class="btn btn-sm ai-cite-jump"
                    :title="cite.excerpt"
                    @click="jumpToEvidenceLocator(cite.locator)"
                  >[{{ cite.ref }}]</button>
                  <button
                    type="button"
                    class="btn btn-sm ai-save-note"
                    @click="saveAiReplyToBookNote(m.content)"
                  >{{ settings.language === 'en' ? 'Save to book notes' : '存入本书笔记' }}</button>
                  <button
                    type="button"
                    class="btn btn-sm ai-save-note"
                    @click="saveAiReplyToArtifact(m.content)"
                  >{{ settings.language === 'en' ? 'Save AI card' : '存为 AI 卡片' }}</button>
                </div>
                <p v-if="m.role === 'assistant' && m.complete === false && (!aiStreaming || i !== aiMessages.length - 1)" class="analysis-scope">{{ t('ai.incompleteReply') }}</p>
              </div>
            </div>
            <p class="analysis-scope">{{ t('reader.analysisScope') }} · {{ aiScope || chapterLabel || meta?.title }}<br />{{ t(aiMessages.length ? 'reader.analysisInSession' : 'reader.analysisEmpty') }}<br />{{ t('ai.contextHint') }}</p>
            <button class="btn btn-sm" :aria-expanded="aiInputOpen" @click="aiInputOpen = !aiInputOpen">{{ t('reader.analysisFollowUp') }}</button>
            <div v-if="aiInputOpen" class="ai-input-row">
              <input
                v-model="aiInput"
                class="input"
                :placeholder="t('ai.placeholder')"
                :aria-label="t('ai.placeholder')"
                :maxlength="READER_QUESTION_LIMIT"
                :disabled="aiStreaming"
                @keydown.enter="onAiInputEnter"
              />
              <button v-if="aiStreaming" class="btn btn-sm" @click="stopAi">{{ t('common.stop') }}</button>
              <button v-else class="btn btn-sm btn-primary" :disabled="!aiInput.trim()" @click="sendAi()">{{ t('ai.send') }}</button>
              <button v-if="!aiStreaming && aiInput.trim()" type="button" class="btn btn-sm" @click="queueCurrentOfflineQuestion">{{ settings.language === 'en' ? 'Queue' : '待问' }}</button>
            </div>
            <button v-if="aiMessages.length" class="btn btn-sm ai-clear" @click="clearAi">{{ t('ai.clear') }}</button>
          </template>
        </template>

        <template v-else>
          <div class="panel-head">
            <h3>{{ t('reader.searchInBook') }}</h3>
            <button type="button" class="icon-btn panel-close-btn" :title="t('common.close')" :aria-label="t('common.close')" @click="panel = 'none'">×</button>
          </div>
          <form class="search-form" @submit.prevent="runSearch">
            <input v-model="searchQuery" class="input" type="search" :placeholder="t('reader.searchPlaceholder')" @keydown.enter="guardImeEnter" />
          </form>
          <div class="search-opts">
            <button type="button" class="search-opt" :class="{ active: searchOpts.caseSensitive }" :title="t('reader.matchCase')" :aria-label="t('reader.matchCase')" :aria-pressed="searchOpts.caseSensitive" @click="toggleSearchOpt('caseSensitive')">Aa</button>
            <button type="button" class="search-opt" :class="{ active: searchOpts.wholeWord }" :title="t('reader.wholeWord')" :aria-label="t('reader.wholeWord')" :aria-pressed="searchOpts.wholeWord" @click="toggleSearchOpt('wholeWord')">\b</button>
            <button type="button" class="search-opt" :class="{ active: searchOpts.regex }" :title="t('reader.useRegex')" :aria-label="t('reader.useRegex')" :aria-pressed="searchOpts.regex" @click="toggleSearchOpt('regex')">.*</button>
            <span v-if="searching" class="search-count">{{ Math.round(searchProgress * 100) }}%</span>
            <span v-else-if="searchQuery && searchResults.length" class="search-count">
              {{ t('reader.resultCount', { n: searchResults.length }) }}{{ searchTruncated ? '+' : '' }}
            </span>
          </div>
          <div class="panel-body">
            <template v-for="(r, i) in searchResults" :key="i">
              <div
                v-if="i === 0 || r.chapter !== searchResults[i - 1].chapter"
                class="search-chapter"
              >{{ r.chapter || '·' }}</div>
              <div class="search-item" :class="{ active: i === activeSearchIdx }" @click="gotoSearchHit(r, i)"><template v-for="(seg, j) in r.segments" :key="j"><mark v-if="seg.hit">{{ seg.text }}</mark><template v-else>{{ seg.text }}</template></template></div>
            </template>
            <p v-if="!searching && searchQuery && !searchResults.length" class="panel-empty">{{ t('reader.noResults') }}</p>
          </div>
          <button class="btn btn-sm" style="margin-top: 8px" @click="closeSearch">{{ t('reader.clearAndClose') }}</button>
        </template>
      </aside>
      <aside v-if="panel === 'none' && epubMarginOpen && wideReaderViewport" class="panel card dj-docked-panel">
        <EditorialMarginColumn
          :book-id="bookId"
          :book-title="meta?.title || ''"
          :page-key="`epub-s${currentSectionPos.index}-p${currentSectionPos.screen}`"
          :annotations="annotations"
          :language="settings.language === 'en' ? 'en' : 'zh'"
          @close="epubMarginOpen = false"
          @jump="cfi => { recordJumpOrigin(); void view?.goTo(cfi).catch(() => {}) }"
        />
      </aside>
      <aside v-if="panel === 'none' && dj.outlineOpen.value && wideReaderViewport" class="panel card dj-docked-panel">
        <div class="dj-docked-bar">
          <strong>{{ t('companion.outlineTitle') }}</strong>
          <button type="button" class="btn btn-sm" :aria-label="t('common.close')" @click="dj.outlineOpen.value = false">{{ t('common.close') }}</button>
        </div>
        <PagewiseCompanionOutline :dj="dj" embedded />
      </aside>
    </div>

    <!-- 底栏: 章节跳转 + 进度; 手机端下方再加一排常用入口 (目录 / 笔记 / 听书 / 自动 / 排版) -->
    <footer class="bar bottom" :class="{ hidden: !barsVisible }" @mouseenter="cancelBarsTimer">
      <div class="progress-row">
        <button class="icon-btn chapter-btn" :title="t('reader.prevChapter')" :aria-label="t('reader.prevChapter')" @click="gotoChapter(-1)">
          <svg viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><path fill="currentColor" d="M18.7 5.3a1 1 0 0 1 0 1.4L13.42 12l5.3 5.3a1 1 0 0 1-1.42 1.4l-6-6a1 1 0 0 1 0-1.4l6-6a1 1 0 0 1 1.42 0zM7 5a1 1 0 0 1 1 1v12a1 1 0 1 1-2 0V6a1 1 0 0 1 1-1z"/></svg>
          <span class="btn-text">{{ t('reader.prevChapter') }}</span>
        </button>
        <div class="slider-wrap">
          <input
            class="slider"
            type="range"
            min="0"
            max="1"
            step="0.0005"
            :value="slidePreview ? slidePreview.fraction : fraction"
            :aria-label="t('reader.progress')"
            :aria-valuetext="progressText"
            @input="onSlideInput"
            @change="onSlide"
            @blur="slidePreview = null"
          />
          <div
            v-if="slidePreview"
            class="slide-bubble"
            :style="{ left: `clamp(64px, ${slidePreview.fraction * 100}%, calc(100% - 64px))` }"
            aria-hidden="true"
          >
            <strong v-if="slidePreview.label">{{ slidePreview.label }}</strong>
            <span>{{ slidePreview.text }}</span>
          </div>
        </div>
        <button class="icon-btn chapter-btn" :title="t('reader.nextChapter')" :aria-label="t('reader.nextChapter')" @click="gotoChapter(1)">
          <svg viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><path fill="currentColor" d="M5.3 5.3a1 1 0 0 1 1.4 0l6 6a1 1 0 0 1 0 1.4l-6 6a1 1 0 0 1-1.4-1.4l5.29-5.3-5.3-5.3a1 1 0 0 1 0-1.4zM17 5a1 1 0 0 1 1 1v12a1 1 0 1 1-2 0V6a1 1 0 0 1 1-1z"/></svg>
          <span class="btn-text">{{ t('reader.nextChapter') }}</span>
        </button>
        <button
          class="percent progress-label"
          :class="{ active: jumpOpen }"
          :title="t('reader.jumpTo')"
          :aria-label="`${t('reader.jumpTo')} · ${progressText}`"
          :aria-expanded="jumpOpen"
          @click="toggleJump"
        >
          <template v-if="showPage">
            <b>{{ pageRangeText }}</b><span class="of">/{{ pageInfo!.total }}</span>
          </template>
          <span v-if="showPage && showPercent" class="sep" aria-hidden="true">·</span>
          <span v-if="showPercent" class="pct">{{ percentText }}</span>
        </button>
        <div v-if="epubHistoryCounts.back > 0 || epubHistoryCounts.forward > 0" class="history-nav-group" role="group" aria-label="阅读历史跳转">
          <button
            type="button"
            class="icon-btn history-nav-btn"
            :disabled="epubHistoryCounts.back === 0"
            title="回到上一个位置"
            aria-label="回到上一个位置"
            @click="goEpubBack"
          >↶</button>
          <button
            type="button"
            class="icon-btn history-nav-btn"
            :disabled="epubHistoryCounts.forward === 0"
            title="前进到下一个位置"
            aria-label="前进到下一个位置"
            @click="goEpubForward"
          >↷</button>
        </div>
      </div>
      <div v-if="chapterLabel || chapterEtaText" class="reader-footer-eta">
        <span v-if="chapterLabel" class="reader-footer-chapter">{{ chapterLabel }}</span>
        <span v-if="chapterEtaText" class="reader-footer-time">{{ chapterEtaText }}</span>
      </div>
    </footer>

    <!-- 书内搜索跳转后悬浮步进器，无需反复打开搜索抽屉 -->
    <div v-if="panel !== 'search' && searchResults.length && activeSearchIdx >= 0" class="search-stepper-bar card" role="region" aria-label="搜索结果步进">
      <button type="button" class="btn btn-sm" :title="t('reader.previousResult')" :aria-label="t('reader.previousResult')" @click="stepSearchHit(-1)">↑</button>
      <span class="search-stepper-count">{{ activeSearchIdx + 1 }} / {{ searchResults.length }}{{ searchTruncated ? '+' : '' }}</span>
      <button type="button" class="btn btn-sm" :title="t('reader.nextResult')" :aria-label="t('reader.nextResult')" @click="stepSearchHit(1)">↓</button>
      <button type="button" class="btn btn-sm" :title="t('common.close')" :aria-label="t('common.close')" @click="dismissSearchStepper">×</button>
    </div>

    <!-- 手机端面板为底部抽屉, 点遮罩收起 -->
    <div v-if="sheetOpen" class="sheet-scrim" aria-hidden="true" @click="closeOverlays" />

    <!-- 跳页: 输入页码或百分比 -->
    <div
      v-if="jumpOpen"
      ref="jumpPopEl"
      class="jump-pop card"
      role="dialog"
      :aria-label="t('reader.jumpTo')"
    >
      <form class="jump-form" @submit.prevent="confirmJump">
        <input
          ref="jumpInputEl"
          v-model="jumpText"
          class="input jump-input"
          inputmode="decimal"
          enterkeyhint="go"
          autocomplete="off"
          :placeholder="t('reader.jumpPlaceholder')"
          :aria-label="t('reader.jumpPlaceholder')"
          :aria-invalid="!!jumpError"
          @input="jumpError = ''"
          @keydown.enter="guardImeEnter"
          @keydown.esc.prevent="jumpOpen = false"
        />
        <span v-if="pageInfo" class="jump-total">/ {{ pageInfo.total }}</span>
        <button class="btn btn-primary btn-sm" type="submit">{{ t('reader.jumpGo') }}</button>
      </form>
      <p v-if="jumpError" class="jump-meta error" role="alert">{{ jumpError }}</p>
      <template v-else>
        <p v-if="jumpMeta" class="jump-meta">{{ jumpMeta }}</p>
        <p v-if="pageInfo && !fixedLayout" class="jump-hint">{{ t('reader.pageHint') }}</p>
      </template>
    </div>

    <!-- 跳转后一键回到原处 -->
    <button v-if="jumpBack && !slidePreview" class="jump-back" @click="goJumpBack">
      <svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M9.7 5.3a1 1 0 0 1 0 1.4L7.42 9H14a6 6 0 1 1 0 12h-3a1 1 0 1 1 0-2h3a4 4 0 0 0 0-8H7.41l2.3 2.3a1 1 0 0 1-1.42 1.4l-4-4a1 1 0 0 1 0-1.4l4-4a1 1 0 0 1 1.42 0z"/></svg>
      {{ jumpBack.label }}
    </button>

    <!-- 阅读模式: 自动翻页 / 打字机 -->
    <ReadingModePanel
      :presentation-suppressed="publicationBaseline"
      v-if="modes.panelOpen.value"
      :modes="modes"
      :progress="typewriterProgress"
      :auto-reading="autoReading && !autoPaused"
      :auto-scrolled="effectiveFlow === 'scrolled'"
      :tts-active="ttsState === 'playing'"
      v-model:auto-read-seconds="settings.autoReadSeconds"
      @start-auto="startAutoRead"
      @stop-auto="stopAutoRead"
      @open-tts="openTTSPanel"
      @open-typography="openTypography"
      @close="modes.closePanel()"
    >
      <template #top>
        <PagewiseCompanionToggle :dj="dj" @open-settings="router.push('/settings')" @open-outline="dj.openOutline()" @open-skim="dj.openSkim()" />
      </template>
    </ReadingModePanel>
    <ReadingModeMini
      :modes="modes"
      :bars-visible="barsVisible"
      :progress="typewriterProgress"
      :solid="effectiveFlow === 'scrolled'"
      :auto-state="autoReading ? (autoPaused ? 'paused' : 'running') : null"
      :auto-speed-text="t(autoSpeedKey(settings.autoReadSeconds))"
      @auto-toggle="autoPaused ? resumeAutoRead() : pauseAutoRead()"
      @auto-speed="adjustAutoSpeed"
      @auto-stop="stopAutoRead"
    />
    <ReadingModeLayer :modes="modes" :bars-visible="barsVisible" :suggest-eink="modes.einkSuggested.value" />
    <OnyxInkLayer
      :book-id="bookId"
      :page-key="`epub-s${currentSectionPos.index}-p${currentSectionPos.screen}`"
      :legacy-page-key="`epub-${pageInfo?.current ?? 1}`"
      v-model:enabled="scribbleEnabled"
      :modal-open="anyOverlayOpen() || !!selection"
      @semantic-gesture="handleEpubSemanticGesture"
    />

    <!-- 伴读: 首次同意 / 解释卡 / 章首要义 / 脉络 / 速读 / 状态 -->
    <BookEndRecommendationsDialog ref="endRecommendationsDialog" v-model="endRecommendationsOpen" :book-id="bookId" @navigate="navigateEndRecommendation" />
    <PagewiseCompanionConsent v-if="dj.consentOpen.value" :dj="dj" />
    <PagewiseCompanionCard v-if="dj.card.value" :dj="dj" @inspect="inspectPagewiseCompanionCard" />
    <PagewiseCompanionChapterCard v-if="dj.chapterCard.value" :dj="dj" />
    <PagewiseCompanionOutline v-if="dj.outlineOpen.value && (!wideReaderViewport || panel !== 'none')" :dj="dj" />
    <PagewiseCompanionSkim v-if="dj.skimOpen.value" :dj="dj" />
    <PagewiseCompanionStatus :dj="dj" @open-settings="router.push('/settings')" />

    <!-- E-Ink 脚注内联浮卡 (支持同文件与跨文件注释解析) -->
    <FootnoteCitationPopover
      :footnote="activeFootnotePopover"
      :language="settings.language === 'en' ? 'en' : 'zh'"
      @jump="jumpToFootnoteSource"
      @close="closeActiveFootnote"
    />

    <!-- E-Ink 插图 / 表格缩放模态框 -->
    <div v-if="epubMediaModal" class="epub-media-mask" role="dialog" aria-modal="true" :aria-label="settings.language === 'en' ? 'Media preview' : '图表缩放预览'" @click.self="epubMediaModal = null">
      <div class="epub-media-dialog card">
        <header class="epub-media-head">
          <div class="segmented" role="group" :aria-label="settings.language === 'en' ? 'Zoom level' : '缩放比例'">
            <button v-for="z in [1, 1.5, 2]" :key="z" type="button" :class="{ active: epubMediaModal.zoom === z }" :aria-pressed="epubMediaModal.zoom === z" @click="epubMediaModal.zoom = z">{{ Math.round(z * 100) }}%</button>
          </div>
          <button type="button" class="btn btn-sm btn-primary" :aria-label="t('common.close')" @click="epubMediaModal = null">{{ t('common.close') }}</button>
        </header>
        <div class="epub-media-scroll">
          <img
            v-if="epubMediaModal.kind === 'image' && epubMediaModal.src"
            :src="epubMediaModal.src"
            :alt="epubMediaModal.alt || ''"
            class="epub-media-img"
            :style="{ width: `${epubMediaModal.zoom * 100}%` }"
          />
          <div
            v-else-if="epubMediaModal.kind === 'table' && epubMediaModal.html"
            class="epub-media-table"
            :style="{ fontSize: `${Math.round(14 * epubMediaModal.zoom)}px` }"
            v-html="epubMediaModal.html"
          />
        </div>
      </div>
    </div>

    <div v-if="inspecting || sourceError" class="inspection-bar" role="status" @click.stop @pointerdown.stop>
      <span>{{ sourceError || t('reader.inspectionTemporary') }}</span>
      <template v-if="inspecting">
        <button class="btn btn-sm" :disabled="sourceNavigating" @click="returnFromInspection">{{ t('reader.returnToReading') }}</button>
        <button class="btn btn-sm" :disabled="sourceNavigating || !!sourceError" @click="continueFromInspection">{{ t('reader.continueHere') }}</button>
      </template>
      <button v-else class="btn btn-sm" @click="sourceError = ''">{{ t('common.close') }}</button>
    </div>

    <!-- 高亮选区浮条 (就近浮动式微型工具栏; 墨水屏固定双行几何避免重排闪屏) -->
    <div v-if="selection" ref="highlightBarRef" class="highlight-bar card" :class="{ 'highlight-bar--eink': modes.einkActive.value }" :style="highlightBarStyle">
      <p v-if="localDraftError" role="alert" style="flex-basis: 100%; margin: 0">{{ localDraftError }}</p>
      <div class="hl-row">
        <span class="hl-hint">{{ t('reader.highlight') }}</span>
        <button
          v-for="name in Object.keys(HIGHLIGHT_COLORS)"
          :key="name"
          type="button"
          class="hl-color"
          :style="annotationSwatchStyle(name as string, modes.einkActive.value)"
          :title="t(annotationLabelKey(name as string, modes.einkActive.value))"
          :aria-label="t(annotationLabelKey(name as string, modes.einkActive.value))"
          @click="addHighlight(name as string)"
        ><span>{{ t(annotationLabelKey(name as string, modes.einkActive.value)) }}</span></button>
        <button class="icon-btn" :title="t('common.cancel')" :aria-label="t('common.cancel')" @click="clearSelection"><svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M6.3 6.3a1 1 0 0 1 1.4 0L12 10.58l4.3-4.3a1 1 0 1 1 1.4 1.42L13.42 12l4.3 4.3a1 1 0 0 1-1.42 1.4L12 13.42l-4.3 4.3a1 1 0 0 1-1.4-1.42L10.58 12l-4.3-4.3a1 1 0 0 1 0-1.4z"/></svg></button>
      </div>
      <div class="hl-row">
        <button class="btn btn-sm" @click="addHighlight('yellow', true)"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M5 4h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H10l-4.3 3.4A1 1 0 0 1 4 19.6V6a2 2 0 0 1 1-2zm1 2v11.5L9.3 15H19V6H6zm2 2.5h8a1 1 0 1 1 0 2H8a1 1 0 1 1 0-2zm0 3h5a1 1 0 1 1 0 2H8a1 1 0 1 1 0-2z"/></svg>{{ t('reader.writeNote') }}</button>
        <button class="btn btn-sm" @click="aiExplainSelection"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M10 3a1 1 0 0 1 .95.68l1.3 3.9a3 3 0 0 0 1.9 1.9l3.9 1.3a1 1 0 0 1 0 1.9l-3.9 1.3a3 3 0 0 0-1.9 1.9l-1.3 3.9a1 1 0 0 1-1.9 0l-1.3-3.9a3 3 0 0 0-1.9-1.9l-3.9-1.3a1 1 0 0 1 0-1.9l3.9-1.3a3 3 0 0 0 1.9-1.9l1.3-3.9A1 1 0 0 1 10 3zm8-1a1 1 0 0 1 .95.68l.4 1.2.97.32a1 1 0 0 1 0 1.9l-.97.32-.4 1.2a1 1 0 0 1-1.9 0l-.4-1.2-.97-.32a1 1 0 0 1 0-1.9l.97-.32.4-1.2A1 1 0 0 1 18 2z"/></svg>{{ t('ai.explain') }}</button>
        <button v-if="hasNativeDictionary" class="btn btn-sm" @click="lookupSelectedDictionary">{{ settings.language === 'en' ? 'Dictionary' : '查词典' }}</button>
        <button class="btn btn-sm" @click="copySelectedText">{{ t('reader.copySelection') }}</button>
        <button v-if="dj.selectionKey.value" class="btn btn-sm" @click="dj.openKeyCard(); clearSelection()">{{ t('companion.why') }}</button>
        <button v-if="!fixedLayout" class="btn btn-sm" @click="listenFromSelection"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M12 3a7 7 0 0 0-7 7v1.1A3.5 3.5 0 0 0 3 14.5v2A3.5 3.5 0 0 0 6.5 20H8a1 1 0 0 0 1-1v-7a1 1 0 0 0-1-1h-.9A5 5 0 0 1 12 5a5 5 0 0 1 4.9 6H16a1 1 0 0 0-1 1v7a1 1 0 0 0 1 1h1.5a3.5 3.5 0 0 0 3.5-3.5v-2a3.5 3.5 0 0 0-2-3.16V10a7 7 0 0 0-7-7z"/></svg>{{ t('tts.listenFromSelection') }}</button>
        <button class="btn btn-sm" @click="selectSectionText">{{ t('reader.selectSection') }}</button>
      </div>
    </div>

    <!-- 标注详情 / 想法编辑浮层 -->
    <div v-if="activeAnnotation" class="annotation-pop card" role="dialog" :aria-label="t('reader.writeNote')">
      <p class="quote">{{ activeAnnotation.text }}</p>
      <div class="hl-row" style="margin-bottom: 8px">
        <button
          v-for="name in Object.keys(HIGHLIGHT_COLORS)"
          :key="name"
          type="button"
          class="hl-color"
          :class="{ active: activeAnnotation.color === name }"
          :style="annotationSwatchStyle(name as string, modes.einkActive.value)"
          :title="t(annotationLabelKey(name as string, modes.einkActive.value))"
          :aria-label="t(annotationLabelKey(name as string, modes.einkActive.value))"
          :aria-pressed="activeAnnotation.color === name"
          @click="changeActiveAnnotationColor(name as string)"
        ><span>{{ t(annotationLabelKey(name as string, modes.einkActive.value)) }}</span></button>
      </div>
      <p v-if="!activeAnnotation.id" class="draft-hint">{{ t('reader.ideaDraftHint') }}</p>
      <p v-if="annotationRecoveryNotice" class="draft-hint" role="status">{{ annotationRecoveryNotice }}</p>
      <textarea
        v-model="noteDraft"
        class="note-input"
        rows="3"
        :placeholder="t('reader.notePlaceholder')"
        :aria-label="t('reader.notePlaceholder')"
        :disabled="noteSaving"
        @input="captureNoteDraft"
      />
      <p v-if="localDraftError" role="alert">{{ localDraftError }}</p>
      <p v-if="noteWriteUnconfirmed" role="alert">{{ t('reader.noteSaveUnconfirmed') }}</p>
      <div class="pop-actions">
        <button v-if="activeAnnotation.id" class="btn btn-sm btn-danger" :disabled="noteSaving" @click="removeAnnotation(activeAnnotation)">{{ t('reader.deleteHighlight') }}</button>
        <button v-else class="btn btn-sm btn-danger" :disabled="noteSaving" @click="discardAnnotationDraft">{{ t('reader.discardIdeaDraft') }}</button>
        <button v-if="noteWriteUnconfirmed" class="btn btn-sm" :disabled="noteSaving" @click="inspectSavedNotes">{{ t('reader.inspectSavedNotes') }}</button>
        <span style="flex: 1" />
        <button class="btn btn-sm" :disabled="noteSaving" @click="closeAnnotation">{{ t('reader.closeIdeaEditor') }}</button>
        <button class="btn btn-sm btn-primary" :disabled="noteSaving" @click="saveNote">{{ t('reader.saveNote') }}</button>
      </div>
    </div>

    <!-- 听书迷你胶囊: 面板收起但会话未停止时显示 -->
    <div
      v-if="ttsMiniFloating"
      ref="miniEl"
      class="tts-mini card"
      :class="{ placed: !!miniPos }"
      :style="miniStyle"
      :title="t('tts.miniHint')"
      role="button"
      tabindex="0"
      :aria-label="t('tts.expandPanel')"
      @pointerdown="onMiniDown"
      @pointermove="onMiniMove"
      @pointerup="onMiniUp"
      @pointercancel="miniDrag = null"
      @dblclick="resetMiniPos"
      @keydown.enter.prevent="ttsPanel = true"
    >
      <span class="tts-mini-dot" :class="{ paused: ttsState === 'paused' }" />
      <span class="tts-mini-label">
        <template v-if="ttsBuffering">{{ t('tts.buffering') }}</template>
        <template v-else>{{ ttsState === 'playing' ? t('tts.reading') : t('tts.paused') }}<template v-if="listenEta"> · <span class="tts-mini-eta">{{ chapterEtaText }}</span></template></template>
      </span>
      <span v-if="settings.ttsRate !== 1" class="tts-mini-rate">{{ rateText(settings.ttsRate) }}</span>
      <!-- 定时: 一眼看到几点停; 点按打开面板更改或取消 -->
      <button
        v-if="sleepShort"
        class="tts-mini-sleep"
        :class="{ fading: sleepFading }"
        :title="t('tts.sleepChangeHint', { text: sleepText })"
        :aria-label="t('tts.sleepChangeHint', { text: sleepText })"
        @pointerdown.stop
        @click.stop="openTTSPanel"
      ><svg viewBox="0 0 24 24" width="12" height="12" aria-hidden="true"><path fill="currentColor" d="M12 4a8 8 0 1 1 0 16 8 8 0 0 1 0-16zm0 2a6 6 0 1 0 0 12 6 6 0 0 0 0-12zm0 1.5a1 1 0 0 1 1 1v3.09l2.2 1.27a1 1 0 0 1-1 1.73l-2.7-1.56A1 1 0 0 1 11 12V8.5a1 1 0 0 1 1-1z"/></svg>{{ sleepShort }}</button>
      <button
        class="tts-mini-btn"
        :title="ttsState === 'playing' ? t('common.pause') : t('common.resume')"
        :aria-label="ttsState === 'playing' ? t('common.pause') : t('common.resume')"
        @pointerdown.stop
        @click.stop="ttsState === 'playing' ? pauseTTS() : resumeTTS()"
      >
        <template v-if="ttsState === 'playing'"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8 5a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 8 5zm8 0a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 16 5z"/></svg></template>
        <template v-else><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8.5 5.2a1 1 0 0 1 1.02.03l9 5.95a1 1 0 0 1 0 1.66l-9 5.95A1 1 0 0 1 8 17.95V6.05a1 1 0 0 1 .5-.85z"/></svg></template>
      </button>
      <button v-if="listenDetached" class="tts-mini-btn" :title="t('tts.backToListening')" :aria-label="t('tts.backToListening')" @pointerdown.stop @click.stop="returnToListening"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M12 2a1 1 0 0 1 1 1v1.06A8 8 0 0 1 19.94 11H21a1 1 0 1 1 0 2h-1.06A8 8 0 0 1 13 19.94V21a1 1 0 1 1-2 0v-1.06A8 8 0 0 1 4.06 13H3a1 1 0 1 1 0-2h1.06A8 8 0 0 1 11 4.06V3a1 1 0 0 1 1-1zm0 4a6 6 0 1 0 0 12 6 6 0 0 0 0-12zm0 3a3 3 0 1 1 0 6 3 3 0 0 1 0-6z"/></svg></button>
      <button class="tts-mini-btn" :title="t('common.stop')" :aria-label="t('common.stop')" @pointerdown.stop @click.stop="stopTTS()"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><rect x="6.5" y="6.5" width="11" height="11" rx="2" fill="currentColor"/></svg></button>
    </div>

    <!-- 听书面板 -->
    <div v-if="ttsPanel" class="tts-panel card" role="dialog" :aria-label="t('tts.title')">
      <div class="tts-head">
        <strong>{{ t('tts.title') }}</strong>
        <span v-if="ttsBuffering" class="tts-buffering">{{ t('tts.buffering') }}</span>
        <!-- 定时开着: 「23:40 停止」, 点一下取消 -->
        <button
          v-if="sleepText"
          type="button"
          class="tts-sleep-badge"
          :class="{ fading: sleepFading }"
          :title="t('tts.sleepCancel')"
          :aria-label="`${sleepText}，${t('tts.sleepCancel')}`"
          @click="cancelSleep"
        ><svg viewBox="0 0 24 24" width="12" height="12" aria-hidden="true"><path fill="currentColor" d="M12 4a8 8 0 1 1 0 16 8 8 0 0 1 0-16zm0 2a6 6 0 1 0 0 12 6 6 0 0 0 0-12zm0 1.5a1 1 0 0 1 1 1v3.09l2.2 1.27a1 1 0 0 1-1 1.73l-2.7-1.56A1 1 0 0 1 11 12V8.5a1 1 0 0 1 1-1z"/></svg>{{ sleepText }}<svg class="tts-sleep-x" viewBox="0 0 24 24" width="10" height="10" aria-hidden="true"><path fill="currentColor" d="M6.7 5.3 12 10.6l5.3-5.3a1 1 0 1 1 1.4 1.4L13.4 12l5.3 5.3a1 1 0 0 1-1.4 1.4L12 13.4l-5.3 5.3a1 1 0 0 1-1.4-1.4l5.3-5.3-5.3-5.3a1 1 0 0 1 1.4-1.4z"/></svg></button>
        <span style="flex: 1" />
        <button v-if="ttsState !== 'stopped'" class="btn btn-sm" @click="stopTTS"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><rect x="6.5" y="6.5" width="11" height="11" rx="2" fill="currentColor"/></svg>{{ t('common.stop') }}</button>
        <button class="icon-btn" :title="t('tts.collapseHint')" :aria-label="t('tts.collapse')" @click="ttsPanel = false"><svg viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><path fill="currentColor" d="M5.3 8.3a1 1 0 0 1 1.4 0L12 13.6l5.3-5.3a1 1 0 1 1 1.4 1.4l-6 6a1 1 0 0 1-1.4 0l-6-6a1 1 0 0 1 0-1.4z"/></svg></button>
      </div>
      <!-- 听到哪了、还要多久 -->
      <div v-if="listenEta" class="tts-progress">
        <div class="tts-progress-head">
          <span class="tts-progress-chapter">{{ chapterLabel || meta?.title }}</span>
          <span class="tts-progress-eta">{{ chapterEtaText }}</span>
        </div>
        <div
          class="tts-progress-track"
          role="progressbar"
          aria-valuemin="0"
          aria-valuemax="100"
          :aria-valuenow="Math.round((chapterProgress ?? fraction) * 100)"
          :aria-label="chapterProgress != null ? t('tts.chapterProgress') : t('reader.progress')"
        >
          <span :style="{ transform: `scaleX(${(chapterProgress ?? fraction)})` }" />
        </div>
        <div class="tts-progress-sub">
          <span>{{ chapterFinishText }}</span>
          <span :title="bookFinishText">{{ t('tts.bookSummary', { pct: percentText, time: listenEta ? humanTime(listenEta.book) : '' }) }}</span>
        </div>
        <p v-if="!pace.samples" class="tts-progress-hint">{{ t('tts.etaLearning') }}</p>
      </div>

      <!-- 离线合成跟不上: 推荐在线语音 -->
      <div v-if="localTooSlow && settings.ttsEngine === 'local'" class="tts-notice">
        <span class="tts-notice-text">{{ t('tts.localSlow') }}</span>
        <button class="btn btn-sm btn-primary" @click="switchToOnline">{{ t('tts.switchToOnline') }}</button>
      </div>
      <!-- 朗读中翻到了别处 -->
      <div v-if="listenDetached && ttsState !== 'stopped'" class="tts-notice">
        <span class="tts-notice-text">{{ t('tts.detached') }}</span>
        <button class="btn btn-sm" @click="returnToListening"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M12 2a1 1 0 0 1 1 1v1.06A8 8 0 0 1 19.94 11H21a1 1 0 1 1 0 2h-1.06A8 8 0 0 1 13 19.94V21a1 1 0 1 1-2 0v-1.06A8 8 0 0 1 4.06 13H3a1 1 0 1 1 0-2h1.06A8 8 0 0 1 11 4.06V3a1 1 0 0 1 1-1zm0 4a6 6 0 1 0 0 12 6 6 0 0 0 0-12zm0 3a3 3 0 1 1 0 6 3 3 0 0 1 0-6z"/></svg>{{ t('tts.backToListening') }}</button>
        <button class="btn btn-sm btn-primary" @click="listenFromHere">{{ t('tts.listenFromHere') }}</button>
      </div>
      <!-- 当前原生会话使用原生断点，不用过期的前台 CFI 覆盖它。 -->
      <div v-else-if="ttsState === 'stopped' && nativeListening?.committed && nativeListening.owner === bookId" class="tts-notice">
        <span class="tts-notice-text"><strong>{{ t(nativeListening.index >= nativeListening.count ? 'tts.bookFinished' : 'tts.nativeBookmark') }}</strong><span class="tts-snippet">{{ nativeListening.text.slice(0, 28) }}</span></span>
        <button v-if="nativeListening.index < nativeListening.count" class="btn btn-sm btn-primary" @click="startTTS('bookmark')">{{ t('tts.resumeListening') }}</button>
      </div>
      <!-- 旧引擎的前台断点 -->
      <div v-else-if="ttsState === 'stopped' && listenBookmark && !bookmarkOnPage" class="tts-notice">
        <span class="tts-notice-text">
          <strong>{{ t('tts.lastListened') }}</strong> {{ listenBookmark.chapter }} · {{ bookmarkAgo }}
          <span class="tts-snippet">「{{ listenBookmark.snippet }}…」</span>
        </span>
        <button class="btn btn-sm btn-primary" @click="startTTS('bookmark')">{{ t('tts.resumeListening') }}</button>
      </div>

      <!-- 走带: 上一段 / 上一句 / 播放 / 下一句 / 下一段 -->
      <div class="tts-transport">
        <button class="tts-skip" :disabled="ttsState === 'stopped' || nativePreparing" :title="t('tts.prevParagraph')" @click="skipListen('paragraph', -1)"><svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true"><path fill="currentColor" d="M6 5a1 1 0 0 1 1 1v12a1 1 0 1 1-2 0V6a1 1 0 0 1 1-1zm12.4.62v12.76a.8.8 0 0 1-1.22.68l-8.3-5.13a1.08 1.08 0 0 1 0-1.86l8.3-5.13a.8.8 0 0 1 1.22.68z"/></svg><span>{{ t('tts.prevParagraph') }}</span></button>
        <button class="tts-skip" :disabled="ttsState === 'stopped' || nativePreparing" :title="t('tts.prevSentence')" @click="skipListen('sentence', -1)"><svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true"><path fill="currentColor" d="M11 6.6v10.8a.8.8 0 0 1-1.28.64l-6.9-5.4a.8.8 0 0 1 0-1.28l6.9-5.4A.8.8 0 0 1 11 6.6zm9.5 0v10.8a.8.8 0 0 1-1.28.64l-6.9-5.4a.8.8 0 0 1 0-1.28l6.9-5.4a.8.8 0 0 1 1.28.64z"/></svg><span>{{ t('tts.prevSentence') }}</span></button>
        <button
          class="tts-play"
          :title="ttsState === 'playing' ? t('common.pause') : ttsState === 'paused' ? t('common.resume') : t('tts.startReading')"
          :aria-label="ttsState === 'playing' ? t('common.pause') : ttsState === 'paused' ? t('common.resume') : t('tts.startReading')"
          @click="ttsState === 'playing' ? pauseTTS() : ttsState === 'paused' ? resumeTTS() : startTTS()"
        >
          <template v-if="ttsState === 'playing'"><svg viewBox="0 0 24 24" width="26" height="26" aria-hidden="true"><path fill="currentColor" d="M8 5a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 8 5zm8 0a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 16 5z"/></svg></template>
          <template v-else><svg viewBox="0 0 24 24" width="26" height="26" aria-hidden="true"><path fill="currentColor" d="M8.5 5.2a1 1 0 0 1 1.02.03l9 5.95a1 1 0 0 1 0 1.66l-9 5.95A1 1 0 0 1 8 17.95V6.05a1 1 0 0 1 .5-.85z"/></svg></template>
        </button>
        <button class="tts-skip" :disabled="ttsState === 'stopped' || nativePreparing" :title="t('tts.nextSentence')" @click="skipListen('sentence', 1)"><svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true"><path fill="currentColor" d="M13 6.6v10.8a.8.8 0 0 0 1.28.64l6.9-5.4a.8.8 0 0 0 0-1.28l-6.9-5.4A.8.8 0 0 0 13 6.6zm-9.5 0v10.8a.8.8 0 0 0 1.28.64l6.9-5.4a.8.8 0 0 0 0-1.28l-6.9-5.4A.8.8 0 0 0 3.5 6.6z"/></svg><span>{{ t('tts.nextSentence') }}</span></button>
        <button class="tts-skip" :disabled="ttsState === 'stopped' || nativePreparing" :title="t('tts.nextParagraph')" @click="skipListen('paragraph', 1)"><svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true"><path fill="currentColor" d="M18 5a1 1 0 0 1 1 1v12a1 1 0 1 1-2 0V6a1 1 0 0 1 1-1zM5.6 5.62v12.76a.8.8 0 0 0 1.22.68l8.3-5.13a1.08 1.08 0 0 0 0-1.86l-8.3-5.13a.8.8 0 0 0-1.22.68z"/></svg><span>{{ t('tts.nextParagraph') }}</span></button>
      </div>
      <p v-if="ttsState === 'stopped'" class="tts-start-hint">
        {{ bookmarkOnPage ? t('tts.startFromBookmark') : t('tts.startFromPage') }} · {{ t('tts.selectHint') }}
      </p>

      <div class="tts-row tts-rate-row">
        <label>{{ t('tts.rate') }}</label>
        <LevelSlider v-model="settings.ttsRate" :min="TTS_RATE_MIN" :max="TTS_RATE_MAX" :step="0.05" :stops="rateStops" :label="t('tts.rate')" />
        <span class="tts-value">{{ rateText(settings.ttsRate) }}</span>
      </div>
      <div class="tts-row tts-row-stacked">
        <label>{{ t('tts.sleep') }}</label>
        <div class="seg">
          <button v-for="c in SLEEP_CHOICES" :key="c.mode" :class="{ active: sleepMode === c.mode && (c.mode !== 0 || !sleepAt) }" @click="setSleep(c.mode)">{{ t(c.mode === 'chapter' && settings.ttsEngine === 'system' && isNativeSystemTts() ? 'tts.sleepNativeSection' : c.key) }}</button>
        </div>
      </div>
      <div v-if="edgeAvailable()" class="tts-row">
        <label>{{ t('tts.engine') }}</label>
        <div class="seg" style="flex: 1">
          <button :class="{ active: settings.ttsEngine === 'edge' }" @click="settings.ttsEngine = 'edge'; resetEdgeFailure()">{{ t('tts.engineEdge') }}</button>
          <button v-if="localTtsAvailable()" :class="{ active: settings.ttsEngine === 'local' }" :title="t('tts.engineLocalTitle')" @click="settings.ttsEngine = 'local'; resetEdgeFailure(); refreshLocalStatus()">{{ t('tts.engineLocal') }}</button>
          <button v-if="systemTts.available" :class="{ active: settings.ttsEngine === 'system' }" @click="settings.ttsEngine = 'system'">{{ t('tts.engineSystem') }}</button>
        </div>
      </div>
      <div v-if="edgeAvailable() && settings.ttsEngine === 'edge'" class="tts-row">
        <label>{{ t('tts.voice') }}</label>
        <select v-model="settings.edgeVoice" class="input" :aria-label="t('tts.voice')">
          <option v-for="v in EDGE_VOICES" :key="v.id" :value="v.id">{{ v.label }}</option>
        </select>
      </div>
      <div v-else-if="localTtsAvailable() && edgeAvailable() && settings.ttsEngine === 'local'" class="tts-row">
        <label>{{ t('tts.voice') }}</label>
        <template v-if="localInstalled">
          <select v-model.number="settings.localVoiceId" class="input" :aria-label="t('tts.voice')">
            <option v-for="v in KOKORO_VOICES" :key="v.sid" :value="v.sid">{{ kokoroVoiceLabel(v, settings.language === 'en' ? 'en' : 'zh') }}{{ v.sid === DEFAULT_KOKORO_SID ? t('tts.voiceDefault') : '' }}</option>
          </select>
          <button class="btn btn-sm" :disabled="ttsState !== 'stopped'" @click="auditionLocal">{{ t('tts.audition') }}</button>
        </template>
        <LocalTtsPack v-else />
      </div>
      <div v-else class="tts-row">
        <label>{{ t('tts.voice') }}</label>
        <p v-if="nativeListening && settings.ttsEngine === 'system'" class="tts-hint">{{ t(nativeListening.committed && nativeListening.index >= nativeListening.count ? 'tts.bookFinished' : nativeListening.committed ? 'tts.nativePrepared' : 'tts.nativePreparing', { count: nativeListening.count }) }}</p>
        <select v-if="isNativeSystemTts()" v-model="settings.ttsVoice" class="input" :aria-label="t('tts.voice')">
          <option value="">{{ t('tts.autoVoice') }}</option>
          <option v-for="v in nativeVoiceOptions" :key="v.name" :value="v.name">{{ v.label }}</option>
        </select>
        <select v-else v-model="settings.ttsVoice" class="input" :aria-label="t('tts.voice')">
          <option value="">{{ t('tts.autoVoice') }}</option>
          <option v-for="v in ttsVoices" :key="v.name" :value="v.name">{{ v.name }} ({{ v.lang }})</option>
        </select>
      </div>
      <p class="tts-hint">{{ ttsHint }}</p>
    </div>

    <!-- 侧栏面板已移入 reader-stage -->

    <!-- 排版面板: 静态的外观与版式值只在这里调 (docs/reader-panels.md) -->
    <TypographyPanel
      v-if="settingsOpen"
      :modes="modes"
      :effective-flow="effectiveFlow"
      :fixed-layout="fixedLayout"
      :portrait-locked="readerLayout.portraitLocked"
      :focus="typoFocus"
      :book-id="bookId"
      :book-language="bookTypographyContext.language"
      :context="bookTypographyContext"
      :book-title="meta?.title"
      :initial-typography="effectiveTypography"
      :apply-typography="applyTypography"
      @close="settingsOpen = false"
      @open-modes="settingsOpen = false; modes.openPanel()"
    />
    <div v-if="!barsVisible && !loading && !error && !modes.progressActive.value" class="epub-edge-progress" aria-hidden="true">
      <span :style="{ transform: `scaleX(${Math.max(0, Math.min(1, fraction))})` }" />
    </div>
  </div>
</template>

<style scoped>
.typography-loading { visibility: hidden; }
.typography-font-warning { position: absolute; top: calc(56px + var(--safe-top)); left: 12px; right: 12px; z-index: 16; background: var(--card); color: var(--text); border: 1px solid var(--border); padding: 8px; font-size: 12px; pointer-events: none; }
.reader {
  /* 底栏高度: 浮层 (自动阅读 / 听书胶囊) 在工具栏显示时让到它上方 */
  --footer-h: 64px;
  --safe-top: var(--lr-safe-top);
  --safe-bottom: var(--lr-safe-bottom);
  position: relative;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.bar {
  position: absolute;
  left: 0;
  right: 0;
  z-index: 20;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px max(14px, var(--lr-safe-right)) 8px max(14px, var(--lr-safe-left));
  background: var(--card);
  border-bottom: 1px solid var(--border);
  transition: transform 0.25s, opacity 0.25s;
  color: var(--text);
}
/* 全屏时的悬浮退出按钮: 平时低调, 悬停清晰 */
.fs-exit {
  position: absolute;
  top: 12px;
  right: 12px;
  z-index: 12;
  min-width: 48px;
  min-height: 48px;
  width: 48px;
  height: 48px;
  border: 1px solid var(--eink-solid-black, #000000);
  border-radius: var(--radius, 2px);
  background: var(--eink-surface-pure, #ffffff);
  color: var(--eink-text-primary, #000000);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.fs-exit:hover {
  opacity: 1;
  color: var(--text);
}
/* 工具栏隐藏时的边缘呼出热区: 扩大至 60px 并置顶, 触屏与墨水屏轻点即呼出 */
.bar-peek {
  position: absolute;
  left: 0;
  right: 0;
  height: 60px;
  z-index: 18;
  cursor: pointer;
}
.bar-peek.top {
  top: 0;
}
.bar-peek.bottom {
  bottom: 0;
}
.bar.top {
  top: 0;
  padding-top: calc(8px + var(--safe-top));
}
.bar.bottom {
  bottom: 0;
  top: auto;
  flex-direction: column;
  align-items: stretch;
  gap: 2px;
  padding-top: 6px;
  padding-bottom: calc(6px + var(--safe-bottom));
  border-bottom: none;
  border-top: 1px solid var(--border);
}
.progress-row {
  display: flex;
  align-items: center;
  gap: 6px;
}
/* 手机端底部入口, 桌面端这些都在顶栏 */
.dock {
  display: none;
}
.book-title {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: baseline;
  gap: 10px;
  overflow: hidden;
}
.book-title strong {
  font-size: 14px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.chapter {
  font-size: 12px;
  color: var(--text-3);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.bar-actions {
  display: flex;
  gap: 4px;
}
.icon-btn {
  min-height: 48px;
  min-width: 48px;
  width: auto;
  border: none;
  background: none;
  border-radius: 6px;
  color: var(--text);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 0 10px;
  font-size: 14px;
  font-weight: 500;
  cursor: pointer;
}
.btn-text {
  font-size: 14px;
  white-space: nowrap;
}
.reader-action-btn {
  position: relative;
  flex-direction: column;
  gap: 4px;
  min-width: 56px;
  min-height: 64px;
  padding: 6px 8px;
}
.reader-action-btn .btn-text {
  font-size: 13px;
  line-height: 1.5;
  white-space: normal;
  text-align: center;
}
.reader-action-btn.auto-on::after {
  content: '';
  position: absolute;
  bottom: 0;
  left: 50%;
  width: 24px;
  height: 3px;
  transform: translateX(-50%);
  background: var(--text);
}
.reader-action-btn:focus-visible,
.dock button:focus-visible {
  outline: 2px solid var(--text);
  outline-offset: -2px;
  box-shadow: none;
}
.reader-more-wrap {
  position: relative;
  display: inline-flex;
}
.reader-more-menu {
  position: absolute;
  top: calc(100% + 4px);
  right: 0;
  min-width: 160px;
  padding: 4px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  z-index: 120;
  border: 1px solid var(--border);
  box-shadow: var(--shadow-md);
  border-radius: var(--radius);
  background: var(--card);
}
.reader-more-item {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 48px;
  padding: 0 12px;
  border: none;
  background: none;
  border-radius: var(--radius-sm);
  color: var(--text);
  font-size: 14px;
  cursor: pointer;
  text-align: left;
  width: 100%;
}
.reader-more-item:hover, .reader-more-item:focus-visible {
  background: var(--surface-2);
  outline: none;
}
.eink-quick-strip {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  overflow-x: auto;
  scrollbar-width: none;
  gap: var(--eink-hit-gap-min, 8px);
  padding: 2px 8px;
  border-top: 1px solid var(--border);
  background: var(--card);
  flex-basis: 100%;
}
.eink-quick-strip::-webkit-scrollbar {
  display: none;
}
.eink-quick-btn {
  flex: 0 0 auto;
  min-width: var(--eink-hit-target-min, 48px);
  min-height: var(--eink-hit-target-min, 48px);
  padding: 4px 10px;
  border: none;
  background: transparent;
  color: var(--text);
  font-size: 13px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
}
.eink-quick-btn.active {
  background: var(--text);
  color: var(--bg);
  font-weight: 600;
}
.eink-font-readout {
  flex: 0 0 auto;
  min-width: 24px;
  text-align: center;
  font-size: 13px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  color: var(--text-2);
}
.eink-quick-sep {
  flex: 0 0 auto;
  width: 1px;
  height: 18px;
  margin: 0 4px;
  background: var(--border);
}
.eink-light-popover {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border-top: 1px solid var(--border);
  flex-basis: 100%;
  box-shadow: none;
}
.eink-light-presets {
  display: inline-flex;
  border: 1px solid var(--text);
}
.eink-light-presets button {
  min-height: 36px;
  padding: 0 10px;
  border: none;
  border-right: 1px solid var(--border);
  background: transparent;
  color: var(--text);
  font-size: 12.5px;
}
.eink-light-presets button:last-child {
  border-right: none;
}
.eink-light-steppers {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
}
.eink-light-label,
.eink-light-pct {
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
  color: var(--text-2);
}
.eink-light-pct {
  min-width: 34px;
  text-align: right;
  font-weight: 600;
  color: var(--text);
}
.eink-light-gauge {
  display: inline-block;
  width: 56px;
  height: 6px;
  border: 1px solid var(--text);
  background: var(--bg);
}
.eink-light-gauge > span {
  display: block;
  height: 100%;
  background: var(--text);
}
.hl-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  width: 100%;
}
.hl-color.active {
  outline: 2px solid currentColor;
  outline-offset: 2px;
}
.reader-more-item:focus-visible { outline: 2px solid var(--brand); outline-offset: -2px; }
.reader-more-item.auto-on {
  color: var(--text);
  font-weight: 700;
}
.icon-btn:hover {
  background: var(--bg);
  color: var(--text);
}
.inspection-bar {
  position: absolute;
  z-index: 65;
  left: 12px;
  right: 12px;
  bottom: calc(60px + var(--safe-bottom));
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  padding: 12px;
  border: 1px solid var(--text);
  background: var(--card);
  color: var(--text);
}
.inspection-bar .btn:focus-visible { outline: 2px solid var(--text); outline-offset: 2px; }
.analysis-scope { padding: 8px 14px; margin: 4px 0 8px; border-top: 1px solid var(--border); color: var(--text-2); font-size: 12px; line-height: 1.55; }
.ai-quick-prompts { display: flex; flex-direction: column; gap: 8px; padding: 4px 12px 16px; }
.ai-quick-chip { justify-content: flex-start; text-align: left; padding: 10px 14px; height: auto; min-height: 42px; border: 1px solid var(--text); border-radius: 0; font-size: 14px; font-weight: 500; background: var(--card); color: var(--text); }
.ai-quick-chip:active { background: var(--text); color: var(--card); }
/* 正文让出状态栏 / 手势条 / 横屏刘海; 阅读背景仍铺满整屏 */
.reader-stage {
  position: relative;
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: row;
  overflow: hidden;
}
.content {
  flex: 1;
  min-width: 0;
  height: 100%;
  padding: var(--safe-top) var(--lr-safe-right) calc(var(--safe-bottom) + var(--pw-extra-bottom, 0px)) var(--lr-safe-left);
}
.state {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  gap: 14px;
  align-items: center;
  justify-content: center;
  color: var(--text-3);
}
.nav {
  position: absolute;
  top: 50%;
  transform: translateY(-50%);
  z-index: 5;
  width: 40px;
  height: 72px;
  border: none;
  border-radius: 10px;
  background: transparent;
  color: transparent;
  transition: all 0.2s;
}
.reader:hover .nav {
  color: var(--text-3);
}
.nav:hover {
  background: rgba(29, 33, 41, 0.08);
  color: var(--text) !important;
}
.nav.prev {
  left: 6px;
}
.nav.next {
  right: 6px;
}
/* 竖屏滚动: 左右留白很窄, 侧边翻页钮会压住正文边缘、抢走点按; 上下滑 / 滚轮即可, 收起 */
.reader.portrait-scroll .nav {
  display: none;
}
.slider {
  flex: 1;
  accent-color: var(--brand);
}
/* 底栏进度: 页码为主、百分比为辅; 整块可点开跳页 */
.progress-label {
  flex-shrink: 0;
  display: inline-flex;
  align-items: baseline;
  justify-content: flex-end;
  gap: 3px;
  min-width: 48px;
  min-height: 48px;
  padding: 8px;
  border: none;
  border-radius: var(--radius-pill);
  background: none;
  color: var(--text-3);
  font-size: 12px;
  line-height: 1.3;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}
.progress-label b {
  color: var(--text);
  font-size: 13px;
  font-weight: 600;
}
.progress-label .sep {
  margin: 0 2px;
}
.progress-label:hover,
.progress-label.active {
  background: var(--brand-soft);
  color: var(--brand);
}
.progress-label:hover b,
.progress-label.active b {
  color: var(--brand);
}
.progress-label:focus-visible {
  outline: 2px solid var(--brand);
  outline-offset: 1px;
}
.slider-wrap {
  flex: 1;
  min-width: 0;
  position: relative;
  display: flex;
  align-items: center;
}
.slider-wrap .slider {
  width: 100%;
}
/* 拖动进度条时的落点预览 */
.slide-bubble {
  position: absolute;
  bottom: calc(100% + 10px);
  transform: translateX(-50%);
  z-index: 2;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  max-width: 220px;
  padding: 6px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  background: var(--card);
  box-shadow: var(--shadow-md);
  color: var(--text-2);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
  pointer-events: none;
}
.slide-bubble strong {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  color: var(--text);
  font-size: 13px;
  font-weight: 600;
}
.jump-pop {
  position: absolute;
  right: max(14px, var(--lr-safe-right));
  bottom: calc(var(--footer-h) + 8px + var(--safe-bottom));
  z-index: 20;
  width: 300px;
  padding: 12px;
  box-shadow: var(--shadow-lg);
}
.jump-form {
  display: flex;
  align-items: center;
  gap: 8px;
}
.jump-input {
  flex: 1;
  min-width: 0;
  font-variant-numeric: tabular-nums;
}
.jump-total {
  flex-shrink: 0;
  color: var(--text-3);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.jump-meta {
  margin: 8px 0 0;
  color: var(--text-2);
  font-size: 12px;
}
.jump-meta.error {
  color: var(--danger);
}
.jump-hint {
  margin: 2px 0 0;
  color: var(--text-3);
  font-size: 11px;
}
.jump-back {
  position: absolute;
  left: max(14px, var(--lr-safe-left));
  bottom: calc(var(--footer-h) + 12px + var(--safe-bottom));
  z-index: 19;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 48px;
  padding: 0 16px 0 12px;
  border: 1.5px solid var(--border-strong);
  border-radius: var(--radius-pill);
  background: var(--card);
  box-shadow: var(--shadow-md);
  color: var(--brand);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.reader:not(.bars-on) .jump-back {
  bottom: calc(16px + var(--safe-bottom));
}
.jump-back:hover {
  background: var(--brand-light);
}
.icon-btn.auto-on {
  color: var(--text);
  font-weight: 700;
}
.highlight-bar {
  width: max-content;
  max-width: calc(100% - 24px);
  flex-wrap: wrap;
  position: absolute;
  top: calc(56px + var(--safe-top));
  left: 50%;
  transform: translateX(-50%);
  z-index: 20;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
}
.hl-hint {
  font-size: 13px;
  color: var(--text-2);
}
.hl-color {
  min-width: 48px;
  min-height: 48px;
  padding: 4px 8px;
  border-radius: 6px;
  border: 1px solid var(--text-2);
}
.hl-color span {
  padding: 2px 4px;
  color: var(--text);
  background: var(--card);
  white-space: nowrap;
}
.highlight-bar .btn,
.annotation-pop .btn {
  min-width: 48px;
  min-height: 48px;
}
.draft-hint {
  margin-bottom: 8px;
  font-size: 13px;
  line-height: 1.5;
  color: var(--text-2);
}
.annotation-pop {
  position: absolute;
  bottom: calc(60px + var(--safe-bottom));
  left: 50%;
  transform: translateX(-50%);
  z-index: 20;
  width: min(420px, calc(100% - 40px));
  padding: 14px 16px;
}
.quote {
  font-size: 13px;
  color: var(--text-2);
  max-height: 80px;
  overflow: auto;
  border-left: 3px solid var(--brand);
  padding-left: 10px;
  margin-bottom: 10px;
}
.pop-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  justify-content: flex-end;
}
.panel {
  position: relative;
  flex: 0 0 min(380px, 40%);
  width: min(380px, 40%);
  min-width: 280px;
  min-height: 0;
  height: 100%;
  z-index: 15;
  padding: 18px 20px;
  border-radius: 0;
  border-top: none;
  border-bottom: none;
  border-right: none;
  border-left: 2px solid var(--border-strong);
  display: flex;
  flex-direction: column;
}
.reader.bars-on .panel {
  padding-top: calc(12px + 68px + var(--safe-top));
  padding-bottom: calc(12px + var(--footer-h) + var(--safe-bottom));
}
@media (max-width: 1023px) {
  .reader.bars-on .panel {
    padding-top: calc(12px + 124px + var(--safe-top));
  }
}
@media (max-width: 767px) {
  .reader-stage {
    display: block;
  }
  .panel {
    position: absolute;
    top: auto;
    left: 0;
    right: 0;
    bottom: 0;
    width: auto;
    min-width: 0;
    height: 52%;
    max-height: 70%;
    border-left: none;
    border-top: 2px solid var(--border-strong);
    padding: 18px max(16px, var(--lr-safe-right)) calc(16px + var(--safe-bottom)) max(16px, var(--lr-safe-left));
  }
  .reader.bars-on .panel {
    padding-top: 18px;
    padding-bottom: calc(16px + var(--footer-h) + var(--safe-bottom));
  }
}
.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 12px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--border);
}
.panel-head h3 {
  margin-bottom: 0;
  flex: 1;
  min-width: 0;
}
.panel-close-btn {
  min-width: 44px;
  min-height: 44px;
  padding: 0;
  font-size: 20px;
  line-height: 1;
  color: var(--text-2);
}
.panel h3 {
  font-family: var(--font-serif);
  font-size: 18px;
  font-weight: 700;
  margin-bottom: 12px;
}
.panel-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
}
.panel > button,
.panel .input {
  min-height: 48px;
  flex-shrink: 0;
}
.panel-empty {
  color: var(--text-2);
  font-size: 15px;
  padding: 24px 0;
  text-align: center;
}
.panel-tip {
  font-size: 12px;
  color: var(--text-3);
  margin-bottom: 8px;
}
.anno-item {
  display: flex;
  gap: 10px;
  padding: 12px 6px;
  border-bottom: 1px solid var(--border);
  cursor: pointer;
  align-items: flex-start;
}
.anno-item:hover {
  background: var(--surface-2);
}
.anno-dot {
  flex-shrink: 0;
  font-size: 11px;
  padding: 2px 6px;
  border: 1px solid var(--border-strong);
  margin-top: 2px;
}
.anno-dot:empty {
  width: 10px;
  height: 10px;
  padding: 0;
  border-radius: 50%;
  border: none;
  margin-top: 4px;
}
.anno-body {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.anno-text {
  font-size: 13px;
  color: var(--text-2);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.anno-note {
  font-size: 12px;
  color: var(--text);
  background: var(--bg);
  border-radius: 6px;
  padding: 6px 8px;
}
.anno-del {
  min-width: 48px;
  min-height: 48px;
  font-size: 12px;
  flex-shrink: 0;
  opacity: 1;
}
.dj-docked-panel {
  padding: 0;
}
.dj-docked-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 14px;
  border-bottom: 1.5px solid var(--border-strong);
}
.dj-docked-bar .btn {
  min-height: 48px;
}
.epub-footnote-pop {
  position: absolute;
  left: 50%;
  bottom: calc(var(--footer-h) + 16px + var(--safe-bottom));
  transform: translateX(-50%);
  z-index: 28;
  width: min(520px, calc(100% - 24px));
  max-height: 55vh;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 16px;
  border: 2px solid var(--border-strong);
  background: var(--card);
  color: var(--text);
}
.bilingual-squeeze-banner {
  position: relative;
  z-index: 12;
  padding: 4px 12px;
  font-size: 12px;
  border-bottom: 1px solid var(--border);
  background: var(--card);
  color: var(--text-2);
  text-align: center;
}
.catchup-strip {
  position: relative;
  z-index: 13;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 12px;
  border-bottom: 1px solid var(--border-strong);
  background: var(--card);
  color: var(--text);
}
.catchup-strip-btn {
  background: transparent;
  border: none;
  color: var(--text);
  font-size: 13px;
  font-weight: 700;
  min-height: 40px;
  text-align: left;
  cursor: pointer;
}
.catchup-strip-body {
  width: 100%;
  margin: 4px 0 2px;
  font-size: 13px;
  line-height: 1.5;
  color: var(--text-2);
}
.ai-cite-jump {
  font-weight: 700;
  border: 1px solid var(--border-strong);
}
.reader-ai-privacy-row {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 8px;
}
.reader-privacy-pill {
  align-self: flex-start;
  min-height: 36px;
  border: 2px solid var(--border-strong);
  font-weight: 700;
}
.reader-privacy-options {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.ai-reply-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
.epub-footnote-text {
  margin: 0 0 12px;
  font-size: 14px;
  line-height: 1.7;
  color: var(--text);
  overflow-wrap: anywhere;
}
.epub-footnote-pop .btn {
  min-width: 48px;
  min-height: 48px;
}
.epub-media-mask {
  position: fixed;
  inset: 0;
  z-index: 60;
  display: grid;
  place-items: center;
  padding: 16px;
  background: var(--bg);
}
.epub-media-dialog {
  width: min(92vw, 960px);
  max-height: 86vh;
  display: flex;
  flex-direction: column;
  border: 2px solid var(--border-strong);
  background: var(--card);
  color: var(--text);
  overflow: hidden;
}
.epub-media-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  border-bottom: 1.5px solid var(--border-strong);
}
.epub-media-head .segmented button,
.epub-media-head .btn {
  min-width: 48px;
  min-height: 48px;
}
.epub-media-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  overscroll-behavior: contain;
  padding: 16px;
}
.epub-media-img {
  display: block;
  height: auto;
  max-width: none;
  margin: 0 auto;
}
.epub-media-table :deep(table) {
  border-collapse: collapse;
  width: max-content;
  min-width: 100%;
}
.epub-media-table :deep(th),
.epub-media-table :deep(td) {
  border: 1px solid var(--border-strong);
  padding: 6px 10px;
  text-align: left;
  color: var(--text);
  background: var(--card);
}
.anno-tabs {
  display: flex;
  gap: 4px;
  margin-bottom: 10px;
}
.anno-tabs button {
  flex: 1;
  height: 30px;
  border: none;
  border-radius: 6px;
  background: none;
  color: var(--text-2);
  font-size: 13px;
}
.anno-tabs button.active {
  background: var(--brand-light);
  color: var(--brand);
  font-weight: 500;
}
.note-input {
  width: 100%;
  border: 1px solid var(--border);
  border-radius: var(--radius);
  padding: 8px 10px;
  font-size: 13px;
  resize: vertical;
  outline: none;
  margin-bottom: 10px;
  font-family: inherit;
}
.note-input:focus {
  border-color: var(--brand);
}
/* 听书胶囊: 默认停在页眉留白 (章节名那一条), 不压正文; 工具栏出现时让到其下方; 拖动后停在用户放的位置 */
.tts-mini {
  --head-band: 48px;
  position: absolute;
  top: calc(var(--safe-top) + (var(--head-band) - 32px) / 2);
  left: 50%;
  transform: translateX(-50%);
  z-index: 20;
  display: flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 4px 0 12px;
  border-radius: var(--radius-pill);
  box-shadow: var(--shadow-md);
  cursor: grab;
  user-select: none;
  -webkit-user-select: none;
  touch-action: none;
  white-space: nowrap;
  transition: top 0.25s;
}
.tts-mini:active {
  cursor: grabbing;
}
.tts-mini.placed {
  transform: translate(-50%, -50%);
  transition: none;
}
.tts-mini-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--brand);
  animation: tts-pulse 1.6s ease-in-out infinite;
}
.tts-mini-dot.paused {
  background: var(--text-3);
  animation: none;
}
.lr-eink .tts-mini-dot {
  animation: none !important;
}
@keyframes tts-pulse {
  0%, 100% { opacity: 1; transform: scale(1); }
  50% { opacity: 0.4; transform: scale(0.75); }
}
.tts-mini-label {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  font-size: 12px;
  color: var(--text-2);
}
.tts-mini-btn {
  width: 26px;
  height: 26px;
  border: none;
  border-radius: 50%;
  background: var(--bg);
  color: var(--text-2);
  font-size: 12px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.tts-mini-btn:hover {
  background: var(--brand-light);
  color: var(--brand);
}
.tts-mini-eta {
  color: var(--text-3);
  font-variant-numeric: tabular-nums;
}
.tts-mini-rate {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-2);
  font-variant-numeric: tabular-nums;
}
.tts-mini-sleep {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  height: 24px;
  padding: 0 8px;
  border: none;
  border-radius: var(--radius-pill);
  background: var(--brand-soft);
  color: var(--brand);
  font: inherit;
  font-size: 11px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  cursor: pointer;
}
.tts-head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.tts-head strong {
  font-size: 15px;
}
.tts-buffering,
.tts-sleep-badge {
  padding: 2px 8px;
  border-radius: var(--radius-pill);
  background: var(--surface-2);
  color: var(--text-3);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.tts-sleep-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: none;
  background: var(--brand-soft);
  color: var(--brand);
  font: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.tts-sleep-badge:hover {
  background: var(--brand-light);
}
.tts-sleep-badge:focus-visible,
.tts-mini-sleep:focus-visible {
  outline: none;
  box-shadow: var(--ring);
}
.tts-sleep-x {
  opacity: 0.7;
}
/* 最后 3 秒淡出时徽标跟着变淡 */
.tts-sleep-badge.fading,
.tts-mini-sleep.fading {
  opacity: 0.55;
  transition: opacity 3s linear;
}
.tts-notice {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border-radius: var(--radius);
  background: var(--surface-2);
  font-size: 12px;
  color: var(--text-2);
}
.tts-notice-text {
  flex: 1 1 160px;
  min-width: 0;
}
.tts-notice-text strong {
  color: var(--text);
}
.tts-snippet {
  display: block;
  margin-top: 2px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-3);
}
/* 走带: 中间大播放键, 两侧跳句 / 跳段, 下方小字说明 */
.tts-transport {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 4px;
}
.tts-skip {
  display: inline-flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  width: 58px;
  padding: 6px 0;
  border: none;
  border-radius: var(--radius);
  background: none;
  color: var(--text-2);
  font-size: 10px;
}
.tts-skip:hover:not(:disabled) {
  background: var(--surface-2);
  color: var(--brand);
}
.tts-skip:disabled {
  opacity: 0.35;
}
.tts-play {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 56px;
  height: 56px;
  margin: 0 6px;
  border: none;
  border-radius: 50%;
  background: var(--brand);
  color: var(--on-brand);
  box-shadow: var(--shadow-md);
  transition: transform 0.12s;
}
.tts-play:hover {
  background: var(--brand-hover);
}
.tts-play:active {
  transform: scale(0.95);
}
.tts-start-hint {
  margin: -4px 0 0;
  text-align: center;
  color: var(--text-3);
  font-size: 11px;
}
.tts-progress {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border);
}
.tts-progress-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
}
.tts-progress-chapter {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-2);
  font-size: 12px;
}
.tts-progress-eta {
  flex-shrink: 0;
  color: var(--text);
  font-size: 15px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.tts-progress-track {
  height: 4px;
  border-radius: var(--radius-pill);
  background: var(--surface-3);
  overflow: hidden;
}
.tts-progress-track span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--brand);
  transform-origin: left center;
  transition: transform 0.4s ease;
}
.tts-progress-sub {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  color: var(--text-3);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
.tts-progress-sub span {
  white-space: nowrap;
}
.tts-progress-sub span:last-child {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  text-align: right;
}
/* 顶栏里的听书胶囊 */
.tts-chip {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 2px;
  height: 30px;
  padding: 0 2px 0 4px;
  border-radius: var(--radius-pill);
  background: var(--brand-soft);
}
.tts-chip-main {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 100%;
  padding: 0 6px;
  border: none;
  background: none;
  color: var(--brand);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.tts-chip .tts-mini-btn {
  background: var(--card);
}
.tts-chip-rate,
.tts-chip-sleep {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-weight: 600;
}
.tts-progress-hint {
  margin: 0;
  color: var(--text-3);
  font-size: 11px;
}
.tts-panel {
  position: absolute;
  top: calc(52px + var(--safe-top));
  right: 12px;
  z-index: 25;
  width: min(400px, calc(100% - 24px));
  padding: 14px 16px;
  max-height: calc(100% - 72px - var(--safe-top) - var(--safe-bottom));
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.tts-row {
  display: flex;
  align-items: center;
  gap: 10px;
}
.tts-row label {
  font-size: 13px;
  color: var(--text-2);
  width: 32px;
  flex-shrink: 0;
}
.tts-row input[type='range'] {
  flex: 1;
  accent-color: var(--brand);
}
.tts-row .input {
  flex: 1;
  height: 30px;
}
.tts-value {
  font-size: 12px;
  color: var(--text-3);
  width: 40px;
  flex-shrink: 0;
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.tts-voice-auto {
  flex: 1;
  font-size: 12px;
  color: var(--text-3);
}
/* 语速: 档位名在滑条下方, 标签和数值对齐滑条那一行 */
.tts-rate-row {
  align-items: flex-start;
}
.tts-rate-row label,
.tts-rate-row .tts-value {
  line-height: 22px;
}
.tts-rate-row :deep(.level-slider) {
  padding: 0 10px;
}
/* 定时关闭: 选项带单位, 标签放上面, 选项占满一行 */
.tts-row-stacked {
  flex-direction: column;
  align-items: stretch;
  gap: 6px;
}
.tts-row-stacked label {
  width: auto;
}
.tts-row-stacked .seg {
  flex: none;
}
/* 触屏上 LevelSlider 的滑条更高 (32px) */
@media (hover: none) {
  .tts-rate-row label,
  .tts-rate-row .tts-value {
    line-height: 32px;
  }
}
.tts-hint {
  font-size: 12px;
  color: var(--text-3);
  line-height: 1.6;
}
.ai-setup {
  font-size: 13px;
  color: var(--text-2);
  line-height: 1.8;
  display: flex;
  flex-direction: column;
  gap: 10px;
  align-items: flex-start;
}
.ai-steps {
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 13px;
  color: var(--text-2);
}
.ai-setup-actions {
  display: flex;
  gap: 8px;
}
.ai-setup-alt {
  font-size: 12px;
  color: var(--text-3);
}
.ai-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding-right: 2px;
}
.ai-msg {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}
.ai-msg.user {
  align-items: flex-end;
}
.ai-bubble.ai-md {
  white-space: normal;
}
.ai-md :deep(p) { margin: 0 0 8px; }
.ai-md :deep(p:last-child) { margin-bottom: 0; }
.ai-md :deep(ul), .ai-md :deep(ol) { margin: 6px 0; padding-left: 20px; }
.ai-md :deep(li) { margin: 3px 0; }
.ai-md :deep(blockquote) { margin: 8px 0; padding-left: 10px; border-left: 3px solid var(--border-strong); color: var(--text-2); }
.ai-md :deep(pre) { margin: 8px 0; padding: 8px 10px; border: 1px solid var(--border); overflow-x: auto; white-space: pre-wrap; font-size: 13px; }
.ai-md :deep(code) { font-family: monospace; font-size: 0.92em; padding: 1px 4px; border: 1px solid var(--border); }
.ai-md :deep(pre code) { padding: 0; border: 0; }
.ai-md :deep(h1), .ai-md :deep(h2), .ai-md :deep(h3), .ai-md :deep(h4) { margin: 8px 0 4px; font-size: 15px; font-weight: 700; }
.ai-md :deep(table) { border-collapse: collapse; width: 100%; margin: 8px 0; font-size: 13px; }
.ai-md :deep(th), .ai-md :deep(td) { border: 1px solid var(--border); padding: 4px 6px; text-align: left; }
.ai-save-note { min-height: 36px; font-size: 12px; }
.ai-bubble {
  max-width: 92%;
  padding: 10px 14px;
  border-radius: 8px;
  font-size: 15px;
  line-height: 1.7;
  white-space: pre-wrap;
  word-break: break-word;
}
.ai-msg.user .ai-bubble {
  background: var(--brand-light);
  color: var(--text);
}
.ai-msg.assistant .ai-bubble {
  background: var(--bg);
  color: var(--text);
}
.reader.lr-eink .ai-cursor {
  color: var(--text);
  animation: none;
}
.ai-cursor {
  color: var(--brand);
  animation: tts-pulse 1s ease-in-out infinite;
}
.ai-input-row {
  display: flex;
  gap: 6px;
  margin-top: 8px;
}
.ai-input-row .input {
  flex: 1;
  min-width: 0;
}
.ai-clear {
  margin-top: 6px;
}
.search-form {
  margin-bottom: 8px;
}
.search-opts {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
}
.search-opt {
  height: 48px;
  min-width: 48px;
  padding: 0 6px;
  border: 1px solid var(--border);
  border-radius: 5px;
  background: var(--card);
  color: var(--text-3);
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.search-opt.active {
  background: var(--brand-light);
  border-color: var(--brand);
  color: var(--brand);
}
.search-count {
  margin-left: auto;
  font-size: 12px;
  color: var(--text-3);
}
.search-chapter {
  position: sticky;
  top: 0;
  background: var(--card);
  font-size: 12px;
  font-weight: 500;
  color: var(--text-2);
  padding: 6px 8px 4px;
  border-bottom: 1px solid var(--border);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.search-form .input {
  width: 100%;
}
.search-item {
  font-size: 13px;
  color: var(--text-2);
  padding: 8px;
  border-radius: 6px;
  cursor: pointer;
  line-height: 1.6;
}
.search-item:hover {
  background: var(--bg);
}
.search-item mark {
  background: #ffe58f;
  border-radius: 2px;
}
.seg {
  display: flex;
  flex: 1;
  border: 1px solid var(--border);
  border-radius: 6px;
  overflow: hidden;
}
.seg button {
  flex: 1;
  height: 30px;
  border: none;
  background: var(--card);
  color: var(--text-2);
  font-size: 13px;
}
.seg button.active {
  background: var(--brand-light);
  color: var(--brand);
  font-weight: 500;
}
.bar.hidden {
  opacity: 0;
  pointer-events: none;
}
.bar.top.hidden {
  transform: translateY(-100%);
}
.bar.bottom.hidden {
  transform: translateY(100%);
}
.chapter-btn {
  flex-shrink: 0;
}
.sheet-scrim {
  display: none;
}

@media (max-width: 1023px) {
  .bar.top { flex-wrap: wrap; gap: 6px; }
  .book-title { flex: 1 1 120px; min-width: 0; }
  .book-title strong { font-size: 16px; font-weight: 700; font-family: Georgia, "Noto Serif CJK SC", serif; }
  .bar-actions { flex: 0 0 100%; width: 100%; gap: 4px; align-items: stretch; border-top: 1px solid var(--border); padding-top: 4px; }
  .bar-actions > .reader-action-btn, .reader-more-wrap { flex: 1; min-width: 0; }
  .bar-actions .reader-action-btn { width: 100%; min-height: 60px; height: auto; flex-direction: column; gap: 4px; padding: 6px 4px; font-size: 13px; line-height: 1.3; white-space: normal; }
  .bar-actions .btn-text { max-width: 100%; font-size: 13px; white-space: normal; overflow-wrap: anywhere; text-align: center; }
}

@media (max-width: 600px) {
  /* 手机页眉留白较窄 (见 applyPrefs 的 margin) */
  .tts-mini {
    --head-band: 36px;
    /* 剩余时间很长时省略, 定时和按钮始终在 */
    max-width: calc(100% - 16px);
  }
  /* 顶栏放不下: 语速只在胶囊和面板上显示, 定时留着 */
  .tts-chip-rate {
    display: none;
  }
  .tts-chip-main {
    gap: 4px;
    padding: 0 4px;
  }
  .reader {
    --footer-h: 68px;
  }
  .chapter,
  .desk-only {
    display: none;
  }
  .bar {
    gap: 4px;
    padding-inline: max(8px, var(--lr-safe-left)) max(8px, var(--lr-safe-right));
  }
  .bar.top {
    flex-wrap: wrap;
    gap: 4px;
    padding-top: calc(6px + var(--safe-top));
    padding-bottom: 6px;
  }
  .bar-actions {
    flex-wrap: wrap;
    gap: 2px;
  }
  .bar-actions > .reader-action-btn,
  .bar-actions .reader-more-wrap {
    flex: 1 1 calc(25% - 4px);
    min-width: 48px;
    min-height: 48px;
    max-width: calc(25% - 2px);
    padding: 4px 2px;
    box-sizing: border-box;
  }
  .bar-actions .reader-more-wrap .reader-more-btn {
    width: 100%;
    min-width: 48px;
    min-height: 48px;
    padding: 4px 2px;
    box-sizing: border-box;
  }
  .bar-actions .btn-text {
    font-size: 13px;
    line-height: 1.5;
  }
  .icon-btn {
    width: auto;
    min-height: 48px;
    height: auto;
    padding: 8px 10px;
    border-radius: 10px;
  }
  .chapter-btn { width: 76px; min-width: 76px; min-height: 60px; flex-direction: column; gap: 2px; padding: 6px 4px; font-size: 12px; line-height: 1.5; white-space: normal; }
  .chapter-btn .btn-text { max-width: 100%; font-size: 12px; white-space: normal; overflow-wrap: anywhere; text-align: center; }
  .icon-btn:hover {
    background: none;
    color: var(--text-2);
  }
  .icon-btn:active {
    background: var(--surface-2);
  }
  .icon-btn.auto-on,
  .icon-btn.auto-on:hover {
    color: var(--brand);
  }
  .book-title strong {
    font-size: 15px;
    font-weight: 600;
  }
  .bar.bottom {
    padding-top: 4px;
    padding-bottom: calc(2px + var(--safe-bottom));
  }
  .progress-label {
    padding: 0 4px;
  }
  .jump-pop {
    left: 12px;
    right: 12px;
    width: auto;
  }
  /* 16px 以下 iOS 会在聚焦时放大页面 */
  .jump-input {
    font-size: 16px;
  }
  .jump-back {
    left: 12px;
  }
  .dock {
    display: flex;
  }
  .dock button {
    position: relative;
    flex: 1;
    min-width: 0;
    min-height: 64px;
    padding: 4px 0;
    border: none;
    border-radius: 10px;
    background: none;
    color: var(--text);
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 4px;
    font-size: 13px;
    line-height: 1.3;
  }
  .dock button span { max-width: 100%; white-space: normal; overflow-wrap: anywhere; text-align: center; }
  .dock button:active {
    background: var(--surface-2);
  }
  .dock button.active {
    color: var(--text);
    font-weight: 700;
  }
  .dock button.active::after {
    content: '';
    position: absolute;
    bottom: 0;
    left: 50%;
    transform: translateX(-50%);
    width: 24px;
    height: 3px;
    background: var(--text);
  }

  /* 面板改为底部抽屉 */
  .sheet-scrim {
    display: block;
    position: absolute;
    inset: 0;
    z-index: 14;
    background: var(--overlay);
    animation: scrim-in var(--dur) var(--ease);
  }
  .panel,
  .tts-panel {
    top: auto;
    left: 0;
    right: 0;
    bottom: 0;
    width: auto;
    max-height: 78%;
    border-radius: var(--radius-xl) var(--radius-xl) 0 0;
    border-bottom: none;
    padding: 18px max(16px, var(--lr-safe-right)) calc(16px + var(--safe-bottom)) max(16px, var(--lr-safe-left));
    box-shadow: var(--shadow-lg);
    animation: sheet-up var(--dur-slow) var(--ease);
  }
  .panel {
    height: 72%;
  }
  .tts-panel {
    overflow-y: auto;
    gap: 16px;
  }
  /* 抽屉顶部的拖拽指示条 */
  .panel::before,
  .tts-panel::before {
    content: '';
    position: absolute;
    top: 7px;
    left: 50%;
    width: 36px;
    height: 4px;
    margin-left: -18px;
    border-radius: 2px;
    background: var(--border-strong);
  }
  .seg button {
    height: 36px;
  }
  .anno-item,
  .search-item {
    padding: 10px 8px;
  }
  .anno-tabs button {
    height: 36px;
  }
  .highlight-bar {
    left: 8px;
    right: 8px;
    transform: none;
    flex-wrap: wrap;
    justify-content: center;
  }
  .hl-color {
    min-width: 48px;
    min-height: 48px;
  }
  .nav {
    display: none;
  }
}
@keyframes sheet-up {
  from {
    transform: translateY(40px);
    opacity: 0;
  }
  to {
    transform: none;
    opacity: 1;
  }
}
@keyframes scrim-in {
  from {
    opacity: 0;
  }
}
@media (prefers-reduced-motion: reduce) {
  .bar,
  .sheet-scrim,
  .panel,
  .tts-panel {
    transition: none;
    animation: none;
  }
}
.reader.eink-reduced-motion {
  --brand: var(--text);
  --brand-light: var(--surface-2);
  --brand-soft: var(--surface-2);
}
.reader.eink-reduced-motion .card,
.reader.eink-reduced-motion .panel,
.reader.eink-reduced-motion .reader-more-menu,
.reader.eink-reduced-motion .slide-bubble,
.reader.eink-reduced-motion .jump-pop,
.reader.eink-reduced-motion .jump-back {
  box-shadow: none !important;
  border-color: var(--text);
}
.reader.eink-reduced-motion .bar.top {
  border-bottom: 1.5px solid var(--text);
}
.reader.eink-reduced-motion .bar.bottom {
  border-top: 1.5px solid var(--text);
}
.reader.eink-reduced-motion .slider {
  -webkit-appearance: none;
  appearance: none;
  height: 28px;
  background: transparent;
}
.reader.eink-reduced-motion .slider::-webkit-slider-runnable-track {
  height: 2px;
  background: var(--text);
}
.reader.eink-reduced-motion .slider::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  width: 18px;
  height: 18px;
  margin-top: -8px;
  background: var(--card);
  border: 2px solid var(--text);
  border-radius: 0;
}
.reader.eink-reduced-motion .highlight-bar--eink {
  border: 2px solid var(--text);
  border-radius: 2px;
  background: var(--card);
}
.reader.eink-reduced-motion .highlight-bar--eink .btn {
  border-color: transparent;
  background: transparent;
  border-radius: 0;
}
.reader.eink-reduced-motion .highlight-bar--eink .btn:active {
  background: var(--text);
  color: var(--bg);
}
.reader.eink-reduced-motion .annotation-pop {
  border: 2px solid var(--text);
  border-radius: 2px;
}
.reader.eink-reduced-motion .quote {
  font-family: var(--font-serif);
  border-left: 2px solid var(--text);
}
.epub-edge-progress {
  position: absolute;
  left: 0;
  right: 0;
  bottom: var(--safe-bottom, 0px);
  height: 2px;
  z-index: 8;
  background: transparent;
  pointer-events: none;
}
.epub-edge-progress > span {
  display: block;
  width: 100%;
  height: 100%;
  transform-origin: left center;
  background: currentColor;
  opacity: 0.72;
}
.reader.eink-reduced-motion,
.reader.eink-reduced-motion * {
  transition: none !important;
  animation: none !important;
}
.reader.lr-eink .tts-mini-btn,
.reader.lr-eink .seg button,
.reader.lr-eink .anno-tabs button {
  min-width: 48px;
  min-height: 48px;
  height: auto;
}
.corner-bookmark-btn {
  position: absolute;
  top: max(6px, var(--lr-safe-top, env(safe-area-inset-top)));
  right: max(12px, var(--lr-safe-right));
  z-index: 12;
  min-width: var(--eink-hit-target-min, 48px);
  min-height: var(--eink-hit-target-min, 48px);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 1px solid transparent;
  border-radius: var(--radius);
  background: transparent;
  color: var(--text-3);
  opacity: 0;
  pointer-events: none;
  cursor: pointer;
}
.reader.bars-on .corner-bookmark-btn {
  opacity: 1;
  pointer-events: auto;
  color: var(--text);
}
.corner-bookmark-btn.is-bookmarked {
  opacity: 1;
  pointer-events: auto;
  color: var(--bg);
  background: var(--text);
  border-color: var(--text);
}
.history-nav-group {
  display: inline-flex;
  align-items: center;
  gap: var(--eink-hit-gap-min, 8px);
  flex-shrink: 0;
}
.history-nav-btn {
  min-width: var(--eink-hit-target-min, 48px);
  min-height: var(--eink-hit-target-min, 48px);
  font-size: 16px;
}
.reader-footer-eta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: 2px;
  padding-inline: 4px;
  font-size: 12px;
  color: var(--text-2);
}
.reader-footer-chapter {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.reader-footer-time {
  flex-shrink: 0;
  font-variant-numeric: tabular-nums;
}
.search-stepper-bar {
  position: fixed;
  right: max(14px, var(--lr-safe-right));
  bottom: calc(var(--footer-h) + 12px + var(--safe-bottom));
  z-index: 38;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 6px 8px;
  border: 1.5px solid var(--text);
  background: var(--card);
}
.search-stepper-count {
  min-width: 56px;
  text-align: center;
  font-size: 13px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.search-item.active {
  border-left: 3px solid var(--text);
  padding-left: 8px;
  background: var(--surface-2);
  font-weight: 600;
}
</style>
