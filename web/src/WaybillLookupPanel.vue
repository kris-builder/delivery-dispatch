<script setup lang="ts">
import { ref } from 'vue'
import EtaPanel from './EtaPanel.vue'
import TripPositionPanel from './TripPositionPanel.vue'
import { ApiError, requestJson } from './api'
import { classifyFromEventType, DEMO_WAYBILLS, DEMO_WAYBILL_MAP } from './demoData'
import { pendingAreaReasons, type PendingAreaReason } from './inboundAreaReasons'
import { BEIJING_ZONE } from './stationTime'

interface Batch {
  id: string
  sourceBatchNo: string
}

interface Waybill {
  parcelId: string
  waybillNo: string
  status: 'EXPECTED' | 'PENDING_AREA' | 'RECEIVED' | 'QUARANTINED' | 'RETURNED_UPSTREAM'
  firstReceivedAt: string | null
  receivedBatch: Batch | null
  area: { name: string } | null
  pendingAreaReason: PendingAreaReason | null
  expectedBatches: Batch[]
  events: { type: string; occurredAt: string }[]
}

const emit = defineEmits<{ sessionExpired: [] }>()
const waybillNo = ref('')
const result = ref<Waybill | null>(null)
const loading = ref(false)
const error = ref('')
const statuses = {
  EXPECTED: '仅应到', PENDING_AREA: '已实收待补分', RECEIVED: '已实收已分区',
  QUARANTINED: '隔离待核', RETURNED_UPSTREAM: '已交回上游',
}
const eventNames: Record<string, string> = {
  INBOUND_RECEIVED: '入站实收',
  MANUAL_AREA_ASSIGNED: '人工补分',
  INBOUND_QUARANTINED: '破损实收隔离',
  INBOUND_RETURNED_UPSTREAM: '交回上游',
  HOME_PICKUP_AUTHORIZED: '已发布领件授权',
  COURIER_PICKED_UP: '配送员已领件',
  COURIER_LOAD_RETURNED: '配送员装车回库',
  DELIVERED_TO_RECIPIENT: '已签收',
  DELIVERY_FAILED: '投递失败 · 待返站',
  STATION_RETURN_RECEIVED: '网点已收回',
}
const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  dateStyle: 'medium', timeStyle: 'medium', timeZone: BEIJING_ZONE,
})

async function lookup() {
  const waybill = waybillNo.value.trim()
  if (!waybill || loading.value) return
  result.value = null
  error.value = ''
  loading.value = true
  try {
    const query = new URLSearchParams({ waybillNo: waybill })
    result.value = await requestJson<Waybill>(`/staff/parcels?${query}`)
  } catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = failure instanceof ApiError ? failure.message : '暂时无法查件，请重试。'
  } finally {
    loading.value = false
  }
}

function quickLookup(wb: string) {
  waybillNo.value = wb
  void lookup()
}

function formatTime(value: string) {
  return `${timeFormatter.format(new Date(value))} (+08:00)`
}
</script>

<template>
  <section class="panel lookup" aria-labelledby="waybill-heading">
    <h2 id="waybill-heading">网点内部查件</h2>
    <form @submit.prevent="lookup">
      <label>
        完整运单号
        <input v-model="waybillNo" required maxlength="64" autocomplete="off" spellcheck="false" placeholder="输入或点选下方演示单号…">
      </label>
      <button type="submit" :disabled="loading">{{ loading ? '查询中…' : '查询运单' }}</button>
    </form>
    <div class="quick-chips" aria-label="演示运单快捷查询">
      <span class="chip-label">快捷查件：</span>
      <button
        v-for="item in DEMO_WAYBILLS.slice(0, 4)"
        :key="item.waybillNo"
        type="button"
        class="chip"
        :disabled="loading"
        @click="quickLookup(item.waybillNo)"
      >
        {{ item.waybillNo.slice(-4) }} · {{ item.recipientName }}
      </button>
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-if="result" class="lookup-result" aria-live="polite">
      <div class="result-head">
        <code>{{ result.waybillNo }}</code>
        <span class="badge" :class="`badge--${classifyFromEventType(result.events.at(-1)?.type).tone}`">
          {{ classifyFromEventType(result.events.at(-1)?.type).label }}
        </span>
        <span class="sub-status">{{ statuses[result.status] }}</span>
      </div>
      <dl>
        <template v-if="DEMO_WAYBILL_MAP.get(result.waybillNo)">
          <dt>收件人</dt>
          <dd>{{ DEMO_WAYBILL_MAP.get(result.waybillNo)?.recipientName }}（{{ DEMO_WAYBILL_MAP.get(result.waybillNo)?.maskedPhone }}）</dd>
          <dt>派送地址</dt>
          <dd>{{ DEMO_WAYBILL_MAP.get(result.waybillNo)?.address }}</dd>
        </template>
        <dt>首次有效实收</dt>
        <dd><time v-if="result.firstReceivedAt" :datetime="result.firstReceivedAt">{{ formatTime(result.firstReceivedAt) }}</time><span v-else>尚未实收</span></dd>
        <template v-if="result.receivedBatch">
          <dt>实收批次</dt>
          <dd>{{ result.receivedBatch.sourceBatchNo }}</dd>
        </template>
        <template v-else>
          <dt>应到批次</dt>
          <dd>{{ result.expectedBatches.map(batch => batch.sourceBatchNo).join('、') || '暂无' }}</dd>
        </template>
        <template v-if="result.area">
          <dt>当前片区</dt>
          <dd>{{ result.area.name }}</dd>
        </template>
        <template v-if="result.pendingAreaReason">
          <dt>待补分原因</dt>
          <dd>{{ pendingAreaReasons[result.pendingAreaReason] }}</dd>
        </template>
      </dl>
      <EtaPanel v-if="result.parcelId" :key="result.parcelId" :parcel-id="result.parcelId"
        @session-expired="emit('sessionExpired')" />
      <TripPositionPanel :key="'position-' + result.parcelId" :parcel-id="result.parcelId"
        @session-expired="emit('sessionExpired')" />
      <details v-if="result.events.length" open>
        <summary>履约流水（{{ result.events.length }}）</summary>
        <ul class="event-list">
          <li v-for="(event, index) in result.events" :key="index">
            <time :datetime="event.occurredAt">{{ formatTime(event.occurredAt) }}</time>
            <strong>{{ eventNames[event.type] ?? event.type }}</strong>
          </li>
        </ul>
      </details>
    </div>
    <p v-else-if="!loading && !error" class="empty-note">输入运单号或点击上方快捷单号，查看完整履约轨迹。</p>
  </section>
</template>

<style scoped>
.lookup, .lookup-result, label { display: grid; gap: 10px; }
form { display: flex; gap: 8px; align-items: end; flex-wrap: wrap; }
label { flex: 1 1 180px; font-size: 14px; font-weight: 500; }
.quick-chips { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.chip-label { font-size: 12px; color: var(--c-muted); }
.chip { min-height: 30px; padding: 3px 10px; font-size: 12px; border-radius: 3px; font-family: var(--font-mono); }
.result-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.result-head code { font-size: 16px; font-weight: 700; letter-spacing: .03em; }
.sub-status { font-size: 12px; color: var(--c-muted); }
dl { display: grid; grid-template-columns: max-content 1fr; gap: 6px 14px; margin: 0; font-size: 14px; }
dt { color: var(--c-muted); }
dd { margin: 0; overflow-wrap: anywhere; }
details { padding: 10px 12px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); }
details summary { font-size: 14px; }
.event-list { margin: 8px 0 0; padding-left: 18px; display: grid; gap: 4px; font-size: 13px; }
.event-list time { color: var(--c-muted); margin-right: 8px; font-family: var(--font-mono); font-size: 12px; }
</style>
