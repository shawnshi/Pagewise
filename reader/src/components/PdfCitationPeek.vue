<script setup lang="ts">
import type { PdfCitationPeekState } from '../composables/usePdfCitationPeek'

defineProps<{
  peek: PdfCitationPeekState | null
}>()

const emit = defineEmits<{
  (e: 'jump', page: number, y: number): void
  (e: 'close'): void
}>()
</script>

<template>
  <aside
    v-if="peek"
    class="pdf-citation-peek"
    role="dialog"
    aria-modal="false"
    :aria-label="peek.label"
  >
    <div class="pdf-citation-peek-head">
      <strong class="pdf-citation-peek-title">{{ peek.label }}</strong>
      <div class="pdf-citation-peek-actions">
        <button
          type="button"
          class="btn btn-sm btn-primary"
          @click="emit('jump', peek.destPage, peek.destY)"
        >
          跳转至第 {{ peek.destPage }} 页
        </button>
        <button
          type="button"
          class="btn btn-sm"
          aria-label="关闭预览"
          @click="emit('close')"
        >
          关闭
        </button>
      </div>
    </div>
    <p v-if="peek.loading" class="pdf-citation-peek-body">正在读取目标页摘录…</p>
    <p v-else-if="peek.excerpt" class="pdf-citation-peek-body">{{ peek.excerpt }}</p>
    <p v-else class="pdf-citation-peek-body">（目标页暂无可提取文字）</p>
  </aside>
</template>

<style scoped>
.pdf-citation-peek {
  position: fixed;
  left: 50%;
  bottom: calc(var(--lr-safe-bottom, 0px) + 72px);
  transform: translateX(-50%);
  width: min(560px, calc(100vw - 24px));
  background: var(--card);
  color: var(--text);
  border: 2px solid var(--border-strong);
  padding: 12px 14px;
  z-index: 42;
}
.pdf-citation-peek-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}
.pdf-citation-peek-title {
  font-size: 14px;
  font-weight: 700;
}
.pdf-citation-peek-actions {
  display: flex;
  gap: 6px;
}
.pdf-citation-peek-body {
  margin: 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--text-2);
  max-height: 120px;
  overflow: auto;
}
</style>
