<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import { type ParcelFilter } from './parcelBoard'
import { createStationTime } from './stationTime'
import { notify } from './toast'

interface BusinessSnapshot {
  inboundLastMinute: number
  inboundToday: number
  inboundScanSuccessCount: number
  inboundDuplicateCount: number
  inboundErrorCount: number
  inboundScanSuccessRate: number
  pendingAreaCount: number
  deliverySuccessCount: number
  deliveryFailureCount: number
  deliveryFailureRate: number
  pendingReturnCount: number
  outboxPendingCount: number
  outboxFailedCount: number
  dlqCount: number
  relayPaused: boolean
  faultDemoEnabled: boolean
  outboxAvgLagMs: number
  outboxMaxPendingAgeSeconds: number
  openSettlementDiffCount: number
  apiP95Ms: number
  pickupGuardFallbackCount: number
  checkedAt: string
}

interface PoolSnapshot {
  poolName: string
  corePoolSize: number
  maxPoolSize: number
  activeCount: number
  poolSize: number
  queueSize: number
  queueCapacity: number
  completedTaskCount: number
  rejectedCount: number
}

interface SentinelSnapshot {
  resource: string
  passedCount: number
  blockedCount: number
  degradedCount: number
}

interface ObservabilityResponse {
  business: BusinessSnapshot
  threadPools: PoolSnapshot[]
  sentinelResources: SentinelSnapshot[]
}

interface OutboxEntry {
  id: string
  parcelId: string
  waybillNo: string
  eventType: string
  topic: string
  status: string
  retryCount: number
  lastError: string | null
  deliverAfter: string | null
  sentAt: string | null
  createdAt: string | null
  traceId: string | null
}

interface OutboxPage {
  items: OutboxEntry[]
  total: number
  pendingCount: number
  failedCount: number
  dlqCount: number
  relayPaused: boolean
  faultDemoEnabled: boolean
}

interface DeadLetter {
  id: string
  waybillNo: string
  eventType: string
  attemptCount: number
  lastError: string | null
  updatedAt: string
}

interface ConsistencyAnomaly {
  code: string
  severity: string
  parcelId: string
  waybillNo: string
  detail: string
}

interface AuditReport {
  networkId: string
  waybillNo: string | null
  checkedParcels: number
  errorCount: number
  pendingAsyncCount: number
  healthy: boolean
  checkedAt: string
  anomalies: ConsistencyAnomaly[]
}

const emit = defineEmits<{
  sessionExpired: []
  navigate: [view: 'parcels' | 'inbound' | 'settlement', filter?: ParcelFilter]
}>()
const stationTime = createStationTime()

const loading = ref(false)
const actionBusy = ref(false)
const error = ref('')
const feedback = ref('')
const autoRefresh = ref(false)
const outboxFilter = ref<'ALL' | 'PENDING' | 'FAILED' | 'SENT'>('ALL')

const snapshot = ref<ObservabilityResponse | null>(null)
const outboxItems = ref<OutboxEntry[]>([])
const dlqItems = ref<DeadLetter[]>([])
const auditReport = ref<AuditReport | null>(null)

let loadSeq = 0
let timer: number | undefined
let unmounted = false

function handleError(reason: unknown, fallback: string) {
  if (unmounted) return
  if (reason instanceof ApiError && reason.status === 401) {
    emit('sessionExpired')
    return
  }
  error.value = reason instanceof ApiError ? reason.message : fallback
}

async function loadAll() {
  if (unmounted) return
  const seq = ++loadSeq
  loading.value = true
  error.value = ''
  try {
    const outboxQuery = outboxFilter.value === 'ALL'
      ? '/staff/mq/outbox?page=1&pageSize=15'
      : `/staff/mq/outbox?status=${outboxFilter.value}&page=1&pageSize=15`
    const [obs, outbox, dlq] = await Promise.all([
      requestJson<ObservabilityResponse>('/staff/governance/observability'),
      requestJson<OutboxPage>(outboxQuery),
      requestJson<{ items: DeadLetter[] }>('/staff/mq/dlq?page=1&pageSize=15'),
    ])
    if (unmounted || seq !== loadSeq) return
    snapshot.value = obs
    outboxItems.value = outbox.items
    dlqItems.value = dlq.items
  } catch (reason) {
    if (!unmounted && seq === loadSeq) handleError(reason, '读取业务监控数据失败。')
  } finally {
    if (!unmounted && seq === loadSeq) loading.value = false
  }
}

async function runAction(task: () => Promise<string | (() => string)>) {
  if (actionBusy.value || unmounted) return
  actionBusy.value = true
  error.value = ''
  feedback.value = ''
  try {
    const msgOrFactory = await task()
    if (unmounted) return
    await loadAll()
    if (unmounted) return
    const msg = typeof msgOrFactory === 'function' ? msgOrFactory() : msgOrFactory
    feedback.value = msg
    notify(msg, 'success')
  } catch (reason) {
    if (!unmounted) handleError(reason, '运维演练操作执行失败。')
  } finally {
    if (!unmounted) actionBusy.value = false
  }
}

function pauseRelay() {
  void runAction(async () => {
    const res = await postJson<{ paused: boolean; pendingRemaining?: number }>('/staff/mq/relay/pause', {})
    return () => {
      const remaining = snapshot.value?.business.outboxPendingCount ?? res.pendingRemaining
      const suffix = typeof remaining === 'number' ? `，当前待投递 ${remaining} 条` : ''
      return `已暂停本实例 Outbox 投递${suffix}；后续签收事件将暂留 Outbox 待投递队列。`
    }
  })
}

function resumeRelay() {
  void runAction(async () => {
    const res = await postJson<{ paused: boolean; relayedCount: number; pendingRemaining?: number }>('/staff/mq/relay/resume', {})
    return () => {
      const remaining = snapshot.value?.business.outboxPendingCount ?? res.pendingRemaining ?? 0
      return `已恢复投递：本次投递 ${res.relayedCount} 条，当前剩余待投递 ${remaining} 条。`
    }
  })
}

function triggerRelay() {
  void runAction(async () => {
    const res = await postJson<{ relayedCount: number; pendingRemaining: number }>('/staff/mq/outbox/relay', {})
    return () => {
      const remaining = snapshot.value?.business.outboxPendingCount ?? res.pendingRemaining
      return `已触发本实例 Outbox 投递：本次投递 ${res.relayedCount} 条，当前剩余待投递 ${remaining} 条。`
    }
  })
}

function redeliverOutbox(entry: OutboxEntry) {
  void runAction(async () => {
    const res = await postJson<{ consumeResult: string; deliveryFeeCount: number }>(
      `/staff/mq/outbox/${encodeURIComponent(entry.id)}/redeliver`,
      {},
    )
    return `运单 ${entry.waybillNo} 重复投递完成（结果 ${res.consumeResult}），该运单当前有效派费仍为 ${res.deliveryFeeCount} 笔。`
  })
}

function replayDlq(item: DeadLetter) {
  void runAction(async () => {
    await postJson(`/staff/mq/dlq/${encodeURIComponent(item.id)}/replay`, {})
    return `死信消息 #${item.id}（运单 ${item.waybillNo}）已人工重放完成。`
  })
}

function runConsistencyAudit() {
  void runAction(async () => {
    const report = await requestJson<AuditReport>('/staff/consistency/audit?limit=100')
    auditReport.value = report
    return report.healthy
      ? `6 维一致性巡检通过：已核对 ${report.checkedParcels} 票，0 项异常。`
      : `巡检发现 ${report.errorCount} 项异常、${report.pendingAsyncCount} 项异步待落账（共核对 ${report.checkedParcels} 票）。`
  })
}

function runTodayReconcile() {
  void runAction(async () => {
    const today = snapshot.value?.business.checkedAt?.slice(0, 10)
      ?? new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date())
    const res = await postJson<{ detected: number; compensated: number }>('/staff/settlement/reconcile/run', {
      businessDate: today,
      autoCompensate: true,
      allowToday: true,
    })
    return `当日对账（${today}）完成：检出漏记 ${res.detected} 笔，自动补差 ${res.compensated} 笔。`
  })
}

function purgeExpiredProofs() {
  void runAction(async () => {
    const res = await postJson<{ checkedCount: number; deletedFilesCount: number }>('/staff/proofs/purge-expired', {})
    return `过期/作废签收凭证清理完成：扫描 ${res.checkedCount} 条，删除磁盘原件 ${res.deletedFilesCount} 个。`
  })
}

function formatPct(ratio: number) {
  return `${(ratio * 100).toFixed(1)}%`
}

watch(outboxFilter, () => void loadAll())
watch(autoRefresh, enabled => {
  window.clearInterval(timer)
  timer = undefined
  if (enabled) {
    timer = window.setInterval(() => {
      if (document.visibilityState === 'visible' && !loading.value) void loadAll()
    }, 5000)
  }
})

onMounted(() => void loadAll())
onUnmounted(() => {
  unmounted = true
  window.clearInterval(timer)
  loadSeq++
})
</script>

<template>
  <div class="obs-panel">
    <div class="panel toolbar">
      <div class="toolbar-actions">
        <button type="button" class="primary" :disabled="loading" @click="loadAll">
          {{ loading ? '刷新中…' : '立即刷新' }}
        </button>
        <label class="toggle">
          <input v-model="autoRefresh" type="checkbox">
          每 5 秒自动刷新
        </label>
        <a class="prom-link" href="/api/v1/system/prometheus" target="_blank" rel="noopener noreferrer">
          Prometheus 原始指标 ↗
        </a>
      </div>
      <span v-if="snapshot" class="muted">
        更新于 {{ stationTime.format(snapshot.business.checkedAt) }}（北京时间）
      </span>
    </div>

    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="feedback" class="ok-banner" role="status">{{ feedback }}</p>

    <section v-if="snapshot" class="kpi-grid" aria-label="核心业务监控指标">
      <article class="kpi-card">
        <span class="kpi-label">每分钟入站数量</span>
        <strong class="kpi-val">{{ snapshot.business.inboundLastMinute }}</strong>
        <small>今日累计实收 {{ snapshot.business.inboundToday }} 票</small>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--warn': snapshot.business.inboundScanSuccessRate < 0.95 }">
        <span class="kpi-label">扫码成功率</span>
        <strong class="kpi-val">{{ formatPct(snapshot.business.inboundScanSuccessRate) }}</strong>
        <small>成功 {{ snapshot.business.inboundScanSuccessCount }} · 异常 {{ snapshot.business.inboundErrorCount }}</small>
      </article>
      <article class="kpi-card">
        <span class="kpi-label">重复扫码次数</span>
        <strong class="kpi-val">{{ snapshot.business.inboundDuplicateCount }}</strong>
        <small>幂等拦截不重复计件</small>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--warn': snapshot.business.pendingAreaCount > 0 }">
        <span class="kpi-label">待分区积压数量</span>
        <strong class="kpi-val">{{ snapshot.business.pendingAreaCount }}</strong>
        <small>需人工补分片区</small>
        <button v-if="snapshot.business.pendingAreaCount > 0" type="button" class="kpi-jump"
          @click="emit('navigate', 'inbound')">进入入站批次处理 →</button>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--warn': snapshot.business.deliveryFailureRate > 0.2 }">
        <span class="kpi-label">配送失败率</span>
        <strong class="kpi-val">{{ formatPct(snapshot.business.deliveryFailureRate) }}</strong>
        <small>妥投 {{ snapshot.business.deliverySuccessCount }} · 失败 {{ snapshot.business.deliveryFailureCount }}</small>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--warn': snapshot.business.pendingReturnCount > 0 }">
        <span class="kpi-label">待返站数量</span>
        <strong class="kpi-val">{{ snapshot.business.pendingReturnCount }}</strong>
        <small>配送员保管待实物回库</small>
        <button v-if="snapshot.business.pendingReturnCount > 0" type="button" class="kpi-jump"
          @click="emit('navigate', 'parcels', { displayState: 'PENDING_STATION_RETURN' })">查看待返站运单 →</button>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--danger': snapshot.business.outboxPendingCount > 0 || snapshot.business.relayPaused }">
        <span class="kpi-label">Outbox 待投递数量</span>
        <strong class="kpi-val">{{ snapshot.business.outboxPendingCount }}</strong>
        <small>
          {{ snapshot.business.relayPaused ? '本实例投递已暂停' : '本实例投递运行中' }}
          · 失败 {{ snapshot.business.outboxFailedCount }} · DLQ {{ snapshot.business.dlqCount }}
        </small>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--warn': snapshot.business.outboxMaxPendingAgeSeconds > 5 }">
        <span class="kpi-label">消息消费延迟</span>
        <strong class="kpi-val">{{ snapshot.business.outboxAvgLagMs }} ms</strong>
        <small>当前最长积压 {{ snapshot.business.outboxMaxPendingAgeSeconds }} s</small>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--danger': snapshot.business.openSettlementDiffCount > 0 }">
        <span class="kpi-label">结算差异数量</span>
        <strong class="kpi-val">{{ snapshot.business.openSettlementDiffCount }}</strong>
        <small>未闭环对账差异（OPEN）</small>
        <button v-if="snapshot.business.openSettlementDiffCount > 0" type="button" class="kpi-jump"
          @click="emit('navigate', 'settlement')">前往结算对账 →</button>
      </article>
      <article class="kpi-card" :class="{ 'kpi-card--warn': snapshot.business.apiP95Ms > 500 }">
        <span class="kpi-label">API P95 响应时间（实例级）</span>
        <strong class="kpi-val">{{ snapshot.business.apiP95Ms }} ms</strong>
        <small>取件码 Redis 降级 {{ snapshot.business.pickupGuardFallbackCount }} 次</small>
      </article>
    </section>

    <section class="panel drill-box">
      <div class="section-head">
        <h3>故障恢复演练与排障闭环</h3>
        <span v-if="snapshot?.business.relayPaused" class="badge badge--danger">本实例 Outbox 投递已暂停</span>
        <span v-else class="badge badge--green">本实例 Outbox 投递运行中</span>
      </div>
      <div class="drill-actions">
        <button v-if="snapshot?.business.faultDemoEnabled && !snapshot.business.relayPaused"
          type="button" class="danger-btn" :disabled="actionBusy" @click="pauseRelay">
          暂停本实例 Outbox 投递
        </button>
        <button v-if="snapshot?.business.faultDemoEnabled && snapshot.business.relayPaused"
          type="button" class="primary" :disabled="actionBusy" @click="resumeRelay">
          恢复投递
        </button>
        <button type="button" :disabled="actionBusy || snapshot?.business.relayPaused" @click="triggerRelay">
          手动触发本网点 Outbox 投递
        </button>
        <button type="button" :disabled="actionBusy" @click="runConsistencyAudit">
          执行 6 维业务一致性巡检
        </button>
        <button type="button" :disabled="actionBusy" @click="runTodayReconcile">
          当日结算对账与补差
        </button>
        <button type="button" :disabled="actionBusy" @click="purgeExpiredProofs">
          清理过期/作废签收凭证
        </button>
      </div>

      <div v-if="auditReport" class="audit-result">
        <p>
          <strong>巡检结论：</strong>
          <span :class="auditReport.healthy ? 'ok-text' : 'warn-text'">
            {{ auditReport.healthy ? '全部一致（healthy）' : `异常 ${auditReport.errorCount} 项 / 异步待落账 ${auditReport.pendingAsyncCount} 项` }}
          </span>
          · 共核对 {{ auditReport.checkedParcels }} 票
        </p>
        <table v-if="auditReport.anomalies.length" class="data-table">
          <thead>
            <tr><th>级别</th><th>异常码</th><th>运单号</th><th>说明</th></tr>
          </thead>
          <tbody>
            <tr v-for="(item, idx) in auditReport.anomalies" :key="`${item.parcelId}-${item.code}-${idx}`">
              <td>{{ item.severity }}</td>
              <td><code>{{ item.code }}</code></td>
              <td>
                <button type="button" class="kpi-jump" @click="emit('navigate', 'parcels', { q: item.waybillNo })">
                  <code>{{ item.waybillNo }}</code> ↗
                </button>
              </td>
              <td>{{ item.detail }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <section class="panel">
      <div class="section-head">
        <h3>发件箱（Outbox）消息追踪</h3>
        <div class="filter-tabs">
          <button v-for="st in (['ALL', 'PENDING', 'FAILED', 'SENT'] as const)" :key="st"
            type="button" :class="{ active: outboxFilter === st }" @click="outboxFilter = st">
            {{ st }}
          </button>
        </div>
      </div>
      <p v-if="!outboxItems.length" class="muted">当前筛选下暂无发件箱消息。</p>
      <table v-else class="data-table">
        <thead>
          <tr><th>ID</th><th>运单号</th><th>事件</th><th>状态</th><th>重试</th><th>送达时间</th><th>操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="entry in outboxItems" :key="entry.id">
            <td><code>{{ entry.id }}</code></td>
            <td><code>{{ entry.waybillNo }}</code></td>
            <td>{{ entry.eventType }}</td>
            <td><span class="status-tag" :class="`st-${entry.status.toLowerCase()}`">{{ entry.status }}</span></td>
            <td>{{ entry.retryCount }}</td>
            <td>{{ entry.sentAt ? stationTime.format(entry.sentAt) : '待投递' }}</td>
            <td>
              <button v-if="snapshot?.business.faultDemoEnabled" type="button" :disabled="actionBusy"
                @click="redeliverOutbox(entry)">
                重复投递验幂等
              </button>
              <span v-else class="muted">-</span>
            </td>
          </tr>
        </tbody>
      </table>
    </section>

    <section v-if="dlqItems.length" class="panel">
      <h3>死信队列（DLQ）人工恢复</h3>
      <table class="data-table">
        <thead>
          <tr><th>ID</th><th>运单号</th><th>事件</th><th>尝试次数</th><th>末次错误</th><th>操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="item in dlqItems" :key="item.id">
            <td><code>{{ item.id }}</code></td>
            <td><code>{{ item.waybillNo }}</code></td>
            <td>{{ item.eventType }}</td>
            <td>{{ item.attemptCount }}</td>
            <td>{{ item.lastError ?? '-' }}</td>
            <td>
              <button type="button" class="primary" :disabled="actionBusy" @click="replayDlq(item)">
                人工重放
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </section>

    <section v-if="snapshot" class="panel gov-grid">
      <div>
        <h3>Sentinel 限流与熔断资源（实例级）</h3>
        <table class="data-table">
          <thead>
            <tr><th>资源</th><th>通过</th><th>限流</th><th>降级/熔断</th></tr>
          </thead>
          <tbody>
            <tr v-for="res in snapshot.sentinelResources" :key="res.resource">
              <td><code>{{ res.resource }}</code></td>
              <td>{{ res.passedCount }}</td>
              <td>{{ res.blockedCount }}</td>
              <td>{{ res.degradedCount }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div>
        <h3>隔离线程池状态（实例级）</h3>
        <table class="data-table">
          <thead>
            <tr><th>线程池</th><th>活跃/最大</th><th>队列</th><th>已完成</th><th>拒绝</th></tr>
          </thead>
          <tbody>
            <tr v-for="pool in snapshot.threadPools" :key="pool.poolName">
              <td><code>{{ pool.poolName }}</code></td>
              <td>{{ pool.activeCount }} / {{ pool.maxPoolSize }}</td>
              <td>{{ pool.queueSize }} / {{ pool.queueCapacity }}</td>
              <td>{{ pool.completedTaskCount }}</td>
              <td>{{ pool.rejectedCount }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>

<style scoped>
.obs-panel { display: grid; gap: 16px; }
.toolbar { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; padding: 12px 16px; }
.toolbar-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
.toggle { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; cursor: pointer; }
.prom-link { font-size: 13px; color: var(--c-brand-strong, #1d4ed8); text-decoration: none; font-weight: 600; }
.kpi-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(200px, 1fr)); gap: 12px; }
.kpi-card {
  display: grid; gap: 4px; padding: 14px; border-radius: 6px;
  background: #fff; border: 1px solid var(--c-line, #e2e8f0);
}
.kpi-card--warn { border-color: #f59e0b; background: #fffbeb; }
.kpi-card--danger { border-color: #ef4444; background: #fef2f2; }
.kpi-label { font-size: 12px; color: var(--c-ink-3, #64748b); }
.kpi-val { font-size: 22px; font-weight: 700; color: var(--c-ink-1, #0f172a); font-variant-numeric: tabular-nums; }
.kpi-card small { font-size: 12px; color: var(--c-ink-3, #64748b); }
.kpi-jump {
  justify-self: start; margin-top: 2px; padding: 2px 8px; font-size: 12px;
  border-radius: 4px; color: var(--c-brand-strong, #1d4ed8); background: #eff6ff; border: 1px solid #bfdbfe;
}
.section-head { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 10px; }
.section-head h3 { margin: 0; font-size: 15px; }
.drill-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.danger-btn { background: #dc2626; color: #fff; border-color: #b91c1c; }
.badge--danger { background: #fee2e2; color: #b91c1c; }
.ok-banner { margin: 0; padding: 10px 14px; border-radius: 6px; background: #ecfdf5; border: 1px solid #a7f3d0; color: #065f46; font-size: 13px; }
.ok-text { color: #059669; font-weight: 600; }
.warn-text { color: #dc2626; font-weight: 600; }
.audit-result { margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--c-line, #e2e8f0); }
.filter-tabs { display: flex; gap: 6px; }
.filter-tabs button.active { background: var(--c-brand, #2563eb); color: #fff; border-color: var(--c-brand, #2563eb); }
.data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.data-table th, .data-table td { padding: 8px 10px; text-align: left; border-bottom: 1px solid var(--c-line, #e2e8f0); }
.status-tag { padding: 2px 6px; border-radius: 4px; font-size: 12px; font-weight: 600; }
.st-pending { background: #fef3c7; color: #92400e; }
.st-failed { background: #fee2e2; color: #991b1b; }
.st-sent { background: #dcfce7; color: #166534; }
.gov-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 16px; }
</style>
