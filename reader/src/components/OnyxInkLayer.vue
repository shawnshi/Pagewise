<script lang="ts">
const geometrySubscribers = new Set<() => void>()
function dispatchGeometrySubscribers() {
  for (const fn of geometrySubscribers) fn()
}
function registerGeometryListener(fn: () => void) {
  if (typeof window === 'undefined') return
  if (geometrySubscribers.size === 0) {
    window.addEventListener('scroll', dispatchGeometrySubscribers, { capture: true, passive: true })
    window.addEventListener('resize', dispatchGeometrySubscribers, { passive: true })
  }
  geometrySubscribers.add(fn)
}
function unregisterGeometryListener(fn: () => void) {
  geometrySubscribers.delete(fn)
  if (typeof window !== 'undefined' && geometrySubscribers.size === 0) {
    window.removeEventListener('scroll', dispatchGeometrySubscribers, true)
    window.removeEventListener('resize', dispatchGeometrySubscribers)
  }
}
</script>

<script setup lang="ts">
import { computed, markRaw, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { t } from '../i18n'
import { onyxEpd } from '../services/onyxEpd'
import { toast } from '../services/toast'
import { classifySemanticGesture, type SemanticGestureResult } from '../services/semanticInk'
import {
  decimateStrokePoints,
  eraseIntersectingStrokes,
  findIntersectingStrokeIds,
  normalizePointsToRect,
  onyxScribble,
  strokeToSvgPath,
  type OnyxBrushTool,
  type OnyxCssRect,
  type OnyxInkStroke,
  type OnyxTouchPointCss,
} from '../services/onyxScribble'

const props = withDefaults(
  defineProps<{
    bookId: string
    pageKey: string
    legacyPageKey?: string
    enabled?: boolean
    active?: boolean
    modalOpen?: boolean
  }>(),
  {
    legacyPageKey: '',
    enabled: false,
    active: true,
    modalOpen: false,
  },
)

const emit = defineEmits<{
  (e: 'update:enabled', val: boolean): void
  (e: 'semantic-gesture', payload: { gesture: SemanticGestureResult; cssRect: OnyxCssRect }): void
}>()

const sharedBrushState = ((globalThis as { __pagewiseOnyxBrush?: { tool: OnyxBrushTool; width: number } }).__pagewiseOnyxBrush ??= {
  tool: 'fountain',
  width: 3.5,
})

const containerRef = ref<HTMLElement | null>(null)
const toolbarRef = ref<HTMLElement | null>(null)
const tool = ref<OnyxBrushTool>(sharedBrushState.tool)
const strokeWidth = ref(sharedBrushState.width)
const strokes = shallowRef<OnyxInkStroke[]>([])
const activePoints: OnyxTouchPointCss[] = []
const hasActiveDraft = ref(false)
const draftPathRef = ref<SVGPathElement | null>(null)
const drawingPointerId = ref<number | null>(null)
const undoStack = shallowRef<OnyxInkStroke[][]>([])
const redoStack = shallowRef<OnyxInkStroke[][]>([])
const confirmClear = ref(false)
const erasingIds = shallowRef<Set<string>>(new Set())
const penDetected = ref(false)
const barrelErasing = ref(false)
const sideButtonSemantic = ref(false)
const nativeScribbleActive = ref(false)
const STROKE_WIDTH_PRESETS = [2, 3.5, 6] as const
const MARKER_WIDTH_PRESETS = [8, 14, 22] as const
const widthPresets = computed(() => tool.value === 'marker' ? MARKER_WIDTH_PRESETS : STROKE_WIDTH_PRESETS)
let draftPathSegments: string[] = []
let draftNormCount = 0
let draftPrevNorm: { x: number; y: number } | null = null
let draftRaf = 0
const INK_DOCK_KEY = 'pw-ink-toolbar-dock'
function readStoredInkDock(): 'top' | 'bottom' {
  try {
    return typeof localStorage !== 'undefined' && localStorage.getItem(INK_DOCK_KEY) === 'bottom' ? 'bottom' : 'top'
  } catch {
    return 'top'
  }
}
const inkHidden = ref(false)
const toolbarDock = ref<'top' | 'bottom'>(readStoredInkDock())
let webFastModeActive = false
let regalTimer: ReturnType<typeof setTimeout> | undefined
let geometryRaf = 0
let loadSeq = 0
let containerObserver: ResizeObserver | undefined
let cachedGestureRect: OnyxCssRect | null = null

const HOST_EXCLUDE_SELECTORS = '.bar.top, .bar.bottom, .paper-header, .pdf-header, .pdf-toolbar, .pdf-bottom-bar, .pdf-ai-dock, .companion-dock, .tts-mini, .hl-bar, .hl-pop, .dialog, .modal, .sheet, [role="dialog"]'

function pointInRect(pt: OnyxTouchPointCss, rect: OnyxCssRect | null): boolean {
  return !!rect && pt.x >= rect.left - 2 && pt.x <= rect.right + 2 && pt.y >= rect.top - 2 && pt.y <= rect.bottom + 2
}

function nativeHostRect(): OnyxCssRect | null {
  const local = currentLimitRect()
  const el = containerRef.value
  const host = el?.closest('.spread-host, .pane-left, .paged-box') as HTMLElement | null
  if (!host) return local
  const hr = host.getBoundingClientRect()
  if (hr.width <= 1 || hr.height <= 1) return local
  const viewport = el?.closest('.paged-box, .pane-left') as HTMLElement | null
  const vr = viewport && viewport !== host ? viewport.getBoundingClientRect() : null
  const left = Math.round(vr && vr.width > 1 ? Math.max(hr.left, vr.left) : hr.left)
  const top = Math.round(vr && vr.height > 1 ? Math.max(hr.top, vr.top) : hr.top)
  const right = Math.round(vr && vr.width > 1 ? Math.min(hr.right, vr.right) : hr.right)
  const bottom = Math.round(vr && vr.height > 1 ? Math.min(hr.bottom, vr.bottom) : hr.bottom)
  if (right <= left + 1 || bottom <= top + 1) return local
  return { left, top, right, bottom }
}

function scheduleRegalRepaint() {
  clearTimeout(regalTimer)
  regalTimer = setTimeout(() => {
    regalTimer = undefined
    onyxEpd.repaint('regal')
  }, 200)
}

function loadCurrentStrokes() {
  drawingPointerId.value = null
  activePoints.length = 0
  barrelErasing.value = false
  hasActiveDraft.value = false
  resetDraftPath()
  cachedGestureRect = null
  erasingIds.value = new Set()
  if (webFastModeActive) {
    webFastModeActive = false
    onyxEpd.exitFastModeNow()
  }
  undoStack.value = []
  redoStack.value = []
  confirmClear.value = false
  const loaded = onyxScribble.loadPageStrokes(props.bookId, props.pageKey)
  if (!loaded.length && props.legacyPageKey && props.legacyPageKey !== props.pageKey) {
    strokes.value = onyxScribble.loadPageStrokes(props.bookId, props.legacyPageKey)
  } else {
    strokes.value = loaded
  }
  const seq = ++loadSeq
  const bookId = props.bookId
  const pageKey = props.pageKey
  const legacy = props.legacyPageKey
  void onyxScribble.loadPageStrokesAsync(bookId, pageKey).then(async asyncStrokes => {
    if (seq !== loadSeq || props.bookId !== bookId || props.pageKey !== pageKey) return
    if (asyncStrokes.length) {
      strokes.value = asyncStrokes
    } else if (legacy && legacy !== pageKey) {
      const legacyAsync = await onyxScribble.loadPageStrokesAsync(bookId, legacy)
      if (seq === loadSeq && props.bookId === bookId && props.pageKey === pageKey && legacyAsync.length) {
        strokes.value = legacyAsync
      }
    }
  })
}

function pushUndoSnapshot(prev: OnyxInkStroke[]) {
  const nextStack = [...undoStack.value, prev.map(s => ({ ...s, points: [...s.points] }))]
  if (nextStack.length > 30) nextStack.shift()
  undoStack.value = nextStack
  redoStack.value = []
}

function setStrokePreset(w: number) {
  strokeWidth.value = w
  sharedBrushState.width = w
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('pagewise:scribble-tool', { detail: { tool: tool.value, width: strokeWidth.value } }))
  }
  syncNativeGeometry()
}

function redoLastInk() {
  if (!redoStack.value.length) return
  confirmClear.value = false
  const next = redoStack.value[redoStack.value.length - 1]
  redoStack.value = redoStack.value.slice(0, -1)
  undoStack.value = [...undoStack.value, strokes.value.map(s => ({ ...s, points: [...s.points] }))]
  strokes.value = next
  persistCurrentStrokes()
  onyxEpd.repaint('regal')
}

function persistCurrentStrokes() {
  void onyxScribble.savePageStrokesAsync(props.bookId, props.pageKey, strokes.value).then(res => {
    if (!res.ok) toast(t('reader.scribbleSaveFailed'), 'error')
  })
}

function currentLimitRect(): OnyxCssRect | null {
  const el = containerRef.value
  if (!el) return null
  const r = el.getBoundingClientRect()
  if (r.width <= 1 || r.height <= 1) return null
  return {
    left: Math.round(r.left),
    top: Math.round(r.top),
    right: Math.round(r.right),
    bottom: Math.round(r.bottom),
  }
}

function currentExcludeRects(): OnyxCssRect[] {
  const out: OnyxCssRect[] = []
  const pushEl = (el: Element | null) => {
    if (!el) return
    const r = el.getBoundingClientRect()
    if (r.width > 1 && r.height > 1) {
      out.push({
        left: Math.round(r.left),
        top: Math.round(r.top),
        right: Math.round(r.right),
        bottom: Math.round(r.bottom),
      })
    }
  }
  pushEl(toolbarRef.value)
  if (typeof document !== 'undefined') {
    for (const el of document.querySelectorAll(HOST_EXCLUDE_SELECTORS)) pushEl(el)
  }
  return out
}

function syncNativeGeometry() {
  if (!props.active) return
  onyxScribble.configure({
    enabled: props.enabled,
    tool: tool.value,
    strokeWidth: strokeWidth.value,
    limitRect: nativeHostRect(),
    excludeRects: currentExcludeRects(),
  })
  nativeScribbleActive.value = onyxScribble.isNativeActive()
}

function scheduleGeometrySync() {
  if (!props.active || !props.enabled || props.modalOpen || typeof requestAnimationFrame !== 'function') return
  if (geometryRaf) return
  geometryRaf = requestAnimationFrame(() => {
    geometryRaf = 0
    syncNativeGeometry()
  })
}

function commitPoints(rawPoints: OnyxTouchPointCss[], kind: 'stroke' | 'erase', widthOverride?: number) {
  const rect = currentLimitRect()
  if (!rect || !rawPoints.length) return
  const normPoints = normalizePointsToRect(rawPoints, rect)
  if (!normPoints.length) return

  confirmClear.value = false

  if (kind === 'erase' || tool.value === 'eraser') {
    const { remaining, removedIds } = eraseIntersectingStrokes(strokes.value, normPoints)
    erasingIds.value = new Set()
    if (removedIds.length > 0) {
      pushUndoSnapshot(strokes.value)
      strokes.value = remaining
      persistCurrentStrokes()
      onyxEpd.clearScribbleRawOverlay()
      scheduleRegalRepaint()
    }
    return
  }

  if (tool.value === 'semantic') return

  const decimatedPoints = decimateStrokePoints(normPoints, 0.0015)
  const baseWidth = widthOverride ?? strokeWidth.value
  const meanP = decimatedPoints.reduce((acc, p) => acc + p.p, 0) / decimatedPoints.length
  const effectiveWidth = Math.round(baseWidth * (0.65 + 0.7 * meanP) * 100) / 100

  const nextStroke: OnyxInkStroke = markRaw({
    id: `ink-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
    tool: tool.value,
    width: effectiveWidth,
    points: decimatedPoints,
    createdAt: Date.now(),
  })
  pushUndoSnapshot(strokes.value)
  strokes.value = [...strokes.value, nextStroke]
  persistCurrentStrokes()
  scheduleRegalRepaint()
}

function undoLastInk() {
  if (!undoStack.value.length) return
  confirmClear.value = false
  inkHidden.value = false
  const prev = undoStack.value[undoStack.value.length - 1]
  undoStack.value = undoStack.value.slice(0, -1)
  redoStack.value = [...redoStack.value, strokes.value.map(s => ({ ...s, points: [...s.points] }))]
  strokes.value = prev
  persistCurrentStrokes()
  onyxEpd.repaint('regal')
}

function toggleInkHidden() {
  inkHidden.value = !inkHidden.value
  onyxEpd.repaint('regal')
}

function toggleToolbarDock() {
  toolbarDock.value = toolbarDock.value === 'top' ? 'bottom' : 'top'
  try {
    if (typeof localStorage !== 'undefined') localStorage.setItem(INK_DOCK_KEY, toolbarDock.value)
  } catch { /* ignore storage errors */ }
  void nextTick(() => scheduleGeometrySync())
}

function clearPageInk() {
  if (!strokes.value.length) return
  if (!confirmClear.value) {
    confirmClear.value = true
    return
  }
  confirmClear.value = false
  pushUndoSnapshot(strokes.value)
  strokes.value = []
  persistCurrentStrokes()
  onyxEpd.repaint('gc')
}

function selectTool(nextTool: OnyxBrushTool) {
  confirmClear.value = false
  tool.value = nextTool
  if (nextTool === 'marker') strokeWidth.value = 10
  else if (nextTool === 'pencil') strokeWidth.value = 2
  else if (nextTool === 'fountain') strokeWidth.value = 3.5
  sharedBrushState.tool = tool.value
  sharedBrushState.width = strokeWidth.value
  if (typeof window !== 'undefined') {
    window.dispatchEvent(new CustomEvent('pagewise:scribble-tool', { detail: { tool: tool.value, width: strokeWidth.value } }))
  }
  syncNativeGeometry()
}

function onSharedToolSync(event: Event) {
  const detail = (event as CustomEvent<{ tool?: OnyxBrushTool; width?: number }>).detail
  if (!detail?.tool) return
  tool.value = detail.tool
  if (typeof detail.width === 'number') strokeWidth.value = detail.width
}

function resetDraftPath() {
  draftPathSegments = []
  draftNormCount = 0
  draftPrevNorm = null
  if (draftRaf && typeof cancelAnimationFrame === 'function') {
    cancelAnimationFrame(draftRaf)
    draftRaf = 0
  }
}

function flushDraftPathDom() {
  draftRaf = 0
  const pathEl = draftPathRef.value
  const rect = cachedGestureRect
  if (!pathEl || !rect || rect.right <= rect.left || rect.bottom <= rect.top) return
  const w = rect.right - rect.left
  const h = rect.bottom - rect.top
  for (let i = draftNormCount; i < activePoints.length; i++) {
    const raw = activePoints[i]
    const nx = Math.max(0, Math.min(1, (raw.x - rect.left) / w)) * 1000
    const ny = Math.max(0, Math.min(1, (raw.y - rect.top) / h)) * 1000
    if (!draftPrevNorm) {
      draftPathSegments.push(`M ${nx.toFixed(1)} ${ny.toFixed(1)}`)
    } else {
      const mx = ((draftPrevNorm.x + nx) * 0.5).toFixed(1)
      const my = ((draftPrevNorm.y + ny) * 0.5).toFixed(1)
      draftPathSegments.push(`Q ${draftPrevNorm.x.toFixed(1)} ${draftPrevNorm.y.toFixed(1)} ${mx} ${my}`)
    }
    draftPrevNorm = { x: nx, y: ny }
  }
  draftNormCount = activePoints.length
  if (draftPathSegments.length) {
    pathEl.setAttribute('d', draftPathSegments.join(' '))
  }
}

function scheduleDraftPathDom() {
  if (draftRaf) return
  if (typeof requestAnimationFrame === 'function') {
    draftRaf = requestAnimationFrame(flushDraftPathDom)
  } else {
    flushDraftPathDom()
  }
}

function onPointerDown(e: PointerEvent) {
  if (!props.enabled || props.modalOpen || inkHidden.value) return
  confirmClear.value = false
  if (e.pointerType === 'pen') penDetected.value = true
  // 开启手写模式后严格屏蔽单指触控落墨，防止手指误触产生杂线
  if (e.pointerType === 'touch') return
  e.stopPropagation()
  const isBarrelErase = e.pointerType === 'eraser' || e.button === 5 || (e.buttons & 32) !== 0
  const isSideButtonSemantic = e.pointerType === 'pen' && (e.buttons & 2) !== 0
  const isSemanticGesture = tool.value === 'semantic' || isSideButtonSemantic
  if (e.pointerType === 'pen' && onyxScribble.isNativeActive() && tool.value !== 'eraser' && !isBarrelErase && !isSemanticGesture) {
    return
  }
  clearTimeout(regalTimer)
  regalTimer = undefined
  if (webFastModeActive) {
    webFastModeActive = false
    onyxEpd.exitFastModeNow()
  }
  barrelErasing.value = isBarrelErase
  sideButtonSemantic.value = isSideButtonSemantic
  webFastModeActive = true
  onyxEpd.enterFastMode(tool.value === 'eraser' || isBarrelErase ? 'scribble-erase' : 'ink', 'a2')
  drawingPointerId.value = e.pointerId
  cachedGestureRect = currentLimitRect()
  activePoints.length = 0
  resetDraftPath()
  activePoints.push({ x: e.clientX, y: e.clientY, p: e.pressure || 0.5, t: Date.now() })
  hasActiveDraft.value = tool.value !== 'eraser' && !isBarrelErase
  void nextTick(() => flushDraftPathDom())
  ;(e.currentTarget as HTMLElement | null)?.setPointerCapture?.(e.pointerId)
}

function onPointerMove(e: PointerEvent) {
  if (drawingPointerId.value !== e.pointerId || !props.enabled || props.modalOpen) return
  const pt: OnyxTouchPointCss = { x: e.clientX, y: e.clientY, p: e.pressure || 0.5, t: Date.now() }
  activePoints.push(pt)
  if ((tool.value === 'eraser' || barrelErasing.value) && strokes.value.length) {
    const rect = cachedGestureRect ?? currentLimitRect()
    if (rect) {
      const sample = activePoints.length >= 2 ? [activePoints[activePoints.length - 2], pt] : [pt]
      const hit = findIntersectingStrokeIds(strokes.value, normalizePointsToRect(sample, rect))
      if (hit.size > 0) {
        const merged = new Set(erasingIds.value)
        let changed = false
        for (const id of hit) {
          if (!merged.has(id)) {
            merged.add(id)
            changed = true
          }
        }
        if (changed) erasingIds.value = merged
      }
    }
  } else if (hasActiveDraft.value) {
    scheduleDraftPathDom()
  }
}

function onPointerCancel(e: PointerEvent) {
  if (drawingPointerId.value !== e.pointerId) return
  drawingPointerId.value = null
  activePoints.length = 0
  barrelErasing.value = false
  hasActiveDraft.value = false
  resetDraftPath()
  cachedGestureRect = null
  erasingIds.value = new Set()
  if (webFastModeActive) {
    webFastModeActive = false
    onyxEpd.exitFastModeNow()
  }
}

function onPointerUp(e: PointerEvent) {
  if (drawingPointerId.value !== e.pointerId) return
  drawingPointerId.value = null
  const pts = activePoints.splice(0)
  const eraseGesture = tool.value === 'eraser' || barrelErasing.value
  const semanticGesture = tool.value === 'semantic' || sideButtonSemantic.value
  barrelErasing.value = false
  sideButtonSemantic.value = false
  hasActiveDraft.value = false
  resetDraftPath()
  const rect = cachedGestureRect ?? currentLimitRect()
  cachedGestureRect = null
  erasingIds.value = new Set()
  if (webFastModeActive) {
    webFastModeActive = false
    onyxEpd.exitFastModeNow()
  }
  if (semanticGesture && !eraseGesture) {
    onyxEpd.clearScribbleRawOverlay()
    if (rect && pts.length) {
      const normPoints = normalizePointsToRect(pts, rect)
      const gesture = classifySemanticGesture(normPoints)
      if (gesture.kind !== 'none') {
        onyxEpd.pulsePressRect(containerRef.value, 'a2')
        emit('semantic-gesture', { gesture, cssRect: rect })
      }
    }
    scheduleRegalRepaint()
    return
  }
  commitPoints(pts, eraseGesture ? 'erase' : 'stroke')
}

let unsubscribeNative: (() => void) | null = null

watch(
  () => [props.bookId, props.pageKey, props.legacyPageKey],
  () => {
    loadCurrentStrokes()
    void nextTick(() => syncNativeGeometry())
  },
  { immediate: true },
)

watch(
  () => [props.enabled, props.active],
  () => {
    void nextTick(() => syncNativeGeometry())
  },
)

watch(
  () => props.modalOpen,
  suspended => {
    if (props.active) {
      onyxScribble.setModalSuspended(Boolean(suspended))
      if (!suspended) scheduleGeometrySync()
    }
  },
  { immediate: true },
)

onMounted(() => {
  unsubscribeNative = onyxScribble.subscribe(ev => {
    if (!props.enabled || props.modalOpen) return
    if (!ev.points.length || !pointInRect(ev.points[0], currentLimitRect())) return
    if (ev.kind === 'erase-move') {
      const rect = currentLimitRect()
      if (!rect || !strokes.value.length) return
      const normPoints = normalizePointsToRect(ev.points, rect)
      const hitIds = findIntersectingStrokeIds(strokes.value, normPoints)
      erasingIds.value = hitIds
      return
    }
    commitPoints(ev.points, ev.kind, ev.width)
  })
  if (typeof window !== 'undefined') {
    window.addEventListener('pagewise:scribble-tool', onSharedToolSync)
    registerGeometryListener(scheduleGeometrySync)
  }
  if (typeof ResizeObserver !== 'undefined' && containerRef.value) {
    containerObserver = new ResizeObserver(() => scheduleGeometrySync())
    containerObserver.observe(containerRef.value)
  }
  syncNativeGeometry()
})

onBeforeUnmount(() => {
  clearTimeout(regalTimer)
  regalTimer = undefined
  resetDraftPath()
  if (webFastModeActive) {
    webFastModeActive = false
    onyxEpd.exitFastModeNow()
  }
  if (geometryRaf && typeof cancelAnimationFrame === 'function') {
    cancelAnimationFrame(geometryRaf)
    geometryRaf = 0
  }
  containerObserver?.disconnect()
  containerObserver = undefined
  if (typeof window !== 'undefined') {
    window.removeEventListener('pagewise:scribble-tool', onSharedToolSync)
    unregisterGeometryListener(scheduleGeometrySync)
  }
  unsubscribeNative?.()
  if (props.active) {
    onyxScribble.configure({ enabled: false, limitRect: null, excludeRects: [] })
  }
})
</script>

<template>
  <div
    ref="containerRef"
    class="onyx-ink-layer"
    :class="{ 'is-active': enabled && !modalOpen && !nativeScribbleActive && !inkHidden }"
    @pointerdown.stop="onPointerDown"
    @pointermove="onPointerMove"
    @pointerup="onPointerUp"
    @pointercancel="onPointerCancel"
    @click.stop
  >
    <svg
      v-if="!inkHidden && (strokes.length || hasActiveDraft)"
      class="onyx-ink-svg"
      viewBox="0 0 1000 1000"
      preserveAspectRatio="none"
      aria-hidden="true"
    >
      <path
        v-for="s in strokes"
        :key="s.id"
        :d="strokeToSvgPath(s, 1000, 1000)"
        :stroke-width="s.width * 1.4"
        :stroke-opacity="erasingIds.has(s.id) ? 0.42 : (s.tool === 'marker' ? 0.38 : 1)"
        :stroke-dasharray="erasingIds.has(s.id) ? '4 4' : (s.tool === 'pencil' ? '2 1' : undefined)"
        vector-effect="non-scaling-stroke"
        fill="none"
        stroke="currentColor"
        stroke-linecap="round"
        stroke-linejoin="round"
      />
      <path
        v-if="hasActiveDraft"
        ref="draftPathRef"
        d=""
        :stroke-width="strokeWidth * 1.4"
        :stroke-opacity="tool === 'marker' ? 0.38 : 1"
        vector-effect="non-scaling-stroke"
        fill="none"
        stroke="currentColor"
        stroke-linecap="round"
        stroke-linejoin="round"
      />
    </svg>

    <div
      v-if="enabled && active && !modalOpen"
      ref="toolbarRef"
      class="onyx-ink-toolbar"
      :class="{ 'is-bottom': toolbarDock === 'bottom' }"
      role="toolbar"
      :aria-label="t('reader.scribble')"
      @pointerdown.stop
    >
      <button
        type="button"
        class="onyx-ink-btn"
        :class="{ active: tool === 'fountain' }"
        :aria-pressed="tool === 'fountain'"
        :aria-label="t('reader.scribblePen')"
        @click="selectTool('fountain')"
      >
        {{ t('reader.scribblePen') }}
      </button>
      <button
        type="button"
        class="onyx-ink-btn"
        :class="{ active: tool === 'pencil' }"
        :aria-pressed="tool === 'pencil'"
        :aria-label="t('reader.scribblePencil')"
        @click="selectTool('pencil')"
      >
        {{ t('reader.scribblePencil') }}
      </button>
      <button
        type="button"
        class="onyx-ink-btn"
        :class="{ active: tool === 'marker' }"
        :aria-pressed="tool === 'marker'"
        :aria-label="t('reader.scribbleMarker')"
        @click="selectTool('marker')"
      >
        {{ t('reader.scribbleMarker') }}
      </button>
      <button
        type="button"
        class="onyx-ink-btn"
        :class="{ active: tool === 'eraser' }"
        :aria-pressed="tool === 'eraser'"
        :aria-label="t('reader.scribbleEraser')"
        @click="selectTool('eraser')"
      >
        {{ t('reader.scribbleEraser') }}
      </button>
      <button
        type="button"
        class="onyx-ink-btn"
        :class="{ active: tool === 'semantic' }"
        :aria-pressed="tool === 'semantic'"
        data-testid="ink-tool-semantic"
        aria-label="语义笔"
        title="语义笔（圈选 / 页边? / 竖括号 / 波浪线）"
        @click="selectTool('semantic')"
      >
        ✦
      </button>
      <div class="onyx-ink-widths" role="group" aria-label="笔触粗细">
        <button
          v-for="(w, idx) in widthPresets"
          :key="w"
          type="button"
          class="onyx-ink-btn onyx-ink-width-btn"
          :class="{ active: Math.abs(strokeWidth - w) < 0.8 }"
          @click="setStrokePreset(w)"
        >
          {{ idx === 0 ? '细' : idx === 1 ? '中' : '粗' }}
        </button>
      </div>
      <button
        v-if="undoStack.length"
        type="button"
        class="onyx-ink-btn"
        :aria-label="t('reader.scribbleUndo')"
        @click="undoLastInk"
      >
        {{ t('reader.scribbleUndo') }}
      </button>
      <button
        v-if="redoStack.length"
        type="button"
        class="onyx-ink-btn"
        aria-label="重做"
        @click="redoLastInk"
      >
        重做
      </button>
      <button
        v-if="strokes.length"
        type="button"
        class="onyx-ink-btn"
        :class="{ active: confirmClear }"
        :aria-label="confirmClear ? t('reader.scribbleClearConfirm') : t('reader.scribbleClear')"
        @click="clearPageInk"
      >
        {{ confirmClear ? t('reader.scribbleClearConfirm') : t('reader.scribbleClear') }}
      </button>
      <button
        type="button"
        class="onyx-ink-btn"
        :class="{ active: inkHidden }"
        :aria-pressed="inkHidden"
        :aria-label="inkHidden ? '显迹' : '隐迹'"
        @click="toggleInkHidden"
      >
        {{ inkHidden ? '显迹' : '隐迹' }}
      </button>
      <button
        type="button"
        class="onyx-ink-btn"
        :aria-label="toolbarDock === 'top' ? '置底' : '置顶'"
        @click="toggleToolbarDock"
      >
        {{ toolbarDock === 'top' ? '置底' : '置顶' }}
      </button>
      <button
        type="button"
        class="onyx-ink-btn"
        :aria-label="t('common.close')"
        @click="emit('update:enabled', false)"
      >
        {{ t('common.close') }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.onyx-ink-layer {
  position: absolute;
  inset: 0;
  pointer-events: none;
  z-index: 6;
  color: var(--text, #000000);
}
.onyx-ink-layer.is-active {
  pointer-events: auto;
  touch-action: none;
}
.onyx-ink-svg {
  width: 100%;
  height: 100%;
  display: block;
  pointer-events: none;
}
.onyx-ink-toolbar {
  position: absolute;
  top: 12px;
  right: 12px;
  display: flex;
  flex-wrap: wrap;
  gap: var(--eink-hit-gap-min, 8px);
  padding: 6px 8px;
  background: var(--card, #ffffff);
  color: var(--text, #111111);
  border: 2px solid currentColor;
  border-radius: 0;
  pointer-events: auto;
  z-index: 8;
}
.onyx-ink-toolbar.is-bottom {
  top: auto;
  bottom: 16px;
  right: 12px;
}
.onyx-ink-widths {
  display: inline-flex;
  gap: var(--eink-hit-gap-min, 8px);
}
.onyx-ink-width-btn {
  min-inline-size: var(--eink-hit-target-min, 48px);
  min-block-size: var(--eink-hit-target-min, 48px);
  padding: 6px 8px;
}
.onyx-ink-btn {
  min-inline-size: 48px;
  min-block-size: 48px;
  padding: 6px 12px;
  font-size: 13px;
  border: 1.5px solid currentColor;
  background: var(--card, #ffffff);
  color: var(--text, #111111);
  border-radius: 0;
  cursor: pointer;
}
.onyx-ink-btn.active {
  background: var(--text, #000000);
  color: var(--bg, #ffffff);
  font-weight: 600;
}
</style>
