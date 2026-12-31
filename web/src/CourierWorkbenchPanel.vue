<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import OfflineSyncPanel from './OfflineSyncPanel.vue'
import { ApiError, postJson, requestJson } from './api'
import { failureReasons as batchFailureReasons, type ScanRejection } from './batchScanApi'
import { failureReasons, type FailureReason, needsDeliveryRetry, recordDelivery, uploadDeliveryProof } from './courierDeliveryApi'
import {
  buildWorkGroups,
  computeSignAge,
  type CurrentWorkDetail,
  type CurrentWorkResponse,
  type DeliverySubmission,
  filterVisibleWorkGroups,
  formatLoadReturnOutcome,
  formatPickupOutcome,
  groupPendingByArea,
  type HeldParcelItem,
  INTERCEPT_ERROR_CODES,
  INTERCEPT_TASKS_PATH,
  type InterceptTask,
  isBlocked, requiresReview,
  isNonRetryableApiError,
  type LoadReturnOperation,
  type LoadReturnResult,
  overnightLabel,
  type PendingConfirmation,
  type PickupItemPage,
  type PickupOperation,
  type PickupResult,
  type QueuedScan,
  retryableFailureNote,
  type ScanHistoryEntry,
  type ScanMode,
  verifyOperationReceipt,
} from './courierWorkbenchHelpers'
import { createStationTime } from './stationTime'

const props = withDefaults(defineProps<{ showcase?: boolean; accountScope?: string }>(), { showcase: false })
const emit = defineEmits<{ sessionExpired: [] }>()

const stationTime = createStationTime()
const REFRESH_TIMEOUT_MS = 5000
const page = ref(1)
const pageSize = 100
const pickupPage = ref<PickupItemPage>({ items: [], page: 1, pageSize, total: 0 })
const work = ref<CurrentWorkDetail | null>(null)
const loading = ref(false)
const error = ref('')
let refreshGeneration = 0
let manualRefreshGeneration = 0
let activeRefreshController: AbortController | null = null
// 组件卸载后停止后续提交与自动重试，避免退出页面仍发请求；查证/回库请求随该控制器中止。
let disposed = false
const operationController = new AbortController()

const scanMode = ref<ScanMode>('idle')
// 回库原因（任务书 2.3）：普通临时/滞留 + 问题原因；受阻件默认带出该票最近未解决原因，可按事实纠正。
const returnReason = ref('LOAD_RETURN')
const returnReasonChoices = [
  { code: 'LOAD_RETURN', label: '装不下 / 临时放回（当天可再领）' },
  { code: 'UNDELIVERED_TODAY', label: '当日未派完' },
  { code: 'RECIPIENT_RESCHEDULE', label: '收件人要求改日送' },
  ...failureReasons.map(reason => ({ code: reason.code as string, label: reason.label })),
]
const scanning = computed(() => scanMode.value !== 'idle')
const scanInput = ref<HTMLInputElement | null>(null)
const waybillInput = ref('')
const scanQueue = ref<QueuedScan[]>([])
const sending = ref(false)
const pendingConfirmation = ref<PendingConfirmation | null>(null)
const scanHistory = ref<ScanHistoryEntry[]>([])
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
function signAge(item: HeldParcelItem) {
  return computeSignAge(item.pickedUpAt, nowTick.value)
}
function overnightBadge(item: HeldParcelItem) {
  return overnightLabel(item.pickedUpAt, nowTick.value)
}
function jumpToSection(id: string) {
  void nextTick(() => {
    globalThis.document?.getElementById?.(id)?.scrollIntoView?.({ behavior: 'smooth', block: 'start' })
  })
}

// 待送列表按地址/运单号模糊筛单（仅影响展示，不改动 workGroups 数据）。
const deliveryFilter = ref('')

function emitToast(message: string, kind: 'success' | 'error' | 'warning' | 'info' = 'success') {
  globalThis.window?.dispatchEvent?.(new CustomEvent('app-toast', { detail: { message, kind } }))
}

const simulatedScanOptions = computed(() => {
  const queued = new Set(scanQueue.value.map(item => item.waybillNo))
  if (scanMode.value === 'load_return') {
    return (work.value?.items ?? [])
      .filter(item => item.stage === 'OUT_FOR_DELIVERY' && !queued.has(item.waybillNo))
      .map(item => ({
        waybillNo: item.waybillNo,
        label: `${item.waybillNo}${item.area ? ` · ${item.area.name}` : ''}`,
      }))
  }
  return pickupPage.value.items
    .filter(item => !queued.has(item.waybillNo))
    .map(item => ({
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

const signTypes = ref<Record<string, 'SELF' | 'FAMILY' | 'GUARD'>>({})
const proofKeys = ref<Record<string, string>>({})
const uploadingProofs = ref<Record<string, boolean>>({})
const pendingDelivery = ref<DeliverySubmission | null>(null)
const workGroups = computed(() => buildWorkGroups(work.value))
const heldCount = computed(() => work.value?.items.length ?? 0)
const blockedCount = computed(() => (work.value?.items ?? []).filter(isBlocked).length)
const processedItems = computed(() => work.value?.processedItems ?? [])
// 展示层：待送按接手时间升序（最紧急在前）并支持地址/运单号筛单；workGroups 原始数据不变。
const visibleWorkGroups = computed(() => filterVisibleWorkGroups(workGroups.value, deliveryFilter.value))
const visibleHeldGroups = computed(() => visibleWorkGroups.value.filter(g => g.key !== 'PROCESSED'))
const latestScan = computed(() => scanHistory.value[0] ?? null)

// 批量选择模式：与单票共用同一手持数据源和筛单结果。
const BATCH_LIMIT = 100
type BatchOperation = 'signoffs' | 'failures'
interface BatchSubmission {
  operation: BatchOperation
  items: { receivedEventId: string; parcelId: string; waybillNo: string; clientEventId: string; reasonCode?: string }[]
}
const batchMode = ref(false)
const selectedBatchIds = ref(new Set<string>())
const batchReasonCode = ref<string>(batchFailureReasons[0].value)
const batchSubmission = ref<BatchSubmission | null>(null)
const batchBusy = ref(false)
const batchStatus = ref('')
const batchError = ref('')
const batchLimitWarning = ref('')
const batchFailedByParcel = ref<Record<string, string>>({})
const batchFailedList = ref<{ parcelId: string; waybillNo: string; message: string }[]>([])

function isBatchEligible(item: HeldParcelItem): boolean {
  return item.stage === 'OUT_FOR_DELIVERY' && item.deliveryMethod === 'HOME'
}

const visibleEligibleItems = computed(() =>
  visibleHeldGroups.value.flatMap(group => group.items).filter(isBatchEligible),
)
const selectableItems = computed(() => visibleEligibleItems.value)
const eligibleIdSet = computed(() => new Set(selectableItems.value.map(item => item.parcelId)))
const allVisibleSelected = computed(() => {
  const cap = Math.min(selectableItems.value.length, BATCH_LIMIT)
  return cap > 0 && selectedBatchIds.value.size >= cap
})

function pruneBatchSelection() {
  const valid = eligibleIdSet.value
  const next = new Set<string>()
  selectedBatchIds.value.forEach(id => {
    if (valid.has(id)) next.add(id)
  })
  if (next.size !== selectedBatchIds.value.size) {
    selectedBatchIds.value = next
  }
  const nextFailed: Record<string, string> = {}
  for (const [id, msg] of Object.entries(batchFailedByParcel.value)) {
    if (valid.has(id)) nextFailed[id] = msg
  }
  batchFailedByParcel.value = nextFailed
}

function resetBatchState() {
  batchMode.value = false
  selectedBatchIds.value = new Set()
  batchSubmission.value = null
  batchStatus.value = ''
  batchError.value = ''
  batchLimitWarning.value = ''
  batchFailedByParcel.value = {}
  batchFailedList.value = []
}

watch(eligibleIdSet, () => {
  pruneBatchSelection()
}, { flush: 'sync' })

function toggleBatchMode() {
  if (batchSubmission.value || batchBusy.value) return
  batchMode.value = !batchMode.value
  batchLimitWarning.value = ''
  if (!batchMode.value) {
    selectedBatchIds.value = new Set()
    batchError.value = ''
  } else {
    pruneBatchSelection()
  }
}

function toggleBatchItem(item: HeldParcelItem) {
  if (batchBusy.value || batchSubmission.value || !eligibleIdSet.value.has(item.parcelId)) return
  batchLimitWarning.value = ''
  const next = new Set(selectedBatchIds.value)
  if (next.has(item.parcelId)) {
    next.delete(item.parcelId)
  } else {
    if (next.size >= BATCH_LIMIT) {
      batchLimitWarning.value = `单次批量操作上限 ${BATCH_LIMIT} 件，已达上限；请先提交当前选中项，其余分批处理。`
      return
    }
    next.add(item.parcelId)
  }
  selectedBatchIds.value = next
}

function toggleSelectAllVisible() {
  if (batchBusy.value || batchSubmission.value) return
  batchLimitWarning.value = ''
  if (allVisibleSelected.value) {
    const next = new Set(selectedBatchIds.value)
    for (const item of selectableItems.value) next.delete(item.parcelId)
    selectedBatchIds.value = next
    return
  }
  const next = new Set<string>()
  for (const item of selectableItems.value) {
    if (next.size >= BATCH_LIMIT) break
    next.add(item.parcelId)
  }
  selectedBatchIds.value = next
  if (selectableItems.value.length > BATCH_LIMIT) {
    batchLimitWarning.value = `当前符合条件共 ${selectableItems.value.length} 件，单次批量接口上限 ${BATCH_LIMIT} 件，已选中前 ${BATCH_LIMIT} 件，其余请分批处理。`
  }
}

async function submitBatch(operation: BatchOperation) {
  if (batchBusy.value || loading.value) return
  if (!batchSubmission.value) {
    const picked = selectableItems.value.filter(item => selectedBatchIds.value.has(item.parcelId))
    if (!picked.length) return
    if (operation === 'signoffs' && picked.some(requiresReview)) {
      batchError.value = '已选运单中有需网点核实的问题件，请取消勾选后再签收。'
      return
    }
    if (picked.length > BATCH_LIMIT) {
      batchLimitWarning.value = `已选 ${picked.length} 件，超过单次批量上限 ${BATCH_LIMIT} 件，请缩减后分批提交。`
      return
    }
    batchSubmission.value = {
      operation,
      items: picked.map(item => ({
        receivedEventId: item.receivedEventId,
        parcelId: item.parcelId,
        waybillNo: item.waybillNo,
        clientEventId: crypto.randomUUID(),
        reasonCode: operation === 'failures' ? batchReasonCode.value : undefined,
      })),
    }
  }
  const current = batchSubmission.value
  batchBusy.value = true
  batchError.value = ''
  batchStatus.value = ''
  batchLimitWarning.value = ''
  try {
    const result = await postJson<{ succeeded: string[]; failed: ScanRejection[] }>(
      `/staff/delivery-${current.operation}/batch`,
      {
        items: current.items.map(({ parcelId, receivedEventId, clientEventId, reasonCode }) => ({
          receivedEventId,
          parcelId,
          clientEventId,
          reasonCode,
          signType: current.operation === 'signoffs' ? 'SELF' : undefined,
        })),
      },
      { signal: AbortSignal.timeout(12000) },
    )
    const itemByKey = new Map(current.items.map(item => [item.clientEventId, item]))
    const succeededSet = new Set(result.succeeded)
    const nextSelected = new Set(selectedBatchIds.value)
    succeededSet.forEach(key => {
      const done = itemByKey.get(key)
      if (done) nextSelected.delete(done.parcelId)
    })
    selectedBatchIds.value = nextSelected
    const nextFailedByParcel: Record<string, string> = {}
    const nextFailedList: { parcelId: string; waybillNo: string; message: string }[] = []
    for (const rej of result.failed) {
      const target = itemByKey.get(rej.clientEventId)
      if (target) {
        nextFailedByParcel[target.parcelId] = rej.message
        nextFailedList.push({ parcelId: target.parcelId, waybillNo: target.waybillNo, message: rej.message })
      } else {
        nextFailedList.push({ parcelId: rej.clientEventId, waybillNo: rej.clientEventId, message: rej.message })
      }
    }
    batchFailedByParcel.value = nextFailedByParcel
    batchFailedList.value = nextFailedList
    batchStatus.value = `批量${current.operation === 'signoffs' ? '本人签收' : '问题件'}完成：成功 ${result.succeeded.length} 件，失败 ${result.failed.length} 件。`
    emitToast(batchStatus.value, result.failed.length ? 'warning' : 'success')
    batchSubmission.value = null
    await runRefresh(page.value, {
      manual: false,
      fallbackError: '批量提交已完成，但刷新待送列表失败，请手动刷新。',
    })
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) {
      emit('sessionExpired')
      return
    }
    if (isNonRetryableApiError(reason)) {
      // 服务端 4xx 业务拒绝直接提示，绝不当作断网入离线队列，也不保留无效重发批次。
      batchSubmission.value = null
      batchError.value = reason.message
      if (reason.status === 409) {
        await runRefresh(page.value, {
          manual: false,
          fallbackError: '刷新待送列表失败，请手动刷新。',
        })
      }
    } else {
      batchError.value = `${retryableFailureNote(reason)} 请点击「重试原批次」。`
    }
  } finally {
    batchBusy.value = false
  }
}

function onOfflineSynced() {
  void runRefresh(page.value, {
    manual: false,
    fallbackError: '离线同步已完成，但刷新待送列表失败，请手动刷新。',
  })
}

async function submitDelivery(submission: DeliverySubmission) {
  if (sendingDelivery.value) return
  sendingDelivery.value = true
  deliveryFeedback.value = ''
  try {
    let result: { waybillNo: string }
    try {
      result = await recordDelivery(
        submission.parcelId,
        submission.reason,
        submission.key,
        submission.receivedEventId,
        submission.signType,
        submission.proofUrl,
      )
    } catch (first) {
      // 网络抖动自动重试一次（同一操作键幂等），仍失败才交给配送员手动重试。
      if (!needsDeliveryRetry(first)) throw first
      await new Promise(resolve => setTimeout(resolve, 600))
      if (disposed) return
      result = await recordDelivery(
        submission.parcelId,
        submission.reason,
        submission.key,
        submission.receivedEventId,
        submission.signType,
        submission.proofUrl,
      )
    }
    pendingDelivery.value = null
    failureDraft.value = null
    delete proofKeys.value[submission.parcelId]
    const signed = { SELF: '已交给收件人。', FAMILY: '已登记家人代收。', GUARD: '已登记门卫或物业代收。' }
    deliveryFeedback.value = `${result.waybillNo} ${submission.reason ? '已登记受阻，仍可继续派送或交回网点。' : signed[submission.signType]}`
    emitToast(deliveryFeedback.value, submission.reason ? 'warning' : 'success')
    if (!disposed) await loadAll()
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
          fallbackError: '刷新待送列表失败，请手动刷新。',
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

async function onProofFileChange(item: HeldParcelItem, event: Event) {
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

function startDelivery(item: HeldParcelItem, reason: FailureReason | null) {
  if (pendingDelivery.value) return
  void submitDelivery({
    receivedEventId: item.receivedEventId,
    parcelId: item.parcelId,
    waybillNo: item.waybillNo,
    reason,
    signType: signTypes.value[item.parcelId] ?? 'SELF',
    proofUrl: reason ? null : (proofKeys.value[item.parcelId] ?? null),
    key: crypto.randomUUID(),
  })
}

// 单票交回网点：复用扫码队列的幂等/查证/重试基础设施；受阻件带出最近未解决原因，其余普通回库 LOAD_RETURN。
function returnToNetwork(item: HeldParcelItem) {
  if (item.stage !== 'OUT_FOR_DELIVERY') return
  if (sendingDelivery.value || pendingDelivery.value) return
  scanQueue.value.push({
    mode: 'load_return',
    waybillNo: item.waybillNo,
    receivedEventId: item.receivedEventId,
    reasonCode: item.lastProblemReason ?? 'LOAD_RETURN',
    key: crypto.randomUUID(),
  })
  void processQueue()
}

const groupedPending = computed(() => groupPendingByArea(pickupPage.value.items))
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
    requestJson<CurrentWorkResponse>('/staff/me/current-work', { signal }),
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
    work.value = current.work
    if (interceptEvents) void reloadInterceptTasks()
    if (!current.work?.items.length && scanMode.value === 'load_return') {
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
    fallbackError: '读取待领清单与派件状态失败，请重试。',
  })
}

defineExpose({ refresh: () => loadAll() })

onMounted(() => {
  startInterceptEvents()
  void loadAll(1)
  ageTimer = setInterval(() => { nowTick.value = Date.now() }, 30000)
})
onUnmounted(() => {
  disposed = true
  operationController.abort()
  stopInterceptEvents()
  activeRefreshController?.abort()
  clearInterval(ageTimer)
})

function startScanning() {
  scanMode.value = 'pickup'
  void nextTick(() => scanInput.value?.focus())
}

function startLoadReturnScanning() {
  if (!heldCount.value) return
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
    const matched = work.value?.items.find(item => item.waybillNo === value && item.stage === 'OUT_FOR_DELIVERY')
    // 默认原因下受阻件带出最近未解决原因；显式选择其他原因视为按事实纠正。
    const reasonCode = matched?.lastProblemReason && returnReason.value === 'LOAD_RETURN'
      ? matched.lastProblemReason : returnReason.value
    scanQueue.value.push({
      mode: 'load_return',
      waybillNo: value,
      receivedEventId: matched?.receivedEventId ?? null,
      reasonCode,
      key: crypto.randomUUID(),
    })
  } else {
    scanQueue.value.push({
      mode: 'pickup',
      waybillNo: value,
      key: crypto.randomUUID(),
    })
  }
  waybillInput.value = ''
  scanInput.value?.focus()
  void processQueue()
}

function pushHistory(entry: ScanHistoryEntry) {
  scanHistory.value = [entry, ...scanHistory.value].slice(0, 12)
}

function refreshQuietly(mode: 'pickup' | 'load_return' = 'pickup') {
  return runRefresh(page.value, {
    manual: false,
    fallbackError: mode === 'load_return'
      ? '装车回库已提交，但刷新清单失败，请手动刷新。'
      : '领件已提交，但刷新清单失败，请手动刷新。',
  })
}

async function processQueue() {
  if (disposed || sending.value || pendingConfirmation.value || scanIntercept.value || !scanQueue.value.length) return
  sending.value = true
  try {
    while (!disposed && scanQueue.value.length && !pendingConfirmation.value && !scanIntercept.value) {
      const scan = scanQueue.value[0]
      if (scan.mode === 'load_return') {
        let result: LoadReturnResult
        try {
          const loadReturnBody: Record<string, string> = {
            waybillNo: scan.waybillNo,
            reasonCode: scan.reasonCode ?? 'LOAD_RETURN',
          }
          if (scan.receivedEventId) loadReturnBody.receivedEventId = scan.receivedEventId
          result = await postJson<LoadReturnResult>(
            '/staff/me/load-returns',
            loadReturnBody,
            {
              operationKey: scan.key,
              signal: AbortSignal.any([AbortSignal.timeout(8000), operationController.signal]),
            },
          )
        } catch (reason) {
          if (disposed) return
          if (reason instanceof ApiError && reason.status === 401) {
            emit('sessionExpired')
            return
          }
          if (!isNonRetryableApiError(reason)) {
            pendingConfirmation.value = { scan, note: retryableFailureNote(reason), verifying: false }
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

        if (disposed) return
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

      let result: PickupResult
      try {
        result = await postJson<PickupResult>('/staff/me/pickups', { waybillNo: scan.waybillNo }, {
          operationKey: scan.key,
          signal: AbortSignal.any([AbortSignal.timeout(8000), operationController.signal]),
        })
      } catch (reason) {
        if (disposed) return
        if (reason instanceof ApiError && reason.status === 401) {
          emit('sessionExpired')
          return
        }
        if (!isNonRetryableApiError(reason)) {
          pendingConfirmation.value = { scan, note: retryableFailureNote(reason), verifying: false }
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

      if (disposed) return
      pushHistory({
        key: scan.key,
        mode: 'pickup',
        waybillNo: result.waybillNo,
        message: formatPickupOutcome(result),
        areaName: result.area?.name ?? null,
        pickedUpAt: result.pickedUpAt,
      })
      emitToast(`${result.waybillNo} · ${formatPickupOutcome(result)}`, 'success')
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
    const command = pending.scan.mode === 'load_return' ? 'COURIER_LOAD_RETURN' : 'COURIER_PICKUP'
    const outcome = await verifyOperationReceipt<PickupOperation | LoadReturnOperation>(
      command,
      pending.scan.key,
      '未查到已提交结果，请重试。',
      '网络异常，结果待确认，请重试。',
      operationController.signal,
    )
    if (outcome.kind === 'unauthorized') {
      emit('sessionExpired')
      return
    }
    if (outcome.kind === 'unverified') {
      pending.note = outcome.note
      return
    }
    if (pending.scan.mode === 'load_return') {
      const op = outcome.operation as LoadReturnOperation
      pushHistory({
        key: pending.scan.key,
        mode: 'load_return',
        waybillNo: op.result.waybillNo,
        message: formatLoadReturnOutcome(op.result, true),
        areaName: op.result.area?.name ?? null,
        pickedUpAt: op.result.returnedAt,
      })
      scanQueue.value.shift()
      pendingConfirmation.value = null
      void refreshQuietly('load_return')
    } else {
      const op = outcome.operation as PickupOperation
      pushHistory({
        key: pending.scan.key,
        mode: 'pickup',
        waybillNo: op.result.waybillNo,
        message: formatPickupOutcome(op.result, true),
        areaName: op.result.area?.name ?? null,
        pickedUpAt: op.result.pickedUpAt,
      })
      scanQueue.value.shift()
      pendingConfirmation.value = null
      void refreshQuietly('pickup')
    }
    if (scanning.value) scanInput.value?.focus()
    void processQueue()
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
        <h2>我的派件</h2>
        <p class="subtitle">只处理未送完的包裹，送完可直接离开</p>
      </div>
      <button type="button" data-testid="refresh-btn" :disabled="loading" @click="loadAll(page)">刷新</button>
    </div>

    <div class="kpi-grid">
      <button type="button" class="kpi-card" @click="jumpToSection('section-pending')">
        <span class="kpi-label">待领</span>
        <strong class="kpi-value" data-testid="pending-count">{{ pickupPage.total }}</strong>
      </button>
      <button type="button" class="kpi-card" @click="jumpToSection('section-delivering')">
        <span class="kpi-label">手持（含受阻）</span>
        <strong class="kpi-value" data-testid="picked-up-count">{{ heldCount }}</strong>
      </button>
      <button type="button" class="kpi-card" @click="jumpToSection('section-delivering')">
        <span class="kpi-label">受阻</span>
        <strong class="kpi-value" data-testid="blocked-count">{{ blockedCount }}</strong>
      </button>
      <button type="button" class="kpi-card" @click="jumpToSection('section-processed')">
        <span class="kpi-label">今日签收</span>
        <strong class="kpi-value" data-testid="processed-count">{{ processedItems.length }}</strong>
      </button>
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
            <template v-else-if="scanMode === 'load_return'">交回扫码 · 扫已领件装车回库</template>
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
              :disabled="loading || !heldCount"
              @click="startLoadReturnScanning"
            >
              扫码交回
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
          <label v-if="scanMode === 'load_return'" class="return-reason">
            回库原因（受阻件默认带出最近未解决原因，可按事实纠正）
            <select v-model="returnReason" aria-label="回库原因" data-testid="return-reason-select">
              <option v-for="choice in returnReasonChoices" :key="choice.code" :value="choice.code">{{ choice.label }}</option>
            </select>
          </label>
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

      <div v-if="props.showcase && simulatedScanOptions.length" class="sim-scan" data-testid="demo-sim-scan">
        <span>模拟扫码：</span>
        <select
          v-model="simulatedWaybill"
          aria-label="模拟扫码待处理运单"
          :disabled="loading || sending || !!pendingConfirmation"
          @change="triggerSimulatedScan"
        >
          <option value="">
            {{ scanMode === 'load_return'
              ? `点选待送件回库（${simulatedScanOptions.length} 件）`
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
        <div class="pending-actions">
          <button
            type="button"
            data-testid="verify-receipt-btn"
            :disabled="pendingConfirmation.verifying || sending"
            @click="verifyPendingScan"
          >
            {{ pendingConfirmation.verifying ? '正在确认…' : '确认结果' }}
          </button>
          <button
            type="button"
            data-testid="retry-pickup-btn"
            :disabled="pendingConfirmation.verifying || sending"
            @click="retryPendingScan"
          >
            重试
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

    <div id="section-pending" class="list-section">
      <div class="section-head">
        <h3>待领清单</h3>
        <div v-if="totalPages > 1" class="pager">
          <button type="button" :disabled="page <= 1 || loading" @click="goToPage(page - 1)">上一页</button>
          <span>{{ page }} / {{ totalPages }}</span>
          <button type="button" :disabled="page >= totalPages || loading" @click="goToPage(page + 1)">下一页</button>
        </div>
      </div>
      <p v-if="loading && !pickupPage.items.length" role="status">正在加载候领清单…</p>
      <p v-else-if="!groupedPending.length" class="empty-note" data-testid="pending-empty">
        当前无本人可领直派件。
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
                  <span class="tag">{{ item.area.name }}</span>
                </div>
                <p v-if="item.homeAddress" class="address">{{ item.homeAddress }}</p>
              </li>
          </ul>
        </div>
      </div>
    </div>

    <OfflineSyncPanel
      v-if="props.accountScope"
      :account-scope="props.accountScope"
      :held-items="work?.items ?? []"
      :collapsible="true"
      @synced="onOfflineSynced"
      @session-expired="emit('sessionExpired')"
    />

    <div id="section-delivering" class="list-section">
      <div class="section-head">
        <h3>我的派件</h3>
        <div class="delivery-tools">
          <input
            v-model="deliveryFilter"
            :disabled="batchBusy || !!batchSubmission"
            class="delivery-filter"
            type="search"
            maxlength="64"
            placeholder="按楼栋/小区/运单号筛单…"
            aria-label="按地址或运单号筛选待送件"
          >
          <button
            v-if="visibleEligibleItems.length || batchMode || batchSubmission"
            type="button"
            data-testid="toggle-batch-mode"
            :aria-pressed="batchMode"
            :disabled="batchBusy || !!batchSubmission"
            @click="toggleBatchMode"
          >
            {{ batchMode ? '退出批量' : '批量选择' }}
          </button>
        </div>
      </div>

      <div v-if="batchMode" class="batch-bar" role="region" aria-label="批量作业控制栏" data-testid="batch-bar">
        <p class="batch-note">
          筛选会取消隐藏运单的勾选。仅本人收件可批量签收，代收请逐票登记；受阻件仍可继续派送或扫码交回网点。
        </p>
        <div class="batch-bar-row">
          <label class="batch-all">
            <input
              type="checkbox"
              :checked="allVisibleSelected"
              :disabled="!selectableItems.length || batchBusy || !!batchSubmission"
              @change="toggleSelectAllVisible"
            >
            全选当前可操作（{{ selectableItems.length }} 件）
          </label>
          <span class="meta" data-testid="batch-selection-summary">
            已选 {{ selectedBatchIds.size }} / 上限 {{ BATCH_LIMIT }} 件
          </span>
        </div>
        <div class="batch-bar-row">
          <label class="batch-reason">
            批量失败原因
            <select v-model="batchReasonCode" :disabled="batchBusy || !!batchSubmission" aria-label="批量问题件原因">
              <option v-for="choice in batchFailureReasons" :key="choice.value" :value="choice.value">{{ choice.label }}</option>
            </select>
          </label>
          <div class="batch-bar-actions">
            <button
              v-if="batchSubmission"
              type="button"
              class="primary"
              data-testid="batch-retry-btn"
              :disabled="batchBusy || loading"
              @click="submitBatch(batchSubmission.operation)"
            >
              重试原批次
            </button>
            <template v-else>
              <button
                type="button"
                class="primary"
                data-testid="batch-signoff-btn"
                :disabled="!selectedBatchIds.size || batchBusy || loading"
                @click="submitBatch('signoffs')"
              >
                批量本人签收（{{ selectedBatchIds.size }}）
              </button>
              <button
                type="button"
                class="danger-outline"
                data-testid="batch-failure-btn"
                :disabled="!selectedBatchIds.size || batchBusy || loading"
                @click="submitBatch('failures')"
              >
                批量登记受阻（{{ selectedBatchIds.size }}）
              </button>
            </template>
          </div>
        </div>
        <p v-if="batchLimitWarning" class="warn-note" role="status">{{ batchLimitWarning }}</p>
        <p v-if="batchStatus" role="status" data-testid="batch-status">{{ batchStatus }}</p>
        <p v-if="batchError" class="error" role="alert">{{ batchError }}</p>
        <ul v-if="batchFailedList.length" class="batch-failed-list" aria-label="批量失败明细">
          <li v-for="item in batchFailedList" :key="item.parcelId">
            <code>{{ item.waybillNo }}</code> · {{ item.message }}
          </li>
        </ul>
      </div>
      <p v-if="deliveryFeedback" role="status">{{ deliveryFeedback }}</p>
      <button v-if="pendingDelivery" :disabled="sendingDelivery" @click="submitDelivery(pendingDelivery)">
        重试本次登记
      </button>
      <p v-if="!heldCount" class="empty-note" data-testid="trip-empty">
        当前没有待处理的包裹
      </p>
      <p v-else-if="deliveryFilter.trim() && visibleHeldGroups.every(group => !group.items.length)" class="empty-note">
        没有匹配「{{ deliveryFilter.trim() }}」的待送运单。
      </p>
      <section
        v-for="group in visibleHeldGroups.filter(group => group.items.length)"
        :key="group.key"
        class="trip-group"
      >
        <div class="group-head">
          <h4>{{ group.label }}</h4>
          <span class="badge" :class="group.key === 'BLOCKED' ? 'badge--red' : 'badge--orange'">
            {{ group.key === 'BLOCKED' ? '受阻仍手持' : '待配送' }} · {{ group.items.length }}
          </span>
        </div>
        <p v-if="group.key === 'BLOCKED'" class="meta" data-testid="blocked-hint">
          实物仍在手中，可继续派送、登记受阻或扫码交回网点，不强制返站。
        </p>
        <ul class="parcel-list" :data-testid="group.key === 'BLOCKED' ? 'blocked-items' : 'trip-items'">
        <li v-for="item in group.items" :key="item.parcelId">
          <div class="row-top">
            <label v-if="batchMode" class="batch-check">
              <input
                type="checkbox"
                :checked="selectedBatchIds.has(item.parcelId)"
                :disabled="!isBatchEligible(item) || batchBusy || !!batchSubmission"
                :aria-label="isBatchEligible(item) ? `选择 ${item.waybillNo}` : `${item.waybillNo} 不可批量操作`"
                @change="toggleBatchItem(item)"
              >
            </label>
            <code class="waybill">{{ item.waybillNo }}</code>
            <span v-if="batchMode && !isBatchEligible(item)" class="tag">不可批量</span>
            <span v-if="item.area" class="tag">{{ item.area.name }}</span>
            <span
              v-if="overnightBadge(item)"
              class="badge badge--orange"
              data-testid="overnight-badge"
            >
              {{ overnightBadge(item) }}
            </span>
            <span
              v-if="signAge(item)"
              class="badge"
              :class="signAge(item)?.tone === 'red' ? 'badge--red' : 'badge--orange'"
            >
              {{ signAge(item)?.label }}
            </span>
          </div>
          <p v-if="item.homeAddress" class="address">{{ item.homeAddress }}</p>
          <p class="meta">
            接手时间 <time :datetime="item.pickedUpAt">{{ stationTime.format(item.pickedUpAt) }}</time>
            · 已尝试 {{ item.attemptCount }} 次
            <a v-if="item.recipientPhone" class="tel-link" :href="'tel:' + item.recipientPhone" data-testid="recipient-tel">拨打收件人</a>
          </p>
          <p v-if="batchFailedByParcel[item.parcelId]" class="error" role="alert">
            批量失败：{{ batchFailedByParcel[item.parcelId] }}
          </p>
          <div v-if="!batchMode && item.deliveryMethod === 'HOME'" class="mode-actions">
            <span v-if="requiresReview(item)" class="warning">需网点核实，暂不可签收</span>
            <button type="button" class="primary signoff-btn" :disabled="requiresReview(item) || sendingDelivery || !!pendingDelivery || !!uploadingProofs[item.parcelId]" @click="startDelivery(item, null)">{{ signTypes[item.parcelId] ? '确认代收' : '确认送达' }}</button>
            <button type="button" :disabled="sendingDelivery || !!pendingDelivery"
              @click="failureDraft = { parcelId: item.parcelId, reason: '' }">登记受阻</button>
            <button type="button" data-testid="return-to-network-btn"
              :disabled="sendingDelivery || !!pendingDelivery || sending"
              @click="returnToNetwork(item)">交回网点</button>
            <details class="sign-options">
              <summary>代收或加凭证</summary>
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
            </details>
          </div>
          <form v-if="failureDraft?.parcelId === item.parcelId" class="mode-actions"
            @submit.prevent="failureDraft.reason && startDelivery(item, failureDraft.reason)">
            <label>
              受阻原因
              <select v-model="failureDraft.reason" :disabled="sendingDelivery || !!pendingDelivery" required>
                <option value="">请选择</option>
                <option v-for="reason in failureReasons" :key="reason.code" :value="reason.code">{{ reason.label }}</option>
              </select>
            </label>
            <button type="submit" :disabled="!failureDraft.reason || sendingDelivery || !!pendingDelivery">确认登记受阻</button>
            <button type="button" :disabled="sendingDelivery || !!pendingDelivery" @click="failureDraft = null">取消</button>
          </form>
        </li>
        </ul>
      </section>

      <details id="section-processed" v-if="processedItems.length" class="processed-details" data-testid="processed-section">
        <summary>今日已处理（{{ processedItems.length }} 件）</summary>
        <ul class="parcel-list">
          <li v-for="item in processedItems" :key="item.parcelId">
            <div class="row-top">
              <code class="waybill">{{ item.waybillNo }}</code>
              <span v-if="item.area" class="tag">{{ item.area.name }}</span>
              <span
                v-if="item.outcome"
                class="badge"
                :class="item.outcome === 'DELIVERED_TO_RECIPIENT' ? 'badge--green' : 'badge--blue'"
              >
                {{ item.outcome === 'DELIVERED_TO_RECIPIENT' ? '已签收' : item.outcome === 'COURIER_LOAD_RETURNED' ? '已回库' : '网点已收回' }}
                <template v-if="item.outcome === 'DELIVERED_TO_RECIPIENT' && item.signType">
                  · {{ { SELF: '本人签收', FAMILY: '家人代收', GUARD: '门卫或物业代收' }[item.signType] }}
                </template>
              </span>
            </div>
            <p v-if="item.homeAddress" class="address">{{ item.homeAddress }}</p>
            <p class="meta">
              接手时间 <time :datetime="item.pickedUpAt">{{ stationTime.format(item.pickedUpAt) }}</time>
              · 已尝试 {{ item.attemptCount }} 次
            </p>
          </li>
        </ul>
      </details>
    </div>

    <!-- 拦截件红屏强警：锁定连扫，确认转入异常处理后才继续 -->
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
  text-align: left;
  cursor: pointer;
}
.kpi-card:hover {
  border-color: var(--c-brand);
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
.processed-details {
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  padding: 10px 12px;
  background: var(--c-surface-2);
  display: grid;
  gap: 10px;
}
.processed-details summary {
  cursor: pointer;
  font-weight: 600;
  font-size: 14px;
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
.delivery-tools {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.delivery-filter {
  width: min(100%, 230px);
  min-height: 36px;
  font-size: 13px;
}
.batch-bar {
  display: grid;
  gap: 8px;
  padding: 10px 12px;
  border: 1px solid var(--c-blue-line);
  border-left: 3px solid var(--c-brand);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
}
.batch-note { margin: 0; font-size: 12px; color: var(--c-muted); line-height: 1.5; }
.batch-bar-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.batch-all { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; font-weight: 600; }
.batch-all input, .batch-check input { width: auto; min-height: auto; }
.batch-check { display: inline-flex; align-items: center; }
.batch-reason { display: flex; align-items: center; gap: 6px; font-size: 12px; }
.batch-reason select { min-height: 36px; font-size: 12px; }
.batch-bar-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.batch-bar-actions button { min-height: 38px; font-size: 13px; }
.danger-outline {
  color: var(--c-red-strong);
  border-color: var(--c-red-line);
  background: var(--c-red-soft);
  font-weight: 600;
}
.warn-note {
  margin: 0;
  padding: 6px 8px;
  border-radius: var(--radius-sm);
  background: var(--c-orange-soft);
  border: 1px solid var(--c-orange-line);
  color: var(--c-orange);
  font-size: 12px;
}
.batch-failed-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  color: var(--c-red-strong);
  display: grid;
  gap: 4px;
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

/* Scan remains the dominant activity; counts occupy a shallow strip above it. */
.courier-workbench { gap: 12px; padding: 0; border: 0; box-shadow: none; background: transparent; }
.workbench-header { align-items: center; gap: 8px; padding: 4px 2px; }
.workbench-header h2 { font-size: 20px; }
.workbench-header .subtitle { font-size: 12px; }
.workbench-header button { min-height: 36px; }
.kpi-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 5px; }
.kpi-card { min-width: 0; padding: 9px 6px; border: 1px solid var(--c-border); border-radius: 8px; background: var(--c-surface); text-align: center; gap: 3px; }
.kpi-label { font-size: 11px; letter-spacing: 0; white-space: normal; }
.kpi-value { font-size: 24px; letter-spacing: -.025em; }
.kpi-card:nth-child(3) .kpi-value { color: var(--c-orange); }
.kpi-card:nth-child(4) .kpi-value { color: var(--c-green-strong); }
.scan-viewport { background: #142338; border: 0; border-radius: 11px; padding: 12px; }
.scan-viewport.idle { background: #142338; }
.scan-mode-bar { align-items: flex-start; }
.mode-actions { width: 100%; gap: 6px; }
.mode-actions button { font-size: 13px; padding: 6px 8px; }
.mode-actions button[data-testid=start-scan-btn], .mode-actions button[data-testid=start-load-return-btn] { flex: 1 1 88px; }
.scan-display { min-height: 74px; border-color: rgb(255 255 255 / 22%); }
.list-section { border: 1px solid var(--c-border); background: var(--c-surface); border-radius: 9px; padding: 12px; }

</style>