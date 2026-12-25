/**
 * Pure TypeScript PDF geometry, line segmentation, hit-testing, selection, and text-run utilities.
 * Zero WASM dependency — shared by the UI thread and the unified MuPDF Worker (Route P1).
 * Coordinates are in PDF page points (72 pt/in), top-left origin unless noted.
 */
import { isMathChar, type TextItem } from './paperText.ts'

export interface PdmPage {
  w: number
  h: number
}

export interface TextLine {
  start: number
  end: number
  top: number
  bottom: number
  minX: number
  maxX: number
}

export interface TextModel {
  count: number
  codes: Uint32Array
  boxes: Float32Array
  sizes: Float32Array
  lines: TextLine[]
}

export interface PdmLink {
  x: number
  y: number
  w: number
  h: number
  url?: string
  destPage?: number
  destY?: number
}

export interface PdmOutline {
  title: string
  page?: number
  y?: number
  children: PdmOutline[]
}

export interface SelRect {
  x: number
  y: number
  w: number
  h: number
}

export interface PdfSearchHit {
  page: number
  start: number
  end: number
  excerpt: string
  match: string
  rects: SelRect[]
}

const isNewline = (code: number) => code === 10 || code === 13

export function buildLines(codes: Uint32Array, boxes: Float32Array): TextLine[] {
  const lines: TextLine[] = []
  let cur: TextLine | null = null
  for (let i = 0; i < codes.length; i++) {
    if (isNewline(codes[i])) {
      if (cur) cur.end = i
      cur = null
      continue
    }
    const y = boxes[i * 4 + 1]
    const h = boxes[i * 4 + 3]
    const x = boxes[i * 4]
    const w = boxes[i * 4 + 2]
    if (w <= 0 || h <= 0) {
      if (cur) cur.end = i
      continue
    }
    const overlap =
      cur && Math.min(cur.bottom, y + h) - Math.max(cur.top, y) > Math.min(h, cur.bottom - cur.top) * 0.45
    if (cur && overlap) {
      cur.end = i
      cur.top = Math.min(cur.top, y)
      cur.bottom = Math.max(cur.bottom, y + h)
      cur.minX = Math.min(cur.minX, x)
      cur.maxX = Math.max(cur.maxX, x + w)
    } else {
      cur = { start: i, end: i, top: y, bottom: y + h, minX: x, maxX: x + w }
      lines.push(cur)
    }
  }
  return lines
}

export function hitBoundary(model: TextModel, x: number, y: number): number {
  if (!model.lines.length) return -1
  let best: TextLine | null = null
  let bestCost = Infinity
  for (const ln of model.lines) {
    const vPad = Math.min(6, (ln.bottom - ln.top) * 0.6)
    const vDist = y < ln.top - vPad ? ln.top - vPad - y : y > ln.bottom + vPad ? y - ln.bottom - vPad : 0
    if (vDist > 14) continue
    const hDist = x < ln.minX ? ln.minX - x : x > ln.maxX ? x - ln.maxX : 0
    const cost = vDist * 4 + hDist
    if (cost < bestCost) {
      bestCost = cost
      best = ln
    }
  }
  if (!best) return -1
  for (let i = best.start; i <= best.end; i++) {
    const w = model.boxes[i * 4 + 2]
    if (w <= 0) continue
    const bx = model.boxes[i * 4]
    if (x < bx + w / 2) return i
  }
  return lastVisible(model, best) + 1
}

function lastVisible(model: TextModel, ln: TextLine): number {
  for (let i = ln.end; i >= ln.start; i--) {
    if (model.boxes[i * 4 + 2] > 0) return i
  }
  return ln.start
}

export function rangeRects(model: TextModel, a: number, b: number): SelRect[] {
  const out: SelRect[] = []
  for (const ln of model.lines) {
    if (ln.end < a || ln.start >= b) continue
    let x0 = Infinity
    let x1 = -Infinity
    for (let i = Math.max(ln.start, a); i <= Math.min(ln.end, b - 1); i++) {
      const w = model.boxes[i * 4 + 2]
      if (w <= 0) continue
      x0 = Math.min(x0, model.boxes[i * 4])
      x1 = Math.max(x1, model.boxes[i * 4] + w)
    }
    if (x1 > x0) out.push({ x: x0, y: ln.top, w: x1 - x0, h: ln.bottom - ln.top })
  }
  return out
}

export function rangeText(model: TextModel, a: number, b: number): string {
  let s = ''
  for (let i = Math.max(0, a); i < Math.min(model.count, b); i++) {
    const c = model.codes[i]
    if (c === 13) continue
    s += c === 10 ? '\n' : String.fromCodePoint(c)
  }
  return s
}

const isWordCode = (c: number) =>
  (c >= 48 && c <= 57) ||
  (c >= 65 && c <= 90) ||
  (c >= 97 && c <= 122) ||
  c === 95 ||
  c === 45 ||
  c > 0x2e00

export function textRuns(model: TextModel, pageH: number): TextItem[] {
  const out: TextItem[] = []
  for (const ln of model.lines) {
    let cur: (TextItem & { math: boolean; endX: number }) | null = null
    const push = () => {
      if (cur && cur.str.trim()) out.push({ x: cur.x, y: cur.y, w: cur.w, h: cur.h, str: cur.str })
      cur = null
    }
    for (let i = ln.start; i <= ln.end; i++) {
      const code = model.codes[i]
      if (isNewline(code)) continue
      const ch = String.fromCodePoint(code)
      const bx = model.boxes[i * 4]
      const by = model.boxes[i * 4 + 1]
      const bw = model.boxes[i * 4 + 2]
      const bh = model.boxes[i * 4 + 3]
      const isSpace = /\s/.test(ch)
      if (bw <= 0 && bh <= 0) {
        if (cur) cur.str += ' '
        continue
      }
      const size = model.sizes[i] > 0 ? model.sizes[i] : bh || 10
      const math = isMathChar(ch)
      const needBreak =
        !cur ||
        bx - cur.endX > size * 0.5 ||
        (!isSpace && Math.abs(size - cur.h) > 0.6) ||
        (!isSpace && math !== cur.math)
      if (needBreak) {
        push()
        cur = { x: bx, y: pageH - (by + bh), w: 0, h: size, str: '', math, endX: bx }
      }
      cur!.str += ch
      cur!.endX = Math.max(cur!.endX, bx + bw)
      cur!.w = cur!.endX - cur!.x
      cur!.y = Math.min(cur!.y, pageH - (by + bh))
    }
    push()
  }
  return out
}

export function wordRange(model: TextModel, boundary: number): [number, number] | null {
  let i = Math.min(Math.max(boundary, 0), model.count - 1)
  if (!isWordCode(model.codes[i]) && i > 0 && isWordCode(model.codes[i - 1])) i--
  if (!isWordCode(model.codes[i])) return null
  let a = i
  let b = i + 1
  while (a > 0 && isWordCode(model.codes[a - 1])) a--
  while (b < model.count && isWordCode(model.codes[b])) b++
  return [a, b]
}
