<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import TripStopOrderPanel from './TripStopOrderPanel.vue'
import { type ApiConflict, ApiError, postJson, requestJson } from './api'
import { failureReasons, type FailureReason, needsDeliveryRetry, recordDelivery } from './courierDeliveryApi'
import { createStationTime, formatShiftCode } from './stationTime'

interface Area {
  id: string
  name: string
}

interface PickupItem {
  parcelId: string
  waybillNo: string
  authorizationVersion: string
  releaseId: string
  shiftId: string
  shiftCode: string
  area: Area
  deliveryMethod: string
  homeAddress: string | null
  validUntil: string
}

interface PickupItemPage {
  items: PickupItem[]
  page: number
  pageSize: number
  total: number
}

interface TripParcelItem {
  tripParcelId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  deliveryMethod: string | null
  homeAddress: string | null
  stage: string
  pickedUpAt: string
  receivedEventId: string
  attemptCount: number
  outcome: string | null
}

interface TripDetail {
  tripId: string
  originUnitId: string
  workerId: string
  shiftId: string
  shiftCode: string
  status: string
  openedAt: string
  version: string
  pickedUpCount: number
  items: TripParcelItem[]
  processedItems: TripParcelItem[]
}

interface CurrentTripResponse {
  trip: TripDetail | null
}

interface PickupResult {
  status: 'PICKED_UP' | 'ALREADY_PICKED_UP'
  tripCreated: boolean
  tripId: string
  originUnitId: string
  workerId: string
  shiftId: string
  tripParcelId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  deliveryMethod: string | null
  homeAddress: string | null
  pickedUpAt: string
  pickedUpBy: string
  receivedEventId: string
  authorizationVersion: string
  pickedUpCount: number
}

interface PickupOperation {
  status: number
  result: PickupResult
}

interface LoadReturnResult {
  status: 'LOAD_RETURNED' | 'ALREADY_LOAD_RETURNED'
  tripId: string
  originUnitId: string
  workerId: string
  shiftId: string
  tripParcelId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  parcelStage: string
  holderKind: string
  holderUnitId: string | null
  parcelVersion: string
  authorizationStatus: string | null
  authorizationVersion: string | null
  authorizationRestored: boolean
  returnedAt: string
  returnedBy: string
  receivedEventId: string
  closedEventId: string
  pickedUpCount: number
}

interface LoadReturnOperation {
  status: number
  result: LoadReturnResult
}

interface TripClosureResult {
  status: 'CLOSED'
  tripId: string
  originUnitId: string
  workerId: string
  shiftId: string
  shiftCode: string
  openedAt: string
  closedAt: string
  closedBy: string
  version: string
  settledParcelCount: number
  loadReturnedCount: number
}

interface TripClosureOperation {
  status: number
  result: TripClosureResult
}

interface PendingClosureConfirmation {
  tripId: string
  expectedVersion: string
  key: string
  note: string
  verifying: boolean
}

interface ClosureFeedback {
  kind: 'closed' | 'blocked' | 'error'
  tripId: string
  message: string
  closedAt?: string | null
  settledParcelCount?: number
  loadReturnedCount?: number
  blockingConflicts?: ApiConflict[]
}

type ScanMode = 'idle' | 'pickup' | 'load_return'

interface QueuedScan {
  mode: 'pickup' | 'load_return'
  tripId: string | null
  waybillNo: string
  expectedAuthorizationVersion: string | null
  key: string
}

interface PendingConfirmation {
  scan: QueuedScan
  note: string
  verifying: boolean
}

interface ScanHistoryEntry {
  key: string
  mode: 'pickup' | 'load_return'
  waybillNo: string
  message: string
  areaName: string | null
  pickedUpAt: string | null
  errorCode?: string | null
}

const emit = defineEmits<{ sessionExpired: [] }>()

const stationTime = createStationTime()
const REFRESH_TIMEOUT_MS = 5000
const page = ref(1)
const pageSize = 100
const pickupPage = ref<PickupItemPage>({ items: [], page: 1, pageSize, total: 0 })
const trip = ref<TripDetail | null>(null)
const loading = ref(false)
const error = ref('')
let refreshGeneration = 0
let manualRefreshGeneration = 0
let activeRefreshController: AbortController | null = null

const scanMode = ref<ScanMode>('idle')
const scanning = computed(() => scanMode.value !== 'idle')
const scanInput = ref<HTMLInputElement | null>(null)
const waybillInput = ref('')
const scanQueue = ref<QueuedScan[]>([])
const sending = ref(false)
const pendingConfirmation = ref<PendingConfirmation | null>(null)
const scanHistory = ref<ScanHistoryEntry[]>([])
const closingTrip = ref(false)
const pendingClosure = ref<PendingClosureConfirmation | null>(null)
const closureFeedback = ref<ClosureFeedback | null>(null)
const failureDraft = ref<{ parcelId: string; reason: FailureReason | '' } | null>(null)
const sendingDelivery = ref(false)
const deliveryFeedback = ref('')
const simulatedWaybill = ref('')

function emitToast(message: string, kind: 'success' | 'error' | 'warning' | 'info' = 'success') {
  globalThis.window?.dispatchEvent?.(new CustomEvent('app-toast', { detail: { message, kind } }))
}

const simulatedScanOptions = computed(() => {
  if (scanMode.value === 'load_return') {
    return (trip.value?.items ?? [])
      .filter(item => item.stage === 'OUT_FOR_DELIVERY')
      .map(item => ({
        waybillNo: item.waybillNo,
        label: `${item.waybillNo}${item.area ? ` · ${item.area.name}` : ''}`,
      }))
  }
  return pickupPage.value.items.map(item => ({
    waybillNo: item.waybillNo,
    label: `${item.waybillNo} · ${item.area.name}${item.homeAddress ? ` · ${item.homeAddress.slice(0, 14)}` : ''}`,
  }))
})

function triggerSimulatedScan() {
  const chosen = simulatedWaybill.value.trim()
  if (!chosen) return
  if (scanMode.value === 'idle') scanMode.value = 'pickup'
  waybillInput.value = chosen
  simulatedWaybill.value = ''
  queueScan()
}
type DeliverySubmission = { parcelId: string; waybillNo: string; reason: FailureReason | null; key: string }
const pendingDelivery = ref<DeliverySubmission | null>(null)
const tripGroups = computed(() => [
  { label: '待送', items: (trip.value?.items ?? []).filter(item => item.stage === 'OUT_FOR_DELIVERY') },
  { label: '待返站', items: (trip.value?.items ?? []).filter(item => item.stage === 'PENDING_STATION_RETURN') },
  { label: '已处理', items: trip.value?.processedItems ?? [] },
])

async function submitDelivery(submission: DeliverySubmission) {
  if (sendingDelivery.value) return
  sendingDelivery.value = true
  deliveryFeedback.value = ''
  try {
    const result = await recordDelivery(submission.parcelId, submission.reason, submission.key)
    pendingDelivery.value = null
    failureDraft.value = null
    deliveryFeedback.value = `${result.waybillNo} ${submission.reason ? '已登记失败，待返站。' : '已交给收件人。'}`
    emitToast(deliveryFeedback.value, submission.reason ? 'warning' : 'success')
    await loadAll()
  } catch (reason) {
    if (needsDeliveryRetry(reason)) {
      pendingDelivery.value = submission
      deliveryFeedback.value = `${submission.waybillNo} 结果待确认，请重试本次登记。`
    } else {
      pendingDelivery.value = null
      if (reason instanceof ApiError && reason.status === 409) {
        failureDraft.value = null
        deliveryFeedback.value = reason.message
        await runRefresh(page.value, {
          manual: false,
          fallbackError: '刷新当前趟次失败，请手动刷新。',
        })
      } else {
        handleApiError(reason, '投递登记失败。')
      }
    }
  } finally {
    sendingDelivery.value = false
    await nextTick()
    if (scanning.value) scanInput.value?.focus()
  }
}

function startDelivery(item: TripParcelItem, reason: FailureReason | null) {
  if (pendingDelivery.value) return
  void submitDelivery({ parcelId: item.parcelId, waybillNo: item.waybillNo, reason, key: crypto.randomUUID() })
}

const groupedPending = computed(() => {
  const groups = new Map<string, { area: Area; items: PickupItem[] }>()
  for (const item of pickupPage.value.items) {
    const existing = groups.get(item.area.id)
    if (existing) existing.items.push(item)
    else groups.set(item.area.id, { area: item.area, items: [item] })
  }
  return Array.from(groups.values())
})

const totalPages = computed(() => Math.max(1, Math.ceil(pickupPage.value.total / pageSize)))

function handleApiError(reason: unknown, fallback: string) {
  if (reason instanceof ApiError && reason.status === 401) {
    emit('sessionExpired')
    return
  }
  const message = reason instanceof ApiError ? reason.message : fallback
  error.value = reason instanceof ApiError && reason.requestId ? `${message}（请求号 ${reason.requestId}）` : message
}

async function fetchWorkbenchState(targetPage: number, signal: AbortSignal) {
  const requestedPage = Math.max(1, targetPage)
  let [items, current] = await Promise.all([
    requestJson<PickupItemPage>(`/staff/me/pickup-items?page=${requestedPage}&pageSize=${pageSize}`, { signal }),
    requestJson<CurrentTripResponse>('/staff/me/delivery-trips/current', { signal }),
  ])
  for (let clampAttempt = 0; clampAttempt < 2; clampAttempt++) {
    const effectivePageSize = Math.max(1, items.pageSize || pageSize)
    const lastValidPage = Math.max(1, Math.ceil(items.total / effectivePageSize))
    if (items.page <= lastValidPage) break
    if (items.total === 0) {
      items = { ...items, items: [], page: 1 }
      break
    }
    items = await requestJson<PickupItemPage>(
      `/staff/me/pickup-items?page=${lastValidPage}&pageSize=${pageSize}`,
      { signal },
    )
  }
  return { items, current }
}

async function runRefresh(targetPage: number, options: { manual: boolean; fallbackError: string }) {
  const generation = ++refreshGeneration
  const manualGen = options.manual ? ++manualRefreshGeneration : 0
  activeRefreshController?.abort()
  const controller = new AbortController()
  activeRefreshController = controller
  const timer = setTimeout(() => {
    controller.abort(new DOMException('Refresh timeout', 'TimeoutError'))
  }, REFRESH_TIMEOUT_MS)
  if (options.manual) {
    loading.value = true
    error.value = ''
  }
  try {
    const { items, current } = await fetchWorkbenchState(targetPage, controller.signal)
    if (generation !== refreshGeneration) return
    pickupPage.value = items
    page.value = items.page
    trip.value = current.trip
    const feedback = closureFeedback.value
    if (feedback?.kind === 'blocked') {
      const activeTrip = current.trip
      const blockingConflicts = activeTrip?.tripId === feedback.tripId && activeTrip.pickedUpCount > 0
        ? feedback.blockingConflicts?.filter(conflict =>
          activeTrip.items.some(item => item.parcelId === conflict.parcelId))
        : []
      closureFeedback.value = blockingConflicts?.length ? { ...feedback, blockingConflicts } : null
    }
    if (!current.trip && scanMode.value === 'load_return') {
      scanMode.value = 'idle'
    }
    error.value = ''
  } catch (reason) {
    if (generation !== refreshGeneration) return
    handleApiError(reason, options.fallbackError)
  } finally {
    clearTimeout(timer)
    if (activeRefreshController === controller) {
      activeRefreshController = null
    }
    if (options.manual && manualGen === manualRefreshGeneration) {
      loading.value = false
    }
  }
}

async function loadAll(targetPage = page.value) {
  await runRefresh(targetPage, {
    manual: true,
    fallbackError: '读取候领清单与当前趟次失败，请重试。',
  })
}

onMounted(() => void loadAll(1))
onUnmounted(() => activeRefreshController?.abort())

function startScanning() {
  scanMode.value = 'pickup'
  void nextTick(() => scanInput.value?.focus())
}

function startLoadReturnScanning() {
  if (!trip.value) return
  scanMode.value = 'load_return'
  void nextTick(() => scanInput.value?.focus())
}

function stopScanning() {
  scanMode.value = 'idle'
}

function queueScan() {
  const value = waybillInput.value.trim()
  if (!value || scanMode.value === 'idle') return
  if (scanMode.value === 'load_return') {
    if (!trip.value) return
    scanQueue.value.push({
      mode: 'load_return',
      tripId: trip.value.tripId,
      waybillNo: value,
      expectedAuthorizationVersion: null,
      key: crypto.randomUUID(),
    })
  } else {
    const matched = pickupPage.value.items.find(item => item.waybillNo === value)
    scanQueue.value.push({
      mode: 'pickup',
      tripId: null,
      waybillNo: value,
      expectedAuthorizationVersion: matched ? matched.authorizationVersion : null,
      key: crypto.randomUUID(),
    })
  }
  waybillInput.value = ''
  scanInput.value?.focus()
  void processQueue()
}

function formatOutcome(result: PickupResult, verified = false) {
  const prefix = verified ? '已查证生效 · ' : ''
  if (result.status === 'ALREADY_PICKED_UP') {
    return `${prefix}已在本趟（重复扫码未重复计件）`
  }
  return result.tripCreated ? `${prefix}领件成功 · 已建立本趟` : `${prefix}领件成功`
}

function formatLoadReturnOutcome(result: LoadReturnResult, verified = false) {
  const prefix = verified ? '已查证生效 · ' : ''
  if (result.status === 'ALREADY_LOAD_RETURNED') {
    return `${prefix}已回库（未出库 · 重复复扫未重复扣减）`
  }
  return `${prefix}装车回库成功 · 已恢复未出库`
}

function pushHistory(entry: ScanHistoryEntry) {
  scanHistory.value = [entry, ...scanHistory.value].slice(0, 12)
}

function refreshQuietly(mode: 'pickup' | 'load_return' | 'closure' = 'pickup') {
  return runRefresh(page.value, {
    manual: false,
    fallbackError: mode === 'closure'
      ? '关趟状态已更新，但刷新清单失败，请手动刷新。'
      : mode === 'load_return'
        ? '装车回库已提交，但刷新清单失败，请手动刷新。'
        : '领件已提交，但刷新清单失败，请手动刷新。',
  })
}

async function completeTripClosure(result: TripClosureResult, verified: boolean) {
  pendingClosure.value = null
  if (trip.value?.tripId === result.tripId) {
    trip.value = null
    if (scanMode.value === 'load_return') {
      scanMode.value = 'idle'
    }
  }
  const prefix = verified ? '已查证生效 · ' : ''
  closureFeedback.value = {
    kind: 'closed',
    tripId: result.tripId,
    message: `${prefix}趟次 #${result.tripId} 已关闭`,
    closedAt: result.closedAt,
    settledParcelCount: result.settledParcelCount,
    loadReturnedCount: result.loadReturnedCount,
  }
  await runRefresh(1, {
    manual: false,
    fallbackError: '关趟已提交，但刷新当前趟次与候领清单失败，请手动刷新。',
  })
}

async function submitTripClosure(tripId: string, expectedVersion: string, key: string) {
  if (closingTrip.value) return
  closingTrip.value = true
  closureFeedback.value = null
  try {
    const result = await postJson<TripClosureResult>(
      `/staff/delivery-trips/${encodeURIComponent(tripId)}/closures`,
      { expectedVersion },
      {
        operationKey: key,
        signal: AbortSignal.timeout(8000),
      },
    )
    await completeTripClosure(result, false)
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) {
      emit('sessionExpired')
      return
    }
    if (!(reason instanceof ApiError) || reason.status >= 500 || reason.code === 'CSRF_INVALID') {
      const note = reason instanceof ApiError ? reason.message : '请求超时或网络中断，结果待确认。'
      pendingClosure.value = { tripId, expectedVersion, key, note, verifying: false }
      return
    }
    if (reason.status === 409 && reason.code === 'TRIP_UNSETTLED_PARCELS') {
      closureFeedback.value = {
        kind: 'blocked',
        tripId,
        message: reason.message,
        blockingConflicts: reason.conflicts,
      }
      void refreshQuietly('closure')
      return
    }
    const message = reason.requestId ? `${reason.message}（请求号 ${reason.requestId}）` : reason.message
    closureFeedback.value = {
      kind: 'error',
      tripId,
      message,
    }
    if (reason.status === 409) {
      void refreshQuietly('closure')
    }
  } finally {
    closingTrip.value = false
  }
}

async function closeCurrentTrip() {
  if (!trip.value || closingTrip.value || pendingClosure.value) return
  await submitTripClosure(trip.value.tripId, trip.value.version, crypto.randomUUID())
}

async function verifyPendingClosure() {
  const pending = pendingClosure.value
  if (!pending || pending.verifying || closingTrip.value) return
  pending.verifying = true
  try {
    const operation = await requestJson<TripClosureOperation>(
      `/operations/COURIER_TRIP_CLOSURE/${encodeURIComponent(pending.key)}`,
      { signal: AbortSignal.timeout(8000) },
    )
    await completeTripClosure(operation.result, true)
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) {
      emit('sessionExpired')
      return
    }
    if (reason instanceof ApiError && reason.status === 404) {
      pending.note = '未查到已提交关趟回执，结果待确认，请使用原操作标识重试。'
    } else if (reason instanceof ApiError) {
      pending.note = reason.message
    } else {
      pending.note = '查证关趟回执时网络异常，可再次查证或使用原操作标识重试。'
    }
  } finally {
    if (pendingClosure.value) pendingClosure.value.verifying = false
  }
}

async function retryPendingClosure() {
  const pending = pendingClosure.value
  if (!pending || pending.verifying || closingTrip.value) return
  const { tripId, expectedVersion, key } = pending
  pendingClosure.value = null
  await submitTripClosure(tripId, expectedVersion, key)
}

async function processQueue() {
  if (sending.value || pendingConfirmation.value || !scanQueue.value.length) return
  sending.value = true
  try {
    while (scanQueue.value.length && !pendingConfirmation.value) {
      const scan = scanQueue.value[0]
      if (scan.mode === 'load_return') {
        const targetTripId = scan.tripId ?? trip.value?.tripId ?? null
        if (!targetTripId) {
          pushHistory({
            key: scan.key,
            mode: 'load_return',
            waybillNo: scan.waybillNo,
            message: '当前无开放趟次，无法办理装车回库。',
            areaName: null,
            pickedUpAt: null,
            errorCode: 'NO_ACTIVE_TRIP',
          })
          scanQueue.value.shift()
          continue
        }
        let result: LoadReturnResult
        try {
          result = await postJson<LoadReturnResult>(
            `/staff/delivery-trips/${encodeURIComponent(targetTripId)}/load-returns`,
            { waybillNo: scan.waybillNo },
            {
              operationKey: scan.key,
              signal: AbortSignal.timeout(8000),
            },
          )
        } catch (reason) {
          if (reason instanceof ApiError && reason.status === 401) {
            emit('sessionExpired')
            return
          }
          if (!(reason instanceof ApiError) || reason.status >= 500 || reason.code === 'CSRF_INVALID') {
            const note = reason instanceof ApiError ? reason.message : '请求超时或网络中断，结果待确认。'
            pendingConfirmation.value = { scan, note, verifying: false }
            return
          }
          pushHistory({
            key: scan.key,
            mode: 'load_return',
            waybillNo: scan.waybillNo,
            message: reason.message,
            areaName: null,
            pickedUpAt: null,
            errorCode: reason.code ?? 'REQUEST_FAILED',
          })
          scanQueue.value.shift()
          if (reason.status === 409) {
            void refreshQuietly('load_return')
          }
          continue
        }

        pushHistory({
          key: scan.key,
          mode: 'load_return',
          waybillNo: result.waybillNo,
          message: formatLoadReturnOutcome(result),
          areaName: result.area?.name ?? null,
          pickedUpAt: result.returnedAt,
        })
        emitToast(`${result.waybillNo} · ${formatLoadReturnOutcome(result)}`, 'info')
        scanQueue.value.shift()
        void refreshQuietly('load_return')
        continue
      }

      const payload: { waybillNo: string; expectedAuthorizationVersion?: string } = {
        waybillNo: scan.waybillNo,
      }
      if (scan.expectedAuthorizationVersion !== null) {
        payload.expectedAuthorizationVersion = scan.expectedAuthorizationVersion
      }
      let result: PickupResult
      try {
        result = await postJson<PickupResult>('/staff/me/pickups', payload, {
          operationKey: scan.key,
          signal: AbortSignal.timeout(8000),
        })
      } catch (reason) {
        if (reason instanceof ApiError && reason.status === 401) {
          emit('sessionExpired')
          return
        }
        if (!(reason instanceof ApiError) || reason.status >= 500 || reason.code === 'CSRF_INVALID') {
          const note = reason instanceof ApiError ? reason.message : '请求超时或网络中断，结果待确认。'
          pendingConfirmation.value = { scan, note, verifying: false }
          return
        }
        pushHistory({
          key: scan.key,
          mode: 'pickup',
          waybillNo: scan.waybillNo,
          message: reason.message,
          areaName: null,
          pickedUpAt: null,
          errorCode: reason.code ?? 'REQUEST_FAILED',
        })
        scanQueue.value.shift()
        if (reason.status === 409) {
          void refreshQuietly('pickup')
        }
        continue
      }

      pushHistory({
        key: scan.key,
        mode: 'pickup',
        waybillNo: result.waybillNo,
        message: formatOutcome(result),
        areaName: result.area?.name ?? null,
        pickedUpAt: result.pickedUpAt,
      })
      emitToast(`${result.waybillNo} · ${formatOutcome(result)}`, 'success')
      scanQueue.value.shift()
      void refreshQuietly('pickup')
    }
  } finally {
    sending.value = false
  }
}

async function verifyPendingScan() {
  const pending = pendingConfirmation.value
  if (!pending || pending.verifying || sending.value) return
  pending.verifying = true
  try {
    if (pending.scan.mode === 'load_return') {
      const operation = await requestJson<LoadReturnOperation>(
        `/operations/COURIER_LOAD_RETURN/${encodeURIComponent(pending.scan.key)}`,
        { signal: AbortSignal.timeout(8000) },
      )
      pushHistory({
        key: pending.scan.key,
        mode: 'load_return',
        waybillNo: operation.result.waybillNo,
        message: formatLoadReturnOutcome(operation.result, true),
        areaName: operation.result.area?.name ?? null,
        pickedUpAt: operation.result.returnedAt,
      })
      scanQueue.value.shift()
      pendingConfirmation.value = null
      void refreshQuietly('load_return')
    } else {
      const operation = await requestJson<PickupOperation>(
        `/operations/COURIER_PICKUP/${encodeURIComponent(pending.scan.key)}`,
        { signal: AbortSignal.timeout(8000) },
      )
      pushHistory({
        key: pending.scan.key,
        mode: 'pickup',
        waybillNo: operation.result.waybillNo,
        message: formatOutcome(operation.result, true),
        areaName: operation.result.area?.name ?? null,
        pickedUpAt: operation.result.pickedUpAt,
      })
      scanQueue.value.shift()
      pendingConfirmation.value = null
      void refreshQuietly('pickup')
    }
    if (scanning.value) scanInput.value?.focus()
    void processQueue()
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) {
      emit('sessionExpired')
      return
    }
    if (reason instanceof ApiError && reason.status === 404) {
      pending.note = '未查到已提交回执，结果待确认，请使用原操作标识重试。'
    } else if (reason instanceof ApiError) {
      pending.note = reason.message
    } else {
      pending.note = '查证回执时网络异常，可再次查证或使用原操作标识重试。'
    }
  } finally {
    if (pendingConfirmation.value) pendingConfirmation.value.verifying = false
  }
}

function retryPendingScan() {
  const pending = pendingConfirmation.value
  if (!pending || pending.verifying || sending.value) return
  pendingConfirmation.value = null
  if (scanning.value) scanInput.value?.focus()
  void processQueue()
}

function goToPage(nextPage: number) {
  if (nextPage < 1 || nextPage > totalPages.value || loading.value) return
  void loadAll(nextPage)
}
</script>

<template>
  <section class="panel courier-workbench" aria-label="配送员领件工作台">
    <div class="workbench-header">
      <div>
        <h2>本人领件工作台</h2>
        <p class="subtitle">
          <template v-if="trip">
            当前趟次 #{{ trip.tripId }} · 班次 {{ formatShiftCode(trip.shiftCode) }} · 开趟
            <time :datetime="trip.openedAt">{{ stationTime.format(trip.openedAt) }}</time>
          </template>
          <template v-else>
            尚未建立本趟，首笔领件扫码成功后自动建趟
          </template>
        </p>
      </div>
      <button type="button" data-testid="refresh-btn" :disabled="loading" @click="loadAll(page)">刷新</button>
    </div>

    <div class="kpi-grid">
      <div class="kpi-card">
        <span class="kpi-label">本人当班候领</span>
        <strong class="kpi-value" data-testid="pending-count">{{ pickupPage.total }}</strong>
      </div>
      <div class="kpi-card">
        <span class="kpi-label">本趟实领件数</span>
        <strong class="kpi-value" data-testid="picked-up-count">{{ trip ? trip.pickedUpCount : 0 }}</strong>
      </div>
    </div>

    <div v-if="trip || pendingClosure || closureFeedback" class="trip-closure-section">
      <div v-if="trip" class="trip-action-bar" data-testid="trip-closure-bar">
        <span class="meta">当前趟次 #{{ trip.tripId }} · 版本 {{ trip.version }}</span>
        <button
          type="button"
          class="close-trip-btn"
          data-testid="close-trip-btn"
          :disabled="loading || closingTrip || !!pendingClosure"
          @click="closeCurrentTrip"
        >
          {{ closingTrip ? '正在关趟…' : '结束本趟 / 关趟' }}
        </button>
      </div>

      <div
        v-if="pendingClosure"
        class="pending-banner"
        role="alert"
        data-testid="pending-closure-confirmation"
      >
        <p class="error">
          趟次 #{{ pendingClosure.tripId }} 关趟结果待确认：{{ pendingClosure.note }}
        </p>
        <p class="op-key">原操作标识：<code>{{ pendingClosure.key }}</code></p>
        <div class="pending-actions">
          <button
            type="button"
            data-testid="verify-closure-receipt-btn"
            :disabled="pendingClosure.verifying || closingTrip"
            @click="verifyPendingClosure"
          >
            {{ pendingClosure.verifying ? '正在查证…' : '查证回执' }}
          </button>
          <button
            type="button"
            data-testid="retry-closure-btn"
            :disabled="pendingClosure.verifying || closingTrip"
            @click="retryPendingClosure"
          >
            原键重试
          </button>
        </div>
      </div>

      <div
        v-if="closureFeedback && closureFeedback.kind === 'blocked'"
        class="pending-banner"
        role="alert"
        data-testid="closure-blocked-banner"
      >
        <p class="error">{{ closureFeedback.message }}</p>
        <ul
          v-if="closureFeedback.blockingConflicts && closureFeedback.blockingConflicts.length"
          class="blocking-list"
          data-testid="closure-blocking-waybills"
        >
          <li v-for="conflict in closureFeedback.blockingConflicts" :key="conflict.parcelId">
            <code class="waybill">{{ conflict.waybillNo ?? conflict.parcelId }}</code>
            <span class="meta">本趟未结清</span>
          </li>
        </ul>
      </div>

      <div
        v-else-if="closureFeedback && closureFeedback.kind === 'closed'"
        class="closure-success-banner"
        role="status"
        data-testid="closure-success-banner"
      >
        <p class="ok">
          <strong>{{ closureFeedback.message }}</strong>
          <template v-if="closureFeedback.closedAt">
            · 关趟时间 <time :datetime="closureFeedback.closedAt">{{ stationTime.format(closureFeedback.closedAt) }}</time>
          </template>
        </p>
        <p class="meta">
          本趟已结清 {{ closureFeedback.settledParcelCount }} 件，其中装车回库 {{ closureFeedback.loadReturnedCount }} 件。
        </p>
      </div>

      <p
        v-else-if="closureFeedback && closureFeedback.kind === 'error'"
        class="error"
        role="alert"
        data-testid="closure-error-banner"
      >
        {{ closureFeedback.message }}
      </p>
    </div>

    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <div class="scan-section">
      <div class="scan-mode-bar">
        <span
          class="mode-badge"
          :class="{ active: scanMode === 'pickup', returning: scanMode === 'load_return' }"
          data-testid="scan-mode-badge"
        >
          <template v-if="scanMode === 'pickup'">领件扫码模式 · 就绪</template>
          <template v-else-if="scanMode === 'load_return'">装车回库模式 · 复扫恢复未出库</template>
          <template v-else>未开启扫码模式</template>
        </span>
        <div class="mode-actions">
          <button
            v-if="scanMode !== 'pickup'"
            type="button"
            data-testid="start-scan-btn"
            :disabled="loading"
            @click="startScanning"
          >
            {{ scanMode === 'load_return' ? '切回领件扫码' : '开始领件扫码' }}
          </button>
          <button
            v-if="scanMode !== 'load_return'"
            type="button"
            data-testid="start-load-return-btn"
            :disabled="loading || !trip"
            @click="startLoadReturnScanning"
          >
            进入回库模式
          </button>
          <button v-if="scanning" type="button" data-testid="stop-scan-btn" @click="stopScanning">退出扫码</button>
        </div>
      </div>

      <div v-if="simulatedScanOptions.length" class="sim-scan">
        <span>模拟扫码：</span>
        <select
          v-model="simulatedWaybill"
          aria-label="模拟扫码待处理运单"
          :disabled="loading || sending || !!pendingConfirmation"
          @change="triggerSimulatedScan"
        >
          <option value="">
            {{ scanMode === 'load_return'
              ? `点选本趟待送件回库（${simulatedScanOptions.length} 件）`
              : `点选待领运单一键领件（${simulatedScanOptions.length} 件）` }}
          </option>
          <option v-for="opt in simulatedScanOptions" :key="opt.waybillNo" :value="opt.waybillNo">
            {{ opt.label }}
          </option>
        </select>
      </div>

      <form
        v-if="scanning"
        class="scan-form"
        :class="{ 'load-return-form': scanMode === 'load_return' }"
        :data-scan-mode="scanMode"
        @submit.prevent="queueScan"
      >
        <label>
          {{
            scanMode === 'load_return'
              ? '放回交接区后复扫运单号（保留前导零，回车提交回库）'
              : '扫码或手输运单号（保留前导零，回车提交）'
          }}
          <input
            ref="scanInput"
            v-model="waybillInput"
            data-testid="pickup-scan-input"
            type="text"
            inputmode="text"
            maxlength="64"
            autocomplete="off"
            spellcheck="false"
            :placeholder="scanMode === 'load_return' ? '请复扫需装车回库的运单号' : '请扫描或输入运单号'"
          >
        </label>
        <button type="submit" data-testid="pickup-scan-submit">
          {{ scanMode === 'load_return' ? '确认回库' : '确认领件' }}
        </button>
      </form>

      <div v-if="pendingConfirmation" class="pending-banner" role="alert" data-testid="pending-confirmation">
        <p class="error">
          {{ pendingConfirmation.scan.mode === 'load_return' ? '回库' : '领件' }}运单
          <code>{{ pendingConfirmation.scan.waybillNo }}</code> 结果待确认：{{ pendingConfirmation.note }}
        </p>
        <p class="op-key">原操作标识：<code>{{ pendingConfirmation.scan.key }}</code></p>
        <div class="pending-actions">
          <button
            type="button"
            data-testid="verify-receipt-btn"
            :disabled="pendingConfirmation.verifying || sending"
            @click="verifyPendingScan"
          >
            {{ pendingConfirmation.verifying ? '正在查证…' : '查证回执' }}
          </button>
          <button
            type="button"
            data-testid="retry-pickup-btn"
            :disabled="pendingConfirmation.verifying || sending"
            @click="retryPendingScan"
          >
            原键重试
          </button>
        </div>
      </div>

      <p v-if="scanQueue.length" class="queue-status" role="status">
        待确认队列 {{ scanQueue.length }} 件
      </p>

      <div v-if="scanHistory.length" class="history-block">
        <h3>最近扫码结果</h3>
        <ul class="result-list" aria-live="polite" aria-label="最近扫码结果" data-testid="scan-history">
          <li v-for="entry in scanHistory" :key="entry.key" :class="{ rejected: !!entry.errorCode }">
            <div class="row-top">
              <code class="waybill">{{ entry.waybillNo }}</code>
              <strong :class="entry.errorCode ? 'error' : 'ok'">{{ entry.message }}</strong>
            </div>
            <p v-if="entry.areaName || entry.pickedUpAt" class="meta">
              <span v-if="entry.areaName">{{ entry.areaName }}</span>
              <time v-if="entry.pickedUpAt" :datetime="entry.pickedUpAt">
                {{ stationTime.format(entry.pickedUpAt) }}
              </time>
            </p>
          </li>
        </ul>
      </div>
    </div>

    <div class="list-section">
      <div class="section-head">
        <h3>本人当班候领清单</h3>
        <div v-if="totalPages > 1" class="pager">
          <button type="button" :disabled="page <= 1 || loading" @click="goToPage(page - 1)">上一页</button>
          <span>{{ page }} / {{ totalPages }}</span>
          <button type="button" :disabled="page >= totalPages || loading" @click="goToPage(page + 1)">下一页</button>
        </div>
      </div>
      <p v-if="loading && !pickupPage.items.length" role="status">正在加载候领清单…</p>
      <p v-else-if="!groupedPending.length" class="empty-note" data-testid="pending-empty">
        当前无本人当班可领直派件。
      </p>
      <div v-else class="area-groups" data-testid="pending-groups">
        <div v-for="group in groupedPending" :key="group.area.id" class="area-group">
          <div class="area-title">
            <strong>交接区：{{ group.area.name }}</strong>
            <span>{{ group.items.length }} 件</span>
          </div>
          <ul class="parcel-list">
              <li v-for="item in group.items" :key="item.parcelId">
                <div class="row-top">
                  <code class="waybill">{{ item.waybillNo }}</code>
                  <span class="tag">班次 {{ formatShiftCode(item.shiftCode) }}</span>
                </div>
                <p v-if="item.homeAddress" class="address">{{ item.homeAddress }}</p>
                <p class="meta">
                  有效期至 <time :datetime="item.validUntil">{{ stationTime.format(item.validUntil) }}</time>
                  · 授权版本 {{ item.authorizationVersion }}
                </p>
              </li>
          </ul>
        </div>
      </div>
    </div>

    <div class="list-section">
      <h3>本趟投递</h3>
      <TripStopOrderPanel v-if="trip && tripGroups[0]?.items.length" :key="trip.tripId" :trip-id="trip.tripId"
        :trip-version="trip.version" @session-expired="emit('sessionExpired')" />
      <p v-if="deliveryFeedback" role="status">{{ deliveryFeedback }}</p>
      <button v-if="pendingDelivery" :disabled="sendingDelivery" @click="submitDelivery(pendingDelivery)">
        重试本次登记
      </button>
      <p v-if="tripGroups.every(group => !group.items.length)" class="empty-note" data-testid="trip-empty">
        本趟暂无已领包裹。
      </p>
      <section v-for="group in tripGroups.filter(group => group.items.length)" :key="group.label" class="trip-group">
        <div class="group-head">
          <h4>{{ group.label }}</h4>
          <span
            class="badge"
            :class="group.label === '待送' ? 'badge--orange' : group.label === '待返站' ? 'badge--red' : 'badge--green'"
          >
            {{ group.label === '待送' ? '派送中' : group.label === '待返站' ? '失败待返站' : '已结清' }} · {{ group.items.length }}
          </span>
        </div>
        <ul class="parcel-list" :data-testid="group.label === '待送' ? 'trip-items' : undefined">
        <li v-for="item in group.items" :key="item.tripParcelId">
          <div class="row-top">
            <code class="waybill">{{ item.waybillNo }}</code>
            <span v-if="item.area" class="tag">{{ item.area.name }}</span>
            <span
              v-if="item.outcome"
              class="badge"
              :class="item.outcome === 'DELIVERED_TO_RECIPIENT' ? 'badge--green' : 'badge--blue'"
            >
              {{ item.outcome === 'DELIVERED_TO_RECIPIENT' ? '已交给收件人' : '网点已收回' }}
            </span>
          </div>
          <p v-if="item.homeAddress" class="address">{{ item.homeAddress }}</p>
          <p class="meta">
            接手时间 <time :datetime="item.pickedUpAt">{{ stationTime.format(item.pickedUpAt) }}</time>
            · 有效投递尝试 {{ item.attemptCount }} 次
          </p>
          <div v-if="group.label === '待送' && item.deliveryMethod === 'HOME'" class="mode-actions">
            <button :disabled="sendingDelivery || !!pendingDelivery" @click="startDelivery(item, null)">确认交给收件人</button>
            <button :disabled="sendingDelivery || !!pendingDelivery"
              @click="failureDraft = { parcelId: item.parcelId, reason: '' }">登记投递失败</button>
          </div>
          <form v-if="failureDraft?.parcelId === item.parcelId && group.label === '待送'" class="mode-actions"
            @submit.prevent="failureDraft.reason && startDelivery(item, failureDraft.reason)">
            <label>
              失败原因
              <select v-model="failureDraft.reason" :disabled="sendingDelivery || !!pendingDelivery" required>
                <option value="">请选择</option>
                <option v-for="reason in failureReasons" :key="reason.code" :value="reason.code">{{ reason.label }}</option>
              </select>
            </label>
            <button type="submit" :disabled="!failureDraft.reason || sendingDelivery || !!pendingDelivery">确认待返站</button>
            <button type="button" :disabled="sendingDelivery || !!pendingDelivery" @click="failureDraft = null">取消</button>
          </form>
        </li>
        </ul>
      </section>
    </div>
  </section>
</template>

<style scoped>
.courier-workbench {
  display: grid;
  gap: 16px;
}
.workbench-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}
.subtitle {
  margin-top: 4px;
  font-size: 13px;
  color: #4a635b;
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.kpi-card {
  padding: 12px;
  border: 1px solid #d7e3dd;
  border-radius: 6px;
  background: #f7fbf8;
  display: grid;
  gap: 4px;
}
.kpi-label {
  font-size: 13px;
  color: #4a635b;
}
.kpi-value {
  font-size: 26px;
  line-height: 1.2;
  color: #0c5946;
}
.scan-section,
.list-section,
.area-groups,
.history-block {
  display: grid;
  gap: 10px;
}
.scan-mode-bar,
.section-head,
.area-title,
.row-top,
.pending-actions,
.pager {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.mode-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.mode-badge {
  font-size: 13px;
  padding: 4px 10px;
  border-radius: 999px;
  background: #e9efec;
  color: #475d56;
}
.mode-badge.active {
  background: #d8f3e6;
  color: #0b5a45;
  font-weight: 600;
}
.mode-badge.returning {
  background: #fdecc8;
  color: #8a4b08;
  font-weight: 600;
}
.scan-form {
  display: grid;
  gap: 10px;
}
.scan-form.load-return-form {
  padding: 10px;
  border: 1px solid #ecc68c;
  border-radius: 6px;
  background: #fffaf0;
}
.scan-form label {
  display: grid;
  gap: 6px;
  font-size: 14px;
}
.scan-form input {
  min-height: 44px;
  font-size: 16px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}
.scan-form button,
.pending-actions button,
.scan-mode-bar button {
  min-height: 44px;
}
.pending-banner {
  padding: 12px;
  border: 1px solid #e4b4b4;
  border-radius: 6px;
  background: #fdf3f3;
  display: grid;
  gap: 8px;
}
.trip-closure-section {
  display: grid;
  gap: 10px;
}
.trip-action-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border: 1px solid #d7e3dd;
  border-radius: 6px;
  background: #f7fbf8;
}
.close-trip-btn {
  min-height: 44px;
}
.closure-success-banner {
  padding: 12px;
  border: 1px solid #b7dfc9;
  border-radius: 6px;
  background: #effaf3;
  display: grid;
  gap: 6px;
}
.blocking-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 6px;
}
.blocking-list li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 8px;
  border-radius: 4px;
  background: #fff;
  border: 1px solid #f0d0d0;
}
.pending-actions {
  justify-content: flex-start;
}
.op-key,
.meta,
.queue-status,
.empty-note {
  font-size: 13px;
  color: #4a635b;
  overflow-wrap: anywhere;
}
.result-list,
.parcel-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 8px;
}
.result-list li,
.parcel-list li {
  padding: 10px 12px;
  border: 1px solid #e2ebe6;
  border-radius: 6px;
  background: #fbfdfb;
  display: grid;
  gap: 4px;
}
.result-list li.rejected {
  border-color: #ecc6c6;
  background: #fff8f8;
}
.area-group {
  border: 1px solid #d7e3dd;
  border-radius: 6px;
  padding: 10px;
  display: grid;
  gap: 8px;
}
.waybill {
  font-size: 15px;
  font-weight: 600;
  word-break: break-all;
}
.tag {
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 999px;
  background: #edf7f1;
  color: #0c5946;
}
.address {
  font-size: 14px;
  color: #192c26;
  overflow-wrap: anywhere;
}
.ok {
  color: #0c5946;
}
h3 {
  margin: 0;
  font-size: 16px;
}
.trip-group {
  display: grid;
  gap: 8px;
}
.group-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
</style>
