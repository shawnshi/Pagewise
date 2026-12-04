<script setup lang="ts">
import { t } from '../i18n'

export interface TocItem {
  label: string
  href?: string
  subitems?: TocItem[] | null
}

defineProps<{
  items: TocItem[]
  currentHref?: string
  depth?: number
}>()

defineEmits<{
  navigate: [href: string]
}>()
</script>

<template>
  <ul class="toc-list" :style="{ paddingLeft: depth ? '14px' : '0' }">
    <li v-for="(item, i) in items" :key="i">
      <button
        class="toc-item"
        :class="{ active: item.href && item.href === currentHref, disabled: !item.href }"
        :disabled="!item.href"
        :aria-current="item.href && item.href === currentHref ? 'location' : undefined"
        @click="item.href && $emit('navigate', item.href)"
      >
        {{ item.label?.trim() || t('reader.untitled') }}
      </button>
      <TocList
        v-if="item.subitems?.length"
        :items="item.subitems"
        :current-href="currentHref"
        :depth="(depth ?? 0) + 1"
        @navigate="$emit('navigate', $event)"
      />
    </li>
  </ul>
</template>

<style scoped>
.toc-list {
  list-style: none;
}
.toc-item {
  display: block;
  min-height: 48px;
  min-width: 48px;
  overflow-wrap: anywhere;
  width: 100%;
  text-align: left;
  border: none;
  border-bottom: 1px solid color-mix(in srgb, var(--border) 55%, transparent);
  border-inline-start: 3px solid transparent;
  background: none;
  padding: 10px 12px;
  border-radius: 0;
  font-size: 13.5px;
  color: var(--text-2);
  line-height: 1.55;
}
.toc-item:hover {
  background: var(--surface-2);
  color: var(--text);
}
.toc-item.active {
  font-weight: 700;
  border-inline-start-color: var(--text);
  background: var(--surface-2);
  color: var(--text);
}
.toc-item.disabled {
  cursor: default;
  color: var(--text-3);
}
</style>
