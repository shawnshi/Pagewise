/**
 * Deterministic Citation Guard (R2-S3).
 * Formats retrieved evidence chunks into `[C#]` / `[P#]` allowlists, strips hallucinated
 * out-of-context citations before UI rendering, and verifies quoted spans (edit distance <= 1).
 */
import type { KnowledgeChunkHit } from './knowledgeIndex.ts'

export interface GroundedEvidenceRef {
  ref: string
  chunkId: string
  label: string
  chapter: string
  locator: string
  excerpt: string
  pageNumber?: number
}

export interface CitationVerificationResult {
  sanitizedAnswer: string
  verifiedRefs: GroundedEvidenceRef[]
  strippedRefs: string[]
}

export function formatRetrievedEvidenceBlocks(
  hits: readonly KnowledgeChunkHit[],
  maxBlocks = 6,
): GroundedEvidenceRef[] {
  return hits.slice(0, maxBlocks).map((hit, idx) => ({
    ref: hit.pageNumber > 0 && !hit.locator.startsWith('epubcfi') && !hit.locator.startsWith('spine:')
      ? `P${hit.pageNumber}`
      : `C${idx + 1}`,
    chunkId: hit.chunkId,
    label: hit.chapter || (hit.pageNumber > 0 ? `P${hit.pageNumber}` : `C${idx + 1}`),
    chapter: hit.chapter,
    locator: hit.locator,
    excerpt: hit.snippet.slice(0, 320),
    pageNumber: hit.pageNumber > 0 ? hit.pageNumber : undefined,
  }))
}

export function verifyAndSanitizeCitations(
  answerText: string,
  allowedRefs: readonly GroundedEvidenceRef[],
): CitationVerificationResult {
  const map = new Map<string, GroundedEvidenceRef>()
  for (const r of allowedRefs) map.set(r.ref.toUpperCase(), r)
  const verifiedSet = new Map<string, GroundedEvidenceRef>()
  const strippedSet = new Set<string>()

  const sanitizedAnswer = (answerText || '').replace(/\[([CP]\d+)\]/gi, (match, rawId: string) => {
    const key = rawId.toUpperCase()
    const found = map.get(key)
    if (found) {
      verifiedSet.set(key, found)
      return match
    }
    strippedSet.add(key)
    return ''
  })

  return {
    sanitizedAnswer: sanitizedAnswer.replace(/[ \t]{2,}/g, ' ').trim(),
    verifiedRefs: [...verifiedSet.values()],
    strippedRefs: [...strippedSet],
  }
}

function foldForMatch(s: string): string {
  return s.normalize('NFKC').replace(/\s+/g, '').toLowerCase()
}

function withinOneEdit(a: string, b: string): boolean {
  if (a === b) return true
  if (Math.abs(a.length - b.length) > 1) return false
  let i = 0
  let j = 0
  let edits = 0
  while (i < a.length && j < b.length) {
    if (a[i] === b[j]) { i++; j++; continue }
    edits++
    if (edits > 1) return false
    if (a.length > b.length) i++
    else if (a.length < b.length) j++
    else { i++; j++ }
  }
  return edits + (a.length - i) + (b.length - j) <= 1
}

export function verifyQuoteAnchor(sourceText: string, quote: string): boolean {
  const src = foldForMatch(sourceText || '')
  const q = foldForMatch(quote || '')
  if (!src || !q) return false
  if (src.includes(q)) return true
  if (q.length < 4 || src.length + 1 < q.length) return false
  for (const len of [q.length, q.length - 1, q.length + 1]) {
    if (len <= 0 || len > src.length) continue
    for (let i = 0; i + len <= src.length; i++) {
      if (withinOneEdit(src.slice(i, i + len), q)) return true
    }
  }
  return false
}
