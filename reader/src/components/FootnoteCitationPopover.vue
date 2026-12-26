<script setup lang="ts">
/**
 * Zero-animation, zero-rgba E-Ink footnote/endnote preview card (R1-S2).
 * Works with both same-file inline footnotes and cross-file `useEpubFootnotes` state.
 */
import type { EpubFootnoteState } from '../composables/useEpubFootnotes'

defineProps<{
  footnote: EpubFootnoteState | null
  language?: 'zh' | 'en'
}>()

const emit = defineEmits<{
  (e: 'jump'): void
  (e: 'close'): void
}>()
</script>

<template>
  <div
    v-if="footnote"
    class="epub-footnote-pop card"
    role="dialog"
    aria-modal="false"
    :aria-label="footnote.label || (language === 'en' ? 'Footnote' : '脚注')"
  >
    <div class="epub-footnote-head">
      <strong>{{ footnote.label || (language === 'en' ? 'Footnote' : '脚注') }}</strong>
    </div>
    <p v-if="footnote.loading" class="epub-footnote-text">
      {{ language === 'en' ? 'Loading footnote…' : '正在读取注释…' }}
    </p>
    <p v-else class="epub-footnote-text">{{ footnote.text }}</p>
    <div class="pop-actions">
      <button type="button" class="btn btn-sm" @click="emit('jump')">
        {{ language === 'en' ? 'Go to note' : '跳转原文' }}
      </button>
      <button type="button" class="btn btn-sm btn-primary" @click="emit('close')">
        {{ language === 'en' ? 'Close' : '关闭' }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.epub-footnote-pop {
  position: absolute;
  left: 50%;
  bottom: calc(var(--lr-safe-bottom, 0px) + 64px);
  transform: translateX(-50%);
  width: min(560px, calc(100vw - 24px));
  background: var(--card);
  color: var(--text);
  border: 2px solid var(--border-strong);
  box-shadow: none;
  padding: 12px 14px;
  z-index: 44;
}
.epub-footnote-head {
  font-size: 13px;
  margin-bottom: 6px;
}
.epub-footnote-text {
  margin: 0 0 12px;
  font-size: 14px;
  line-height: 1.6;
  max-height: 36vh;
  overflow: auto;
}
.pop-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
.epub-footnote-pop .btn {
  min-width: 48px;
  min-height: 48px;
}
</style>
