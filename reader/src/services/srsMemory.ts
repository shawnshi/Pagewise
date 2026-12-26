/**
 * FSRS-lite Spaced Repetition & Daily 3-Card Marginalia Recall service (R4-S3).
 *
 * Uses native SQLite `srs_cards` table via `native_library_command` (`srsCardListDue`,
 * `srsCardUpsert`, `srsCardReview`, `srsCardDelete`) on Android, with a localStorage fallback.
 */
import { isTauri } from '../storage/types.ts'

export type SrsRating = 1 | 2 | 3 | 4

export interface SrsCard {
  id: string
  bookId: string
  bookTitle?: string
  front: string
  back: string
  locator: string
  stability: number
  difficulty: number
  reps: number
  lapses: number
  dueAt: number
  lastReviewAt: number
  updatedAt: number
}

export interface SrsReviewResult {
  card: SrsCard
  intervalDays: number
}

export interface SrsAnnotationLike {
  id: string
  bookId: string
  text?: string
  note?: string
  cfi?: string
}

export interface SrsArtifactLike {
  id: string
  bookId: string
  title?: string
  bodyMarkdown?: string
}

const DAY_MS = 86_400_000
const LOCAL_KEY = 'pagewise-srs-cards-v1'

function clamp(v: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, v))
}

/**
 * Pure FSRS-lite scheduler guaranteeing strict interval monotonicity:
 * interval(rating=1) < interval(rating=2) < interval(rating=3) < interval(rating=4)
 */
export function scheduleFsrsReview(
  card: SrsCard,
  rating: SrsRating,
  nowMs = Date.now(),
): SrsReviewResult {
  const s = Math.max(0.25, Number.isFinite(card.stability) ? card.stability : 1.0)
  const d = clamp(Number.isFinite(card.difficulty) ? card.difficulty : 5.0, 1.0, 10.0)
  const reps = Math.max(0, Math.floor(card.reps || 0))
  const lapses = Math.max(0, Math.floor(card.lapses || 0))

  const hardStability = Math.max(1.0, s * 1.2)
  const hardInterval = Math.max(1, Math.round(hardStability))
  const baseGood = reps === 0 ? Math.max(2.0, s * 2.0) : Math.max(2.0, s * Math.max(1.4, 2.5 - 0.12 * d))
  const goodInterval = Math.max(hardInterval + 1, Math.round(baseGood))
  const baseEasy = Math.max(4.0, s * Math.max(2.0, 3.4 - 0.12 * d))
  const easyInterval = Math.max(goodInterval + 1, Math.round(baseEasy))

  let nextStability = s
  let nextDifficulty = d
  let nextReps = reps
  let nextLapses = lapses
  let intervalDays = 0.25

  if (rating === 1) {
    nextLapses = lapses + 1
    nextReps = 0
    nextDifficulty = clamp(d + 1.2, 1.0, 10.0)
    nextStability = Math.max(0.25, s * 0.4)
    intervalDays = 0.25
  } else if (rating === 2) {
    nextReps = reps + 1
    nextDifficulty = clamp(d + 0.4, 1.0, 10.0)
    nextStability = hardStability
    intervalDays = hardInterval
  } else if (rating === 3) {
    nextReps = reps + 1
    nextDifficulty = clamp(d - 0.1, 1.0, 10.0)
    intervalDays = goodInterval
    nextStability = Math.max(baseGood, goodInterval)
  } else {
    nextReps = reps + 1
    nextDifficulty = clamp(d - 0.6, 1.0, 10.0)
    intervalDays = easyInterval
    nextStability = Math.max(baseEasy, easyInterval)
  }

  return {
    intervalDays,
    card: {
      ...card,
      stability: Math.round(nextStability * 100) / 100,
      difficulty: Math.round(nextDifficulty * 100) / 100,
      reps: nextReps,
      lapses: nextLapses,
      dueAt: nowMs + Math.round(intervalDays * DAY_MS),
      lastReviewAt: nowMs,
      updatedAt: nowMs,
    },
  }
}

export function extractSrsCardsFromAnnotationsAndArtifacts(
  book: { id: string; title: string },
  annotations: readonly SrsAnnotationLike[],
  artifacts: readonly SrsArtifactLike[] = [],
  nowMs = Date.now(),
): SrsCard[] {
  const cards: SrsCard[] = []
  for (const ann of annotations) {
    const front = (ann.text || ann.note || '').trim()
    if (!front) continue
    const back = ann.text && ann.note?.trim()
      ? ann.note.trim()
      : '回溯原文上下文，尝试用一句话复述核心论据。'
    cards.push({
      id: `ann:${ann.id}`,
      bookId: book.id,
      bookTitle: book.title,
      front: front.slice(0, 600),
      back: back.slice(0, 800),
      locator: ann.cfi || '',
      stability: 1.0,
      difficulty: 5.0,
      reps: 0,
      lapses: 0,
      dueAt: nowMs,
      lastReviewAt: 0,
      updatedAt: nowMs,
    })
  }
  for (const art of artifacts) {
    const body = (art.bodyMarkdown || '').trim()
    if (!body) continue
    cards.push({
      id: `art:${art.id}`,
      bookId: book.id,
      bookTitle: book.title,
      front: (art.title?.trim() || `${book.title} · 知识点回顾`).slice(0, 300),
      back: body.slice(0, 900),
      locator: '',
      stability: 1.0,
      difficulty: 5.0,
      reps: 0,
      lapses: 0,
      dueAt: nowMs,
      lastReviewAt: 0,
      updatedAt: nowMs,
    })
  }
  return cards
}

export function getDailyRecallBatch(
  cards: readonly SrsCard[],
  limit = 3,
  nowMs = Date.now(),
): SrsCard[] {
  return cards
    .filter(c => c.dueAt <= nowMs)
    .sort((a, b) => a.dueAt - b.dueAt)
    .slice(0, Math.max(1, limit))
}

function readLocal(): SrsCard[] {
  try {
    const raw = localStorage.getItem(LOCAL_KEY)
    const parsed = raw ? JSON.parse(raw) : []
    return Array.isArray(parsed) ? parsed : []
  } catch {
    return []
  }
}

function writeLocal(items: SrsCard[]) {
  try {
    localStorage.setItem(LOCAL_KEY, JSON.stringify(items.slice(0, 1000)))
  } catch {
    // Ignore storage quota errors
  }
}

export async function listDueSrsCards(params?: {
  bookId?: string
  limit?: number
  nowMs?: number
}): Promise<{ totalDue: number; cards: SrsCard[] }> {
  const nowMs = params?.nowMs ?? Date.now()
  const limit = params?.limit ?? 20
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      const res = await invoke<string>('native_library_command', {
        command: 'srsCardListDue',
        payload: JSON.stringify({ bookId: params?.bookId ?? '', limit, nowMs, seedIfEmpty: true }),
      })
      const parsed = JSON.parse(res)
      if (Array.isArray(parsed?.cards)) {
        return {
          totalDue: Number(parsed.totalDue ?? parsed.cards.length),
          cards: parsed.cards as SrsCard[],
        }
      }
    } catch {
      // Fallback to localStorage
    }
  }
  const all = readLocal().filter(c => (!params?.bookId || c.bookId === params.bookId) && c.dueAt <= nowMs)
  all.sort((a, b) => a.dueAt - b.dueAt)
  return { totalDue: all.length, cards: all.slice(0, limit) }
}

export async function upsertSrsCard(card: SrsCard): Promise<void> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      await invoke('native_library_command', {
        command: 'srsCardUpsert',
        payload: JSON.stringify(card),
      })
    } catch {
      // Fallback to local mirror
    }
  }
  const list = readLocal().filter(c => c.id !== card.id)
  list.push(card)
  writeLocal(list)
}

export async function reviewSrsCard(cardId: string, rating: SrsRating, nowMs = Date.now()): Promise<SrsCard | null> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      const res = await invoke<string>('native_library_command', {
        command: 'srsCardReview',
        payload: JSON.stringify({ id: cardId, rating, nowMs }),
      })
      const parsed = JSON.parse(res)
      if (parsed?.card) return parsed.card as SrsCard
    } catch {
      // Fallback to local mirror
    }
  }
  const list = readLocal()
  const idx = list.findIndex(c => c.id === cardId)
  if (idx === -1) return null
  const updated = scheduleFsrsReview(list[idx]!, rating, nowMs).card
  list[idx] = updated
  writeLocal(list)
  return updated
}

export async function deleteSrsCard(cardId: string): Promise<void> {
  if (isTauri()) {
    try {
      const { invoke } = await import('@tauri-apps/api/core')
      await invoke('native_library_command', {
        command: 'srsCardDelete',
        payload: JSON.stringify({ id: cardId }),
      })
    } catch {
      // Fallback to local mirror
    }
  }
  writeLocal(readLocal().filter(c => c.id !== cardId))
}
