/**
 * AI Dual-Voice Audio Briefing service (R4-S2).
 *
 * Compiles chapter chunks or annotation digests into a structured 5-8 min alternating
 * Host / Critic dialogue script and adapts it directly to Pagewise's existing
 * `NativeSpeechSession` streaming feed (`MediaSession` lock-screen playback).
 */
import type { NativeSpeechFeed, NativeSpeechRecord, NativeSpeechSettings } from './nativeSpeechSession.ts'

export interface DialogueTurn {
  id: string
  speaker: 'host' | 'critic'
  label: string
  text: string
  citationRef?: string
  locator?: string
}

export interface AudioBriefingScript {
  title: string
  mode: 'chapter' | 'weekly_digest'
  language: 'zh' | 'en'
  modeUsed: 'ai' | 'local'
  estimatedMinutes: number
  turns: DialogueTurn[]
  plainTranscript: string
}

export interface AudioBriefingSourceChunk {
  text: string
  chapter?: string
  locator?: string
}

export interface AudioBriefingAnnotation {
  text?: string
  note?: string
  cfi?: string
}

export interface AudioBriefingDeps {
  isAiConfigured?: () => boolean
  callAi?: (prompt: string, systemPrompt: string, signal?: AbortSignal) => Promise<string>
}

function cleanText(raw: string | undefined, maxLen = 260): string {
  const s = (raw || '').replace(/\0/g, '').replace(/\s+/g, ' ').trim()
  return s.length > maxLen ? s.slice(0, maxLen) + '…' : s
}

function speakerLabel(speaker: 'host' | 'critic', language: 'zh' | 'en'): string {
  if (language === 'en') return speaker === 'host' ? 'Host' : 'Critic'
  return speaker === 'host' ? '主持人' : '追问者'
}

export function estimateSpeechMinutes(turns: readonly DialogueTurn[], language: 'zh' | 'en' = 'zh'): number {
  if (!turns.length) return 1
  if (language === 'en') {
    const words = turns.reduce((acc, t) => acc + t.text.trim().split(/\s+/).filter(Boolean).length, 0)
    return Math.max(1, Math.round(words / 150))
  }
  const chars = turns.reduce((acc, t) => acc + t.text.replace(/\s+/g, '').length, 0)
  return Math.max(1, Math.round(chars / 220))
}

function formatTranscript(turns: readonly DialogueTurn[]): string {
  return turns.map(t => `[${t.label}] ${t.text}`).join('\n')
}

function parseDialogueTurns(raw: string, language: 'zh' | 'en'): DialogueTurn[] {
  const cleaned = (raw || '').replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/i, '').trim()
  const arrStart = cleaned.indexOf('[')
  const arrEnd = cleaned.lastIndexOf(']')
  if (arrStart === -1 || arrEnd <= arrStart) return []
  try {
    const parsed = JSON.parse(cleaned.slice(arrStart, arrEnd + 1))
    if (!Array.isArray(parsed)) return []
    const out: DialogueTurn[] = []
    for (let i = 0; i < parsed.length && out.length < 16; i++) {
      const item = parsed[i]
      if (!item || typeof item !== 'object') continue
      const row = item as Record<string, unknown>
      const speaker: 'host' | 'critic' = row.speaker === 'critic' ? 'critic' : 'host'
      const text = cleanText(typeof row.text === 'string' ? row.text : '', 320)
      if (!text) continue
      out.push({
        id: `turn-${i + 1}`,
        speaker,
        label: speakerLabel(speaker, language),
        text,
        citationRef: typeof row.citationRef === 'string' && row.citationRef ? row.citationRef : undefined,
        locator: typeof row.locator === 'string' && row.locator ? row.locator : undefined,
      })
    }
    return out
  } catch {
    return []
  }
}

function buildLocalBriefingScript(params: {
  title: string
  sourceChunks: readonly AudioBriefingSourceChunk[]
  annotations: readonly AudioBriefingAnnotation[]
  mode: 'chapter' | 'weekly_digest'
  language: 'zh' | 'en'
}): AudioBriefingScript {
  const { title, sourceChunks, annotations, mode, language } = params
  const isEn = language === 'en'
  const turns: DialogueTurn[] = []
  let seq = 1
  const push = (speaker: 'host' | 'critic', text: string, citationRef?: string, locator?: string) => {
    turns.push({
      id: `turn-${seq++}`,
      speaker,
      label: speakerLabel(speaker, language),
      text,
      citationRef,
      locator,
    })
  }

  push(
    'host',
    isEn
      ? `Welcome to this ${mode === 'weekly_digest' ? 'weekly reading digest' : 'chapter briefing'} for "${title}". Let us distill the core claims and test their limits.`
      : `欢迎收听《${title}》的${mode === 'weekly_digest' ? '周度阅读复盘' : '章节双声道导读'}。下面我们逐条拆解核心论点与适用边界。`,
  )

  const units: Array<{ ref: string; body: string; note?: string; locator?: string }> = []
  sourceChunks.slice(0, 4).forEach((chunk, i) => {
    const body = cleanText(chunk.text, 180)
    if (body) units.push({ ref: `S${i + 1}`, body, locator: chunk.locator })
  })
  annotations.slice(0, 4).forEach((ann, i) => {
    const body = cleanText(ann.text || ann.note || '', 160)
    const note = ann.text && ann.note ? cleanText(ann.note, 120) : undefined
    if (body) units.push({ ref: `A${i + 1}`, body, note, locator: ann.cfi })
  })

  if (!units.length) {
    push(
      'critic',
      isEn
        ? 'No highlights or indexed passages are available yet. Highlight key sentences while reading to unlock richer dialogue.'
        : '本书当前还没有足够的索引段落或批注。阅读时划出核心观点或疑问，即可生成更有针对性的双声道导读。',
    )
  } else {
    units.slice(0, 5).forEach((u, idx) => {
      push(
        'host',
        isEn
          ? `Point ${idx + 1}: ${u.body}`
          : `要点 ${idx + 1}：${u.body}`,
        u.ref,
        u.locator,
      )
      push(
        'critic',
        u.note
          ? (isEn ? `Your note adds: ${u.note}. What assumption does this rely on?` : `你的批注补充道：${u.note}。这个判断成立依赖哪条前提？`)
          : (isEn ? `Pause and challenge point ${idx + 1}: under what boundary condition would this claim break?` : `追问要点 ${idx + 1}：如果换到更严苛的约束条件下，这条结论还成立吗？`),
        u.ref,
        u.locator,
      )
    })
  }

  push(
    'host',
    isEn
      ? `That concludes the briefing for "${title}". Keep one falsifiable question in mind for your next session.`
      : `以上是《${title}》的本次导读。下次打开本书时，建议带着一条最关键的反例继续核对原文。`,
  )

  return {
    title,
    mode,
    language,
    modeUsed: 'local',
    estimatedMinutes: estimateSpeechMinutes(turns, language),
    turns,
    plainTranscript: formatTranscript(turns),
  }
}

export async function generateAudioBriefingScript(params: {
  title: string
  sourceChunks?: readonly AudioBriefingSourceChunk[]
  annotations?: readonly AudioBriefingAnnotation[]
  mode?: 'chapter' | 'weekly_digest'
  language?: 'zh' | 'en'
  allowAi?: boolean
  signal?: AbortSignal
  deps?: AudioBriefingDeps
}): Promise<AudioBriefingScript> {
  const mode = params.mode ?? 'chapter'
  const language = params.language ?? 'zh'
  const sourceChunks = params.sourceChunks ?? []
  const annotations = params.annotations ?? []
  const allowAi = params.allowAi !== false

  if (!allowAi) {
    return buildLocalBriefingScript({ title: params.title, sourceChunks, annotations, mode, language })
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

  if (!canCallAi || !callAi || (!sourceChunks.length && !annotations.length)) {
    return buildLocalBriefingScript({ title: params.title, sourceChunks, annotations, mode, language })
  }

  const materials = [
    ...sourceChunks.slice(0, 6).map((c, i) => `[S${i + 1}] ${cleanText(c.text, 240)}`),
    ...annotations.slice(0, 6).map((a, i) => `[A${i + 1}] ${cleanText(a.text || '', 180)}${a.note ? ` | 批注: ${cleanText(a.note, 140)}` : ''}`),
  ].join('\n')

  const isEn = language === 'en'
  const systemPrompt = isEn
    ? 'Write an alternating two-speaker audio briefing JSON array (8-12 turns): speaker "host" distills claims & evidence; speaker "critic" tests assumptions & counter-examples. Return ONLY JSON array [{"speaker":"host"|"critic","text":"...","citationRef":"S1"}].'
    : '将给定阅读材料编排为 8–12 轮双人对谈播客脚本（JSON 数组）。"host"（主持人）负责提炼主线与证据；"critic"（追问者）负责检验前提、反例与实操边界。仅返回 JSON 数组：[{"speaker":"host"|"critic","text":"...","citationRef":"S1"}]。'
  const userPrompt = `${isEn ? 'Title' : '书名'}：${params.title}\n${isEn ? 'Mode' : '模式'}：${mode}\n\n${materials}`

  try {
    const raw = await callAi(userPrompt, systemPrompt, params.signal)
    const turns = parseDialogueTurns(raw, language)
    if (turns.length >= 2) {
      return {
        title: params.title,
        mode,
        language,
        modeUsed: 'ai',
        estimatedMinutes: estimateSpeechMinutes(turns, language),
        turns,
        plainTranscript: formatTranscript(turns),
      }
    }
  } catch {
    // Fall back to deterministic offline script
  }

  return buildLocalBriefingScript({ title: params.title, sourceChunks, annotations, mode, language })
}

export function toNativeSpeechFeed(
  turns: readonly DialogueTurn[],
  options?: { includeSpeakerCue?: boolean; initialBatchUnits?: number },
): NativeSpeechFeed {
  const includeCue = options?.includeSpeakerCue !== false
  let cursor = 0
  return {
    streaming: true,
    expectedUnits: turns.length,
    initialBatchUnits: Math.max(1, options?.initialBatchUnits ?? 3),
    startKey: () => turns[0]?.id ?? '',
    async next(): Promise<NativeSpeechRecord | null> {
      if (cursor >= turns.length) return null
      const idx = cursor++
      const turn = turns[idx]!
      const spokenText = includeCue ? `${turn.label}：${turn.text}` : turn.text
      return {
        key: turn.id,
        text: spokenText,
        sectionEnd: idx === turns.length - 1,
      }
    },
  }
}

export async function playAudioBriefingWithNativeSpeech(
  script: AudioBriefingScript,
  settings?: Partial<NativeSpeechSettings>,
): Promise<'finished' | 'stopped'> {
  const { NativeSpeechSession } = await import('./nativeSpeechSession.ts')
  const session = new NativeSpeechSession(
    async () => ({
      owner: `briefing:${script.title}`,
      sourceVersion: `briefing:${script.mode}:${script.turns.length}`,
    }),
    () => {},
  )
  return session.play(toNativeSpeechFeed(script.turns), {
    rate: 1.0,
    voice: '',
    deadline: 0,
    stopAtSection: false,
    ...settings,
  })
}
