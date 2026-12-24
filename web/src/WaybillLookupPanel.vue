<script setup lang="ts">
import { onMounted, ref } from 'vue'
import EtaPanel from './EtaPanel.vue'
import ParcelTracePanel from './ParcelTracePanel.vue'
import SettlementLedgerPanel from './SettlementLedgerPanel.vue'
import TripPositionPanel from './TripPositionPanel.vue'
import WaybillBarcodeModal from './WaybillBarcodeModal.vue'
import { ApiError } from './api'
import { actorLabel, displayMeta, eventTitle, getStaffParcel, holderLabel, type StaffParcel } from './parcelBoard'
import { pendingAreaReasons } from './inboundAreaReasons'
import { BEIJING_ZONE } from './stationTime'

const emit = defineEmits<{ sessionExpired: [] }>()
const props = defineProps<{ initialWaybill?: string; dispatcher?: boolean }>()
const waybillNo = ref(props.initialWaybill ?? '')
onMounted(() => { if (props.initialWaybill) void lookup() })
const result = ref<StaffParcel | null>(null)
const showBarcode = ref(false)
const loading = ref(false)
const error = ref('')
const statuses = {
  EXPECTED: '仅应到', PENDING_AREA: '已实收待补分', RECEIVED: '已实收已分区',
  QUARANTINED: '隔离待核', RETURNED_UPSTREAM: '已交回上游', DAMAGED_CLOSED: '已报损结案',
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
    result.value = await getStaffParcel(waybill)
  } catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = failure instanceof ApiError ? failure.message : '暂时无法查件，请重试。'
  } finally {
    loading.value = false
  }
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
        <input v-model="waybillNo" required maxlength="64" autocomplete="off" spellcheck="false">
      </label>
      <button type="submit" :disabled="loading">{{ loading ? '查询中…' : '查询运单' }}</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-if="result" class="lookup-result" aria-live="polite">
      <div class="result-head">
        <code>{{ result.waybillNo }}</code>
        <span class="badge" :class="`badge--${displayMeta(result.displayState).tone}`">
          {{ displayMeta(result.displayState).label }}
        </span>
        <span class="sub-status">{{ statuses[result.status] }}</span>
        <button type="button" class="print-barcode-btn" @click="showBarcode = true">打印条码</button>
      </div>
      <WaybillBarcodeModal
        v-if="showBarcode"
        :title="`运单条码 · ${result.waybillNo}`"
        :items="[{ waybillNo: result.waybillNo, caption: result.area?.name || displayMeta(result.displayState).label }]"
        @close="showBarcode = false"
      />
      <dl>
        <dt>当前保管方</dt>
        <dd>{{ holderLabel(result.holder) }}</dd>
        <dt>收件人</dt>
        <dd>{{ result.recipientName || '—' }} {{ result.maskedPhone }}</dd>
        <dt>派送地址</dt>
        <dd>{{ result.address || '—' }}</dd>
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
      <ParcelTracePanel v-if="result.parcelId" :parcel-id="result.parcelId" @session-expired="emit('sessionExpired')" />
      <SettlementLedgerPanel
        v-if="dispatcher && result.parcelId"
        :key="'settle-' + result.waybillNo"
        :waybill-no="result.waybillNo"
        @session-expired="emit('sessionExpired')"
      />
      <EtaPanel v-if="result.parcelId" :key="result.parcelId" :parcel-id="result.parcelId"
        @session-expired="emit('sessionExpired')" />
      <TripPositionPanel :key="'position-' + result.parcelId" :parcel-id="result.parcelId"
        @session-expired="emit('sessionExpired')" />
      <details v-if="result.events.length" open>
        <summary>履约流水（{{ result.events.length }}）</summary>
        <ul class="event-list">
          <li v-for="(event, index) in result.events" :key="index">
            <time :datetime="event.occurredAt">{{ formatTime(event.occurredAt) }}</time>
            <strong>{{ eventTitle(event.type) }}</strong>
            <span v-if="event.actorName || event.actorRole"> · {{ actorLabel(event.actorName, event.actorRole) }}</span>
          </li>
        </ul>
      </details>
    </div>
  </section>
</template>

<style scoped>
.lookup, .lookup-result, label { display: grid; gap: 10px; }
form { display: flex; gap: 8px; align-items: end; flex-wrap: wrap; }
label { flex: 1 1 180px; font-size: 14px; font-weight: 500; }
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
