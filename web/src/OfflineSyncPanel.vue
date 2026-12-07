<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ApiError, postJson } from './api'
import { beijingScanTime, failureReasons, type ScanRejection } from './batchScanApi'

const props = defineProps<{ accountScope: string }>()
const emit = defineEmits<{ synced: []; sessionExpired: [] }>()
type Action = 'PICKUP' | 'SIGNOFF' | 'FAILURE'
interface ScanEvent {
  clientEventId: string
  waybillNo: string
  action: Action
  occurredAt: string
  payload: { reasonCode?: string }
}
interface QueueItem { event: ScanEvent; status: 'pending' | 'accepted' | 'rejected'; message?: string }

const storageKey = 'courier-scan-queue:' + props.accountScope
const labels = { PICKUP: '领件', SIGNOFF: '签收', FAILURE: '问题件' }
const online = ref(navigator.onLine)
const waybill = ref('')
const action = ref<Action>('PICKUP')
const reason = ref<string>(failureReasons[0].value)
const queue = ref<QueueItem[]>([])
const busy = ref(false)
const enqueuing = ref(false)
const error = ref('')
const pending = computed(() => queue.value.filter(item => item.status === 'pending'))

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

async function enqueue() {
  const input = waybill.value
  const no = input.trim()
  if (!no || busy.value || enqueuing.value) return
  enqueuing.value = true
  error.value = ''
  try {
    const event: ScanEvent = {
      clientEventId: crypto.randomUUID(), waybillNo: no, action: action.value,
      occurredAt: beijingScanTime(), payload: action.value === 'FAILURE' ? { reasonCode: reason.value } : {},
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

async function sync() {
  if (!online.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    queue.value = readQueue()
    const events = pending.value.map(item => item.event)
    if (!events.length) return
    const submitted = new Set(events.map(event => event.clientEventId))
    const { accepted, rejected } = await postJson<{ accepted: string[]; rejected: ScanRejection[] }>(
      '/staff/scan-events/batch-sync', { events },
    )
    const messages = new Map(rejected.map(item => [item.clientEventId, item.message]))
    await updateQueue(latest => latest.map((item): QueueItem => {
      const id = item.event.clientEventId
      if (item.status !== 'pending' || !submitted.has(id)) return item
      if (accepted.includes(id)) return { ...item, status: 'accepted' }
      if (messages.has(id)) return { ...item, status: 'rejected', message: messages.get(id) }
      return item
    }))
    if (accepted.some(id => submitted.has(id))) emit('synced')
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
    error.value = reason instanceof Error ? reason.message : '同步失败，请用原队列重试。'
  } finally {
    busy.value = false
  }
}

function netChanged() {
  online.value = navigator.onLine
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
  <section class="panel offline" aria-label="离线扫码队列">
    <div class="off-head"><strong>离线扫码队列</strong></div>
    <div class="off-net" role="status">
      <span class="net-dot" :class="online ? 'on' : 'off'" aria-hidden="true" />
      <span>{{ online ? '网络正常' : '离线' }}</span>
      <span v-if="pending.length" class="badge badge--orange">待同步 {{ pending.length }} 件</span>
    </div>
    <form class="off-form" @submit.prevent="enqueue">
      <input v-model="waybill" maxlength="64" placeholder="扫入 / 输入运单号…" aria-label="离线队列运单号">
      <select v-model="action" aria-label="离线作业类型">
        <option v-for="(label, value) in labels" :key="value" :value="value">{{ label }}</option>
      </select>
      <select v-if="action === 'FAILURE'" v-model="reason" aria-label="离线问题件原因">
        <option v-for="choice in failureReasons" :key="choice.value" :value="choice.value">{{ choice.label }}</option>
      </select>
      <button type="submit" class="primary" :disabled="busy || enqueuing || queue.length >= 100">入队</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="queue.length >= 100">队列已满。同步后清除已处理记录即可继续入队。</p>
    <ul v-if="queue.length" class="off-list" aria-live="polite">
      <li v-for="item in queue" :key="item.event.clientEventId">
        <code>{{ item.event.waybillNo }}</code>
        <span>{{ labels[item.event.action] }} · {{ item.event.occurredAt.slice(11, 19) }}</span>
        <span v-if="item.status === 'pending'" class="badge badge--orange">待同步</span>
        <span v-else-if="item.status === 'accepted'" class="badge badge--green">已同步</span>
        <span v-else class="badge badge--red">{{ item.message }}</span>
      </li>
    </ul>
    <div class="off-actions">
      <button type="button" class="primary" :disabled="busy || !online || !pending.length" @click="sync">同步队列</button>
      <button type="button" :disabled="busy || queue.length === pending.length" @click="clearDone">清除已处理</button>
    </div>
  </section>
</template>
<style scoped>
.offline { display: grid; gap: 10px; border-top: 3px solid var(--c-orange); }
.off-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.off-net { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 13px; }
.net-dot { width: 9px; height: 9px; border-radius: 50%; }
.net-dot.on { background: var(--c-green-strong); }
.net-dot.off { background: var(--c-red-strong); }
.off-form { display: flex; gap: 6px; flex-wrap: wrap; }
.off-form input { flex: 1 1 140px; min-height: 40px; font-family: var(--font-mono); }
.off-form select { flex: 0 1 auto; min-height: 40px; }
.off-form .primary { flex: 0 0 auto; }
.off-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.off-list li { display: flex; align-items: center; gap: 8px; padding: 6px 10px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); font-size: 12px; }
.off-list code { font-weight: 600; }
.off-list span:nth-child(2) { flex: 1; color: var(--c-muted); }
.off-actions { display: flex; gap: 8px; flex-wrap: wrap; }
</style>
