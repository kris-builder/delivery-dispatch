<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import TripStopOrderPanel from './TripStopOrderPanel.vue'
import TripPositionReport from './TripPositionReport.vue'
import { type ApiConflict, ApiError, postJson, requestJson } from './api'
import { failureReasons, type FailureReason, needsDeliveryRetry, recordDelivery, uploadDeliveryProof } from './courierDeliveryApi'
import { createStationTime, formatShiftCode } from './stationTime'

interface Area {
  id: string
  name: string
}

interface PickupItem {
  parcelId: string
  waybillNo: string
  authorizationVersion: string
  releaseId: string | null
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
  tripId: string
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
  signType: 'SELF' | 'FAMILY' | 'GUARD' | null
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

// 语音播报交接区（对标商用共配混扫的格口播报）；嘈杂环境可一键关闭。
const voiceEnabled = ref(true)
function speak(text: string) {
  if (!voiceEnabled.value) return
  const synth = globalThis.speechSynthesis
  if (!synth || typeof SpeechSynthesisUtterance === 'undefined') return
  try {
    synth.cancel()
    const utterance = new SpeechSynthesisUtterance(text)
    utterance.lang = 'zh-CN'
    utterance.rate = 1.05
    synth.speak(utterance)
  } catch { /* 语音不可用时不阻塞扫码 */ }
}

const INTERCEPT_ERROR_CODES = new Set(['PARCEL_INTERCEPTED', 'INTERCEPT_ACTIVE'])
const INTERCEPT_TASKS_PATH = '/staff/me/intercept-tasks'

interface InterceptTask {
  exceptionId: string
  waybillNo: string
  kind: 'INTERCEPT_REFUND' | 'REROUTE_REQUEST'
}

const interceptTasks = ref<InterceptTask[]>([])
const acknowledgedIntercepts = ref(new Set<string>())
const scanIntercept = ref<{ waybillNo: string; message: string } | null>(null)
const interceptAlert = computed(() => {
  if (scanIntercept.value) {
    return {
      ...scanIntercept.value,
      exceptionId: null,
      title: '拦截件 · 严禁派送',
      guidance: '请联系网点确认后续处理。',
    }
  }
  const task = interceptTasks.value.find(item => !acknowledgedIntercepts.value.has(item.exceptionId))
  if (!task) return null
  const rerouted = task.kind === 'REROUTE_REQUEST'
  return {
    ...task,
    title: rerouted ? '上游改址 · 暂停派送' : '退款拦截 · 暂停派送',
    message: rerouted ? '上游申请更改收货地址。' : '上游提交退款拦截。',
    guidance: rerouted ? '请联系网点核实新地址，等待网点通知。' : '请联系网点确认返站处理安排。',
  }
})

watch(interceptAlert, (alert, previous) => {
  if (!alert || (alert.exceptionId && alert.exceptionId === previous?.exceptionId)) return
  globalThis.navigator?.vibrate?.([220, 90, 220])
  speak(alert.title)
})

function raiseInterceptAlert(waybillNo: string, message: string) {
  scanIntercept.value = { waybillNo, message }
}

function confirmInterceptAlert() {
  const alert = interceptAlert.value
  if (alert?.exceptionId) {
    acknowledgedIntercepts.value.add(alert.exceptionId)
  } else {
    scanIntercept.value = null
    void processQueue()
  }
  if (!interceptAlert.value && scanning.value) void nextTick(() => scanInput.value?.focus())
}

let interceptEvents: EventSource | undefined
let interceptRequest: AbortController | undefined
let interceptReconnect: ReturnType<typeof setTimeout> | undefined

async function reloadInterceptTasks() {
  interceptRequest?.abort()
  const controller = new AbortController()
  interceptRequest = controller
  const timer = setTimeout(() => controller.abort(), REFRESH_TIMEOUT_MS)
  try {
    const tasks = await requestJson<InterceptTask[]>(INTERCEPT_TASKS_PATH, { signal: controller.signal })
    if (!controller.signal.aborted) interceptTasks.value = tasks
  } catch (reason) {
    if (controller.signal.aborted) return
    if (reason instanceof ApiError && (reason.status === 401 || reason.status === 403)) {
      interceptTasks.value = []
      stopInterceptEvents()
      if (reason.status === 401) emit('sessionExpired')
    }
  } finally {
    clearTimeout(timer)
    if (interceptRequest === controller) interceptRequest = undefined
  }
}

function startInterceptEvents() {
  if (typeof EventSource === 'undefined') return
  const stream = new EventSource('/api/v1/staff/me/intercept-events')
  interceptEvents = stream
  stream.onopen = () => void reloadInterceptTasks()
  stream.addEventListener('refresh', () => void reloadInterceptTasks())
  stream.onerror = () => {
    if (stream.readyState !== EventSource.CLOSED || interceptEvents !== stream) return
    void reloadInterceptTasks()
    // Native EventSource retries broken connections. Recreate it after a failed HTTP handshake.
    interceptReconnect = setTimeout(startInterceptEvents, 2000)
  }
}

function stopInterceptEvents() {
  clearTimeout(interceptReconnect)
  interceptEvents?.close()
  interceptEvents = undefined
  interceptRequest?.abort()
}

// 有派无签考核红线：已派超 6 小时橙色预警，临近/超过 24 小时红色倒计时。
const nowTick = ref(Date.now())
let ageTimer: ReturnType<typeof setInterval> | undefined
const SIGN_WARN_MS = 6 * 3600 * 1000
const SIGN_RED_MS = 24 * 3600 * 1000
function signAge(item: TripParcelItem): { label: string; tone: 'orange' | 'red' } | null {
  const elapsed = nowTick.value - Date.parse(item.pickedUpAt)
  if (!Number.isFinite(elapsed) || elapsed < SIGN_WARN_MS) return null
  if (elapsed >= SIGN_RED_MS) return { label: `超24h未签 · 已派 ${Math.floor(elapsed / 3600000)}h`, tone: 'red' }
  if (elapsed >= 18 * 3600 * 1000) {
    return { label: `距24h红线剩 ${Math.ceil((SIGN_RED_MS - elapsed) / 3600000)}h`, tone: 'red' }
  }
  return { label: `已派 ${Math.floor(elapsed / 3600000)}h 未签`, tone: 'orange' }
}

// 待送列表按地址/运单号模糊筛单（仅影响展示，不改动 tripGroups 数据）。
const deliveryFilter = ref('')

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

type DeliverySubmission = { parcelId: string; waybillNo: string; reason: FailureReason | null; key: string; signType: 'SELF' | 'FAMILY' | 'GUARD'; proofUrl?: string | null }
const signTypes = ref<Record<string, 'SELF' | 'FAMILY' | 'GUARD'>>({})
const proofKeys = ref<Record<string, string>>({})
const uploadingProofs = ref<Record<string, boolean>>({})
const pendingDelivery = ref<DeliverySubmission | null>(null)
const tripGroups = computed(() => [
  { key: 'OUT_FOR_DELIVERY', label: '派送中', items: (trip.value?.items ?? []).filter(item => item.stage === 'OUT_FOR_DELIVERY') },
  { key: 'PENDING_STATION_RETURN', label: '待返站', items: (trip.value?.items ?? []).filter(item => item.stage === 'PENDING_STATION_RETURN') },
  { key: 'PROCESSED', label: '已处理', items: trip.value?.processedItems ?? [] },
])
// 展示层：待送按接手时间升序（最紧急在前）并支持地址/运单号筛单；tripGroups 原始数据不变。
const visibleTripGroups = computed(() => {
  const keyword = deliveryFilter.value.trim().toLowerCase()
  return tripGroups.value.map(group => {
    if (group.key !== 'OUT_FOR_DELIVERY') return group
    const sorted = [...group.items].sort((a, b) => Date.parse(a.pickedUpAt) - Date.parse(b.pickedUpAt))
    if (!keyword) return { ...group, items: sorted }
    return {
      ...group,
      items: sorted.filter(item =>
        item.waybillNo.toLowerCase().includes(keyword)
        || (item.homeAddress ?? '').toLowerCase().includes(keyword)
        || (item.area?.name ?? '').toLowerCase().includes(keyword)),
    }
  })
})
const latestScan = computed(() => scanHistory.value[0] ?? null)

async function submitDelivery(submission: DeliverySubmission) {
  if (sendingDelivery.value) return
  sendingDelivery.value = true
  deliveryFeedback.value = ''
  try {
    const result = await recordDelivery(
      submission.parcelId,
      submission.reason,
      submission.key,
      submission.signType,
      submission.proofUrl,
    )
    pendingDelivery.value = null
    failureDraft.value = null
    delete proofKeys.value[submission.parcelId]
    const signed = { SELF: '已交给收件人。', FAMILY: '已登记家人代收。', GUARD: '已登记门卫或物业代收。' }
    deliveryFeedback.value = `${result.waybillNo} ${submission.reason ? '已登记失败，待返站。' : signed[submission.signType]}`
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
        if (reason.code === 'PROOF_EXPIRED') delete proofKeys.value[submission.parcelId]
        deliveryFeedback.value = reason.message
        await runRefresh(page.value, {
          manual: false,
          fallbackError: '刷新当前趟次失败，请手动刷新。',
        })
      } else {
        if (reason instanceof ApiError && reason.code === 'INVALID_PROOF_OWNER') delete proofKeys.value[submission.parcelId]
        handleApiError(reason, '投递登记失败。')
      }
    }
  } finally {
    sendingDelivery.value = false
    await nextTick()
    if (scanning.value) scanInput.value?.focus()
  }
}

async function onProofFileChange(item: TripParcelItem, event: Event) {
  const input = event.target as HTMLInputElement | null
  const file = input?.files?.[0]
  if (!file) return
  uploadingProofs.value[item.parcelId] = true
  deliveryFeedback.value = ''
  try {
    const uploaded = await uploadDeliveryProof(item.parcelId, file)
    proofKeys.value[item.parcelId] = uploaded.objectKey
    emitToast(`${item.waybillNo} 签收凭证已上传，确认签收时将自动关联。`, 'success')
  } catch (reason) {
    handleApiError(reason, '签收凭证上传失败。')
  } finally {
    delete uploadingProofs.value[item.parcelId]
    if (input) input.value = ''
  }
}

function clearProof(parcelId: string) {
  delete proofKeys.value[parcelId]
}

function startDelivery(item: TripParcelItem, reason: FailureReason | null) {
  if (pendingDelivery.value) return
  void submitDelivery({
    parcelId: item.parcelId,
    waybillNo: item.waybillNo,
    reason,
    signType: signTypes.value[item.parcelId] ?? 'SELF',
    proofUrl: reason ? null : (proofKeys.value[item.parcelId] ?? null),
    key: crypto.randomUUID(),
  })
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
    if (interceptEvents) void reloadInterceptTasks()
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

defineExpose({ refresh: () => loadAll() })

onMounted(() => {
  startInterceptEvents()
  void loadAll(1)
  ageTimer = setInterval(() => { nowTick.value = Date.now() }, 30000)
})
onUnmounted(() => {
  stopInterceptEvents()
  activeRefreshController?.abort()
  clearInterval(ageTimer)
})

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
      tripId: trip.value.items.find(item => item.waybillNo === value)?.tripId ?? trip.value.tripId,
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
  if (sending.value || pendingConfirmation.value || scanIntercept.value || !scanQueue.value.length) return
  sending.value = true
  try {
    while (scanQueue.value.length && !pendingConfirmation.value && !scanIntercept.value) {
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
          if (reason.code && INTERCEPT_ERROR_CODES.has(reason.code)) {
            raiseInterceptAlert(scan.waybillNo, reason.message)
            return
          }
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
        speak(result.area?.name ? `${result.area.name}，回库成功` : '回库成功')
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
        if (reason.code && INTERCEPT_ERROR_CODES.has(reason.code)) {
          raiseInterceptAlert(scan.waybillNo, reason.message)
          return
        }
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
      speak(result.area?.name ? `${result.area.name}，领件成功` : '领件成功')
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
        <h2>今日派送任务</h2>
        <p class="subtitle">
          <template v-if="trip">
            今日任务 · 班次 {{ formatShiftCode(trip.shiftCode) }} · 开始
            <time :datetime="trip.openedAt">{{ stationTime.format(trip.openedAt) }}</time>
          </template>
          <template v-else>
            还没有今日任务，首笔领件扫码后自动开始
          </template>
        </p>
      </div>
      <button type="button" data-testid="refresh-btn" :disabled="loading" @click="loadAll(page)">刷新</button>
    </div>

    <div class="kpi-grid">
      <div class="kpi-card">
        <span class="kpi-label">待领件</span>
        <strong class="kpi-value" data-testid="pending-count">{{ pickupPage.total }}</strong>
      </div>
      <div class="kpi-card">
        <span class="kpi-label">已领件</span>
        <strong class="kpi-value" data-testid="picked-up-count">{{ trip ? trip.pickedUpCount : 0 }}</strong>
      </div>
    </div>

    <div v-if="trip || pendingClosure || closureFeedback" class="trip-closure-section">
      <div v-if="trip" class="trip-action-bar" data-testid="trip-closure-bar">
        <span class="meta">今日任务 · 已领 {{ trip.pickedUpCount }} 件
          <details class="tech-details"><summary>技术信息</summary><span class="tech-details-body" translate="no">趟次 #{{ trip.tripId }} · 版本 {{ trip.version }}</span></details>
        </span>
        <button
          type="button"
          class="close-trip-btn"
          data-testid="close-trip-btn"
          :disabled="loading || closingTrip || !!pendingClosure"
          @click="closeCurrentTrip"
        >
          {{ closingTrip ? '正在结束…' : '结束今日派送' }}
        </button>
      </div>

      <div
        v-if="pendingClosure"
        class="pending-banner"
        role="alert"
        data-testid="pending-closure-confirmation"
      >
        <p class="error">
          今日任务结束结果待确认：{{ pendingClosure.note }}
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
      <!-- 上黑下白扫码视口：连扫不跳页，扫完大字显示交接区与结果 -->
      <div class="scan-viewport" :class="{ returning: scanMode === 'load_return', idle: scanMode === 'idle' }">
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
              type="button"
              class="voice-toggle"
              :aria-pressed="voiceEnabled"
              @click="voiceEnabled = !voiceEnabled"
            >
              语音播报：{{ voiceEnabled ? '开' : '关' }}
            </button>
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

        <div class="scan-display" aria-live="polite">
          <template v-if="latestScan">
            <code class="scan-waybill">{{ latestScan.waybillNo }}</code>
            <strong class="scan-area" :class="{ rejected: !!latestScan.errorCode }">
              {{ latestScan.areaName ?? (latestScan.errorCode ? '异常件' : '直派交接区') }}
            </strong>
            <span class="scan-message" :class="{ rejected: !!latestScan.errorCode }">{{ latestScan.message }}</span>
          </template>
          <span v-else class="scan-idle">等待扫码 · 扫描后在此大字显示交接区与结果</span>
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
              :placeholder="scanMode === 'load_return' ? '请复扫需装车回库的运单号…' : '请扫描或输入运单号…'"
            >
          </label>
          <button type="submit" data-testid="pickup-scan-submit">
            {{ scanMode === 'load_return' ? '确认回库' : '确认领件' }}
          </button>
        </form>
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
      <div class="section-head">
        <h3>本趟投递</h3>
        <input
          v-model="deliveryFilter"
          class="delivery-filter"
          type="search"
          maxlength="64"
          placeholder="按楼栋/小区/运单号筛单…"
          aria-label="按地址或运单号筛选待送件"
        >
      </div>
      <TripPositionReport v-if="trip" :key="'position-' + trip.tripId" :trip-id="trip.tripId"
        @session-expired="emit('sessionExpired')" />
      <TripStopOrderPanel v-if="trip && tripGroups[0]?.items.length" :key="trip.tripId" :trip-id="trip.tripId"
        :trip-version="trip.version" @session-expired="emit('sessionExpired')" />
      <p v-if="deliveryFeedback" role="status">{{ deliveryFeedback }}</p>
      <button v-if="pendingDelivery" :disabled="sendingDelivery" @click="submitDelivery(pendingDelivery)">
        重试本次登记
      </button>
      <p v-if="tripGroups.every(group => !group.items.length)" class="empty-note" data-testid="trip-empty">
        本趟暂无已领包裹。
      </p>
      <p v-else-if="deliveryFilter.trim() && visibleTripGroups.every(group => !group.items.length)" class="empty-note">
        没有匹配「{{ deliveryFilter.trim() }}」的待送运单。
      </p>
      <section v-for="group in visibleTripGroups.filter(group => group.items.length)" :key="group.key" class="trip-group">
        <div class="group-head">
          <h4>{{ group.label }}</h4>
          <span
            class="badge"
            :class="group.key === 'OUT_FOR_DELIVERY' ? 'badge--orange' : group.key === 'PENDING_STATION_RETURN' ? 'badge--red' : 'badge--green'"
          >
            {{ group.key === 'OUT_FOR_DELIVERY' ? '派送中' : group.key === 'PENDING_STATION_RETURN' ? '失败待返站' : '已结清' }} · {{ group.items.length }}
          </span>
        </div>
        <ul class="parcel-list" :data-testid="group.key === 'OUT_FOR_DELIVERY' ? 'trip-items' : undefined">
        <li v-for="item in group.items" :key="item.tripParcelId">
          <div class="row-top">
            <code class="waybill">{{ item.waybillNo }}</code>
            <span v-if="item.area" class="tag">{{ item.area.name }}</span>
            <span
              v-if="group.key === 'OUT_FOR_DELIVERY' && signAge(item)"
              class="badge"
              :class="signAge(item)?.tone === 'red' ? 'badge--red' : 'badge--orange'"
            >
              {{ signAge(item)?.label }}
            </span>
            <span
              v-if="item.outcome"
              class="badge"
              :class="item.outcome === 'DELIVERED_TO_RECIPIENT' ? 'badge--green' : 'badge--blue'"
            >
              {{ item.outcome === 'DELIVERED_TO_RECIPIENT' ? '已签收' : '网点已收回' }}
              <template v-if="item.outcome === 'DELIVERED_TO_RECIPIENT' && item.signType">
                · {{ { SELF: '本人签收', FAMILY: '家人代收', GUARD: '门卫或物业代收' }[item.signType] }}
              </template>
            </span>
          </div>
          <p v-if="item.homeAddress" class="address">{{ item.homeAddress }}</p>
          <p class="meta">
            接手时间 <time :datetime="item.pickedUpAt">{{ stationTime.format(item.pickedUpAt) }}</time>
            · 有效投递尝试 {{ item.attemptCount }} 次
          </p>
          <div v-if="group.key === 'OUT_FOR_DELIVERY' && item.deliveryMethod === 'HOME'" class="mode-actions">
            <label>签收类型
              <select v-model="signTypes[item.parcelId]" :disabled="sendingDelivery || !!pendingDelivery">
                <option :value="undefined">本人签收</option>
                <option value="FAMILY">家人代收</option>
                <option value="GUARD">门卫或物业代收</option>
              </select>
            </label>
            <label class="proof-upload">签收凭证（可选）
              <input type="file" accept="image/jpeg,image/png,image/webp"
                :disabled="sendingDelivery || !!pendingDelivery || !!uploadingProofs[item.parcelId]"
                @change="onProofFileChange(item, $event)" />
            </label>
            <span v-if="uploadingProofs[item.parcelId]" class="meta">正在上传凭证…</span>
            <span v-else-if="proofKeys[item.parcelId]" class="meta">
              已上传凭证
              <button type="button" class="link-btn" :disabled="sendingDelivery || !!pendingDelivery" @click="clearProof(item.parcelId)">移除</button>
            </span>
            <button type="button" class="primary signoff-btn" :disabled="sendingDelivery || !!pendingDelivery || !!uploadingProofs[item.parcelId]" @click="startDelivery(item, null)">{{ signTypes[item.parcelId] ? '确认代收' : '确认交给收件人' }}</button>
            <button type="button" :disabled="sendingDelivery || !!pendingDelivery"
              @click="failureDraft = { parcelId: item.parcelId, reason: '' }">登记投递失败</button>
          </div>
          <form v-if="failureDraft?.parcelId === item.parcelId && group.key === 'OUT_FOR_DELIVERY'" class="mode-actions"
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

    <!-- 拦截件红屏强警：锁定连扫，确认转入异常处理后才继续（错误码扩展点待后端接入） -->
    <div v-if="interceptAlert" class="intercept-overlay" role="alertdialog" aria-modal="true" aria-label="拦截件强警">
      <div class="intercept-card">
        <strong class="intercept-title">{{ interceptAlert.title }}</strong>
        <code class="waybill intercept-waybill">{{ interceptAlert.waybillNo }}</code>
        <p class="intercept-message">{{ interceptAlert.message }}</p>
        <p class="intercept-action">{{ interceptAlert.guidance }}</p>
        <button type="button" class="primary" @click="confirmInterceptAlert">知道了</button>
      </div>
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
  color: var(--c-muted);
}
.kpi-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.kpi-card {
  padding: 12px 14px;
  border: 1px solid var(--c-border);
  border-left: 3px solid var(--c-brand);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
  display: grid;
  gap: 4px;
}
.kpi-label {
  font-size: 12px;
  color: var(--c-muted);
  letter-spacing: .02em;
}
.kpi-value {
  font-family: var(--font-mono);
  font-variant-numeric: tabular-nums;
  font-size: 26px;
  line-height: 1.2;
  color: var(--c-text);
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

/* 上黑下白扫码视口：连扫不跳页，结果大字显示 */
.scan-viewport {
  display: grid;
  gap: 12px;
  padding: 14px;
  background: var(--c-nav);
  border: 1px solid #334155;
  border-radius: var(--radius);
  color: #e2e8f0;
}
.scan-viewport.idle { background: var(--c-ink-2); }
.scan-viewport.returning { border-color: var(--c-orange); box-shadow: inset 0 0 0 1px var(--c-orange); }
.scan-viewport .mode-actions button {
  min-height: 40px;
  color: #e2e8f0;
  background: rgb(255 255 255 / 8%);
  border-color: rgb(255 255 255 / 22%);
}
.scan-viewport .mode-actions button:hover:not(:disabled) {
  background: rgb(255 255 255 / 16%);
  border-color: rgb(255 255 255 / 40%);
}
.scan-viewport .mode-actions button[data-testid='start-scan-btn'] {
  color: #fff;
  background: var(--c-brand);
  border-color: var(--c-brand);
  font-weight: 600;
}
.scan-viewport .mode-actions button[data-testid='start-scan-btn']:hover:not(:disabled) {
  background: var(--c-brand-strong);
  border-color: var(--c-brand-strong);
}
.voice-toggle { font-size: 13px; }
.mode-badge {
  font-size: 12px;
  font-weight: 600;
  padding: 4px 10px;
  border-radius: 3px;
  background: rgb(255 255 255 / 10%);
  color: #cbd5e1;
  border: 1px solid rgb(255 255 255 / 15%);
}
.mode-badge.active { background: rgb(37 99 235 / 25%); color: #93c5fd; border-color: rgb(59 130 246 / 50%); }
.mode-badge.returning { background: rgb(217 119 6 / 22%); color: #fcd34d; border-color: rgb(217 119 6 / 50%); }
.scan-display {
  display: grid;
  gap: 4px;
  justify-items: center;
  align-content: center;
  text-align: center;
  min-height: 96px;
  padding: 10px 8px;
  border: 1px dashed rgb(255 255 255 / 18%);
  border-radius: var(--radius-sm);
}
.scan-waybill { font-size: 20px; font-weight: 600; color: #fff; letter-spacing: .04em; word-break: break-all; }
.scan-area { font-size: 26px; line-height: 1.2; color: #93c5fd; letter-spacing: .02em; }
.scan-area.rejected { color: #fca5a5; }
.scan-message { font-size: 13px; color: #cbd5e1; }
.scan-message.rejected { color: #fca5a5; }
.scan-idle { font-size: 13px; color: #94a3b8; }
.scan-form { display: grid; gap: 10px; }
.scan-form label { display: grid; gap: 6px; font-size: 13px; color: #cbd5e1; }
.scan-form input {
  min-height: 48px;
  font-size: 17px;
  font-family: var(--font-mono);
  letter-spacing: .05em;
  background: #fff;
  border-color: #334155;
}
.scan-form button { min-height: 48px; font-size: 16px; }
.scan-viewport.returning .scan-form input { border-color: var(--c-orange); }
.pending-actions button { min-height: 44px; }

.pending-banner {
  padding: 12px;
  border: 1px solid var(--c-red-line);
  border-left: 3px solid var(--c-red);
  border-radius: var(--radius-sm);
  background: var(--c-red-soft);
  display: grid;
  gap: 8px;
}
.trip-closure-section { display: grid; gap: 10px; }
.trip-action-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
}
.close-trip-btn {
  min-height: 44px;
  color: var(--c-red-strong);
  border-color: var(--c-red-line);
}
.close-trip-btn:hover:not(:disabled) { background: var(--c-red-soft); border-color: var(--c-red); }
.closure-success-banner {
  padding: 12px;
  border: 1px solid var(--c-green-line);
  border-left: 3px solid var(--c-green);
  border-radius: var(--radius-sm);
  background: var(--c-green-soft);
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
  border-radius: var(--radius-sm);
  background: #fff;
  border: 1px solid var(--c-red-line);
}
.pending-actions { justify-content: flex-start; }
.op-key,
.meta,
.queue-status {
  font-size: 13px;
  color: var(--c-muted);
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
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface);
  display: grid;
  gap: 4px;
}
.result-list li.rejected {
  border-color: var(--c-red-line);
  border-left: 3px solid var(--c-red);
  background: var(--c-red-soft);
}
.area-group {
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  padding: 10px;
  display: grid;
  gap: 8px;
  background: var(--c-surface-2);
}
.area-title strong { font-size: 14px; }
.area-title span { font-size: 12px; color: var(--c-muted); font-family: var(--font-mono); }
.waybill {
  font-family: var(--font-mono);
  font-size: 15px;
  font-weight: 600;
  letter-spacing: .02em;
  word-break: break-all;
}
.tag {
  font-size: 12px;
  padding: 2px 8px;
  border-radius: 3px;
  background: var(--c-gray-soft);
  border: 1px solid var(--c-border);
  color: var(--c-ink-2);
}
.address {
  font-size: 14px;
  color: var(--c-ink-2);
  overflow-wrap: anywhere;
}
h3 { margin: 0; font-size: 16px; }
.trip-group { display: grid; gap: 8px; }
.group-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.delivery-filter {
  width: min(100%, 230px);
  min-height: 36px;
  font-size: 13px;
}
.signoff-btn { min-height: 44px; }

/* 拦截件红屏强警 */
.intercept-overlay {
  position: fixed;
  inset: 0;
  z-index: 900;
  display: grid;
  place-items: center;
  padding: 20px;
  background: rgb(153 27 27 / 72%);
  animation: intercept-flash .5s ease-in-out 2;
}
@keyframes intercept-flash {
  0%, 100% { background: rgb(153 27 27 / 72%); }
  50% { background: rgb(220 38 38 / 85%); }
}
.intercept-card {
  width: min(100%, 360px);
  display: grid;
  gap: 10px;
  padding: 20px;
  background: #fff;
  border: 2px solid var(--c-red);
  border-radius: var(--radius);
  box-shadow: var(--shadow-lg);
}
.intercept-title { color: var(--c-red-strong); font-size: 18px; }
.intercept-waybill { font-size: 20px; word-break: break-all; }
.intercept-message { font-size: 14px; color: var(--c-ink-2); overflow-wrap: anywhere; }
.intercept-action { font-size: 13px; color: var(--c-red-strong); font-weight: 600; }
.intercept-card button {
  min-height: 48px;
  background: var(--c-red);
  border-color: var(--c-red);
}
.intercept-card button:hover:not(:disabled) { background: var(--c-red-strong); border-color: var(--c-red-strong); }

.demo-intercept button { min-height: 36px; padding: 4px 12px; color: var(--c-red-strong); border-color: var(--c-red-line); background: var(--c-red-soft); font-weight: 600; }
</style>
