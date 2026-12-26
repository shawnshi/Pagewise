<script setup lang="ts">
import { AUTO_SPEED_LEVELS, AUTO_SPEED_STEPS, speedPosition, secondsAtPosition } from '../services/autoReadSpeed'
import LevelSlider from '../components/LevelSlider.vue'
import AppIcon from '../components/AppIcon.vue'
import PdfReadingAssistant from '../components/PdfReadingAssistant.vue'
import PdfCitationPeek from '../components/PdfCitationPeek.vue'
import EditorialMarginColumn from '../components/EditorialMarginColumn.vue'
import { usePdfCitationPeek } from '../composables/usePdfCitationPeek'
import { useEpdLifecycleCoordinator } from '../composables/useEpdLifecycleCoordinator'
import { chunkTextBlocks, knowledgeIndex } from '../services/knowledgeIndex'
import { cropPdfRegionToGrayscalePng } from '../services/pdfVisionCrop'
import { semanticGesturePrompt, type SemanticGestureResult } from '../services/semanticInk'
import { saveAiArtifact } from '../services/aiArtifacts'
import { buildPdfAssistantMessages, PDF_AI_CONTEXT_LIMIT } from '../services/pdfReadingAssistant'
import { TTS_RATE_MAX, TTS_RATE_MIN, TTS_RATE_STOPS, rateText } from '../services/ttsRate'
import { computed, defineAsyncComponent, inject, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import BookEndRecommendationsDialog from '../components/BookEndRecommendationsDialog.vue'
import { createReaderEndRecommendationGate, isPdfDocumentEnd } from '../services/readerEndRecommendations'
import { readerActivityKey } from '../services/readerActivity'
import { getStorage, isTauri, type BookMeta, type AnnotationRec } from '../storage'
import {
  extractParagraphsFromItems,
  extractParagraphsLooseFromItems,
  restorePlaceholders,
  type PaperParagraph,
} from '../services/paperText'
import { aiConfigured, chatStream, explainPrompt } from '../services/ai'
import { renderAiMarkdown } from '../services/aiMarkdown'
import {
  hitBoundary,
  rangeRects,
  rangeText,
  wordRange,
  textRuns,
  type PdmLink,
  type PdmOutline,
  type TextModel,
} from '../services/pdfGeometry'
import { PdfRasterClient } from '../services/pdfRasterClient'
import { RangeBackedFile, probeBookStreamSize } from '../storage/rangeFile'
import { PdfByteLru, PDF_BITMAP_BYTES } from '../services/pdfResources'
import { pdfRenderTarget } from '../services/pdfRenderBudget'
import { importFile } from '../services/importer'
import { detectFormat, isSupportedBookFormat } from '../services/format'
import { FONT_FAMILIES, HIGHLIGHT_COLORS, READER_THEME_CHOICES, resolveReaderColors, resolveReaderTheme, annotationLineStyle, annotationLabelKey, annotationSwatchStyle } from '../services/readerTheme'
import { resolvedTheme } from '../services/appearance'
import { setKeepScreenOn } from '../services/systemBars'
import { injectFontIntoDoc, resolveFontFamily } from '../services/fonts'
import { useLibrary } from '../stores/library'
import { isEinkHardwareEnvironment, useSettings } from '../stores/settings'
import { useReadingTimer } from '../composables/useReadingTimer'
import { usePortraitView } from '../composables/usePortraitView'
import { effectivePdfLayout } from '../services/portraitLayout'
import { toast } from '../services/toast'
import { printPdf, revealStoredBook, savePdfAs } from '../services/pdfFileActions'
import {
  speakText,
  prefetchSpeech,
  warmUpSpeech,
  stopSpeech,
  pauseSpeech,
  resumeSpeech,
  resetEdgeFailure,
  listVoicesSorted,
} from '../services/tts'
import { systemTts, isNativeSystemTts, systemVoiceHintKey, systemTtsErrorKey } from '../services/systemTts'
import { NativeSpeechSession, speechSourceVersion, type NativeSpeechSnapshot, type NativeSpeechFeed } from '../services/nativeSpeechSession'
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
import {
  dispatchPdfReaderShortcut,
  getPdfShortcutHelpRows,
  shouldClearCopiedSelection,
  type PdfReaderShortcutCommandId,
} from '../services/keyboardShortcuts'
import TocList, { type TocItem } from '../components/TocList.vue'
import OnyxInkLayer from '../components/OnyxInkLayer.vue'
import { onyxEpd } from '../services/onyxEpd'
import { onyxFrontLight, type OnyxLightPresetId } from '../services/onyxFrontLight'
import { onyxNativeAccelerator } from '../services/onyxNativeAccelerator'
import {
  nextAcademicStep,
  cropAndQuadrantViewportRect,
  FULL_PAGE_CROP,
  type MarginCropBox,
  type AcademicQuadrant,
} from '../services/pdfMarginCrop'
import { EinkStreamAggregator } from '../services/einkStreamAggregator'
import { createDebouncedDraftSaver, listDrafts, loadNoteDraft, removeNoteDraft, type DebouncedDraftSaver } from '../services/noteDrafts'
import { t } from '../i18n'

const route = useRoute()
const router = useRouter()
const library = useLibrary()
const settings = useSettings()
watch(() => settings.ttsEngine, engine => { if (engine === 'local') void ensureKokoroCatalog() }, { immediate: true })
const bookId = String(route.params.id)

const meta = ref<BookMeta>()
const loading = ref(true)
const scribbleEnabled = ref(false)
const pdfBarsVisible = ref(!isEinkHardwareEnvironment() && !settings.readingMode.eink.enabled)
const widePdfViewport = ref(typeof window !== 'undefined' ? window.innerWidth > 820 : true)
const pdfScrubPreviewPage = ref<number | null>(null)
function onPdfViewportResize() {
  widePdfViewport.value = window.innerWidth > 820
}
const hasNativeDictionary = typeof window !== 'undefined' && typeof (window as Window & { LightReadInsets?: { lookupSystemDictionary?: (word: string) => boolean } }).LightReadInsets?.lookupSystemDictionary === 'function'
const error = ref('')
const reportReaderFailure = inject(readerActivityKey, () => () => {})()
watch(error, value => { if (value) reportReaderFailure() })
const pageCount = ref(0)
const currentPage = ref(1)
const pageInput = ref('1')
const scroller = ref<HTMLElement>()
const pagedBox = ref<HTMLElement>()
const thumbnailScroller = ref<HTMLElement>()
const pdfOpenInput = ref<HTMLInputElement>()
let openingPdf = false
let readerAlive = true
let pdfPositionReady = false
const endRecommendationsOpen = ref(false)
const endRecommendationsDialog = ref<InstanceType<typeof BookEndRecommendationsDialog> | null>(null)
const pdfEndGate = createReaderEndRecommendationGate(bookId)
let pdfEndManualInput = false
let pdfEndInputSize = ''

/** Route P1: Single-engine MuPDF Worker owns decoding, raster, text geometry, links, outline, search & export. */
let pdfDocOpen = false
let pdfMetaInfo: Record<string, string> = {}
const pageTextCache = new Map<number, TextModel>()
const pageTextInflight = new Map<number, Promise<TextModel | null>>()
const MAX_TEXT_CACHE_PAGES = 16

function cachedPageText(page: number): TextModel | null {
  const hit = pageTextCache.get(page)
  if (hit) {
    pageTextCache.delete(page)
    pageTextCache.set(page, hit)
  }
  return hit ?? null
}

function modelToPlainText(model: TextModel): string {
  let out = ''
  for (let i = 0; i < model.count; i++) {
    const cp = model.codes[i]
    out += cp === 10 || cp === 13 ? ' ' : String.fromCodePoint(cp)
  }
  return out.replace(/\s+/g, ' ').trim()
}

function ensurePageTextModel(page: number): Promise<TextModel | null> {
  if (!rasterClient || !pdfDocOpen || page < 1 || page > pageCount.value) return Promise.resolve(null)
  const cached = cachedPageText(page)
  if (cached) return Promise.resolve(cached)
  const existing = pageTextInflight.get(page)
  if (existing) return existing
  const promise = rasterClient.getTextModel(page - 1, rasterRevision, 1)
    .then(model => {
      if (!readerAlive || !pdfDocOpen) return null
      pageTextCache.set(page, model)
      while (pageTextCache.size > MAX_TEXT_CACHE_PAGES) {
        const oldest = pageTextCache.keys().next().value
        if (oldest !== undefined) pageTextCache.delete(oldest)
      }
      return model
    })
    .catch(() => null)
    .finally(() => {
      pageTextInflight.delete(page)
    })
  pageTextInflight.set(page, promise)
  return promise
}

/** Raster WASM and pixel upload are worker-owned; geometry is cached in a bounded LRU. */
let rasterClient: PdfRasterClient | null = null
let rasterRevision = 0
let rasterViewKey = ''
let rasterConfigKey = ''
const bitmapCache = new PdfByteLru<string, HTMLCanvasElement>(PDF_BITMAP_BYTES, canvas => {
  const thumbnail = Number(canvas.dataset.thumbnailPage)
  if (thumbnail) {
    thumbnailRendered.delete(thumbnail)
    thumbnailLastUsed.delete(thumbnail)
    const holder = thumbnailHolderOf(thumbnail)
    holder?.classList.remove('thumbnail-ready')
    if (holder && thumbnailOpen.value) thumbnailObserver?.observe(holder)
  }
  canvas.remove()
  canvas.width = canvas.height = 0
})
function syncRasterView() {
  const configKey = `${curScale.value}:${DPR()}:${settings.pdf.renderer}`
  const key = `${bookPaged.value ? pagedPages.value.join(',') : currentPage.value}:${configKey}`
  if (configKey !== rasterConfigKey) {
    rasterConfigKey = configKey
    rasterViewKey = key
    bitmapCache.unpinAll()
    rasterClient?.setRevision(++rasterRevision)
    return
  }
  if (key === rasterViewKey) return
  rasterViewKey = key
  bitmapCache.unpinAll()
}
function reportRasterError(cause: unknown) {
  if (readerAlive && !(cause instanceof DOMException && cause.name === 'AbortError')) {
    console.error('PDF worker raster failed', cause)
    // Unsupported Worker/CSP/crash is an explicit safe failure, never blocking UI fallback.
    error.value = cause instanceof Error ? cause.message : String(cause)
  }
}
/** 原始文件供打印、另存为与属性信息复用，不受渲染引擎消费影响。 */
let sourcePdfBlob: Blob | null = null
const sourcePdfVersion = ref('')
let saveTimer: ReturnType<typeof setTimeout> | undefined
let settleTimer: ReturnType<typeof setTimeout> | undefined
let progressWrite: Promise<unknown> = Promise.resolve()
let progressErrorShown = false
let lastSavedProgress = ''
let resizeTimer: ReturnType<typeof setTimeout> | undefined
let resizeObserver: ResizeObserver | undefined
let scrollScheduled = false
let lastScrollFastModeAt = 0
let tocPositionScheduled = false
let discreteScrollUntil = 0
let discreteScrollNotified = false
function beginDiscreteScrollTurn() {
  if (!einkRuntime.value) return
  discreteScrollUntil = performance.now() + 160
  discreteScrollNotified = false
}

const { pingAuto: pingReadingAuto } = useReadingTimer(bookId, { enabled: () => !endRecommendationsOpen.value })
// 翻页 (含自动阅读、跳转) 算作在读
// 页码变化也可能来自自动滚动, 按自动推进计; 手动滚动由 window 上的 wheel/touch 计入
watch(currentPage, () => pingReadingAuto())

const aiReady = computed(() => aiConfigured())
const backTarget = '/library'
const backLabel = computed(() => t('reader.backToLibrary'))
/** 幻灯片放映 (整页翻页 + 全屏); 放映时不受竖屏单页滚动约束 */
const presentationMode = ref(false)
/**
 * 竖屏 (手机 / 平板 / Surface 竖着拿) 且开启「竖屏时单页滚动」时, 生效为单页连续滚动; 横过来恢复
 * settings.pdf.mode / spreadMode。只算生效值, 不改写用户保存的设置。
 */
const portraitView = usePortraitView()
const isEinkDevice = isEinkHardwareEnvironment()
const einkRuntime = computed(() => Boolean(settings.readingMode.eink.enabled || isEinkDevice))
const pdfEffective = computed(() => effectivePdfLayout({
  mode: settings.pdf.mode,
  spreadMode: settings.pdf.spreadMode,
  portraitScroll: settings.reader.portraitScroll,
  portrait: portraitView.value,
  presentation: presentationMode.value,
  einkActive: einkRuntime.value,
}))
/** 所有 PDF 共用阅读模式；v7 起默认连续滚动。 */
const mode = computed<'paged' | 'scroll'>(() => pdfEffective.value.mode)
const pdfLayout = computed(() => settings.pdf.layout)
const bookPaged = computed(() => pdfLayout.value === 'original' && mode.value === 'paged')
const spreadMode = computed(() => pdfEffective.value.spreadMode)
const scrollSpread = computed(() =>
  pdfLayout.value === 'original' && mode.value === 'scroll' && spreadMode.value !== 'single')

const PDF_ENHANCE_KEY = `pw-pdf-enhance:${bookId}`
function loadPdfEnhanceState(): { autoCrop: boolean; twoCol: boolean } {
  try {
    const raw = typeof localStorage !== 'undefined' ? localStorage.getItem(PDF_ENHANCE_KEY) : null
    if (raw) {
      const p = JSON.parse(raw) as { autoCrop?: unknown; twoCol?: unknown }
      return { autoCrop: Boolean(p.autoCrop), twoCol: Boolean(p.twoCol) }
    }
  } catch { /* ignore */ }
  return { autoCrop: false, twoCol: false }
}
const initialEnhance = loadPdfEnhanceState()
const autoCropEnabled = ref(initialEnhance.autoCrop)
const academicTwoColEnabled = ref(initialEnhance.twoCol)
const academicQuadrant = ref<AcademicQuadrant>(0)
const pageCropBoxes = ref<Map<number, MarginCropBox>>(new Map())
const pdfQuickLightOpen = ref(false)
const frontLightState = ref(onyxFrontLight.getState())
function persistPdfEnhanceState() {
  try {
    localStorage.setItem(PDF_ENHANCE_KEY, JSON.stringify({ autoCrop: autoCropEnabled.value, twoCol: academicTwoColEnabled.value }))
  } catch { /* ignore */ }
}
function toggleAutoCrop() {
  autoCropEnabled.value = !autoCropEnabled.value
  persistPdfEnhanceState()
  if (bookPaged.value) void renderPaged()
  else void relayout(true)
}
function toggleAcademicTwoCol() {
  academicTwoColEnabled.value = !academicTwoColEnabled.value
  academicQuadrant.value = 0
  persistPdfEnhanceState()
  if (academicTwoColEnabled.value) {
    if (mode.value !== 'paged') settings.pdf.mode = 'paged'
    if (spreadMode.value !== 'single') settings.pdf.spreadMode = 'single'
  }
  void nextTick(() => {
    if (bookPaged.value) void renderPaged()
    else void relayout(true)
  })
}
function applyPdfLightPreset(preset: OnyxLightPresetId) {
  frontLightState.value = onyxFrontLight.applyPreset(preset)
}
function stepPdfLight(kind: 'cold' | 'warm', delta: number) {
  const cur = kind === 'cold' ? frontLightState.value.cold : frontLightState.value.warm
  frontLightState.value = kind === 'cold' ? onyxFrontLight.setCold(cur + delta) : onyxFrontLight.setWarm(cur + delta)
}

/* ================= 连续滚动渲染 (虚拟化: 只渲染视口附近页) ================= */

const SPREAD_GAP = 16
const NORMAL_SCROLL_PADDING = 28
const KEEP = 4
/** PDF 坐标是 72 pt/in，CSS 的基准分辨率是 96 px/in。 */
const CSS_PX_PER_PT = 96 / 72
/** 必须使用完整设备像素比；截到 2 会让高 DPI 屏把位图再次放大。 */
const DPR = () => Math.max(window.devicePixelRatio || 1, 1)

/** 未取得页面尺寸时使用的标准页回退。 */
const baseDims = ref({ w: 612, h: 792 })
const pageDims = ref<Array<{ w: number; h: number }>>([])
/** 当前实际渲染缩放 */
const curScale = ref(1)
/** Sumatra 风格虚拟缩放：适合页面、适合宽度或固定百分比。 */
type PdfZoom = number | 'fit-page' | 'fit-width'
const LEGACY_ZOOM_KEY = 'lightread-paper-zoom'
const ZOOM_KEY = `lightread-pdf-zoom:${bookId}`
const restoredZoom = restoreZoom()
const zoom = ref<PdfZoom>(restoredZoom ?? (mode.value === 'scroll' ? 'fit-width' : 'fit-page'))
const scrollStartPadding = computed(() => typeof zoom.value === 'number' ? NORMAL_SCROLL_PADDING : 0)

function restoreZoom(): PdfZoom | null {
  const raw = localStorage.getItem(ZOOM_KEY) ?? localStorage.getItem(LEGACY_ZOOM_KEY)
  if (raw === 'fit-page' || raw === 'fit-width') return raw
  if (raw === 'fit') return 'fit-width'
  const n = raw ? parseFloat(raw) : NaN
  return Number.isFinite(n) && n > 0 ? n : null
}

/** UI 百分比转为 PDF 点到 CSS 像素的比例，与 SumatraPDF 的 DPI 换算一致。 */
function fixedZoomScale(value: number): number {
  return value * CSS_PX_PER_PT
}

function dimensionsOf(pageNum: number) {
  return pageDims.value[pageNum - 1] ?? baseDims.value
}

/**
 * 页面外框必须落在整数 CSS 像素上。否则 MuPDF 的整数 Pixmap 会被浏览器
 * 再插值一次；70% / 80% 等缩小档位发糊正是由此造成。
 */
function displaySizeOf(pageNum: number, scale = curScale.value) {
  const dims = dimensionsOf(pageNum)
  const w = Math.max(1, Math.round(dims.w * scale))
  const h = Math.max(1, Math.round(dims.h * scale))
  return { w, h, sx: w / dims.w, sy: h / dims.h }
}

function cropViewportFor(pageNum: number) {
  if (!autoCropEnabled.value && !academicTwoColEnabled.value) return null
  const crop = autoCropEnabled.value ? (pageCropBoxes.value.get(pageNum) ?? FULL_PAGE_CROP) : FULL_PAGE_CROP
  const twoCol = academicTwoColEnabled.value && bookPaged.value && spreadMode.value === 'single'
  const quad: AcademicQuadrant = twoCol ? (pageNum === currentPage.value ? academicQuadrant.value : 0) : 0
  const box = cropAndQuadrantViewportRect(crop, twoCol, quad)
  if (box.left <= 0 && box.top <= 0 && box.right >= 1 && box.bottom >= 1) return null
  return box
}

const holderH = computed(() => displaySizeOf(currentPage.value).h)
const cropClipStyleFor = (pageNum: number) => {
  const box = cropViewportFor(pageNum)
  if (!box) return {}
  const size = displaySizeOf(pageNum)
  const w = Math.max(1, Math.round(size.w * (box.right - box.left)))
  const h = Math.max(1, Math.round(size.h * (box.bottom - box.top)))
  return { width: `${w}px`, height: `${h}px`, overflow: 'hidden' }
}
const holderStyleFor = (pageNum: number) => {
  const size = displaySizeOf(pageNum)
  const box = cropViewportFor(pageNum)
  if (!box) return { width: `${size.w}px`, height: `${size.h}px` }
  return {
    width: `${size.w}px`,
    height: `${size.h}px`,
    marginLeft: `${-Math.round(box.left * size.w)}px`,
    marginTop: `${-Math.round(box.top * size.h)}px`,
  }
}

/** 连续阅读也支持单页、对页与封面错位书籍视图。 */
const scrollPageGroups = computed<number[][]>(() => {
  const total = pageCount.value
  if (!total) return []
  if (!scrollSpread.value) return Array.from({ length: total }, (_, index) => [index + 1])
  const groups: number[][] = []
  let page = 1
  if (spreadMode.value === 'book') {
    groups.push([1])
    page = 2
  }
  while (page <= total) {
    groups.push(page + 1 <= total ? [page, page + 1] : [page])
    page += 2
  }
  return groups
})

const scrollGroupLayout = computed(() => {
  let top = scrollStartPadding.value
  return scrollPageGroups.value.map(pages => {
    const height = Math.max(...pages.map(page => displaySizeOf(page).h))
    const entry = { pages, top, height }
    top += height
    return entry
  })
})

const scrollPageLayout = computed(() => {
  const pages = Array.from({ length: pageCount.value }, () => ({ top: scrollStartPadding.value, height: 0 }))
  for (const group of scrollGroupLayout.value) {
    for (const page of group.pages) pages[page - 1] = { top: group.top, height: group.height }
  }
  return pages
})

const renderedScale = new Map<number, string>()
const rendering = new Set<number>()
/** 已挂载位图的页: 与渲染 key 分开追踪, 缩放后旧的 canvas 仍能被淘汰。 */
const mountedPages = new Set<number>()
const mountedPageSet = ref<Set<number>>(new Set())
function syncMountedPageSet() {
  mountedPageSet.value = new Set(mountedPages)
}

function renderKeyFor(pageNum: number, scale: number) {
  const display = displaySizeOf(pageNum, scale)
  return `${settings.pdf.renderer}:${scale.toFixed(6)}:${DPR().toFixed(4)}:${display.w}x${display.h}`
}

function holderOf(num: number) {
  return paperRoot.value?.querySelector<HTMLElement>(`[data-page="${num}"]`) ?? null
}

function fitScale(kind: 'fit-page' | 'fit-width'): number {
  const box = scroller.value
  // 适配模式移除四周容器内边距，直接使用完整可视尺寸，避免页面外框留缝。
  const width = Math.max(box?.clientWidth ?? 800, 1)
  const height = Math.max(box?.clientHeight ?? 700, 1)
  const dims = pageDims.value.length ? pageDims.value : [baseDims.value]
  let scale = Math.min(...dims.map(page => kind === 'fit-page'
    ? height / page.h
    : width / page.w))
  if (kind === 'fit-width' && scrollSpread.value) {
    for (const group of scrollPageGroups.value) {
      const groupWidth = group.reduce((sum, page) => sum + dimensionsOf(page).w, 0)
      scale = Math.min(scale, Math.max(1, width - SPREAD_GAP * (group.length - 1)) / Math.max(1, groupWidth))
    }
  }
  return Number.isFinite(scale) ? scale : 1
}

/** 当前页所在的页组；双页按 1-2、3-4 … 配对。 */
function spreadOf(page: number): number[] {
  const clamped = Math.min(Math.max(1, page || 1), Math.max(1, pageCount.value))
  if (!bookPaged.value || spreadMode.value === 'single') return [clamped]
  if (spreadMode.value === 'book' && clamped === 1) return [1]
  const start = spreadMode.value === 'book'
    ? (clamped % 2 === 0 ? clamped : clamped - 1)
    : (clamped % 2 === 1 ? clamped : clamped - 1)
  return start + 1 <= pageCount.value ? [start, start + 1] : [start]
}

const pagedPages = computed(() => spreadOf(currentPage.value))
const atFirstPage = computed(() => pdfLayout.value === 'reflow'
  ? currentPage.value <= (reflowPages.value[0]?.page ?? 1)
  : currentPage.value <= 1)
const atLastPage = computed(() => pdfLayout.value === 'reflow'
  ? currentPage.value >= (reflowPages.value.at(-1)?.page ?? pageCount.value)
  : bookPaged.value
    ? pagedPages.value.at(-1) === pageCount.value
    : scrollSpread.value
      ? currentPage.value >= (scrollPageGroups.value.at(-1)?.[0] ?? pageCount.value)
      : currentPage.value >= pageCount.value)

/** 适宽严格铺满可视宽度，适高严格铺满可视高度；另一轴超出时交给滚动容器。 */
function pagedScale(pages: number[] = pagedPages.value): number {
  if (typeof zoom.value === 'number') return fixedZoomScale(zoom.value)
  const box = pagedBox.value
  const availW = Math.max(box?.clientWidth ?? 800, 1)
  const availH = Math.max(box?.clientHeight ?? 700, 1)
  const dims = pages.map((pageNum) => {
    const d = dimensionsOf(pageNum)
    const vp = cropViewportFor(pageNum)
    if (!vp) return d
    return { w: Math.max(1, d.w * (vp.right - vp.left)), h: Math.max(1, d.h * (vp.bottom - vp.top)) }
  })
  const totalW = dims.reduce((sum, page) => sum + page.w, 0)
  const widthScale = Math.max(1, availW - SPREAD_GAP * (pages.length - 1)) / Math.max(1, totalW)
  if (zoom.value === 'fit-width') return widthScale
  const heightScale = Math.min(...dims.map(page => availH / Math.max(1, page.h)))
  if (academicTwoColEnabled.value && spreadMode.value === 'single') {
    return Math.min(widthScale, heightScale)
  }
  return heightScale
}

/** Cache owns both mounted and detached page/thumbnail canvases under one byte budget. */
function rasterTargetFor(pageNum: number, w: number, h: number, priority: number, density: number) {
  const { width, height } = pdfRenderTarget(w, h, density)
  const key = `${priority === 2 ? 'thumbnail' : 'page'}:${pageNum}:${settings.pdf.renderer}:${width}x${height}:${w}x${h}`
  return { key, width, height }
}
const cropDetectInFlight = new Set<number>()
async function renderRasterCanvas(pageNum: number, w: number, h: number, priority = 0, density = DPR()): Promise<HTMLCanvasElement> {
  const { key, width, height } = rasterTargetFor(pageNum, w, h, priority, density)
  if (priority === 0) bitmapCache.pin(key)
  const cached = bitmapCache.get(key)
  if (cached) return cached
  const client = rasterClient
  if (!client || !readerAlive) throw new DOMException('PDF closed', 'AbortError')
  const revision = rasterRevision
  // Detect white margins at low resolution in the worker before full-res raster to avoid a 48 MB GPU readback stall.
  if (autoCropEnabled.value && priority === 0 && !pageCropBoxes.value.has(pageNum) && !cropDetectInFlight.has(pageNum)) {
    cropDetectInFlight.add(pageNum)
    try {
      const detected = await client.detectCrop(pageNum - 1, revision, 360, 0)
      if (!readerAlive || revision !== rasterRevision) throw new DOMException('Obsolete PDF raster', 'AbortError')
      const nextMap = new Map(pageCropBoxes.value)
      nextMap.set(pageNum, detected)
      pageCropBoxes.value = nextMap
      if (detected.cropped && bookPaged.value && pageNum === currentPage.value) {
        queueMicrotask(() => { if (readerAlive) void renderPaged() })
      }
    } catch (cropError) {
      if (!readerAlive || revision !== rasterRevision || (cropError instanceof DOMException && cropError.name === 'AbortError')) {
        throw cropError
      }
      /* otherwise fall back to uncropped render */
    }
    finally { cropDetectInFlight.delete(pageNum) }
  }
  const { bitmap, renderer } = await client.render({ page: pageNum - 1, width, height, renderer: settings.pdf.renderer }, revision, priority)
  try {
    if (!readerAlive || revision !== rasterRevision) throw new DOMException('Obsolete PDF raster', 'AbortError')
    const existing = bitmapCache.get(key)
    if (existing && existing.width > 0) return existing
    const canvas = document.createElement('canvas')
    canvas.width = bitmap.width
    canvas.height = bitmap.height
    canvas.style.width = `${w}px`
    canvas.style.height = `${h}px`
    const ctx = canvas.getContext('2d', { alpha: false })!
    ctx.drawImage(bitmap, 0, 0)
    canvas.dataset.renderer = renderer
    if (!bitmapCache.set(key, canvas, 256 + width * height * 4)) {
      canvas.width = canvas.height = 0
      throw new DOMException('PDF bitmap budget reserved for visible pages', 'AbortError')
    }
    return canvas
  } finally { bitmap.close() }
}
async function renderBitmapCanvas(pageNum: number, scale: number, priority = 0): Promise<HTMLCanvasElement> {
  const display = displaySizeOf(pageNum, scale)
  return renderRasterCanvas(pageNum, display.w, display.h, priority)
}

async function renderScrollPage(num: number, priority = 0) {
  if (!pdfDocOpen || num < 1 || num > pageCount.value || rendering.has(num)) return
  const holder = holderOf(num)
  if (!holder) return
  const scale = curScale.value
  const renderKey = renderKeyFor(num, scale)
  if (renderedScale.get(num) === renderKey && (holder.querySelector('canvas')?.width ?? 0) > 0) return
  rendering.add(num)
  const revision = rasterRevision
  try {
    const canvas = await renderBitmapCanvas(num, scale, priority)
    // 卸载、缩放或页组重建后, 旧 holder 已不在文档里: 丢弃结果而不是画进游离节点。
    if (!readerAlive || !pdfDocOpen || revision !== rasterRevision || scale !== curScale.value || holderOf(num) !== holder || !holder.isConnected) return
    holder.querySelector('.p-canvas')?.replaceChildren(canvas)
    renderedScale.set(num, renderKey)
    if (!mountedPages.has(num)) {
      mountedPages.add(num)
      syncMountedPageSet()
    }
    void renderPdmLinks(holder, num)
    void ensurePageTextModel(num)
  } finally {
    rendering.delete(num)
    if (!bookPaged.value) considerPdfEndOffer()
    if (readerAlive && !bookPaged.value && revision !== rasterRevision) updateViewport()
  }
}

async function renderPaged() {
  if (!pdfDocOpen || !pagedBox.value || !bookPaged.value) return
  const pages = pagedPages.value
  const epoch = pagedGotoEpoch
  // WebKit 的 8px 滚动条会在适宽/适高切换后改变另一轴的 client 尺寸。
  // 先让 holder 尺寸收敛，再绘制 canvas，避免短暂出现 4px 边缝。
  for (let pass = 0; pass < 3; pass++) {
    const next = pagedScale(pages)
    if (Math.abs(next - curScale.value) < 0.001) break
    curScale.value = next
    await nextTick()
    if (!readerAlive || epoch !== pagedGotoEpoch) return
  }
  if (pages !== pagedPages.value) return
  syncRasterView()
  const revision = rasterRevision
  bitmapCache.unpinAll()
  for (const page of pages) {
    const { w, h } = displaySizeOf(page, curScale.value)
    const { key } = rasterTargetFor(page, w, h, 0, DPR())
    bitmapCache.pin(key)
  }
  const unmounted = pages.filter(page => {
    const holder = holderOf(page)
    return !(renderedScale.get(page) === renderKeyFor(page, curScale.value) && holder && (holder.querySelector('canvas')?.width ?? 0) > 0)
  })
  if (unmounted.length > 0) {
    for (const page of unmounted) renderedScale.delete(page)
    await nextTick()
    if (!readerAlive || epoch !== pagedGotoEpoch) return
  }
  await Promise.all(pages.map(async page => {
    // 模式切换时，旧滚动 holder 可能仍有同页渲染任务；等它收尾后再画入新 holder。
    // 超出约 2 秒视为卡死的旧任务, 不阻塞本轮页组渲染。
    for (let ticks = 0; rendering.has(page) && ticks < 120 && readerAlive; ticks++) {
      await new Promise(resolve => setTimeout(resolve, 16))
    }
    if (!readerAlive || epoch !== pagedGotoEpoch || revision !== rasterRevision) return
    await renderScrollPage(page).catch(reportRasterError)
  }))
  if (!readerAlive || epoch !== pagedGotoEpoch || revision !== rasterRevision) return
  pagedBox.value?.scrollTo({ top: 0, left: 0 })
  considerPdfEndOffer()
  const nextKey = pages.join(',')
  const pageChanged = lastRenderedPagedKey !== '' && lastRenderedPagedKey !== nextKey
  lastRenderedPagedKey = nextKey
  if (pageChanged && einkRuntime.value) {
    requestAnimationFrame(() => requestAnimationFrame(() => {
      if (readerAlive) onyxEpd.notifyPageTurn()
    }))
  }
  const prefetchCandidates = new Set<number>()
  if (pages.length) {
    const first = pages[0]!
    const last = pages[pages.length - 1]!
    if (last < pageCount.value) for (const p of spreadOf(last + 1)) prefetchCandidates.add(p)
    if (first > 1) for (const p of spreadOf(first - 1)) prefetchCandidates.add(p)
    for (const p of pages) prefetchCandidates.delete(p)
  }
  if (prefetchCandidates.size) schedulePrefetchRender(Array.from(prefetchCandidates), true)
}

let lastRenderedPagedKey = ''
let pagedGotoEpoch = 0

async function pagedGoto(page: number) {
  const epoch = ++pagedGotoEpoch
  const pages = spreadOf(page)
  const next = pages[0]
  pageInput.value = String(next)
  if (next === currentPage.value && pages.every(p => holderOf(p))) {
    await renderPaged()
    return
  }
  const targetScale = pagedScale(pages)
  const readyCanvases = new Map<number, { renderKey: string; canvas: HTMLCanvasElement }>()
  if (pdfDocOpen && targetScale > 0) {
    await Promise.all(pages.map(async p => {
      const canvas = await renderBitmapCanvas(p, targetScale, 0).catch(err => {
        reportRasterError(err)
        return null
      })
      if (canvas && canvas.width > 0) {
        readyCanvases.set(p, { renderKey: renderKeyFor(p, targetScale), canvas })
      }
    }))
  }
  if (!readerAlive || epoch !== pagedGotoEpoch) return
  selection.value = null
  currentPage.value = next
  if (targetScale > 0) curScale.value = targetScale
  await nextTick()
  if (!readerAlive || epoch !== pagedGotoEpoch) return
  for (const p of pages) {
    const entry = readyCanvases.get(p)
    const holder = entry ? holderOf(p) : undefined
    if (entry && holder && entry.canvas.width > 0 && Math.abs(targetScale - curScale.value) < 0.001) {
      holder.querySelector('.p-canvas')?.replaceChildren(entry.canvas)
      renderedScale.set(p, entry.renderKey)
      if (!mountedPages.has(p)) {
        mountedPages.add(p)
        syncMountedPageSet()
      }
      renderPdmLinks(holder, p)
    }
  }
  await renderPaged()
}

/**
 * 页面当前按哪种阅读方式 / 页布局排好的。生效值 (mode / spreadMode) 可能因旋转屏幕、
 * 放映进出等在别处改变, syncPdfLayout 比对二者, 只在不一致时重排一次 (幂等, 可重复调用)。
 * null 表示文档尚未完成首次排版。
 */
let laidOut: { mode: 'paged' | 'scroll'; spreadMode: 'single' | 'facing' | 'book' } | null = null
function markLaidOut() {
  laidOut = { mode: mode.value, spreadMode: spreadMode.value }
}

async function syncPdfLayout() {
  if (!laidOut) return
  const next = { mode: mode.value, spreadMode: spreadMode.value }
  if (next.mode === laidOut.mode && next.spreadMode === laidOut.spreadMode) return
  const modeChanged = next.mode !== laidOut.mode
  laidOut = next
  // 重排版式 (reflow) 不分翻页 / 滚动, 回到原版时按当时的生效值排
  if (pdfLayout.value !== 'original') return
  pagedGotoEpoch++
  renderedScale.clear()
  await nextTick()
  if (modeChanged) {
    if (next.mode === 'paged') {
      await pagedGoto(currentPage.value)
    } else {
      attachScrollListener()
      await nextTick()
      await relayout(true)
      scrollGoto(currentPage.value)
      updateViewport()
    }
    observeActiveViewport()
  } else if (bookPaged.value) {
    currentPage.value = spreadOf(currentPage.value)[0]
    await renderPaged()
  } else {
    await relayout(true)
  }
}

/** 竖屏锁定中改翻页 / 双页: 照常保存, 但提示横屏后才生效 */
function noteLockedChoice() {
  if (pdfEffective.value.portraitLocked) toast(t('reader.portraitLockedToast'))
}

async function switchMode(next: 'paged' | 'scroll') {
  if (settings.pdf.mode === next && mode.value === next) return
  stopAutoRead()
  settings.pdf.mode = next
  if (next === 'paged' && restoredZoom == null && zoom.value === 'fit-width') {
    zoom.value = settings.pdf.fit === 'fitH' ? 'fit-page' : 'fit-width'
  }
  if (mode.value !== next) noteLockedChoice()
  await syncPdfLayout()
}

async function setSpreadMode(next: 'single' | 'facing' | 'book') {
  settings.pdf.spreadMode = next
  if (spreadMode.value !== next) noteLockedChoice()
  await syncPdfLayout()
}

// 旋转屏幕 / 拖动窗口跨过竖屏阈值、切换「竖屏时单页滚动」: 按新的生效值重排, 停在当前页
watch(() => pdfEffective.value.portraitLocked, () => {
  stopAutoRead()
  void syncPdfLayout()
})

async function setPagedFit(fit: 'fitH' | 'fitW') {
  settings.pdf.fit = fit
  await applyZoom(fit === 'fitH' ? 'fit-page' : 'fit-width')
}

// 渲染器链接缓存 (换书/卸载清空)
const pageLinksCache = new Map<number, PdmLink[]>()
const pdfEpdLifecycle = useEpdLifecycleCoordinator(() => einkRuntime.value)
const pdfCitationPeek = usePdfCitationPeek(async page => {
  try { return await pageTextFor(page) } catch { return '' }
})
function jumpFromCitationPeek(page: number, y: number) {
  pdfCitationPeek.closePeek()
  pdfEpdLifecycle.afterOverlayClose('regal')
  pushBack()
  gotoPage(page, false, y)
}
function closeCitationPeek() {
  pdfCitationPeek.closePeek()
  pdfEpdLifecycle.afterOverlayClose('regal')
}
/** MuPDF Worker 链接层: 内链速览卡片 + 外链系统浏览器 */
async function renderPdmLinks(holder: HTMLElement, num: number) {
  const host = holder.querySelector<HTMLElement>('.p-links')
  if (!host || !pdfDocOpen || !rasterClient) return
  host.replaceChildren()
  const display = displaySizeOf(num)
  let links = pageLinksCache.get(num)
  if (!links) {
    try {
      links = await rasterClient.getLinks(num - 1, rasterRevision, 1)
    } catch {
      return
    }
    if (!readerAlive || !holder.isConnected) return
    pageLinksCache.set(num, links)
  }
  for (const ln of links) {
    const el = document.createElement('a')
    el.className = 'p-link'
    el.style.left = `${ln.x * display.sx}px`
    el.style.top = `${ln.y * display.sy}px`
    el.style.width = `${ln.w * display.sx}px`
    el.style.height = `${ln.h * display.sy}px`
    if (ln.url) {
      el.title = ln.url
      el.addEventListener('click', e => {
        e.preventDefault()
        openExternal(ln.url!)
      })
    } else if (ln.destPage != null) {
      el.addEventListener('click', e => {
        e.preventDefault()
        const targetScale = displaySizeOf(ln.destPage! + 1).sy
        const targetY = Math.max(0, (ln.destY ?? 0) * targetScale - 60)
        void pdfCitationPeek.openPeek(ln.destPage! + 1, targetY, `第 ${ln.destPage! + 1} 页`)
      })
    }
    host.append(el)
  }
}

function evictFarPages(center: number) {
  let changed = false
  for (const num of Array.from(mountedPages)) {
    if (Math.abs(num - center) <= KEEP) continue
    const holder = holderOf(num)
    if (holder) {
      holder.querySelector('.p-canvas')?.replaceChildren()
      holder.querySelector('.p-links')?.replaceChildren()
    }
    renderedScale.delete(num)
    if (mountedPages.delete(num)) changed = true
  }
  if (changed) syncMountedPageSet()
}

function pageAtScrollOffset(viewportOffset: number): number {
  const el = scroller.value
  const layout = scrollGroupLayout.value
  if (!el || !layout.length) return 1
  const anchor = el.scrollTop + viewportOffset
  let lo = 0
  let hi = layout.length - 1
  while (lo < hi) {
    const mid = Math.floor((lo + hi) / 2)
    const group = layout[mid]
    if (anchor > group.top + group.height) lo = mid + 1
    else hi = mid
  }
  return layout[lo]?.pages[0] ?? 1
}

function pageAtCenter(): number {
  return pageAtScrollOffset((scroller.value?.clientHeight ?? 0) / 2)
}

function updateViewport() {
  const cur = pageAtCenter()
  if (cur !== currentPage.value) currentPage.value = cur
  syncRasterView()
  const activeGroup = scrollGroupLayout.value.findIndex(group => group.pages.includes(cur))
  const nearby = scrollGroupLayout.value.slice(
    Math.max(0, activeGroup - 1),
    Math.min(scrollGroupLayout.value.length, activeGroup + 3),
  )
  // 当前页组立即渲染；相邻页组的预载放到后续宏任务里逐页进行，
  // 否则所有页面会挤在同一条微任务链里, 首页要等预载页全部栅格化后才能上屏。
  const active = scrollGroupLayout.value[activeGroup]
  const top = scroller.value?.scrollTop ?? 0
  const bottom = top + (scroller.value?.clientHeight ?? 0)
  const visible = scrollGroupLayout.value.filter(group => group === active || (group.top < bottom && group.top + group.height > top))
  // PERF-REVIEW-001: visibility owns pins even when a prefetched canvas skips rendering.
  bitmapCache.unpinAll()
  for (const page of visible.flatMap(group => group.pages)) {
    const { w, h } = displaySizeOf(page, curScale.value)
    const { key } = rasterTargetFor(page, w, h, 0, DPR())
    bitmapCache.pin(key)
    bitmapCache.get(key)
  }
  // 渲染拒绝 (文档已关闭等) 不能变成未处理 Promise; 下一次可见性更新会重试。
  for (const group of visible) {
    for (const page of group.pages) renderScrollPage(page).catch(reportRasterError)
  }
  schedulePrefetchRender(nearby.filter(group => !visible.includes(group)).flatMap(group => group.pages))
  evictFarPages(cur)
}

const prefetchQueue: Array<{ page: number; cacheOnly: boolean }> = []
let prefetchDraining = false
function schedulePrefetchRender(pages: number[], cacheOnly = false) {
  prefetchQueue.splice(0, prefetchQueue.length, ...pages.slice(0, 6).map(page => ({ page, cacheOnly })))
  if (prefetchDraining || prefetchQueue.length === 0) return
  prefetchDraining = true
  const drain = () => {
    if (!readerAlive || prefetchQueue.length === 0) {
      prefetchDraining = false
      return
    }
    const item = prefetchQueue.shift()!
    // 用户已经滚远的页面不再预载, 交给下一次 updateViewport 决定。
    if (Math.abs(item.page - currentPage.value) > 8) {
      drain()
      return
    }
    const task = item.cacheOnly && !holderOf(item.page)
      ? renderBitmapCanvas(item.page, curScale.value, 1).then(() => undefined)
      : renderScrollPage(item.page, 1)
    // 每页之间让出主线程, 让首屏 paint / 滚动事件先执行。
    task
      .catch(reportRasterError)
      .then(() => setTimeout(drain, 0))
  }
  setTimeout(drain, 0)
}

function onScroll() {
  if (einkRuntime.value) {
    if (performance.now() < discreteScrollUntil) {
      if (!discreteScrollNotified) {
        discreteScrollNotified = true
        requestAnimationFrame(() => {
          if (readerAlive) onyxEpd.notifyPageTurn()
        })
      }
    } else {
      const now = performance.now()
      if (now - lastScrollFastModeAt >= 80) {
        lastScrollFastModeAt = now
        onyxEpd.enterFastMode('scroll', 'du')
        onyxEpd.scheduleExitFastMode(180)
      }
    }
  }
  if (scrollScheduled) return
  scrollScheduled = true
  requestAnimationFrame(() => {
    scrollScheduled = false
    updateViewport()
    updateCurrentTocPosition()
    considerPdfEndOffer()
  })
}

let listenedScroller: HTMLElement | undefined
function attachScrollListener() {
  if (listenedScroller === scroller.value) return
  listenedScroller?.removeEventListener('scroll', onScroll)
  listenedScroller = scroller.value
  listenedScroller?.addEventListener('scroll', onScroll, { passive: true })
}

function observeActiveViewport() {
  if (!resizeObserver) return
  resizeObserver.disconnect()
  const viewport = pdfLayout.value === 'reflow'
    ? reflowScroller.value
    : bookPaged.value ? pagedBox.value : scroller.value
  if (viewport) resizeObserver.observe(viewport)
}

function pageTop(n: number): number {
  return scrollPageLayout.value[n - 1]?.top ?? scrollStartPadding.value
}

function scrollGoto(n: number, smooth = false, yOffsetPx = 0) {
  const clamped = Math.min(Math.max(1, n || 1), pageCount.value)
  const useSmooth = smooth && !einkRuntime.value
  const el = scroller.value
  if (!el) return
  const prevTop = el.scrollTop
  const nextTop = Math.max(0, pageTop(clamped) + yOffsetPx)
  if (Math.abs(nextTop - prevTop) > 0.5) beginDiscreteScrollTurn()
  el.scrollTo({ top: nextTop, behavior: useSmooth ? 'smooth' : 'auto' })
  if (Math.abs(el.scrollTop - prevTop) <= 0.5) discreteScrollUntil = 0
}

function gotoPage(n: number, smooth = false, yOffsetPx = 0) {
  cancelPdfEndNavigation()
  if (pdfLayout.value === 'reflow') reflowGoto(n, smooth)
  else if (bookPaged.value) void pagedGoto(n)
  else scrollGoto(n, smooth, yOffsetPx)
}

async function applyZoom(next: PdfZoom) {
  pagedGotoEpoch++
  zoom.value = next
  localStorage.setItem(ZOOM_KEY, String(next))
  // 先让适配模式的无边距样式生效，再读取 clientWidth/clientHeight 计算精确倍率。
  await nextTick()
  if (bookPaged.value) {
    renderedScale.clear()
    await renderPaged()
  } else {
    await relayout(true)
  }
}

function zoomStep(dir: 1 | -1) {
  const cur = typeof zoom.value === 'number' ? zoom.value : curScale.value / CSS_PX_PER_PT
  const fuzz = 0.0001
  const next = dir > 0
    ? SUMATRA_ZOOM_LEVELS.find(level => level > cur + fuzz) ?? SUMATRA_ZOOM_LEVELS.at(-1)!
    : [...SUMATRA_ZOOM_LEVELS].reverse().find(level => level < cur - fuzz) ?? SUMATRA_ZOOM_LEVELS[0]
  void applyZoom(next)
}

/** SumatraPDF 的离散缩放阶梯；当前整页 Canvas 的安全上限为 400%。 */
const SUMATRA_ZOOM_LEVELS = [0.0833, 0.125, 0.18, 0.25, 0.3333, 0.5, 0.6667, 0.75, 1, 1.25, 1.5, 2, 3, 4]
const ZOOM_PRESETS = [0.125, 0.25, 0.5, 0.6667, 0.75, 1, 1.25, 1.5, 2, 3, 4]
const zoomMenu = ref(false)
const pdfContrastKey = `pagewise:pdf-contrast:${bookId}`
function loadPdfContrast(): 'normal' | 'dark' | 'bleach' {
  try {
    const saved = localStorage.getItem(pdfContrastKey)
    return saved === 'dark' || saved === 'bleach' ? saved : 'normal'
  } catch { return 'normal' }
}
const pdfContrast = ref<'normal' | 'dark' | 'bleach'>(loadPdfContrast())
watch(pdfContrast, value => {
  try { localStorage.setItem(pdfContrastKey, value) } catch { /* ignore */ }
})
const pdfContrastLabel = computed(() => {
  if (settings.language === 'en') {
    return pdfContrast.value === 'dark' ? 'Darken' : pdfContrast.value === 'bleach' ? 'Bleach' : 'Normal'
  }
  return pdfContrast.value === 'dark' ? '加黑' : pdfContrast.value === 'bleach' ? '漂白' : '原版'
})
function cyclePdfContrast() {
  pdfContrast.value = pdfContrast.value === 'normal' ? 'dark' : pdfContrast.value === 'dark' ? 'bleach' : 'normal'
}
const formatPdfClock = () => {
  try {
    return new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', hour12: false })
  } catch {
    return ''
  }
}
const pdfClock = ref(formatPdfClock())
const pdfClockTimer = setInterval(() => {
  const next = formatPdfClock()
  if (next && next !== pdfClock.value) pdfClock.value = next
}, 30000)

function pickZoom(z: PdfZoom) {
  zoomMenu.value = false
  void applyZoom(z)
}

function zoomPercentLabel(value: number) {
  const percent = value * 100
  return `${Number.isInteger(percent) ? percent : percent.toFixed(2).replace(/0+$/, '')}%`
}

const isMacPlatform = typeof navigator !== 'undefined'
  && /Mac|iPhone|iPad|iPod/i.test(navigator.platform)
const primaryShortcutLabel = isMacPlatform ? '⌘' : 'Ctrl'
const shortcutsOpen = ref(false)
const shortcutMenu = ref<HTMLElement>()
const shortcutRows = computed(() => getPdfShortcutHelpRows({
  isPaper: false,
  pdfLayout: pdfLayout.value,
}, isMacPlatform).map(row => ({ ...row, label: t(row.labelKey) })))

function changeReaderZoom(dir: 1 | -1) {
  zoomMenu.value = false
  if (pdfLayout.value === 'reflow') {
    settings.reader.fontSize = Math.min(36, Math.max(12, settings.reader.fontSize + dir * 2))
  } else {
    zoomStep(dir)
  }
}

function resetReaderZoom() {
  zoomMenu.value = false
  if (pdfLayout.value === 'reflow') settings.reader.fontSize = 18
  else void applyZoom('fit-page')
}

async function toggleShortcutGuide() {
  shortcutsOpen.value = !shortcutsOpen.value
  zoomMenu.value = false
  typographyOpen.value = false
  if (shortcutsOpen.value) {
    await nextTick()
    shortcutMenu.value?.focus()
  }
}

function onShortcutGuideKeydown(event: KeyboardEvent) {
  event.stopPropagation()
  if (event.key === 'Escape') {
    event.preventDefault()
    shortcutsOpen.value = false
  }
}

/* ---- 文件操作 / 属性 / 全屏 / 幻灯片 ---- */
const paperRoot = ref<HTMLElement>()
const moreMenu = ref(false)
const propertiesOpen = ref(false)
const isFullscreen = ref(false)
let fullscreenWindowUnlisten: (() => void) | undefined
let presentationRestore: {
  mode: 'paged' | 'scroll'
  spreadMode: 'single' | 'facing' | 'book'
  zoom: PdfZoom
  wasFullscreen: boolean
} | null = null

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return t('reader.unknown')
  const units = ['B', 'KB', 'MB', 'GB']
  let value = bytes
  let unit = 0
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024
    unit++
  }
  return `${value >= 10 || unit === 0 ? value.toFixed(0) : value.toFixed(1)} ${units[unit]}`
}

function formatPdfDate(value: string): string {
  if (!value) return ''
  const match = value.match(/D:?(\d{4})(\d{2})?(\d{2})?(\d{2})?(\d{2})?(\d{2})?/)
  if (!match) return value
  const [, year, month = '01', day = '01', hour = '00', minute = '00'] = match
  return `${year}-${month}-${day} ${hour}:${minute}`
}

const propertyRows = computed(() => {
  const first = dimensionsOf(1)
  const mmW = first.w / 72 * 25.4
  const mmH = first.h / 72 * 25.4
  const value = (tag: string) => pdfMetaInfo[tag] || ''
  return [
    { label: t('reader.fileName'), value: meta.value?.fileName || t('reader.unknown') },
    { label: t('reader.fileSize'), value: formatBytes(sourcePdfBlob?.size ?? 0) },
    { label: t('reader.pdfVersion'), value: sourcePdfVersion.value || t('reader.unknown') },
    { label: t('reader.pageCount'), value: String(pageCount.value) },
    { label: t('reader.pageSize'), value: `${mmW.toFixed(1)} × ${mmH.toFixed(1)} mm · ${Math.round(first.w)} × ${Math.round(first.h)} pt` },
    { label: t('reader.documentTitle'), value: value('Title') || meta.value?.title || t('reader.unknown') },
    { label: t('reader.documentAuthor'), value: value('Author') || meta.value?.author || t('reader.unknown') },
    { label: t('reader.subject'), value: value('Subject') },
    { label: t('reader.keywords'), value: value('Keywords') },
    { label: t('reader.creator'), value: value('Creator') },
    { label: t('reader.producer'), value: value('Producer') },
    { label: t('reader.createdAt'), value: formatPdfDate(value('CreationDate')) },
    { label: t('reader.modifiedAt'), value: formatPdfDate(value('ModDate')) },
  ].filter(row => row.value)
})

async function printDocument() {
  moreMenu.value = false
  try {
    const blob = sourcePdfBlob ?? await (await getStorage()).getBookFile(bookId)
    await printPdf(blob)
    toast(t('reader.printOpened'), 'success')
  } catch {
    toast(t('reader.printFailed'), 'error')
  }
}

async function saveDocumentAs() {
  moreMenu.value = false
  try {
    const blob = sourcePdfBlob ?? await (await getStorage()).getBookFile(bookId)
    const saved = await savePdfAs(blob, meta.value?.fileName || meta.value?.title || 'document.pdf')
    if (saved) toast(t('reader.savedAs'), 'success')
  } catch (error: any) {
    toast(t('reader.saveFailed', { msg: error?.message ?? error }), 'error', 5000)
  }
}

function choosePdfToOpen() {
  if (!openingPdf) pdfOpenInput.value?.click()
}

function isCurrentReaderRequest(initiatingRoute: string): boolean {
  return readerAlive && router.currentRoute.value.fullPath === initiatingRoute
}

async function onPdfOpenPicked(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  if (detectFormat(file.name) !== 'pdf') {
    toast(t('reader.openPdfOnly'), 'error', 5000)
    return
  }
  if (openingPdf) return
  openingPdf = true
  const initiatingRoute = router.currentRoute.value.fullPath
  const collectionRoute = backTarget
  const collectionFullPath = router.resolve(collectionRoute).fullPath
  try {
    const { initMupdf } = await import('../services/mupdf')
    const mupdf = await initMupdf()
    const probe = mupdf.Document.openDocument(await file.arrayBuffer(), 'application/pdf')
    try {
      if (probe.countPages() <= 0) throw new Error(t('reader.cantOpenPdf'))
    } finally {
      probe.destroy()
    }
    if (!isCurrentReaderRequest(initiatingRoute)) return

    const result = await importFile(file, '本地导入', {
      kind: 'book',
    })
    if (!isCurrentReaderRequest(initiatingRoute)) return
    if (!result.ok || !result.bookId) throw new Error(result.error || t('reader.openPdfFailed'))
    await library.refresh()
    if (!isCurrentReaderRequest(initiatingRoute)) return
    await router.replace(collectionRoute)
    if (router.currentRoute.value.fullPath !== collectionFullPath) return
    await router.push(`/read-pdf/${result.bookId}`)
  } catch (error: any) {
    if (isCurrentReaderRequest(initiatingRoute)) {
      toast(t('reader.openPdfFailedWithMessage', { msg: error?.message ?? error }), 'error', 5000)
    }
  } finally {
    openingPdf = false
  }
}

async function openDocumentFolder() {
  moreMenu.value = false
  if (!meta.value) return
  if (!isTauri()) {
    toast(t('reader.openFolderWebHint'), 'error', 5000)
    return
  }
  try {
    await revealStoredBook(meta.value)
  } catch {
    toast(t('reader.openFolderFailed'), 'error', 5000)
  }
}

function openProperties() {
  moreMenu.value = false
  propertiesOpen.value = true
}

async function setFullscreen(enabled: boolean) {
  const el = paperRoot.value as any
  try {
    if (enabled) {
      if (document.fullscreenElement) return
      if (el?.requestFullscreen) await el.requestFullscreen()
      else if (el?.webkitRequestFullscreen) await el.webkitRequestFullscreen()
      else throw new Error('no element fullscreen')
    } else if (document.fullscreenElement) {
      await document.exitFullscreen()
    } else {
      throw new Error('no document fullscreen')
    }
    isFullscreen.value = enabled
  } catch {
    // WKWebView 元素全屏不可用时退回无边框窗口全屏。
    try {
      const { getCurrentWindow } = await import('@tauri-apps/api/window')
      await getCurrentWindow().setFullscreen(enabled)
      isFullscreen.value = enabled
    } catch { /* Web 端且元素全屏失败: 忽略 */ }
  }
}

async function toggleFullscreen() {
  if (presentationMode.value) {
    await exitPresentation()
    return
  }
  await setFullscreen(!isFullscreen.value)
}

async function enterPresentation() {
  moreMenu.value = false
  if (presentationMode.value) return
  // 记下用户保存的设置 (而非竖屏下的生效值), 退出放映时原样恢复
  presentationRestore = {
    mode: settings.pdf.mode,
    spreadMode: settings.pdf.spreadMode,
    zoom: zoom.value,
    wasFullscreen: isFullscreen.value,
  }
  presentationMode.value = true
  // 放映不受竖屏锁定: 先按解除锁定后的生效值排好, 下面再切到整页单页
  await syncPdfLayout()
  if (pdfLayout.value === 'reflow') await switchPdfLayout('original')
  if (mode.value !== 'paged') await switchMode('paged')
  if (spreadMode.value !== 'single') await setSpreadMode('single')
  await applyZoom('fit-page')
  if (!isFullscreen.value) await setFullscreen(true)
}

async function exitPresentation(exitFullscreen = true) {
  if (!presentationMode.value) return
  const restore = presentationRestore
  presentationMode.value = false
  presentationRestore = null
  if (exitFullscreen && !restore?.wasFullscreen && isFullscreen.value) {
    await setFullscreen(false)
  }
  if (!restore) {
    await syncPdfLayout()
    return
  }
  stopAutoRead()
  settings.pdf.mode = restore.mode
  settings.pdf.spreadMode = restore.spreadMode
  // 竖屏锁定会在这里重新生效
  await syncPdfLayout()
  await applyZoom(restore.zoom)
}

function onFullscreenChange() {
  const active = Boolean(document.fullscreenElement)
  const wasFullscreen = isFullscreen.value
  isFullscreen.value = active
  if (wasFullscreen && !active && presentationMode.value) void exitPresentation(false)
}

let relayoutSession = 0

/** 重算缩放并保持当前页锚点 (页内比例) */
async function relayout(force = false) {
  cancelPdfEndNavigation()
  pagedGotoEpoch++
  const el = scroller.value
  if (!el) return
  const next = typeof zoom.value === 'number' ? fixedZoomScale(zoom.value) : fitScale(zoom.value)
  if (!force && Math.abs(next - curScale.value) < 0.001) return
  const session = ++relayoutSession
  const anchorPage = currentPage.value
  const anchorHeight = displaySizeOf(anchorPage).h
  const frac = anchorHeight ? (el.scrollTop - pageTop(anchorPage)) / anchorHeight : 0
  for (let pass = 0; pass < 3; pass++) {
    const settled = typeof zoom.value === 'number' ? fixedZoomScale(zoom.value) : fitScale(zoom.value)
    if (pass > 0 && Math.abs(settled - curScale.value) < 0.001) break
    curScale.value = settled
    renderedScale.clear()
    await nextTick()
    if (session !== relayoutSession) return
  }
  scrollGoto(anchorPage, false, frac * displaySizeOf(anchorPage).h)
  updateViewport()
}

/* ================= 页码 / 进度 ================= */

watch(currentPage, cur => {
  pageInput.value = String(cur)
  clearTimeout(settleTimer)
  settleTimer = setTimeout(onPageSettled, 600)
})

function onPageSettled() {
  clearTimeout(saveTimer)
  if (!readerAlive || !pdfPositionReady) return
  saveTimer = setTimeout(() => { void persistProgress().catch(reportProgressError) }, 400)
}

function reportProgressError() {
  if (progressErrorShown) return
  progressErrorShown = true
  toast(t('reader.progressSaveFailed'), 'error')
}

/** 串行写入当前页: 快速跳转时乱序回包不能把新位置写成旧页码; 已写入的同一位置不重复写。 */
function persistProgress(): Promise<void> {
  if (!pdfPositionReady) return Promise.resolve()
  const location = String(currentPage.value)
  const fraction = pageCount.value ? currentPage.value / pageCount.value : 0
  onyxNativeAccelerator.stageReadingCheckpoint(bookId, location, fraction, 0)
  const key = `${location}|${pageCount.value}`
  if (key === lastSavedProgress) return progressWrite.then(() => { /* 已落库 */ })
  const write = progressWrite.then(() => library.saveProgress(bookId, location, fraction))
  progressWrite = write.catch(() => { /* 保留链, 不吞掉本次失败 */ })
  return write.then(() => { lastSavedProgress = key })
}

/** 取消防抖并立即保存: 返回/切后台/卸载时调用, 避免丢最后一次定位。 */
function flushProgress(): Promise<void> {
  clearTimeout(settleTimer)
  clearTimeout(saveTimer)
  return persistProgress()
}

function jumpTo() {
  const n = parseInt(pageInput.value, 10)
  if (Number.isFinite(n)) {
    const target = Math.min(Math.max(n, 1), pageCount.value)
    if (target !== currentPage.value) pushBack()
    gotoPage(target)
  } else {
    pageInput.value = String(currentPage.value)
  }
}

function onPdfPageInputEnter(e: KeyboardEvent) {
  if (e.isComposing || e.keyCode === 229) return
  jumpTo()
}

function onPdfScrubInput(e: Event) {
  const val = parseInt((e.target as HTMLInputElement).value, 10)
  if (!Number.isFinite(val)) return
  onyxEpd.enterFastMode('pdf-scrub', 'du')
  onyxEpd.scheduleExitFastMode(300)
  pdfScrubPreviewPage.value = Math.min(Math.max(val, 1), pageCount.value || 1)
}

function onPdfScrubCommit(e: Event) {
  const val = parseInt((e.target as HTMLInputElement).value, 10)
  pdfScrubPreviewPage.value = null
  onyxEpd.scheduleExitFastMode(180)
  if (!Number.isFinite(val)) return
  const target = Math.min(Math.max(val, 1), pageCount.value || 1)
  if (target !== currentPage.value) pushBack()
  gotoPage(target)
}

function prevPage() {
  markPdfEndInput()
  if (pdfLayout.value === 'reflow') {
    if (einkRuntime.value) scrollByScreen(-1)
    else reflowStep(-1)
  } else if (bookPaged.value && academicTwoColEnabled.value && spreadMode.value === 'single') {
    const step = nextAcademicStep(currentPage.value, academicQuadrant.value, pageCount.value, -1)
    if (!step) return
    academicQuadrant.value = step.quadrant
    if (step.page !== currentPage.value) void pagedGoto(step.page)
    else if (einkRuntime.value) onyxEpd.notifyPageTurn()
  } else if (bookPaged.value) {
    void pagedGoto(pagedPages.value[0] - 1)
  } else {
    scrollByScreen(-1, true)
  }
}
function nextPage() {
  markPdfEndInput()
  if (pdfLayout.value === 'reflow') {
    if (einkRuntime.value) scrollByScreen(1)
    else reflowStep(1)
  } else if (bookPaged.value && academicTwoColEnabled.value && spreadMode.value === 'single') {
    const step = nextAcademicStep(currentPage.value, academicQuadrant.value, pageCount.value, 1)
    if (!step) return
    academicQuadrant.value = step.quadrant
    if (step.page !== currentPage.value) void pagedGoto(step.page)
    else if (einkRuntime.value) onyxEpd.notifyPageTurn()
  } else if (bookPaged.value) {
    const next = (pagedPages.value.at(-1) ?? currentPage.value) + 1
    if (next <= pageCount.value) void pagedGoto(next)
  } else {
    scrollByScreen(1, true)
  }
}

/* ================= 跳转返回 (引文 / 目录跳转后回到原位) ================= */

const backStack = ref<number[]>([])
const forwardStack = ref<number[]>([])

function pushBack() {
  const position = currentNavPosition()
  if (position == null) return
  if (backStack.value[backStack.value.length - 1] === position) return
  backStack.value.push(position)
  if (backStack.value.length > 20) backStack.value.shift()
  forwardStack.value = []
}

const pdfBackLabel = computed(() => {
  const pos = backStack.value[backStack.value.length - 1]
  return pos != null && pos < 0 ? `P${-pos}` : ''
})
const pdfForwardLabel = computed(() => {
  const pos = forwardStack.value[forwardStack.value.length - 1]
  return pos != null && pos < 0 ? `P${-pos}` : ''
})
const activeAcademicQuadLabel = computed(() =>
  academicTwoColEnabled.value && spreadMode.value === 'single' && bookPaged.value
    ? `栏${academicQuadrant.value + 1}/4`
    : ''
)

function currentNavPosition(): number | null {
  if (bookPaged.value) return -currentPage.value
  if (pdfLayout.value === 'reflow') return reflowScroller.value?.scrollTop ?? null
  return scroller.value?.scrollTop ?? null
}

function restoreNavPosition(position: number) {
  if (position < 0) gotoPage(-position)
  else if (pdfLayout.value === 'reflow') reflowScroller.value?.scrollTo({ top: position })
  else scroller.value?.scrollTo({ top: position })
}

function goBack() {
  const position = backStack.value.pop()
  const current = currentNavPosition()
  if (position == null || current == null) return
  forwardStack.value.push(current)
  restoreNavPosition(position)
}

function goForward() {
  const position = forwardStack.value.pop()
  const current = currentNavPosition()
  if (position == null || current == null) return
  backStack.value.push(current)
  restoreNavPosition(position)
}

async function openExternal(url: string) {
  try {
    const { openUrl } = await import('@tauri-apps/plugin-opener')
    await openUrl(url)
  } catch {
    window.open(url, '_blank', 'noopener')
  }
}

/* ================= 目录 (PDF 内嵌大纲) ================= */

const tocOpen = ref(false)
const thumbnailOpen = ref(false)
const annoOpen = ref(false)
const tocItems = ref<TocItem[]>([])
const currentTocPage = ref(1)
const currentTocOffsetPt = ref(0)
const drawerOpen = computed(() => tocOpen.value || thumbnailOpen.value || annoOpen.value)

interface TocDestination {
  href: string
  page: number
  y: number
}

function tocDestinationOf(href: string): TocDestination | null {
  const [pageText, yText] = href.split('|')
  const page = Number.parseInt(pageText, 10)
  if (!Number.isFinite(page)) return null
  const parsedY = Number.parseFloat(yText ?? '')
  return { href, page, y: Number.isFinite(parsedY) ? Math.max(0, parsedY) : 0 }
}

function flattenTocDestinations(items: TocItem[]): TocDestination[] {
  const destinations: TocDestination[] = []
  for (const item of items) {
    if (item.href) {
      const destination = tocDestinationOf(item.href)
      if (destination) destinations.push(destination)
    }
    if (item.subitems?.length) destinations.push(...flattenTocDestinations(item.subitems))
  }
  return destinations
}

const tocDestinations = computed(() => flattenTocDestinations(tocItems.value))
const tocPageEntries = computed(() => {
  const entries: Array<{ label: string; page: number }> = []
  const walk = (items: TocItem[]) => {
    for (const item of items) {
      if (item.href) {
        const dest = tocDestinationOf(item.href)
        if (dest) entries.push({ label: item.label, page: dest.page })
      }
      if (item.subitems?.length) walk(item.subitems)
    }
  }
  walk(tocItems.value)
  return entries.sort((a, b) => a.page - b.page)
})
function chapterTitleForPage(page: number): string {
  let matched = ''
  for (const entry of tocPageEntries.value) {
    if (entry.page <= page) matched = entry.label
    else break
  }
  return matched
}
const currentTocHref = computed(() => {
  const currentPosition = { page: currentTocPage.value, y: currentTocOffsetPt.value }
  let active: TocDestination | undefined
  for (const destination of tocDestinations.value) {
    const isReached = destination.page < currentPosition.page
      || (destination.page === currentPosition.page && destination.y <= currentPosition.y)
    if (!isReached) continue
    if (
      !active
      || destination.page > active.page
      || (destination.page === active.page && destination.y >= active.y)
    ) active = destination
  }
  return active?.href
})

function updateCurrentTocPosition() {
  if (!tocOpen.value) return
  if (pdfLayout.value === 'reflow') {
    currentTocPage.value = currentPage.value
    currentTocOffsetPt.value = 0
    return
  }
  const viewport = bookPaged.value ? pagedBox.value : scroller.value
  if (!viewport) {
    currentTocPage.value = currentPage.value
    currentTocOffsetPt.value = 0
    return
  }
  const viewportRect = viewport.getBoundingClientRect()
  const focusY = viewportRect.top + Math.min(60, viewportRect.height / 2)
  const page = bookPaged.value ? currentPage.value : pageAtScrollOffset(focusY - viewportRect.top)
  const holder = holderOf(page)
  currentTocPage.value = page
  if (!holder) {
    currentTocOffsetPt.value = 0
    return
  }
  const holderRect = holder.getBoundingClientRect()
  const offsetPx = Math.min(Math.max(0, focusY - holderRect.top), holderRect.height)
  currentTocOffsetPt.value = offsetPx / displaySizeOf(page).sy
}

function scheduleCurrentTocPositionUpdate() {
  if (tocPositionScheduled) return
  tocPositionScheduled = true
  requestAnimationFrame(() => {
    tocPositionScheduled = false
    updateCurrentTocPosition()
  })
}

type DrawerTab = 'toc' | 'thumbnails' | 'annotations'

function closeDrawer() {
  tocOpen.value = false
  thumbnailOpen.value = false
  annoOpen.value = false
}

function setDrawerTab(tab: DrawerTab) {
  tocOpen.value = tab === 'toc'
  thumbnailOpen.value = tab === 'thumbnails'
  annoOpen.value = tab === 'annotations'
}

function toggleDrawerTab(tab: DrawerTab) {
  const isOpen = tab === 'toc' ? tocOpen.value : tab === 'thumbnails' ? thumbnailOpen.value : annoOpen.value
  if (isOpen) closeDrawer()
  else setDrawerTab(tab)
}

/* ================= 页面缩略图 ================= */

const THUMB_MAX_WIDTH = 210
const THUMB_MAX_HEIGHT = 260
const THUMB_CACHE_LIMIT = 56
const thumbnailRendered = new Set<number>()
const thumbnailQueued = new Set<number>()
const thumbnailLastUsed = new Map<number, number>()
const thumbnailQueue: number[] = []
let thumbnailObserver: IntersectionObserver | null = null
let thumbnailWorkerActive = false

function thumbnailSizeOf(pageNum: number) {
  const dims = dimensionsOf(pageNum)
  const scale = Math.min(THUMB_MAX_WIDTH / dims.w, THUMB_MAX_HEIGHT / dims.h)
  return {
    w: Math.max(1, Math.round(dims.w * scale)),
    h: Math.max(1, Math.round(dims.h * scale)),
  }
}

function thumbnailFrameStyle(pageNum: number) {
  const size = thumbnailSizeOf(pageNum)
  return { width: `${size.w}px`, height: `${size.h}px` }
}

function thumbnailHolderOf(pageNum: number) {
  return thumbnailScroller.value?.querySelector<HTMLElement>(`[data-thumbnail-page="${pageNum}"]`) ?? null
}

function trimThumbnailCache() {
  if (thumbnailRendered.size <= THUMB_CACHE_LIMIT) return
  const protectedStart = Math.max(1, currentPage.value - 8)
  const protectedEnd = Math.min(pageCount.value, currentPage.value + 8)
  const candidates = [...thumbnailRendered]
    .filter(page => page < protectedStart || page > protectedEnd)
    .sort((a, b) => (thumbnailLastUsed.get(a) ?? 0) - (thumbnailLastUsed.get(b) ?? 0))

  while (thumbnailRendered.size > THUMB_CACHE_LIMIT && candidates.length) {
    const page = candidates.shift()!
    const holder = thumbnailHolderOf(page)
    holder?.querySelector('.thumbnail-canvas')?.replaceChildren()
    holder?.classList.remove('thumbnail-ready')
    thumbnailRendered.delete(page)
    thumbnailLastUsed.delete(page)
    if (holder && thumbnailOpen.value) thumbnailObserver?.observe(holder)
  }
}

async function drainThumbnailQueue() {
  if (thumbnailWorkerActive) return
  thumbnailWorkerActive = true
  try {
    while (thumbnailQueue.length && pdfDocOpen) {
      const pageNum = thumbnailQueue.shift()!
      thumbnailQueued.delete(pageNum)
      if (thumbnailRendered.has(pageNum)) continue
      // 每页之间让出一帧，快速滚动缩略图时不会阻塞正文与工具栏交互。
      await new Promise<void>(resolve => requestAnimationFrame(() => resolve()))
      if (!thumbnailOpen.value || !pdfDocOpen) continue
      const holder = thumbnailHolderOf(pageNum)
      const slot = holder?.querySelector<HTMLElement>('.thumbnail-canvas')
      if (!holder || !slot) continue
      try {
        const size = thumbnailSizeOf(pageNum)
        // Retina 下保留清晰度，同时限制后台缩略图的长期内存占用。
        const outputScale = Math.min(DPR(), 1.5)
        const canvas = await renderRasterCanvas(pageNum, size.w, size.h, 2, outputScale)
        if (!readerAlive || !thumbnailOpen.value || !holder.isConnected) continue
        canvas.dataset.thumbnailPage = String(pageNum)
        canvas.setAttribute('aria-hidden', 'true')
        slot.replaceChildren(canvas)
        holder.classList.add('thumbnail-ready')
        thumbnailRendered.add(pageNum)
        thumbnailLastUsed.set(pageNum, performance.now())
        thumbnailObserver?.unobserve(holder)
        trimThumbnailCache()
      } catch (e) {
        holder.classList.add('thumbnail-failed')
        console.warn(`thumbnail render failed for page ${pageNum}:`, e)
      }
    }
  } finally {
    thumbnailWorkerActive = false
  }
}

function queueThumbnail(pageNum: number, priority = false) {
  if (
    !pdfDocOpen
    || pageNum < 1
    || pageNum > pageCount.value
    || thumbnailRendered.has(pageNum)
    || thumbnailQueued.has(pageNum)
    || thumbnailQueue.length >= 16
  ) return
  thumbnailQueued.add(pageNum)
  if (priority) thumbnailQueue.unshift(pageNum)
  else thumbnailQueue.push(pageNum)
  void drainThumbnailQueue()
}

function setupThumbnailObserver() {
  thumbnailObserver?.disconnect()
  const root = thumbnailScroller.value
  if (!root || !thumbnailOpen.value) return
  thumbnailObserver = new IntersectionObserver(entries => {
    for (const entry of entries) {
      if (!entry.isIntersecting) continue
      const pageNum = Number((entry.target as HTMLElement).dataset.thumbnailPage)
      if (Number.isFinite(pageNum)) queueThumbnail(pageNum)
    }
  }, { root, rootMargin: '420px 0px', threshold: 0.01 })
  root.querySelectorAll<HTMLElement>('[data-thumbnail-page]').forEach(holder => {
    const pageNum = Number(holder.dataset.thumbnailPage)
    if (!thumbnailRendered.has(pageNum)) thumbnailObserver?.observe(holder)
  })
}

function scrollActiveThumbnailIntoView() {
  if (!thumbnailOpen.value) return
  if (!thumbnailObserver) setupThumbnailObserver()
  const holder = thumbnailHolderOf(currentPage.value)
  holder?.scrollIntoView({ block: 'nearest' })
  queueThumbnail(currentPage.value, true)
}

function thumbnailNavigate(pageNum: number) {
  thumbnailLastUsed.set(pageNum, performance.now())
  pushBack()
  gotoPage(pageNum)
}

watch(thumbnailOpen, open => {
  if (open) {
    void nextTick(scrollActiveThumbnailIntoView)
  } else {
    thumbnailObserver?.disconnect()
    thumbnailQueue.length = 0
    thumbnailQueued.clear()
  }
})

watch(currentPage, () => {
  if (thumbnailOpen.value) void nextTick(scrollActiveThumbnailIntoView)
  void nextTick(updateCurrentTocPosition)
})

watch(tocOpen, open => {
  if (open) void nextTick(updateCurrentTocPosition)
})

/** href 格式: "页码|页内纵向偏移(pt, 左上原点)" */
async function buildOutline() {
  if (!pdfDocOpen || !rasterClient) return
  const map = (nodes: PdmOutline[]): TocItem[] =>
    nodes.map(n => ({
      label: n.title,
      href: n.page != null ? `${n.page + 1}|${n.y != null ? n.y.toFixed(1) : ''}` : undefined,
      subitems: n.children.length ? map(n.children) : null,
    }))
  try {
    const outline = await rasterClient.getOutline()
    if (!readerAlive || !pdfDocOpen) return
    tocItems.value = map(outline)
  } catch (e) {
    console.warn('outline failed:', e)
  }
}

function tocNavigate(href: string) {
  const destination = tocDestinationOf(href)
  if (!destination) return
  pushBack()
  const yOffset = Math.max(0, destination.y * displaySizeOf(destination.page).sy - 60)
  gotoPage(destination.page, false, yOffset)
}

/* ================= 划词: 高亮 / 想法 / 复制 / AI 翻译 ================= */

interface HlRect { x: number; y: number; w: number; h: number }
interface SelInfo {
  text: string
  page: number
  /** 页内坐标 (scale=1, 左上原点), 缩放无关 */
  rects: HlRect[]
  /** 工具条锚点 (视口坐标) */
  anchor: { x: number; y: number }
}

const selection = ref<SelInfo | null>(null)
const annotations = ref<AnnotationRec[]>([])
type EditablePdfAnnotation = Omit<AnnotationRec, 'id'> & {
  id?: string
  draftContextId?: string
  __saved?: boolean
  __discarded?: boolean
}
const activeAnnotation = ref<EditablePdfAnnotation | null>(null)
const noteDraft = ref('')
let pdfNoteDraftSaver: DebouncedDraftSaver | null = null
watch(activeAnnotation, (next, prev) => {
  if (prev && !next) {
    const prevCtx = prev.draftContextId ?? (prev.id ? `anno:${prev.id}` : `sel:${prev.cfi}`)
    if (prev.__saved || prev.__discarded) {
      pdfNoteDraftSaver?.cancel()
      removeNoteDraft({ bookId, contextId: prevCtx })
    } else if (noteDraft.value.trim()) {
      pdfNoteDraftSaver?.save(noteDraft.value)
      pdfNoteDraftSaver?.flush()
    } else {
      pdfNoteDraftSaver?.cancel()
      if (prev.draftContextId) removeNoteDraft({ bookId, contextId: prev.draftContextId })
    }
  }
  pdfNoteDraftSaver = null
  if (!next) return
  const context = {
    bookId,
    contextId: next.draftContextId ?? (next.id ? `anno:${next.id}` : `sel:${next.cfi}`),
    quote: next.text,
    sourceLoc: next.cfi,
  }
  const restored = loadNoteDraft(context)
  noteDraft.value = restored.success ? restored.draft.text : (next.note ?? '')
  pdfNoteDraftSaver = createDebouncedDraftSaver(context, { delayMs: 300 })
}, { flush: 'sync' })
watch(noteDraft, text => {
  if (activeAnnotation.value) pdfNoteDraftSaver?.save(text)
})
const popPos = ref({ x: 0, y: 0 })

const encodeLoc = (page: number, rects: HlRect[]) =>
  `p:${page}:${JSON.stringify(rects.map(r => [r.x, r.y, r.w, r.h].map(v => +v.toFixed(2))))}`

function decodeLoc(cfi: string): { page: number; rects: HlRect[] } | null {
  const m = /^p:(\d+):(.+)$/.exec(cfi)
  if (!m) return null
  try {
    const arr = JSON.parse(m[2]) as number[][]
    return { page: parseInt(m[1], 10), rects: arr.map(([x, y, w, h]) => ({ x, y, w, h })) }
  } catch {
    return null
  }
}

const highlights = computed(() => annotations.value.filter(a => a.kind !== 'bookmark'))
const pdfBookmarks = computed(() => annotations.value.filter(a => a.kind === 'bookmark').sort((a, b) => (decodeLoc(a.cfi)?.page ?? Infinity) - (decodeLoc(b.cfi)?.page ?? Infinity)))
const isPdfBookmarked = computed(() => pdfBookmarks.value.some(a => decodeLoc(a.cfi)?.page === currentPage.value))
const bookmarkBusy = ref(false)
const bookmarkError = ref('')
let bookmarkMutation: Promise<void> | null = null
const pdfAiOpen = ref(false)
const pdfAiPage = ref(1)
const pdfAiText = ref('')
const pdfAiSourceBusy = ref(false)
const pdfAiSourceError = ref('')
let pdfAiTextEpoch = 0

/** 按页索引的高亮矩形 (模板渲染用) */
const pageHls = computed(() => {
  const map = new Map<number, Array<{ a: AnnotationRec; r: HlRect; key: string }>>()
  for (const a of highlights.value) {
    const loc = decodeLoc(a.cfi)
    if (!loc) continue
    const list = map.get(loc.page) ?? []
    loc.rects.forEach((r, i) => list.push({ a, r, key: `${a.id}:${i}` }))
    map.set(loc.page, list)
  }
  return map
})

const hlStyle = (page: number, r: HlRect, color: string) => {
  const display = displaySizeOf(page)
  const eink = settings.readingMode.eink.enabled
  const lineStyle = annotationLineStyle(color)
  const lineWidth = lineStyle === 'double' ? 6 : 2
  return {
    left: `${r.x * display.sx}px`,
    top: `${r.y * display.sy}px`,
    width: `${r.w * display.sx}px`,
    height: `${r.h * display.sy + (eink ? lineWidth : 0)}px`,
    ...(eink ? {
      // Original PDF page pixels remain unchanged, so marks use black even when the surrounding UI is dark.
      background: 'transparent',
      opacity: 1,
      mixBlendMode: 'normal' as const,
      borderBottom: `${lineWidth}px ${lineStyle} #000000`,
    } : { background: HIGHLIGHT_COLORS[color] ?? color }),
  }
}

/* ---- PDF 全文搜索: PDFium 字符模型 → 命中区间 → 精确几何高亮 ---- */

interface PdfSearchHit {
  page: number
  a: number
  b: number
  rects: HlRect[]
}

const PDF_SEARCH_LIMIT = 2000
const pdfSearchInput = ref<HTMLInputElement>()
const pdfSearchOpen = ref(false)
const pdfSearchQuery = ref('')
const pdfSearchResults = ref<PdfSearchHit[]>([])
const pdfSearchActive = ref(-1)
const pdfSearchRunning = ref(false)
const pdfSearchProgress = ref(0)
const pdfSearchDoneQuery = ref('')
const pdfSearchMatchCase = ref(false)
const pdfSearchWholeWord = ref(false)
let pdfSearchSession = 0
let pdfSearchTimer: ReturnType<typeof setTimeout> | undefined

const pdfSearchStatus = computed(() => {
  if (pdfSearchRunning.value) return `${Math.round(pdfSearchProgress.value * 100)}%`
  if (!pdfSearchDoneQuery.value) return ''
  if (!pdfSearchResults.value.length) return '0 / 0'
  return `${pdfSearchActive.value + 1} / ${pdfSearchResults.value.length}${pdfSearchResults.value.length >= PDF_SEARCH_LIMIT ? '+' : ''}`
})

const pdfSearchRectsByPage = computed(() => {
  const byPage = new Map<number, Array<{ key: string; rect: HlRect; active: boolean }>>()
  if (!pdfSearchOpen.value && pdfSearchActive.value < 0) return byPage
  pdfSearchResults.value.forEach((hit, hitIndex) => {
    const list = byPage.get(hit.page) ?? []
    hit.rects.forEach((rect, rectIndex) => {
      list.push({ key: `${hitIndex}:${rectIndex}`, rect, active: hitIndex === pdfSearchActive.value })
    })
    byPage.set(hit.page, list)
  })
  return byPage
})

function appendSearchUnits(
  units: string[],
  indexes: number[] | null,
  value: string,
  sourceIndex: number,
) {
  const normalized = pdfSearchMatchCase.value
    ? value.normalize('NFKC')
    : value.normalize('NFKC').toLocaleLowerCase()
  for (const ch of normalized) {
    if (/\s/u.test(ch)) {
      if (units.length && units.at(-1) !== ' ') {
        units.push(' ')
        indexes?.push(sourceIndex)
      }
    } else {
      units.push(ch)
      indexes?.push(sourceIndex)
    }
  }
}

function querySearchUnits(value: string): string[] {
  const units: string[] = []
  appendSearchUnits(units, null, value.trim(), 0)
  if (units.at(-1) === ' ') units.pop()
  return units
}

function isSearchWordChar(value: string) {
  return value ? /[\p{L}\p{N}_]/u.test(value) : false
}

function togglePdfSearchOption(option: 'case' | 'word') {
  if (option === 'case') pdfSearchMatchCase.value = !pdfSearchMatchCase.value
  else pdfSearchWholeWord.value = !pdfSearchWholeWord.value
  schedulePdfSearch()
}

async function activatePdfSearchHit(index: number) {
  const count = pdfSearchResults.value.length
  if (!count) {
    pdfSearchActive.value = -1
    return
  }
  const normalizedIndex = ((index % count) + count) % count
  pdfSearchActive.value = normalizedIndex
  const hit = pdfSearchResults.value[normalizedIndex]
  const firstRect = hit.rects[0]
  if (!firstRect) return
  if (hit.page !== currentPage.value) pushBack()

  selection.value = null
  if (pdfLayout.value === 'reflow') await switchPdfLayout('original')

  if (bookPaged.value) {
    await pagedGoto(hit.page)
    await nextTick()
    const box = pagedBox.value
    const holder = holderOf(hit.page)
    if (box && holder) {
      const boxRect = box.getBoundingClientRect()
      const holderRect = holder.getBoundingClientRect()
      const display = displaySizeOf(hit.page)
      box.scrollTo({
        left: Math.max(0, box.scrollLeft + holderRect.left - boxRect.left + (firstRect.x + firstRect.w / 2) * display.sx - box.clientWidth / 2),
        top: Math.max(0, box.scrollTop + holderRect.top - boxRect.top + firstRect.y * display.sy - box.clientHeight * 0.3),
      })
    }
  } else {
    currentPage.value = hit.page
    scrollGoto(
      hit.page,
      false,
      Math.max(0, firstRect.y * displaySizeOf(hit.page).sy - (scroller.value?.clientHeight ?? 0) * 0.3),
    )
    updateViewport()
  }
}

async function runPdfSearch() {
  clearTimeout(pdfSearchTimer)
  const query = pdfSearchQuery.value.trim()
  const needle = querySearchUnits(query)
  const session = ++pdfSearchSession
  pdfSearchResults.value = []
  pdfSearchActive.value = -1
  pdfSearchProgress.value = 0
  pdfSearchDoneQuery.value = ''
  if (!pdfDocOpen || !rasterClient || !needle.length) {
    pdfSearchRunning.value = false
    return
  }

  pdfSearchRunning.value = true
  try {
    const rawHits = await rasterClient.search(query, PDF_SEARCH_LIMIT)
    if (session !== pdfSearchSession) return
    const hits: PdfSearchHit[] = rawHits
      .filter(h => h.rects.length > 0)
      .filter(h => {
        if (!pdfSearchWholeWord.value && !pdfSearchMatchCase.value) return true
        if (pdfSearchMatchCase.value && !h.match.includes(query)) return false
        if (pdfSearchWholeWord.value) {
          const ex = h.excerpt ?? ''
          const pos = ex.indexOf(h.match)
          if (pos >= 0) {
            const before = pos > 0 ? ex[pos - 1]! : ''
            const after = pos + h.match.length < ex.length ? ex[pos + h.match.length]! : ''
            if (isSearchWordChar(before) || isSearchWordChar(after)) return false
          }
        }
        return true
      })
      .map(h => ({ page: h.page, a: h.start, b: h.end, rects: h.rects }))
    pdfSearchProgress.value = 1
    if (session !== pdfSearchSession) return
    pdfSearchResults.value = hits
    pdfSearchDoneQuery.value = query
    if (hits.length) {
      const index = hits.findIndex(hit => hit.page >= currentPage.value)
      await activatePdfSearchHit(index >= 0 ? index : 0)
    }
  } finally {
    if (session === pdfSearchSession) pdfSearchRunning.value = false
  }
}

function schedulePdfSearch() {
  clearTimeout(pdfSearchTimer)
  pdfSearchSession++
  if (!pdfSearchQuery.value.trim()) {
    pdfSearchResults.value = []
    pdfSearchActive.value = -1
    pdfSearchDoneQuery.value = ''
    pdfSearchRunning.value = false
    return
  }
  pdfSearchTimer = setTimeout(() => void runPdfSearch(), 180)
}

async function onPdfSearchKeydown(e: KeyboardEvent) {
  if (e.isComposing || e.keyCode === 229) return
  if (e.key === 'Escape') {
    e.preventDefault()
    closePdfSearch()
    return
  }
  if (e.key !== 'Enter') return
  e.preventDefault()
  const query = pdfSearchQuery.value.trim()
  if (pdfSearchDoneQuery.value !== query) {
    await runPdfSearch()
  } else {
    await activatePdfSearchHit(pdfSearchActive.value + (e.shiftKey ? -1 : 1))
  }
}

function openPdfSearch() {
  pdfSearchOpen.value = true
  closeDrawer()
  nextTick(() => {
    pdfSearchInput.value?.focus()
    pdfSearchInput.value?.select()
  })
}

function closePdfSearch() {
  clearTimeout(pdfSearchTimer)
  clearInterval(pdfClockTimer)
  pdfSearchSession++
  pdfSearchOpen.value = false
  pdfSearchRunning.value = false
}

function dismissPdfSearchStepper() {
  clearTimeout(pdfSearchTimer)
  clearInterval(pdfClockTimer)
  pdfSearchSession++
  pdfSearchOpen.value = false
  pdfSearchRunning.value = false
  pdfSearchActive.value = -1
  pdfSearchResults.value = []
}

const pdfSearchRectStyle = (page: number, r: HlRect) => {
  const display = displaySizeOf(page)
  return {
    left: `${r.x * display.sx}px`,
    top: `${r.y * display.sy}px`,
    width: `${r.w * display.sx}px`,
    height: `${r.h * display.sy}px`,
  }
}

/* ---- PDFium 几何选择: 引擎字符坐标 → 自算命中/选区/绘制 (原生手感) ---- */

const liveSel = ref<{ page: number; a: number; b: number } | null>(null)
let dragSel: { page: number; anchor: number; moved: boolean } | null = null
let touchSelTimer: ReturnType<typeof setTimeout> | undefined
let touchSelPending: { pointerId: number; page: number; anchor: number; x: number; y: number } | null = null
let suppressClick = false
let panDrag: {
  viewport: HTMLElement
  x: number
  y: number
  left: number
  top: number
} | null = null
let wheelPageDelta = 0
let wheelPageReset: ReturnType<typeof setTimeout> | undefined
let wheelPageLockedUntil = 0
let wheelLastTs = 0
/** 页内可滚动时, 只有停在边缘后新起的滚动才允许翻页 */
let wheelEdgeArmed = false
let touchGesture: {
  x: number
  y: number
  lastDistance: number
  pinching: boolean
  /** 触摸开始时视口是否已在页首 / 页尾 (翻页模式上下滑动翻页用) */
  atStart: boolean
  atEnd: boolean
} | null = null

const liveRects = computed(() => {
  if (!liveSel.value || !pdfDocOpen) return null
  const { page, a, b } = liveSel.value
  const model = cachedPageText(page)
  if (!model) return null
  return { page, rects: rangeRects(model, a, b) }
})
watch(selection, v => {
  if (!v) liveSel.value = null
})

/** 视口坐标 → 某页边界索引; clampToPage 时拖出页面按页首/页尾处理 */
function boundaryAt(page: number, clientX: number, clientY: number, clampToPage = false): number {
  const holder = holderOf(page)
  const model = cachedPageText(page)
  if (!holder || !pdfDocOpen || !model) return -1
  const hb = holder.getBoundingClientRect()
  const dims = dimensionsOf(page)
  const display = displaySizeOf(page)
  const sx = hb.width > 0 && dims.w > 0 ? hb.width / dims.w : display.sx
  const sy = hb.height > 0 && dims.h > 0 ? hb.height / dims.h : display.sy
  const x = (clientX - hb.left) / sx
  const y = (clientY - hb.top) / sy
  if (clampToPage) {
    if (y < 0) return 0
    const dims = dimensionsOf(page)
    if (y > dims.h) return model.count
    const b = hitBoundary(model, Math.min(Math.max(x, 0), dims.w), y)
    return b >= 0 ? b : y < dims.h / 2 ? 0 : model.count
  }
  return hitBoundary(model, x, y)
}

function clearTouchSelPending() {
  if (touchSelTimer !== undefined) {
    clearTimeout(touchSelTimer)
    touchSelTimer = undefined
  }
  touchSelPending = null
  window.removeEventListener('pointermove', onTouchSelMove)
  window.removeEventListener('pointerup', clearTouchSelPending)
  window.removeEventListener('pointercancel', clearTouchSelPending)
}

function onTouchSelMove(e: PointerEvent) {
  if (!touchSelPending || e.pointerId !== touchSelPending.pointerId) return
  if (Math.hypot(e.clientX - touchSelPending.x, e.clientY - touchSelPending.y) > 10) {
    clearTouchSelPending()
  }
}

function onScrollerPointerDown(e: PointerEvent) {
  clearTouchSelPending()
  if (!pdfDocOpen) return
  if (e.pointerType !== 'touch') {
    if (scribbleEnabled.value) return
  }
  if (e.button === 1 || e.button === 2) {
    const viewport = e.currentTarget as HTMLElement | null
    if (!viewport) return
    e.preventDefault()
    panDrag = {
      viewport,
      x: e.clientX,
      y: e.clientY,
      left: viewport.scrollLeft,
      top: viewport.scrollTop,
    }
    viewport.classList.add('is-panning')
    window.addEventListener('pointermove', onPanMove)
    window.addEventListener('pointerup', onPanUp, { once: true })
    return
  }
  if (e.button !== 0) return
  if ((e.target as HTMLElement).closest?.('.p-link')) return
  const holder = (e.target as HTMLElement).closest?.('.p-holder') as HTMLElement | null
  liveSel.value = null
  selection.value = null
  if (!holder) return
  const page = Number(holder.dataset.page)
  if (!cachedPageText(page)) {
    void ensurePageTextModel(page)
    return
  }
  const b = boundaryAt(page, e.clientX, e.clientY)
  if (b < 0) return
  if (e.pointerType === 'touch') {
    touchSelPending = { pointerId: e.pointerId, page, anchor: b, x: e.clientX, y: e.clientY }
    window.addEventListener('pointermove', onTouchSelMove)
    window.addEventListener('pointerup', clearTouchSelPending)
    window.addEventListener('pointercancel', clearTouchSelPending)
    touchSelTimer = setTimeout(() => {
      const pending = touchSelPending
      clearTouchSelPending()
      if (!pending || !pdfDocOpen || scribbleEnabled.value) return
      dragSel = { page: pending.page, anchor: pending.anchor, moved: true }
      const maxCount = cachedPageText(pending.page)?.count ?? 0
      if (maxCount > 0) {
        const a = Math.min(pending.anchor, Math.max(0, maxCount - 1))
        liveSel.value = { page: pending.page, a, b: Math.min(a + 1, maxCount) }
      }
      window.addEventListener('pointermove', onDragMove)
      window.addEventListener('pointerup', onDragUp, { once: true })
    }, 350)
    return
  }
  dragSel = { page, anchor: b, moved: false }
  // 不用 pointer capture (会把 click/dblclick 兼容事件重定向到捕获元素,
  // 打断双击取词与点击高亮), 拖拽期间挂 window 监听
  window.addEventListener('pointermove', onDragMove)
  window.addEventListener('pointerup', onDragUp, { once: true })
}

function onPanMove(e: PointerEvent) {
  if (!panDrag) return
  e.preventDefault()
  panDrag.viewport.scrollTo({
    left: panDrag.left - (e.clientX - panDrag.x),
    top: panDrag.top - (e.clientY - panDrag.y),
  })
}

function onPanUp() {
  window.removeEventListener('pointermove', onPanMove)
  panDrag?.viewport.classList.remove('is-panning')
  panDrag = null
}

function onPdfWheel(e: WheelEvent) {
  const viewport = e.currentTarget as HTMLElement | null
  if (!viewport) return
  if (e.ctrlKey || (isMacPlatform && e.metaKey)) {
    e.preventDefault()
    zoomStep(e.deltaY < 0 ? 1 : -1)
  } else if (e.shiftKey && Math.abs(e.deltaX) < Math.abs(e.deltaY)) {
    e.preventDefault()
    viewport.scrollLeft += e.deltaY
  } else if (e.altKey) {
    e.preventDefault()
    viewport.scrollTop += e.deltaY * 4
  } else if (bookPaged.value && Math.abs(e.deltaY) >= Math.abs(e.deltaX)) {
    const now = performance.now()
    const dir: 1 | -1 = e.deltaY > 0 ? 1 : -1
    if (viewport.scrollHeight - viewport.clientHeight > 1) {
      // 单页上下滑动阅读: 页面高于视口时先交给原生滚动；停在页首/页尾后
      // 重新发起的一段滚动才翻页，避免触控板惯性把整页直接带过去。
      const fresh = now - wheelLastTs > 120
      wheelLastTs = now
      if (!atPagedEdge(viewport, dir)) {
        wheelEdgeArmed = false
        wheelPageDelta = 0
        return
      }
      if (fresh) wheelEdgeArmed = true
      if (!wheelEdgeArmed) return
      e.preventDefault()
      wheelPageDelta += e.deltaY
      if (now >= wheelPageLockedUntil && Math.abs(wheelPageDelta) >= 72) {
        wheelPageLockedUntil = now + 420
        wheelEdgeArmed = false
        wheelPageDelta = 0
        void pagedTurnFromEdge(dir)
      }
      return
    }
    // 整页/书籍视图中把触控板与滚轮的纵向意图转换为一次翻页，避免轻触连跳。
    e.preventDefault()
    clearTimeout(wheelPageReset)
    wheelPageDelta += e.deltaY
    wheelPageReset = setTimeout(() => { wheelPageDelta = 0 }, 180)
    if (now >= wheelPageLockedUntil && Math.abs(wheelPageDelta) >= 72) {
      wheelPageLockedUntil = now + 420
      if (wheelPageDelta > 0) nextPage()
      else prevPage()
      wheelPageDelta = 0
    }
  }
}

/** 翻页模式下视口是否已停在页首 (dir < 0) / 页尾 (dir > 0) */
function atPagedEdge(viewport: HTMLElement, dir: 1 | -1): boolean {
  return dir > 0
    ? viewport.scrollTop + viewport.clientHeight >= viewport.scrollHeight - 1
    : viewport.scrollTop <= 0
}

/** 从页面边缘继续滑动时翻页: 往后落到下一页页首，往前落到上一页页尾，保持上下滑动阅读连贯 */
async function pagedTurnFromEdge(dir: 1 | -1) {
  if (!bookPaged.value) return
  if (dir > 0) {
    const next = (pagedPages.value.at(-1) ?? currentPage.value) + 1
    if (next > pageCount.value) return
    await pagedGoto(next)
    return
  }
  const prev = pagedPages.value[0] - 1
  if (prev < 1) return
  await pagedGoto(prev)
  const box = pagedBox.value
  if (box) box.scrollTo({ top: box.scrollHeight - box.clientHeight })
}

function touchDistance(touches: TouchList): number {
  if (touches.length < 2) return 0
  return Math.hypot(
    touches[0].clientX - touches[1].clientX,
    touches[0].clientY - touches[1].clientY,
  )
}

function onPdfTouchStart(e: TouchEvent) {
  if (e.touches.length >= 2) {
    onyxEpd.enterFastMode('pdf-zoom', 'x')
    touchGesture = {
      x: 0,
      y: 0,
      lastDistance: touchDistance(e.touches),
      pinching: true,
      atStart: false,
      atEnd: false,
    }
    return
  }
  const touch = e.touches[0]
  if (!touch) return
  const viewport = e.currentTarget as HTMLElement | null
  touchGesture = {
    x: touch.clientX,
    y: touch.clientY,
    lastDistance: 0,
    pinching: false,
    atStart: !!viewport && atPagedEdge(viewport, -1),
    atEnd: !!viewport && atPagedEdge(viewport, 1),
  }
}

function onPdfTouchMove(e: TouchEvent) {
  if (!touchGesture || e.touches.length < 2) return
  e.preventDefault()
  const distance = touchDistance(e.touches)
  if (!touchGesture.lastDistance) {
    touchGesture.lastDistance = distance
    return
  }
  const ratio = distance / touchGesture.lastDistance
  if (ratio >= 1.12) {
    zoomStep(1)
    touchGesture.lastDistance = distance
  } else if (ratio <= 0.89) {
    zoomStep(-1)
    touchGesture.lastDistance = distance
  }
}

function onPdfTouchEnd(e: TouchEvent) {
  const gesture = touchGesture
  if (!gesture) return
  if (gesture.pinching) {
    onyxEpd.scheduleExitFastMode(180)
  }
  if (e.touches.length) {
    if (gesture.pinching && e.touches.length === 1) touchGesture = null
    return
  }
  touchGesture = null
  if (!bookPaged.value || gesture.pinching) return
  const touch = e.changedTouches[0]
  if (!touch) return
  const dx = touch.clientX - gesture.x
  const dy = touch.clientY - gesture.y
  const horizontal = Math.abs(dx) >= 56 && Math.abs(dx) >= Math.abs(dy) * 1.2
  // 上下滑动: 触摸开始时已停在页尾再上滑翻到下一页，停在页首再下滑回上一页；
  // 页内还能滚动时交给原生滚动，不抢手势。
  const vertical = !horizontal && Math.abs(dy) >= 56 && Math.abs(dy) >= Math.abs(dx) * 1.2
  const verticalDir: 1 | -1 | 0 = !vertical ? 0
    : dy < 0 && gesture.atEnd ? 1
    : dy > 0 && gesture.atStart ? -1
    : 0
  if (!horizontal && !verticalDir) return
  liveSel.value = null
  selection.value = null
  dragSel = null
  suppressClick = true
  if (verticalDir) void pagedTurnFromEdge(verticalDir)
  else if (dx < 0) nextPage()
  else prevPage()
}

function onDragMove(e: PointerEvent) {
  if (!pdfDocOpen || !dragSel) return
  const cur = boundaryAt(dragSel.page, e.clientX, e.clientY, true)
  if (cur < 0) return
  dragSel.moved = true
  const a = Math.min(dragSel.anchor, cur)
  const b = Math.max(dragSel.anchor, cur)
  liveSel.value = b > a ? { page: dragSel.page, a, b } : null
}

function onDragUp() {
  window.removeEventListener('pointermove', onDragMove)
  if (!pdfDocOpen || !dragSel) return
  const drag = dragSel
  dragSel = null
  const sel = liveSel.value
  if (!drag.moved || !sel || sel.b <= sel.a) {
    liveSel.value = null
    return
  }
  suppressClick = true
  finishPdmSelection(sel.page, sel.a, sel.b)
}

/** 选区落定 → 复用既有划词工具条流程 (高亮/想法/复制/翻译) */
function finishPdmSelection(page: number, a: number, b: number) {
  const model = cachedPageText(page)
  if (!pdfDocOpen || !model) return
  const rects = rangeRects(model, a, b)
  const text = rangeText(model, a, b).replace(/\s+/g, ' ').trim()
  if (!rects.length || !text) {
    liveSel.value = null
    return
  }
  const holder = holderOf(page)
  const hb = holder?.getBoundingClientRect()
  const display = displaySizeOf(page)
  const last = rects[rects.length - 1]
  liveSel.value = { page, a, b }
  selection.value = {
    text,
    page,
    rects,
    anchor: hb
      ? {
          x: Math.min(hb.left + (last.x + last.w) * display.sx, window.innerWidth - 20),
          y: hb.top + (last.y + last.h) * display.sy,
        }
      : { x: window.innerWidth / 2, y: window.innerHeight / 2 },
  }
}

function onScrollerDblClick(e: MouseEvent) {
  if (!pdfDocOpen || scribbleEnabled.value) return
  const holder = (e.target as HTMLElement).closest?.('.p-holder') as HTMLElement | null
  if (!holder) return
  const page = Number(holder.dataset.page)
  const model = cachedPageText(page)
  if (!model) {
    void ensurePageTextModel(page)
    return
  }
  const b = boundaryAt(page, e.clientX, e.clientY)
  if (b < 0) return
  const wr = wordRange(model, b)
  if (wr) finishPdmSelection(page, wr[0], wr[1])
}

const selBarStyle = computed(() => {
  if (!selection.value) return {}
  const { x, y } = selection.value.anchor
  const toolbarWidth = Math.min(420, window.innerWidth - 24)
  const centerX = window.innerWidth <= toolbarWidth + 24
    ? window.innerWidth / 2
    : Math.min(Math.max(x, toolbarWidth / 2 + 12), window.innerWidth - toolbarWidth / 2 - 12)
  const toolbarHeight = 48
  const below = y + 12
  const top = below + toolbarHeight <= window.innerHeight - 12
    ? below
    : Math.max(12, y - toolbarHeight - 12)
  return {
    left: `${centerX}px`,
    top: `${top}px`,
  }
})

async function addHighlight(color: string, withNote = false) {
  const s = selection.value
  if (!s) return
  const rec: Omit<AnnotationRec, 'id'> = {
    bookId,
    kind: 'highlight',
    cfi: encodeLoc(s.page, s.rects),
    text: s.text.slice(0, 500),
    color,
    createdAt: Date.now(),
  }
  window.getSelection()?.removeAllRanges()
  const anchor = s.anchor
  selection.value = null
  // PW-02: opening the note editor must not commit a highlight before Save.
  if (withNote) {
    const previous = listDrafts(bookId)
      .filter(draft => draft.contextId.startsWith('sel:') && draft.sourceLoc === rec.cfi && draft.quote === rec.text)
      .sort((a, b) => b.updatedAt - a.updatedAt)[0]
    const draftContextId = previous?.contextId ?? `sel:${crypto.randomUUID()}`
    popPos.value = clampPop(anchor.x - 160, anchor.y + 10)
    activeAnnotation.value = { ...rec, draftContextId }
    return
  }
  const storage = await getStorage()
  const id = await storage.addAnnotation(rec)
  const saved = { ...rec, id }
  annotations.value.push(saved)
  toast(t('reader.highlighted'), 'success')
}

async function savePdfAiReplyToNote(payload: { page: number; content: string }) {
  const note = payload.content.trim()
  if (!note) return
  try {
    const storage = await getStorage()
    const page = Number.isSafeInteger(payload.page) && payload.page >= 1 ? payload.page : currentPage.value
    const rec: Omit<AnnotationRec, 'id'> = {
      bookId,
      kind: 'highlight',
      cfi: encodeLoc(page, []),
      text: `${meta.value?.title ?? 'PDF'} · P${page}`,
      note,
      color: 'yellow',
      createdAt: Date.now(),
    }
    const id = await storage.addAnnotation(rec)
    if (readerAlive) {
      annotations.value.push({ ...rec, id })
      toast(settings.language === 'en' ? 'Saved to book notes' : '已存入本书笔记', 'success')
    }
  } catch (err) {
    toast(`${t('common.saveFailed')}: ${err instanceof Error ? err.message : String(err)}`, 'error')
  }
}

function clampPop(x: number, y: number) {
  return {
    x: Math.max(12, Math.min(x, window.innerWidth - 340)),
    y: Math.max(12, Math.min(y, window.innerHeight - 240)),
  }
}

async function changeActivePdfAnnotationColor(color: string) {
  const anno = activeAnnotation.value
  if (!anno || anno.color === color) return
  anno.color = color
  if (anno.id) {
    try {
      const storage = await getStorage()
      await storage.updateAnnotation(anno.id, { color })
      const item = annotations.value.find(a => a.id === anno.id)
      if (item) item.color = color
    } catch (err) {
      toast(`${t('common.saveFailed')}: ${err instanceof Error ? err.message : String(err)}`, 'error')
    }
  }
}

async function saveNote() {
  if (!activeAnnotation.value) return
  const storage = await getStorage()
  const note = noteDraft.value.trim() || undefined
  if (activeAnnotation.value.id) {
    await storage.updateAnnotation(activeAnnotation.value.id, { note })
    const item = annotations.value.find(a => a.id === activeAnnotation.value!.id)
    if (item) item.note = note
  } else {
    const { id: _unusedId, draftContextId: _draftId, __saved: _s, __discarded: _x, ...rec } = activeAnnotation.value
    const created: Omit<AnnotationRec, 'id'> = { ...rec, note }
    const id = await storage.addAnnotation(created)
    annotations.value.push({ ...created, id })
  }
  activeAnnotation.value.__saved = true
  activeAnnotation.value = null
  toast(t('reader.noteSaved'), 'success')
}

async function removeAnnotation(a: EditablePdfAnnotation) {
  a.__discarded = true
  if (!a.id) {
    activeAnnotation.value = null
    return
  }
  const storage = await getStorage()
  await storage.deleteAnnotation(a.id)
  annotations.value = annotations.value.filter(x => x.id !== a.id)
  activeAnnotation.value = null
}

async function editPdfBookmark(edit: () => Promise<void>) {
  if (bookmarkBusy.value || loading.value || error.value || !pageCount.value) return
  if (activeAnnotation.value) { toast(t('reader.pdfFinishNote'), 'info'); return }
  bookmarkBusy.value = true
  bookmarkError.value = ''
  const pending = edit().catch(cause => {
    if (!readerAlive) return
    bookmarkError.value = cause instanceof Error ? cause.message : t('common.saveFailed')
    toast(bookmarkError.value, 'error')
  })
  bookmarkMutation = pending
  try { await pending } finally {
    if (bookmarkMutation === pending) bookmarkMutation = null
    if (readerAlive) bookmarkBusy.value = false
  }
}

function togglePdfBookmark() {
  const page = currentPage.value
  if (!Number.isSafeInteger(page) || page < 1 || page > pageCount.value) return
  return editPdfBookmark(async () => {
    const storage = await getStorage()
    const stored = await storage.listAnnotations(bookId)
    const existing = stored.find(a => a.kind === 'bookmark' && decodeLoc(a.cfi)?.page === page)
    if (existing) {
      await storage.deleteAnnotation(existing.id)
      if (readerAlive) {
        annotations.value = annotations.value.filter(a => a.id !== existing.id)
        toast(t('reader.bookmarkRemoved'))
      }
    } else {
      const value: Omit<AnnotationRec, 'id'> = { bookId, kind: 'bookmark', cfi: encodeLoc(page, []), text: t('reader.pdfBookmarkPage', { page }), color: 'yellow', createdAt: Date.now() }
      const id = await storage.addAnnotation(value)
      if (readerAlive) {
        annotations.value.push({ ...value, id })
        toast(t('reader.bookmarkAdded'), 'success')
      }
    }
  })
}

function removePdfBookmark(bookmark: AnnotationRec) {
  return editPdfBookmark(async () => {
    const storage = await getStorage()
    await storage.deleteAnnotation(bookmark.id)
    if (readerAlive) annotations.value = annotations.value.filter(a => a.id !== bookmark.id)
  })
}

function gotoPdfBookmark(bookmark: AnnotationRec) {
  const loc = decodeLoc(bookmark.cfi)
  if (!loc || !Number.isSafeInteger(loc.page) || loc.page < 1 || loc.page > pageCount.value) return
  pushBack()
  gotoPage(loc.page, false)
  closeDrawer()
}

function closePdfAssistant() {
  pdfAiTextEpoch++
  pdfAiOpen.value = false
  pdfAiSourceBusy.value = false
}

async function openPdfAssistant() {
  if (pdfCitationPeek.activePeek.value) { closeCitationPeek(); return }
  if (pdfAiOpen.value) { closePdfAssistant(); return }
  if (loading.value || error.value || !pageCount.value) return
  if (activeAnnotation.value) { toast(t('reader.pdfFinishNote'), 'info'); return }
  const selected = selection.value
  const page = selected?.text.trim() ? selected.page : currentPage.value
  const chosen = selected?.text ?? ''
  selection.value = null
  liveSel.value = null
  dragSel = null
  window.getSelection()?.removeAllRanges()
  closeSelTr()
  closeDrawer()
  closePdfSearch()
  moreMenu.value = false
  propertiesOpen.value = false
  zoomMenu.value = false
  typographyOpen.value = false
  shortcutsOpen.value = false
  autoPanel.value = false
  if (autoReading.value) stopAutoRead()
  ttsPanel.value = false
  pdfAiPage.value = page
  pdfAiSourceError.value = ''
  pdfAiSourceBusy.value = true
  pdfAiOpen.value = true
  const epoch = ++pdfAiTextEpoch
  try {
    const text = chosen.trim() ? chosen : await pageTextFor(page)
    if (readerAlive && pdfAiOpen.value && epoch === pdfAiTextEpoch) pdfAiText.value = text.slice(0, PDF_AI_CONTEXT_LIMIT)
  } catch (cause) {
    if (readerAlive && pdfAiOpen.value && epoch === pdfAiTextEpoch) {
      pdfAiText.value = ''
      pdfAiSourceError.value = cause instanceof Error ? cause.message : t('ai.pdfExtractFailed')
    }
  } finally {
    if (readerAlive && epoch === pdfAiTextEpoch) pdfAiSourceBusy.value = false
  }
}

function gotoAnnotation(a: AnnotationRec) {
  const loc = decodeLoc(a.cfi)
  if (!loc) return
  pushBack()
  gotoPage(loc.page, false, Math.max(0, (loc.rects[0]?.y ?? 0) * displaySizeOf(loc.page).sy - 100))
}

function liveRectStyle(page: number, r: HlRect) {
  const display = displaySizeOf(page)
  return {
    left: `${r.x * display.sx}px`,
    top: `${r.y * display.sy}px`,
    width: `${r.w * display.sx}px`,
    height: `${r.h * display.sy}px`,
  }
}

/** 点击命中已有高亮 → 打开想法编辑 (高亮矩形不拦截事件, 以免影响划词) */
function onHolderClick(e: MouseEvent, page: number) {
  const ptrType = (e as PointerEvent).pointerType
  if (scribbleEnabled.value && (ptrType === 'pen' || ptrType === 'eraser')) return
  if (suppressClick) {
    suppressClick = false
    return
  }
  if (window.getSelection()?.toString()) return
  if ((e.target as HTMLElement).closest('.p-link')) return
  const holder = holderOf(page)
  if (!holder) return
  const hb = holder.getBoundingClientRect()
  const dims = dimensionsOf(page)
  const display = displaySizeOf(page)
  const sx = hb.width > 0 && dims.w > 0 ? hb.width / dims.w : display.sx
  const sy = hb.height > 0 && dims.h > 0 ? hb.height / dims.h : display.sy
  const px = (e.clientX - hb.left) / sx
  const py = (e.clientY - hb.top) / sy
  const hit = pageHls.value.get(page)?.find(
    ({ r }) => px >= r.x && px <= r.x + r.w && py >= r.y && py <= r.y + r.h,
  )
  if (hit) {
    noteDraft.value = hit.a.note ?? ''
    popPos.value = clampPop(e.clientX - 160, e.clientY + 12)
    activeAnnotation.value = { ...hit.a }
    return
  }
  const scrollerRect = scroller.value?.getBoundingClientRect()
  const paneLeft = scrollerRect && scrollerRect.width > 1 ? scrollerRect.left : 0
  const paneTop = scrollerRect && scrollerRect.height > 1 ? scrollerRect.top : 0
  const viewportWidth = Math.max(1, scrollerRect && scrollerRect.width > 1 ? scrollerRect.width : window.innerWidth)
  const viewportHeight = Math.max(1, scrollerRect && scrollerRect.height > 1 ? scrollerRect.height : window.innerHeight)
  const ratioX = (e.clientX - paneLeft) / viewportWidth
  const ratioY = (e.clientY - paneTop) / viewportHeight
  const tapLayout = settings.readingMode.eink.tapZoneLayout
    ?? (settings.readingMode.eink.oneHandedTapZones ? 'right' : 'standard')
  const resolveAction = (): 'prev' | 'next' | 'bars' => {
    if (bookPaged.value && presentationMode.value) return ratioX <= 0.5 ? 'prev' : 'next'
    if (tapLayout === 'left' || tapLayout === 'right') {
      if (ratioX >= 0.35 && ratioX <= 0.65 && ratioY >= 0.35 && ratioY <= 0.65) return 'bars'
      if (ratioY < 1 / 3) return 'prev'
      if (tapLayout === 'right' && ratioX < 0.25) return 'prev'
      if (tapLayout === 'left' && ratioX > 0.75) return 'prev'
      return 'next'
    }
    if (ratioX < 0.30) return 'prev'
    if (ratioX > 0.70) return 'next'
    return 'bars'
  }
  const tapAction = resolveAction()
  if (tapAction === 'bars') {
    pdfBarsVisible.value = !pdfBarsVisible.value
  } else if (bookPaged.value) {
    if (tapAction === 'prev') prevPage()
    else nextPage()
  } else {
    if (tapAction === 'prev') scrollByScreen(-1)
    else scrollByScreen(1)
  }
}

function lookupPdfSelectionDictionary() {
  const s = selection.value
  if (!s?.text) return
  const ok = (window as Window & { LightReadInsets?: { lookupSystemDictionary?: (word: string) => boolean } }).LightReadInsets?.lookupSystemDictionary?.(s.text)
  if (!ok) toast(settings.language === 'en' ? 'No system dictionary app found' : '未检测到系统词典应用', 'info')
}

function listenFromPdfSelection() {
  const s = selection.value
  if (!s) return
  const page = s.page
  window.getSelection()?.removeAllRanges()
  selection.value = null
  if (page >= 1 && page <= pageCount.value && page !== currentPage.value) {
    gotoPage(page)
  }
  ttsPanel.value = true
  void startTTS()
}

async function copySelection() {
  const copiedSelection = selection.value
  if (!copiedSelection?.text) return
  try {
    await navigator.clipboard.writeText(copiedSelection.text)
    toast(t('paper.copied'), 'success')
  } catch {
    toast(t('common.copyFailed'), 'error')
  }
  if (shouldClearCopiedSelection(selection.value, copiedSelection)) selection.value = null
}

/* ---- 划词 AI 解读 (点击才触发, 流式输出, 可关闭即取消) ---- */
const selTr = ref<{ src: string; out: string; busy: boolean; incomplete: boolean } | null>(null)
const selTrPos = ref({ x: 0, y: 0 })
let selTrSession = 0
let selTrAbort: AbortController | undefined

async function translateSelection() {
  const s = selection.value
  if (!s) return
  if (!aiReady.value) {
    toast(t('ai.setupHint'), 'error', 5000)
    router.push('/settings')
    return
  }
  selTrPos.value = clampPop(s.anchor.x - 180, s.anchor.y + 10)
  window.getSelection()?.removeAllRanges()
  selection.value = null
  selTr.value = { src: s.text, out: '', busy: true, incomplete: false }
  const session = ++selTrSession
  selTrAbort?.abort()
  selTrAbort = new AbortController()
  const streamAgg = new EinkStreamAggregator({
    einkEnabled: !!settings.readingMode.eink.enabled,
    signal: selTrAbort.signal,
    onFlush: chunk => {
      if (session !== selTrSession || !selTr.value) return
      selTr.value.out += chunk
    },
  })
  try {
    const lang = settings.language === 'en' ? 'en' : 'zh'
    const messages = buildPdfAssistantMessages({
      title: meta.value?.title ?? '', author: meta.value?.author, page: s.page,
      text: s.text, question: explainPrompt(lang), language: lang,
    })
    for await (const delta of chatStream(messages, selTrAbort.signal)) {
      if (session !== selTrSession) {
        streamAgg.abort()
        return
      }
      streamAgg.push(delta)
    }
    if (session === selTrSession) streamAgg.complete()
    else streamAgg.abort()
  } catch (e: any) {
    streamAgg.abort()
    if (session === selTrSession && selTr.value) {
      selTr.value.incomplete = true
      toast(`${t('ai.requestFailed')}: ${e?.message ?? e}`, 'error', 6000)
    }
  } finally {
    if (session === selTrSession && selTr.value) selTr.value.busy = false
  }
}

function closeSelTr() {
  selTrSession++
  selTrAbort?.abort()
  selTrAbort = undefined
  selTr.value = null
}

function saveSelTrToNote() {
  const out = selTr.value?.out?.trim()
  if (!out) return
  const src = selTr.value?.src?.trim()
  const content = src ? `「${src.slice(0, 80)}」\n\n${out}` : out
  void savePdfAiReplyToNote({ page: currentPage.value, content })
}

async function copySelTr() {
  if (!selTr.value?.out) return
  try {
    await navigator.clipboard.writeText(selTr.value.out)
    toast(t('paper.copied'), 'success')
  } catch {
    toast(t('common.copyFailed'), 'error')
  }
}

const paragraphCache = new Map<number, PaperParagraph[]>()
const origText = (p: PaperParagraph) => restorePlaceholders(p.text, p.placeholders)

async function ensureParas(page: number): Promise<PaperParagraph[]> {
  const cached = paragraphCache.get(page)
  if (cached) return cached
  const dims = dimensionsOf(page)
  const model = await ensurePageTextModel(page)
  const items = model ? textRuns(model, dims.h) : []
  let paras = extractParagraphsFromItems(items, dims.w)
  if (!paras.length) paras = extractParagraphsLooseFromItems(items)
  paragraphCache.set(page, paras)
  return paras
}

/* ================= PDF 流式阅读：文本层重排为单栏正文 ================= */

interface ReflowParagraph {
  id: number
  text: string
  fontSize: number
}

interface ReflowPage {
  page: number
  paras: ReflowParagraph[]
}

const reflowScroller = ref<HTMLElement>()
const reflowPages = ref<ReflowPage[]>([])
const reflowBuilding = ref(false)
const reflowBuilt = ref(false)
const reflowProcessed = ref(0)
const reflowError = ref('')
const reflowBodyFont = ref(10)
const typographyOpen = ref(false)
let reflowBuildPromise: Promise<void> | null = null
let reflowSession = 0
let reflowScrollScheduled = false

const reflowThemeChoices = computed(() => READER_THEME_CHOICES.map(choice => {
  const colors = resolveReaderColors(choice.name, resolvedTheme.value === 'dark', { eink: settings.readingMode.eink.enabled })
  return { ...choice, bg: colors.bg, fg: colors.fg }
}))
const reflowStyle = computed<Record<string, string>>(() => {
  const colors = resolveReaderColors(settings.reader.theme, resolvedTheme.value === 'dark', { eink: settings.readingMode.eink.enabled })
  return {
    '--reflow-bg': colors.bg,
    '--reflow-fg': colors.fg,
    '--reflow-link': colors.link,
    '--reflow-font-size': `${settings.reader.fontSize}px`,
    '--reflow-line-height': String(settings.reader.lineHeight),
    '--reflow-font-family': resolveFontFamily(settings.reader.fontFamily) || 'inherit',
    '--reflow-align': settings.reader.justify ? 'justify' : 'start',
    '--reflow-side-pad': `${Math.max(2, settings.reader.gap)}%`,
  }
})

function isReflowHeading(p: ReflowParagraph): boolean {
  return p.text.length <= 180 && p.fontSize >= reflowBodyFont.value * 1.28
}

async function ensureReflowFont() {
  const m = settings.reader.fontFamily.match(/^custom:(.+)$/)
  const font = m ? settings.customFonts.find(f => f.name === m[1]) : undefined
  if (font) await injectFontIntoDoc(document, font)
}

watch(
  () => [pdfLayout.value, settings.reader.fontFamily] as const,
  ([layout]) => {
    if (layout === 'reflow') void ensureReflowFont()
  },
)

async function buildReflow() {
  const session = ++reflowSession
  reflowBuilding.value = true
  reflowError.value = ''
  reflowProcessed.value = 0
  const pages: ReflowPage[] = []
  const sizes: number[] = []
  try {
    for (let page = 1; page <= pageCount.value; page++) {
      const paragraphs = await ensureParas(page)
      if (session !== reflowSession) return
      const paras = paragraphs
        .map(p => ({
          id: p.id,
          text: origText(p),
          fontSize: p.fontSize ?? 10,
        }))
        .filter(p => p.text.trim())
      if (paras.length) {
        pages.push({ page, paras })
        sizes.push(...paras.map(p => p.fontSize).filter(Boolean))
      }
      reflowProcessed.value = page
      if (page % 4 === 0) {
        reflowPages.value = [...pages]
        await new Promise<void>(resolve => setTimeout(resolve, 0))
      }
    }
    sizes.sort((a, b) => a - b)
    reflowBodyFont.value = sizes[Math.floor(sizes.length / 2)] || 10
    reflowPages.value = pages
    reflowBuilt.value = true
    await ensureReflowFont()
  } catch (e: any) {
    console.error('reflow extraction failed:', e)
    reflowError.value = String(e?.message ?? e).slice(0, 200)
  } finally {
    if (session === reflowSession) reflowBuilding.value = false
  }
}

function ensureReflow(): Promise<void> {
  if (reflowBuilt.value) return Promise.resolve()
  if (!reflowBuildPromise) {
    reflowBuildPromise = buildReflow().finally(() => {
      reflowBuildPromise = null
    })
  }
  return reflowBuildPromise
}

function reflowPageAtCenter(): number {
  const el = reflowScroller.value
  if (!el) return currentPage.value
  const anchor = el.scrollTop + el.clientHeight * 0.32
  let page = reflowPages.value[0]?.page ?? currentPage.value
  for (const section of Array.from(el.querySelectorAll<HTMLElement>('[data-reflow-page]'))) {
    if (section.offsetTop > anchor) break
    page = Number(section.dataset.reflowPage) || page
  }
  return page
}

function onReflowScroll() {
  if (reflowScrollScheduled) return
  reflowScrollScheduled = true
  requestAnimationFrame(() => {
    reflowScrollScheduled = false
    const page = reflowPageAtCenter()
    if (page !== currentPage.value) currentPage.value = page
  })
}

function reflowGoto(n: number, smooth = false) {
  const el = reflowScroller.value
  if (!el || !reflowPages.value.length) return
  const clamped = Math.min(Math.max(1, n || 1), pageCount.value)
  const target = reflowPages.value.find(p => p.page >= clamped) ?? reflowPages.value.at(-1)
  if (!target) return
  const section = el.querySelector<HTMLElement>(`[data-reflow-page="${target.page}"]`)
  if (!section) return
  el.scrollTo({ top: Math.max(0, section.offsetTop - 24), behavior: smooth && !einkRuntime.value ? 'smooth' : 'auto' })
  currentPage.value = target.page
}

function reflowStep(direction: -1 | 1) {
  const pages = reflowPages.value
  if (!pages.length) return
  let index = pages.findIndex(p => p.page >= currentPage.value)
  if (index < 0) index = pages.length - 1
  const target = pages[Math.min(Math.max(0, index + direction), pages.length - 1)]
  reflowGoto(target.page, true)
}

async function switchPdfLayout(next: 'original' | 'reflow') {
  if (pdfLayout.value === next) return
  const targetPage = currentPage.value
  stopAutoRead()
  selection.value = null
  closeSelTr()
  zoomMenu.value = false
  shortcutsOpen.value = false
  typographyOpen.value = false
  backStack.value = []
  forwardStack.value = []
  settings.pdf.layout = next
  renderedScale.clear()
  await nextTick()
  if (next === 'reflow') {
    void ensureReflow().then(() => {
      if (pdfLayout.value === 'reflow') nextTick(() => reflowGoto(targetPage))
    })
    reflowGoto(targetPage)
  } else if (bookPaged.value) {
    await pagedGoto(targetPage)
  } else {
    attachScrollListener()
    scrollGoto(targetPage)
    updateViewport()
  }
  observeActiveViewport()
}

async function openOriginalPage(page: number) {
  currentPage.value = page
  await switchPdfLayout('original')
}

/* ================= 读书功能集 (藏书 PDF): 听书 / 自动翻页 ================= */

/** 页文本 (听书 / AI 上下文) */
const indexedPdfPages = new Set<number>()
const pdfMarginOpen = ref(false)
const pdfVisionImageUrl = ref('')
const pdfVisionPrompt = ref('')
const pdfVisionLabel = ref('')

function clearPdfVision() {
  pdfVisionImageUrl.value = ''
  pdfVisionPrompt.value = ''
  pdfVisionLabel.value = ''
}

function togglePdfMarginColumn() {
  pdfMarginOpen.value = !pdfMarginOpen.value
  if (pdfMarginOpen.value && pdfAiOpen.value) closePdfAssistant()
}

async function handlePdfSemanticGesture(payload: { gesture: SemanticGestureResult }, page: number) {
  const { gesture } = payload
  if (gesture.kind === 'none') return
  const lang = settings.language === 'en' ? 'en' : 'zh'
  const pageText = await pageTextFor(page).catch(() => '')
  if (gesture.kind === 'margin_bracket') {
    const excerpt = pageText.replace(/\s+/g, ' ').trim().slice(0, 360)
    await saveAiArtifact({
      id: `brk-${bookId}-${page}-${Date.now()}`,
      bookId,
      kind: 'card',
      title: `${meta.value?.title || bookId} · P${page} 摘录`,
      bodyMarkdown: excerpt || `P${page} 括号标出区域`,
      citationsJson: JSON.stringify([{ ref: `P${page}`, label: `P${page}`, locator: `P${page}` }]),
      updatedAt: Date.now(),
    })
    if (excerpt) {
      const chunks = chunkTextBlocks({ bookId, format: 'pdf', pageNumber: page, chapter: `P${page}`, locatorBase: `P${page}`, text: excerpt })
      if (chunks.length) void knowledgeIndex.upsert(chunks)
    }
    toast(lang === 'en' ? `Captured P${page} excerpt` : `已静默摘录第 ${page} 页论点`, 'info')
    return
  }
  pdfMarginOpen.value = false
  if (gesture.kind === 'lasso' && rasterClient) {
    try {
      const dims = dimensionsOf(page)
      const imgUrl = await cropPdfRegionToGrayscalePng({
        rasterClient,
        page,
        pageDims: dims,
        normBox: gesture.normBox,
        revision: rasterRevision,
      })
      pdfVisionImageUrl.value = imgUrl
      pdfVisionLabel.value = lang === 'en' ? `Circled region · P${page}` : `圈选区域 · 第 ${page} 页`
    } catch {
      pdfVisionImageUrl.value = ''
    }
  } else {
    pdfVisionImageUrl.value = ''
  }
  pdfVisionPrompt.value = semanticGesturePrompt(gesture.kind, pageText.slice(0, 400), lang)
  await openPdfAssistant()
}
async function pageTextFor(n: number): Promise<string> {
  const model = await ensurePageTextModel(n)
  const plain = model ? modelToPlainText(model) : ''
  if (plain && !indexedPdfPages.has(n)) {
    indexedPdfPages.add(n)
    setTimeout(() => {
      const chunks = chunkTextBlocks({
        bookId,
        format: 'pdf',
        pageNumber: n,
        chapter: `P${n}`,
        locatorBase: `P${n}`,
        text: plain,
      })
      if (chunks.length) void knowledgeIndex.upsert(chunks)
    }, 0)
  }
  return plain
}

/* ---- 自动阅读：翻页模式按页前进，滚动模式连续下移 ---- */
const autoReading = ref(false)
const autoPanel = ref(false)
let autoPageTimer: ReturnType<typeof setInterval> | undefined
let autoScrollFrame: number | undefined
let autoScrollAt = 0
let autoPanelTimer: ReturnType<typeof setTimeout> | undefined

function cancelAutoPanelCollapse() {
  clearTimeout(autoPanelTimer)
  autoPanelTimer = undefined
}

/** 自动阅读运行时，控制条短暂展示反馈后收起到顶部状态按钮。 */
function scheduleAutoPanelCollapse(delay = 1800) {
  cancelAutoPanelCollapse()
  if (!autoReading.value || !autoPanel.value) return
  autoPanelTimer = setTimeout(() => {
    autoPanel.value = false
    autoPanelTimer = undefined
  }, delay)
}

function collapseAutoPanel() {
  cancelAutoPanelCollapse()
  autoPanel.value = false
}

function toggleAutoPanel() {
  if (autoPanel.value) {
    collapseAutoPanel()
    return
  }
  autoPanel.value = true
  ttsPanel.value = false
  if (autoReading.value) scheduleAutoPanelCollapse(4000)
}

function stepAutoScroll(now: number) {
  if (!autoReading.value || bookPaged.value) return
  const el = pdfLayout.value === 'reflow' ? reflowScroller.value : scroller.value
  if (!el) {
    stopAutoRead()
    return
  }

  const maxTop = Math.max(0, el.scrollHeight - el.clientHeight)
  if (el.scrollTop >= maxTop - 1) {
    el.scrollTop = maxTop
    stopAutoRead()
    return
  }

  // “秒/页”在连续模式中换算为每秒滚动一个页面高度的速度。
  const elapsed = Math.min(Math.max(0, now - autoScrollAt), 100)
  const stepHeight = pdfLayout.value === 'reflow' ? el.clientHeight : holderH.value
  const pixelsPerMs = stepHeight / (settings.autoReadSeconds * 1000)
  autoScrollAt = now
  el.scrollTop = Math.min(maxTop, el.scrollTop + elapsed * pixelsPerMs)
  autoScrollFrame = requestAnimationFrame(stepAutoScroll)
}

function startAutoRead() {
  stopAutoRead()
  autoReading.value = true
  if (bookPaged.value) {
    autoPageTimer = setInterval(() => {
      if (atLastPage.value) {
        stopAutoRead()
        return
      }
      nextPage()
    }, settings.autoReadSeconds * 1000)
  } else if (einkRuntime.value) {
    autoPageTimer = setInterval(() => {
      const el = pdfLayout.value === 'reflow' ? reflowScroller.value : scroller.value
      if (!el || el.scrollTop + el.clientHeight >= el.scrollHeight - 1) {
        stopAutoRead()
        return
      }
      scrollByScreen(1)
    }, settings.autoReadSeconds * 1000)
  } else {
    autoScrollAt = performance.now()
    autoScrollFrame = requestAnimationFrame(stepAutoScroll)
  }
  scheduleAutoPanelCollapse()
}

function stopAutoRead() {
  autoReading.value = false
  clearInterval(autoPageTimer)
  autoPageTimer = undefined
  if (autoScrollFrame != null) cancelAnimationFrame(autoScrollFrame)
  autoScrollFrame = undefined
  autoScrollAt = 0
  cancelAutoPanelCollapse()
}

watch(() => settings.autoReadSeconds, () => {
  if (autoReading.value) startAutoRead()
})

/* ---- 听书 (Edge 在线 / 本地离线 / 系统语音) ---- */
const ttsPanel = ref(false)
const ttsState = ref<'stopped' | 'playing' | 'paused'>('stopped')
const pdfEndBlocked = computed(() => endRecommendationsOpen.value || drawerOpen.value || propertiesOpen.value || pdfSearchOpen.value || pdfAiOpen.value || moreMenu.value || zoomMenu.value || typographyOpen.value || shortcutsOpen.value || autoPanel.value || autoReading.value || ttsPanel.value || ttsState.value === 'playing' || !!selection.value || !!liveSel.value || !!activeAnnotation.value || !!bookmarkMutation)
function pdfEndPosition() {
  const viewport = bookPaged.value ? pagedBox.value : scroller.value
  const lastPage = bookPaged.value ? (pagedPages.value.at(-1) ?? 0) : pageCount.value
  const canvas = holderOf(pageCount.value)?.querySelector('canvas')
  return { viewport: viewport ?? null, lastPage, pageCount: pageCount.value, rendered: !!canvas?.width && !rendering.has(pageCount.value) }
}
function cancelPdfEndNavigation() { pdfEndManualInput = false; pdfEndGate.cancelPending() }
function markPdfEndInput() {
  if (!pdfPositionReady || loading.value || pdfEndBlocked.value || pdfLayout.value !== 'original') return
  const viewport = pdfEndPosition().viewport
  if (!viewport) return
  pdfEndManualInput = true
  pdfEndInputSize = `${viewport.clientWidth}:${viewport.clientHeight}`
}
function considerPdfEndOffer() {
  if (!readerAlive || !pdfPositionReady) return
  const position = pdfEndPosition()
  if (pdfEndManualInput && position.viewport && pdfEndInputSize !== `${position.viewport.clientWidth}:${position.viewport.clientHeight}`) cancelPdfEndNavigation()
  const atEnd = isPdfDocumentEnd(position)
  if (pdfEndGate.observe({bookId, atEnd, primary: true, loading: loading.value || !!error.value, unstable: pdfLayout.value !== 'original' || position.lastPage === pageCount.value && !position.rendered, navigating: false, inspecting: false, blocked: pdfEndBlocked.value, reason: pdfEndManualInput ? 'scroll' : null})) {
    pdfEndManualInput = false
    endRecommendationsOpen.value = true
  }
}
watch(pdfEndBlocked, blocked => {
  if (!blocked && pdfEndGate.consume(bookId, isPdfDocumentEnd(pdfEndPosition()), false)) endRecommendationsOpen.value = true
})
watch([zoom, mode, spreadMode, presentationMode], cancelPdfEndNavigation, { flush: 'sync' })
onBeforeRouteLeave(() => !endRecommendationsDialog.value?.isWriting())
onBeforeRouteUpdate(() => {
  if (endRecommendationsDialog.value?.isWriting()) return false
  lastRenderedPagedKey = ''
  return true
})
async function navigatePdfEndRecommendation(id: string) {
  if (endRecommendationsDialog.value?.isWriting()) return
  try { await flushProgress(); if (readerAlive) await router.push(`/book/${encodeURIComponent(id)}`) }
  catch { toast(settings.language === 'en' ? 'Could not save reading position; stay here and retry.' : '阅读位置保存失败，请留在此页重试。', 'error') }
}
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
let ttsSession = 0
let nativeSpeechBlob: Blob | null = null
let nativeSpeechVersion: Promise<string> | null = null
const nativeListening = ref<NativeSpeechSnapshot | null>(null)
const nativeSpeech = new NativeSpeechSession(async () => {
  if (!nativeSpeechBlob) throw Object.assign(new Error('source_unavailable'), { code: 'source_unavailable' })
  nativeSpeechVersion ??= speechSourceVersion(nativeSpeechBlob, 'mupdf-text-v1')
  return { owner: bookId, sourceVersion: await nativeSpeechVersion }
}, snapshot => {
  nativeListening.value = snapshot
  if (snapshot.state === 'playing' || (snapshot.state === 'preparing' && ttsState.value !== 'paused')) ttsState.value = 'playing'
  else if (snapshot.state === 'paused') ttsState.value = 'paused'
  else if (snapshot.state === 'finished' || snapshot.state === 'stopped') ttsState.value = 'stopped'
  else if (snapshot.state === 'error') { ttsState.value = 'stopped'; toast(t(systemTtsErrorKey({ code: snapshot.code })), 'error') }
  // No gotoPage: listening reconciliation never overwrites the reading location.
})

function nativePdfFeed(startPage: number): NativeSpeechFeed {
  if (!pdfDocOpen) throw Object.assign(new Error('extraction_failed'), { code: 'extraction_failed' })
  const total = pageCount.value
  let page = 1, chunk = 0
  let chunks: string[] = []
  let covered: number[] = []
  let startKey = ''
  return {
    expectedUnits: total,
    drainCoverage() { const result = covered; covered = []; return result },
    startKey() { if (!startKey) throw Object.assign(new Error('tts_empty'), { code: 'tts_empty' }); return startKey },
    async next() {
      while (page <= total) {
        if (!readerAlive || !pdfDocOpen) throw Object.assign(new Error('extraction_failed'), { code: 'extraction_failed' })
        if (!chunks.length) {
          if (page % 8 === 0) await new Promise(resolve => setTimeout(resolve, 0))
          if (!readerAlive || !pdfDocOpen) throw Object.assign(new Error('extraction_failed'), { code: 'extraction_failed' })
          try {
            const text = await pageTextFor(page)
            chunks = splitChunks(text)
          }
          catch (cause) { throw Object.assign(new Error('extraction_failed'), { code: 'extraction_failed', cause }) }
          covered.push(page - 1)
          chunk = 0
          if (!chunks.length) { page++; continue }
        }
        const key = `${page}:0:${chunk}`
        if (!startKey && page >= startPage) startKey = key
        const text = chunks[chunk++]!
        const sectionEnd = chunk === chunks.length
        if (sectionEnd) { page++; chunks = [] }
        return { key, text, sectionEnd }
      }
      return null
    },
  }
}

watch(() => [settings.ttsRate, settings.ttsVoice, settings.ttsEngine], () => {
  if (!nativeSpeech.attached && !nativeSpeech.isPreparing) return
  if (settings.ttsEngine !== 'system') { stopTTS(); return }
  void nativeSpeech.configure({ rate: settings.ttsRate, voice: settings.ttsVoice }).catch(error => toast(t(systemTtsErrorKey(error)), 'error'))
})

/** 长文本按标点切块, 避免超长 utterance 在部分引擎上卡死 */
function splitChunks(text: string, max = 400): string[] {
  const chunks: string[] = []
  let rest = text
  while (rest.length > max) {
    let cut = -1
    for (const re of [/[。！？.!?][^。！？.!?]*$/, /[；;，,][^；;，,]*$/, /\s\S*$/]) {
      const m = rest.slice(0, max).match(re)
      if (m && m.index != null && m.index > max * 0.3) {
        cut = m.index + 1
        break
      }
    }
    if (cut <= 0) cut = max
    chunks.push(rest.slice(0, cut))
    rest = rest.slice(cut)
  }
  if (rest.trim()) chunks.push(rest)
  return chunks
}

const waitWhilePaused = async () => {
  while (ttsState.value === 'paused') await new Promise(r => setTimeout(r, 200))
}
/** await 期间状态可能被外部修改, 用函数取值绕开 TS 控制流收窄 */
const ttsStopped = () => ttsState.value === 'stopped'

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
  ttsPanel.value = !ttsPanel.value
  if (ttsPanel.value) {
    autoPanel.value = false
    refreshLocalStatus()
    // 离线模型首次加载需 10–20s, 打开面板时就在后台加载
    warmUpSpeech()
    if (!ttsVoices.value.length) {
      ttsVoices.value = (await listVoicesSorted()).map(v => ({ name: v.name, lang: v.lang }))
    }
  }
}

async function startTTS() {
  const session = ++ttsSession
  stopSpeech()
  resetEdgeFailure()
  stopAutoRead()
  ttsState.value = 'playing'
  try {
    if (settings.ttsEngine === 'system' && isNativeSystemTts()) {
      const result = await nativeSpeech.play(nativePdfFeed(currentPage.value), { rate: settings.ttsRate, voice: settings.ttsVoice, deadline: 0, stopAtSection: false })
      if (result === 'finished' && session === ttsSession) toast(t('tts.bookFinished'), 'success')
      if (session === ttsSession) { nativeSpeech.detach(); ttsState.value = 'stopped' }
      return
    }
    let pageNum = currentPage.value
    let spokeAnything = false
    while (session === ttsSession && !ttsStopped() && pageNum <= pageCount.value) {
      const text = await pageTextFor(pageNum)
      if (text) {
        spokeAnything = true
        const chunks = splitChunks(text)
        let nextPageChunks: string[] | undefined
        for (let ci = 0; ci < chunks.length; ci++) {
          await waitWhilePaused()
          if (session !== ttsSession || ttsStopped()) return
          // 预取深度 2 块, 页末接上下一页开头, 翻页时不再等合成
          const upcoming = chunks.slice(ci + 1, ci + 3)
          if (upcoming.length < 2 && pageNum < pageCount.value) {
            nextPageChunks ??= splitChunks(await pageTextFor(pageNum + 1))
            if (session !== ttsSession || ttsStopped()) return
            upcoming.push(...nextPageChunks.slice(0, 2 - upcoming.length))
          }
          const speaking = speakText(chunks[ci])
          upcoming.forEach((next, i) => prefetchSpeech(next, i + 1))
          if (await speaking === 'cancelled' || session !== ttsSession) return
          pingReadingAuto()
        }
      }
      if (session !== ttsSession || ttsStopped()) return
      pageNum++
      if (pageNum > pageCount.value) break
      gotoPage(pageNum)
      await new Promise(r => setTimeout(r, 300))
    }
    if (!spokeAnything && session === ttsSession) {
      toast(t('tts.pdfNoText'), 'error', 4000)
    }
  } catch (e) {
    if (session !== ttsSession) return
    console.error(e)
    toast(t(systemTtsErrorKey(e)), 'error')
    stopSpeech()
  }
  if (session === ttsSession) ttsState.value = 'stopped'
}

function pauseTTS() {
  ttsState.value = 'paused'
  if (nativeSpeech.attached || nativeSpeech.isPreparing) void nativeSpeech.pause().catch(error => toast(t(systemTtsErrorKey(error)), 'error'))
  else pauseSpeech()
}

function resumeTTS() {
  ttsState.value = 'playing'
  if (nativeSpeech.attached || nativeSpeech.isPreparing) void nativeSpeech.resume().catch(error => toast(t(systemTtsErrorKey(error)), 'error'))
  else resumeSpeech()
}

const pdfSleepMinutes = ref(0)
let pdfSleepTimer: ReturnType<typeof setTimeout> | undefined

function setPdfSleepTimer(minutes: number) {
  clearTimeout(pdfSleepTimer)
  pdfSleepTimer = undefined
  pdfSleepMinutes.value = minutes
  if (minutes > 0) {
    pdfSleepTimer = setTimeout(() => {
      pdfSleepMinutes.value = 0
      pdfSleepTimer = undefined
      if (ttsState.value === 'playing') {
        pauseTTS()
        toast(t('tts.sleepDone'), 'info')
      }
    }, minutes * 60_000)
  }
}

function stopTTS() {
  ttsSession++
  ttsState.value = 'stopped'
  if (nativeSpeech.attached || nativeSpeech.isPreparing) void nativeSpeech.stop().catch(error => toast(t(systemTtsErrorKey(error)), 'error'))
  else stopSpeech()
  nativeListening.value = null
}
watch(ttsState, s => {
  if (s === 'stopped') setPdfSleepTimer(0)
})

/* ================= 生命周期 ================= */

function originalViewport(): HTMLElement | undefined {
  return bookPaged.value ? pagedBox.value : scroller.value
}

function scrollViewportBy(dx: number, dy: number, smooth = false): boolean {
  const viewport = pdfLayout.value === 'reflow' ? reflowScroller.value : originalViewport()
  if (!viewport) return false
  const left = viewport.scrollLeft
  const top = viewport.scrollTop
  const moved = Math.abs(dx) > 0.5 || Math.abs(dy) > 0.5
  if (viewport === scroller.value && moved) beginDiscreteScrollTurn()
  viewport.scrollBy({ left: dx, top: dy, behavior: smooth && !einkRuntime.value ? 'smooth' : 'auto' })
  const didMove = Math.abs(viewport.scrollLeft - left) > 0.5 || Math.abs(viewport.scrollTop - top) > 0.5
  if (viewport === scroller.value && !didMove) discreteScrollUntil = 0
  return didMove
}

function scrollByScreen(dir: 1 | -1, smooth = false) {
  const viewport = pdfLayout.value === 'reflow' ? reflowScroller.value : originalViewport()
  if (!viewport) return
  const step = einkRuntime.value
    ? Math.max(120, Math.round(viewport.clientHeight - 48))
    : Math.max(80, viewport.clientHeight * 0.88)
  const moved = scrollViewportBy(0, dir * step, smooth)
  if (bookPaged.value && !moved) void pagedTurnFromEdge(dir)
}

function cycleFitMode() {
  void applyZoom(zoom.value === 'fit-page' ? 'fit-width' : 'fit-page')
}

function isEditableShortcutTarget(target: EventTarget | null): boolean {
  if (!(target instanceof Element)) return false
  if (target.closest('input, textarea, select, [role="textbox"]')) return true
  return target instanceof HTMLElement && target.isContentEditable
}

function focusPageInput() {
  const input = paperRoot.value?.querySelector<HTMLInputElement>('.page-input')
  input?.focus()
  input?.select()
}

function runPdfShortcutCommand(command: PdfReaderShortcutCommandId) {
  switch (command) {
    case 'copy':
      void copySelection()
      break
    case 'print':
      void printDocument()
      break
    case 'saveAs':
      void saveDocumentAs()
      break
    case 'open':
      choosePdfToOpen()
      break
    case 'search':
      openPdfSearch()
      break
    case 'findNext':
    case 'findPrevious':
      if (!pdfSearchOpen.value) openPdfSearch()
      if (pdfSearchResults.value.length) {
        void activatePdfSearchHit(pdfSearchActive.value + (command === 'findPrevious' ? -1 : 1))
      }
      break
    case 'historyBack':
      goBack()
      break
    case 'historyForward':
      goForward()
      break
    case 'zoomIn':
      changeReaderZoom(1)
      break
    case 'zoomOut':
      changeReaderZoom(-1)
      break
    case 'zoomReset':
      resetReaderZoom()
      break
    case 'actualSize':
      void applyZoom(1)
      break
    case 'fitWidth':
      void applyZoom('fit-width')
      break
    case 'layoutSingle':
    case 'layoutFacing':
    case 'layoutBook': {
      const next = command === 'layoutSingle' ? 'single' : command === 'layoutFacing' ? 'facing' : 'book'
      void (async () => {
        if (pdfLayout.value === 'reflow') await switchPdfLayout('original')
        if (mode.value !== 'paged') await switchMode('paged')
        await setSpreadMode(next)
      })()
      break
    }
    case 'focusPage':
      focusPageInput()
      break
    case 'screenUp':
      scrollByScreen(-1)
      break
    case 'screenDown':
      scrollByScreen(1)
      break
    case 'closePanels':
      if (presentationMode.value) {
        void exitPresentation()
      } else if (isFullscreen.value) {
        void setFullscreen(false)
      } else if (pdfSearchOpen.value) {
        closePdfSearch()
      } else {
        selection.value = null
        liveSel.value = null
        dragSel = null
        activeAnnotation.value = null
        closeSelTr()
        closeDrawer()
        zoomMenu.value = false
        typographyOpen.value = false
        shortcutsOpen.value = false
        stopAutoRead()
        autoPanel.value = false
      }
      break
    case 'toggleHelp':
      toggleShortcutGuide()
      break
    case 'toggleFullscreen':
      void toggleFullscreen()
      break
    case 'presentation':
      void enterPresentation()
      break
    case 'toggleToc':
      toggleDrawerTab('toc')
      break
    case 'cycleFit':
      cycleFitMode()
      break
    case 'togglePageMode':
      void switchMode(mode.value === 'paged' ? 'scroll' : 'paged')
      break
    case 'firstPage':
      gotoPage(1)
      break
    case 'lastPage':
      gotoPage(pageCount.value)
      break
    case 'nextPage':
      nextPage()
      break
    case 'previousPage':
      prevPage()
      break
    case 'pageUp':
      scrollByScreen(-1)
      break
    case 'pageDown':
      scrollByScreen(1)
      break
    case 'lineUp': {
      const moved = scrollViewportBy(0, -48)
      if (bookPaged.value && !moved) void pagedTurnFromEdge(-1)
      break
    }
    case 'lineDown': {
      const moved = scrollViewportBy(0, 48)
      if (bookPaged.value && !moved) void pagedTurnFromEdge(1)
      break
    }
    case 'lineLeft': {
      const moved = scrollViewportBy(-64, 0)
      if (bookPaged.value && !moved) prevPage()
      break
    }
    case 'lineRight': {
      const moved = scrollViewportBy(64, 0)
      if (bookPaged.value && !moved) nextPage()
      break
    }
  }
}

async function readerBack() {
  if (endRecommendationsDialog.value?.isWriting()) return
  if (endRecommendationsOpen.value) { endRecommendationsOpen.value = false; return }
  if (bookmarkMutation) { await bookmarkMutation; return }
  if (activeAnnotation.value) {
    if (activeAnnotation.value.id) { await saveNote(); return }
    activeAnnotation.value = null
    return
  }
  if (selection.value || liveSel.value) {
    selection.value = null
    liveSel.value = null
    dragSel = null
    window.getSelection()?.removeAllRanges()
    closeSelTr()
    return
  }
  if (pdfCitationPeek.activePeek.value) { closeCitationPeek(); return }
  if (pdfAiOpen.value) { closePdfAssistant(); return }
  if (pdfSearchOpen.value) { closePdfSearch(); return }
  if (drawerOpen.value || moreMenu.value || propertiesOpen.value || zoomMenu.value
    || typographyOpen.value || shortcutsOpen.value || autoPanel.value || ttsPanel.value) {
    closeDrawer()
    moreMenu.value = false
    propertiesOpen.value = false
    zoomMenu.value = false
    typographyOpen.value = false
    shortcutsOpen.value = false
    autoPanel.value = false
    ttsPanel.value = false
    return
  }
  if (autoReading.value) { stopAutoRead(); return }
  if (presentationMode.value) { await exitPresentation(); return }
  if (isFullscreen.value) { await setFullscreen(false); return }
  await flushProgress()
  if (readerAlive && nativeBackHost.__pagewiseReaderBack === handleNativeReaderBack) await router.push(backTarget)
}

const nativeBackHost = window as Window & { __pagewiseReaderBack?: () => boolean }
let nativeBackPending = false
function handleNativeReaderBack(): boolean {
  if (!readerAlive || nativeBackHost.__pagewiseReaderBack !== handleNativeReaderBack) return false
  if (nativeBackPending) return true
  nativeBackPending = true
  void readerBack().catch(error => {
    if (!readerAlive || nativeBackHost.__pagewiseReaderBack !== handleNativeReaderBack) return
    console.error('Pagewise: native Back failed', error)
    toast(t('reader.progressSaveFailed'), 'error')
  }).finally(() => { nativeBackPending = false })
  return true
}
let unbindPdfHardwareKeys: (() => void) | null = null
function resolvePdfRouteTargetPage(raw: unknown): number | null {
  if (typeof raw !== 'string' || !raw.trim()) return null
  const decoded = decodeLoc(raw.trim())
  if (decoded && Number.isFinite(decoded.page) && decoded.page >= 1) return decoded.page
  const parsed = parseInt(raw.trim(), 10)
  return Number.isFinite(parsed) && parsed >= 1 ? parsed : null
}
const pdfModalOrPopoverOpen = computed(() =>
  moreMenu.value
  || zoomMenu.value
  || drawerOpen.value
  || pdfSearchOpen.value
  || propertiesOpen.value
  || shortcutsOpen.value
  || typographyOpen.value
  || (pdfAiOpen.value && !widePdfViewport.value)
  || ttsPanel.value
  || autoPanel.value
  || endRecommendationsOpen.value
  || activeAnnotation.value !== null
  || selection.value !== null
  || selTr.value !== null,
)
const pdfBlockingKeyOverlay = computed(() =>
  moreMenu.value
  || zoomMenu.value
  || (drawerOpen.value && !widePdfViewport.value)
  || (pdfSearchOpen.value && !widePdfViewport.value)
  || propertiesOpen.value
  || shortcutsOpen.value
  || typographyOpen.value
  || (pdfAiOpen.value && !widePdfViewport.value)
  || ttsPanel.value
  || autoPanel.value
  || endRecommendationsOpen.value
  || activeAnnotation.value !== null
  || selection.value !== null
  || selTr.value !== null,
)
function isPdfInteractiveFocused(): boolean {
  const el = document.activeElement as HTMLElement | null
  return !!el && (el.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(el.tagName))
}
onMounted(() => {
  nativeBackHost.__pagewiseReaderBack = handleNativeReaderBack
  window.addEventListener('resize', onPdfViewportResize)
  unbindPdfHardwareKeys = onyxNativeAccelerator.bindHardwarePageTurn(dir => {
    if (pdfBlockingKeyOverlay.value || isPdfInteractiveFocused()) return
    runPdfShortcutCommand(dir === 'next' ? 'nextPage' : 'previousPage')
  })
})
watch(
  [() => settings.readingMode.eink.volumeKeysEnabled, pdfBlockingKeyOverlay] as const,
  ([volEnabled, blocked]) => {
    onyxNativeAccelerator.setHardwareKeyCapture(!blocked, volEnabled !== false)
  },
  { immediate: true },
)
watch(pdfModalOrPopoverOpen, (open, prev) => {
  if (prev && !open && einkRuntime.value) {
    onyxEpd.repaintAfterOverlayClose('regal')
  }
})
watch(() => [settings.readingMode.eink.enabled, settings.readingMode.eink.gcIntervalPages] as const, ([enabled, interval]) => {
  onyxEpd.configureGcInterval(enabled ? interval : 0)
}, { immediate: true })
onBeforeUnmount(() => {
  onyxNativeAccelerator.setHardwareKeyCapture(false, settings.readingMode.eink.volumeKeysEnabled !== false)
  pdfNoteDraftSaver?.flush()
  window.removeEventListener('resize', onPdfViewportResize)
  unbindPdfHardwareKeys?.()
  unbindPdfHardwareKeys = null
  if (nativeBackHost.__pagewiseReaderBack === handleNativeReaderBack) delete nativeBackHost.__pagewiseReaderBack
})

function handleKeydown(e: KeyboardEvent) {
  if (endRecommendationsOpen.value) return
  dispatchPdfReaderShortcut(e, isMacPlatform, {
    state: {
      isPaper: false,
      pdfLayout: pdfLayout.value,
    },
    isEditableTarget: () => isEditableShortcutTarget(e.target),
    canHandleCommand: command => command !== 'copy'
      || Boolean(selection.value?.text) && !window.getSelection()?.toString(),
    runCommand: runPdfShortcutCommand,
  })
}

onMounted(async () => {
  window.addEventListener('keydown', handleKeydown)
  document.addEventListener('fullscreenchange', onFullscreenChange)
  document.addEventListener('webkitfullscreenchange', onFullscreenChange as EventListener)
  if (isTauri()) {
    try {
      const { getCurrentWindow } = await import('@tauri-apps/api/window')
      if (!readerAlive) return
      const currentWindow = getCurrentWindow()
      const active = await currentWindow.isFullscreen()
      if (!readerAlive) return
      isFullscreen.value = active
      const unlisten = await currentWindow.onResized(async () => {
        const active = await currentWindow.isFullscreen()
        if (!readerAlive) return
        const wasFullscreen = isFullscreen.value
        isFullscreen.value = active
        if (wasFullscreen && !active && presentationMode.value) void exitPresentation(false)
      })
      if (!readerAlive) { unlisten(); return }
      fullscreenWindowUnlisten = unlisten
    } catch { /* 浏览器环境或窗口权限不支持时忽略 */ }
  }
  try {
    const storage = await getStorage()
    if (!readerAlive) return
    const streamUrlPromise = storage.getBookStreamUrl
      ? storage.getBookStreamUrl(bookId).catch(() => undefined)
      : Promise.resolve(undefined)
    const [book, storedAnnotations, streamUrl] = await Promise.all([
      storage.getBook(bookId),
      storage.listAnnotations(bookId).catch(() => [] as AnnotationRec[]),
      streamUrlPromise,
    ])
    if (!readerAlive) return
    meta.value = book
    if (!meta.value) {
      error.value = t('reader.bookNotFound')
      return
    }
    if (!isSupportedBookFormat(meta.value.format)) {
      error.value = t('book.unsupportedFormat', { format: meta.value.format })
      return
    }
    if (meta.value.format !== 'pdf') {
      void router.replace(`/read/${bookId}`)
      return
    }
    annotations.value = storedAnnotations.filter(a => decodeLoc(a.cfi))
    const probedSize = streamUrl ? await probeBookStreamSize(streamUrl) : null
    if (!readerAlive) return
    if (streamUrl && probedSize && probedSize > 0) {
      nativeSpeechBlob = new RangeBackedFile(streamUrl, probedSize, meta.value.fileName, 'application/pdf') as unknown as Blob
      sourcePdfBlob = null
      rasterClient = new PdfRasterClient(new Blob(), undefined, 20_000, streamUrl)
    } else {
      const blob = await storage.getBookFile(bookId)
      if (!readerAlive) return
      nativeSpeechBlob = blob
      sourcePdfBlob = blob.slice(0, blob.size, 'application/pdf')
      rasterClient = new PdfRasterClient(sourcePdfBlob)
      const headBytes = await blob.slice(0, 16).arrayBuffer()
      if (!readerAlive) return
      sourcePdfVersion.value = new TextDecoder('latin1')
        .decode(headBytes)
        .match(/%PDF-(\d\.\d)/)?.[1] ?? ''
    }
    // 流式阅读已下线；读取旧设置时也必须回到原版 PDF。
    settings.pdf.layout = 'original'
    settings.pdf.renderer = 'mupdf'
    const opened = await rasterClient.getMeta()
    if (!readerAlive) { rasterClient?.close(); rasterClient = null; return }
    if (!opened.pageCount || !opened.pageDims.length) {
      rasterClient?.close(); rasterClient = null
      throw new Error(t('reader.cantOpenPdf'))
    }
    pdfDocOpen = true
    pdfMetaInfo = opened.info ?? {}
    if (opened.pdfVersion) sourcePdfVersion.value = opened.pdfVersion
    pageCount.value = opened.pageCount
    pageDims.value = opened.pageDims.map(page => ({ w: page.w, h: page.h }))
    baseDims.value = pageDims.value[0] ?? { w: 612, h: 792 }
    const requestedPage = resolvePdfRouteTargetPage(route.query.loc)
    const recoveredCheckpoint = onyxNativeAccelerator.consumeReadingCheckpoint()
    if (recoveredCheckpoint && recoveredCheckpoint.bookId === bookId && recoveredCheckpoint.readingDeltaSeconds > 0) {
      void library.addReadingTime(bookId, recoveredCheckpoint.readingDeltaSeconds, recoveredCheckpoint.updatedAtMs || undefined)
    }
    const useCheckpointPage = Boolean(
      requestedPage == null
      && recoveredCheckpoint
      && recoveredCheckpoint.bookId === bookId
      && recoveredCheckpoint.updatedAtMs > (meta.value.lastReadAt ?? 0),
    )
    const checkpointPage = useCheckpointPage && recoveredCheckpoint
      ? (parseInt(recoveredCheckpoint.cfi, 10) || Math.round(recoveredCheckpoint.progress * pageCount.value))
      : NaN
    const saved = requestedPage ?? (Number.isFinite(checkpointPage) && checkpointPage >= 1 ? checkpointPage : parseInt(meta.value.location ?? '1', 10))
    currentPage.value = Number.isFinite(saved)
      ? Math.min(Math.max(saved, 1), pageCount.value)
      : 1
    if (useCheckpointPage && Number.isFinite(checkpointPage) && checkpointPage >= 1 && checkpointPage <= pageCount.value) {
      void library.saveProgress(bookId, String(currentPage.value), pageCount.value ? currentPage.value / pageCount.value : 0)
    }
    syncPdfSleepCoverIfEnabled()
    loading.value = false
    await nextTick()
    if (!readerAlive) return
    if (pdfLayout.value === 'reflow') {
      const targetPage = currentPage.value
      void ensureReflow().then(() => {
        if (readerAlive && pdfLayout.value === 'reflow') nextTick(() => { if (readerAlive) reflowGoto(targetPage) })
      })
    } else if (bookPaged.value) {
      currentPage.value = spreadOf(currentPage.value)[0]
      await nextTick()
      if (!readerAlive) return
      await renderPaged()
    } else {
      curScale.value = typeof zoom.value === 'number' ? fixedZoomScale(zoom.value) : fitScale(zoom.value)
      attachScrollListener()
      await nextTick()
      if (!readerAlive) return
      if (currentPage.value > 1) scrollGoto(currentPage.value)
      updateViewport()
    }
    if (!readerAlive) return
    markLaidOut()
    if (einkRuntime.value) {
      requestAnimationFrame(() => {
        if (readerAlive) onyxEpd.repaint('regal')
      })
    }
    buildOutline()
    resizeObserver = new ResizeObserver(() => {
      clearTimeout(resizeTimer)
      resizeTimer = setTimeout(() => {
        if (pdfLayout.value === 'original') {
          if (bookPaged.value) void renderPaged()
          else if (typeof zoom.value !== 'number') void relayout()
          else if (renderedScale.get(currentPage.value) !== renderKeyFor(currentPage.value, curScale.value)) {
            renderedScale.clear()
            updateViewport()
          }
        }
      }, 200)
    })
    observeActiveViewport()
    pdfPositionReady = true
    considerPdfEndOffer()
    try {
      if (isNativeSystemTts()) {
        const native = await nativeSpeech.attach()
        if (native && readerAlive) {
          settings.ttsEngine = 'system'; settings.ttsVoice = native.voice; settings.ttsRate = native.rate
          ttsPanel.value = true
        } else if (!readerAlive) nativeSpeech.detach()
      }
    } catch (nativeError) { if (readerAlive) toast(t(systemTtsErrorKey(nativeError)), 'error') }
  } catch (e: any) {
    if (readerAlive) {
      console.error(e)
      error.value = e?.message === 'busy' ? t('reader.folderBusy') : (e?.message ?? t('reader.cantOpenPdf'))
    }
  } finally {
    if (readerAlive) loading.value = false
  }
})

watch(() => route.query.loc, raw => {
  if (!readerAlive || loading.value || !pageCount.value) return
  const target = resolvePdfRouteTargetPage(raw)
  if (target != null && target <= pageCount.value) gotoPage(target)
})
watch([pdfSearchOpen, drawerOpen, typographyOpen, ttsPanel, moreMenu, propertiesOpen], flags => {
  if (pdfAiOpen.value && flags.some(Boolean)) closePdfAssistant()
})
watch(() => [einkRuntime.value, autoReading.value, ttsState.value] as const, ([, autoOn, tts]) => {
  void setKeepScreenOn(autoOn || tts === 'playing')
})

let lastPdfSleepCoverKey = ''
function syncPdfSleepCoverIfEnabled(): void {
  if (!settings.readingMode.eink.sleepCover || !meta.value || pageCount.value <= 0) return
  const pct = Math.max(0, Math.min(100, Math.round((currentPage.value / pageCount.value) * 100)))
  const title = meta.value.title ?? ''
  const author = meta.value.author ?? ''
  const key = `${bookId}:${pct}:${title}:${author}`
  if (key === lastPdfSleepCoverKey) return
  lastPdfSleepCoverKey = key
  try {
    const bridge = (window as Window & { LightReadInsets?: { updateSleepCover?: (t: string, a: string, p: number, c: string) => string } }).LightReadInsets
    bridge?.updateSleepCover?.(title, author, pct, `covers/${bookId}.jpg`)
  } catch { /* ignore */ }
}

// 切后台 / 进程可能被回收: 把防抖中的当前页立即落库; 失败留给下次有界重试的旧值。
function onVisibilityCheckpoint() {
  if (document.visibilityState !== 'hidden' || !readerAlive) return
  pdfNoteDraftSaver?.flush()
  void flushProgress().catch(reportProgressError)
  syncPdfSleepCoverIfEnabled()
}
function onPdfBeforeUnload() {
  if (readerAlive) pdfNoteDraftSaver?.flush()
}

document.addEventListener('visibilitychange', onVisibilityCheckpoint)
window.addEventListener('beforeunload', onPdfBeforeUnload)

onBeforeUnmount(() => {
  pagedGotoEpoch++
  syncPdfSleepCoverIfEnabled()
  void setKeepScreenOn(false)
  document.removeEventListener('visibilitychange', onVisibilityCheckpoint)
  window.removeEventListener('beforeunload', onPdfBeforeUnload)
  readerAlive = false
  pdfEndGate.dispose()
  // 卸载前先取消防抖并写入最后位置; 失败不回滚已显示的内容, 也不阻塞退出。
  void flushProgress().catch(() => { /* 退出时无法保证展示提示 */ })
  pdfPositionReady = false
  closePdfAssistant()
  reflowSession++
  window.removeEventListener('keydown', handleKeydown)
  document.removeEventListener('fullscreenchange', onFullscreenChange)
  document.removeEventListener('webkitfullscreenchange', onFullscreenChange as EventListener)
  fullscreenWindowUnlisten?.()
  fullscreenWindowUnlisten = undefined
  selTrSession++
  ttsSession++
  if (nativeSpeech.attached && !nativeSpeech.isPreparing) nativeSpeech.detach()
  else stopTTS()
  ttsState.value = 'stopped'
  stopAutoRead()
  resizeObserver?.disconnect()
  listenedScroller?.removeEventListener('scroll', onScroll)
  listenedScroller = undefined
  clearTimeout(saveTimer)
  clearTimeout(settleTimer)
  clearTimeout(resizeTimer)
  clearTimeout(wheelPageReset)
  clearTimeout(pdfSearchTimer)
  clearInterval(pdfClockTimer)
  clearTouchSelPending()
  pdfSearchSession++
  thumbnailObserver?.disconnect()
  thumbnailObserver = null
  thumbnailQueue.length = 0
  thumbnailQueued.clear()
  thumbnailRendered.clear()
  thumbnailLastUsed.clear()
  window.removeEventListener('pointermove', onDragMove)
  window.removeEventListener('pointermove', onPanMove)
  // dragSel / panDrag 可能已登记一次性 pointerup; 卸载后不应再用旧状态回调。
  window.removeEventListener('pointerup', onDragUp)
  window.removeEventListener('pointerup', onPanUp)
  panDrag?.viewport.classList.remove('is-panning')
  panDrag = null
  pdfDocOpen = false
  pdfMetaInfo = {}
  pageTextCache.clear()
  pageTextInflight.clear()
  rasterClient?.close()
  rasterClient = null
  bitmapCache.clear()
  paragraphCache.clear()
  pageLinksCache.clear()
  cropDetectInFlight.clear()
  prefetchQueue.length = 0
  sourcePdfBlob = null
  nativeSpeechBlob = null
})
</script>

<template>
  <div
    ref="paperRoot"
    class="paper"
    :class="[{ 'is-fullscreen': isFullscreen, 'is-presentation': presentationMode, 'lr-eink': settings.readingMode.eink.enabled, 'eink-reduced-motion': einkRuntime }, `pdf-contrast-${pdfContrast}`]"
    :data-reader-theme="resolveReaderTheme(settings.reader.theme, resolvedTheme === 'dark')"
  >
    <svg aria-hidden="true" width="0" height="0" style="position: absolute; width: 0; height: 0; pointer-events: none">
      <defs>
        <filter id="pw-pdf-scan-darken">
          <feComponentTransfer>
            <feFuncR type="gamma" amplitude="1" exponent="1.55" offset="0" />
            <feFuncG type="gamma" amplitude="1" exponent="1.55" offset="0" />
            <feFuncB type="gamma" amplitude="1" exponent="1.55" offset="0" />
          </feComponentTransfer>
        </filter>
      </defs>
    </svg>
    <BookEndRecommendationsDialog v-if="endRecommendationsOpen" ref="endRecommendationsDialog" v-model="endRecommendationsOpen" :book-id="bookId" @navigate="navigatePdfEndRecommendation" />
    <input
      ref="pdfOpenInput"
      data-reader-pdf-open
      type="file"
      accept=".pdf,application/pdf"
      hidden
      @change="onPdfOpenPicked"
    />
    <header v-show="pdfBarsVisible" class="paper-header">
      <div class="paper-bar">
        <div class="paper-document">
          <button class="icon-btn document-back" :title="backLabel" @click="handleNativeReaderBack">
            <AppIcon name="back" /><span>{{ backLabel }}</span>
          </button>
          <div class="paper-title">
            <strong>{{ meta?.title }}</strong>
            <span>{{ t('reader.documentMeta', { total: pageCount, current: currentPage }) }}</span>
          </div>
        </div>

        <div v-if="!einkRuntime" class="paper-context-actions">
          <button class="btn btn-sm change-document" @click="handleNativeReaderBack">
            {{ t('reader.changeDocument') }}
          </button>
        </div>
      </div>

      <div v-if="einkRuntime" class="eink-quick-strip" role="toolbar" aria-label="墨水屏快捷控制">
        <button
          type="button"
          class="eink-quick-btn"
          :class="{ active: autoCropEnabled }"
          :aria-pressed="autoCropEnabled"
          @click="toggleAutoCrop"
        >切白边</button>
        <button
          type="button"
          class="eink-quick-btn"
          :class="{ active: academicTwoColEnabled }"
          :aria-pressed="academicTwoColEnabled"
          @click="toggleAcademicTwoCol"
        >双栏</button>
        <button
          type="button"
          class="eink-quick-btn"
          :class="{ active: pdfContrast !== 'normal' }"
          @click="cyclePdfContrast"
        >{{ pdfContrastLabel }}</button>
        <span class="eink-quick-sep" aria-hidden="true" />
        <button
          type="button"
          class="eink-quick-btn"
          :class="{ active: scribbleEnabled }"
          :aria-pressed="scribbleEnabled"
          @click="scribbleEnabled = !scribbleEnabled"
        >手写</button>
        <span class="eink-quick-sep" aria-hidden="true" />
        <button
          v-if="frontLightState.supported"
          type="button"
          class="eink-quick-btn"
          :class="{ active: pdfQuickLightOpen }"
          @click="frontLightState = onyxFrontLight.refresh(); pdfQuickLightOpen = !pdfQuickLightOpen"
        >前光</button>
        <button type="button" class="eink-quick-btn" @click="onyxEpd.repaint('gc')">全刷</button>
      </div>
      <div v-if="einkRuntime && pdfQuickLightOpen && frontLightState.supported" class="eink-light-popover card">
        <div class="eink-light-presets">
          <button type="button" @click="applyPdfLightPreset('daylight')">日间</button>
          <button type="button" @click="applyPdfLightPreset('eyecare')">护眼</button>
          <button type="button" @click="applyPdfLightPreset('night')">夜间</button>
          <button type="button" @click="applyPdfLightPreset('off')">关闭</button>
        </div>
        <div class="eink-light-steppers">
          <span class="eink-light-label">冷光</span>
          <button type="button" class="eink-quick-btn" @click="stepPdfLight('cold', -10)">−</button>
          <span class="eink-light-gauge" aria-hidden="true"><span :style="{ width: `${Math.max(0, Math.min(100, frontLightState.cold))}%` }" /></span>
          <button type="button" class="eink-quick-btn" @click="stepPdfLight('cold', 10)">+</button>
          <span class="eink-light-pct">{{ frontLightState.cold }}%</span>
          <template v-if="frontLightState.ctmSupported">
            <span class="eink-quick-sep" aria-hidden="true" />
            <span class="eink-light-label">暖光</span>
            <button type="button" class="eink-quick-btn" @click="stepPdfLight('warm', -10)">−</button>
            <span class="eink-light-gauge" aria-hidden="true"><span :style="{ width: `${Math.max(0, Math.min(100, frontLightState.warm))}%` }" /></span>
            <button type="button" class="eink-quick-btn" @click="stepPdfLight('warm', 10)">+</button>
            <span class="eink-light-pct">{{ frontLightState.warm }}%</span>
          </template>
        </div>
      </div>

      <div class="pdf-toolbar paper-actions">
        <div class="toolbar-group toolbar-primary">
          <button
            class="icon-btn pdf-action-btn"
            :class="{ 'icon-active': tocOpen }"
            :title="t('reader.toc')"
            :aria-label="t('reader.toc')"
            :aria-pressed="tocOpen"
            @click="toggleDrawerTab('toc')"
          >
            <AppIcon name="toc" :size="28" :emphasis="tocOpen" aria-hidden="true" /><span>{{ t('reader.toc') }}</span>
          </button>
          <button
            class="icon-btn pdf-action-btn"
            :class="{ 'icon-active': pdfSearchOpen }"
            :title="`${t('reader.searchInBook')} (${primaryShortcutLabel} F)`"
            :aria-label="t('reader.searchInBook')"
            :aria-pressed="pdfSearchOpen"
            @click="pdfSearchOpen ? closePdfSearch() : openPdfSearch()"
          >
            <AppIcon name="searchInBook" :size="28" :emphasis="pdfSearchOpen" aria-hidden="true" /><span>{{ t('common.search') }}</span>
          </button>
          <button
            class="icon-btn pdf-action-btn"
            :title="isPdfBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
            :aria-label="isPdfBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
            :aria-pressed="isPdfBookmarked"
            :class="{ 'icon-active': isPdfBookmarked }"
            :disabled="bookmarkBusy || loading || !!error || !pageCount"
            data-testid="pdf-bookmark-toggle"
            @click="togglePdfBookmark"
          >
            <AppIcon :name="isPdfBookmarked ? 'bookmark' : 'bookmarkBorder'" :size="28" aria-hidden="true" /><span>{{ t('reader.bookmark') }}</span>
          </button>
          <button
            class="icon-btn pdf-action-btn"
            :class="{ 'icon-active': annoOpen }"
            :title="t('reader.annotationsBookmarks')"
            :aria-label="t('reader.annotationsBookmarks')"
            :aria-pressed="annoOpen"
            @click="toggleDrawerTab('annotations')"
          >
            <AppIcon name="annotations" :size="28" :emphasis="annoOpen" aria-hidden="true" /><span>{{ t('reader.dockNotes') }}</span>
          </button>
          <button
            class="icon-btn pdf-action-btn"
            :title="t('ai.title')"
            :aria-label="t('ai.title')"
            :aria-expanded="pdfAiOpen"
            :class="{ 'icon-active': pdfAiOpen }"
            :disabled="loading || !!error || !pageCount"
            data-testid="pdf-assistant-toggle"
            @click="openPdfAssistant"
          >
            <AppIcon name="ai" :size="28" aria-hidden="true" /><span>{{ t('ai.title') }}</span>
          </button>
          <button
            v-if="widePdfViewport"
            type="button"
            class="icon-btn"
            :class="{ 'icon-active': pdfMarginOpen }"
            :aria-pressed="pdfMarginOpen"
            data-testid="pdf-margin-toggle"
            @click="togglePdfMarginColumn"
          >
            <span>{{ settings.language === 'en' ? 'Margin' : '眉批' }}</span>
          </button>
          <button
            class="icon-btn pdf-action-btn"
            :class="{ 'icon-active': ttsState !== 'stopped' || ttsPanel }"
            :title="ttsState !== 'stopped' ? t('tts.readingNow') : t('tts.title')"
            :aria-label="t('tts.title')"
            :aria-pressed="ttsState !== 'stopped' || ttsPanel"
            @click="openTTSPanel"
          >
            <AppIcon name="audio" :size="28" :emphasis="ttsState !== 'stopped' || ttsPanel" aria-hidden="true" /><span>{{ t('tts.title') }}</span>
          </button>
          <button
            class="icon-btn pdf-action-btn"
            :class="{ 'icon-active': pdfLayout === 'reflow' ? typographyOpen : zoomMenu }"
            :title="t('reader.typography')"
            :aria-label="t('reader.typography')"
            :aria-pressed="pdfLayout === 'reflow' ? typographyOpen : zoomMenu"
            @click="pdfLayout === 'reflow' ? (typographyOpen = !typographyOpen) : (zoomMenu = !zoomMenu)"
          >
            <AppIcon name="typography" :size="28" :emphasis="pdfLayout === 'reflow' ? typographyOpen : zoomMenu" aria-hidden="true" /><span>{{ t('reader.dockTypography') }}</span>
          </button>
        </div>
        <span class="toolbar-sep" />

        <div class="toolbar-group toolbar-secondary">
          <button
            class="icon-btn"
            :class="{ 'icon-active': thumbnailOpen }"
            :title="t('reader.thumbnails')"
            :aria-pressed="thumbnailOpen"
            @click="toggleDrawerTab('thumbnails')"
          >
            <AppIcon name="thumbnails" /><span>{{ t('reader.thumbnails') }}</span>
          </button>
        </div>
        <span class="toolbar-sep" />

        <div v-if="!einkRuntime" class="toolbar-group toolbar-page">
          <button class="icon-btn" :title="t('reader.prevPage')" :disabled="atFirstPage" @click="prevPage">
            <AppIcon name="back" /><span>{{ t('reader.prevPage') }}</span>
          </button>
          <span class="paper-pagenum">
            <input v-model="pageInput" class="input page-input" :aria-label="t('common.current')" @keydown.enter="onPdfPageInputEnter" @blur="jumpTo" />
            <span>/ {{ pageCount }}</span>
          </span>
          <button class="icon-btn" :title="t('reader.nextPage')" :disabled="atLastPage" @click="nextPage">
            <AppIcon name="next" /><span>{{ t('reader.nextPage') }}</span>
          </button>
        </div>
        <span v-if="!einkRuntime" class="toolbar-sep" />

        <div class="toolbar-group toolbar-zoom">
          <template v-if="pdfLayout === 'original'">
            <button class="icon-btn" :title="`${t('reader.zoomOut')} (${primaryShortcutLabel} −)`" @click="zoomStep(-1)"><AppIcon name="zoomOut" /><span>{{ t('reader.zoomOut') }}</span></button>
            <button class="dock-zoom" @click="zoomMenu = !zoomMenu">
              {{ zoom === 'fit-page' ? t('reader.fitPage') : zoom === 'fit-width' ? t('reader.fitWidth') : zoomPercentLabel(zoom as number) }}
              <span class="dock-caret">⌄</span>
          </button>
            <button class="icon-btn" :title="`${t('reader.zoomIn')} (${primaryShortcutLabel} +)`" @click="zoomStep(1)"><AppIcon name="zoomIn" /><span>{{ t('reader.zoomIn') }}</span></button>
          </template>
          <button v-else class="dock-zoom" @click="typographyOpen = !typographyOpen">
            Aa · {{ settings.reader.fontSize }}
            <span class="dock-caret">⌄</span>
          </button>
        </div>
        <span class="toolbar-sep" />

        <div class="toolbar-group toolbar-layout">
          <div class="reader-segment" role="group" :aria-label="t('reader.mode')">
            <button
              type="button"
              :class="{ active: mode === 'scroll' }"
              :aria-pressed="mode === 'scroll'"
              @click="switchMode('scroll')"
            >{{ t('reader.scrolled') }}</button>
            <button
              type="button"
              :class="{ active: mode === 'paged' }"
              :aria-pressed="mode === 'paged'"
              @click="switchMode('paged')"
            >{{ t('reader.paginated') }}</button>
          </div>
          <div class="reader-segment fit-segment" role="group" :aria-label="t('reader.fitHeight') + ' / ' + t('reader.fitWidth')">
            <button
              type="button"
              :class="{ active: zoom === 'fit-page' }"
              :aria-pressed="zoom === 'fit-page'"
              @click="setPagedFit('fitH')"
            >{{ t('reader.fitHeight') }}</button>
            <button
              type="button"
              :class="{ active: zoom === 'fit-width' }"
              :aria-pressed="zoom === 'fit-width'"
              @click="setPagedFit('fitW')"
            >{{ t('reader.fitWidth') }}</button>
          </div>
          <!-- 竖屏锁定单页滚动时对页 / 书籍视图不生效, 收起省出工具栏空间 -->
          <div v-if="!pdfEffective.portraitLocked" class="reader-segment page-view-segment no-phone" role="group" :aria-label="t('reader.pageView')">
            <button
              type="button"
              :class="{ active: spreadMode === 'single' }"
              :aria-label="t('reader.singlePage')"
              :title="t('reader.singlePage')"
              :aria-pressed="spreadMode === 'single'"
              @click="setSpreadMode('single')"
            >
              <AppIcon name="singlePage" /><span>{{ t('reader.singlePage') }}</span>
            </button>
            <button
              type="button"
              :class="{ active: spreadMode === 'facing' }"
              :aria-label="t('reader.facingPages')"
              :title="t('reader.facingPages')"
              :aria-pressed="spreadMode === 'facing'"
              @click="setSpreadMode('facing')"
            >
              <AppIcon name="facingPages" /><span>{{ t('reader.facingPages') }}</span>
            </button>
            <button
              type="button"
              :class="{ active: spreadMode === 'book' }"
              :aria-label="t('reader.bookView')"
              :title="t('reader.bookView')"
              :aria-pressed="spreadMode === 'book'"
              @click="setSpreadMode('book')"
            >
              <AppIcon name="facingPages" /><span>{{ t('reader.bookView') }}</span>
            </button>
          </div>
          <button
            type="button"
            class="reader-tool"
            :class="{ active: autoReading || autoPanel }"
            :aria-pressed="autoReading || autoPanel"
            :title="autoReading && !autoPanel ? t('reader.expandAutoControls') : t('reader.autoRead')"
            @click="toggleAutoPanel"
          >
            <AppIcon name="readingModes" :size="28" :emphasis="autoReading || autoPanel" aria-hidden="true" />
            <span>{{ autoReading ? t('reader.autoReading') : t('reader.autoRead') }}</span>
          </button>
        </div>

        <span class="toolbar-spacer" />
        <div class="toolbar-group toolbar-end">
          <button
            v-if="!einkRuntime"
            class="icon-btn"
            :class="{ 'icon-active': scribbleEnabled }"
            :title="t('reader.scribble')"
            :aria-label="t('reader.scribble')"
            :aria-pressed="scribbleEnabled"
            @click="scribbleEnabled = !scribbleEnabled"
          >
            <AppIcon name="notes" /><span>{{ t('reader.scribble') }}</span>
          </button>
          <button v-if="!einkRuntime" class="icon-btn no-phone" :title="`${t('reader.print')} (${primaryShortcutLabel} P)`" @click="printDocument">
            <AppIcon name="print" /><span>{{ t('reader.print') }}</span>
          </button>
          <button v-if="!einkRuntime" class="icon-btn no-phone" :title="`${t('reader.slideshow')} (F5)`" @click="enterPresentation">
            <AppIcon name="slideshow" /><span>{{ t('reader.slideshow') }}</span>
          </button>
          <button class="icon-btn" :title="`${t('reader.fullscreen')} (F)`" @click="toggleFullscreen">
            <AppIcon name="fullscreen" /><span>{{ t('reader.fullscreen') }}</span>
          </button>
          <div class="reader-more-wrap">
            <button
              class="icon-btn"
              :class="{ 'icon-active': moreMenu }"
              :title="t('reader.moreActions')"
              :aria-expanded="moreMenu"
              @click="moreMenu = !moreMenu"
            >
              <AppIcon name="more" /><span>{{ t('common.more') }}</span>
            </button>
            <div v-if="moreMenu" class="reader-more-backdrop" @click="moreMenu = false" />
            <div v-if="moreMenu" class="reader-more-menu card" role="menu">
              <button role="menuitem" @click="toggleDrawerTab('thumbnails'); moreMenu = false">{{ t('reader.thumbnails') }}</button>
              <button role="menuitem" @click="toggleDrawerTab('annotations'); moreMenu = false">{{ t('reader.comments') }}</button>
              <button role="menuitem" @click="toggleAutoPanel(); moreMenu = false">{{ autoReading ? t('reader.autoReading') : t('reader.autoRead') }}</button>
              <button role="menuitem" @click="scribbleEnabled = !scribbleEnabled; moreMenu = false">{{ t('reader.scribble') }}</button>
              <button role="menuitem" @click="saveDocumentAs">{{ t('reader.saveAs') }}</button>
              <button role="menuitem" @click="openDocumentFolder">{{ t('reader.openFolder') }}</button>
              <button role="menuitem" @click="openProperties">{{ t('reader.properties') }}</button>
              <button v-if="!einkRuntime" role="menuitem" @click="printDocument(); moreMenu = false">{{ t('reader.print') }}</button>
              <button v-if="!einkRuntime" role="menuitem" @click="enterPresentation(); moreMenu = false">{{ t('reader.slideshow') }}</button>
              <button v-if="!einkRuntime" role="menuitem" @click="toggleShortcutGuide(); moreMenu = false">{{ t('reader.keyboardShortcuts') }}</button>
              <button
                role="menuitemcheckbox"
                class="more-check"
                :aria-checked="settings.reader.portraitScroll"
                :title="t('reader.portraitScrollTitle')"
                @click="settings.reader.portraitScroll = !settings.reader.portraitScroll; moreMenu = false"
              >
                <span>{{ t('reader.portraitScrollMenu') }}</span>
                <svg v-if="settings.reader.portraitScroll" viewBox="0 0 20 20" width="16" height="16" aria-hidden="true"><path d="M4.5 10.5l3.5 3.5 7.5-8" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" /></svg>
              </button>
            </div>
          </div>
          <button
            class="icon-btn shortcut-trigger no-phone"
            :class="{ 'icon-active': shortcutsOpen }"
            :title="`${t('reader.keyboardShortcuts')} (?)`"
            :aria-label="t('reader.keyboardShortcuts')"
            :aria-pressed="shortcutsOpen"
            @click="toggleShortcutGuide"
          ><AppIcon name="info" /><span>{{ t('reader.keyboardShortcuts') }}</span></button>
        </div>
      </div>
    </header>

    <button
      v-if="isFullscreen && !presentationMode && !tocOpen"
      class="fullscreen-toc-toggle"
      :title="t('reader.toc')"
      :aria-label="t('reader.toc')"
      @click="setDrawerTab('toc')"
    >
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 6h14M5 12h14M5 18h9" /></svg>
      <span>{{ t('reader.toc') }}</span>
    </button>

    <button
      v-if="isFullscreen"
      class="fullscreen-exit"
      :title="presentationMode ? t('reader.exitSlideshow') : t('reader.exitFullscreen')"
      :aria-label="presentationMode ? t('reader.exitSlideshow') : t('reader.exitFullscreen')"
      @click="presentationMode ? exitPresentation() : setFullscreen(false)"
    >
      <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M9 4v5H4M15 4v5h5M9 20v-5H4M15 20v-5h5" /></svg>
      <span>{{ presentationMode ? t('reader.exitSlideshow') : t('reader.exitFullscreen') }}</span>
    </button>

    <div v-if="presentationMode" class="presentation-controls" aria-live="polite">
      <button :disabled="atFirstPage" :aria-label="t('reader.prevPage')" @click="prevPage">‹</button>
      <span>{{ currentPage }} / {{ pageCount }}</span>
      <button :disabled="atLastPage" :aria-label="t('reader.nextPage')" @click="nextPage">›</button>
    </div>

    <div v-if="propertiesOpen" class="document-dialog-mask" @click.self="propertiesOpen = false">
      <section class="document-dialog card" role="dialog" aria-modal="true" :aria-label="t('reader.propertiesTitle')">
        <header>
          <div>
            <small>PDF</small>
            <h2>{{ t('reader.propertiesTitle') }}</h2>
          </div>
          <button class="icon-btn" :aria-label="t('common.close')" @click="propertiesOpen = false"><AppIcon name="close" /><span>{{ t('common.close') }}</span></button>
        </header>
        <dl>
          <template v-for="row in propertyRows" :key="row.label">
            <dt>{{ row.label }}</dt>
            <dd>{{ row.value }}</dd>
          </template>
        </dl>
        <footer>
          <button class="btn btn-sm" @click="propertiesOpen = false">{{ t('common.done') }}</button>
        </footer>
      </section>
    </div>

    <div v-if="loading" class="paper-state">{{ t('reader.opening') }}</div>
    <div v-else-if="error" class="paper-state">
      <p>{{ error }}</p>
      <button class="btn" @click="router.push(backTarget)">{{ backLabel }}</button>
    </div>

    <div v-else class="paper-split">
      <!-- 目录 / 缩略图 / 标注复用稳定侧栏，切换内容时正文宽度不反复跳动。 -->
      <aside
        v-show="drawerOpen"
        class="side-drawer"
        :class="{ 'fullscreen-toc-drawer': isFullscreen && tocOpen && !presentationMode }"
      >
        <div class="drawer-head">
          <div class="drawer-tabs" role="tablist">
            <button
              type="button"
              role="tab"
              :class="{ active: tocOpen }"
              :aria-selected="tocOpen"
              @click="setDrawerTab('toc')"
            >{{ t('reader.toc') }}</button>
            <button
              v-if="!isFullscreen"
              type="button"
              role="tab"
              :class="{ active: thumbnailOpen }"
              :aria-selected="thumbnailOpen"
              @click="setDrawerTab('thumbnails')"
            >{{ t('reader.thumbnails') }}</button>
            <button
              v-if="!isFullscreen"
              type="button"
              role="tab"
              :class="{ active: annoOpen }"
              :aria-selected="annoOpen"
              @click="setDrawerTab('annotations')"
            >{{ t('reader.highlightsTab') }}</button>
          </div>
          <button class="icon-btn" :title="t('common.close')" @click="closeDrawer" :aria-label="t('common.close')"><svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M6.3 6.3a1 1 0 0 1 1.4 0L12 10.58l4.3-4.3a1 1 0 1 1 1.4 1.42L13.42 12l4.3 4.3a1 1 0 0 1-1.42 1.4L12 13.42l-4.3 4.3a1 1 0 0 1-1.4-1.42L10.58 12l-4.3-4.3a1 1 0 0 1 0-1.4z"/></svg></button>
        </div>
        <div v-show="tocOpen" class="drawer-body">
          <TocList
            v-if="tocItems.length"
            :items="tocItems"
            :current-href="currentTocHref"
            @navigate="tocNavigate"
          />
          <p v-else class="drawer-empty">{{ t('paper.noOutline') }}</p>
        </div>
        <div
          v-show="thumbnailOpen"
          ref="thumbnailScroller"
          class="drawer-body thumbnail-drawer"
          role="tabpanel"
        >
          <button
            v-for="pageNum in pageCount"
            :key="pageNum"
            type="button"
            class="thumbnail-item"
            :class="{ active: currentPage === pageNum }"
            :data-thumbnail-page="pageNum"
            :aria-current="currentPage === pageNum ? 'page' : undefined"
            :aria-label="t('reader.thumbnailPage', { page: pageNum })"
            @click="thumbnailNavigate(pageNum)"
          >
            <span class="thumbnail-sheet" :style="thumbnailFrameStyle(pageNum)">
              <span class="thumbnail-skeleton" aria-hidden="true" />
              <span class="thumbnail-canvas" />
            </span>
            <span class="thumbnail-number">{{ pageNum }}</span>
          </button>
        </div>
        <div v-show="annoOpen" class="drawer-body">
          <section class="pdf-bookmarks" data-testid="pdf-bookmarks">
            <p class="drawer-count">{{ t('reader.bookmarksTab') }} · {{ pdfBookmarks.length }}</p>
            <div v-for="bookmark in pdfBookmarks" :key="bookmark.id" class="pdf-bookmark-row" :data-bookmark-id="bookmark.id">
              <button type="button" class="btn pdf-bookmark-go" @click="gotoPdfBookmark(bookmark)">{{ bookmark.text || t('reader.pdfBookmarkPage', { page: decodeLoc(bookmark.cfi)?.page ?? '?' }) }}</button>
              <button type="button" class="btn btn-sm" :disabled="bookmarkBusy" :aria-label="t('reader.removeBookmark')" @click="removePdfBookmark(bookmark)">{{ t('common.delete') }}</button>
            </div>
            <p v-if="!pdfBookmarks.length" class="drawer-empty">{{ t('reader.pdfBookmarksEmpty') }}</p>
            <p v-if="bookmarkError" role="alert">{{ bookmarkError }}</p>
          </section>
          <p class="drawer-count">{{ t('reader.highlightsTab') }} · {{ highlights.length }}</p>
          <div v-for="a in highlights" :key="a.id" class="anno-item" @click="gotoAnnotation(a)">
            <span class="anno-dot" :style="annotationSwatchStyle(a.color, settings.readingMode.eink.enabled)" :title="t(annotationLabelKey(a.color, settings.readingMode.eink.enabled))"><span v-if="settings.readingMode.eink.enabled">{{ t(annotationLabelKey(a.color, true)) }}</span></span>
            <div class="anno-main">
              <p class="anno-text">{{ a.text }}</p>
              <p v-if="a.note" class="anno-note">{{ a.note }}</p>
              <span class="anno-page">P{{ decodeLoc(a.cfi)?.page }}</span>
            </div>
            <button class="icon-btn anno-del" :title="t('reader.deleteHighlight')" @click.stop="removeAnnotation(a)" :aria-label="t('reader.deleteHighlight')"><svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M6.3 6.3a1 1 0 0 1 1.4 0L12 10.58l4.3-4.3a1 1 0 1 1 1.4 1.42L13.42 12l4.3 4.3a1 1 0 0 1-1.42 1.4L12 13.42l-4.3 4.3a1 1 0 0 1-1.4-1.42L10.58 12l-4.3-4.3a1 1 0 0 1 0-1.4z"/></svg></button>
          </div>
          <p v-if="!highlights.length" class="drawer-empty">{{ t('reader.highlightEmptyHint') }}</p>
        </div>
      </aside>

      <!-- 左: 原文 PDF 连续滚动 (划词 / 高亮 / 链接跳转) + 底部悬浮工具条 -->
      <div class="pane-left-wrap">
        <button
          v-if="!loading && !error && pageCount && !scribbleEnabled"
          type="button"
          class="pdf-corner-bookmark"
          :class="{ 'is-bookmarked': isPdfBookmarked }"
          :title="isPdfBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
          :aria-label="isPdfBookmarked ? t('reader.removeBookmark') : t('reader.bookmark')"
          :aria-pressed="isPdfBookmarked"
          @pointerdown.stop
          @click.stop="togglePdfBookmark"
        >
          <AppIcon :name="isPdfBookmarked ? 'bookmark' : 'bookmarkBorder'" :size="20" aria-hidden="true" />
        </button>
        <button
          v-if="!loading && !error && pageCount && !pdfBarsVisible && !presentationMode"
          type="button"
          class="pdf-mini-status"
          :title="t('reader.toc')"
          @pointerdown.stop
          @click.stop="pdfBarsVisible = true"
        >
          <span class="pdf-mini-chapter">{{ chapterTitleForPage(currentPage) || meta?.title || '' }}</span>
          <span class="pdf-mini-right">
            <span>{{ currentPage }} / {{ pageCount }} · {{ Math.round((currentPage / Math.max(1, pageCount)) * 100) }}%</span>
            <span v-if="activeAcademicQuadLabel">· {{ activeAcademicQuadLabel }}</span>
            <span v-if="pdfClock">· {{ pdfClock }}</span>
          </span>
          <span class="pdf-folio-progress" aria-hidden="true">
            <span :style="{ transform: `scaleX(${Math.max(0, Math.min(1, currentPage / Math.max(1, pageCount)))})` }" />
          </span>
        </button>
        <div
          v-if="!pdfSearchOpen && pdfSearchResults.length && pdfSearchActive >= 0"
          class="pdf-search-stepper card"
          role="region"
          aria-label="PDF 搜索步进"
        >
          <button type="button" class="btn btn-sm" :title="t('reader.previousResult')" @click="activatePdfSearchHit(pdfSearchActive - 1)">↑</button>
          <span class="pdf-search-status">{{ pdfSearchActive + 1 }} / {{ pdfSearchResults.length }}{{ pdfSearchResults.length >= PDF_SEARCH_LIMIT ? '+' : '' }}</span>
          <button type="button" class="btn btn-sm" :title="t('reader.nextResult')" @click="activatePdfSearchHit(pdfSearchActive + 1)">↓</button>
          <button type="button" class="btn btn-sm" :title="t('reader.closeSearch')" @click="dismissPdfSearchStepper">×</button>
        </div>
        <section v-if="pdfSearchOpen" class="pdf-search card" role="search">
          <svg class="pdf-search-icon" viewBox="0 0 24 24" aria-hidden="true"><path fill="currentColor" d="M10.5 3a7.5 7.5 0 1 0 4.55 13.46l3.75 3.75a1 1 0 0 0 1.4-1.42l-3.74-3.74A7.5 7.5 0 0 0 10.5 3zM5 10.5a5.5 5.5 0 1 1 11 0 5.5 5.5 0 0 1-11 0z"/></svg>
          <input
            ref="pdfSearchInput"
            v-model="pdfSearchQuery"
            class="pdf-search-input"
            type="search"
            :placeholder="t('reader.searchPdfPlaceholder')"
            @input="schedulePdfSearch"
            @keydown="onPdfSearchKeydown"
          />
          <button
            type="button"
            class="pdf-search-option"
            :class="{ active: pdfSearchMatchCase }"
            :title="t('reader.matchCase')"
            :aria-pressed="pdfSearchMatchCase"
            @click="togglePdfSearchOption('case')"
          >Aa</button>
          <button
            type="button"
            class="pdf-search-option pdf-search-whole"
            :class="{ active: pdfSearchWholeWord }"
            :title="t('reader.wholeWord')"
            :aria-pressed="pdfSearchWholeWord"
            @click="togglePdfSearchOption('word')"
          >ab</button>
          <span class="pdf-search-status">{{ pdfSearchStatus }}</span>
          <button
            type="button"
            :title="t('reader.previousResult')"
            :disabled="!pdfSearchResults.length"
            @click="activatePdfSearchHit(pdfSearchActive - 1)"
          >↑</button>
          <button
            type="button"
            :title="t('reader.nextResult')"
            :disabled="!pdfSearchResults.length"
            @click="activatePdfSearchHit(pdfSearchActive + 1)"
          >↓</button>
          <button type="button" :title="t('reader.closeSearch')" @click="closePdfSearch">×</button>
        </section>

        <!-- 流式阅读：复用 PDF 文本层与阅读偏好，按原页保留跳转锚点。 -->
        <div
          v-if="pdfLayout === 'reflow'"
          ref="reflowScroller"
          class="reflow-scroll"
          :style="reflowStyle"
          @scroll.passive="onReflowScroll"
        >
          <div v-if="reflowBuilding" class="reflow-progress">
            {{ t('reader.reflowBuilding', { current: reflowProcessed, total: pageCount }) }}
          </div>
          <article v-if="reflowPages.length" class="reflow-article">
            <section
              v-for="page in reflowPages"
              :key="page.page"
              class="reflow-page"
              :data-reflow-page="page.page"
            >
              <button class="reflow-page-link" @click="openOriginalPage(page.page)">
                {{ t('reader.originalPage', { page: page.page }) }}
              </button>
              <template v-for="p in page.paras" :key="p.id">
                <h2 v-if="isReflowHeading(p)" class="reflow-heading">{{ p.text }}</h2>
                <p v-else>{{ p.text }}</p>
              </template>
            </section>
          </article>
          <div v-else-if="reflowBuilt || reflowError" class="reflow-empty">
            <strong>{{ t('reader.reflowNoText') }}</strong>
            <span>{{ t('reader.reflowNoTextHint') }}</span>
            <small v-if="reflowError">{{ reflowError }}</small>
            <button class="btn btn-sm" @click="switchPdfLayout('original')">{{ t('reader.originalPdf') }}</button>
          </div>
        </div>

        <!-- 藏书默认翻页适高；双页时显示当前 1-2 / 3-4 页组。 -->
        <div
          v-else-if="bookPaged"
          ref="pagedBox"
          class="paged-box"
          @wheel.capture="markPdfEndInput"
          @pointerdown.capture="markPdfEndInput"
          @touchmove.capture="markPdfEndInput"
          :class="{ 'is-fit-width': zoom === 'fit-width', 'is-fit-height': zoom === 'fit-page' }"
          @pointerdown="onScrollerPointerDown"
          @dblclick="onScrollerDblClick"
          @wheel="onPdfWheel"
          @touchstart="onPdfTouchStart"
          @touchmove="onPdfTouchMove"
          @touchend="onPdfTouchEnd"
          @scroll.passive="scheduleCurrentTocPositionUpdate(); considerPdfEndOffer()"
          @contextmenu.prevent
        >
          <div class="spread-host">
            <div v-for="n in pagedPages" :key="n" class="p-crop-clip" :style="cropClipStyleFor(n)">
            <div
              class="p-holder"
              :data-page="n"
              :style="holderStyleFor(n)"
              @click="onHolderClick($event, n)"
            >
              <span class="p-num">{{ n }}</span>
              <div class="p-canvas" />
              <div class="p-search">
                <div
                  v-for="match in pdfSearchRectsByPage.get(n) ?? []"
                  :key="match.key"
                  class="p-search-rect"
                  :class="{ active: match.active }"
                  :style="pdfSearchRectStyle(n, match.rect)"
                />
              </div>
              <div class="p-hl">
                <div v-for="h in pageHls.get(n) ?? []" :key="h.key" class="p-hl-rect" :style="hlStyle(n, h.r, h.a.color)" />
              </div>
              <div v-if="liveRects && liveRects.page === n" class="p-sel">
                <div
                  v-for="(r, i) in liveRects.rects"
                  :key="i"
                  class="p-sel-rect"
                  :style="liveRectStyle(n, r)"
                />
              </div>
              <div class="p-links" />
              <OnyxInkLayer
                v-if="n === currentPage || mountedPageSet.has(n)"
                :book-id="bookId"
                :page-key="`pdf-page-${n}`"
                v-model:enabled="scribbleEnabled"
                :active="n === currentPage"
                :modal-open="pdfModalOrPopoverOpen"
                @semantic-gesture="ev => handlePdfSemanticGesture(ev, n)"
              />
            </div>
            </div>
          </div>
        </div>

        <div
          v-else
          ref="scroller"
          class="pane pane-left"
          @wheel.capture="markPdfEndInput"
          @pointerdown.capture="markPdfEndInput"
          @touchmove.capture="markPdfEndInput"
          :class="{ 'is-fit-width': zoom === 'fit-width', 'is-fit-height': zoom === 'fit-page' }"
          @pointerdown="onScrollerPointerDown"
          @dblclick="onScrollerDblClick"
          @wheel="onPdfWheel"
          @touchstart="onPdfTouchStart"
          @touchmove="onPdfTouchMove"
          @touchend="onPdfTouchEnd"
          @contextmenu.prevent
        >
          <div v-for="group in scrollPageGroups" :key="group.join('-')" class="scroll-spread-host">
            <div
              v-for="n in group"
              :key="n"
              class="p-holder"
              :data-page="n"
              :style="holderStyleFor(n)"
              @click="onHolderClick($event, n)"
            >
              <span class="p-num">{{ n }}</span>
              <div class="p-canvas" />
              <div class="p-search">
                <div
                  v-for="match in pdfSearchRectsByPage.get(n) ?? []"
                  :key="match.key"
                  class="p-search-rect"
                  :class="{ active: match.active }"
                  :style="pdfSearchRectStyle(n, match.rect)"
                />
              </div>
              <div class="p-hl">
                <div v-for="h in pageHls.get(n) ?? []" :key="h.key" class="p-hl-rect" :style="hlStyle(n, h.r, h.a.color)" />
              </div>
              <!-- PDFium 几何选区 -->
              <div v-if="liveRects && liveRects.page === n" class="p-sel">
                <div
                  v-for="(r, i) in liveRects.rects"
                  :key="i"
                  class="p-sel-rect"
                  :style="liveRectStyle(n, r)"
                />
              </div>
              <div class="p-links" />
              <OnyxInkLayer
                v-if="n === currentPage || mountedPageSet.has(n)"
                :book-id="bookId"
                :page-key="`pdf-page-${n}`"
                v-model:enabled="scribbleEnabled"
                :active="n === currentPage"
                :modal-open="pdfModalOrPopoverOpen"
                @semantic-gesture="ev => handlePdfSemanticGesture(ev, n)"
              />
            </div>
          </div>
        </div>

        <!-- 缩放与版式控制台菜单 -->
        <div v-if="zoomMenu && pdfLayout === 'original'" class="zoom-backdrop" @click="zoomMenu = false" />
        <div v-if="zoomMenu && pdfLayout === 'original'" class="zoom-menu card">
          <div class="zoom-layout-section">
            <div class="zoom-layout-row">
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: mode === 'scroll' }"
                @click="switchMode('scroll')"
              >{{ t('reader.scrolled') }}</button>
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: mode === 'paged' }"
                @click="switchMode('paged')"
              >{{ t('reader.paginated') }}</button>
            </div>
            <div v-if="!pdfEffective.portraitLocked" class="zoom-layout-row">
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: spreadMode === 'single' }"
                @click="setSpreadMode('single')"
              >{{ t('reader.singlePage') }}</button>
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: spreadMode === 'facing' }"
                @click="setSpreadMode('facing')"
              >{{ t('reader.facingPages') }}</button>
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: spreadMode === 'book' }"
                @click="setSpreadMode('book')"
              >{{ t('reader.bookView') }}</button>
            </div>
            <div class="zoom-layout-row">
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: autoCropEnabled }"
                @click="toggleAutoCrop"
              >{{ settings.language === 'en' ? 'Auto Crop' : '自动切白边' }}</button>
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: academicTwoColEnabled }"
                @click="toggleAcademicTwoCol"
              >{{ settings.language === 'en' ? '2-Col Paper' : '双栏论文' }}</button>
            </div>
            <div class="zoom-layout-row">
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: pdfContrast === 'normal' }"
                @click="pdfContrast = 'normal'"
              >{{ settings.language === 'en' ? 'Normal' : '原版对比度' }}</button>
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: pdfContrast === 'dark' }"
                @click="pdfContrast = 'dark'"
              >{{ settings.language === 'en' ? 'Darken' : '扫描加黑' }}</button>
              <button
                type="button"
                class="zoom-layout-chip"
                :class="{ active: pdfContrast === 'bleach' }"
                @click="pdfContrast = 'bleach'"
              >{{ settings.language === 'en' ? 'Bleach' : '漂白去灰' }}</button>
            </div>
          </div>
          <button
            v-for="p in ZOOM_PRESETS"
            :key="p"
            class="zoom-item"
            :class="{ active: typeof zoom === 'number' && Math.abs((zoom as number) - p) < 0.001 }"
            @click="pickZoom(p)"
          >{{ zoomPercentLabel(p) }}</button>
          <button class="zoom-item" :class="{ active: zoom === 'fit-page' }" @click="pickZoom('fit-page')">
            {{ t('reader.fitPage') }}
          </button>
          <button class="zoom-item" :class="{ active: zoom === 'fit-width' }" @click="pickZoom('fit-width')">
            {{ t('reader.fitWidth') }}
          </button>
        </div>

        <div v-if="shortcutsOpen" class="zoom-backdrop" @click="shortcutsOpen = false" />
        <section
          v-if="shortcutsOpen"
          ref="shortcutMenu"
          class="shortcut-menu card"
          role="dialog"
          tabindex="0"
          :aria-label="t('reader.keyboardShortcuts')"
          @keydown="onShortcutGuideKeydown"
        >
          <header class="shortcut-head">
            <strong>{{ t('reader.keyboardShortcuts') }}</strong>
            <button class="icon-btn" :aria-label="t('common.close')" @click="shortcutsOpen = false">×</button>
          </header>
          <div v-for="row in shortcutRows" :key="row.id" class="shortcut-row">
            <span class="shortcut-keys">
              <template v-for="(combo, comboIndex) in row.shortcuts" :key="combo.join('-')">
                <span v-if="comboIndex" class="shortcut-or">/</span>
                <span class="shortcut-combo">
                  <template v-for="(key, keyIndex) in combo" :key="key">
                    <span v-if="keyIndex" class="shortcut-plus">+</span>
                    <kbd>{{ key }}</kbd>
                  </template>
                </span>
              </template>
            </span>
            <span>{{ row.label }}</span>
          </div>
        </section>

        <div v-if="typographyOpen && pdfLayout === 'reflow'" class="zoom-backdrop" @click="typographyOpen = false" />
        <div v-if="typographyOpen && pdfLayout === 'reflow'" class="reflow-settings card">
          <label>
            <span>{{ t('reader.fontSize') }}</span>
            <input v-model.number="settings.reader.fontSize" type="range" min="12" max="36" step="1" />
            <strong>{{ settings.reader.fontSize }}</strong>
          </label>
          <label>
            <span>{{ t('reader.lineHeight') }}</span>
            <input v-model.number="settings.reader.lineHeight" type="range" min="1.2" max="2.6" step="0.1" />
            <strong>{{ settings.reader.lineHeight.toFixed(1) }}</strong>
          </label>
          <label>
            <span>{{ t('reader.font') }}</span>
            <select v-model="settings.reader.fontFamily" class="input">
              <option v-for="font in FONT_FAMILIES" :key="font.value" :value="font.value">{{ t(font.labelKey) }}</option>
              <option v-for="font in settings.customFonts" :key="font.file" :value="`custom:${font.name}`">{{ font.name }}</option>
            </select>
          </label>
          <div class="reflow-theme-row">
            <span>{{ t('reader.theme') }}</span>
            <button
              v-for="choice in reflowThemeChoices"
              :key="choice.name"
              :class="{ active: settings.reader.theme === choice.name }"
              :style="{ background: choice.bg, color: choice.fg }"
              :title="choice.name === 'auto' ? t('reader.themeAuto') : choice.name"
              @click="settings.reader.theme = choice.name"
            >Aa</button>
          </div>
        </div>
      </div>

      <aside v-if="meta && !loading && !error && pdfMarginOpen && !pdfAiOpen && widePdfViewport" class="pdf-ai-dock">
        <EditorialMarginColumn
          :book-id="bookId"
          :book-title="meta.title"
          :page-key="`pdf-page-${currentPage}`"
          :page-number="currentPage"
          :annotations="annotations"
          :language="settings.language === 'en' ? 'en' : 'zh'"
          @close="pdfMarginOpen = false"
          @jump="cfi => { const loc = decodeLoc(cfi); if (loc) { pushBack(); gotoPage(loc.page, false, 0) } }"
        />
      </aside>
      <aside v-if="meta && !loading && !error && pdfAiOpen && widePdfViewport" class="pdf-ai-dock">
        <PdfReadingAssistant
          :open="pdfAiOpen"
          docked
          :book-id="bookId"
          :book-category="meta.classification?.category?.value || meta.tags?.[0] || ''"
          :book-title="meta.title"
          :book-author="meta.author"
          :page-number="pdfAiPage"
          :source-text="pdfAiText"
          :source-loading="pdfAiSourceBusy"
          :source-error="pdfAiSourceError"
          :vision-image-url="pdfVisionImageUrl"
          :vision-prompt="pdfVisionPrompt"
          :vision-label="pdfVisionLabel"
          @clear-vision="clearPdfVision"
          @close="closePdfAssistant"
          @save-note="savePdfAiReplyToNote"
          @jump-page="p => { pushBack(); gotoPage(p, false, 0) }"
        />
      </aside>
    </div>

    <footer v-if="!loading && !error && pdfBarsVisible && !presentationMode" class="pdf-bottom-bar">
      <button type="button" class="btn btn-sm" :disabled="atFirstPage" :aria-label="t('reader.prevPage')" @click="prevPage">‹</button>
      <div class="pdf-scrub-wrap">
        <input
          class="pdf-bottom-scrub"
          type="range"
          min="1"
          :max="Math.max(1, pageCount)"
          :value="pdfScrubPreviewPage ?? currentPage"
          :aria-label="t('reader.progress')"
          @input="onPdfScrubInput"
          @change="onPdfScrubCommit"
          @blur="pdfScrubPreviewPage = null"
        />
        <div
          v-if="pdfScrubPreviewPage != null"
          class="pdf-scrub-bubble card"
          aria-hidden="true"
        >
          <strong>P{{ pdfScrubPreviewPage }} / {{ pageCount }}</strong>
          <span v-if="chapterTitleForPage(pdfScrubPreviewPage)">{{ chapterTitleForPage(pdfScrubPreviewPage) }}</span>
        </div>
      </div>
      <span class="pdf-bottom-meta">
        {{ pdfScrubPreviewPage ?? currentPage }} / {{ pageCount }} · {{ Math.round(((pdfScrubPreviewPage ?? currentPage) / Math.max(1, pageCount)) * 100) }}%<template v-if="activeAcademicQuadLabel"> · {{ activeAcademicQuadLabel }}</template>
      </span>
      <button
        v-if="backStack.length || forwardStack.length"
        type="button"
        class="btn btn-sm pdf-history-btn"
        :disabled="!backStack.length"
        :title="t('paper.jumpBack')"
        @click="goBack"
      >↶{{ pdfBackLabel ? ` ${pdfBackLabel}` : '' }}</button>
      <button
        v-if="backStack.length || forwardStack.length"
        type="button"
        class="btn btn-sm pdf-history-btn"
        :disabled="!forwardStack.length"
        title="前进"
        @click="goForward"
      >↷{{ pdfForwardLabel ? ` ${pdfForwardLabel}` : '' }}</button>
      <button type="button" class="btn btn-sm" :disabled="atLastPage" :aria-label="t('reader.nextPage')" @click="nextPage">›</button>
    </footer>

    <!-- 划词浮条: 高亮 / 想法 / 查词典 / 从这里听 / 复制 / AI 解读 -->
    <div
      v-if="selection"
      class="sel-bar"
      :style="selBarStyle"
      role="toolbar"
      :aria-label="t('reader.selectionActions')"
      @mousedown.prevent
    >
      <div class="sel-colors" role="group" :aria-label="t('reader.highlight')">
        <button
          v-for="(hex, name) in HIGHLIGHT_COLORS"
          :key="name"
          type="button"
          class="sel-color"
          :title="`${t('reader.highlight')} · ${t(annotationLabelKey(name as string, settings.readingMode.eink.enabled))}`"
          :aria-label="`${t('reader.highlight')} · ${t(annotationLabelKey(name as string, settings.readingMode.eink.enabled))}`"
          @click="addHighlight(name as string)"
        >
          <span v-if="settings.readingMode.eink.enabled" :style="annotationSwatchStyle(name as string, true)">{{ t(annotationLabelKey(name as string, true)) }}</span>
          <span v-else class="sel-color-dot" :style="{ background: hex }" />
        </button>
      </div>
      <span class="sel-sep" />
      <button type="button" class="sel-act" @click="addHighlight('yellow', true)">
        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="M4.25 3.75h11.5v9H9l-3.25 2.7v-2.7h-1.5z" /><path d="M10 6.25v4M8 8.25h4" /></svg>
        <span>{{ t('reader.writeNote') }}</span>
      </button>
      <button type="button" class="sel-act sel-act-ai" @click="translateSelection">
        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="M10.2 2.75c.45 3.2 1.85 4.6 5.05 5.05-3.2.45-4.6 1.85-5.05 5.05-.45-3.2-1.85-4.6-5.05-5.05 3.2-.45 4.6-1.85 5.05-5.05Z" /><path d="M15.15 12.65c.2 1.45.85 2.1 2.3 2.3-1.45.2-2.1.85-2.3 2.3-.2-1.45-.85-2.1-2.3-2.3 1.45-.2 2.1-.85 2.3-2.3Z" /></svg>
        <span>{{ t('ai.explain') }}</span>
      </button>
      <button v-if="hasNativeDictionary" type="button" class="sel-act" @click="lookupPdfSelectionDictionary">
        <span>{{ settings.language === 'en' ? 'Dictionary' : '查词典' }}</span>
      </button>
      <button type="button" class="sel-act" @click="listenFromPdfSelection">
        <span>{{ t('tts.listenFromSelection') }}</span>
      </button>
      <button type="button" class="sel-act" @click="copySelection">
        <svg viewBox="0 0 20 20" aria-hidden="true"><rect x="6.25" y="6.25" width="9.5" height="9.5" rx="1.75" /><path d="M13.75 6.25v-1.5a1.5 1.5 0 0 0-1.5-1.5h-7.5a1.5 1.5 0 0 0-1.5 1.5v7.5a1.5 1.5 0 0 0 1.5 1.5h1.5" /></svg>
        <span>{{ t('paper.copy') }}</span>
      </button>
      <span class="sel-sep sel-sep-end" />
      <button type="button" class="sel-close" :aria-label="t('common.close')" :title="t('common.close')" @click="selection = null">
        <svg viewBox="0 0 20 20" aria-hidden="true"><path d="m5.75 5.75 8.5 8.5M14.25 5.75l-8.5 8.5" /></svg>
      </button>
    </div>

    <!-- 划词翻译浮卡 (流式) -->
    <div v-if="selTr" class="sel-tr card" :style="{ left: `${selTrPos.x}px`, top: `${selTrPos.y}px` }">
      <div class="sel-tr-head">
        <strong>{{ t('ai.explain') }}</strong>
        <span v-if="selTr.busy" class="pt-busy">{{ t('common.loading') }}</span>
        <span style="flex: 1" />
        <button class="icon-btn" :title="t('paper.copy')" :disabled="!selTr.out" @click="copySelTr">⧉</button>
        <button class="icon-btn" @click="closeSelTr"><svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M6.3 6.3a1 1 0 0 1 1.4 0L12 10.58l4.3-4.3a1 1 0 1 1 1.4 1.42L13.42 12l4.3 4.3a1 1 0 0 1-1.42 1.4L12 13.42l-4.3 4.3a1 1 0 0 1-1.4-1.42L10.58 12l-4.3-4.3a1 1 0 0 1 0-1.4z"/></svg></button>
      </div>
      <p class="sel-tr-src">{{ selTr.src }}</p>
      <div class="sel-tr-out ai-md" v-html="selTr.out ? renderAiMarkdown(selTr.out) : '…'" />
      <p v-if="selTr.incomplete" class="sel-tr-src">{{ t('ai.pdfIncomplete') }}</p>
      <div class="sel-tr-foot">
        <button type="button" class="btn btn-sm" :disabled="!selTr.out" @click="saveSelTrToNote">存入本书笔记</button>
      </div>
    </div>

    <!-- 高亮想法编辑浮层 -->
    <div v-if="activeAnnotation" class="anno-pop card" :style="{ left: `${popPos.x}px`, top: `${popPos.y}px` }">
      <p class="quote">{{ activeAnnotation.text }}</p>
      <div class="anno-pop-colors" role="group" :aria-label="t('reader.highlight')">
        <button
          v-for="(_hex, name) in HIGHLIGHT_COLORS"
          :key="name"
          type="button"
          class="anno-pop-color"
          :class="{ active: activeAnnotation.color === name }"
          :style="annotationSwatchStyle(name as string, settings.readingMode.eink.enabled)"
          :aria-pressed="activeAnnotation.color === name"
          @click="changeActivePdfAnnotationColor(name as string)"
        >{{ t(annotationLabelKey(name as string, settings.readingMode.eink.enabled)) }}</button>
      </div>
      <p v-if="!activeAnnotation.id" class="pt-busy">{{ t('reader.ideaDraftHint') }}</p>
      <textarea
        v-model="noteDraft"
        class="note-input input"
        rows="3"
        :placeholder="t('reader.notePlaceholder')"
      />
      <div class="pop-actions">
        <button class="btn btn-sm btn-danger" @click="removeAnnotation(activeAnnotation)">
          {{ activeAnnotation.id ? t('reader.deleteHighlight') : t('reader.discardIdeaDraft') }}
        </button>
        <span style="flex: 1" />
        <button class="btn btn-sm" @click="activeAnnotation = null">{{ t('common.cancel') }}</button>
        <button class="btn btn-sm btn-primary" @click="saveNote">{{ t('reader.saveNote') }}</button>
      </div>
    </div>

    <!-- 引文/目录跳转后返回原位 -->
    <button v-if="backStack.length" class="back-pill card" @click="goBack">
      ↩ {{ t('paper.jumpBack') }}
    </button>

    <!-- 听书控制条 (藏书 PDF) -->
    <div v-if="ttsPanel" class="tts-panel card">
      <div class="tts-row">
        <button
          class="btn btn-sm btn-primary"
          @click="ttsState === 'playing' ? pauseTTS() : ttsState === 'paused' ? resumeTTS() : startTTS()"
        >
          <template v-if="ttsState === 'playing'"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8 5a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 8 5zm8 0a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 16 5z"/></svg>{{ t('common.pause') }}</template>
          <template v-else><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8.5 5.2a1 1 0 0 1 1.02.03l9 5.95a1 1 0 0 1 0 1.66l-9 5.95A1 1 0 0 1 8 17.95V6.05a1 1 0 0 1 .5-.85z"/></svg>{{ ttsState === 'paused' ? t('common.resume') : t('tts.startReading') }}</template>
        </button>
        <button class="btn btn-sm" :disabled="ttsState === 'stopped'" @click="stopTTS"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><rect x="6.5" y="6.5" width="11" height="11" rx="2" fill="currentColor"/></svg>{{ t('common.stop') }}</button>
        <button class="icon-btn" :title="t('common.close')" @click="ttsPanel = false; stopTTS()" :aria-label="t('common.close')"><svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M6.3 6.3a1 1 0 0 1 1.4 0L12 10.58l4.3-4.3a1 1 0 1 1 1.4 1.42L13.42 12l4.3 4.3a1 1 0 0 1-1.42 1.4L12 13.42l-4.3 4.3a1 1 0 0 1-1.4-1.42L10.58 12l-4.3-4.3a1 1 0 0 1 0-1.4z"/></svg></button>
      </div>
      <div class="tts-row">
        <label>{{ t('tts.rate') }}</label>
        <LevelSlider
          v-model="settings.ttsRate"
          :min="TTS_RATE_MIN"
          :max="TTS_RATE_MAX"
          :step="0.05"
          :stops="TTS_RATE_STOPS.map(v => ({ value: v, label: v === 1 ? t('tts.rateNormal') : rateText(v) }))"
          :label="t('tts.rate')"
        />
        <span class="tts-value">{{ rateText(settings.ttsRate) }}</span>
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
        <select v-model="settings.edgeVoice" class="input">
          <option v-for="v in EDGE_VOICES" :key="v.id" :value="v.id">{{ v.label }}</option>
        </select>
      </div>
      <div v-else-if="localTtsAvailable() && edgeAvailable() && settings.ttsEngine === 'local'" class="tts-row">
        <label>{{ t('tts.voice') }}</label>
        <template v-if="localInstalled">
          <select v-model.number="settings.localVoiceId" class="input">
            <option v-for="v in KOKORO_VOICES" :key="v.sid" :value="v.sid">{{ kokoroVoiceLabel(v, settings.language === 'en' ? 'en' : 'zh') }}{{ v.sid === DEFAULT_KOKORO_SID ? t('tts.voiceDefault') : '' }}</option>
          </select>
          <button class="btn btn-sm" :disabled="ttsState !== 'stopped'" @click="auditionLocal">{{ t('tts.audition') }}</button>
        </template>
        <LocalTtsPack v-else />
      </div>
      <div v-else class="tts-row">
        <label>{{ t('tts.voice') }}</label>
        <p v-if="nativeListening && settings.ttsEngine === 'system'" class="tts-hint">{{ t(nativeListening.committed && nativeListening.index >= nativeListening.count ? 'tts.bookFinished' : nativeListening.committed ? 'tts.nativePrepared' : 'tts.nativePreparing', { count: nativeListening.count }) }}</p>
        <select v-if="isNativeSystemTts()" v-model="settings.ttsVoice" class="input">
          <option value="">{{ t('tts.autoVoice') }}</option>
          <option v-for="v in nativeVoiceOptions" :key="v.name" :value="v.name">{{ v.label }}</option>
        </select>
        <select v-else v-model="settings.ttsVoice" class="input">
          <option value="">{{ t('tts.autoVoice') }}</option>
          <option v-for="v in ttsVoices" :key="v.name" :value="v.name">{{ v.name }} ({{ v.lang }})</option>
        </select>
      </div>
      <p v-if="edgeAvailable() && settings.ttsEngine === 'local'" class="tts-local-hint">{{ t('tts.hintLocal') }}</p>
      <p v-else-if="settings.ttsEngine === 'system'" class="tts-hint">{{ t(isNativeSystemTts() ? systemVoiceHintKey(settings.ttsVoice) : 'tts.hintSystem') }}</p>
      <div class="tts-row">
        <label>{{ t('tts.sleep') }}</label>
        <div class="seg" style="flex: 1">
          <button
            v-for="mins in [0, 15, 30, 45, 60]"
            :key="mins"
            type="button"
            :class="{ active: pdfSleepMinutes === mins }"
            :aria-pressed="pdfSleepMinutes === mins"
            @click="setPdfSleepTimer(mins)"
          >
            {{ mins === 0 ? t('tts.sleepOff') : `${mins}m` }}
          </button>
        </div>
      </div>
    </div>

    <!-- 自动翻页控制条：运行后自动收起到顶部状态按钮，避免遮挡正文。 -->
    <Transition name="auto-float">
      <section
        v-if="autoPanel"
        class="auto-panel card"
        :aria-label="t('reader.autoRead')"
        @pointerenter="cancelAutoPanelCollapse"
        @pointerleave="scheduleAutoPanelCollapse(1800)"
        @focusin="cancelAutoPanelCollapse"
        @focusout="scheduleAutoPanelCollapse(1800)"
      >
        <button class="btn btn-sm auto-toggle" :class="{ 'btn-active': autoReading }" @click="autoReading ? stopAutoRead() : startAutoRead()">
          <template v-if="autoReading"><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8 5a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 8 5zm8 0a1.5 1.5 0 0 1 1.5 1.5v11a1.5 1.5 0 0 1-3 0v-11A1.5 1.5 0 0 1 16 5z"/></svg>{{ t('common.pause') }}</template>
          <template v-else><svg viewBox="0 0 24 24" width="14" height="14" aria-hidden="true"><path fill="currentColor" d="M8.5 5.2a1 1 0 0 1 1.02.03l9 5.95a1 1 0 0 1 0 1.66l-9 5.95A1 1 0 0 1 8 17.95V6.05a1 1 0 0 1 .5-.85z"/></svg>{{ t('common.start') }}</template>
        </button>
        <label>{{ t('reader.speed') }}</label>
        <LevelSlider
          class="auto-speed-slider"
          :model-value="speedPosition(settings.autoReadSeconds)"
          :min="1"
          :max="AUTO_SPEED_STEPS"
          :step="1"
          :stops="AUTO_SPEED_LEVELS.map(l => ({ value: l.position, label: t(l.key) }))"
          :value-text="String(speedPosition(settings.autoReadSeconds))"
          :label="t('reader.speed')"
          @update:model-value="settings.autoReadSeconds = secondsAtPosition($event)"
        />
        <button class="icon-btn auto-collapse" :title="t('reader.collapseControls')" @click="collapseAutoPanel">
          <svg viewBox="0 0 20 20" width="16" height="16" aria-hidden="true"><path fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" d="m5.5 7.5 4.5 4.5 4.5-4.5" /></svg>
        </button>
        <button class="icon-btn" :title="t('common.stop')" @click="autoPanel = false; stopAutoRead()" :aria-label="t('common.stop')"><svg viewBox="0 0 24 24" width="16" height="16" aria-hidden="true"><path fill="currentColor" d="M6.3 6.3a1 1 0 0 1 1.4 0L12 10.58l4.3-4.3a1 1 0 1 1 1.4 1.42L13.42 12l4.3 4.3a1 1 0 0 1-1.42 1.4L12 13.42l-4.3 4.3a1 1 0 0 1-1.4-1.42L10.58 12l-4.3-4.3a1 1 0 0 1 0-1.4z"/></svg></button>
      </section>
    </Transition>
    <PdfCitationPeek
      :peek="pdfCitationPeek.activePeek.value"
      @jump="jumpFromCitationPeek"
      @close="closeCitationPeek"
    />
    <PdfReadingAssistant
      v-if="meta && !loading && !error && !widePdfViewport"
      :open="pdfAiOpen"
      :book-id="bookId"
      :book-category="meta.classification?.category?.value || meta.tags?.[0] || ''"
      :book-title="meta.title"
      :book-author="meta.author"
      :page-number="pdfAiPage"
      :source-text="pdfAiText"
      :source-loading="pdfAiSourceBusy"
      :source-error="pdfAiSourceError"
      :vision-image-url="pdfVisionImageUrl"
      :vision-prompt="pdfVisionPrompt"
      :vision-label="pdfVisionLabel"
      @clear-vision="clearPdfVision"
      @close="closePdfAssistant"
      @save-note="savePdfAiReplyToNote"
      @jump-page="p => { pushBack(); gotoPage(p, false, 0) }"
    />
  </div>
</template>

<style scoped>
.pdf-bookmarks { border-bottom: 1px solid var(--border); padding-bottom: 12px; margin-bottom: 12px; }
.pdf-bookmark-row { display: flex; gap: 8px; margin: 8px 0; align-items: stretch; }
.pdf-bookmark-row button { min-height: 48px; }
.pdf-bookmark-go { flex: 1; text-align: start; white-space: normal; }
.tts-local-hint {
  margin: 0;
  color: var(--text-3);
  font-size: 12px;
  line-height: 1.6;
}
.paper {
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--bg);
}
.paper:fullscreen,
.paper.is-fullscreen {
  width: 100vw;
  height: 100vh;
  height: 100dvh;
}
.paper.is-fullscreen .paper-header,
.paper.is-fullscreen .side-drawer,
.paper.is-fullscreen .splitter,
.paper.is-fullscreen .pane-right {
  display: none;
}
.paper.is-fullscreen .paper-split {
  background: #17191d;
}
.paper.is-fullscreen .pane-left,
.paper.is-fullscreen .paged-box {
  padding: 20px;
  background: #17191d;
}
.fullscreen-exit,
.fullscreen-toc-toggle {
  position: fixed;
  top: max(18px, var(--lr-safe-top));
  z-index: 92;
  min-width: 42px;
  height: 42px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  padding: 0 12px;
  border: 1px solid var(--eink-solid-black, #000000);
  border-radius: var(--radius, 2px);
  background: var(--eink-surface-pure, #ffffff);
  color: var(--eink-text-primary, #000000);
  font-size: 12px;
  font-weight: 700;
}
.fullscreen-exit {
  right: max(18px, var(--lr-safe-right));
}
.fullscreen-toc-toggle {
  left: max(18px, var(--lr-safe-left));
}
.fullscreen-exit:hover,
.fullscreen-exit:focus-visible,
.fullscreen-toc-toggle:hover,
.fullscreen-toc-toggle:focus-visible {
  opacity: 1;
  background: var(--eink-solid-black, #000000);
  color: var(--eink-surface-pure, #ffffff);
}
.fullscreen-exit:active,
.fullscreen-toc-toggle:active {
  transform: scale(0.97);
}
.fullscreen-exit svg,
.fullscreen-toc-toggle svg {
  width: 18px;
  height: 18px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.8;
  stroke-linecap: round;
  stroke-linejoin: round;
}
.paper.is-fullscreen .side-drawer.fullscreen-toc-drawer {
  display: flex;
}
.presentation-controls {
  position: fixed;
  bottom: max(18px, var(--lr-safe-bottom));
  left: 50%;
  z-index: 91;
  display: flex;
  align-items: center;
  gap: 6px;
  min-height: 38px;
  padding: 4px;
  border: 1px solid var(--eink-solid-black, #000000);
  border-radius: var(--radius, 2px);
  background: var(--eink-surface-pure, #ffffff);
  color: var(--eink-text-primary, #000000);
  transform: translateX(-50%);
}
.presentation-controls:hover,
.presentation-controls:focus-within {
  opacity: 1;
}
.presentation-controls button {
  width: 34px;
  height: 30px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: inherit;
  font-size: 24px;
  line-height: 1;
}
.presentation-controls button:hover:not(:disabled) {
  background: rgba(255, 255, 255, 0.12);
}
.presentation-controls button:disabled {
  opacity: 0.28;
}
.presentation-controls span {
  min-width: 68px;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  text-align: center;
}
.document-dialog-mask {
  position: fixed;
  inset: 0;
  z-index: 90;
  display: grid;
  place-items: center;
  padding: 24px;
  background: rgba(0, 0, 0, 0.35);
}
.document-dialog {
  width: min(560px, 100%);
  max-height: min(720px, calc(100dvh - 48px));
  overflow: auto;
  border: 2px solid var(--eink-solid-black, #000000);
  border-radius: var(--radius, 2px);
}
.document-dialog > header {
  position: sticky;
  top: 0;
  z-index: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 20px 20px 14px;
  background: var(--card);
  border-bottom: 1px solid var(--border);
}
.document-dialog h2 {
  margin: 2px 0 0;
  color: var(--text);
  font-size: 18px;
  letter-spacing: -0.02em;
}
.document-dialog small {
  color: var(--brand);
  font: 650 10px/1 ui-monospace, SFMono-Regular, Menlo, monospace;
  letter-spacing: 0.12em;
}
.document-dialog dl {
  display: grid;
  grid-template-columns: minmax(112px, 0.34fr) 1fr;
  margin: 0;
  padding: 8px 20px;
}
.document-dialog dt,
.document-dialog dd {
  min-width: 0;
  margin: 0;
  padding: 10px 0;
  border-bottom: 1px solid color-mix(in srgb, var(--border) 72%, transparent);
  font-size: 13px;
  line-height: 1.55;
}
.document-dialog dt {
  color: var(--text-3);
}
.document-dialog dd {
  color: var(--text);
  overflow-wrap: anywhere;
}
.document-dialog footer {
  display: flex;
  justify-content: flex-end;
  padding: 12px 20px 18px;
}
.paper-header {
  position: relative;
  z-index: 50;
  flex: 0 0 auto;
  padding: var(--lr-safe-top) var(--lr-safe-right) 0 var(--lr-safe-left);
  background: var(--card);
}
.paper-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  min-height: 64px;
  padding: 8px 16px 8px 12px;
  background: var(--card);
}
.paper-document {
  flex: 1 1 320px;
  min-width: 180px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.document-back {
  width: 36px;
  height: 36px;
}
.paper-title {
  flex: 1;
  min-width: 0;
}
.paper-title strong {
  display: block;
  color: var(--text);
  font-size: 14.5px;
  font-weight: 650;
  line-height: 1.35;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.paper-title span {
  display: block;
  margin-top: 2px;
  color: var(--text-3);
  font-size: 11.5px;
  line-height: 1.25;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.paper-context-actions {
  flex: 0 1 auto;
  min-width: 0;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
  overflow-x: auto;
  scrollbar-width: none;
}
.paper-context-actions::-webkit-scrollbar {
  display: none;
}
.paper-context-actions .context-action {
  flex: 0 0 auto;
  height: 34px;
  padding: 0 12px;
  border-color: transparent;
  background: transparent;
  color: var(--text-2);
  box-shadow: none;
}
.paper-context-actions .context-action:hover,
.paper-context-actions .context-action.btn-active,
.paper-context-actions .context-action.btn-primary {
  border-color: color-mix(in srgb, var(--brand) 16%, transparent);
  background: color-mix(in srgb, var(--brand) 8%, var(--card));
  color: var(--brand);
}
.change-document {
  flex: 0 0 auto;
  height: 36px;
  margin-left: 6px;
  padding: 0 16px;
  border-color: var(--border);
  background: var(--card);
  color: var(--text-2);
  font-weight: 550;
}
.pdf-toolbar {
  display: flex;
  align-items: center;
  gap: 6px;
  min-height: 52px;
  padding: 7px 12px;
  min-width: 0;
  overflow-x: auto;
  scrollbar-width: none;
  background: var(--card);
  border-top: 1px solid var(--border);
  border-bottom: 1px solid var(--border);
}
.pdf-toolbar::-webkit-scrollbar {
  display: none;
}
.toolbar-group {
  flex: 0 0 auto;
  display: inline-flex;
  align-items: center;
  gap: 2px;
}
.toolbar-layout {
  gap: 6px;
}
.toolbar-page {
  gap: 4px;
}
.toolbar-zoom {
  min-width: 132px;
  justify-content: center;
}
.toolbar-end {
  position: sticky;
  right: 0;
  padding-left: 6px;
  background: var(--card);
  box-shadow: -10px 0 12px var(--card);
}
.toolbar-spacer {
  flex: 1 1 24px;
  min-width: 12px;
}
.toolbar-sep {
  flex: 0 0 auto;
  width: 1px;
  height: 24px;
  margin: 0 3px;
  background: var(--border);
}

/* 藏书 PDF 阅读控制：统一尺寸与选中语言，避免工具条像一排表单按钮。 */
.reader-segment {
  display: inline-flex;
  align-items: center;
  flex-shrink: 0;
  gap: 2px;
  height: 36px;
  padding: 3px;
  border-radius: 9px;
  background: var(--surface-2);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--text) 4%, transparent);
}
.reader-segment button {
  min-width: 46px;
  height: 30px;
  padding: 0 9px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-2);
  font-size: 13px;
  font-weight: 500;
  line-height: 1;
  white-space: nowrap;
  transition: color 0.18s ease, background-color 0.18s ease, box-shadow 0.18s ease, transform 0.12s ease;
}
.reader-segment button:hover:not(.active) {
  color: var(--text);
  background: color-mix(in srgb, var(--card) 62%, transparent);
}
.reader-segment button.active {
  color: var(--brand);
  background: var(--card);
  box-shadow: 0 1px 3px rgba(22, 100, 255, 0.12), 0 0 0 1px rgba(22, 100, 255, 0.08);
}
.reader-tool {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  flex-direction: column;
  justify-content: center;
  gap: 4px;
  min-width: 48px;
  min-height: 64px;
  padding: 6px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--text);
  font-size: 13px;
  font-weight: 500;
  line-height: 1.25;
  white-space: nowrap;
  box-shadow: none;
  transition: color 0.18s ease, border-color 0.18s ease, background-color 0.18s ease, box-shadow 0.18s ease, transform 0.12s ease;
}
.reader-tool svg {
  width: 16px;
  height: 16px;
  flex-shrink: 0;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.6;
  stroke-linecap: round;
  stroke-linejoin: round;
}
.reader-tool:hover {
  color: var(--text);
  border-color: var(--text);
  background: var(--surface-2);
}
.reader-tool.active {
  color: var(--text);
  border-color: var(--text);
  background: var(--surface-2);
  box-shadow: inset 0 -3px 0 var(--text);
  font-weight: 700;
}
.reader-segment button:active,
.reader-tool:active {
  transform: translateY(1px);
}
.reader-segment button:focus-visible,
.reader-tool:focus-visible {
  outline: 2px solid rgba(22, 100, 255, 0.55);
  outline-offset: 2px;
}
.page-view-segment button {
  min-width: 36px;
  width: 36px;
  padding: 0;
}
.page-view-segment svg {
  width: 17px;
  height: 17px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.45;
  stroke-linecap: round;
  stroke-linejoin: round;
}
.reader-more-wrap {
  position: relative;
}
.reader-more-backdrop {
  position: fixed;
  inset: 0;
  z-index: 72;
}
.reader-more-menu {
  position: absolute;
  top: calc(100% + 7px);
  right: 0;
  z-index: 73;
  width: 196px;
  padding: 6px;
  border-radius: 11px;
  box-shadow: 0 14px 38px rgba(29, 33, 41, 0.16);
}
.reader-more-menu button {
  width: 100%;
  min-height: 36px;
  padding: 0 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-2);
  font-size: 13px;
  text-align: left;
  transition: background-color 140ms ease, color 140ms ease;
}
.reader-more-menu .more-check {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.reader-more-menu .more-check svg {
  flex-shrink: 0;
  color: var(--brand);
}
.reader-more-menu button:hover,
.reader-more-menu button:focus-visible {
  background: var(--bg);
  color: var(--brand);
}
.paper-pagenum {
  font-size: 12.5px;
  color: var(--text-3);
  display: inline-flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
}
.page-input {
  width: 54px;
  height: 34px;
  text-align: center;
  font-size: 13px;
  padding: 0 2px;
  font-variant-numeric: tabular-nums;
}
.icon-btn {
  width: 36px;
  height: 36px;
  border: none;
  background: none;
  border-radius: 8px;
  color: var(--text-2);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.icon-btn:hover {
  background: var(--bg);
  color: var(--brand);
}
.icon-btn:disabled {
  opacity: 0.35;
}
.icon-active {
  background: var(--surface-2);
  color: var(--text);
}
.pdf-toolbar .icon-btn,
.pdf-toolbar .reader-tool {
  position: relative;
  flex-direction: column;
  width: auto;
  min-width: 48px;
  min-height: 64px;
  height: auto;
  gap: 4px;
  padding: 6px 10px;
  color: var(--text);
}
.pdf-toolbar .icon-active { font-weight: 700; }
.pdf-toolbar .icon-active::after {
  content: '';
  position: absolute;
  bottom: 0;
  left: 50%;
  width: 24px;
  height: 3px;
  transform: translateX(-50%);
  background: var(--text);
}
.pdf-toolbar .icon-btn:focus-visible,
.pdf-toolbar .reader-tool:focus-visible {
  outline: 2px solid var(--text);
  outline-offset: -2px;
  box-shadow: none;
}
.btn-active {
  border-color: var(--brand);
  color: var(--brand);
}
.paper-state {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 12px;
  align-items: center;
  justify-content: center;
  color: var(--text-3);
}
.paper-split {
  flex: 1;
  min-height: 0;
  display: flex;
  position: relative;
}
.pane {
  overflow: auto;
  height: 100%;
}
.pane-left-wrap {
  flex: 1.1;
  min-width: 0;
  position: relative;
  display: flex;
}
/* 块级 + margin:auto 布局: 页面居中且放大溢出时可横向滚动 (flex 居中会裁切左侧) */
.pane-left {
  flex: 1;
  min-width: 0;
  padding: 28px 20px;
  background: var(--surface-2);
  touch-action: pan-x pan-y;
}
.reflow-scroll {
  flex: 1;
  min-width: 0;
  height: 100%;
  overflow: auto;
  background: var(--reflow-bg);
  color: var(--reflow-fg);
}
.reflow-progress {
  position: sticky;
  top: 0;
  z-index: 2;
  padding: 7px 16px;
  color: var(--text-3);
  background: var(--reflow-bg);
  border-bottom: 1px solid var(--border);
  font-size: 12px;
  text-align: center;
}
.reflow-article {
  box-sizing: border-box;
  width: min(100%, 820px);
  min-height: 100%;
  margin: 0 auto;
  padding: 52px max(28px, var(--reflow-side-pad)) 112px;
  color: var(--reflow-fg);
  font-family: var(--reflow-font-family);
  font-size: var(--reflow-font-size);
}
.reflow-page {
  scroll-margin-top: 28px;
}
.reflow-page + .reflow-page {
  margin-top: 2.8em;
  padding-top: 1.2em;
  border-top: 1px solid color-mix(in srgb, var(--reflow-fg) 10%, transparent);
}
.reflow-page-link {
  display: block;
  margin: 0 auto 1.35em;
  padding: 3px 10px;
  border: 0;
  border-radius: 999px;
  background: color-mix(in srgb, var(--reflow-fg) 7%, transparent);
  color: color-mix(in srgb, var(--reflow-fg) 58%, transparent);
  font: 500 11px/1.7 system-ui, sans-serif;
}
.reflow-page-link:hover {
  background: color-mix(in srgb, var(--reflow-link) 12%, transparent);
  color: var(--reflow-link);
}
.reflow-page p {
  margin: 0 0 1em;
  color: inherit;
  font-size: 1em;
  line-height: var(--reflow-line-height);
  text-align: var(--reflow-align);
  text-indent: 2em;
  overflow-wrap: anywhere;
  hyphens: auto;
}
.reflow-heading {
  margin: 1.8em 0 0.9em;
  color: inherit;
  font-size: 1.34em;
  line-height: 1.45;
  text-align: start;
  text-wrap: balance;
}
.reflow-page-link + .reflow-heading {
  margin-top: 0;
}
.reflow-empty {
  min-height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 32px;
  color: var(--reflow-fg);
  text-align: center;
}
.reflow-empty span,
.reflow-empty small {
  max-width: 480px;
  color: color-mix(in srgb, var(--reflow-fg) 60%, transparent);
  line-height: 1.7;
}
.paged-box {
  flex: 1;
  min-width: 0;
  height: 100%;
  overflow: auto;
  display: flex;
  padding: 28px 20px;
  background: var(--surface-2);
  touch-action: pan-x pan-y;
}
.pane-left:is(.is-fit-width, .is-fit-height),
.paged-box:is(.is-fit-width, .is-fit-height),
.paper.is-fullscreen .pane-left:is(.is-fit-width, .is-fit-height),
.paper.is-fullscreen .paged-box:is(.is-fit-width, .is-fit-height) {
  padding: 0;
}
/* 连续滚动: 末页不压在手势条下; 全屏隐藏顶栏后首页不压在状态栏下 (只加纵向留白, 不影响适宽计算) */
.pane-left:is(.is-fit-width, .is-fit-height) {
  padding-bottom: var(--lr-safe-bottom);
}
.paper.is-fullscreen .pane-left:is(.is-fit-width, .is-fit-height) {
  padding-top: var(--lr-safe-top);
  padding-bottom: var(--lr-safe-bottom);
}
.pane-left:is(.is-fit-width, .is-fit-height) .p-holder,
.paged-box:is(.is-fit-width, .is-fit-height) .p-holder,
.pane-left:is(.is-fit-width, .is-fit-height) .p-canvas :deep(canvas),
.paged-box:is(.is-fit-width, .is-fit-height) .p-canvas :deep(canvas) {
  border-radius: 0;
}
.pane-left:is(.is-fit-width, .is-fit-height) .p-holder,
.paged-box:is(.is-fit-width, .is-fit-height) .p-holder {
  box-shadow: none;
}
.paged-box.is-panning,
.pane-left.is-panning {
  cursor: grabbing;
  user-select: none;
}
.paged-box.is-panning .p-holder,
.pane-left.is-panning .p-holder {
  cursor: grabbing;
}
.spread-host {
  display: flex;
  align-items: flex-start;
  justify-content: center;
  gap: 16px;
  margin: auto;
}
.scroll-spread-host {
  display: flex;
  align-items: flex-start;
  justify-content: center;
  gap: 16px;
  min-width: min-content;
  margin: 0 auto;
}
.scroll-spread-host .p-holder {
  flex: 0 0 auto;
  margin: 0;
}
.spread-host .p-holder {
  margin: 0;
}

/* ---- 顶部阅读控制：缩放档位 / 快捷键 ---- */
.dock-zoom {
  min-width: 72px;
  height: 36px;
  padding: 0 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  font-size: 12.5px;
  color: var(--text-2);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 3px;
  white-space: nowrap;
}
.dock-zoom:hover {
  background: var(--bg);
  color: var(--brand);
}
.dock-caret {
  margin-top: -2px;
  font-size: 12px;
  color: var(--text-3);
}
.zoom-backdrop {
  position: fixed;
  inset: 0;
  z-index: 70;
}
.zoom-menu {
  position: absolute;
  top: 10px;
  left: 50%;
  transform: translateX(calc(-50% - 40px));
  z-index: 71;
  display: flex;
  flex-direction: column;
  padding: 6px;
  border-radius: 10px;
  min-width: 96px;
}
.shortcut-trigger {
  font-size: 14px;
  font-weight: 700;
}
.shortcut-menu {
  position: absolute;
  top: 10px;
  left: 50%;
  z-index: 71;
  width: min(430px, calc(100% - 32px));
  max-height: calc(100dvh - 20px);
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 10px 14px 12px;
  border-radius: 14px;
  transform: translateX(-50%);
}
.shortcut-head {
  position: sticky;
  top: -10px;
  z-index: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 36px;
  margin-bottom: 4px;
  background: var(--card);
}
.shortcut-row {
  display: grid;
  grid-template-columns: minmax(178px, auto) 1fr;
  align-items: center;
  gap: 16px;
  min-height: 39px;
  border-top: 1px solid var(--border);
  color: var(--text-2);
  font-size: 13px;
}
.shortcut-keys {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}
.shortcut-combo {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.shortcut-or {
  color: var(--text-3);
  font-size: 11px;
}
.shortcut-plus {
  color: var(--text-3);
  font-size: 10px;
}
.shortcut-keys kbd {
  min-width: 26px;
  padding: 3px 7px;
  border: 1px solid var(--border);
  border-bottom-width: 2px;
  border-radius: 6px;
  background: var(--bg);
  color: var(--text-1);
  font: 600 11px/1.35 ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  text-align: center;
  white-space: nowrap;
}
.zoom-item {
  border: none;
  background: none;
  text-align: left;
  font-size: 13px;
  color: var(--text-2);
  padding: 7px 12px;
  border-radius: 6px;
}
.zoom-item:hover {
  background: var(--bg);
}
.zoom-item.active {
  color: var(--brand);
  font-weight: 600;
}
.reflow-settings {
  position: absolute;
  top: 10px;
  left: 50%;
  z-index: 71;
  width: min(340px, calc(100% - 32px));
  padding: 14px 16px;
  border-radius: 12px;
  transform: translateX(-50%);
}
.reflow-settings label {
  display: grid;
  grid-template-columns: 64px 1fr 34px;
  align-items: center;
  gap: 10px;
  min-height: 38px;
  color: var(--text-2);
  font-size: 12px;
}
.reflow-settings label strong {
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.reflow-settings select {
  grid-column: 2 / 4;
  min-width: 0;
}
.reflow-theme-row {
  display: grid;
  grid-template-columns: 64px repeat(4, 34px);
  align-items: center;
  gap: 10px;
  min-height: 42px;
  color: var(--text-2);
  font-size: 12px;
}
.reflow-theme-row button {
  width: 32px;
  height: 30px;
  border: 1px solid var(--border);
  border-radius: 7px;
  font: 600 13px/1 serif;
}
.reflow-theme-row button.active {
  outline: 2px solid var(--brand);
  outline-offset: 1px;
}

/* ---- 连续滚动页 ---- */
.p-holder {
  position: relative;
  margin: 0 auto 16px;
  background: #fff;
  border: 0;
  box-shadow:
    0 0 0 1px rgba(29, 33, 41, 0.055),
    0 8px 28px rgba(29, 33, 41, 0.11);
  border-radius: 4px;
}
.p-holder:last-child {
  margin-bottom: 0;
}
.p-num {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--text-3);
  font-size: 12px;
}
.p-canvas {
  position: absolute;
  inset: 0;
  font-size: 0;
}
.p-canvas :deep(canvas) {
  display: block;
  border-radius: 2px;
}
.paper.pdf-contrast-dark .p-canvas :deep(canvas) {
  filter: url(#pw-pdf-scan-darken) contrast(1.3);
}
.paper.pdf-contrast-bleach .p-canvas :deep(canvas) {
  filter: grayscale(1) contrast(1.85) brightness(1.08);
}
/* PDF 搜索命中层 */
.p-search {
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.p-search-rect {
  position: absolute;
  border-radius: 1px;
  background: rgba(255, 214, 0, 0.38);
  box-shadow: inset 0 0 0 1px rgba(190, 145, 0, 0.26);
  mix-blend-mode: multiply;
}
.p-search-rect.active {
  background: rgba(255, 137, 31, 0.62);
  box-shadow: inset 0 0 0 1px rgba(185, 72, 0, 0.58);
}
.paper.lr-eink .p-search-rect {
  background: transparent;
  border: 2px dashed #000000;
  box-shadow: none;
  mix-blend-mode: normal;
}
.paper.lr-eink .p-search-rect.active {
  background: transparent;
  border: 2px solid #000000;
  box-shadow: none;
  mix-blend-mode: normal;
}
.paper.lr-eink[data-reader-theme='dark'] .p-search-rect,
.paper.lr-eink[data-reader-theme='dark'] .p-search-rect.active {
  border-color: #ffffff;
}
/* 高亮层: 荧光笔效果, 不拦截事件 (点击命中由 holder 统一处理) */
.p-hl {
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.p-hl-rect {
  position: absolute;
  opacity: 0.42;
  mix-blend-mode: multiply;
  border-radius: 1px;
}
/* PDFium 几何选区层 */
.p-sel {
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.p-sel-rect {
  position: absolute;
  background: rgba(64, 128, 255, 0.3);
  border-radius: 1px;
  mix-blend-mode: multiply;
}
.paper.lr-eink .p-sel-rect {
  background: rgba(0, 0, 0, 0.14);
  mix-blend-mode: normal;
}
/* 深色模式下禁止 multiply 导致像素相乘变全黑 */
.paper[data-reader-theme='dark'] .p-sel-rect {
  background: rgba(106, 155, 255, 0.4);
  mix-blend-mode: normal;
}
.paper[data-reader-theme='dark'] .p-hl-rect {
  mix-blend-mode: screen;
}
.paper[data-reader-theme='dark'] .p-search-rect {
  mix-blend-mode: screen;
}
.p-holder {
  cursor: text;
}

/* 链接层: 引文/外链热区 */
.p-links {
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.p-links :deep(.p-link) {
  position: absolute;
  pointer-events: auto;
  cursor: pointer;
  border-radius: 2px;
}
.p-links :deep(.p-link:hover) {
  background: rgba(64, 128, 255, 0.16);
  outline: 1px solid rgba(64, 128, 255, 0.45);
}

/* ---- PDF 页内搜索 ---- */
.pdf-search {
  position: absolute;
  top: 10px;
  right: 12px;
  z-index: 46;
  display: flex;
  align-items: center;
  gap: 4px;
  width: min(500px, calc(100% - 24px));
  min-height: 42px;
  padding: 5px 6px 5px 10px;
  border: 1px solid color-mix(in srgb, var(--border) 78%, transparent);
  border-radius: 11px;
  box-shadow: 0 10px 28px rgba(29, 33, 41, 0.16);
}
.pdf-search-icon {
  width: 16px;
  height: 16px;
  flex: 0 0 auto;
  color: var(--text-3);
}
.pdf-search-input {
  flex: 1;
  min-width: 0;
  height: 30px;
  padding: 0 4px;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--text);
  font: 13px/1.4 system-ui, sans-serif;
}
.pdf-search-input::-webkit-search-cancel-button {
  display: none;
}
.pdf-search-status {
  min-width: 48px;
  color: var(--text-3);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
  text-align: right;
  white-space: nowrap;
}
.pdf-search button {
  width: 29px;
  height: 29px;
  flex: 0 0 auto;
  padding: 0;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text-2);
  font-size: 16px;
  line-height: 1;
}
.pdf-search button:hover:not(:disabled) {
  background: var(--bg);
  color: var(--brand);
}
.pdf-search button:disabled {
  opacity: 0.3;
}
.pdf-search .pdf-search-option {
  width: 31px;
  color: var(--text-3);
  font-size: 11px;
  font-weight: 650;
}
.pdf-search .pdf-search-whole {
  text-decoration: underline;
}
.pdf-search .pdf-search-option.active {
  background: color-mix(in srgb, var(--brand) 12%, transparent);
  color: var(--brand);
}

/* ---- 稳定侧栏 (目录 / 缩略图 / 标注) ---- */
.side-drawer {
  position: relative;
  z-index: 20;
  flex: 0 0 292px;
  width: 292px;
  min-width: 0;
  height: 100%;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--card);
  border-right: 1px solid var(--border);
}
.drawer-head {
  flex: 0 0 49px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 8px 0 14px;
  border-bottom: 1px solid var(--border);
  font-size: 13px;
}
.drawer-tabs {
  align-self: stretch;
  display: flex;
  align-items: stretch;
  gap: 14px;
}
.drawer-tabs button {
  position: relative;
  min-width: 44px;
  padding: 0 2px;
  border: 0;
  background: transparent;
  color: var(--text-3);
  font-size: 13px;
}
.drawer-tabs button::after {
  content: '';
  position: absolute;
  right: 0;
  bottom: 0;
  left: 0;
  height: 2px;
  border-radius: 2px 2px 0 0;
  background: transparent;
}
.drawer-tabs button:hover,
.drawer-tabs button.active {
  color: var(--brand);
}
.drawer-tabs button.active::after {
  background: var(--brand);
}
.drawer-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 8px 8px 14px;
}
.drawer-count {
  margin: 2px 7px 8px;
  color: var(--text-3);
  font-size: 11.5px;
}
.drawer-empty {
  font-size: 12.5px;
  color: var(--text-3);
  text-align: center;
  padding: 24px 10px;
  line-height: 1.7;
}
.thumbnail-drawer {
  padding: 14px 12px 28px;
  scroll-behavior: auto;
  overscroll-behavior: contain;
}
.thumbnail-item {
  width: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  padding: 10px 8px 9px;
  border: 1px solid transparent;
  border-radius: 10px;
  background: transparent;
  color: var(--text-3);
  cursor: pointer;
  transition: background 140ms ease, border-color 140ms ease, color 140ms ease;
}
.thumbnail-item + .thumbnail-item {
  margin-top: 4px;
}
.thumbnail-item:hover {
  background: color-mix(in srgb, var(--brand) 6%, var(--bg));
  color: var(--text-2);
}
.thumbnail-item.active {
  border-color: color-mix(in srgb, var(--brand) 24%, transparent);
  background: color-mix(in srgb, var(--brand) 10%, var(--card));
  color: var(--brand);
}
.thumbnail-item:focus-visible {
  outline: 2px solid color-mix(in srgb, var(--brand) 62%, white);
  outline-offset: -2px;
}
.thumbnail-sheet {
  position: relative;
  display: block;
  max-width: 100%;
  overflow: hidden;
  border: 1px solid color-mix(in srgb, var(--border) 84%, #9aa6b5);
  border-radius: 2px;
  background: #fff;
  box-shadow: none;
  transition: none;
}
.thumbnail-item.active .thumbnail-sheet {
  border: 2px solid var(--border-strong);
  box-shadow: none;
}
.thumbnail-skeleton,
.thumbnail-canvas {
  position: absolute;
  inset: 0;
  display: block;
}
.thumbnail-skeleton {
  background: var(--skeleton);
  animation: none;
}
.thumbnail-ready .thumbnail-skeleton {
  display: none;
}
.thumbnail-canvas canvas {
  display: block;
  width: 100%;
  height: 100%;
}
.thumbnail-failed .thumbnail-skeleton {
  animation: none;
  background: repeating-linear-gradient(135deg, var(--skeleton), var(--skeleton) 8px, var(--surface-3) 8px, var(--surface-3) 16px);
}
.thumbnail-number {
  min-width: 28px;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
  line-height: 1.5;
  text-align: center;
}
.thumbnail-item.active .thumbnail-number {
  background: color-mix(in srgb, var(--brand) 12%, transparent);
  font-weight: 600;
}
@keyframes thumbnail-shimmer {
  from { background-position: 130% 0, 0 0; }
  to { background-position: -130% 0, 0 0; }
}
.anno-item {
  display: flex;
  gap: 8px;
  padding: 8px;
  border-radius: 8px;
  cursor: pointer;
}
.anno-item:hover {
  background: var(--bg);
}
.anno-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  margin-top: 4px;
  flex-shrink: 0;
}
.anno-main {
  min-width: 0;
  flex: 1;
}
.anno-text {
  font-size: 12.5px;
  color: var(--text-2);
  line-height: 1.55;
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
  padding: 5px 8px;
  margin-top: 5px;
  line-height: 1.55;
}
.anno-page {
  font-size: 11px;
  color: var(--text-3);
}
.anno-del {
  min-width: 48px;
  min-height: 48px;
  flex-shrink: 0;
  opacity: 1;
  align-self: flex-start;
}
.eink-quick-strip {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  overflow-x: auto;
  scrollbar-width: none;
  gap: 2px;
  padding: 2px 8px;
  border-top: 1px solid var(--border, #bbbbbb);
  background: var(--card, #ffffff);
}
.eink-quick-strip::-webkit-scrollbar {
  display: none;
}
.eink-quick-btn {
  flex: 0 0 auto;
  min-height: 40px;
  padding: 4px 10px;
  border: none;
  background: transparent;
  color: var(--text, #111111);
  font-size: 13px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
}
.eink-quick-btn.active {
  background: var(--text, #000000);
  color: var(--bg, #ffffff);
  font-weight: 700;
}
.eink-quick-sep {
  flex: 0 0 auto;
  width: 1px;
  height: 18px;
  margin: 0 4px;
  background: var(--border, #bbbbbb);
}
.eink-light-popover {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  border-top: 1px solid var(--border, #bbbbbb);
  box-shadow: none;
}
.eink-light-presets {
  display: inline-flex;
  border: 1px solid var(--text, #000000);
}
.eink-light-presets button {
  min-height: 36px;
  padding: 0 10px;
  border: none;
  border-right: 1px solid var(--border, #bbbbbb);
  background: transparent;
  color: var(--text, #000000);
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
.pdf-ai-dock {
  flex: 0 0 min(400px, 38%);
  min-width: 280px;
  min-height: 0;
  height: 100%;
  display: flex;
}
.pdf-bottom-bar {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px max(12px, var(--lr-safe-right)) calc(6px + var(--lr-safe-bottom)) max(12px, var(--lr-safe-left));
  border-top: 1px solid var(--border);
  background: var(--card);
}
.pdf-bottom-scrub {
  flex: 1;
  min-width: 0;
  accent-color: var(--text);
}
.pdf-bottom-meta {
  flex-shrink: 0;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
  color: var(--text-2);
  white-space: nowrap;
}
.paper.is-fullscreen .pdf-bottom-bar {
  display: none;
}

/* ---- 划词浮条 ---- */
.sel-bar {
  position: fixed;
  z-index: 70;
  display: flex;
  align-items: center;
  gap: 3px;
  max-width: calc(100vw - 24px);
  min-height: 46px;
  padding: 6px;
  overflow-x: auto;
  border: 2px solid var(--eink-solid-black, #000000);
  border-radius: var(--radius, 2px);
  background: var(--eink-surface-pure, #ffffff);
  transform: translateX(-50%);
  scrollbar-width: none;
}
.sel-bar::-webkit-scrollbar {
  display: none;
}
@keyframes sel-bar-in {
  from {
    opacity: 0;
    transform: translate(-50%, 5px) scale(0.985);
  }
  to {
    opacity: 1;
    transform: translate(-50%, 0) scale(1);
  }
}
.sel-colors {
  display: flex;
  align-items: center;
  gap: 1px;
  flex-shrink: 0;
}
.sel-color {
  width: 31px;
  height: 32px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  padding: 0;
  border: none;
  border-radius: 9px;
  background: transparent;
  transition: background 150ms ease, transform 150ms ease;
}
.sel-color:hover {
  background: color-mix(in srgb, var(--text) 6%, transparent);
  transform: translateY(-1px);
}
.sel-color:active {
  transform: translateY(0) scale(0.95);
}
.sel-color-dot {
  width: 18px;
  height: 18px;
  border: 2px solid rgba(255, 255, 255, 0.96);
  border-radius: 50%;
  box-shadow: 0 0 0 1px color-mix(in srgb, var(--text-3) 34%, transparent);
  transition: transform 150ms ease, box-shadow 150ms ease;
}
.sel-color:hover .sel-color-dot {
  transform: scale(1.08);
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--text-3) 28%, transparent);
}
.sel-sep {
  width: 1px;
  height: 20px;
  margin: 0 3px;
  flex-shrink: 0;
  background: color-mix(in srgb, var(--border) 82%, transparent);
}
.sel-act {
  height: 32px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  flex-shrink: 0;
  padding: 0 9px;
  border: none;
  border-radius: 9px;
  background: transparent;
  color: var(--text-2);
  font-size: 13px;
  font-weight: 500;
  line-height: 1;
  white-space: nowrap;
  transition: background 150ms ease, color 150ms ease, transform 150ms ease;
}
.sel-act svg,
.sel-close svg {
  width: 16px;
  height: 16px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.65;
  stroke-linecap: round;
  stroke-linejoin: round;
}
.sel-act:hover {
  background: color-mix(in srgb, var(--text) 6%, transparent);
  color: var(--text);
}
.sel-act:active,
.sel-close:active {
  transform: scale(0.96);
}
.sel-act-ai {
  background: color-mix(in srgb, var(--brand) 8%, transparent);
  color: var(--brand);
}
.sel-act-ai:hover {
  background: color-mix(in srgb, var(--brand) 14%, transparent);
  color: var(--brand-hover);
}
.sel-close {
  width: 32px;
  height: 32px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  padding: 0;
  border: none;
  border-radius: 9px;
  background: transparent;
  color: var(--text-3);
  transition: background 150ms ease, color 150ms ease, transform 150ms ease;
}
.sel-close:hover {
  background: color-mix(in srgb, var(--text) 6%, transparent);
  color: var(--text);
}
.sel-color:focus-visible,
.sel-act:focus-visible,
.sel-close:focus-visible {
  outline: 2px solid color-mix(in srgb, var(--brand) 72%, white);
  outline-offset: 1px;
}
@media (prefers-reduced-motion: reduce) {
  .sel-bar {
    animation: none;
  }
}

/* ---- 划词翻译浮卡 ---- */
.sel-tr {
  position: fixed;
  z-index: 71;
  width: min(400px, calc(100vw - 32px));
  border-radius: 10px;
  padding: 10px 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-height: 46vh;
}
.sel-tr-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}
.sel-tr-src {
  font-size: 12px;
  color: var(--text-3);
  line-height: 1.5;
  max-height: 60px;
  overflow: auto;
  background: var(--bg);
  border-radius: 6px;
  padding: 6px 8px;
  flex-shrink: 0;
}
.sel-tr-out {
  font-size: 13.5px;
  line-height: 1.8;
  color: var(--text);
  overflow: auto;
  white-space: pre-wrap;
}

/* ---- 想法编辑浮层 ---- */
.anno-pop {
  position: fixed;
  z-index: 72;
  width: min(360px, calc(100vw - 32px));
  border-radius: 10px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.anno-pop .quote {
  font-size: 12px;
  color: var(--text-3);
  line-height: 1.5;
  max-height: 54px;
  overflow: auto;
  border-left: 3px solid var(--border);
  padding-left: 8px;
}
.note-input {
  width: 100%;
  resize: vertical;
  font-size: 13px;
  line-height: 1.6;
  padding: 8px;
  height: auto;
}
.pop-actions {
  display: flex;
  gap: 8px;
  align-items: center;
}

/* ---- 听书 / 自动翻页控制条 (悬浮于底部工具条上方) ---- */
.tts-panel {
  position: fixed;
  bottom: 72px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 45;
  width: min(400px, calc(100% - 40px));
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  border-radius: 12px;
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
  width: 36px;
  text-align: right;
}
.tts-voice-auto {
  flex: 1;
  font-size: 12px;
  color: var(--text-3);
}
.seg {
  display: flex;
  border: 1px solid var(--border);
  border-radius: 6px;
  overflow: hidden;
}
.seg button {
  flex: 1;
  height: 28px;
  border: none;
  background: var(--card);
  color: var(--text-2);
  font-size: 12.5px;
}
.seg button.active {
  background: var(--brand-light, #e8f0ff);
  color: var(--brand);
  font-weight: 500;
}
.auto-panel {
  position: fixed;
  bottom: 72px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 45;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-radius: var(--radius, 2px);
  border: 1px solid var(--eink-solid-black, #000000);
  background: var(--eink-surface-pure, #ffffff);
}
.auto-panel label {
  font-size: 13px;
  color: var(--text-2);
}
.auto-panel input[type='range'] {
  width: 160px;
  accent-color: var(--brand);
}
.auto-speed-slider {
  flex: 0 1 260px;
  min-width: 200px;
  padding-top: 6px;
}
.auto-collapse {
  background: var(--bg);
}
.auto-collapse:hover {
  background: var(--brand-light, #e8f0ff);
}
.auto-float-enter-active,
.auto-float-leave-active {
  transition: opacity 0.18s ease, transform 0.18s ease;
}
.auto-float-enter-from,
.auto-float-leave-to {
  opacity: 0;
  transform: translate(-50%, 8px);
}

/* ---- 返回原位 ---- */
.back-pill {
  position: fixed;
  left: 20px;
  bottom: 66px;
  min-height: 48px;
  z-index: 40;
  border: 1.5px solid var(--border-strong);
  border-radius: 999px;
  padding: 7px 14px;
  font-size: 13px;
  color: var(--text);
}
.back-pill:hover {
  color: var(--brand);
  border-color: var(--brand);
}

/* ---- 分栏拖拽把手 ---- */
.splitter {
  width: 6px;
  margin: 0 -3px 0 0;
  cursor: col-resize;
  flex-shrink: 0;
  position: relative;
  z-index: 12;
  touch-action: none;
}
.splitter:hover,
.splitter:active {
  background: var(--brand-light, #e8f0ff);
}

.pane-right {
  min-width: 0;
  height: 100%;
  border-left: 1px solid var(--border);
  background: var(--card);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.rt-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 12px 16px;
}
.chat-head {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  color: var(--text-2);
  padding: 10px 16px 6px;
}
.ai-top {
  padding: 0 0 4px;
}

.pt-setup {
  font-size: 13px;
  color: var(--text-2);
  line-height: 1.8;
  display: flex;
  flex-direction: column;
  gap: 10px;
  align-items: flex-start;
  padding-top: 20px;
}
.pt-head {
  display: flex;
  align-items: center;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-2);
  margin-bottom: 10px;
  gap: 10px;
}
.pt-head > span:first-child {
  flex: 1;
}
.pm-switch {
  display: inline-flex;
  border: 1px solid var(--border);
  border-radius: 6px;
  overflow: hidden;
}
.pm-switch button {
  border: none;
  background: none;
  font-size: 12px;
  font-weight: 400;
  padding: 3px 10px;
  color: var(--text-3);
}
.pm-switch button.active {
  background: var(--brand);
  color: #fff;
}
.pt-busy {
  font-size: 12px;
  font-weight: 400;
  color: var(--brand);
}
.pt-act {
  border: none;
  background: none;
  color: var(--brand);
  font-size: 12px;
  font-weight: 400;
  padding: 2px 4px;
}
.pt-act:disabled {
  opacity: 0.4;
}
.pt-errdetail {
  display: block;
  margin-top: 6px;
  font-size: 11px;
  color: var(--danger, #d54941);
  word-break: break-all;
}
.pt-empty {
  font-size: 13px;
  color: var(--text-3);
  padding: 16px 0;
  text-align: center;
}
.pt-start {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 12.5px;
  color: var(--text-3);
  background: var(--bg);
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 12px;
}
/* 版式对照: 连续滚动 */
.rt-translate {
  padding: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.rt-translate .pt-head {
  padding: 10px 16px 8px;
  margin: 0;
  flex-shrink: 0;
}
.rt-translate .pt-empty {
  flex-shrink: 0;
}
.pt-page {
  font-size: 12px;
  font-weight: 400;
  color: var(--text-3);
  white-space: nowrap;
}
.mp-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  background: var(--surface-2);
  padding: 12px;
  border-top: 1px solid var(--border);
}
.mp-holder {
  position: relative;
  margin: 0 auto 12px;
  background: #fff;
  border: 1px solid rgba(29, 33, 41, 0.08);
  box-shadow: 0 2px 10px rgba(29, 33, 41, 0.06);
  border-radius: 3px;
}
.mp-holder:last-child {
  margin-bottom: 0;
}
.mp-canvas {
  position: absolute;
  inset: 0;
  font-size: 0;
}
.cards-scroll {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 0 16px 12px;
}
.pm-block {
  position: absolute;
  background: #fff;
  color: #16181c;
  overflow: hidden;
  line-height: 1.34;
  cursor: pointer;
  user-select: text;
  -webkit-user-select: text;
  text-align: justify;
  word-break: break-word;
}
.pm-block:hover {
  outline: 1px dashed rgba(64, 128, 255, 0.55);
}
.pm-block.pm-original {
  background: #eef4ff;
  color: #333;
}
.pt-card {
  border-bottom: 1px solid var(--border);
  padding: 10px 2px;
}
.pt-zh {
  font-size: 14px;
  line-height: 1.9;
  color: var(--text);
  white-space: pre-wrap;
}
.pt-pending {
  color: var(--text-3);
  font-size: 12px;
}
.pt-toggle {
  border: none;
  background: none;
  color: var(--brand);
  font-size: 12px;
  padding: 4px 0 0;
}
.pt-en {
  margin-top: 6px;
  font-size: 12.5px;
  line-height: 1.7;
  color: var(--text-3);
  background: var(--bg);
  border-radius: 6px;
  padding: 8px 10px;
}
.zoom-layout-section {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 6px;
  margin-bottom: 6px;
  border-bottom: 1px solid var(--border);
}
.zoom-layout-row {
  display: flex;
  gap: 4px;
}
.zoom-layout-chip {
  flex: 1;
  min-height: 40px;
  padding: 6px 8px;
  font-size: 13px;
  font-weight: 600;
  border: 1px solid var(--border);
  background: var(--bg-elev);
  color: var(--text);
  border-radius: 2px;
}
.zoom-layout-chip.active {
  background: var(--text);
  color: var(--bg-elev);
  border-color: var(--text);
}
@media (max-width: 1180px) {
  .paper-bar {
    gap: 10px;
  }
  .paper-context-actions .context-action {
    padding: 0 9px;
  }
  .reader-segment button {
    min-width: 42px;
    padding-inline: 7px;
  }
  .reader-tool {
    padding-inline: 8px;
  }
  /* 10.3" 墨水屏竖屏约 992 CSS px: 收纳已在版式控制台(zoomMenu)与更多菜单(moreMenu)中提供的重复低频组，减少顶栏换行与认知过载。 */
  .pdf-toolbar {
    flex-wrap: wrap;
    overflow-x: visible;
    row-gap: 4px;
  }
  .pdf-toolbar .toolbar-sep,
  .pdf-toolbar .toolbar-secondary,
  .pdf-toolbar .toolbar-layout .fit-segment,
  .pdf-toolbar .toolbar-layout .page-view-segment,
  .pdf-toolbar .toolbar-end .no-phone {
    display: none;
  }
}

@media (max-width: 860px) {
  .paper-bar {
    min-height: 58px;
    padding-right: 10px;
  }
  .paper-document {
    flex-basis: 210px;
  }
  .paper-context-actions {
    max-width: 58%;
  }
  .paper-context-actions .context-action {
    height: 32px;
    padding-inline: 8px;
  }
  .change-document {
    height: 34px;
    margin-left: 2px;
    padding-inline: 12px;
  }
  .pdf-toolbar {
    min-height: 50px;
    padding: 6px 8px;
  }
  .paper-split {
    flex-direction: row;
  }
  .pane-right {
    position: absolute;
    top: 0;
    right: 0;
    bottom: 0;
    z-index: 35;
    width: min(440px, 84vw) !important;
    height: auto;
    border-left: 1px solid var(--border);
    border-top: 0;
    box-shadow: -10px 0 28px rgba(29, 33, 41, 0.12);
  }
  .side-drawer {
    position: absolute;
    inset: 0 auto 0 0;
    z-index: 36;
    flex-basis: auto;
    width: min(292px, calc(100vw - 48px));
    height: auto;
    box-shadow: 10px 0 28px rgba(29, 33, 41, 0.12);
  }
  .shortcut-row {
    grid-template-columns: 1fr;
    gap: 4px;
    padding: 8px 0;
  }
}

@media (max-width: 620px) {
  /* 手机: 打印 / 幻灯片 / 快捷键 / 双页视图用不上, 换文档与返回重复 */
  .no-phone,
  .change-document,
  .toolbar-sep {
    display: none;
  }
  .paper-bar {
    min-height: 52px;
    gap: 6px;
    padding: 4px 8px 4px 4px;
  }
  .document-back {
    width: 40px;
    height: 40px;
  }
  .paper-title strong {
    font-size: 15px;
  }
  .pdf-toolbar {
    gap: 4px;
    min-height: 48px;
    padding: 4px 6px;
    flex-wrap: wrap;
    overflow-x: visible;
  }
  .pdf-toolbar .toolbar-primary {
    width: 100%;
    display: flex;
    flex-wrap: wrap;
    gap: 2px;
    justify-content: space-between;
  }
  .pdf-toolbar .toolbar-primary .pdf-action-btn {
    flex: 1 1 calc(25% - 4px);
    min-width: 48px;
    min-height: 48px;
    max-width: calc(25% - 2px);
    padding: 4px 2px;
    box-sizing: border-box;
    display: inline-flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 2px;
  }
  .pdf-toolbar .toolbar-primary .pdf-action-btn span {
    font-size: 11px;
    line-height: 1.1;
    white-space: normal;
    text-align: center;
  }
  .pdf-toolbar .icon-btn {
    min-width: 48px;
    min-height: 48px;
    width: auto;
    height: auto;
  }
  .toolbar-zoom {
    min-width: 0;
  }
  .fullscreen-exit,
  .fullscreen-toc-toggle {
    width: 42px;
    min-width: 42px;
    padding: 0;
  }
  .fullscreen-exit span,
  .fullscreen-toc-toggle span {
    display: none;
  }
  .document-dialog dl {
    grid-template-columns: 96px 1fr;
    padding-inline: 16px;
  }
  .paper-title span {
    display: none;
  }
  .paper-context-actions {
    max-width: 64%;
  }
  .context-action {
    font-size: 12px;
  }
  .toolbar-end {
    position: static;
    padding-left: 0;
    box-shadow: none;
  }
}
/* Keep labeled actions usable even when compact PDF controls overflow horizontally. */
.pdf-corner-bookmark {
  position: absolute;
  top: 8px;
  right: 12px;
  z-index: 14;
  min-width: 48px;
  min-height: 48px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-3);
  opacity: 0.16;
  cursor: pointer;
}
.pdf-corner-bookmark.is-bookmarked {
  opacity: 1;
  color: var(--bg);
  background: var(--text);
  border-color: var(--text);
}
.pdf-mini-status {
  position: fixed;
  left: 0;
  right: 0;
  bottom: 0;
  z-index: 26;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 30px;
  padding: 4px max(14px, var(--lr-safe-right)) calc(5px + var(--lr-safe-bottom, 0px)) max(14px, var(--lr-safe-left));
  border: none;
  border-top: 1px solid var(--border);
  background: var(--card);
  color: var(--text-2);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}
.pdf-mini-chapter {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  text-align: left;
}
.pdf-mini-right {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.pdf-folio-progress {
  position: absolute;
  left: 0;
  right: 0;
  bottom: var(--lr-safe-bottom, 0px);
  height: 2px;
  pointer-events: none;
}
.pdf-folio-progress > span {
  display: block;
  width: 100%;
  height: 100%;
  transform-origin: left center;
  background: var(--text);
  opacity: 0.72;
}
.pdf-search-stepper {
  position: absolute;
  top: 10px;
  right: 64px;
  z-index: 32;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 8px;
  border: 1.5px solid var(--text);
  background: var(--card);
}
.pdf-scrub-wrap {
  flex: 1;
  min-width: 0;
  position: relative;
  display: flex;
  align-items: center;
}
.pdf-scrub-bubble {
  position: absolute;
  left: 50%;
  bottom: calc(100% + 10px);
  transform: translateX(-50%);
  z-index: 40;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  max-width: min(280px, 75vw);
  padding: 6px 10px;
  border: 1.5px solid var(--text);
  background: var(--card);
  font-size: 12px;
  pointer-events: none;
  white-space: nowrap;
}
.pdf-scrub-bubble span {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  color: var(--text-2);
}
.pdf-history-btn {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.sel-tr-foot {
  display: flex;
  justify-content: flex-end;
  padding-top: 4px;
}
.anno-pop-colors {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.anno-pop-color {
  min-height: 36px;
  padding: 4px 10px;
  border: 1px solid var(--border-strong);
  font-size: 12px;
  cursor: pointer;
}
.anno-pop-color.active {
  outline: 2px solid var(--text);
  outline-offset: 1px;
  font-weight: 700;
}
.paper button,
.paper select,
.paper input:not([type="range"]) {
  min-width: 48px;
  min-height: 48px;
}
.paper .icon-btn {
  width: auto;
  height: auto;
  gap: 6px;
  padding: 8px;
  white-space: nowrap;
}
.paper button:focus-visible,
.paper select:focus-visible,
.paper input:focus-visible {
  outline: 2px solid currentColor;
  outline-offset: 2px;
}
.paper .toolbar-end {
  position: static;
}
.paper .reader-segment {
  height: auto;
  min-height: 54px;
}
.paper .reader-segment button {
  height: auto;
}
.paper .fullscreen-exit,
.paper .fullscreen-toc-toggle {
  width: auto;
  padding-inline: 12px;
}
.paper .fullscreen-exit span,
.paper .fullscreen-toc-toggle span {
  display: inline;
}
.paper.lr-eink .zoom-layout-chip,
.paper.lr-eink .zoom-item {
  min-height: 48px;
}
.paper.eink-reduced-motion {
  --brand: var(--text);
  --brand-light: var(--surface-2);
  --brand-soft: var(--surface-2);
}
.paper.eink-reduced-motion .card,
.paper.eink-reduced-motion .sel-bar,
.paper.eink-reduced-motion .reader-more-menu,
.paper.eink-reduced-motion .zoom-menu,
.paper.eink-reduced-motion .anno-pop,
.paper.eink-reduced-motion .sel-tr,
.paper.eink-reduced-motion .back-pill {
  box-shadow: none !important;
  border-color: var(--text);
}
.paper.eink-reduced-motion.is-fullscreen .paper-split,
.paper.eink-reduced-motion.is-fullscreen .pane-left,
.paper.eink-reduced-motion.is-fullscreen .paged-box {
  background: var(--bg);
}
.paper.eink-reduced-motion .pdf-toolbar {
  border-bottom: 1.5px solid var(--text);
}
.paper.eink-reduced-motion .pdf-bottom-bar {
  border-top: 1.5px solid var(--text);
}
.paper.eink-reduced-motion .pdf-bottom-scrub {
  -webkit-appearance: none;
  appearance: none;
  height: 28px;
  background: transparent;
}
.paper.eink-reduced-motion .pdf-bottom-scrub::-webkit-slider-runnable-track {
  height: 2px;
  background: var(--text);
}
.paper.eink-reduced-motion .pdf-bottom-scrub::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  width: 18px;
  height: 18px;
  margin-top: -8px;
  background: var(--card);
  border: 2px solid var(--text);
  border-radius: 0;
}
.paper.eink-reduced-motion .anno-pop .quote {
  font-family: var(--font-serif);
  border-left: 2px solid var(--text);
}
.paper.eink-reduced-motion,
.paper.eink-reduced-motion * {
  transition: none !important;
  animation: none !important;
}
</style>
