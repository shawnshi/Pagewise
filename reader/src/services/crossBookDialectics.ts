/**
 * Cross-book full-index dialectical matrix & Socratic sparring service (R4-S1).
 *
 * Retrieves actual indexed passages from `knowledgeIndex` (falling back to annotations
 * when fewer than 2 books have indexed chunks), strictly filters out L0 air-gapped books
 * before any prompt construction, and sanitizes every returned `bookId` and `evidenceRef`
 * against the retrieved allowlist (0% hallucinated references).
 */
import { canTransmitAiScope, type BookAiPrivacyLevel } from './aiPrivacyFence.ts'

export interface CrossBookBookRef {
  id: string
  title: string
  author?: string
}

export interface CrossBookAnnotationLike {
  id?: string
  bookId?: string
  text?: string
  note?: string
  cfi?: string
}

export interface CrossBookSearchHitLike {
  chunkId: string
  bookId: string
  chapter: string
  locator: string
  snippet: string
  score: number
}

export interface CrossBookEvidenceItem {
  refId: string
  bookId: string
  bookTitle: string
  chapter: string
  locator: string
  excerpt: string
  score: number
}

export interface DialecticalPosition {
  bookId: string
  bookTitle: string
  stance: string
  evidenceRefs: string[]
}

export interface DialecticalTension {
  dimension: string
  positions: DialecticalPosition[]
}

export interface CrossBookDialecticalMatrix {
  ok: true
  mode: 'ai' | 'local'
  topic: string
  consensus: string[]
  tensions: DialecticalTension[]
  openQuestions: string[]
  evidence: CrossBookEvidenceItem[]
}

export interface DialecticsRuntimeDeps {
  searchFn?: (topic: string, limit: number) => Promise<CrossBookSearchHitLike[]>
  isAiConfigured?: () => boolean
  callAi?: (prompt: string, systemPrompt: string, signal?: AbortSignal) => Promise<string>
}

export interface CollectEvidenceParams {
  topic: string
  booksById: ReadonlyMap<string, CrossBookBookRef> | Record<string, CrossBookBookRef>
  allowedBookIds: ReadonlySet<string>
  searchFn: (topic: string, limit: number) => Promise<CrossBookSearchHitLike[]>
  fallbackAnnotationsByBook?: ReadonlyMap<string, readonly CrossBookAnnotationLike[]> | Record<string, readonly CrossBookAnnotationLike[]>
  maxBooks?: number
  maxPerBook?: number
}

function getBook(booksById: CollectEvidenceParams['booksById'], id: string): CrossBookBookRef | undefined {
  if (booksById instanceof Map) return booksById.get(id)
  return (booksById as Record<string, CrossBookBookRef>)[id]
}

function getAnnotations(
  map: CollectEvidenceParams['fallbackAnnotationsByBook'],
  id: string,
): readonly CrossBookAnnotationLike[] {
  if (!map) return []
  if (map instanceof Map) return map.get(id) ?? []
  return (map as Record<string, readonly CrossBookAnnotationLike[]>)[id] ?? []
}

function cleanExcerpt(text: string, maxLen = 220): string {
  const normalized = (text || '').replace(/\0/g, '').replace(/\s+/g, ' ').trim()
  return normalized.length > maxLen ? normalized.slice(0, maxLen) + '…' : normalized
}

function topicTerms(topic: string): string[] {
  const trimmed = topic.trim().toLowerCase()
  if (!trimmed) return []
  const parts = trimmed.split(/[\s,，;；/、]+/).filter(Boolean)
  const terms = new Set<string>(parts)
  if (trimmed.length >= 2) terms.add(trimmed)
  // Include 2-char CJK bigrams for annotation fallback matching
  for (const part of parts) {
    if (/[\u4e00-\u9fff]{2,}/.test(part)) {
      for (let i = 0; i < part.length - 1; i++) {
        terms.add(part.slice(i, i + 2))
      }
    }
  }
  return [...terms]
}

export async function collectCrossBookEvidence(params: CollectEvidenceParams): Promise<CrossBookEvidenceItem[]> {
  const maxBooks = Math.max(1, Math.min(8, params.maxBooks ?? 5))
  const maxPerBook = Math.max(1, Math.min(6, params.maxPerBook ?? 3))
  const rawHits = await params.searchFn(params.topic, 24)

  const grouped = new Map<string, CrossBookSearchHitLike[]>()
  for (const hit of rawHits) {
    if (!hit || !hit.bookId || !params.allowedBookIds.has(hit.bookId)) continue
    const book = getBook(params.booksById, hit.bookId)
    if (!book) continue
    const snippet = cleanExcerpt(hit.snippet)
    if (!snippet) continue
    let list = grouped.get(hit.bookId)
    if (!list) {
      if (grouped.size >= maxBooks) continue
      list = []
      grouped.set(hit.bookId, list)
    }
    if (list.length < maxPerBook) {
      list.push({ ...hit, snippet })
    }
  }

  // Fallback to matching annotations from allowed books if fewer than 2 books matched indexed chunks
  if (grouped.size < 2 && params.fallbackAnnotationsByBook) {
    const terms = topicTerms(params.topic)
    const entries: Array<[string, CrossBookSearchHitLike[]]> = []
    for (const bookId of params.allowedBookIds) {
      if (grouped.has(bookId)) continue
      const book = getBook(params.booksById, bookId)
      if (!book) continue
      const anns = getAnnotations(params.fallbackAnnotationsByBook, bookId)
      if (!anns.length) continue
      const matched: CrossBookSearchHitLike[] = []
      for (let i = 0; i < anns.length; i++) {
        const ann = anns[i]!
        const body = cleanExcerpt(`${ann.text ?? ''} ${ann.note ?? ''}`.trim())
        if (!body) continue
        const lower = body.toLowerCase()
        const score = terms.reduce((acc, t) => acc + (lower.includes(t) ? 1 : 0), 0)
        if (score > 0 || !terms.length) {
          matched.push({
            chunkId: ann.id || `ann-${bookId}-${i}`,
            bookId,
            chapter: '批注',
            locator: ann.cfi || '',
            snippet: body,
            score: Math.max(0.1, score),
          })
        }
      }
      matched.sort((a, b) => b.score - a.score)
      if (matched.length) {
        entries.push([bookId, matched.slice(0, maxPerBook)])
      }
    }
    entries.sort((a, b) => (b[1][0]?.score ?? 0) - (a[1][0]?.score ?? 0))
    for (const [bookId, hits] of entries) {
      if (grouped.size >= maxBooks) break
      grouped.set(bookId, hits)
    }
  }

  const evidence: CrossBookEvidenceItem[] = []
  let idx = 1
  for (const [bookId, hits] of grouped.entries()) {
    const book = getBook(params.booksById, bookId)
    if (!book) continue
    for (const h of hits) {
      evidence.push({
        refId: `C${idx++}`,
        bookId,
        bookTitle: book.title || bookId,
        chapter: h.chapter || '',
        locator: h.locator || '',
        excerpt: h.snippet,
        score: Number.isFinite(h.score) ? h.score : 0,
      })
    }
  }
  return evidence
}

function extractJsonRecord(raw: string): Record<string, unknown> | null {
  const cleaned = (raw || '').replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/i, '').trim()
  const start = cleaned.indexOf('{')
  const end = cleaned.lastIndexOf('}')
  if (start === -1 || end <= start) return null
  try {
    const parsed = JSON.parse(cleaned.slice(start, end + 1))
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null
  } catch {
    return null
  }
}

function sanitizeStringList(value: unknown, maxItems = 6): string[] {
  if (!Array.isArray(value)) return []
  return value
    .filter((item): item is string => typeof item === 'string' && item.trim().length > 0)
    .map(item => cleanExcerpt(item, 240))
    .slice(0, maxItems)
}

/**
 * Strictly filters AI-generated dialectical matrix entries against retrieved evidence allowlists.
 * Drops any unknown `evidenceRef`, unknown `bookId`, or position with zero valid refs.
 */
export function sanitizeDialecticalMatrix(
  raw: Record<string, unknown> | null | undefined,
  evidence: readonly CrossBookEvidenceItem[],
): { consensus: string[]; tensions: DialecticalTension[]; openQuestions: string[] } {
  if (!raw || !evidence.length) {
    return { consensus: [], tensions: [], openQuestions: [] }
  }
  const refMap = new Map(evidence.map(e => [e.refId, e]))
  const knownBookIds = new Set(evidence.map(e => e.bookId))

  const consensus = sanitizeStringList(raw.consensus, 6)
  const openQuestions = sanitizeStringList(raw.openQuestions, 6)
  const tensions: DialecticalTension[] = []

  if (Array.isArray(raw.tensions)) {
    for (const item of raw.tensions) {
      if (!item || typeof item !== 'object' || Array.isArray(item)) continue
      const t = item as Record<string, unknown>
      const dimension = typeof t.dimension === 'string' ? cleanExcerpt(t.dimension, 120) : ''
      if (!dimension || !Array.isArray(t.positions)) continue
      const positions: DialecticalPosition[] = []
      for (const posRaw of t.positions) {
        if (!posRaw || typeof posRaw !== 'object' || Array.isArray(posRaw)) continue
        const p = posRaw as Record<string, unknown>
        const stance = typeof p.stance === 'string' ? cleanExcerpt(p.stance, 260) : ''
        if (!stance) continue
        const refs = Array.isArray(p.evidenceRefs)
          ? [...new Set(p.evidenceRefs.filter((r): r is string => typeof r === 'string' && refMap.has(r)))]
          : []
        if (!refs.length) continue
        const requestedBookId = typeof p.bookId === 'string' ? p.bookId : ''
        if (requestedBookId && !knownBookIds.has(requestedBookId)) {
          // Reject hallucinated bookId even if a ref was attached
          continue
        }
        const canonicalRef = refMap.get(refs[0]!)!
        const finalBookId = requestedBookId || canonicalRef.bookId
        const scopedRefs = refs.filter(r => refMap.get(r)?.bookId === finalBookId)
        if (!scopedRefs.length) continue
        positions.push({
          bookId: finalBookId,
          bookTitle: refMap.get(scopedRefs[0]!)!.bookTitle,
          stance,
          evidenceRefs: scopedRefs,
        })
      }
      if (positions.length) {
        tensions.push({ dimension, positions })
      }
    }
  }

  return { consensus, tensions, openQuestions }
}

function buildLocalFallbackMatrix(topic: string, evidence: readonly CrossBookEvidenceItem[]): CrossBookDialecticalMatrix {
  if (!evidence.length) {
    return {
      ok: true,
      mode: 'local',
      topic,
      consensus: [],
      tensions: [],
      openQuestions: [`暂未在已授权（L1+）且已索引的书目中找到与“${topic}”直接匹配的段落。`],
      evidence: [],
    }
  }
  const byBook = new Map<string, CrossBookEvidenceItem[]>()
  for (const item of evidence) {
    const arr = byBook.get(item.bookId) ?? []
    arr.push(item)
    byBook.set(item.bookId, arr)
  }
  const positions: DialecticalPosition[] = []
  for (const [bookId, items] of byBook.entries()) {
    const top = items[0]!
    positions.push({
      bookId,
      bookTitle: top.bookTitle,
      stance: top.excerpt,
      evidenceRefs: items.map(x => x.refId),
    })
  }
  const consensus =
    byBook.size >= 2
      ? [`围绕“${topic}”，共有 ${byBook.size} 本已授权书目提供 ${evidence.length} 条可核验原文摘录，可直接点击引用坐标回溯原文。`]
      : [`目前仅 1 本书目（《${positions[0]?.bookTitle ?? ''}》）命中“${topic}”，建议继续阅读或导入相关书籍形成跨书对照。`]
  const tensions: DialecticalTension[] = positions.length
    ? [{ dimension: `核心论述对照 · ${topic}`, positions }]
    : []
  const openQuestions = [
    `这些书目在“${topic}”的前提假设或适用边界上存在哪些隐含差异？`,
    '若把书中观点放进当下实际约束条件，哪一条反例最可能证伪它？',
  ]
  return {
    ok: true,
    mode: 'local',
    topic,
    consensus,
    tensions,
    openQuestions,
    evidence: [...evidence],
  }
}

export async function buildCrossBookDialecticalMatrix(params: {
  topic: string
  books: readonly CrossBookBookRef[]
  annotationsByBook?: CollectEvidenceParams['fallbackAnnotationsByBook']
  privacyLevelForBook?: (bookId: string) => BookAiPrivacyLevel
  signal?: AbortSignal
  deps?: DialecticsRuntimeDeps
}): Promise<CrossBookDialecticalMatrix> {
  const topic = cleanExcerpt(params.topic, 160)
  const booksById = new Map(params.books.map(b => [b.id, b]))
  const allowedBookIds = new Set<string>()
  for (const b of params.books) {
    const level: BookAiPrivacyLevel = params.privacyLevelForBook ? params.privacyLevelForBook(b.id) : 'L1'
    if (canTransmitAiScope(level, 'metadata_notes')) {
      allowedBookIds.add(b.id)
    }
  }

  const searchFn =
    params.deps?.searchFn ??
    (async (q: string, limit: number) => {
      const { knowledgeIndex } = await import('./knowledgeIndex.ts')
      return knowledgeIndex.search({ query: q, limit })
    })

  const evidence = await collectCrossBookEvidence({
    topic,
    booksById,
    allowedBookIds,
    searchFn,
    fallbackAnnotationsByBook: params.annotationsByBook,
  })

  if (!evidence.length) {
    return buildLocalFallbackMatrix(topic, evidence)
  }

  let canCallAi = false
  let callAi = params.deps?.callAi
  if (callAi) {
    canCallAi = params.deps?.isAiConfigured ? params.deps.isAiConfigured() : true
  } else {
    try {
      const aiMod = await import('./ai.ts')
      canCallAi = aiMod.aiConfigured()
      if (canCallAi) {
        callAi = async (prompt: string, systemPrompt: string, sig?: AbortSignal) => {
          let out = ''
          for await (const chunk of aiMod.chatStream(
            [
              { role: 'system', content: systemPrompt },
              { role: 'user', content: prompt },
            ],
            sig,
            { scope: 'metadata_notes' },
          )) {
            sig?.throwIfAborted()
            out += chunk
          }
          return out
        }
      }
    } catch {
      canCallAi = false
    }
  }

  if (!canCallAi || !callAi) {
    return buildLocalFallbackMatrix(topic, evidence)
  }

  const evidenceBlock = evidence
    .map(e => `[${e.refId}] bookId=${e.bookId} 《${e.bookTitle}》${e.chapter ? ` · ${e.chapter}` : ''}: ${e.excerpt}`)
    .join('\n')

  const systemPrompt =
    '你是严谨的跨书思辨分析助手。只能基于给定的 [C#] 证据块提炼共识、分歧张力与开放问题，严禁编造 bookId 或引用编号。仅返回 JSON 对象。'
  const userPrompt = [
    `议题：${topic}`,
    '可引用证据（白名单）：',
    evidenceBlock,
    '',
    '请返回严格 JSON：',
    '{"consensus":["..."],"tensions":[{"dimension":"...","positions":[{"bookId":"...","stance":"...","evidenceRefs":["C1"]}]}],"openQuestions":["..."]}',
  ].join('\n')

  try {
    const raw = await callAi(userPrompt, systemPrompt, params.signal)
    const parsed = extractJsonRecord(raw)
    const sanitized = sanitizeDialecticalMatrix(parsed, evidence)
    if (!sanitized.consensus.length && !sanitized.tensions.length) {
      return buildLocalFallbackMatrix(topic, evidence)
    }
    return {
      ok: true,
      mode: 'ai',
      topic,
      ...sanitized,
      evidence,
    }
  } catch {
    return buildLocalFallbackMatrix(topic, evidence)
  }
}

export function buildSocraticSparringPrompt(params: {
  claim: string
  bookTitle: string
  counterHits: readonly CrossBookEvidenceItem[]
  language?: 'zh' | 'en'
}): { systemPrompt: string; userPrompt: string } {
  const isEn = params.language === 'en'
  const refs = params.counterHits
    .map(h => `[${h.refId}] ${isEn ? 'From' : '来自'}《${h.bookTitle}》${h.locator ? ` (${h.locator})` : ''}: ${h.excerpt}`)
    .join('\n')

  if (isEn) {
    return {
      systemPrompt:
        'You are a Socratic sparring partner. Steelman the reader claim first, then probe hidden assumptions, boundary conditions, and counter-evidence using ONLY the supplied [C#] references. Never invent citations.',
      userPrompt: [
        `Target claim (from "${params.bookTitle}"): ${cleanExcerpt(params.claim, 400)}`,
        refs ? `Counter-evidence from the reader's library:\n${refs}` : 'No direct counter-evidence retrieved from the library yet.',
        'Deliver: (1) steelman restatement, (2) 2 sharpest counter-questions with [C#] refs if available, (3) a falsification condition.',
      ].join('\n\n'),
    }
  }

  return {
    systemPrompt:
      '你是冷静克制的苏格拉底式反方陪练。先对读者主张做钢人化复述，再仅依据提供的 [C#] 证据追问隐含前提、边界条件与反例；严禁编造未提供的引用。',
    userPrompt: [
      `待检验主张（出自《${params.bookTitle}》）：${cleanExcerpt(params.claim, 400)}`,
      refs ? `书库中检索到的对照证据：\n${refs}` : '书库中暂未检索到直接反例，请从逻辑前提与现实约束发起质询。',
      '请依次输出：1) 钢人化复述；2) 2 个最锐利的反问（尽量绑定 [C#]）；3) 一条可证伪条件。',
    ].join('\n\n'),
  }
}
