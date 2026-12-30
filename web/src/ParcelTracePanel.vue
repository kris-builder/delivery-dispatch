<script setup lang="ts">
import { ref, watch } from 'vue'
import { ApiError, requestJson } from './api'
import { eventTitle } from './parcelBoard'
import { BEIJING_ZONE } from './stationTime'

type Party = {
  kind: string | null
  unitId: string | null
  workerId: string | null
  workerKind: string | null
  pointId: string | null
}

type ParcelTrace = {
  currentHolder: Party
  authorization: {
    kind: string
    status: string
    workerId: string | null
    workerKind: string | null
    targetUnitId: string | null
    pointId: string | null
  } | null
  handovers: { eventId: string; eventType: string; occurredAt: string; from: Party; to: Party }[]
  failedAttempts: { id: string; attemptNo: number; attemptedAt: string; reasonCode: string | null }[]
  exceptions: {
    id: string
    kind: string
    status: string
    discoveredAt: string
    responsibleUnitId: string | null
    responsibleWorkerId: string | null
    responsibleWorkerKind: string | null
    handlingUnitId: string | null
    actions: { id: string; actionType: string; actedAt: string }[]
  }[]
}

const props = defineProps<{ parcelId: string }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const trace = ref<ParcelTrace | null>(null)
const loading = ref(false)
const error = ref('')
const retry = ref(0)
const time = new Intl.DateTimeFormat('zh-CN', {
  timeZone: BEIJING_ZONE, dateStyle: 'medium', timeStyle: 'medium', hourCycle: 'h23',
})

const labels: Record<string, string> = {
  HOME_PICKUP: '上门领件',
  STATION_TRANSFER: '驿站分拨',
  ACTIVE: '待领件',
  USED: '已领件',
  RECIPIENT_UNREACHABLE: '联系不上收件人',
  ACCESS_BLOCKED: '通行受阻',
  RECIPIENT_REFUSED: '收件人拒收',
  WRONG_PHONE: '电话错误',
  WRONG_ADDRESS: '地址错误',
  RECIPIENT_REQUESTED_STATION: '收件人要求驿站自取',
  INTERCEPT_REFUND: '退款拦截',
  REROUTE_REQUEST: '改址请求',
  HOME_DELIVERY_REQUESTED: '历史改上门请求',
  RETENTION_ALERT: '滞留预警',
  RETENTION_6H_UNASSIGNED: '到站滞留',
  RETENTION_24H_UNDELIVERED: '领件后滞留',
  OPEN: '待处理',
  RESOLVED: '已解决',
  CLOSED: '已关闭',
  WEBHOOK_RECEIVED: '收到外部请求',
  STATION_ARRIVAL_REJECTED: '驿站拒收',
  MISSING: '缺件',
  WRONG: '错件',
  DAMAGED: '外包装破损',
  TRANSFER_RETURN_RECEIVED: '网点收回转运件',
  RECIPIENT_APPROVED_CONTINUE: '收件人同意继续履约',
  NETWORK_COURIER: '配送员',
}

function label(code: string) {
  return Object.hasOwn(labels, code) ? labels[code] : code
}

function traceEventTitle(type: string) {
  return type === 'COURIER_PICKED_UP' ? '配送员领件' : eventTitle(type)
}

function displayTime(timestamp: string) {
  return time.format(new Date(timestamp))
}

function worker(id: string | null, kind: string | null) {
  return identified(kind ? label(kind) : '员工', id)
}

function identified(name: string, id: string | null) {
  return id ? `${name} #${id}` : name
}

function party(value: Party) {
  switch (value.kind) {
    case 'NETWORK': return identified('网点', value.unitId)
    case 'WORKER': return worker(value.workerId, value.workerKind)
    case 'PICKUP_STATION': return identified('驿站取件点', value.pointId)
    case 'RECIPIENT': return '收件人'
    default: return value.kind || '暂无保管记录'
  }
}

watch([() => props.parcelId, retry], async ([parcelId], _, onCleanup) => {
  const request = new AbortController()
  onCleanup(() => request.abort())
  trace.value = null
  error.value = ''
  loading.value = true
  try {
    const result = await requestJson<ParcelTrace>(`/staff/parcels/${encodeURIComponent(parcelId)}/trace`, {
      cache: 'no-store',
      signal: request.signal,
    })
    if (!request.signal.aborted) trace.value = result
  } catch (reason) {
    if (request.signal.aborted) return
    if (reason instanceof ApiError && reason.status === 401) {
      emit('sessionExpired')
    } else {
      error.value = reason instanceof ApiError && reason.status === 404
        ? '本网点查不到该运单。'
        : '读取保管与异常追溯失败，请重试。'
    }
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}, { immediate: true })
</script>

<template>
  <section class="parcel-trace" aria-label="保管与异常追溯" :aria-busy="loading">
    <h3>保管与异常追溯</h3>
    <p v-if="loading" role="status">正在读取追溯记录…</p>
    <div v-else-if="error" class="trace-error">
      <p role="alert">{{ error }}</p>
      <button type="button" @click="retry++">重试</button>
    </div>
    <template v-else-if="trace">
      <dl>
        <dt>当前保管方</dt>
        <dd>{{ party(trace.currentHolder) }}</dd>
        <template v-if="trace.authorization">
          <dt>授权记录</dt>
          <dd>
            {{ label(trace.authorization.kind) }}
            <span v-if="trace.authorization.workerId"> · {{ worker(trace.authorization.workerId, trace.authorization.workerKind) }}</span>
            <span v-if="trace.authorization.targetUnitId"> · {{ identified('驿站', trace.authorization.targetUnitId) }}</span>
            <span v-if="trace.authorization.pointId"> · {{ identified('取件点', trace.authorization.pointId) }}</span>
            <span v-if="trace.authorization.workerId"> · {{ label(trace.authorization.status) }}</span>
          </dd>
        </template>
      </dl>

      <h4>交接记录</h4>
      <p v-if="!trace.handovers.length">暂无交接记录</p>
      <ol v-else>
        <li v-for="item in trace.handovers" :key="item.eventId">
          <strong>{{ traceEventTitle(item.eventType) }}</strong>
          <div>{{ party(item.from) }} → {{ party(item.to) }}</div>
          <time :datetime="item.occurredAt">{{ displayTime(item.occurredAt) }}</time>
        </li>
      </ol>

      <h4>投递失败记录</h4>
      <p v-if="!trace.failedAttempts.length">暂无投递失败记录</p>
      <ol v-else>
        <li v-for="attempt in trace.failedAttempts" :key="attempt.id">
          <strong>第 {{ attempt.attemptNo }} 次 · {{ attempt.reasonCode ? label(attempt.reasonCode) : '暂无可核实原因' }}</strong>
          <time :datetime="attempt.attemptedAt">{{ displayTime(attempt.attemptedAt) }}</time>
        </li>
      </ol>

      <h4>异常处理</h4>
      <p v-if="!trace.exceptions.length">暂无异常记录</p>
      <ol v-else>
        <li v-for="item in trace.exceptions" :key="item.id">
          <strong>{{ label(item.kind) }} · {{ item.kind === 'HOME_DELIVERY_REQUESTED' ? '原状态：' + label(item.status) + '（已停止新增）' : label(item.status) }}</strong>
          <time :datetime="item.discoveredAt">{{ displayTime(item.discoveredAt) }}</time>
          <dl>
            <dt>记录责任方</dt>
            <dd>
              <span v-if="item.responsibleUnitId">{{ identified('单位', item.responsibleUnitId) }}</span>
              <span v-if="item.responsibleUnitId && item.responsibleWorkerId"> · </span>
              <span v-if="item.responsibleWorkerId">{{ worker(item.responsibleWorkerId, item.responsibleWorkerKind) }}</span>
              <span v-if="!item.responsibleUnitId && !item.responsibleWorkerId">暂无可见记录</span>
            </dd>
            <dt>处理单位</dt>
            <dd>{{ item.handlingUnitId ? identified('单位', item.handlingUnitId) : '暂无可见记录' }}</dd>
          </dl>
          <p v-if="!item.actions.length">暂无处理动作</p>
          <ul v-else aria-label="处理动作">
            <li v-for="action in item.actions" :key="action.id">
              {{ label(action.actionType) }}
              <time :datetime="action.actedAt">{{ displayTime(action.actedAt) }}</time>
            </li>
          </ul>
        </li>
      </ol>
    </template>
  </section>
</template>

<style scoped>
.parcel-trace {
  min-width: 0;
  max-width: 100%;
  padding-block: 0.75rem;
  overflow-wrap: anywhere;
}
h3, h4 { margin: 0 0 0.5rem; }
h4 { margin-top: 1rem; }
p, dl, ol, ul { margin: 0; }
dl { margin-top: 0.5rem; }
dt, time { color: var(--muted, #526173); font-size: 0.82rem; }
dd { margin: 0 0 0.35rem; }
ol, ul { list-style: none; padding: 0; }
ol > li { padding-block: 0.4rem; border-bottom: 1px solid var(--border, #dde4ec); }
ul { padding-inline-start: 0.6rem; }
ul > li { margin-top: 0.3rem; }
time { display: block; }
.trace-error button { margin-top: 0.5rem; }
</style>
