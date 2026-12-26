<script setup lang="ts">
/**
 * 10.3" Landscape Editorial 3dp Margin Column (R3-S3).
 * Displays highlights, saved AI cards, and handwritten ink with opt-in multimodal
 * transcription that indexes scribbled notes into the R2 knowledge index.
 */
import { computed, ref, watch } from 'vue'
import { listAiArtifacts, saveAiArtifact, type AiArtifactRecord } from '../services/aiArtifacts'
import { aiConfigured, buildMultimodalVisionMessages, chatStream } from '../services/ai'
import { canTransmitAiScope, effectiveBookPrivacyLevel } from '../services/aiPrivacyFence'
import { chunkTextBlocks, knowledgeIndex } from '../services/knowledgeIndex'
import { onyxScribble } from '../services/onyxScribble'
import { renderInkStrokesToGrayscalePng } from '../services/pdfVisionCrop'
import { useSettings } from '../stores/settings'
import type { AnnotationRec } from '../storage/types'

const props = withDefaults(defineProps<{
  bookId: string
  bookTitle: string
  pageKey: string
  pageNumber?: number
  annotations?: readonly AnnotationRec[]
  language?: 'zh' | 'en'
}>(), {
  pageNumber: 0,
  annotations: () => [],
  language: 'zh',
})

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'jump', cfi: string): void
}>()

const settings = useSettings()
const artifacts = ref<AiArtifactRecord[]>([])
const transcribing = ref(false)
const statusText = ref('')

const inkStrokes = computed(() => onyxScribble.loadPageStrokes(props.bookId, props.pageKey))
const privacyLevel = computed(() => effectiveBookPrivacyLevel(settings, props.bookId))
const canVision = computed(() => aiConfigured() && canTransmitAiScope(privacyLevel.value, 'excerpt'))

async function refreshArtifacts() {
  if (!props.bookId) return
  artifacts.value = await listAiArtifacts(props.bookId)
}

watch(() => [props.bookId, props.pageKey] as const, () => {
  void refreshArtifacts()
}, { immediate: true })

async function transcribeHandwriting() {
  if (transcribing.value || !inkStrokes.value.length) return
  if (!canTransmitAiScope(privacyLevel.value, 'excerpt')) {
    statusText.value = props.language === 'en'
      ? `Blocked by privacy fence (${privacyLevel.value})`
      : `受本书隐私围栏保护 (${privacyLevel.value})，已阻止外发`
    return
  }
  if (!aiConfigured()) {
    statusText.value = props.language === 'en' ? 'Configure an AI provider first.' : '请先在设置中配置 AI 服务。'
    return
  }
  const imageUrl = renderInkStrokesToGrayscalePng(inkStrokes.value)
  if (!imageUrl) {
    statusText.value = props.language === 'en' ? 'Unable to render strokes.' : '无法生成手写预览图。'
    return
  }
  transcribing.value = true
  statusText.value = props.language === 'en' ? 'Transcribing handwriting…' : '正在转写手写批注…'
  try {
    const messages = buildMultimodalVisionMessages({
      bookTitle: props.bookTitle,
      pageNumber: props.pageNumber || 1,
      question: props.language === 'en'
        ? 'Transcribe all handwritten notes in this monochrome image accurately into plain text.'
        : '请准确转写这张黑白图像中的所有手写批注内容，仅输出转写文本。',
      imageDataUrl: imageUrl,
      language: props.language,
    })
    let text = ''
    for await (const delta of chatStream(messages, undefined, { bookId: props.bookId, scope: 'excerpt' })) {
      text += delta
    }
    const clean = text.trim()
    if (!clean) throw new Error(props.language === 'en' ? 'Empty transcription' : '转写结果为空')
    await saveAiArtifact({
      id: `ink-tr-${props.bookId}-${Date.now()}`,
      bookId: props.bookId,
      kind: 'card',
      title: `${props.bookTitle} · ${props.language === 'en' ? 'Handwritten Note' : '手写转写'} (${props.pageKey})`,
      bodyMarkdown: clean,
      citationsJson: '[]',
      updatedAt: Date.now(),
    })
    const chunks = chunkTextBlocks({
      bookId: props.bookId,
      format: props.pageNumber > 0 ? 'pdf' : 'epub',
      pageNumber: props.pageNumber,
      chapter: props.pageKey,
      locatorBase: props.pageNumber > 0 ? `P${props.pageNumber}` : props.pageKey,
      text: clean,
    })
    if (chunks.length) await knowledgeIndex.upsert(chunks)
    await refreshArtifacts()
    statusText.value = props.language === 'en' ? 'Transcribed and indexed.' : '已转写并建立全文检索索引。'
  } catch (err) {
    statusText.value = err instanceof Error ? err.message : String(err)
  } finally {
    transcribing.value = false
  }
}
</script>

<template>
  <aside class="emc-root" :aria-label="language === 'en' ? 'Marginalia' : '眉批旁注'">
    <header class="emc-head">
      <strong>{{ language === 'en' ? 'Marginalia' : '眉批旁注' }}</strong>
      <button type="button" class="btn btn-sm emc-btn" @click="emit('close')">
        {{ language === 'en' ? 'Close' : '关闭' }}
      </button>
    </header>

    <div class="emc-scroll">
      <section class="emc-section">
        <div class="emc-sec-title">
          {{ language === 'en' ? `Handwritten ink (${inkStrokes.length})` : `原笔迹 (${inkStrokes.length} 笔)` }}
        </div>
        <button
          type="button"
          class="btn btn-sm emc-btn emc-transcribe"
          :disabled="transcribing || !inkStrokes.length || !canVision"
          @click="transcribeHandwriting"
        >
          {{ transcribing
            ? (language === 'en' ? 'Transcribing…' : '转写中…')
            : (language === 'en' ? 'Transcribe & index ink' : '手写转写并建索引') }}
        </button>
        <p v-if="statusText" class="emc-status" role="status">{{ statusText }}</p>
      </section>

      <section v-if="annotations.length" class="emc-section">
        <div class="emc-sec-title">{{ language === 'en' ? 'Highlights & notes' : '划线与批注' }}</div>
        <article
          v-for="ann in annotations.slice(0, 16)"
          :key="ann.id"
          class="emc-item"
          @click="ann.cfi && emit('jump', ann.cfi)"
        >
          <p v-if="ann.text" class="emc-quote">{{ ann.text }}</p>
          <p v-if="ann.note" class="emc-note">{{ ann.note }}</p>
        </article>
      </section>

      <section class="emc-section">
        <div class="emc-sec-title">{{ language === 'en' ? 'AI Cards & Excerpts' : 'AI 卡片与摘录' }}</div>
        <p v-if="!artifacts.length" class="emc-empty">
          {{ language === 'en' ? 'No saved cards yet.' : '暂无 AI 卡片或括号摘录' }}
        </p>
        <article v-for="item in artifacts.slice(0, 16)" :key="item.id" class="emc-item">
          <div class="emc-item-title">{{ item.title }}</div>
          <p class="emc-note">{{ item.bodyMarkdown }}</p>
        </article>
      </section>
    </div>
  </aside>
</template>

<style scoped>
.emc-root {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: var(--card);
  color: var(--text);
  border-inline-start: 1px solid var(--border-strong);
  padding: 12px 14px;
  box-sizing: border-box;
  box-shadow: none;
}
.emc-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--border);
  flex-shrink: 0;
}
.emc-btn {
  min-height: 44px;
  box-shadow: none;
}
.emc-scroll {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  padding-top: 10px;
}
.emc-section {
  margin-bottom: 16px;
}
.emc-sec-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-2);
  margin-bottom: 8px;
}
.emc-transcribe {
  width: 100%;
}
.emc-status {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--text-2);
}
.emc-item {
  border-inline-start: 3px solid var(--border-strong);
  border-bottom: 1px solid var(--divider);
  padding: 6px 0 8px 10px;
  margin-bottom: 10px;
  cursor: pointer;
}
.emc-item-title {
  font-size: 12px;
  font-weight: 700;
  margin-bottom: 4px;
}
.emc-quote {
  margin: 0 0 4px;
  font-size: 13px;
  line-height: 1.5;
  color: var(--text);
}
.emc-note {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--text-2);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.emc-empty {
  margin: 0;
  font-size: 12.5px;
  color: var(--text-2);
}
</style>
