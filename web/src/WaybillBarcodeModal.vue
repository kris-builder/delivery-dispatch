<script setup lang="ts">
import { computed, onMounted, onUnmounted } from 'vue'
import { encodeCode128B, type BarcodeLayout } from './barcode128'

export interface PrintableWaybill {
  waybillNo: string
  caption?: string
}

const props = defineProps<{
  title: string
  items: PrintableWaybill[]
}>()

const emit = defineEmits<{ close: [] }>()

const rendered = computed(() =>
  props.items.map(item => {
    try {
      const layout: BarcodeLayout = encodeCode128B(item.waybillNo)
      return { ...item, layout, error: '' }
    } catch (reason) {
      return {
        ...item,
        layout: null,
        error: reason instanceof Error ? reason.message : '条码生成失败',
      }
    }
  }),
)

function triggerPrint() {
  window.print()
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') emit('close')
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown)
  document.body.classList.add('printing-barcodes')
})
onUnmounted(() => {
  window.removeEventListener('keydown', onKeydown)
  document.body.classList.remove('printing-barcodes')
})
</script>

<template>
  <Teleport to="body">
  <div class="barcode-backdrop" role="dialog" aria-modal="true" :aria-label="title" @click.self="emit('close')">
    <div class="barcode-modal">
      <header class="barcode-head no-print">
        <div>
          <h3>{{ title }}</h3>
          <p class="muted">标准 Code 128B 实体条码，可用 USB/蓝牙扫码枪或手机摄像头直接扫描，支持浏览器打印。</p>
        </div>
        <div class="barcode-actions">
          <button type="button" class="primary" @click="triggerPrint">打印条码页</button>
          <button type="button" @click="emit('close')">关闭</button>
        </div>
      </header>
      <div class="barcode-grid">
        <article v-for="entry in rendered" :key="entry.waybillNo" class="barcode-label">
          <div class="label-meta">
            <strong>江岸末端配送</strong>
            <span v-if="entry.caption">{{ entry.caption }}</span>
          </div>
          <svg
            v-if="entry.layout"
            class="barcode-svg"
            :viewBox="`0 0 ${entry.layout.totalModules} 48`"
            preserveAspectRatio="none"
            role="img"
            :aria-label="`运单条码 ${entry.waybillNo}`"
          >
            <rect width="100%" height="100%" fill="#ffffff" />
            <rect
              v-for="(bar, idx) in entry.layout.bars"
              :key="idx"
              :x="bar.x"
              y="2"
              :width="bar.width"
              height="44"
              fill="#000000"
            />
          </svg>
          <p v-else class="error">{{ entry.error }}</p>
          <code class="barcode-text" translate="no">{{ entry.waybillNo }}</code>
        </article>
      </div>
    </div>
  </div>
  </Teleport>
</template>

<style scoped>
.barcode-backdrop {
  position: fixed;
  inset: 0;
  z-index: 120;
  background: rgb(15 23 42 / 55%);
  display: grid;
  place-items: center;
  padding: 16px;
}
.barcode-modal {
  width: min(860px, 100%);
  max-height: 88vh;
  overflow-y: auto;
  background: #fff;
  border-radius: 10px;
  padding: 18px;
  display: grid;
  gap: 14px;
  box-shadow: 0 20px 50px rgb(15 23 42 / 25%);
}
.barcode-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  flex-wrap: wrap;
  gap: 10px;
  border-bottom: 1px solid var(--c-border, #e2e8f0);
  padding-bottom: 10px;
}
.barcode-head h3, .barcode-head p { margin: 0; }
.barcode-actions { display: flex; gap: 8px; }
.barcode-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(240px, 1fr));
  gap: 12px;
}
.barcode-label {
  border: 1px dashed #64748b;
  border-radius: 6px;
  padding: 12px;
  display: grid;
  gap: 6px;
  justify-items: center;
  background: #fff;
  break-inside: avoid;
}
.label-meta {
  width: 100%;
  display: flex;
  justify-content: space-between;
  gap: 6px;
  font-size: 12px;
  color: #334155;
}
.barcode-svg {
  width: 100%;
  height: 64px;
  display: block;
}
.barcode-text {
  font-size: 15px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: #0f172a;
}
@media print {
  .no-print { display: none !important; }
  .barcode-backdrop { position: static; background: #fff; padding: 0; }
  .barcode-modal { max-height: none; overflow: visible; box-shadow: none; padding: 0; width: 100%; }
}
</style>

<style>
@media print {
  body.printing-barcodes > *:not(.barcode-backdrop) {
    display: none !important;
  }
}
</style>
