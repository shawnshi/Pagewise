<script setup lang="ts">
/**
 * Cross-Library FTS5 Knowledge Omnibox (D6).
 * Triggered via Ctrl/Cmd+K or explicit open. Queries native `library.searchKnowledge`
 * (books_fts + annotations_fts + knowledge_fts) with fast client-side fallback on web.
 */
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { getStorage, isTauri } from '../storage'

interface OmniboxHit {
  kind: 'book' | 'annotation'
  bookId: string
  title: string
  subtitle: string
  locator?: string
}

const props = defineProps<{ open?: boolean }>()
const emit = defineEmits<{ (e: 'close'): void }>()

const router = useRouter()
const visible = ref(Boolean(props.open))
const query = ref('')
const hits = ref<OmniboxHit[]>([])
const loading = ref(false)
const inputEl = ref<HTMLInputElement | null>(null)
let debounceTimer: ReturnType<typeof setTimeout> | undefined

watch(() => props.open, val => {
  visible.value = Boolean(val)
  if (visible.value) void nextTick(() => inputEl.value?.focus())
})

function close() {
  visible.value = false
  emit('close')
}

async function runSearch() {
  const q = query.value.trim()
  if (!q) { hits.value = []; return }
  loading.value = true
  try {
    if (isTauri()) {
      try {
        const { invoke } = await import('@tauri-apps/api/core')
        const raw = await invoke<string>('native_library_command', {
          command: 'searchKnowledge',
          payload: JSON.stringify({ query: q, limit: 24 }),
        })
        const parsed = JSON.parse(raw)
        if (Array.isArray(parsed?.items)) {
          hits.value = parsed.items.map((it: any) => ({
            kind: it.kind === 'annotation' ? 'annotation' : 'book',
            bookId: String(it.bookId ?? it.id ?? ''),
            title: String(it.title ?? ''),
            subtitle: String(it.snippet ?? it.author ?? ''),
            locator: it.cfi ? String(it.cfi) : undefined,
          }))
          return
        }
        if (Array.isArray(parsed?.books) || Array.isArray(parsed?.annotations) || Array.isArray(parsed?.artifacts)) {
          const out: OmniboxHit[] = []
          for (const b of (parsed.books ?? [])) {
            out.push({
              kind: 'book',
              bookId: String(b.id ?? ''),
              title: String(b.title ?? ''),
              subtitle: String(b.author || b.format?.toUpperCase?.() || ''),
            })
          }
          for (const a of (parsed.annotations ?? [])) {
            out.push({
              kind: 'annotation',
              bookId: String(a.bookId ?? ''),
              title: String(a.bookTitle || '标注'),
              subtitle: String(a.note || a.text || '').slice(0, 100),
              locator: a.cfi ? String(a.cfi) : undefined,
            })
          }
          for (const art of (parsed.artifacts ?? [])) {
            out.push({
              kind: 'annotation',
              bookId: String(art.bookId ?? ''),
              title: String(art.title || 'AI 卡片'),
              subtitle: String(art.content || '').slice(0, 100),
            })
          }
          hits.value = out.slice(0, 24)
          return
        }
      } catch {
        // Fallback to local indexed search
      }
    }
    const storage = await getStorage()
    const needle = q.toLowerCase()
    const books = await storage.listBooks()
    const out: OmniboxHit[] = []
    for (const b of books) {
      if (b.title.toLowerCase().includes(needle) || (b.author || '').toLowerCase().includes(needle)) {
        out.push({ kind: 'book', bookId: b.id, title: b.title, subtitle: b.author || b.format.toUpperCase() })
      }
      if (out.length >= 24) break
    }
    if (out.length < 24 && storage.listAllAnnotations) {
      const anns = await storage.listAllAnnotations()
      const bookById = new Map(books.map(b => [b.id, b]))
      for (const a of anns) {
        if ((a.text || '').toLowerCase().includes(needle) || (a.note || '').toLowerCase().includes(needle)) {
          const bk = bookById.get(a.bookId)
          out.push({
            kind: 'annotation',
            bookId: a.bookId,
            title: bk?.title || '标注',
            subtitle: (a.note || a.text || '').slice(0, 100),
            locator: a.cfi,
          })
          if (out.length >= 24) break
        }
      }
    }
    hits.value = out
  } finally {
    loading.value = false
  }
}

watch(query, () => {
  clearTimeout(debounceTimer)
  debounceTimer = setTimeout(() => { void runSearch() }, 180)
})

function openHit(hit: OmniboxHit) {
  close()
  if (hit.locator) {
    void router.push({ path: `/read/${hit.bookId}`, query: { loc: hit.locator } })
  } else {
    void router.push(`/book/${hit.bookId}`)
  }
}

function onKeydown(e: KeyboardEvent) {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault()
    visible.value = !visible.value
    if (visible.value) void nextTick(() => inputEl.value?.focus())
  } else if (e.key === 'Escape' && visible.value) {
    close()
  }
}

onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  clearTimeout(debounceTimer)
})
</script>

<template>
  <div v-if="visible" class="omnibox-backdrop" @click.self="close">
    <div class="omnibox-dialog dialog" role="dialog" aria-modal="true" aria-label="全库检索">
      <div class="omnibox-head">
        <input
          ref="inputEl"
          v-model="query"
          type="search"
          class="input omnibox-input"
          placeholder="搜索书名、作者、划线与笔记… (Ctrl+K)"
        />
        <button type="button" class="btn btn-sm" @click="close">关闭</button>
      </div>
      <div v-if="loading" class="omnibox-empty">正在检索…</div>
      <div v-else-if="query.trim() && !hits.length" class="omnibox-empty">未找到匹配结果</div>
      <ul v-else class="omnibox-list">
        <li v-for="(hit, idx) in hits" :key="`${hit.kind}-${hit.bookId}-${idx}`">
          <button type="button" class="omnibox-item" @click="openHit(hit)">
            <span class="omnibox-badge">{{ hit.kind === 'book' ? '书籍' : '笔记' }}</span>
            <span class="omnibox-meta">
              <strong>{{ hit.title }}</strong>
              <small>{{ hit.subtitle }}</small>
            </span>
          </button>
        </li>
      </ul>
    </div>
  </div>
</template>

<style scoped>
.omnibox-backdrop {
  position: fixed;
  inset: 0;
  background: var(--overlay);
  display: flex;
  align-items: flex-start;
  justify-content: center;
  padding-top: 10vh;
  z-index: 80;
}
.omnibox-dialog {
  width: min(640px, calc(100vw - 24px));
  background: var(--card);
  color: var(--text);
  border: 2px solid var(--border-strong);
  padding: 12px;
}
.omnibox-head { display: flex; gap: 8px; align-items: center; }
.omnibox-input { flex: 1; min-height: 44px; }
.omnibox-empty { padding: 16px 4px; font-size: 13px; color: var(--text-2); }
.omnibox-list { list-style: none; margin: 8px 0 0; padding: 0; max-height: 55vh; overflow: auto; }
.omnibox-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  text-align: left;
  padding: 10px;
  min-height: 48px;
  background: transparent;
  color: var(--text);
  border: none;
  border-top: 1px solid var(--divider);
  cursor: pointer;
}
.omnibox-item:hover { background: var(--surface-2); }
.omnibox-badge {
  font-size: 11px;
  font-weight: 700;
  padding: 2px 6px;
  border: 1px solid var(--border-strong);
  flex-shrink: 0;
}
.omnibox-meta { display: flex; flex-direction: column; min-width: 0; }
.omnibox-meta strong { font-size: 14px; }
.omnibox-meta small { font-size: 12px; color: var(--text-2); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
</style>
