<script setup lang="ts">
/**
 * 带档位刻度的滑动条: 默认几档有名字 (如 慢 / 适中 / 快), 点刻度直接到那一档, 也可以拖到两档之间微调。
 * 只显示档位名, 不让读者换算数值 (秒数、百分比)。
 */
import { computed } from 'vue'

const props = defineProps<{
  modelValue: number
  min: number
  max: number
  step?: number
  /** 有名字的档位, value 在 [min, max] 内, 按从左到右排列 */
  stops: Array<{ value: number; label: string }>
  /** 无障碍名称 (读屏读出「速度：适中」) */
  label: string
  /** 滑动条右侧显示的当前值 (如第几档); 不传则不显示 */
  valueText?: string
}>()
const emit = defineEmits<{ 'update:modelValue': [value: number] }>()

const pct = (v: number) => ((v - props.min) / (props.max - props.min)) * 100
/** 当前值最接近的档位 (在两档之间时显示近的那一档) */
const nearest = computed(() => {
  let best = 0
  props.stops.forEach((s, i) => {
    if (Math.abs(s.value - props.modelValue) < Math.abs(props.stops[best].value - props.modelValue)) best = i
  })
  return best
})
const exact = computed(() => Math.abs(props.stops[nearest.value].value - props.modelValue) < (props.step ?? 0.01) / 2)

function onInput(e: Event) {
  const v = Number((e.target as HTMLInputElement).value)
  if (Number.isFinite(v)) emit('update:modelValue', v)
}
function nudge(dir: -1 | 1) {
  const delta = props.step ?? (props.max - props.min) / 10
  const next = Math.max(props.min, Math.min(props.max, Math.round((props.modelValue + dir * delta) * 1000) / 1000))
  if (next !== props.modelValue) emit('update:modelValue', next)
}
</script>

<template>
  <div class="level-slider" :style="{ '--fill': pct(modelValue) + '%' }">
    <div class="ls-track-row">
      <button type="button" class="ls-nudge" :aria-label="label + ' -'" :disabled="modelValue <= min" @click="nudge(-1)">−</button>
      <input
        class="ls-range"
        type="range"
        :min="min"
        :max="max"
        :step="step ?? 0.01"
        :value="modelValue"
        :aria-label="label"
        :aria-valuetext="valueText ? `${valueText} · ${stops[nearest].label}` : stops[nearest].label"
        @input="onInput"
      />
      <button type="button" class="ls-nudge" :aria-label="label + ' +'" :disabled="modelValue >= max" @click="nudge(1)">+</button>
      <span v-if="valueText" class="ls-value" aria-hidden="true">{{ valueText }}</span>
    </div>
    <div class="ls-stops">
      <button
        v-for="(s, i) in stops"
        :key="s.value"
        type="button"
        class="ls-stop"
        :class="{ active: nearest === i, exact: nearest === i && exact }"
        :style="{ left: pct(s.value) + '%' }"
        :aria-pressed="nearest === i && exact"
        @click="emit('update:modelValue', s.value)"
      >
        <span class="ls-tick" aria-hidden="true" />
        <span class="ls-label">{{ s.label }}</span>
      </button>
    </div>
  </div>
</template>

<style scoped>
.level-slider {
  position: relative;
  flex: 1;
  min-width: 0;
  padding: 0 14px;
}
.level-slider:has(.ls-value) {
  padding-right: 44px;
}
.ls-value {
  position: absolute;
  top: 0;
  right: 0;
  width: 36px;
  line-height: 22px;
  text-align: right;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-2);
  font-variant-numeric: tabular-nums;
}
.ls-track-row {
  display: flex;
  align-items: center;
  gap: 8px;
}
.ls-nudge {
  flex: 0 0 auto;
  min-inline-size: var(--eink-hit-target-min, 44px);
  min-block-size: var(--eink-hit-target-min, 44px);
  border: 1px solid var(--border-strong);
  background: var(--card);
  color: var(--text);
  font-size: 18px;
  line-height: 1;
  cursor: pointer;
}
.ls-nudge:active {
  background: var(--eink-solid-black, #000000);
  color: var(--eink-surface-pure, #ffffff);
}
.ls-nudge:disabled {
  color: var(--text-3);
  border-color: var(--border);
  cursor: not-allowed;
}
.ls-range {
  display: block;
  flex: 1;
  min-width: 0;
  width: 100%;
  height: 28px;
  margin: 0;
  accent-color: var(--brand);
  cursor: pointer;
}
.ls-stops {
  position: relative;
  height: 30px;
  margin-top: 2px;
}
.ls-stop {
  position: absolute;
  top: 0;
  transform: translateX(-50%);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  min-width: 34px;
  padding: 0 2px;
  border: none;
  background: none;
  color: var(--text-3);
  font: inherit;
  font-size: 12px;
  line-height: 1.2;
  white-space: nowrap;
  cursor: pointer;
}
.ls-tick {
  width: 2px;
  height: 5px;
  border-radius: 1px;
  background: var(--border);
}
.ls-stop:hover {
  color: var(--text-2);
}
.ls-stop.active {
  color: var(--brand);
  font-weight: 600;
}
.ls-stop.active .ls-tick {
  background: var(--brand);
}
.ls-stop:focus-visible {
  outline: 2px solid var(--border-strong);
  outline-offset: 2px;
  border-radius: var(--radius-sm);
}
@media (hover: none) {
  .ls-range {
    min-block-size: 48px;
  }
  .ls-stop {
    min-inline-size: 48px;
    min-block-size: 48px;
    justify-content: center;
    padding: 4px 6px;
  }
  .ls-stops {
    min-block-size: 48px;
  }
}
</style>
