<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { aiConfigured, buildMultimodalVisionMessages, chatStream, type AiMessage } from '../services/ai'
import { EinkStreamAggregator } from '../services/einkStreamAggregator'
import { buildPdfAssistantMessages, PDF_AI_CONTEXT_LIMIT, PDF_AI_QUESTION_LIMIT, PDF_AI_REPLY_LIMIT, PDF_AI_TIMEOUT_MS } from '../services/pdfReadingAssistant'
import { renderAiMarkdown } from '../services/aiMarkdown'
import { useSettings } from '../stores/settings'
import { t } from '../i18n'
import GroundedStageAssistant from './GroundedStageAssistant.vue'
import type { ContextIntentChip } from '../services/aiContextChips'
import { saveAiArtifact } from '../services/aiArtifacts'
import { knowledgeIndex } from '../services/knowledgeIndex'
import { formatRetrievedEvidenceBlocks, verifyAndSanitizeCitations, type GroundedEvidenceRef } from '../services/citationGuard'
import { enqueueOfflineAiTask } from '../services/aiTaskQueue'

const props = defineProps<{ open: boolean; bookId?: string; bookCategory?: string; bookTitle: string; bookAuthor?: string; pageNumber: number; sourceText: string; sourceLoading: boolean; sourceError?: string; docked?: boolean; visionImageUrl?: string; visionPrompt?: string; visionLabel?: string }>()
const emit = defineEmits<{ close: []; saveNote: [payload: { page: number; content: string }]; jumpPage: [page: number]; clearVision: [] }>()
const settings = useSettings()
const configured = computed(() => aiConfigured())
type Message = { role: 'user' | 'assistant'; content: string; state: 'done' | 'streaming' | 'error' | 'stopped' }
const messages = ref<Message[]>([])
const contextText = ref(props.sourceText.slice(0, PDF_AI_CONTEXT_LIMIT))
const contextExpanded = ref(false)
const syncedPage = ref(props.pageNumber)
const question = ref('')
const questionInput = ref<HTMLTextAreaElement | null>(null)
const messagesEl = ref<HTMLElement | null>(null)
const streaming = ref(false)
const error = ref('')
let generation = 0
let controller: AbortController | null = null
let timer: number | undefined
let replyIndex = -1
let pendingText = ''
let activeAggregator: EinkStreamAggregator | null = null

function clearTimer() {
  if (timer !== undefined) window.clearTimeout(timer)
  timer = undefined
}
function stopReply() {
  generation++
  activeAggregator?.abort()
  activeAggregator = null
  controller?.abort()
  controller = null
  clearTimer()
  const reply = messages.value[replyIndex]
  if (reply?.state === 'streaming') {
    reply.content = pendingText
    reply.state = 'stopped'
  }
  replyIndex = -1
  streaming.value = false
}
function close() { stopReply(); emit('close') }
function clearConversation() {
  if (streaming.value) return
  messages.value = []
  error.value = ''
}
function onQuestionEnter(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  void send()
}
function askIntentChip(chip: ContextIntentChip) {
  if (streaming.value || props.sourceLoading || !configured.value) return
  question.value = chip.prompt
  void send()
}
function handleJumpCitation(locator: string) {
  const m = /^P?(\d+)$/i.exec(locator.trim())
  if (m) emit('jumpPage', Number(m[1]))
}
async function saveReplyCard(content: string) {
  if (!props.bookId || !content.trim()) return
  await saveAiArtifact({
    id: `art-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    bookId: props.bookId,
    kind: 'qa',
    title: `${props.bookTitle} · P${syncedPage.value}`,
    bodyMarkdown: content,
    citationsJson: JSON.stringify([{ ref: `P${syncedPage.value}`, label: `P${syncedPage.value}`, locator: `P${syncedPage.value}` }]),
    updatedAt: Date.now(),
  })
}
const retrievedRefs = ref<GroundedEvidenceRef[]>([])
const pageCitationList = computed<GroundedEvidenceRef[]>(() => {
  const base: GroundedEvidenceRef[] = [{
    ref: `P${syncedPage.value}`,
    chunkId: `${props.bookId || 'pdf'}:p${syncedPage.value}`,
    label: `P${syncedPage.value}`,
    chapter: `P${syncedPage.value}`,
    locator: `P${syncedPage.value}`,
    excerpt: contextText.value.slice(0, 120),
    pageNumber: syncedPage.value,
  }]
  const seen = new Set(base.map(b => b.ref.toUpperCase()))
  for (const r of retrievedRefs.value) {
    if (!seen.has(r.ref.toUpperCase())) {
      seen.add(r.ref.toUpperCase())
      base.push(r)
    }
  }
  return base
})
const latestDoneReply = computed(() => {
  for (let i = messages.value.length - 1; i >= 0; i--) {
    const m = messages.value[i]
    if (m?.role === 'assistant' && m.state === 'done' && m.content.trim()) return m.content
  }
  return ''
})
const needsContextSync = computed(() => (
  !streaming.value &&
  !props.sourceLoading &&
  (props.pageNumber !== syncedPage.value || props.sourceText.slice(0, PDF_AI_CONTEXT_LIMIT) !== contextText.value)
))
function syncContextToCurrentPage() {
  if (streaming.value) return
  contextText.value = props.sourceText.slice(0, PDF_AI_CONTEXT_LIMIT)
  syncedPage.value = props.pageNumber
  error.value = ''
}
function askQuickChip(chip: string) {
  if (streaming.value || props.sourceLoading || !configured.value) return
  question.value = chip
  void send()
}
void askQuickChip
watch(() => props.visionPrompt, val => {
  if (val && props.open && !streaming.value) {
    question.value = val
  }
})
watch(() => [props.pageNumber, props.sourceText] as const, () => {
  if (!streaming.value && messages.value.length === 0) {
    contextText.value = props.sourceText.slice(0, PDF_AI_CONTEXT_LIMIT)
    syncedPage.value = props.pageNumber
    error.value = ''
  }
})
let lastFocusedBeforeOpen: HTMLElement | null = null
function onAssistantWindowKeydown(e: KeyboardEvent) {
  if (!props.open || e.key !== 'Escape') return
  e.preventDefault()
  e.stopPropagation()
  close()
}
watch(() => props.open, async open => {
  if (!open) {
    window.removeEventListener('keydown', onAssistantWindowKeydown, true)
    stopReply()
    const prev = lastFocusedBeforeOpen
    lastFocusedBeforeOpen = null
    if (prev && typeof prev.focus === 'function' && prev.isConnected) {
      prev.focus({ preventScroll: true })
    }
    return
  }
  lastFocusedBeforeOpen = document.activeElement instanceof HTMLElement ? document.activeElement : null
  window.addEventListener('keydown', onAssistantWindowKeydown, true)
  if (!messages.value.length) {
    contextText.value = props.sourceText.slice(0, PDF_AI_CONTEXT_LIMIT)
    syncedPage.value = props.pageNumber
  }
  await nextTick()
  if (props.open && !settings.readingMode.eink.enabled) questionInput.value?.focus({ preventScroll: true })
})
watch(contextText, () => {
  // Prior answers must not be silently reused against an edited excerpt.
  if (!streaming.value) messages.value = []
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onAssistantWindowKeydown, true)
  stopReply()
})

async function send() {
  if (streaming.value || props.sourceLoading || !props.open) return
  error.value = ''
  if (!configured.value) { error.value = t('ai.pdfNeedConfig'); return }
  const hasVision = Boolean(props.visionImageUrl)
  if (!contextText.value.trim() && !hasVision) { error.value = t('ai.pdfNoText'); return }
  const draft = question.value.trim()
  if (!draft) { error.value = t('ai.pdfQuestionRequired'); return }
  if (typeof navigator !== 'undefined' && navigator.onLine === false && props.bookId) {
    await enqueueOfflineAiTask({
      bookId: props.bookId,
      kind: 'question',
      payload: { question: draft, page: syncedPage.value },
    })
    question.value = ''
    error.value = settings.language === 'en' ? 'Offline: question queued for later.' : '当前离线：已加入待问队列。'
    return
  }
  const history: AiMessage[] = []
  for (let i = 0; i + 1 < messages.value.length; i += 2) {
    const user = messages.value[i], assistant = messages.value[i + 1]
    if (user?.role === 'user' && assistant?.role === 'assistant' && assistant.state === 'done') {
      history.push({ role: 'user', content: user.content }, { role: 'assistant', content: assistant.content })
    }
  }
  const hits = props.bookId
    ? await knowledgeIndex.search({
      query: draft,
      bookId: props.bookId,
      horizon: { maxPageNumber: syncedPage.value },
      limit: 4,
    })
    : []
  const extraRefs = formatRetrievedEvidenceBlocks(hits, 4)
  retrievedRefs.value = extraRefs
  const request = hasVision
    ? buildMultimodalVisionMessages({
      bookTitle: props.bookTitle,
      pageNumber: props.pageNumber,
      question: draft,
      imageDataUrl: props.visionImageUrl!,
      excerpt: contextText.value,
      language: settings.language === 'en' ? 'en' : 'zh',
    })
    : buildPdfAssistantMessages({
      title: props.bookTitle,
      author: props.bookAuthor,
      page: props.pageNumber,
      text: contextText.value,
      question: draft,
      history,
      language: settings.language === 'en' ? 'en' : 'zh',
      retrievedChunks: extraRefs,
    })
  messages.value.push({ role: 'user', content: draft, state: 'done' }, { role: 'assistant', content: '', state: 'streaming' })
  replyIndex = messages.value.length - 1
  pendingText = ''
  const index = replyIndex, run = ++generation, abort = new AbortController()
  controller = abort
  streaming.value = true
  let timedOut = false
  const einkOn = !!settings.readingMode.eink.enabled
  const aggregator = new EinkStreamAggregator({
    einkEnabled: einkOn,
    mode: 'a2',
    targetEl: () => messagesEl.value,
    signal: abort.signal,
    onFlush: chunk => {
      if (run !== generation || !props.open) return
      pendingText += chunk
      if (messages.value[index]) messages.value[index]!.content = pendingText.slice(0, PDF_AI_REPLY_LIMIT)
    },
  })
  activeAggregator = aggregator
  timer = window.setTimeout(() => { timedOut = true; abort.abort() }, PDF_AI_TIMEOUT_MS)
  try {
    for await (const part of chatStream(request, abort.signal, { bookId: props.bookId, scope: 'excerpt' })) {
      if (run !== generation || !props.open) return
      if (pendingText.length + part.length > PDF_AI_REPLY_LIMIT) throw new Error(t('ai.pdfReplyLimit'))
      aggregator.push(part)
    }
    if (run !== generation || !props.open) return
    if (abort.signal.aborted) throw new DOMException('Aborted', 'AbortError')
    aggregator.complete()
    if (!pendingText.trim()) throw new Error(t('ai.emptyReply'))
    const checked = verifyAndSanitizeCitations(pendingText, pageCitationList.value)
    messages.value[index]!.content = checked.sanitizedAnswer
    messages.value[index]!.state = 'done'
    if (question.value.trim() === draft) question.value = ''
    await nextTick()
    if (messagesEl.value) messagesEl.value.scrollTop = messagesEl.value.scrollHeight
  } catch (cause) {
    if (run !== generation || !props.open) return
    aggregator.abort()
    abort.abort()
    messages.value[index]!.content = pendingText.slice(0, PDF_AI_REPLY_LIMIT)
    messages.value[index]!.state = abort.signal.aborted && !timedOut && cause instanceof DOMException && cause.name === 'AbortError' ? 'stopped' : 'error'
    error.value = timedOut ? t('ai.pdfTimeout') : cause instanceof Error ? cause.message : t('ai.requestFailed')
  } finally {
    if (activeAggregator === aggregator) activeAggregator = null
    if (run === generation) {
      clearTimer()
      controller = null
      streaming.value = false
      replyIndex = -1
    }
  }
}
</script>

<template>
  <section v-if="open" class="pdf-reading-assistant card" :class="{ docked }" role="dialog" :aria-label="t('ai.title')" data-testid="pdf-reading-assistant" @keydown.esc.prevent.stop="close">
    <header class="pdf-ai-header">
      <strong>{{ t('ai.title') }} · P{{ pageNumber }}</strong>
      <button type="button" class="btn btn-sm" :aria-label="t('common.close')" @click="close">{{ t('common.close') }}</button>
    </header>
    <p class="pdf-ai-scope">{{ t('ai.pdfScope') }}</p>
    <p v-if="!configured" class="pdf-ai-hint">{{ t('ai.pdfNeedConfig') }} <RouterLink to="/settings">{{ t('ai.goSettings') }}</RouterLink></p>
    <div class="pdf-ai-context-bar">
      <button type="button" class="btn btn-sm" @click="contextExpanded = !contextExpanded">
        {{ contextExpanded
          ? (settings.language === 'en' ? 'Hide excerpt' : '收起摘录')
          : (settings.language === 'en' ? `Excerpt · P${syncedPage} (${contextText.length})` : `查看/编辑第 ${syncedPage} 页摘录 (${contextText.length})`) }}
      </button>
      <button
        v-if="needsContextSync"
        type="button"
        class="btn btn-sm btn-primary"
        @click="syncContextToCurrentPage"
      >{{ settings.language === 'en' ? `Sync to P${pageNumber}` : `同步到当前第 ${pageNumber} 页` }}</button>
    </div>
    <label v-show="contextExpanded" class="pdf-ai-field">
      <span>{{ t('ai.pdfContext') }} ({{ contextText.length }}/{{ PDF_AI_CONTEXT_LIMIT }})</span>
      <textarea v-model="contextText" class="input" rows="4" :maxlength="PDF_AI_CONTEXT_LIMIT" :disabled="streaming || sourceLoading" :aria-label="t('ai.pdfContext')" data-testid="pdf-ai-context" />
    </label>
    <p v-if="sourceError" class="pdf-ai-error" role="alert">{{ sourceError }}</p>
    <div v-if="visionImageUrl" class="pdf-ai-vision-card">
      <div class="pdf-ai-vision-head">
        <strong>{{ visionLabel || (settings.language === 'en' ? 'Circled region' : '圈选灰度图') }}</strong>
        <button type="button" class="btn btn-sm" @click="emit('clearVision')">{{ settings.language === 'en' ? 'Remove' : '移除' }}</button>
      </div>
      <img :src="visionImageUrl" alt="Circled PDF region" class="pdf-ai-vision-img" />
    </div>
    <p v-if="sourceLoading" role="status">{{ t('common.loading') }}</p>
    <p v-else-if="!contextText.trim() && !visionImageUrl" class="pdf-ai-hint">{{ t('ai.pdfNoText') }}</p>
    <GroundedStageAssistant
      v-if="bookId"
      :book-id="bookId"
      :book-title="bookTitle"
      format="pdf"
      :category="bookCategory"
      :citations="pageCitationList"
      :response-text="latestDoneReply"
      :loading="streaming"
      :disabled="sourceLoading || !configured || !contextText.trim()"
      @chip="askIntentChip"
      @jump="handleJumpCitation"
    />
    <div ref="messagesEl" class="pdf-ai-messages" role="log" :aria-label="t('ai.title')" aria-live="off">
      <article v-for="(message, index) in messages" :key="index" class="pdf-ai-message" :data-role="message.role" :data-state="message.state">
        <strong>{{ message.role === 'user' ? t('ai.pdfYou') : t('ai.title') }}</strong>
        <div v-if="message.role === 'assistant'" class="pdf-ai-md" v-html="renderAiMarkdown(message.content)" />
        <p v-else>{{ message.content }}</p>
        <div v-if="message.role === 'assistant' && message.state === 'done' && message.content.trim()" class="pdf-ai-msg-actions">
          <button type="button" class="btn btn-sm" @click="emit('saveNote', { page: syncedPage, content: message.content })">
            {{ settings.language === 'en' ? 'Save to book notes' : '存入本书笔记' }}
          </button>
          <button v-if="bookId" type="button" class="btn btn-sm" @click="saveReplyCard(message.content)">
            {{ settings.language === 'en' ? 'Save AI card' : '存为 AI 卡片' }}
          </button>
        </div>
        <small v-if="message.state === 'stopped'">{{ t('ai.pdfStopped') }}</small>
        <small v-else-if="message.state === 'error'">{{ t('ai.pdfIncomplete') }}</small>
      </article>
    </div>
    <p v-if="error" class="pdf-ai-error" role="alert">{{ error }}</p>
    <label class="pdf-ai-field">
      <span>{{ t('ai.pdfQuestion') }}</span>
      <textarea ref="questionInput" v-model="question" class="input" rows="2" :maxlength="PDF_AI_QUESTION_LIMIT" :disabled="streaming" :aria-label="t('ai.pdfQuestion')" data-testid="pdf-ai-question" @keydown.enter.exact="onQuestionEnter" />
    </label>
    <div class="pdf-ai-actions">
      <button type="button" class="btn btn-sm" :disabled="streaming" @click="clearConversation">{{ t('ai.clear') }}</button>
      <button v-if="streaming" type="button" class="btn btn-sm" data-testid="pdf-ai-stop" @click="stopReply">{{ t('ai.pdfStop') }}</button>
      <button v-else type="button" class="btn btn-primary btn-sm" :disabled="sourceLoading || !configured" data-testid="pdf-ai-send" @click="send">{{ t('ai.send') }}</button>
    </div>
    <p v-if="streaming" role="status">{{ t('ai.pdfThinking') }}</p>
  </section>
</template>

<style scoped>
.pdf-reading-assistant { position: fixed; z-index: 1000; inset: max(12px, var(--lr-safe-top, env(safe-area-inset-top))) 12px auto auto; box-sizing: border-box; width: min(440px, calc(100vw - 24px)); max-height: calc(100vh - 24px); overflow-y: auto; overscroll-behavior: contain; padding: 16px; border: 2px solid var(--border-strong); background: var(--bg); color: var(--text); box-shadow: none; }
.pdf-reading-assistant.docked { position: static; width: 100%; height: 100%; max-height: none; display: flex; flex-direction: column; overflow: hidden; padding: 14px 16px; border-width: 0 0 0 1px; border-color: var(--border-strong); box-shadow: none; }
:global(.pagewise-eink) .pdf-reading-assistant { box-shadow: none; border-radius: 0; border-color: var(--border-strong); color: var(--text); }
:global(.pagewise-eink) .pdf-ai-message,
:global(.pagewise-eink) .pdf-ai-message p { color: var(--text); }
.pdf-ai-header, .pdf-ai-actions { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-shrink: 0; }
.pdf-ai-header { padding-bottom: 10px; border-bottom: 1px solid var(--border); }
.pdf-ai-header strong { font-family: var(--font-serif); font-size: 16px; }
.pdf-ai-actions { padding-top: 8px; border-top: 1px solid var(--border); }
.pdf-ai-field { display: flex; flex-direction: column; gap: 6px; margin: 10px 0; flex-shrink: 0; }
.pdf-ai-field textarea { width: 100%; resize: vertical; min-height: 64px; white-space: pre-wrap; }
.pdf-ai-scope, .pdf-ai-hint { font-size: 13.5px; line-height: 1.55; margin: 8px 0; color: var(--text-2); flex-shrink: 0; }
.pdf-ai-messages { max-height: 36vh; overflow-y: auto; overscroll-behavior: contain; }
.pdf-reading-assistant.docked .pdf-ai-messages { flex: 1 1 auto; min-height: 0; max-height: none; overflow-y: auto; }
.pdf-ai-message { padding: 10px 0; border-bottom: 1px solid var(--border); }
.pdf-ai-message[data-role='user'] { border-inline-start: 3px solid var(--border); padding-inline-start: 10px; }
.pdf-ai-message[data-role='assistant'] { border-inline-start: 3px solid var(--border-strong); padding-inline-start: 10px; }
.pdf-ai-message strong { font-size: 13px; font-family: var(--font-mono); color: var(--text-2); }
.pdf-ai-message p { margin: 6px 0; white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.75; font-size: 15px; }
.pdf-ai-field span { font-size: 14px; font-weight: 600; }
.pdf-ai-field textarea { width: 100%; resize: vertical; min-height: 64px; white-space: pre-wrap; font-size: 15px; }
.pdf-ai-actions button { min-block-size: 48px; font-size: 14px; font-weight: 600; }
.pdf-ai-message small, .pdf-ai-error { font-weight: 600; }
.pdf-ai-error { border-inline-start: 3px solid currentColor; padding-inline-start: 8px; }
.pdf-reading-assistant button { min-block-size: 48px; }
.pdf-ai-context-bar, .pdf-ai-chips { display: flex; flex-wrap: wrap; gap: var(--eink-hit-gap-min, 8px); margin: 8px 0; }
.pdf-ai-msg-actions { margin-top: 6px; }
.pdf-ai-md { margin: 6px 0; font-size: 15px; line-height: 1.7; overflow-wrap: anywhere; }
.pdf-ai-md :deep(p) { margin: 0 0 8px; }
.pdf-ai-md :deep(p:last-child) { margin-bottom: 0; }
.pdf-ai-md :deep(ul), .pdf-ai-md :deep(ol) { margin: 6px 0; padding-left: 20px; }
.pdf-ai-md :deep(blockquote) { margin: 8px 0; padding-left: 10px; border-left: 3px solid var(--border-strong); }
.pdf-ai-md :deep(pre) { margin: 8px 0; padding: 8px 10px; border: 1px solid var(--border); overflow-x: auto; white-space: pre-wrap; font-size: 13px; }
.pdf-ai-md :deep(code) { font-family: monospace; font-size: 0.92em; padding: 1px 4px; border: 1px solid var(--border); }
.pdf-ai-md :deep(pre code) { padding: 0; border: 0; }
.pdf-ai-md :deep(h1), .pdf-ai-md :deep(h2), .pdf-ai-md :deep(h3), .pdf-ai-md :deep(h4) { margin: 8px 0 4px; font-size: 15px; font-weight: 600; }
.pdf-ai-md :deep(table) { border-collapse: collapse; width: 100%; margin: 8px 0; font-size: 13px; }
.pdf-ai-md :deep(th), .pdf-ai-md :deep(td) { border: 1px solid var(--border); padding: 4px 6px; text-align: left; }
.pdf-reading-assistant :focus-visible { outline: 2px solid currentColor; outline-offset: 2px; }
.pdf-ai-vision-card { border: 2px solid var(--border-strong); padding: 8px; margin: 8px 0; background: var(--card); }
.pdf-ai-vision-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; font-size: 12px; }
.pdf-ai-vision-img { display: block; max-width: 100%; max-height: 180px; margin: 0 auto; border: 1px solid var(--border); }
</style>
