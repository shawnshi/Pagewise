<script setup lang="ts">
/**
 * Grounded Reading Assistant (D6).
 * Parses `[P#]` / `[#]` citations into clickable high-contrast E-Ink jump chips
 * and persists artifacts to `ai_artifacts`.
 */
import { computed, ref, watch } from 'vue'
import { listAiArtifacts, saveAiArtifact, deleteAiArtifact, type AiArtifactRecord } from '../services/aiArtifacts'

export interface GroundedCitation {
  ref: string
  label: string
  locator: string
  excerpt?: string
}

const props = defineProps<{
  bookId: string
  bookTitle: string
  citations: GroundedCitation[]
  responseText: string
  loading?: boolean
}>()

const emit = defineEmits<{
  (e: 'jump', locator: string): void
  (e: 'save'): void
}>()

const saved = ref<AiArtifactRecord[]>([])
const showHistory = ref(false)

async function refreshHistory() {
  if (!props.bookId) return
  saved.value = await listAiArtifacts(props.bookId)
}

watch(() => props.bookId, () => { void refreshHistory() }, { immediate: true })

const segments = computed(() => {
  const raw = props.responseText || ''
  if (!raw) return [] as Array<{ kind: 'text' | 'cite'; value: string; cite?: GroundedCitation }>
  const byRef = new Map(props.citations.map(c => [c.ref.toUpperCase(), c]))
  const parts: Array<{ kind: 'text' | 'cite'; value: string; cite?: GroundedCitation }> = []
  const re = /\[(P?\d+)\]/gi
  let cursor = 0
  let match: RegExpExecArray | null
  while ((match = re.exec(raw)) !== null) {
    if (match.index > cursor) parts.push({ kind: 'text', value: raw.slice(cursor, match.index) })
    const key = match[1]!.toUpperCase()
    const cite = byRef.get(key)
    parts.push({ kind: 'cite', value: match[0], cite })
    cursor = match.index + match[0].length
  }
  if (cursor < raw.length) parts.push({ kind: 'text', value: raw.slice(cursor) })
  return parts
})

async function persistCurrent() {
  if (!props.responseText.trim()) return
  await saveAiArtifact({
    id: `art-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    bookId: props.bookId,
    kind: 'qa',
    title: `${props.bookTitle} · 问答`,
    bodyMarkdown: props.responseText,
    citationsJson: JSON.stringify(props.citations),
    updatedAt: Date.now(),
  })
  await refreshHistory()
  emit('save')
}

async function removeArtifact(id: string) {
  await deleteAiArtifact(id)
  await refreshHistory()
}
</script>

<template>
  <section class="unified-assistant" aria-label="溯源阅读助手">
    <header class="ua-head">
      <strong>溯源助手</strong>
      <div class="ua-actions">
        <button type="button" class="btn btn-sm" :disabled="!responseText.trim()" @click="persistCurrent">保存</button>
        <button type="button" class="btn btn-sm" @click="showHistory = !showHistory">
          {{ showHistory ? '返回' : `记录 (${saved.length})` }}
        </button>
      </div>
    </header>
    <div v-if="showHistory" class="ua-history">
      <p v-if="!saved.length" class="ua-empty">暂无已保存记录</p>
      <article v-for="item in saved" :key="item.id" class="ua-card">
        <div class="ua-card-head">
          <span>{{ item.title }}</span>
          <button type="button" class="btn btn-sm" @click="removeArtifact(item.id)">删除</button>
        </div>
        <p class="ua-card-body">{{ item.bodyMarkdown }}</p>
      </article>
    </div>
    <div v-else class="ua-body">
      <p v-if="loading" class="ua-empty">正在结合原文生成…</p>
      <p v-else-if="!responseText" class="ua-empty">提问后将展示带可点击 [P#] 引用的回答。</p>
      <p v-else class="ua-text">
        <template v-for="(seg, idx) in segments" :key="idx">
          <button
            v-if="seg.kind === 'cite' && seg.cite"
            type="button"
            class="ua-cite-chip"
            :title="seg.cite.excerpt || seg.cite.label"
            @click="emit('jump', seg.cite.locator)"
          >
            {{ seg.value }}
          </button>
          <span v-else>{{ seg.value }}</span>
        </template>
      </p>
    </div>
  </section>
</template>

<style scoped>
.unified-assistant {
  border: 2px solid var(--border-strong);
  background: var(--card);
  color: var(--text);
  padding: 12px;
}
.ua-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 8px;
}
.ua-actions { display: flex; gap: 6px; }
.ua-text { margin: 0; font-size: 14px; line-height: 1.65; white-space: pre-wrap; }
.ua-empty { margin: 0; font-size: 13px; color: var(--text-2); }
.ua-cite-chip {
  display: inline-flex;
  align-items: center;
  padding: 0 6px;
  margin: 0 2px;
  min-height: 24px;
  border: 1px solid var(--border-strong);
  background: var(--surface-2);
  color: var(--text);
  font-size: 12px;
  font-weight: 700;
  cursor: pointer;
}
.ua-card {
  border-top: 1px solid var(--divider);
  padding: 8px 0;
}
.ua-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-size: 12px;
  font-weight: 600;
}
.ua-card-body { margin: 4px 0 0; font-size: 13px; line-height: 1.5; white-space: pre-wrap; }
</style>
