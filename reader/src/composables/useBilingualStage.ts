/**
 * Unified bilingual reading stage controller (D4).
 * Wires `computeEffectiveBilingualMode` from `stores/layout.ts` so viewports with
 * >= 132mm remaining width display side-by-side panes, while narrower viewports
 * automatically fold to stacked layout.
 */
import { computed, type Ref } from 'vue'
import {
  COMPANION_SPLIT_OCCUPIED_RATIO,
  computeEffectiveBilingualMode,
  computeRemainingWidthMm,
  mmPerCssPx,
  type BilingualLayoutMode,
} from '../stores/layout'

export function useBilingualStage(
  viewportWidthPx: Ref<number>,
  requestedMode: Ref<BilingualLayoutMode>,
  isCompanionSplitOpen: Ref<boolean>,
) {
  const remainingWidthMm = computed(() =>
    computeRemainingWidthMm(
      viewportWidthPx.value,
      isCompanionSplitOpen.value ? COMPANION_SPLIT_OCCUPIED_RATIO : 0,
      mmPerCssPx.value,
    ),
  )
  const effectiveMode = computed<BilingualLayoutMode>(() =>
    computeEffectiveBilingualMode(
      requestedMode.value,
      isCompanionSplitOpen.value,
      viewportWidthPx.value,
      mmPerCssPx.value,
    ),
  )
  const isSideBySide = computed(() => effectiveMode.value === 'side-by-side')
  const isSqueezed = computed(() => requestedMode.value === 'side-by-side' && effectiveMode.value === 'stacked')

  return {
    remainingWidthMm,
    effectiveMode,
    isSideBySide,
    isSqueezed,
  }
}
