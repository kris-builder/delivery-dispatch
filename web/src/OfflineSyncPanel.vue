<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import { beijingScanTime, failureReasons, type ScanRejection } from './batchScanApi'

const props = withDefaults(defineProps<{ accountScope: string; collapsible?: boolean }>(), { collapsible: false })
const emit = defineEmits<{ synced: []; sessionExpired: [] }>()

type Action = 'PICKUP' | 'SIGNOFF' | 'FAILURE'
type SignType = 'SELF' | 'FAMILY' | 'GUARD'

interface ScanEvent {
  clientEventId: string
  waybillNo: string
  action: Action
  occurredAt: string
  payload: { reasonCode?: string; signType?: SignType }
}
interface QueueItem {
  event: ScanEvent
  status: 'pending' | 'accepted' | 'rejected'
  message?: string
  submittedUnknown?: boolean
  verifiedUncommitted?: boolean
}
interface ReceiptLookup {
  clientEventId: string
  committed: boolean
  waybillNo: string | null
  eventType: string | null
  signType: SignType | null
  reasonCode: string | null
}

const VALID_SIGN_TYPES = new Set<SignType>(['SELF', 'FAMILY', 'GUARD'])
const signTypeLabels: Record<SignType, string> = {
  SELF: '本人签收',
  FAMILY: '家人代收',
  GUARD: '门卫或物业代收',
}
const signTypeOptions: { value: SignType; label: string }[] = [
  { value: 'SELF', label: '本人签收' },
  { value: 'FAMILY', label: '家人代收' },
  { value: 'GUARD', label: '门卫或物业代收' },
]

const storageKey = 'courier-scan-queue:' + props.accountScope
const labels: Record<Action, string> = { PICKUP: '领件', SIGNOFF: '签收', FAILURE: '问题件' }
const online = ref(navigator.onLine)
const waybill = ref('')
const action = ref<Action>('PICKUP')
const signType = ref<SignType>('SELF')
const reason = ref<string>(failureReasons[0].value)
const queue = ref<QueueItem[]>([])
const legacyChoices = ref<Record<string, SignType | ''>>({})
const busy = ref(false)
const enqueuing = ref(false)
const error = ref('')
const expanded = ref(!props.collapsible)

function isMissingSignType(item: QueueItem): boolean {
  if (item.status !== 'pending' || item.event.action !== 'SIGNOFF') return false
  const value = item.event.payload?.signType
  return !value || !VALID_SIGN_TYPES.has(value)
}

const pending = computed(() => queue.value.filter(item => item.status === 'pending'))
const rejected = computed(() => queue.value.filter(item => item.status === 'rejected'))
const legacyPending = computed(() => pending.value.filter(isMissingSignType))
const syncablePending = computed(() => pending.value.filter(item => !isMissingSignType(item)))
const unknownPending = computed(() => pending.value.filter(item => item.submittedUnknown))
const needsAttention = computed(() => !online.value || pending.value.length > 0 || rejected.value.length > 0)

function readQueue(): QueueItem[] {
  const stored = JSON.parse(localStorage.getItem(storageKey) ?? '[]')
  if (!Array.isArray(stored)) throw new Error('本机扫码队列格式无效。')
  return stored
}

async function updateQueue(change: (latest: QueueItem[]) => QueueItem[]) {
  // Keep the same storage key and format so pending events survive deployment.
  // The lock only surrounds local storage operations, leaving other tabs free during HTTP sync.
  await navigator.locks.request(storageKey, () => {
    const next = change(readQueue())
    localStorage.setItem(storageKey, JSON.stringify(next))
    queue.value = next
  })
}

function formatItemDetail(item: QueueItem): string {
  const time = item.event.occurredAt.slice(11, 19)
  if (item.event.action === 'SIGNOFF') {
    const st = item.event.payload?.signType
    const stLabel = st && VALID_SIGN_TYPES.has(st) ? signTypeLabels[st] : '缺签收类型'
    return `${labels.SIGNOFF}（${stLabel}）· ${time}`
  }
  if (item.event.action === 'FAILURE') {
    const reasonLabel = failureReasons.find(r => r.value === item.event.payload?.reasonCode)?.label
    return reasonLabel ? `${labels.FAILURE}（${reasonLabel}）· ${time}` : `${labels.FAILURE} · ${time}`
  }
  return `${labels[item.event.action]} · ${time}`
}

async function enqueue() {
  const input = waybill.value
  const no = input.trim()
  if (!no || busy.value || enqueuing.value) return
  if (action.value === 'SIGNOFF' && !VALID_SIGN_TYPES.has(signType.value)) {
    error.value = '请明确选择签收类型（本人、家人或门卫）。'
    return
  }
  enqueuing.value = true
  error.value = ''
  try {
    const payload: ScanEvent['payload'] = action.value === 'FAILURE'
      ? { reasonCode: reason.value }
      : action.value === 'SIGNOFF'
        ? { signType: signType.value }
        : {}
    const event: ScanEvent = {
      clientEventId: crypto.randomUUID(),
      waybillNo: no,
      action: action.value,
      occurredAt: beijingScanTime(),
      payload,
    }
    let added = false
    await updateQueue(latest => {
      if (latest.length >= 100) return latest
      added = true
      return [...latest, { event, status: 'pending' }]
    })
    if (added && waybill.value === input) waybill.value = ''
  } catch {
    error.value = '本机无法保存扫码队列，请保留运单后重试。'
  } finally {
    enqueuing.value = false
  }
}

async function checkServerReceipt(clientEventId: string): Promise<ReceiptLookup | null> {
  try {
    return await requestJson<ReceiptLookup>(`/staff/scan-events/receipts/${encodeURIComponent(clientEventId)}`)
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 404) return null
    throw reason
  }
}

async function verifyItemOnServer(item: QueueItem) {
  if (!online.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const receipt = await checkServerReceipt(item.event.clientEventId)
    if (receipt?.committed) {
      await updateQueue(latest => latest.map((entry): QueueItem => {
        if (entry.event.clientEventId !== item.event.clientEventId || entry.status !== 'pending') return entry
        const nextPayload = receipt.signType && VALID_SIGN_TYPES.has(receipt.signType)
          ? { ...entry.event.payload, signType: receipt.signType }
          : entry.event.payload
        return {
          ...entry,
          event: { ...entry.event, payload: nextPayload },
          status: 'accepted',
          submittedUnknown: false,
          verifiedUncommitted: false,
        }
      }))
      emit('synced')
    } else {
      await updateQueue(latest => latest.map((entry): QueueItem => {
        if (entry.event.clientEventId !== item.event.clientEventId || entry.status !== 'pending') return entry
        return { ...entry, submittedUnknown: false, verifiedUncommitted: true }
      }))
    }
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
    error.value = reason instanceof Error ? reason.message : '查证服务端结果失败，请稍后重试。'
  } finally {
    busy.value = false
  }
}

async function confirmLegacySignType(item: QueueItem) {
  const chosen = legacyChoices.value[item.event.clientEventId]
  if (!chosen || !VALID_SIGN_TYPES.has(chosen) || busy.value) return
  if (item.submittedUnknown) {
    error.value = '该记录可能已提交服务端，请先查证服务端结果，禁止篡改已提交载荷。'
    return
  }
  busy.value = true
  error.value = ''
  try {
    // Always verify against server before filling missing signType when online, so a previously committed receipt is never mutated.
    if (online.value && !item.verifiedUncommitted) {
      const receipt = await checkServerReceipt(item.event.clientEventId)
      if (receipt?.committed) {
        await updateQueue(latest => latest.map((entry): QueueItem => {
          if (entry.event.clientEventId !== item.event.clientEventId || entry.status !== 'pending') return entry
          const nextPayload = receipt.signType && VALID_SIGN_TYPES.has(receipt.signType)
            ? { ...entry.event.payload, signType: receipt.signType }
            : entry.event.payload
          return {
            ...entry,
            event: { ...entry.event, payload: nextPayload },
            status: 'accepted',
            submittedUnknown: false,
            verifiedUncommitted: false,
          }
        }))
        delete legacyChoices.value[item.event.clientEventId]
        emit('synced')
        return
      }
    }
    await updateQueue(latest => latest.map((entry): QueueItem => {
      if (entry.event.clientEventId !== item.event.clientEventId || entry.status !== 'pending') return entry
      if (entry.submittedUnknown) return entry
      return {
        ...entry,
        event: {
          ...entry.event,
          payload: { ...entry.event.payload, signType: chosen },
        },
        verifiedUncommitted: true,
      }
    }))
    delete legacyChoices.value[item.event.clientEventId]
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
    error.value = reason instanceof Error ? reason.message : '核实签收类型失败，请重试。'
  } finally {
    busy.value = false
  }
}

async function sync() {
  if (!online.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    queue.value = readQueue()
    const candidates = queue.value.filter(item => item.status === 'pending' && !isMissingSignType(item))
    if (!candidates.length) {
      if (legacyPending.value.length) {
        error.value = `尚有 ${legacyPending.value.length} 条旧离线签收记录缺少签收类型，请先核实后再同步。`
      }
      return
    }

    // Step 1: For records whose prior submission outcome is unknown, check server receipts first.
    const verifiedCommitted = new Map<string, ReceiptLookup>()
    const toSubmit: ScanEvent[] = []
    for (const item of candidates) {
      if (item.submittedUnknown) {
        const receipt = await checkServerReceipt(item.event.clientEventId)
        if (receipt?.committed) {
          verifiedCommitted.set(item.event.clientEventId, receipt)
          continue
        }
      }
      toSubmit.push(item.event)
    }

    if (verifiedCommitted.size > 0) {
      await updateQueue(latest => latest.map((entry): QueueItem => {
        const receipt = verifiedCommitted.get(entry.event.clientEventId)
        if (!receipt || entry.status !== 'pending') return entry
        const nextPayload = receipt.signType && VALID_SIGN_TYPES.has(receipt.signType)
          ? { ...entry.event.payload, signType: receipt.signType }
          : entry.event.payload
        return {
          ...entry,
          event: { ...entry.event, payload: nextPayload },
          status: 'accepted',
          submittedUnknown: false,
          verifiedUncommitted: false,
        }
      }))
      emit('synced')
    }

    if (!toSubmit.length) return

    const submitted = new Set(toSubmit.map(event => event.clientEventId))
    // Mark as submission-outcome-unknown before sending, preserving exact event & clientEventId.
    await updateQueue(latest => latest.map((entry): QueueItem => {
      if (entry.status !== 'pending' || !submitted.has(entry.event.clientEventId)) return entry
      return { ...entry, submittedUnknown: true }
    }))

    const { accepted, rejected } = await postJson<{ accepted: string[]; rejected: ScanRejection[] }>(
      '/staff/scan-events/batch-sync',
      { events: toSubmit },
    )
    const messages = new Map(rejected.map(item => [item.clientEventId, item.message]))
    await updateQueue(latest => latest.map((item): QueueItem => {
      const id = item.event.clientEventId
      if (item.status !== 'pending' || !submitted.has(id)) return item
      if (accepted.includes(id)) return { ...item, status: 'accepted', submittedUnknown: false, verifiedUncommitted: false }
      if (messages.has(id)) return { ...item, status: 'rejected', message: messages.get(id), submittedUnknown: false, verifiedUncommitted: false }
      return { ...item, submittedUnknown: false }
    }))
    if (accepted.some(id => submitted.has(id))) emit('synced')
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
    error.value = reason instanceof Error ? reason.message : '同步失败，请先查证服务端结果或用原队列重试。'
  } finally {
    busy.value = false
  }
}

function netChanged() {
  online.value = navigator.onLine
  if (!online.value && props.collapsible) expanded.value = true
  if (online.value) void sync()
}

async function clearDone() {
  try {
    await updateQueue(latest => latest.filter(item => item.status === 'pending'))
  } catch {
    error.value = '本机无法更新扫码队列。'
  }
}

function reloadQueue() {
  try {
    queue.value = readQueue()
  } catch {
    error.value = '本机扫码队列读取失败。'
  }
}

function storageChanged(event: StorageEvent) {
  if (event.storageArea === localStorage && (event.key === storageKey || event.key === null)) {
    reloadQueue()
  }
}

onMounted(() => {
  window.addEventListener('storage', storageChanged)
  reloadQueue()
  if (props.collapsible && (!online.value || pending.value.length > 0 || rejected.value.length > 0)) {
    expanded.value = true
  }
  window.addEventListener('online', netChanged)
  window.addEventListener('offline', netChanged)
})
onUnmounted(() => {
  window.removeEventListener('storage', storageChanged)
  window.removeEventListener('online', netChanged)
  window.removeEventListener('offline', netChanged)
})
</script>

<template>
  <section class="panel offline" :class="{ 'offline--attention': needsAttention }" aria-label="离线扫码队列">
    <div class="off-head">
      <div class="off-net" role="status">
        <span class="net-dot" :class="online ? 'on' : 'off'" aria-hidden="true" />
        <strong>{{ online ? '在线 · 离线队列' : '已断网 · 离线队列' }}</strong>
        <span v-if="pending.length" class="badge badge--orange">待同步 {{ pending.length }} 件</span>
        <span v-if="rejected.length" class="badge badge--red">失败 {{ rejected.length }} 件</span>
        <span v-if="legacyPending.length" class="badge badge--red">待核实类型 {{ legacyPending.length }} 件</span>
        <span v-if="unknownPending.length" class="badge badge--blue">待查证结果 {{ unknownPending.length }} 件</span>
      </div>
      <div v-if="props.collapsible" class="off-head-actions">
        <button
          v-if="!expanded && online && syncablePending.length"
          type="button"
          class="primary"
          :disabled="busy"
          @click="sync"
        >
          立即同步
        </button>
        <button
          type="button"
          :aria-expanded="expanded"
          data-testid="toggle-offline-queue"
          @click="expanded = !expanded"
        >
          {{ expanded ? '收起离线队列' : '展开离线队列' }}
        </button>
      </div>
    </div>
    <div v-show="expanded || !props.collapsible" class="off-body">
    <form class="off-form" @submit.prevent="enqueue">
      <input v-model="waybill" maxlength="64" placeholder="扫入 / 输入运单号…" aria-label="离线队列运单号">
      <select v-model="action" aria-label="离线作业类型">
        <option v-for="(label, value) in labels" :key="value" :value="value">{{ label }}</option>
      </select>
      <select v-if="action === 'SIGNOFF'" v-model="signType" aria-label="离线签收类型">
        <option v-for="choice in signTypeOptions" :key="choice.value" :value="choice.value">{{ choice.label }}</option>
      </select>
      <select v-if="action === 'FAILURE'" v-model="reason" aria-label="离线问题件原因">
        <option v-for="choice in failureReasons" :key="choice.value" :value="choice.value">{{ choice.label }}</option>
      </select>
      <button type="submit" class="primary" :disabled="busy || enqueuing || queue.length >= 100">入队</button>
    </form>
    <p v-if="legacyPending.length" class="legacy-warn" role="status">
      检测到 {{ legacyPending.length }} 条旧离线签收记录缺少签收类型，已暂停自动提交，不会静默按本人签收处理；请先查证服务端或核实签收方式。
    </p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="queue.length >= 100">队列已满。同步后清除已处理记录即可继续入队。</p>
    <ul v-if="queue.length" class="off-list" aria-live="polite">
      <li v-for="item in queue" :key="item.event.clientEventId">
        <div class="off-row-main">
          <code>{{ item.event.waybillNo }}</code>
          <span class="off-detail">{{ formatItemDetail(item) }}</span>
          <span v-if="isMissingSignType(item)" class="badge badge--red">旧记录待核实类型</span>
          <span v-else-if="item.status === 'pending' && item.submittedUnknown" class="badge badge--blue">已发待查证</span>
          <span v-else-if="item.status === 'pending'" class="badge badge--orange">待同步</span>
          <span v-else-if="item.status === 'accepted'" class="badge badge--green">已同步</span>
          <span v-else class="badge badge--red">{{ item.message }}</span>
        </div>
        <div v-if="item.status === 'pending' && (isMissingSignType(item) || item.submittedUnknown)" class="off-row-verify">
          <button
            v-if="online && (item.submittedUnknown || (isMissingSignType(item) && !item.verifiedUncommitted))"
            type="button"
            :disabled="busy"
            @click="verifyItemOnServer(item)"
          >
            查证服务端结果
          </button>
          <template v-if="isMissingSignType(item) && !item.submittedUnknown">
            <select v-model="legacyChoices[item.event.clientEventId]" aria-label="核实旧记录签收类型" :disabled="busy">
              <option value="">选择核实后的签收类型…</option>
              <option v-for="choice in signTypeOptions" :key="choice.value" :value="choice.value">{{ choice.label }}</option>
            </select>
            <button
              type="button"
              :disabled="busy || !legacyChoices[item.event.clientEventId]"
              @click="confirmLegacySignType(item)"
            >
              确认类型
            </button>
          </template>
        </div>
      </li>
    </ul>
    <div class="off-actions">
      <button type="button" class="primary" :disabled="busy || !online || !syncablePending.length" @click="sync">同步队列</button>
      <button type="button" :disabled="busy || queue.length === pending.length" @click="clearDone">清除已处理</button>
    </div>
    </div>
  </section>
</template>
<style scoped>
.offline { display: grid; gap: 10px; border-top: 3px solid var(--c-border); }
.offline--attention { border-top-color: var(--c-orange); }
.off-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.off-head-actions { display: flex; align-items: center; gap: 6px; }
.off-head-actions button { min-height: 32px; font-size: 12px; padding: 4px 10px; }
.off-body { display: grid; gap: 10px; }
.off-net { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 13px; }
.net-dot { width: 9px; height: 9px; border-radius: 50%; }
.net-dot.on { background: var(--c-green-strong); }
.net-dot.off { background: var(--c-red-strong); }
.off-form { display: flex; gap: 6px; flex-wrap: wrap; }
.off-form input { flex: 1 1 140px; min-height: 40px; font-family: var(--font-mono); }
.off-form select { flex: 0 1 auto; min-height: 40px; }
.off-form .primary { flex: 0 0 auto; }
.legacy-warn {
  margin: 0;
  padding: 8px 10px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--c-orange-line);
  background: var(--c-orange-soft);
  color: var(--c-orange);
  font-size: 12px;
}
.off-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.off-list li {
  display: grid;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
  font-size: 12px;
}
.off-row-main { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.off-row-main code { font-weight: 600; }
.off-detail { flex: 1; color: var(--c-muted); }
.off-row-verify { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.off-row-verify select { min-height: 32px; font-size: 12px; }
.off-row-verify button { min-height: 32px; font-size: 12px; padding: 4px 10px; }
.off-actions { display: flex; gap: 8px; flex-wrap: wrap; }
</style>
