/**
 * 16-level E-Ink grayscale PDF region crop & ink-to-PNG rasterizer (R3-S2).
 * Produces compact PNG Data URLs optimized for multimodal VLM endpoints while preserving
 * formula, table, and classical scanned-text sharpness.
 */
import type { OnyxInkStroke } from './onyxScribble.ts'
import type { PdfRasterClient } from './pdfRasterClient.ts'
import type { SemanticNormBox } from './semanticInk.ts'

/**
 * Quantizes RGBA pixels in-place (or into a copy) to Carta 16-level safe grayscale
 * (step 17: 0, 17, 34, ..., 255) using Rec.709 luminance weights, keeping alpha intact.
 */
export function quantizeRgbaTo16Grayscale(rgba: Uint8ClampedArray): Uint8ClampedArray {
  const out = new Uint8ClampedArray(rgba.length)
  for (let i = 0; i + 3 < rgba.length; i += 4) {
    const lum = 0.2126 * rgba[i]! + 0.7152 * rgba[i + 1]! + 0.0722 * rgba[i + 2]!
    const q = Math.max(0, Math.min(255, Math.round(lum / 17) * 17))
    out[i] = q
    out[i + 1] = q
    out[i + 2] = q
    out[i + 3] = rgba[i + 3]!
  }
  return out
}

export async function cropPdfRegionToGrayscalePng(input: {
  rasterClient: PdfRasterClient
  page: number
  pageDims: { w: number; h: number }
  normBox: SemanticNormBox
  revision: number
  maxDim?: number
}): Promise<string> {
  const { rasterClient, page, pageDims, normBox, revision, maxDim = 1024 } = input
  const padX = 0.015
  const padY = 0.015
  const nx = Math.max(0, normBox.x - padX)
  const ny = Math.max(0, normBox.y - padY)
  const nw = Math.min(1 - nx, Math.max(0.05, normBox.w + padX * 2))
  const nh = Math.min(1 - ny, Math.max(0.04, normBox.h + padY * 2))

  const tileRect = {
    x: nx * pageDims.w,
    y: ny * pageDims.h,
    w: nw * pageDims.w,
    h: nh * pageDims.h,
  }
  const scale = Math.min(2.5, maxDim / Math.max(tileRect.w, tileRect.h, 1))
  const width = Math.max(64, Math.min(1024, Math.round(tileRect.w * scale)))
  const height = Math.max(64, Math.min(1024, Math.round(tileRect.h * scale)))

  const { bitmap } = await rasterClient.render(
    { page: page - 1, width, height, renderer: 'mupdf', tileRect },
    revision,
    0,
  )
  try {
    const canvas = document.createElement('canvas')
    canvas.width = width
    canvas.height = height
    const ctx = canvas.getContext('2d')
    if (!ctx) throw new Error('Canvas 2D unavailable')
    ctx.fillStyle = '#FFFFFF'
    ctx.fillRect(0, 0, width, height)
    ctx.drawImage(bitmap, 0, 0, width, height)
    const imgData = ctx.getImageData(0, 0, width, height)
    const quantized = quantizeRgbaTo16Grayscale(imgData.data)
    imgData.data.set(quantized)
    ctx.putImageData(imgData, 0, 0)
    return canvas.toDataURL('image/png')
  } finally {
    bitmap.close()
  }
}

/**
 * Renders persisted vector ink strokes into a high-contrast monochrome PNG Data URL
 * for opt-in handwriting transcription & search indexing.
 */
export function renderInkStrokesToGrayscalePng(
  strokes: readonly OnyxInkStroke[],
  width = 640,
  height = 420,
): string {
  if (typeof document === 'undefined' || !strokes.length) return ''
  const canvas = document.createElement('canvas')
  canvas.width = width
  canvas.height = height
  const ctx = canvas.getContext('2d')
  if (!ctx) return ''
  ctx.fillStyle = '#FFFFFF'
  ctx.fillRect(0, 0, width, height)
  ctx.strokeStyle = '#000000'
  ctx.lineCap = 'round'
  ctx.lineJoin = 'round'

  for (const s of strokes) {
    if (!s.points.length) continue
    ctx.lineWidth = Math.max(1.5, Math.min(8, s.width * 0.8))
    ctx.beginPath()
    ctx.moveTo(s.points[0]!.x * width, s.points[0]!.y * height)
    for (let i = 1; i < s.points.length; i++) {
      ctx.lineTo(s.points[i]!.x * width, s.points[i]!.y * height)
    }
    ctx.stroke()
  }
  return canvas.toDataURL('image/png')
}
