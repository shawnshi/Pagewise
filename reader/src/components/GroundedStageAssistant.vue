<script setup lang="ts">
/**
 * Unified Grounded Stage Assistant (R1-S3).
 * Consolidates privacy fence pill, 3 dynamic zero-keyboard contextual intent chips,
 * clickable [P#]/[C#] source jump chips, and persistent SQLite `ai_artifacts` history.
 */
import { computed, ref, watch } from 'vue'
import { listAiArtifacts, saveAiArtifact, deleteAiArtifact, type AiArtifactRecord } from '../services/aiArtifacts'
import { buildContextualIntentChips, type ContextIntentChip } from '../services/aiContextChips'
import {
  effectiveBookPrivacyLevel,
  privacyLevelLabel,
  type BookAiPrivacyLevel,
} from '../services/aiPrivacyFence'
import { useSettings } from '../stores/settings'

export interface GroundedCitation {
  ref: string
  label: string
  locator: string
  excerpt?: string
}

const props = withDefaults(defineProps<{
  bookId: string
  bookTitle: string
  format?: string
  category?: string
  hasSelection?: boolean
  citations?: GroundedCitation[]
  responseText?: string
  loading?: boolean
  disabled?: boolean
}>(), {
  format: 'epub',
  category: '',
  hasSelection: false,
  citations: () => [],
  responseText: '',
  loading: false,
  disabled: false,
})

const emit = defineEmits<{
  (e: 'jump', locator: string): void
  (e: 'chip', chip: ContextIntentChip): void
  (e: 'save'): void
}>()

const settings = useSettings()
const saved = ref<AiArtifactRecord[]>([])
const showHistory = ref(false)
const privacyMenuOpen = ref(false)
const PRIVACY_ORDER: readonly BookAiPrivacyLevel[] = ['L0', 'L1', 'L2', 'L3']

const lang = computed<'zh' | 'en'>(() => (settings.language === 'en' ? 'en' : 'zh'))
const privacyLevel = computed<BookAiPrivacyLevel>(() => effectiveBookPrivacyLevel(settings, props.bookId))
const privacyText = computed(() => privacyLevelLabel(privacyLevel.value, lang.value))
const chips = computed(() =>
  buildContextualIntentChips({
    format: props.format,
    category: props.category,
    language: lang.value,
    hasSelection: props.hasSelection,
  }),
)

function selectPrivacy(level: BookAiPrivacyLevel) {
  if (props.bookId) settings.setBookAiPrivacy(props.bookId, level)
  else settings.aiPrivacyDefault = level
  privacyMenuOpen.value = false
}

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
  const re = /\[([PC]?\d+)\]/gi
  let cursor = 0
  let match: RegExpExecArray | null
  while ((match = re.exec(raw)) !== null) {
    if (match.index > cursor) parts.push({ kind: 'text', value: raw.slice(cursor, match.index) })
    const key = match[1]!.toUpperCase()
    parts.push({ kind: 'cite', value: match[0], cite: byRef.get(key) })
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
    title: `${props.bookTitle} · ${lang.value === 'en' ? 'Q&A' : '问答'}`,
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
  <section class="gsa-root" :aria-label="lang === 'en' ? 'Grounded stage assistant' : '溯源阅读助手'">
    <div class="gsa-bar">
      <button
        type="button"
        class="gsa-privacy-pill"
        :aria-expanded="privacyMenuOpen"
        @click="privacyMenuOpen = !privacyMenuOpen"
      >
        {{ privacyText }}
      </button>
      <div class="gsa-bar-actions">
        <button
          v-if="responseText.trim()"
          type="button"
          class="btn btn-sm gsa-btn"
          @click="persistCurrent"
        >
          {{ lang === 'en' ? 'Save card' : '存卡' }}
        </button>
        <button type="button" class="btn btn-sm gsa-btn" @click="showHistory = !showHistory">
          {{ showHistory ? (lang === 'en' ? 'Back' : '返回') : `${lang === 'en' ? 'Saved' : '已存'} (${saved.length})` }}
        </button>
      </div>
    </div>

    <div v-if="privacyMenuOpen" class="gsa-privacy-menu" role="group">
      <button
        v-for="lv in PRIVACY_ORDER"
        :key="lv"
        type="button"
        class="gsa-privacy-opt"
        :class="{ active: privacyLevel === lv }"
        :aria-pressed="privacyLevel === lv"
        @click="selectPrivacy(lv)"
      >
        {{ privacyLevelLabel(lv, lang) }}
      </button>
    </div>

    <div class="gsa-chips" role="group" :aria-label="lang === 'en' ? 'Quick intents' : '快捷意图'">
      <button
        v-for="chip in chips"
        :key="chip.id"
        type="button"
        class="btn btn-sm gsa-chip"
        :disabled="disabled || loading || privacyLevel === 'L0'"
        @click="emit('chip', chip)"
      >
        {{ chip.label }}
      </button>
    </div>

    <div v-if="showHistory" class="gsa-history">
      <p v-if="!saved.length" class="gsa-empty">{{ lang === 'en' ? 'No saved AI cards yet.' : '暂无已保存卡片' }}</p>
      <article v-for="item in saved" :key="item.id" class="gsa-card">
        <div class="gsa-card-head">
          <span>{{ item.title }}</span>
          <button type="button" class="btn btn-sm gsa-btn" @click="removeArtifact(item.id)">
            {{ lang === 'en' ? 'Delete' : '删除' }}
          </button>
        </div>
        <p class="gsa-card-body">{{ item.bodyMarkdown }}</p>
      </article>
    </div>

    <div v-else-if="responseText" class="gsa-response">
      <p class="gsa-text">
        <template v-for="(seg, idx) in segments" :key="idx">
          <button
            v-if="seg.kind === 'cite' && seg.cite"
            type="button"
            class="gsa-cite-chip"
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
.gsa-root {
  border-top: 1px solid var(--border);
  border-bottom: 1px solid var(--border);
  padding: 8px 0;
  margin-bottom: 8px;
  color: var(--text);
}
.gsa-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.gsa-bar-actions {
  display: flex;
  gap: 6px;
}
.gsa-privacy-pill {
  min-height: 36px;
  padding: 2px 10px;
  background: var(--card);
  color: var(--text);
  border: 2px solid var(--border-strong);
  font-size: 12px;
  font-weight: 700;
  cursor: pointer;
}
.gsa-privacy-menu {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
.gsa-privacy-opt {
  min-height: 40px;
  padding: 4px 10px;
  background: var(--card);
  color: var(--text);
  border: 1px solid var(--border-strong);
  font-size: 12px;
  cursor: pointer;
}
.gsa-privacy-opt.active {
  background: var(--text);
  color: var(--card);
  font-weight: 700;
}
.gsa-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}
.gsa-chip,
.gsa-btn {
  min-height: 40px;
  box-shadow: none;
}
.gsa-history {
  margin-top: 8px;
  max-height: 220px;
  overflow: auto;
}
.gsa-card {
  border-top: 1px solid var(--divider);
  padding: 8px 0;
}
.gsa-card-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  font-weight: 700;
}
.gsa-card-body {
  margin: 4px 0 0;
  font-size: 13px;
  line-height: 1.5;
  white-space: pre-wrap;
}
.gsa-empty {
  margin: 8px 0 0;
  font-size: 13px;
  color: var(--text-2);
}
.gsa-text {
  margin: 8px 0 0;
  font-size: 13px;
  line-height: 1.55;
  white-space: pre-wrap;
}
.gsa-cite-chip {
  display: inline-flex;
  align-items: center;
  min-height: 28px;
  padding: 0 6px;
  margin: 0 2px;
  border: 1px solid var(--border-strong);
  background: var(--surface-2);
  color: var(--text);
  font-size: 12px;
  font-weight: 700;
  cursor: pointer;
}
</style>
