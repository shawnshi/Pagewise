import { ref } from 'vue'

/** Physical calibration constants (Spec v2.1 §2.1 & §2.2). */
export const DEFAULT_MM_PER_CSS_PX = 0.16933 // 300 PPI @ DPR 2.0
export const DUAL_COLUMN_MIN_WIDTH_MM = 132.0
export const SINGLE_COLUMN_MIN_WIDTH_MM = 58.0
export const COMPANION_SPLIT_OCCUPIED_RATIO = 0.42
export const HIT_TARGET_MIN_MM = 8.0
export const HIT_GAP_MIN_MM = 1.35

export type BilingualLayoutMode = 'side-by-side' | 'stacked'

export const mmPerCssPx = ref(DEFAULT_MM_PER_CSS_PX)
export const suspendedDualColumn = ref(false)

/**
 * Compute remaining reading container physical width in mm after deducting any docked split pane.
 */
export function computeRemainingWidthMm(
  viewportCssPx: number,
  splitOccupiedRatio: number,
  mmRatio: number = DEFAULT_MM_PER_CSS_PX,
): number {
  const safeViewport = Number.isFinite(viewportCssPx) && viewportCssPx > 0 ? viewportCssPx : 0
  const safeOccupied = Number.isFinite(splitOccupiedRatio) ? Math.max(0, Math.min(0.8, splitOccupiedRatio)) : 0
  const safeRatio = Number.isFinite(mmRatio) && mmRatio > 0 ? mmRatio : DEFAULT_MM_PER_CSS_PX
  return safeViewport * (1 - safeOccupied) * safeRatio
}

/**
 * Tier-3 composite split-screen squeeze guard (Spec v2.1 §2.2 / GAP-05).
 * Automatically downgrades side-by-side bilingual layout to stacked when remaining width < 132 mm.
 */
export function computeEffectiveBilingualMode(
  userMode: BilingualLayoutMode,
  isCompanionSplitOpen: boolean,
  viewportCssPx: number,
  mmRatio: number = DEFAULT_MM_PER_CSS_PX,
): BilingualLayoutMode {
  if (userMode !== 'side-by-side') return 'stacked'
  const occupied = isCompanionSplitOpen ? COMPANION_SPLIT_OCCUPIED_RATIO : 0
  const remainingWidthMm = computeRemainingWidthMm(viewportCssPx, occupied, mmRatio)
  return remainingWidthMm < DUAL_COLUMN_MIN_WIDTH_MM ? 'stacked' : 'side-by-side'
}

/**
 * Derive mm-per-CSS-px from an optional ruler calibration object ({ pxPerMm }).
 */
export function resolveMmPerCssPx(calibration?: { pxPerMm?: number; mmPerCssPx?: number } | null): number {
  if (calibration && Number.isFinite(calibration.mmPerCssPx) && (calibration.mmPerCssPx as number) > 0) {
    return clampMmPerCssPx(calibration.mmPerCssPx as number)
  }
  if (calibration && Number.isFinite(calibration.pxPerMm) && (calibration.pxPerMm as number) > 0) {
    return clampMmPerCssPx(1 / (calibration.pxPerMm as number))
  }
  return DEFAULT_MM_PER_CSS_PX
}

function clampMmPerCssPx(val: number): number {
  return Math.max(0.05, Math.min(0.6, val))
}

/**
 * Push --mm-per-css-px (and derived hit target variables via CSS) to document root immediately.
 */
export function syncPhysicalViewportVars(
  calibration?: { pxPerMm?: number; mmPerCssPx?: number } | null,
  doc: Document | undefined = typeof document !== 'undefined' ? document : undefined,
): number {
  const ratio = resolveMmPerCssPx(calibration)
  mmPerCssPx.value = ratio
  if (doc?.documentElement?.style) {
    doc.documentElement.style.setProperty('--mm-per-css-px', ratio.toFixed(5))
  }
  return ratio
}
