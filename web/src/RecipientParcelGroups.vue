<script setup lang="ts">
import { classifyFromEventType } from './demoData'
import type { RecipientParcel } from './recipientApi'
import { formatBeijingTime, nodeTitle } from './recipientFormat'

defineProps<{
  groups: { key: string; label: string; tone: string; items: RecipientParcel[] }[]
  busy: boolean
}>()
const emit = defineEmits<{ (e: 'open', parcelId: string): void }>()
</script>

<template>
  <section v-for="group in groups" :key="group.key" class="parcel-group">
    <div class="group-title">
      <span class="badge" :class="`badge--${group.tone}`">{{ group.label }}</span>
      <span class="group-count">{{ group.items.length }} 件</span>
    </div>
    <ul class="parcels">
      <li v-for="parcel in group.items" :key="parcel.parcelId">
        <button type="button" class="parcel-card" :disabled="busy" @click="emit('open', parcel.parcelId)">
          <div class="parcel-row">
            <code class="waybill-code">{{ parcel.waybillNo }}</code>
            <span class="badge" :class="`badge--${classifyFromEventType(parcel.latestEvent?.eventType).tone}`">
              {{ classifyFromEventType(parcel.latestEvent?.eventType).label }}
            </span>
          </div>
          <p class="parcel-latest">{{ parcel.latestEvent ? nodeTitle(parcel.latestEvent) : '暂无可公开的进度' }}</p>
          <p v-if="parcel.latestEvent?.stationName" class="parcel-addr">{{ parcel.latestEvent.stationName }}</p>
          <p v-if="parcel.recipientName || parcel.maskedPhone" class="parcel-addr">
            {{ parcel.recipientName }} {{ parcel.maskedPhone }}
          </p>
          <p v-if="parcel.address" class="parcel-addr">{{ parcel.address }}</p>
          <div class="parcel-foot">
            <time v-if="parcel.latestEvent?.occurredAt" :datetime="parcel.latestEvent.occurredAt">
              {{ formatBeijingTime(parcel.latestEvent.occurredAt) }}
            </time>
            <span class="chevron">详情 ›</span>
          </div>
        </button>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.parcels { display: grid; gap: 10px; margin: 0; padding: 0; list-style: none; }
.parcel-group { display: grid; gap: 8px; }
.group-title { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.group-count { font-size: 12px; color: var(--c-muted); font-family: var(--font-mono); }
.parcel-card {
  width: 100%;
  display: grid;
  gap: 6px;
  padding: 12px 14px;
  text-align: left;
  color: var(--c-text);
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 8px;
}
.parcel-card:hover:not(:disabled) {
  background: var(--c-surface-2);
  border-color: var(--c-brand);
}
.parcel-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.waybill-code {
  display: block;
  font-family: var(--font-mono);
  font-size: 15px;
  font-weight: 700;
  letter-spacing: .03em;
}
.parcel-latest { font-size: 14px; font-weight: 600; color: var(--c-text); }
.parcel-addr {
  font-size: 12px;
  color: var(--c-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.parcel-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--c-muted);
  margin-top: 2px;
}
.chevron { color: var(--c-brand); font-weight: 600; }
</style>