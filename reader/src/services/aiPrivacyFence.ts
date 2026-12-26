/**
 * Four-tier per-book AI data transmission privacy fence (R1-S1).
 *
 * - L0: Air-gapped offline (no AI transmission permitted)
 * - L1: Metadata & user annotations only
 * - L2: On-demand excerpt / single page / selection (default)
 * - L3: Proactive full-book companion & background prefetch
 */

export type BookAiPrivacyLevel = 'L0' | 'L1' | 'L2' | 'L3'
export type AiTransmissionScope = 'metadata_notes' | 'excerpt' | 'proactive'

export const DEFAULT_BOOK_AI_PRIVACY: BookAiPrivacyLevel = 'L2'

const PRIVACY_LEVELS: readonly BookAiPrivacyLevel[] = ['L0', 'L1', 'L2', 'L3']

export interface PrivacyFencePrefs {
  aiPrivacyDefault?: unknown
  aiPrivacyPerBook?: Record<string, unknown> | null
}

export class AiPrivacyFenceError extends Error {
  readonly code = 'privacy_fence_blocked' as const
  readonly level: BookAiPrivacyLevel
  readonly scope: AiTransmissionScope

  constructor(level: BookAiPrivacyLevel, scope: AiTransmissionScope) {
    super(`AI transmission blocked by privacy fence (${level} forbids ${scope})`)
    this.name = 'AiPrivacyFenceError'
    this.level = level
    this.scope = scope
  }
}

export function normalizePrivacyLevel(value: unknown, fallback: BookAiPrivacyLevel = DEFAULT_BOOK_AI_PRIVACY): BookAiPrivacyLevel {
  if (typeof value === 'string' && (PRIVACY_LEVELS as readonly string[]).includes(value)) {
    return value as BookAiPrivacyLevel
  }
  return fallback
}

export function normalizePerBookPrivacyMap(raw: unknown): Record<string, BookAiPrivacyLevel> {
  const out: Record<string, BookAiPrivacyLevel> = {}
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return out
  for (const [bookId, value] of Object.entries(raw)) {
    if (!bookId || typeof value !== 'string') continue
    if ((PRIVACY_LEVELS as readonly string[]).includes(value)) {
      out[bookId] = value as BookAiPrivacyLevel
    }
  }
  return out
}

export function effectiveBookPrivacyLevel(
  prefs: PrivacyFencePrefs | null | undefined,
  bookId?: string | null,
): BookAiPrivacyLevel {
  const base = normalizePrivacyLevel(prefs?.aiPrivacyDefault, DEFAULT_BOOK_AI_PRIVACY)
  if (!bookId || !prefs?.aiPrivacyPerBook || typeof prefs.aiPrivacyPerBook !== 'object') {
    return base
  }
  if (Object.hasOwn(prefs.aiPrivacyPerBook, bookId)) {
    return normalizePrivacyLevel(prefs.aiPrivacyPerBook[bookId], base)
  }
  return base
}

export function canTransmitAiScope(level: BookAiPrivacyLevel, scope: AiTransmissionScope): boolean {
  switch (level) {
    case 'L0':
      return false
    case 'L1':
      return scope === 'metadata_notes'
    case 'L2':
      return scope === 'metadata_notes' || scope === 'excerpt'
    case 'L3':
      return true
  }
}

export function assertAiTransmissionAllowed(
  prefs: PrivacyFencePrefs | null | undefined,
  bookId: string | null | undefined,
  scope: AiTransmissionScope,
): BookAiPrivacyLevel {
  const level = effectiveBookPrivacyLevel(prefs, bookId)
  if (!canTransmitAiScope(level, scope)) {
    throw new AiPrivacyFenceError(level, scope)
  }
  return level
}

export function privacyLevelLabel(level: BookAiPrivacyLevel, language: 'zh' | 'en' = 'zh'): string {
  const labels: Record<BookAiPrivacyLevel, readonly [string, string]> = {
    L0: ['L0 纯离线', 'L0 Air-gapped'],
    L1: ['L1 仅元数据与笔记', 'L1 Metadata & notes'],
    L2: ['L2 按需选区/单页', 'L2 On-demand excerpt'],
    L3: ['L3 全书受控伴读', 'L3 Full companion'],
  }
  return labels[level][language === 'en' ? 1 : 0]
}
