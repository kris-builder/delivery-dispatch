<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import { pendingAreaReasons, type PendingAreaReason } from './inboundAreaReasons'
import AreaAssignmentPanel from './AreaAssignmentPanel.vue'
import SortCreditsPanel from './SortCreditsPanel.vue'
import WaybillLookupPanel from './WaybillLookupPanel.vue'
import QuarantineReviewPanel from './QuarantineReviewPanel.vue'
import WaybillBarcodeModal from './WaybillBarcodeModal.vue'
import { createStationTime } from './stationTime'
import { type ParcelFilter } from './parcelBoard'


interface BatchSummary {
  id: string
  sourceBatchNo: string
  expectedCount: number
  receivedCount: number
}

interface BatchDetail extends BatchSummary {
  assignedCount: number
  pendingAreaCount: number
  sortCreditCount: number
  expected: { waybillNo: string; street: string | null; community: string | null; progress: string }[]
  quarantines: Quarantine[]
  quarantineReviews: QuarantineReview[]
}

interface Receipt {
  status: 'RECEIVED' | 'PENDING_AREA' | 'ALREADY_RECEIVED' | 'QUARANTINED' | 'RETURNED_UPSTREAM' | 'DAMAGED_CLOSED'
  waybillNo: string
  area: { id: string; name: string } | null
  pendingAreaReason: PendingAreaReason | null
}

interface Scan {
  waybillNo: string
  key: string
  quarantineKey?: string
  autoResolved?: boolean
}

const quarantineNames = { DAMAGED: '已识别破损', MISSING_LABEL: '缺单号', UNLISTED: '清单外暂存' }
type QuarantineKind = keyof typeof quarantineNames
interface Quarantine {
  id: string
  kind: QuarantineKind
  waybillNo: string | null
  temporaryNo: string | null
  note: string
  evidenceRef: string | null
  reportedBy: string
  reportedAt: string
  status: 'UPSTREAM_REVIEW' | 'RELEASED' | 'RETURNED' | 'DAMAGED_CLOSED'
}
interface QuarantineReview {
  quarantineId: string
  waybillNo: string | null
  targetBatchId: string | null
  evidence: string
  verifiedAt: string
  reviewedBy: string
}
interface QuarantineDraft {
  kind: QuarantineKind
  waybillNo: string
  note: string
  evidenceRef: string
  physicalConfirmed: boolean
}

const props = defineProps<{ dispatcher: boolean; mobile?: boolean; showcase?: boolean; accountScope?: string }>()
const emit = defineEmits<{ sessionExpired: []; credited: []; openParcels: [filter: ParcelFilter] }>()
const root = '/staff/inbound-batches'
const batches = ref<BatchSummary[]>([])
const selected = ref('')
const batchSelect = ref<HTMLSelectElement | null>(null)
const detail = ref<BatchDetail | null>(null)
const loading = ref(false)
const error = ref('')
const scanning = ref(false)
const scanInput = ref<HTMLInputElement | null>(null)
const waybill = ref('')
const queue = ref<Scan[]>([])
const sending = ref(false)
const blocked = ref('')
const awaitingQuarantineConfirmation = ref(false)
const history = ref<{ key: string; waybill: string; message: string; errorCode?: string | null }[]>([])
const creditRevision = ref(0)
const stationTime = createStationTime()
const quarantineDraft = ref<QuarantineDraft | null>(null)
const quarantineAttempt = ref<{ key: string; body: Omit<QuarantineDraft, 'waybillNo'> & { waybillNo?: string } } | null>(null)
const quarantineSaving = ref(false)
const quarantineMessage = ref('')
const quarantineError = ref('')
const reviewing = ref<Quarantine | null>(null)
const quarantineDetails = ref<HTMLDetailsElement | null>(null)
const showBarcodeSheet = ref(false)
const barcodeItems = computed(() =>
  (detail.value?.expected ?? []).map(line => ({
    waybillNo: line.waybillNo,
    caption: [progressLabels[line.progress] ?? line.progress, line.community].filter(Boolean).join(' · '),
  })),
)
const stageSegments = computed(() => {
  const total = Math.max(1, detail.value?.expectedCount ?? 0)
  const items = [
    { key: 'delivered', label: '已签收', count: countStage('DELIVERED'), color: '#16a34a', core: true },
    { key: 'delivering', label: '配送中', count: countStage('OUT_FOR_DELIVERY'), color: '#2563eb', core: true },
    { key: 'ready', label: '待领件', count: countStage('READY'), color: '#0ea5e9', core: true },
    { key: 'pendingReturn', label: '待返站', count: countStage('PENDING_STATION_RETURN'), color: '#dc2626', core: true },
    { key: 'stationReturned', label: '网点已收回', count: countStage('STATION_RETURNED'), color: '#0f766e', core: true },
    { key: 'quarantined', label: '隔离待处理', count: countStage('QUARANTINED'), color: '#b45309', core: true },
    { key: 'pendingArea', label: '待补分', count: countStage('PENDING_AREA'), color: '#f59e0b', core: false },
    { key: 'inStation', label: '在站待安排', count: countStage('IN_STATION'), color: '#38bdf8', core: false },
    { key: 'transfer', label: '驿站/转运', count: countStage('IN_TRANSFER') + countStage('AT_PICKUP_STATION'), color: '#7c3aed', core: false },
    {
      key: 'closed',
      label: '退回/报损',
      count: countStage('RETURNED_UPSTREAM') + countStage('DAMAGED_CLOSED'),
      color: '#64748b',
      core: false,
    },
    { key: 'expected', label: '待实收', count: countStage('EXPECTED'), color: '#94a3b8', core: false },
  ]
  return items.map(seg => ({ ...seg, pct: Math.round((seg.count / total) * 1000) / 10 }))
})
const visibleStatusBadges = computed(() =>
  stageSegments.value.filter(seg => seg.core || seg.count > 0),
)
const openQuarantineCount = computed(() =>
  (detail.value?.quarantines ?? []).filter(q => q.status === 'UPSTREAM_REVIEW').length,
)
function jumpToAnomaly(kind: 'pendingArea' | 'pendingReturn' | 'quarantine') {
  if (kind === 'quarantine') {
    if (quarantineDetails.value) {
      quarantineDetails.value.open = true
      quarantineDetails.value.scrollIntoView?.({ behavior: 'smooth', block: 'nearest' })
      return
    }
    if (props.dispatcher) emit('openParcels', { displayState: 'QUARANTINED' })
    return
  }
  if (props.dispatcher) {
    if (kind === 'pendingReturn') {
      emit('openParcels', { displayState: 'PENDING_STATION_RETURN' })
    } else {
      const pendingLine = detail.value?.expected.find(line => line.progress === 'PENDING_AREA')
      emit('openParcels', pendingLine && detail.value?.pendingAreaCount === 1
        ? { q: pendingLine.waybillNo }
        : { displayState: 'IN_STATION' })
    }
  } else {
    const target = document.getElementById('op-aux')
    if (target instanceof HTMLDetailsElement) target.open = true
    target?.scrollIntoView?.({ behavior: 'smooth', block: 'start' })
  }
}
const batchLocked = computed(() =>
  scanning.value || sending.value || queue.value.length > 0 || !!quarantineDraft.value || !!reviewing.value,
)
const quarantineStatuses = {
  UPSTREAM_REVIEW: '上游交接待核', RELEASED: '已核对放行', RETURNED: '已交回上游', DAMAGED_CLOSED: '已报损结案',
}
const quarantineRows = computed(() => {
  const reviews = new Map(detail.value?.quarantineReviews.map(review => [review.quarantineId, review]))
  return (detail.value?.quarantines ?? []).map(item => ({ ...item, review: reviews.get(item.id) }))
})
const quarantineCounts = computed(() => {
  const counts = { DAMAGED: 0, MISSING_LABEL: 0, UNLISTED: 0 }
  for (const item of detail.value?.quarantines ?? []) counts[item.kind]++
  return counts
})
// 最近一次扫码的运单命中演示偏好时，展示分拣强提醒（真实偏好以后端下发为准）

function showError(reason: unknown) {
  if (reason instanceof ApiError && reason.status === 401) {
    emit('sessionExpired')
    return
  }
  const message = reason instanceof ApiError ? reason.message : '无法读取批次，请重试。'
  error.value = reason instanceof ApiError && reason.requestId ? `${message}（请求号 ${reason.requestId}）` : message
}

async function loadBatches() {
  batches.value = await requestJson<BatchSummary[]>(root)
  if (!batches.value.some(batch => batch.id === selected.value)) {
    selected.value = batches.value[0]?.id ?? ''
  }
  detail.value = selected.value ? await requestJson<BatchDetail>(`${root}/${selected.value}`) : null
}

async function run(action: () => Promise<void>) {
  error.value = ''
  loading.value = true
  try {
    await action()
  } catch (reason) {
    showError(reason)
  } finally {
    loading.value = false
  }
}

function onVisibilitySync() {
  if (typeof document !== 'undefined' && document.visibilityState === 'visible' && props.dispatcher && !batchLocked.value && !loading.value) {
    void run(loadBatches)
  }
}

onMounted(() => {
  void run(loadBatches)
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', onVisibilitySync)
  }
})
onUnmounted(() => {
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', onVisibilitySync)
  }
})

function loadSelected() {
  traced.value = ''
  detail.value = null
  history.value = []
  quarantineMessage.value = ''
  return run(async () => {
    detail.value = selected.value ? await requestJson<BatchDetail>(`${root}/${selected.value}`) : null
  })
}

const traced = ref('')
const retryKey = props.accountScope ? 'inbound-live:' + props.accountScope : ''
const liveRequest = ref(retryKey ? sessionStorage.getItem(retryKey) ?? '' : '')
function clearLiveRequest() {
  liveRequest.value = ''
  if (retryKey) sessionStorage.removeItem(retryKey)
}
const progressLabels: Record<string, string> = {
  EXPECTED: '待实收', PENDING_AREA: '待补分', IN_STATION: '在站待安排', READY: '待领件',
  OUT_FOR_DELIVERY: '配送中', DELIVERED: '已签收', PENDING_STATION_RETURN: '待返站',
  STATION_RETURNED: '网点已收回', IN_TRANSFER: '转运中', AT_PICKUP_STATION: '驿站保管',
  QUARANTINED: '隔离待处理', RETURNED_UPSTREAM: '已退回', DAMAGED_CLOSED: '破损结案',
}
function countStage(stage: string) {
  return detail.value?.expected.filter(line => line.progress === stage).length ?? 0
}

function createLiveBatch() {
  if (loading.value) return
  liveRequest.value ||= Array.from(crypto.getRandomValues(new Uint32Array(2)),
    value => String(value % 1000000).padStart(6, '0')).join('')
  return run(async () => {
    if (retryKey) sessionStorage.setItem(retryKey, liveRequest.value)
    const batch = await postJson<BatchDetail>(`${root}/live`, { requestId: liveRequest.value })
      .catch(reason => {
        if (reason instanceof ApiError && reason.status === 409) clearLiveRequest()
        throw reason
      })
    clearLiveRequest()
    traced.value = ''
    selected.value = batch.id
    detail.value = batch
    await loadBatches()
  })
}

function startScanning() {
  scanning.value = true
  void nextTick(() => scanInput.value?.focus())
}

function stopScanning() {
  scanning.value = false
}

function queueScan() {
  const value = waybill.value.trim()
  if (!value || !scanning.value || quarantineSaving.value || awaitingQuarantineConfirmation.value) return
  queue.value.push({ waybillNo: value, key: crypto.randomUUID() })
  waybill.value = ''
  scanInput.value?.focus()
  void sendQueued()
}

function resultMessage(receipt: Receipt) {
  if (receipt.status === 'QUARANTINED') return '已隔离 · 上游交接待核'
  if (receipt.status === 'RETURNED_UPSTREAM') return quarantineStatuses.RETURNED
  if (receipt.status === 'DAMAGED_CLOSED') return quarantineStatuses.DAMAGED_CLOSED
  const area = receipt.area?.name
  if (receipt.status === 'ALREADY_RECEIVED') {
    return area ? `重复扫码 · ${area}` : '重复扫码 · 待补分'
  }
  if (area) return area
  return receipt.pendingAreaReason ? `已实收待补分 · ${pendingAreaReasons[receipt.pendingAreaReason]}` : '已实收待补分'
}

function addResult(scan: Scan, message: string, errorCode?: string | null) {
  history.value = [{ key: scan.key, waybill: scan.waybillNo, message, errorCode },
    ...history.value.filter(result => result.key !== scan.key)].slice(0, 8)
}

async function sendQueued() {
  if (sending.value || blocked.value || awaitingQuarantineConfirmation.value || !queue.value.length || props.dispatcher) return
  sending.value = true
  let creditsChanged = false
  try {
    while (queue.value.length) {
      const scan = queue.value[0]
      const path = `${root}/${selected.value}`
      let receipt: Receipt
      try {
        const body = scan.quarantineKey
          ? { waybillNo: scan.waybillNo, quarantineIfUnlisted: true }
          : { waybillNo: scan.waybillNo }
        receipt = await postJson<Receipt>(`${path}/receipts`, body, {
          operationKey: scan.quarantineKey ?? scan.key,
          signal: AbortSignal.timeout(8000),
        })
      } catch (reason) {
        if (reason instanceof ApiError && reason.status === 401) {
          emit('sessionExpired')
          return
        }
        if (!(reason instanceof ApiError) || reason.status >= 500 || reason.code === 'CSRF_INVALID') {
          const note = reason instanceof ApiError ? reason.message : '提交结果待确认。'
          blocked.value = `${scan.waybillNo} · ${note}`
          return
        }
        // 扫到另一批次的应到件：自动定位对应批次并重试，免去手工选批次。
        if (reason.status === 409 && reason.code === 'INBOUND_BATCH_MISMATCH' && !scan.autoResolved) {
          const target = await resolveBatchForWaybill(scan.waybillNo)
          if (target) {
            scan.autoResolved = true
            selected.value = target
            try {
              detail.value = await requestJson<BatchDetail>(`${root}/${target}`, { signal: AbortSignal.timeout(5000) })
            } catch (refreshFailure) {
              showError(refreshFailure)
            }
            continue
          }
        }
        addResult(scan, reason.message, reason.code ?? 'REQUEST_FAILED')
        if (reason.status === 409 && reason.code === 'WAYBILL_NOT_EXPECTED' && !scan.quarantineKey) {
          awaitingQuarantineConfirmation.value = true
          return
        }
        queue.value.shift()
        continue
      }
      addResult(scan, resultMessage(receipt))
      creditsChanged ||= receipt.status === 'RECEIVED'
      queue.value.shift()
      try {
        detail.value = await requestJson<BatchDetail>(path, { signal: AbortSignal.timeout(5000) })
        error.value = ''
      } catch (reason) {
        showError(reason)
      }
    }
  } finally {
    sending.value = false
    if (creditsChanged) {
      creditRevision.value++
      emit('credited')
    }
  }
}

// 缓存各批次应到运单集合，扫码命中其他批次时据此自动切换（应到清单静态，可缓存）。
const batchWaybills = new Map<string, Set<string>>()
async function resolveBatchForWaybill(waybillNo: string): Promise<string | null> {
  for (const batch of batches.value) {
    if (batch.id === selected.value) continue
    let set = batchWaybills.get(batch.id)
    if (!set) {
      try {
        const candidate = await requestJson<BatchDetail>(`${root}/${batch.id}`, { signal: AbortSignal.timeout(5000) })
        set = new Set(candidate.expected.map(line => line.waybillNo))
        batchWaybills.set(batch.id, set)
      } catch (reason) {
        if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
        continue
      }
    }
    if (set.has(waybillNo)) return batch.id
  }
  return null
}

function confirmUnlisted() {
  if (!awaitingQuarantineConfirmation.value || sending.value) return
  queue.value[0].quarantineKey = crypto.randomUUID()
  awaitingQuarantineConfirmation.value = false
  if (scanning.value) scanInput.value?.focus()
  void sendQueued()
}

function skipUnlisted() {
  if (!awaitingQuarantineConfirmation.value || sending.value) return
  queue.value.shift()
  awaitingQuarantineConfirmation.value = false
  if (scanning.value) scanInput.value?.focus()
  void sendQueued()
}

function retryScan() {
  blocked.value = ''
  if (scanning.value) scanInput.value?.focus()
  void sendQueued()
}

function refreshAfterAssignment() {
  creditRevision.value++
  emit('credited')
  return run(loadBatches)
}

function refreshAfterReview() {
  reviewing.value = null
  emit('credited')
  return run(loadBatches)
}

defineExpose({ refresh: () => run(loadBatches) })

function switchBatch() {
  stopScanning()
  void nextTick(() => batchSelect.value?.focus())
}

function beginQuarantine(kind: QuarantineKind, waybillNo = '') {
  quarantineDraft.value = { kind, waybillNo, note: '', evidenceRef: '', physicalConfirmed: false }
  quarantineMessage.value = ''
  quarantineError.value = ''
}

async function saveQuarantine() {
  const draft = quarantineDraft.value
  if (!draft || quarantineSaving.value || sending.value || queue.value.length) return
  const attempt = quarantineAttempt.value ?? {
    key: crypto.randomUUID(),
    body: {
      ...draft, waybillNo: draft.kind === 'MISSING_LABEL' ? undefined : draft.waybillNo.trim(),
      note: draft.note.trim(), evidenceRef: draft.evidenceRef.trim(),
    },
  }
  quarantineAttempt.value = attempt
  quarantineSaving.value = true
  quarantineError.value = ''
  try {
    const path = `${root}/${selected.value}`
    const result = await postJson<Quarantine>(`${path}/quarantines`, attempt.body, {
      operationKey: attempt.key, signal: AbortSignal.timeout(8000),
    })
    quarantineDraft.value = null
    quarantineAttempt.value = null
    quarantineMessage.value = `${result.waybillNo ?? result.temporaryNo} 已登记 · ${quarantineNames[result.kind]}`
    await run(async () => { detail.value = await requestJson<BatchDetail>(path) })
    if (scanning.value) scanInput.value?.focus()
  } catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    if (failure instanceof ApiError && failure.status < 500 && failure.code !== 'CSRF_INVALID') {
      quarantineAttempt.value = null
    }
    quarantineError.value = failure instanceof ApiError ? failure.message : '登记结果待确认，请用原操作重试。'
  } finally {
    quarantineSaving.value = false
  }
}
</script>

<template>
  <section class="panel inbound" :class="{ mobile }">
    <div class="inbound-header">
      <h2>网点入站</h2>
      <button type="button" :disabled="loading || batchLocked" @click="run(loadBatches)">刷新批次</button>
      <button v-if="detail && detail.expected.length && !mobile" type="button" @click="showBarcodeSheet = true">
        打印运单条码
      </button>
      <button v-if="dispatcher && showcase" class="primary" :disabled="loading" type="button" @click="createLiveBatch">
        {{ liveRequest ? '重试本次预报' : '接收新预报（3 票）' }}
      </button>
    </div>
    <label v-if="batches.length">
      应到批次
      <select ref="batchSelect" v-model="selected" :disabled="loading || batchLocked" @change="loadSelected">
        <option v-for="batch in batches" :key="batch.id" :value="batch.id">{{ batch.sourceBatchNo }}</option>
      </select>
    </label>
    <p v-else-if="!loading && !error">本网点暂无应到批次。</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-if="detail" class="inbound-detail">
      <div class="inbound-totals">
        <p>应到 <strong>{{ detail.expectedCount }}</strong></p>
        <p>实收 <strong>{{ detail.receivedCount }}</strong></p>
        <p v-if="!mobile">已分区 <strong>{{ detail.assignedCount }}</strong></p>
        <p>待分区 <strong>{{ detail.pendingAreaCount }}</strong></p>
        <p v-if="!mobile">有效分拣件数 <strong>{{ detail.sortCreditCount }}</strong></p>
      </div>
      <section v-if="dispatcher || (showcase && detail.sourceBatchNo.startsWith('LIVE-'))" class="batch-progress" aria-label="本批履约进度">
        <div class="batch-headline">
          <strong>已签收 {{ countStage('DELIVERED') }} / {{ detail.expectedCount }}</strong>
          <code v-if="showcase && detail.sourceBatchNo.startsWith('LIVE-')">{{ detail.sourceBatchNo }}</code>
        </div>
        <div class="stage-bar" role="img" :aria-label="`已签收 ${countStage('DELIVERED')} / ${detail.expectedCount}`">
          <span
            v-for="seg in stageSegments.filter(s => s.count > 0)"
            :key="seg.key"
            class="stage-seg"
            :style="{ width: `${seg.pct}%`, background: seg.color }"
            :title="`${seg.label} ${seg.count} 票 (${seg.pct}%)`"
          />
        </div>
        <div class="stage-legend" aria-label="批次状态统计">
          <span v-for="seg in visibleStatusBadges" :key="seg.key" class="legend-item" :data-stage-count="seg.key">
            <i :style="{ background: seg.color }" aria-hidden="true" />{{ seg.label }} {{ seg.count }}
          </span>
        </div>
        <div v-if="detail.pendingAreaCount || countStage('PENDING_STATION_RETURN') || countStage('QUARANTINED') || openQuarantineCount" class="anomaly-strip" role="status">
          <button v-if="detail.pendingAreaCount" type="button" class="anomaly-btn" @click="jumpToAnomaly('pendingArea')">
            待补分 {{ detail.pendingAreaCount }} 票 →
          </button>
          <button v-if="countStage('PENDING_STATION_RETURN')" type="button" class="anomaly-btn" @click="jumpToAnomaly('pendingReturn')">
            待返站 {{ countStage('PENDING_STATION_RETURN') }} 票 →
          </button>
          <button v-if="countStage('QUARANTINED') || openQuarantineCount" type="button" class="anomaly-btn" @click="jumpToAnomaly('quarantine')">
            隔离待处理 {{ Math.max(countStage('QUARANTINED'), openQuarantineCount) }} 票 →
          </button>
        </div>
        <template v-if="showcase && detail.sourceBatchNo.startsWith('LIVE-')">
          <p v-if="detail.pendingAreaCount" class="batch-tip">第三票地址待核实。确认后请在「补分与返站」补分至东片区。</p>
          <p v-else-if="detail.receivedCount < detail.expectedCount" class="muted">合成预报已确认上门。开始扫码后可点选运单模拟扫码，也可手输单号回车。</p>
          <p v-else-if="countStage('DELIVERED') === detail.expectedCount" class="batch-complete">本批全部签收，可按运单核对交付方式。</p>
        </template>
        <ul v-if="dispatcher || (showcase && detail.sourceBatchNo.startsWith('LIVE-'))" class="batch-lines">
          <li v-for="line in detail.expected" :key="line.waybillNo">
            <code>{{ line.waybillNo }}</code>
            <span>{{ progressLabels[line.progress] ?? '待核实' }}</span>
            <span v-if="!mobile && (line.street || line.community)" class="line-addr">
              {{ [line.street, line.community].filter(Boolean).join(' ') }}
            </span>
            <button v-if="dispatcher" type="button" @click="traced = traced === line.waybillNo ? '' : line.waybillNo">
              {{ traced === line.waybillNo ? '收起追溯' : '逐票追溯' }}
            </button>
            <button v-if="!dispatcher && scanning && showcase && detail.sourceBatchNo.startsWith('LIVE-')" type="button" :disabled="sending || !!blocked || !!queue.length"
              @click="waybill = line.waybillNo; queueScan()">扫码</button>
          </li>
        </ul>
      </section>
      <p v-if="dispatcher && countStage('IN_STATION')" class="muted">
        本批有 {{ countStage('IN_STATION') }} 票在站待安排。请核对配送约定、片区和在岗人员，必要时进入调度计划。
      </p>
      <WaybillLookupPanel v-if="dispatcher && traced" :key="traced" :initial-waybill="traced" :dispatcher="true"
                          @session-expired="emit('sessionExpired')" />
      <WaybillBarcodeModal
        v-if="showBarcodeSheet && detail"
        :title="`批次条码打印 · ${detail.sourceBatchNo}`"
        :items="barcodeItems"
        @close="showBarcodeSheet = false"
      />
      <!-- 手机端：扫完即大字高亮目标片区/格口 -->
      <div v-if="mobile && history.length" class="scan-display" :class="{ rejected: history[0].errorCode }" aria-live="polite">
        <code>{{ history[0].waybill }}</code>
        <strong>{{ history[0].message }}</strong>
      </div>
      <div v-if="!dispatcher" class="scan-controls">
        <button v-if="!scanning" type="button" class="scan-start" :disabled="loading" @click="startScanning">开始扫码</button>
        <form v-else class="scan-form" @submit.prevent="queueScan">
          <label>
            扫码或手输运单号（支持扫码枪回车直录）
            <input ref="scanInput" v-model="waybill" :readonly="awaitingQuarantineConfirmation"
                   maxlength="64" autocomplete="off" spellcheck="false" placeholder="扫码枪扫入或手输运单号后回车">
          </label>
          <button type="submit" :disabled="quarantineSaving || awaitingQuarantineConfirmation">录入</button>
          <button type="button" :disabled="awaitingQuarantineConfirmation" @click="stopScanning">退出扫码</button>
        </form>
        <div v-if="awaitingQuarantineConfirmation" class="quarantine-form">
          <p role="status"><code>{{ queue[0].waybillNo }}</code> · 该单号不在预报清单中，是否立即转入异常隔离？</p>
          <div class="quarantine-actions" :class="{ prominent: mobile }">
            <button type="button" @click="confirmUnlisted">确认隔离</button>
            <button type="button" @click="skipUnlisted">取消</button>
          </div>
        </div>
        <div v-if="blocked" class="scan-retry">
          <p class="error" role="alert">{{ blocked }}</p>
          <button type="button" :disabled="sending" @click="retryScan">
            {{ queue[0]?.quarantineKey ? '重试原隔离' : '重试原扫码' }}
          </button>
        </div>
        <p v-if="queue.length" role="status">待处理 {{ queue.length }} 件</p>
        <ul v-if="history.length" class="scan-results" aria-live="polite" aria-label="最近扫码结果">
          <li v-for="result in history" :key="result.key" :class="{ error: result.errorCode }">
            <code>{{ result.waybill }}</code>
            <strong>{{ result.message }}</strong>
            <button v-if="result.errorCode === 'WAYBILL_NOT_EXPECTED' && !awaitingQuarantineConfirmation
                         && !detail.quarantines.some(item => item.waybillNo === result.waybill)" type="button"
                    :disabled="sending || queue.length > 0 || !!quarantineDraft"
                    @click="beginQuarantine('UNLISTED', result.waybill)">暂存此件</button>
            <button v-if="result.errorCode === 'INBOUND_BATCH_MISMATCH' && scanning" type="button"
                    :disabled="sending || queue.length > 0 || !!quarantineDraft" @click="switchBatch">切换批次</button>
          </li>
        </ul>
        <div class="quarantine-actions" :class="{ prominent: mobile }">
          <button type="button" :disabled="!!quarantineDraft || awaitingQuarantineConfirmation"
                  @click="beginQuarantine('DAMAGED')">登记破损</button>
          <button type="button" :disabled="!!quarantineDraft || awaitingQuarantineConfirmation"
                  @click="beginQuarantine('MISSING_LABEL')">登记缺单号</button>
        </div>
        <form v-if="quarantineDraft" class="quarantine-form" @submit.prevent="saveQuarantine">
          <h3>{{ quarantineNames[quarantineDraft.kind] }}</h3>
          <fieldset :disabled="!!quarantineAttempt">
            <label v-if="quarantineDraft.kind !== 'MISSING_LABEL'">
              运单号 <input v-model="quarantineDraft.waybillNo" required maxlength="64"
                          :readonly="quarantineDraft.kind === 'UNLISTED'">
            </label>
            <label>
              现场说明<template v-if="quarantineDraft.kind === 'UNLISTED'">（可选）</template>
              <input v-model="quarantineDraft.note" :required="quarantineDraft.kind !== 'UNLISTED'" maxlength="500">
            </label>
            <label>凭证编号（可选） <input v-model="quarantineDraft.evidenceRef" maxlength="255"></label>
            <label v-if="quarantineDraft.kind === 'UNLISTED'" class="confirm-physical">
              <input v-model="quarantineDraft.physicalConfirmed" type="checkbox" required> 确认实物在场
            </label>
          </fieldset>
          <div class="quarantine-actions">
            <button :disabled="quarantineSaving || sending || queue.length > 0">
              {{ quarantineAttempt ? '重试原登记' : '确认登记' }}
            </button>
            <button v-if="!quarantineAttempt" type="button" @click="quarantineDraft = null; quarantineError = ''">取消</button>
          </div>
          <p v-if="quarantineError" class="error" role="alert">{{ quarantineError }}</p>
        </form>
        <p v-if="quarantineMessage" role="status">{{ quarantineMessage }}</p>
      </div>
      <details v-if="detail.quarantines.length" ref="quarantineDetails">
        <summary>隔离和暂存明细（{{ detail.quarantines.length }}）</summary>
        <p>{{ quarantineNames.DAMAGED }} {{ quarantineCounts.DAMAGED }} · {{ quarantineNames.MISSING_LABEL }}
          {{ quarantineCounts.MISSING_LABEL }} · {{ quarantineNames.UNLISTED }} {{ quarantineCounts.UNLISTED }}</p>
        <ul class="quarantine-lines">
          <li v-for="item in quarantineRows" :key="item.id">
            <p><code>{{ item.waybillNo ?? item.temporaryNo }}</code> · {{ quarantineNames[item.kind] }}
              · {{ quarantineStatuses[item.status] }}</p>
            <p v-if="item.note || item.evidenceRef">
              {{ item.note }}<template v-if="item.evidenceRef">{{ item.note ? ' · ' : '' }}凭证 {{ item.evidenceRef }}</template>
            </p>
            <p><time :datetime="item.reportedAt">{{ stationTime.format(item.reportedAt) }}</time> · 员工编号 {{ item.reportedBy }}</p>
            <template v-if="item.review">
              <p v-if="item.review.waybillNo">核实运单 <code>{{ item.review.waybillNo }}</code></p>
              <p v-if="item.review.targetBatchId">
                核实批次 {{ batches.find(batch => batch.id === item.review?.targetBatchId)?.sourceBatchNo }}
              </p>
              <p>核实依据 · {{ item.review.evidence }}</p>
              <p>核实时间 <time :datetime="item.review.verifiedAt">{{ stationTime.format(item.review.verifiedAt) }}</time>
                · 调度编号 {{ item.review.reviewedBy }}</p>
            </template>
            <button v-else-if="dispatcher && item.status === 'UPSTREAM_REVIEW'"
                    type="button" :disabled="!!reviewing || loading" @click="reviewing = item">核对处理</button>
            <QuarantineReviewPanel
              v-if="reviewing?.id === item.id"
              :batch-id="detail.id"
              :quarantine-id="item.id"
              :missing-label="item.kind === 'MISSING_LABEL'"
              :damaged="item.kind === 'DAMAGED'"
              :batches="batches"
              @cancel="reviewing = null"
              @reviewed="refreshAfterReview"
              @session-expired="emit('sessionExpired')"
            />
          </li>
        </ul>
      </details>
      <details v-if="!mobile && !dispatcher && !(showcase && detail.sourceBatchNo.startsWith('LIVE-'))" class="inbound-expected">
        <summary>应到明细</summary>
        <ul class="expected-lines">
          <li v-for="line in detail.expected" :key="line.waybillNo">
            <code>{{ line.waybillNo }}</code>
            <span>{{ progressLabels[line.progress] ?? '待核实' }}</span>
            <button v-if="dispatcher" type="button" @click="traced = traced === line.waybillNo ? '' : line.waybillNo">
              {{ traced === line.waybillNo ? '收起追溯' : '逐票追溯' }}
            </button>
            <span>{{ [line.street, line.community].filter(Boolean).join(' ') || '缺地址' }}</span>
          </li>
        </ul>
      </details>
    </div>
    <AreaAssignmentPanel
      v-if="!dispatcher && !mobile"
      v-show="!scanning"
      :scanning="scanning"
      @assigned="refreshAfterAssignment"
      @session-expired="emit('sessionExpired')"
    />
    <SortCreditsPanel
      v-if="!dispatcher && !mobile"
      :revision="creditRevision"
      @session-expired="emit('sessionExpired')"
    />
  </section>
</template>

<style scoped>
.batch-progress { display:grid; gap:8px; padding:12px; border:1px solid var(--c-border); border-radius:10px; font-size:14px; }
.batch-headline { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:6px; }
.batch-headline code { font-size:12px; color:var(--c-muted); }
.batch-tip, .batch-complete { margin:0; padding:8px 10px; border-radius:6px; line-height:1.55; }
.batch-tip { background:#fff4db; color:#874009; }
.batch-complete { background:#e7f6ee; color:#135e48; }
.batch-progress progress { width:100%; height:8px; accent-color:#167458; }
.stage-bar { display:flex; height:10px; border-radius:999px; overflow:hidden; background:#e2e8f0; gap:1px; }
.stage-seg { display:block; height:100%; transition:width .25s ease; }
.stage-legend { display:flex; flex-wrap:wrap; gap:6px 12px; font-size:12px; color:var(--c-muted); }
.legend-item { display:inline-flex; align-items:center; gap:5px; }
.legend-item i { width:8px; height:8px; border-radius:2px; display:inline-block; }
.anomaly-strip {
  display:flex; flex-wrap:wrap; gap:8px; padding:7px 10px; border-radius:6px;
  background:#fef2f2; border:1px solid #fecaca; color:#b91c1c; font-size:12px; font-weight:600;
}
.anomaly-btn {
  padding: 3px 10px; min-height: 28px; font-size: 12px; font-weight: 600;
  color: #b91c1c; background: #fff; border: 1px solid #fca5a5; border-radius: 4px;
}
.anomaly-btn:hover { background: #fee2e2; }
.line-addr { font-size: 12px; color: var(--c-muted); }
.batch-lines { display:grid; list-style:none; padding:0; margin:0; gap:6px; }
.batch-lines li { display:flex; flex-wrap:wrap; gap:6px; align-items:center; padding:6px 0; border-top:1px solid var(--c-border); }
.batch-lines code { flex:1; font-weight:600; }
.inbound, .inbound-detail { display: grid; gap: 12px; }
.inbound-header, .inbound-totals { display: flex; align-items: center; flex-wrap: wrap; gap: 12px 20px; }
.inbound-header { justify-content: space-between; }
.inbound select { padding: 6px 8px; font: inherit; margin-inline-start: 8px; }
.inbound-totals p { display: flex; align-items: baseline; gap: 6px; font-size: 13px; color: var(--c-muted); }
.inbound-totals strong { font-family: var(--font-mono); font-size: 20px; color: var(--c-text); }
.expected-lines { display: grid; gap: 6px; padding: 0; list-style: none; }
.expected-lines li {
  display: flex;
  gap: 4px 12px;
  flex-wrap: wrap;
  padding: 6px 10px;
  background: var(--c-surface-2);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  font-size: 13px;
}
.expected-lines code { font-weight: 600; }
.scan-controls, .scan-form label { display: grid; gap: 8px; }
.scan-controls > button { justify-self: start; }
.scan-form { display: flex; align-items: end; flex-wrap: wrap; gap: 8px; }
.scan-form label { flex: 1 1 200px; font-size: 14px; font-weight: 500; }
.scan-form input { font-family: var(--font-mono); letter-spacing: .04em; }
.scan-retry {
  display: flex;
  gap: 8px;
  align-items: center;
  flex-wrap: wrap;
  padding: 8px 10px;
  border: 1px solid var(--c-red-line);
  border-radius: var(--radius-sm);
  background: var(--c-red-soft);
}
.scan-results { padding: 0; margin: 0; list-style: none; display: grid; gap: 4px; }
.scan-results li {
  display: flex;
  gap: 6px 12px;
  flex-wrap: wrap;
  align-items: center;
  padding: 7px 10px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
  font-size: 13px;
}
.scan-results li.error { border-color: var(--c-red-line); background: var(--c-red-soft); }
.scan-results code { font-weight: 600; }
.quarantine-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.quarantine-form, .quarantine-form fieldset, .quarantine-form label { display: grid; gap: 8px; }
.quarantine-form {
  padding: 12px;
  border: 1px solid var(--c-orange-line);
  border-left: 3px solid var(--c-orange);
  border-radius: var(--radius-sm);
  background: var(--c-orange-soft);
}
.quarantine-form fieldset { border: 0; padding: 0; margin: 0; min-width: 0; }
.quarantine-form label { font-size: 13px; font-weight: 500; }
.quarantine-form h3 { font-size: 15px; margin: 0; }
.quarantine-form .confirm-physical { display: flex; align-items: center; gap: 8px; min-height: 36px; }
.quarantine-form input[type=checkbox] { width: auto; min-height: 0; }
.quarantine-lines { display: grid; gap: 8px; padding-left: 20px; }
.quarantine-lines li {
  display: grid;
  gap: 4px;
  padding: 8px 10px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
  font-size: 13px;
}
/* 手机端作业态：大字格口高亮 + 醒目异常登记 */
.inbound.mobile > label { display: flex; align-items: center; gap: 8px; font-size: 13px; }
.inbound.mobile > label select { flex: 1; min-height: 38px; }
.inbound.mobile .inbound-totals { gap: 10px; font-size: 13px; }
.scan-display {
  display: grid;
  justify-items: center;
  gap: 4px;
  padding: 14px 12px;
  text-align: center;
  background: var(--c-brand-soft);
  border: 1px solid var(--c-blue-line);
  border-radius: var(--radius-sm);
}
.scan-display code { font-size: 16px; font-weight: 600; letter-spacing: .04em; word-break: break-all; }
.scan-display strong { font-size: 26px; line-height: 1.25; color: var(--c-brand-strong); }
.scan-display.rejected { background: var(--c-red-soft); border-color: var(--c-red-line); }
.scan-display.rejected strong { color: var(--c-red-strong); font-size: 18px; }
.scan-start { min-height: 52px; width: 100%; font-size: 16px; justify-self: stretch; }
.quarantine-actions.prominent button {
  min-height: 46px;
  flex: 1 1 140px;
  color: var(--c-orange);
  border-color: var(--c-orange-line);
  background: var(--c-orange-soft);
  font-weight: 600;
}
.quarantine-actions.prominent button:hover:not(:disabled) { border-color: var(--c-orange); }
</style>
