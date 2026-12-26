/**
 * Shared E-Ink EPD overlay lifecycle coordinator (R1-S2).
 * Extracted from ReaderView & PdfReaderView to standardize zero-ghost overlay closes,
 * rect-scoped pulses, and unmount fast-mode cleanup.
 */
import { onBeforeUnmount } from 'vue'
import { onyxEpd } from '../services/onyxEpd'

export function useEpdLifecycleCoordinator(isEinkActive: () => boolean) {
  function afterOverlayClose(mode: 'regal' | 'gc' | 'gu' = 'regal', delayMs = 32) {
    if (!isEinkActive()) return
    onyxEpd.repaintAfterOverlayClose(mode, delayMs)
  }

  function pulseElementRect(el: Element | null | undefined, mode: 'du' | 'a2' = 'a2') {
    if (!isEinkActive() || !el) return
    onyxEpd.pulsePressRect(el, mode)
  }

  function forceRegalRepaint() {
    if (!isEinkActive()) return
    onyxEpd.repaint('regal')
  }

  onBeforeUnmount(() => {
    if (isEinkActive()) {
      onyxEpd.exitFastModeNow()
    }
  })

  return {
    afterOverlayClose,
    pulseElementRect,
    forceRegalRepaint,
  }
}
