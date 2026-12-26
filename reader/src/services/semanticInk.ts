/**
 * Wacom semantic ink gesture classifier (R3-S1, ADR-D2).
 * Zero external dependencies; runs in < 3 ms on normalized [0..1] stroke points.
 * Only invoked when the user explicitly selects the `semantic` (✦) tool or holds the stylus side button.
 */
import type { OnyxNormPoint } from './onyxScribble.ts'

export type SemanticGestureKind = 'lasso' | 'margin_question' | 'margin_bracket' | 'wavy_underline' | 'none'

export interface SemanticNormBox {
  x: number
  y: number
  w: number
  h: number
}

export interface SemanticGestureResult {
  kind: SemanticGestureKind
  normBox: SemanticNormBox
  confidence: number
  side?: 'left' | 'right'
  durationMs: number
}

function nowMs(): number {
  return typeof performance !== 'undefined' && typeof performance.now === 'function'
    ? performance.now()
    : Date.now()
}

function smoothY(points: readonly OnyxNormPoint[]): number[] {
  const n = points.length
  if (n < 5) return points.map(p => p.y)
  const out = new Array<number>(n)
  for (let i = 0; i < n; i++) {
    const a = points[Math.max(0, i - 1)]!.y
    const b = points[i]!.y
    const c = points[Math.min(n - 1, i + 1)]!.y
    out[i] = (a + b * 2 + c) / 4
  }
  return out
}

function countVerticalReversals(ys: readonly number[], minDelta = 0.0025): number {
  let dir = 0
  let reversals = 0
  let anchor = ys[0] ?? 0
  for (let i = 1; i < ys.length; i++) {
    const diff = ys[i]! - anchor
    if (Math.abs(diff) < minDelta) continue
    const nextDir = diff > 0 ? 1 : -1
    if (dir !== 0 && nextDir !== dir) reversals++
    dir = nextDir
    anchor = ys[i]!
  }
  return reversals
}

function countHorizontalReversals(points: readonly OnyxNormPoint[], minDelta = 0.006): number {
  let dir = 0
  let reversals = 0
  let anchor = points[0]?.x ?? 0
  for (let i = 1; i < points.length; i++) {
    const diff = points[i]!.x - anchor
    if (Math.abs(diff) < minDelta) continue
    const nextDir = diff > 0 ? 1 : -1
    if (dir !== 0 && nextDir !== dir) reversals++
    dir = nextDir
    anchor = points[i]!.x
  }
  return reversals
}

/**
 * Classifies a transient semantic pen stroke into one of four high-precision reading gestures.
 */
export function classifySemanticGesture(normPoints: readonly OnyxNormPoint[]): SemanticGestureResult {
  const t0 = nowMs()
  if (!normPoints || normPoints.length < 4) {
    return {
      kind: 'none',
      normBox: { x: 0, y: 0, w: 0, h: 0 },
      confidence: 0,
      durationMs: Math.max(0, nowMs() - t0),
    }
  }

  let minX = Infinity
  let maxX = -Infinity
  let minY = Infinity
  let maxY = -Infinity
  let pathLen = 0

  for (let i = 0; i < normPoints.length; i++) {
    const p = normPoints[i]!
    if (p.x < minX) minX = p.x
    if (p.x > maxX) maxX = p.x
    if (p.y < minY) minY = p.y
    if (p.y > maxY) maxY = p.y
    if (i > 0) {
      const prev = normPoints[i - 1]!
      pathLen += Math.hypot(p.x - prev.x, p.y - prev.y)
    }
  }

  const w = Math.max(0, maxX - minX)
  const h = Math.max(0, maxY - minY)
  const diag = Math.hypot(w, h)
  const normBox: SemanticNormBox = { x: minX, y: minY, w, h }

  if (pathLen < 0.025 || diag < 0.015) {
    return { kind: 'none', normBox, confidence: 0, durationMs: Math.max(0, nowMs() - t0) }
  }

  const start = normPoints[0]!
  const end = normPoints[normPoints.length - 1]!
  const closeDist = Math.hypot(end.x - start.x, end.y - start.y)
  const closureRatio = closeDist / pathLen
  const centerX = minX + w / 2
  const inLeftMargin = centerX <= 0.18
  const inRightMargin = centerX >= 0.82
  const inMargin = inLeftMargin || inRightMargin
  const side: 'left' | 'right' | undefined = inLeftMargin ? 'left' : inRightMargin ? 'right' : undefined

  const ys = smoothY(normPoints)
  const vReversals = countVerticalReversals(ys)
  const hReversals = countHorizontalReversals(normPoints)
  const aspectV = h / Math.max(w, 0.005)
  const aspectH = w / Math.max(h, 0.004)

  // 1. Margin vertical bracket / bar: quiet argument capture
  if (inMargin && h >= 0.04 && aspectV >= 2.8 && hReversals <= 2) {
    return {
      kind: 'margin_bracket',
      normBox,
      confidence: Math.min(0.96, 0.72 + Math.min(0.24, (aspectV - 2.8) * 0.06)),
      side,
      durationMs: Math.max(0, nowMs() - t0),
    }
  }

  // 2. Margin question mark: upper arc hook + downward stem
  if (inMargin && h >= 0.018 && h <= 0.2 && aspectV >= 0.9 && hReversals >= 1) {
    const startNearTop = start.y <= minY + h * 0.45
    const endBelowMid = end.y >= minY + h * 0.55
    if (startNearTop && endBelowMid) {
      return {
        kind: 'margin_question',
        normBox,
        confidence: 0.84,
        side,
        durationMs: Math.max(0, nowMs() - t0),
      }
    }
  }

  // 3. Wavy underline: horizontal span with >= 3 vertical peaks/troughs
  if (w >= 0.06 && aspectH >= 2.5 && vReversals >= 3) {
    return {
      kind: 'wavy_underline',
      normBox,
      confidence: Math.min(0.95, 0.7 + Math.min(0.25, (vReversals - 2) * 0.06)),
      durationMs: Math.max(0, nowMs() - t0),
    }
  }

  // 4. Closed lasso / circle: multimodal or passage-targeted inspection
  if ((closureRatio <= 0.25 || closeDist <= 0.42 * diag) && w >= 0.03 && h >= 0.025) {
    return {
      kind: 'lasso',
      normBox,
      confidence: Math.min(0.96, 0.92 - Math.min(0.25, closureRatio * 0.6)),
      durationMs: Math.max(0, nowMs() - t0),
    }
  }

  return { kind: 'none', normBox, confidence: 0, durationMs: Math.max(0, nowMs() - t0) }
}

export function semanticGesturePrompt(
  kind: Exclude<SemanticGestureKind, 'none'>,
  excerpt: string,
  lang: 'zh' | 'en' = 'zh',
): string {
  const snippet = excerpt.trim().slice(0, 600)
  if (lang === 'en') {
    switch (kind) {
      case 'lasso':
        return snippet
          ? `Explain the circled region precisely (text, formula, table, or diagram). Passage context: "${snippet}"`
          : 'Analyze the circled image region precisely: explain formulas, tables, diagrams, or scanned text.'
      case 'margin_question':
        return snippet
          ? `Socratic explanation: clarify hidden assumptions, key terms, and context for: "${snippet}"`
          : 'Provide a concise Socratic explanation clarifying hidden assumptions and key terms on this page.'
      case 'margin_bracket':
        return snippet
          ? `Distill this bracketed passage into a single crisp claim card: "${snippet}"`
          : 'Distill the core argument of this section into a single crisp claim card.'
      case 'wavy_underline':
        return snippet
          ? `Fact-check & counter-examine this claim: "${snippet}". Identify boundary conditions or possible counter-arguments.`
          : 'Identify the main claim here and examine its boundary conditions or potential counter-arguments.'
    }
  }
  switch (kind) {
    case 'lasso':
      return snippet
        ? `精准解读圈选区域（公式、图表、表格或文本）。上下文片段：“${snippet}”`
        : '精准解读圈选的图像区域：拆解公式符号、表格结构、流程图或无文字层扫描古籍正文。'
    case 'margin_question':
      return snippet
        ? `苏格拉底释疑：请拆解这段文字的隐含前提、专业术语与论证背景：“${snippet}”`
        : '苏格拉底释疑：请拆解当前段落的隐含前提、专业术语与论证背景。'
    case 'margin_bracket':
      return snippet
        ? `将这段括号标出的核心论点提炼为一句话结论卡片：“${snippet}”`
        : '将当前核心论点提炼为一句话结论卡片。'
    case 'wavy_underline':
      return snippet
        ? `论点存疑与反方质询：核查“${snippet}”的成立边界，列出可能的反例或前提漏洞。`
        : '论点存疑与反方质询：列出本段核心主张的成立边界、可能反例或前提漏洞。'
  }
}
