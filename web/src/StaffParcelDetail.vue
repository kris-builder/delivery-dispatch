<script setup lang="ts">
import { computed, ref } from 'vue'
import EtaPanel from './EtaPanel.vue'
import ParcelTracePanel from './ParcelTracePanel.vue'
import SettlementLedgerPanel from './SettlementLedgerPanel.vue'
import TripPositionPanel from './TripPositionPanel.vue'
import WaybillBarcodeModal from './WaybillBarcodeModal.vue'
import { pendingAreaReasons } from './inboundAreaReasons'
import { actorLabel, displayMeta, eventTitle, holderLabel, type StaffParcel } from './parcelBoard'
import { createStationTime } from './stationTime'

const props = withDefaults(defineProps<{
  parcel: StaffParcel
  canViewSettlement?: boolean
  showBarcodeButton?: boolean
  active?: boolean
  settlementExpanded?: boolean
  hideSettlementToggle?: boolean
}>(), {
  canViewSettlement: false,
  showBarcodeButton: false,
  active: true,
  settlementExpanded: undefined,
  hideSettlementToggle: false,
})

const emit = defineEmits<{
  sessionExpired: []
  'update:settlementExpanded': [expanded: boolean]
}>()

const stationTime = createStationTime()
const showBarcode = ref(false)
const internalSettlement = ref(false)

const isSettlementOpen = computed({
  get: () => props.settlementExpanded !== undefined ? props.settlementExpanded : internalSettlement.value,
  set: value => {
    if (props.settlementExpanded !== undefined) emit('update:settlementExpanded', value)
    else internalSettlement.value = value
  },
})

const INBOUND_LABEL: Record<string, string> = {
  EXPECTED: '仅应到',
  PENDING_AREA: '已实收待补分',
  RECEIVED: '已实收已分区',
  QUARANTINED: '隔离待核',
  RETURNED_UPSTREAM: '已交回上游',
  DAMAGED_CLOSED: '已报损结案',
}

const nextActionHint = computed(() => {
  if (props.parcel.status === 'PENDING_AREA') return '待操作员在「补分与返站」人工补分片区'
  switch (props.parcel.displayState) {
    case 'EXPECTED': return '等待操作员入站扫码实收'
    case 'IN_STATION': return '在站待安排，核对在岗运力或进入人工调度'
    case 'OUT_FOR_DELIVERY': return '配送员派送中，等待签收或登记失败'
    case 'PENDING_STATION_RETURN': return '待配送员带回网点并由操作员扫码收回'
    case 'STATION_RETURNED': return '网点已收回，请核对后续安排或重新调度（不会自动重新授权）'
    case 'IN_TRANSFER': return '转运司机交接中，等待驿站验收'
    case 'AT_PICKUP_STATION': return '驿站已接收，等待备货上架'
    case 'AWAITING_PICKUP': return '驿站已备好，等待收件人取件核销'
    case 'QUARANTINED': return '异常隔离待核，请调度核对放行、退回或报损'
    case 'DELIVERED': return '已签收完结，可核对签收凭证与每票派费流水'
    case 'RETURNED_UPSTREAM': return '已交回上游完结'
    case 'DAMAGED_CLOSED': return '已报损结案'
    default: return '请核对保管与履约记录'
  }
})

const eventsDesc = computed(() => [...(props.parcel.events ?? [])].reverse())
const showEta = computed(() =>
  props.parcel.displayState === 'OUT_FOR_DELIVERY' || props.parcel.displayState === 'DELIVERED',
)
const showTripPosition = computed(() =>
  props.active && props.parcel.displayState === 'OUT_FOR_DELIVERY',
)
</script>

<template>
  <div class="staff-parcel-detail" data-testid="staff-parcel-detail">
    <div class="detail-summary-head">
      <span class="badge" :class="`badge--${displayMeta(parcel.displayState).tone}`">
        {{ displayMeta(parcel.displayState).label }}
      </span>
      <span class="sub-status">{{ INBOUND_LABEL[parcel.status] ?? parcel.status }}</span>
      <button v-if="showBarcodeButton" type="button" class="print-barcode-btn" @click="showBarcode = true">
        打印条码
      </button>
    </div>

    <WaybillBarcodeModal
      v-if="showBarcode"
      :title="`运单条码 · ${parcel.waybillNo}`"
      :items="[{ waybillNo: parcel.waybillNo, caption: parcel.area?.name || displayMeta(parcel.displayState).label }]"
      @close="showBarcode = false"
    />

    <dl class="detail-facts">
      <dt>当前保管方</dt>
      <dd>{{ holderLabel(parcel.holder) }}</dd>
      <dt>下一步动作</dt>
      <dd class="next-action-text">{{ nextActionHint }}</dd>
      <dt>片区</dt>
      <dd>{{ parcel.area?.name ?? '待分区' }}</dd>
      <dt>收件人</dt>
      <dd>{{ parcel.recipientName || '—' }}<template v-if="parcel.maskedPhone"> {{ parcel.maskedPhone }}</template></dd>
      <dt>收件地址</dt>
      <dd>{{ parcel.address || '—' }}</dd>
      <template v-if="parcel.firstReceivedAt">
        <dt>首次有效实收</dt>
        <dd><time :datetime="parcel.firstReceivedAt">{{ stationTime.format(parcel.firstReceivedAt) }}（北京时间）</time></dd>
      </template>
      <template v-if="parcel.receivedBatch">
        <dt>实收批次</dt>
        <dd>{{ parcel.receivedBatch.sourceBatchNo }}</dd>
      </template>
      <template v-else-if="parcel.expectedBatches?.length">
        <dt>应到批次</dt>
        <dd>{{ parcel.expectedBatches.map(b => b.sourceBatchNo).join('、') }}</dd>
      </template>
      <template v-if="parcel.pendingAreaReason">
        <dt>待补分原因</dt>
        <dd>{{ pendingAreaReasons[parcel.pendingAreaReason] }}</dd>
      </template>
    </dl>

    <div v-if="canViewSettlement && !hideSettlementToggle" class="settlement-toggle">
      <button type="button" :aria-expanded="isSettlementOpen" @click="isSettlementOpen = !isSettlementOpen">
        {{ isSettlementOpen ? '收起派费流水' : '查看派费流水' }}
      </button>
      <SettlementLedgerPanel
        v-if="isSettlementOpen"
        :key="'settle-' + parcel.parcelId"
        :waybill-no="parcel.waybillNo"
        @session-expired="emit('sessionExpired')"
      />
    </div>

    <EtaPanel
      v-if="showEta"
      :key="'eta-' + parcel.parcelId"
      :parcel-id="parcel.parcelId"
      @session-expired="emit('sessionExpired')"
    />

    <TripPositionPanel
      v-if="showTripPosition"
      :key="'pos-' + parcel.parcelId"
      :parcel-id="parcel.parcelId"
      :display-state="parcel.displayState"
      :visible="active"
      @session-expired="emit('sessionExpired')"
    />

    <ParcelTracePanel
      :key="'trace-' + parcel.parcelId"
      :parcel-id="parcel.parcelId"
      @session-expired="emit('sessionExpired')"
    />

    <details class="raw-events" data-testid="raw-events-details">
      <summary>原始履约事件（{{ eventsDesc.length }} 条）</summary>
      <p v-if="!eventsDesc.length" class="muted">暂无履约事件。</p>
      <ol v-else class="v-timeline" aria-label="原始履约事件（北京时间）">
        <li v-for="(event, index) in eventsDesc" :key="index" class="v-node" :class="{ latest: index === 0, done: index > 0 }">
          <span class="v-dot" aria-hidden="true" />
          <div class="v-content">
            <div class="v-head">
              <strong>{{ eventTitle(event.type) }}</strong>
              <span v-if="index === 0" class="badge badge--blue">最新</span>
            </div>
            <p v-if="event.actorName || event.actorRole" class="detail-meta">{{ actorLabel(event.actorName, event.actorRole) }}</p>
            <time :datetime="event.occurredAt">{{ stationTime.format(event.occurredAt) }}（北京时间）</time>
          </div>
        </li>
      </ol>
    </details>
  </div>
</template>

<style scoped>
.staff-parcel-detail { display: grid; gap: 10px; min-width: 0; }
.detail-summary-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.sub-status { font-size: 12px; color: var(--c-muted); }
.detail-facts {
  display: grid;
  grid-template-columns: max-content 1fr;
  gap: 5px 12px;
  margin: 0;
  font-size: 13px;
}
.detail-facts dt { color: var(--c-muted); }
.detail-facts dd { margin: 0; overflow-wrap: anywhere; }
.next-action-text { font-weight: 600; color: var(--c-ink-1); }
.settlement-toggle { display: grid; gap: 8px; }
.settlement-toggle > button { justify-self: start; }
.raw-events {
  padding: 8px 10px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
}
.raw-events summary { cursor: pointer; font-size: 13px; font-weight: 500; }
.v-timeline { list-style: none; margin: 8px 0 0; padding: 0; display: grid; gap: 10px; }
.v-node { display: grid; grid-template-columns: 12px 1fr; gap: 8px; }
.v-dot { width: 8px; height: 8px; margin-top: 5px; border-radius: 50%; background: var(--c-hair); }
.v-node.latest .v-dot { background: var(--c-blue, #2563eb); }
.v-head { display: flex; align-items: center; gap: 6px; font-size: 13px; }
.v-content time { font-size: 12px; color: var(--c-muted); }
.detail-meta { margin: 2px 0; font-size: 12px; color: var(--c-muted); }
</style>
