/**
 * Unified local hybrid knowledge index client (R2-S3).
 * Uses Rust `knowledge_index_*` Tauri commands on Android, and mirrors the exact same
 * BM25 + CJK unigram/bigram + Int8 vector RRF + Spoiler Horizon logic in memory for Web/Node tests.
 */
import { isTauri } from '../storage/types.ts'

export interface KnowledgeChunkRecord {
  id: string
  bookId: string
  format?: string
  spineIndex: number
  blockIndex: number
  pageNumber: number
  chapter: string
  locator: string
  text: string
  charHash: string
  vectorI8?: number[]
  vectorScale?: number
}

export interface SpoilerHorizon {
  maxSpineIndex?: number
  maxBlockIndex?: number
  maxPageNumber?: number
}

export interface KnowledgeChunkHit {
  chunkId: string
  bookId: string
  chapter: string
  locator: string
  spineIndex: number
  blockIndex: number
  pageNumber: number
  snippet: string
  score: number
  matchedTerms: string[]
}

export interface KnowledgeIndexStats {
  chunkCount: number
  bookCount: number
  termCount: number
  vectorChunkCount: number
}

export interface ChunkTextInput {
  bookId: string
  format: 'epub' | 'pdf' | string
  spineIndex?: number
  pageNumber?: number
  chapter: string
  locatorBase: string
  text: string
  minChars?: number
  maxChars?: number
}

const CJK_RE = /[\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF]/

export function tokenizeHybrid(text: string): string[] {
  const tokens: string[] = []
  let asciiBuf = ''
  let prevCjk: string | null = null
  for (const ch of text) {
    if (/[A-Za-z0-9]/.test(ch)) {
      prevCjk = null
      asciiBuf += ch.toLowerCase()
    } else {
      if (asciiBuf) {
        tokens.push(asciiBuf)
        asciiBuf = ''
      }
      if (CJK_RE.test(ch)) {
        tokens.push(ch)
        if (prevCjk) tokens.push(prevCjk + ch)
        prevCjk = ch
      } else {
        prevCjk = null
      }
    }
  }
  if (asciiBuf) tokens.push(asciiBuf)
  return tokens
}

export function fastCharHash(text: string): string {
  let h = 0x811c9dc5
  for (let i = 0; i < text.length; i++) {
    h ^= text.charCodeAt(i)
    h = Math.imul(h, 0x01000193)
  }
  return (h >>> 0).toString(16).padStart(8, '0')
}

export function quantizeVectorToInt8(vec: readonly number[]): { vectorI8: number[]; vectorScale: number } {
  if (!vec.length) return { vectorI8: [], vectorScale: 1 }
  let maxAbs = 0
  for (const v of vec) {
    if (Number.isFinite(v)) {
      const a = Math.abs(v)
      if (a > maxAbs) maxAbs = a
    }
  }
  if (maxAbs <= 1e-12) return { vectorI8: vec.map(() => 0), vectorScale: 1 }
  const scale = maxAbs / 127
  const vectorI8 = vec.map(v => {
    if (!Number.isFinite(v)) return 0
    return Math.max(-127, Math.min(127, Math.round(v / scale)))
  })
  return { vectorI8, vectorScale: scale }
}

function cosineI8(a: readonly number[], b: readonly number[]): number {
  if (!a.length || a.length !== b.length) return 0
  let dot = 0
  let na = 0
  let nb = 0
  for (let i = 0; i < a.length; i++) {
    const x = a[i]!
    const y = b[i]!
    dot += x * y
    na += x * x
    nb += y * y
  }
  if (na === 0 || nb === 0) return 0
  return dot / (Math.sqrt(na) * Math.sqrt(nb))
}

export function passesSpoilerHorizon(chunk: KnowledgeChunkRecord, horizon?: SpoilerHorizon): boolean {
  if (!horizon) return true
  if (typeof horizon.maxSpineIndex === 'number') {
    if (chunk.spineIndex > horizon.maxSpineIndex) return false
    if (
      chunk.spineIndex === horizon.maxSpineIndex
      && typeof horizon.maxBlockIndex === 'number'
      && chunk.blockIndex > horizon.maxBlockIndex
    ) {
      return false
    }
  }
  if (typeof horizon.maxPageNumber === 'number' && chunk.pageNumber > horizon.maxPageNumber) {
    return false
  }
  return true
}

/**
 * Splits chapter/page text along sentence boundaries into bounded 350–600 char chunks.
 */
export function chunkTextBlocks(input: ChunkTextInput): KnowledgeChunkRecord[] {
  const maxChars = Math.max(120, Math.min(1200, input.maxChars ?? 560))
  const minChars = Math.max(40, Math.min(maxChars, input.minChars ?? 220))
  const normalized = (input.text || '').replace(/\r\n/g, '\n').replace(/[ \t]+/g, ' ').trim()
  if (!normalized) return []

  const sentences = normalized.split(/(?<=[。！？.!?\n])\s*/).filter(Boolean)
  const chunks: KnowledgeChunkRecord[] = []
  let buf = ''
  const spineIndex = input.spineIndex ?? 0
  const pageNumber = input.pageNumber ?? 0

  const flush = () => {
    const trimmed = buf.trim()
    buf = ''
    if (!trimmed) return
    const blockIndex = chunks.length
    const hash = fastCharHash(trimmed)
    const locator =
      input.format === 'pdf'
        ? (input.locatorBase || `P${pageNumber}`)
        : `${input.locatorBase || `spine:${spineIndex}`}:${blockIndex}`
    chunks.push({
      id: `${input.bookId}:${spineIndex}:${pageNumber}:${blockIndex}`,
      bookId: input.bookId,
      format: input.format,
      spineIndex,
      blockIndex,
      pageNumber,
      chapter: input.chapter.slice(0, 120),
      locator,
      text: trimmed,
      charHash: hash,
    })
  }

  for (const s of sentences) {
    if (!buf) {
      if (s.length <= maxChars) {
        buf = s
      } else {
        for (let off = 0; off < s.length; off += maxChars) {
          buf = s.slice(off, off + maxChars)
          flush()
        }
      }
      continue
    }
    if (buf.length + s.length + 1 <= maxChars) {
      buf += (buf.endsWith('\n') ? '' : ' ') + s
    } else if (buf.length >= minChars) {
      flush()
      buf = s.length <= maxChars ? s : s.slice(0, maxChars)
    } else {
      buf += ' ' + s
      flush()
    }
  }
  flush()
  return chunks
}

/**
 * Low-power battery guard for bulk background indexing.
 * Returns true when charging, battery >= 30%, or Battery API is unavailable.
 */
export async function shouldAllowBackgroundIndexing(): Promise<boolean> {
  try {
    const nav = globalThis.navigator as { getBattery?: () => Promise<{ charging: boolean; level: number }> } | undefined
    if (typeof nav?.getBattery !== 'function') return true
    const battery = await nav.getBattery()
    return battery.charging || battery.level >= 0.3
  } catch {
    return true
  }
}

export class MemoryHybridIndex {
  private readonly chunks = new Map<string, KnowledgeChunkRecord>()
  private readonly termFreqs = new Map<string, Map<string, number>>()
  private readonly docLens = new Map<string, number>()

  upsert(records: readonly KnowledgeChunkRecord[]): KnowledgeIndexStats {
    for (const r of records) {
      const tokens = tokenizeHybrid(`${r.chapter} ${r.text}`)
      const freq = new Map<string, number>()
      for (const t of tokens) freq.set(t, (freq.get(t) ?? 0) + 1)
      this.chunks.set(r.id, r)
      this.termFreqs.set(r.id, freq)
      this.docLens.set(r.id, tokens.length)
    }
    return this.stats()
  }

  deleteBook(bookId: string): number {
    let removed = 0
    for (const [id, c] of this.chunks) {
      if (c.bookId === bookId) {
        this.chunks.delete(id)
        this.termFreqs.delete(id)
        this.docLens.delete(id)
        removed++
      }
    }
    return removed
  }

  stats(): KnowledgeIndexStats {
    const books = new Set<string>()
    const terms = new Set<string>()
    let vectors = 0
    for (const c of this.chunks.values()) {
      books.add(c.bookId)
      if (c.vectorI8?.length) vectors++
    }
    for (const tf of this.termFreqs.values()) {
      for (const t of tf.keys()) terms.add(t)
    }
    return { chunkCount: this.chunks.size, bookCount: books.size, termCount: terms.size, vectorChunkCount: vectors }
  }

  search(params: {
    query: string
    bookId?: string
    horizon?: SpoilerHorizon
    queryVectorI8?: readonly number[]
    limit?: number
  }): KnowledgeChunkHit[] {
    const limit = Math.max(1, Math.min(50, params.limit ?? 8))
    const n = this.chunks.size
    if (n === 0) return []
    let totalLen = 0
    for (const len of this.docLens.values()) totalLen += len
    const avgDl = Math.max(1, totalLen / n)
    const qTerms = [...new Set(tokenizeHybrid(params.query))]
    const df = new Map<string, number>()
    for (const t of qTerms) {
      let count = 0
      for (const tf of this.termFreqs.values()) if (tf.has(t)) count++
      df.set(t, count)
    }

    const k1 = 1.5
    const b = 0.75
    const bm25List: Array<{ id: string; score: number; matched: string[] }> = []
    const vecList: Array<{ id: string; score: number }> = []

    for (const [id, chunk] of this.chunks) {
      if (params.bookId && chunk.bookId !== params.bookId) continue
      if (!passesSpoilerHorizon(chunk, params.horizon)) continue

      const tfMap = this.termFreqs.get(id)!
      const dl = this.docLens.get(id) ?? 1
      let score = 0
      const matched: string[] = []
      for (const term of qTerms) {
        const tf = tfMap.get(term) ?? 0
        if (!tf) continue
        const termDf = df.get(term) ?? 0
        const idf = Math.max(0, Math.log((n - termDf + 0.5) / (termDf + 0.5) + 1))
        score += idf * ((tf * (k1 + 1)) / (tf + k1 * (1 - b + b * (dl / avgDl))))
        matched.push(term)
      }
      if (score > 0) bm25List.push({ id, score, matched })

      if (params.queryVectorI8?.length && chunk.vectorI8?.length) {
        const sim = cosineI8(params.queryVectorI8, chunk.vectorI8)
        if (sim > 0) vecList.push({ id, score: sim })
      }
    }

    bm25List.sort((a, b) => b.score - a.score)
    const matchedById = new Map(bm25List.map(x => [x.id, x.matched]))

    let ranked: Array<{ id: string; score: number }>
    if (params.queryVectorI8?.length) {
      vecList.sort((a, b) => b.score - a.score)
      const rrf = new Map<string, number>()
      bm25List.forEach((x, idx) => rrf.set(x.id, (rrf.get(x.id) ?? 0) + 1 / (60 + idx + 1)))
      vecList.forEach((x, idx) => rrf.set(x.id, (rrf.get(x.id) ?? 0) + 1 / (60 + idx + 1)))
      ranked = [...rrf.entries()].map(([id, score]) => ({ id, score })).sort((a, b) => b.score - a.score)
    } else {
      ranked = bm25List.map(x => ({ id: x.id, score: x.score }))
    }

    return ranked.slice(0, limit).map(({ id, score }) => {
      const c = this.chunks.get(id)!
      const compact = c.text.replace(/\s+/g, ' ').trim()
      return {
        chunkId: c.id,
        bookId: c.bookId,
        chapter: c.chapter,
        locator: c.locator,
        spineIndex: c.spineIndex,
        blockIndex: c.blockIndex,
        pageNumber: c.pageNumber,
        snippet: compact.length > 160 ? compact.slice(0, 160) + '…' : compact,
        score,
        matchedTerms: matchedById.get(id) ?? [],
      }
    })
  }
}

const memoryFallback = new MemoryHybridIndex()

export const knowledgeIndex = {
  async upsert(chunks: readonly KnowledgeChunkRecord[]): Promise<KnowledgeIndexStats> {
    if (!chunks.length) return this.stats()
    if (isTauri()) {
      try {
        const { invoke } = await import('@tauri-apps/api/core')
        return await invoke<KnowledgeIndexStats>('knowledge_index_upsert', { chunks })
      } catch {
        // Fallback to in-memory mirror
      }
    }
    return memoryFallback.upsert(chunks)
  },

  async search(params: {
    query: string
    bookId?: string
    horizon?: SpoilerHorizon
    queryVectorI8?: readonly number[]
    limit?: number
  }): Promise<KnowledgeChunkHit[]> {
    if (!params.query.trim()) return []
    if (isTauri()) {
      try {
        const { invoke } = await import('@tauri-apps/api/core')
        return await invoke<KnowledgeChunkHit[]>('knowledge_index_search', { input: params })
      } catch {
        // Fallback to in-memory mirror
      }
    }
    return memoryFallback.search(params)
  },

  async stats(): Promise<KnowledgeIndexStats> {
    if (isTauri()) {
      try {
        const { invoke } = await import('@tauri-apps/api/core')
        return await invoke<KnowledgeIndexStats>('knowledge_index_stats')
      } catch {
        // Fallback to in-memory mirror
      }
    }
    return memoryFallback.stats()
  },

  async deleteBook(bookId: string): Promise<number> {
    if (isTauri()) {
      try {
        const { invoke } = await import('@tauri-apps/api/core')
        return await invoke<number>('knowledge_index_delete_book', { bookId })
      } catch {
        // Fallback to in-memory mirror
      }
    }
    return memoryFallback.deleteBook(bookId)
  },
}
