/**
 * Predictive prefetch & 7-day contextual catch-up policy (R2-S3).
 */

export const CATCHUP_IDLE_DAYS = 7
export const DWELL_PREFETCH_MS = 45_000
const DAY_MS = 86_400_000

export interface CatchUpBannerDecision {
  show: boolean
  idleDays: number
}

export function shouldShowCatchUpBanner(
  book: { lastReadAt?: number | null; progress?: number | null } | null | undefined,
  nowMs = Date.now(),
): CatchUpBannerDecision {
  if (!book || typeof book.lastReadAt !== 'number' || book.lastReadAt <= 0) {
    return { show: false, idleDays: 0 }
  }
  const progress = typeof book.progress === 'number' ? book.progress : 0
  if (progress < 0.05 || progress > 0.95) {
    return { show: false, idleDays: 0 }
  }
  const idleDays = Math.floor((nowMs - book.lastReadAt) / DAY_MS)
  return { show: idleDays >= CATCHUP_IDLE_DAYS, idleDays: Math.max(0, idleDays) }
}

export interface DwellPrefetchController {
  notifyLocationChange(key: string): void
  cancel(): void
  dispose(): void
}

export function createDwellPrefetchController(options: {
  dwellMs?: number
  canPrefetch: () => boolean
  onPrefetch: (locationKey: string) => void | Promise<void>
}): DwellPrefetchController {
  const dwellMs = Math.max(10, Math.round(options.dwellMs ?? DWELL_PREFETCH_MS))
  let timer: ReturnType<typeof setTimeout> | null = null
  let activeKey = ''
  let disposed = false
  const prefetched = new Set<string>()

  const cancel = () => {
    if (timer !== null) {
      clearTimeout(timer)
      timer = null
    }
  }

  return {
    notifyLocationChange(key: string) {
      if (disposed || !key) return
      if (key === activeKey) return
      cancel()
      activeKey = key
      if (prefetched.has(key) || !options.canPrefetch()) return
      timer = setTimeout(() => {
        timer = null
        if (disposed || activeKey !== key || !options.canPrefetch()) return
        prefetched.add(key)
        void options.onPrefetch(key)
      }, dwellMs)
    },
    cancel,
    dispose() {
      disposed = true
      cancel()
    },
  }
}
