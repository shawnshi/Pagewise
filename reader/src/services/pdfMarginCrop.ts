export interface MarginCropBox {
  left: number
  top: number
  right: number
  bottom: number
  cropped: boolean
}

export const FULL_PAGE_CROP: MarginCropBox = Object.freeze({
  left: 0,
  top: 0,
  right: 1,
  bottom: 1,
  cropped: false,
})

export const TWO_COL_QUADRANTS = ['tl', 'bl', 'tr', 'br'] as const
export type AcademicQuadrant = 0 | 1 | 2 | 3

/**
 * Fast strided luminance scan over RGBA pixel data to locate non-white content bounds.
 * Returns normalized 0..1 box with safety padding; falls back to full page on blank/dark/edge-to-edge pages.
 */
export function detectWhiteMarginBox(
  rgba: Uint8ClampedArray,
  width: number,
  height: number,
  opts: { threshold?: number; padRatio?: number; stride?: number } = {},
): MarginCropBox {
  if (width < 16 || height < 16 || rgba.length < width * height * 4) return FULL_PAGE_CROP
  const threshold = opts.threshold ?? 242
  const padRatio = opts.padRatio ?? 0.025
  const stride = Math.max(1, Math.round(opts.stride ?? 4))

  let minX = width
  let minY = height
  let maxX = -1
  let maxY = -1

  for (let y = 0; y < height; y += stride) {
    const rowOff = y * width * 4
    for (let x = 0; x < width; x += stride) {
      const i = rowOff + x * 4
      // Integer luminance approximation (0.299R + 0.587G + 0.114B)
      const lum = (rgba[i]! * 77 + rgba[i + 1]! * 150 + rgba[i + 2]! * 29) >> 8
      if (lum < threshold) {
        if (x < minX) minX = x
        if (x > maxX) maxX = x
        if (y < minY) minY = y
        if (y > maxY) maxY = y
      }
    }
  }

  if (maxX <= minX || maxY <= minY) return FULL_PAGE_CROP

  const rawLeft = Math.max(0, minX / width - padRatio)
  const rawTop = Math.max(0, minY / height - padRatio)
  const rawRight = Math.min(1, (maxX + stride) / width + padRatio)
  const rawBottom = Math.min(1, (maxY + stride) / height + padRatio)

  const spanW = rawRight - rawLeft
  const spanH = rawBottom - rawTop
  // Guard against tiny dust artifacts or already edge-to-edge scans.
  if (spanW < 0.25 || spanH < 0.25) return FULL_PAGE_CROP
  if (rawLeft < 0.02 && rawTop < 0.02 && rawRight > 0.98 && rawBottom > 0.98) return FULL_PAGE_CROP

  return {
    left: Math.round(rawLeft * 1000) / 1000,
    top: Math.round(rawTop * 1000) / 1000,
    right: Math.round(rawRight * 1000) / 1000,
    bottom: Math.round(rawBottom * 1000) / 1000,
    cropped: true,
  }
}

/** Z-flow quadrant sequence for 2-column academic papers: Top-Left -> Bottom-Left -> Top-Right -> Bottom-Right. */
export function nextAcademicStep(
  page: number,
  quadrant: AcademicQuadrant,
  pageCount: number,
  dir: 1 | -1,
): { page: number; quadrant: AcademicQuadrant } | null {
  if (pageCount < 1) return null
  if (dir > 0) {
    if (quadrant < 3) return { page, quadrant: (quadrant + 1) as AcademicQuadrant }
    if (page < pageCount) return { page: page + 1, quadrant: 0 }
    return null
  }
  if (quadrant > 0) return { page, quadrant: (quadrant - 1) as AcademicQuadrant }
  if (page > 1) return { page: page - 1, quadrant: 3 }
  return null
}

export function cropAndQuadrantViewportRect(
  crop: MarginCropBox,
  academicTwoCol: boolean,
  quadrant: AcademicQuadrant,
): { left: number; top: number; right: number; bottom: number } {
  if (!academicTwoCol) {
    return { left: crop.left, top: crop.top, right: crop.right, bottom: crop.bottom }
  }
  const midX = (crop.left + crop.right) / 2
  const midY = (crop.top + crop.bottom) / 2
  const overlapX = Math.min(0.03, (crop.right - crop.left) * 0.04)
  const overlapY = Math.min(0.04, (crop.bottom - crop.top) * 0.05)
  switch (quadrant) {
    case 0:
      return { left: crop.left, top: crop.top, right: Math.min(crop.right, midX + overlapX), bottom: Math.min(crop.bottom, midY + overlapY) }
    case 1:
      return { left: crop.left, top: Math.max(crop.top, midY - overlapY), right: Math.min(crop.right, midX + overlapX), bottom: crop.bottom }
    case 2:
      return { left: Math.max(crop.left, midX - overlapX), top: crop.top, right: crop.right, bottom: Math.min(crop.bottom, midY + overlapY) }
    case 3:
      return { left: Math.max(crop.left, midX - overlapX), top: Math.max(crop.top, midY - overlapY), right: crop.right, bottom: crop.bottom }
  }
}
