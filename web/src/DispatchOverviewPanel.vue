<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ApiError } from './api'
import StaffParcelDetail from './StaffParcelDetail.vue'
import { activityLabel, elapsedLabel, getDispatchOverview, type DispatchOverview } from './dispatchOverview'
import { displayMeta, eventTitle, getStaffParcel, holderLabel, type ParcelFilter, type StaffParcel } from './parcelBoard'
import { createStationTime } from './stationTime'

const emit = defineEmits<{
  'open-parcels': [filter: ParcelFilter]
  'open-view': [view: 'inbound' | 'settlement' | 'problems']
  'session-expired': []
}>()
const stationTime = createStationTime()
const overview = ref<DispatchOverview | null>(null)
const loading = ref(true)
const autoSync = ref(false)
const error = ref('')
const waybill = ref('')
const selectedWaybill = ref('')
const detailLoading = ref(false)
const detailError = ref('')
const detail = ref<StaffParcel | null>(null)
const showSettlement = ref(false)
const closeButton = ref<HTMLButtonElement | null>(null)
let overviewRequest: AbortController | undefined
let detailRequest: AbortController | undefined
let detailTrigger: HTMLElement | null = null
let syncTimer: ReturnType<typeof setInterval> | undefined

const loadColumns = [
  { key: 'ready', label: '待领', workload: 'READY' },
  { key: 'carrying', label: '手持', workload: 'CARRYING' },
  { key: 'blocked', label: '受阻', workload: 'BLOCKED' },
  { key: 'signed', label: '今日签收', workload: 'SIGNED' },
] as const

type QueueItem = DispatchOverview['workQueue'][number]
function queueLabel(item: QueueItem) {
  if (item.queueKind === 'QUARANTINE') return '隔离待核实'
  return item.holder?.kind === 'WORKER' ? '配送受阻' : '问题件待核实'
}
function nextAction(item: QueueItem) {
  if (item.queueKind === 'QUARANTINE') return '核对异常并跟进处理'
  return item.holder?.kind === 'WORKER'
    ? '配送员仍保管，联系配送员；回库后由网点核实'
    : '网点已保管，核实并记录处理结果'
}

function sessionExpired() {
  overviewRequest?.abort()
  detailRequest?.abort()
  loading.value = false
  detailLoading.value = false
  overview.value = null
  detail.value = null
  emit('session-expired')
}

async function loadOverview() {
  overviewRequest?.abort()
  const request = overviewRequest = new AbortController()
  error.value = ''
  loading.value = true
  try {
    const result = await getDispatchOverview(request.signal)
    if (!request.signal.aborted) overview.value = result
  } catch (reason) {
    if (request.signal.aborted) return
    if (reason instanceof ApiError && reason.status === 401) {
      sessionExpired()
    } else {
      error.value = reason instanceof ApiError ? reason.message : '请重试。'
    }
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

function refreshOverview() {
  const current = selectedWaybill.value
  return Promise.all([loadOverview(), current ? loadDetail(current) : undefined])
}

function openDetail(value: string) {
  const trimmed = value.trim()
  if (!trimmed) return
  if (!selectedWaybill.value && document.activeElement instanceof HTMLElement) {
    detailTrigger = document.activeElement
  }
  if (selectedWaybill.value !== trimmed) showSettlement.value = false
  selectedWaybill.value = trimmed
  void nextTick(() => closeButton.value?.focus())
  return loadDetail(trimmed)
}

async function loadDetail(waybillNo: string) {
  detailRequest?.abort()
  const request = detailRequest = new AbortController()
  detailLoading.value = true
  detailError.value = ''
  detail.value = null
  try {
    const parcel = await getStaffParcel(waybillNo, request.signal)
    if (!request.signal.aborted) detail.value = parcel
  } catch (reason) {
    if (request.signal.aborted) return
    if (reason instanceof ApiError && reason.status === 401) sessionExpired()
    else detailError.value = reason instanceof ApiError ? reason.message : '读取运单详情失败，请重试。'
  } finally {
    if (!request.signal.aborted) detailLoading.value = false
  }
}

function closeDetail() {
  detailRequest?.abort()
  selectedWaybill.value = ''
  detail.value = null
  detailTrigger?.focus()
  detailTrigger = null
}

function onVisibilityChange() {
  if (typeof document !== 'undefined' && document.visibilityState === 'visible' && !loading.value) {
    void refreshOverview()
  }
}

watch(autoSync, enabled => {
  clearInterval(syncTimer)
  syncTimer = undefined
  if (enabled) {
    syncTimer = setInterval(() => {
      if (typeof document !== 'undefined' && document.visibilityState === 'visible' && !loading.value) {
        void refreshOverview()
      }
    }, 10000)
  }
})

onMounted(() => {
  void loadOverview()
  if (typeof document !== 'undefined') {
    document.addEventListener('visibilitychange', onVisibilityChange)
  }
})
onUnmounted(() => {
  clearInterval(syncTimer)
  if (typeof document !== 'undefined') {
    document.removeEventListener('visibilitychange', onVisibilityChange)
  }
  overviewRequest?.abort()
  detailRequest?.abort()
})
</script>

<template>
  <section class="panel dispatch-overview" aria-label="调度概览">
    <header class="overview-heading">
      <div>
        <h1>调度概览</h1>
        <p class="muted" v-if="overview">业务日 {{ overview.businessDate }} · 北京时间</p>
      </div>
      <div class="header-tools">
        <form class="waybill-search" @submit.prevent="openDetail(waybill)">
          <input v-model="waybill" type="search" aria-label="完整运单号" maxlength="64" placeholder="输入完整运单号" required />
          <button type="submit">查件</button>
        </form>
        <button type="button" :disabled="loading" @click="refreshOverview">刷新</button>
      </div>
    </header>
    <div class="overview-meta">
      <p v-if="overview" class="muted" aria-live="polite">
        最近成功读取于 <time :datetime="overview.asOf">{{ stationTime.format(overview.asOf) }}</time>
      </p>
      <p v-else-if="loading" role="status">正在读取概览…</p>
      <label class="sync-toggle"><input v-model="autoSync" type="checkbox"> 每 10 秒自动同步</label>
    </div>
    <p v-if="error" class="error overview-error" role="alert">刷新概览失败。{{ error }}</p>
    <template v-if="overview">
      <header class="metrics-caption">
        <div><h2>今日工作</h2><small>待安排 · 今日发生量</small></div>
        <span class="muted">点击数字查看运单</span>
      </header>
      <div class="key-metrics" aria-label="待安排与今日发生量">
        <button :class="{ attention: overview.pendingAreaCount > 0 }" type="button" @click="emit('open-parcels', { status: 'PENDING_AREA', scopeLabel: '待补分' })">
          待补分 <strong>{{ overview.pendingAreaCount }}</strong>
          <small>需确认片区</small>
        </button>
        <button :class="{ attention: overview.unassignedCount > 0 }" type="button" @click="emit('open-parcels', { status: 'UNASSIGNED', scopeLabel: '待分配' })">
          待分配 <strong>{{ overview.unassignedCount }}</strong>
          <small>需安排负责人</small>
        </button>
        <button :class="{ attention: overview.onLeaveUncollectedCount > 0 }" type="button" @click="emit('open-parcels', { onLeaveUncollected: true })">
          请假未领 <strong>{{ overview.onLeaveUncollectedCount }}</strong>
          <small>需核对改派</small>
        </button>
        <button v-for="metric in overview.today" :key="metric.filter.activity" type="button"
          :class="{ completed: metric.filter.activity === 'DELIVERED' }"
          @click="emit('open-parcels', metric.filter)">
          {{ activityLabel(metric.filter.activity) }}
          <strong>{{ metric.count }}</strong>
          <small>今日已登记</small>
        </button>
      </div>
    </template>

    <div class="overview-layout" :class="{ 'with-detail': overview && selectedWaybill }">
      <div v-if="overview" class="overview-operational">
        <section class="operations-card queue" aria-label="异常待办">
          <header class="card-heading">
            <div><h2>异常待办</h2><small>未结配送问题及入站隔离</small></div>
            <button type="button" class="text-action" @click="emit('open-view', 'problems')">处理问题件 →</button>
          </header>
          <div v-if="!overview.workQueue.length" class="quiet-state">
            <span class="quiet-mark" aria-hidden="true">✓</span>
            <div><strong>暂无未结配送问题或隔离待办。</strong><p>配送问题登记后将在此显示。</p></div>
          </div>
          <ul v-else class="exception-list">
            <li v-for="item in overview.workQueue" :key="item.waybillNo" class="exception-item">
              <div class="exception-main">
                <span class="badge badge--orange">{{ queueLabel(item) }}</span>
                <button type="button" class="waybill-button" @click="openDetail(item.waybillNo)">{{ item.waybillNo }}</button>
                <p>{{ eventTitle(item.lastEventType) }} · {{ elapsedLabel(item.lastEventAt, overview.asOf) }}</p>
                <small>保管方：{{ holderLabel(item.holder) }}</small>
              </div>
              <div class="exception-action">
                <small>{{ nextAction(item) }}</small>
                <button v-if="item.queueKind === 'QUARANTINE'" type="button" class="inline-jump"
                  @click="emit('open-view', 'inbound')">去入站核对 →</button>
                <button v-else-if="item.holder?.kind === 'NETWORK'" type="button" class="inline-jump"
                  @click="emit('open-view', 'problems')">去问题件处理 →</button>
              </div>
            </li>
          </ul>
        </section>
        <section class="operations-card load-card" aria-label="配送安排">
          <header class="card-heading">
            <div><h2>配送安排</h2><small>配送员在岗与当前任务</small></div>
          </header>
          <div class="queue-scroll">
            <table>
              <thead><tr>
                <th scope="col">配送员</th>
                <th v-for="col in loadColumns" :key="col.key" scope="col">{{ col.label }}</th>
              </tr></thead>
              <tbody>
                <tr v-for="worker in overview.workers" :key="worker.workerId">
                  <th scope="row" class="worker-identity">
                    <div><span class="worker-name">{{ worker.name }}</span>
                      <span class="duty-status" :class="{ leave: worker.onLeave }">{{ worker.onLeave ? '请假' : '在岗' }}</span>
                    </div>
                    <small>{{ worker.areas || '—' }}</small>
                  </th>
                  <td v-for="col in loadColumns" :key="col.key">
                    <button type="button" class="load-number" :class="{ 'blocked-number': col.key === 'blocked' && worker[col.key] > 0 }" :aria-label="worker.name + col.label + worker[col.key] + '票'"
                      @click="emit('open-parcels', { workerId: worker.workerId, workload: col.workload, scopeLabel: worker.name + ' · ' + col.label })">
                      {{ worker[col.key] }}
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
            <p v-if="overview.workers && !overview.workers.length" class="muted quiet-line">暂无可展示的配送员。</p>
          </div>
        </section>
      </div>
      <aside v-if="selectedWaybill" class="overview-detail" aria-label="运单详情" @keydown.esc="closeDetail">
        <header class="overview-header">
          <strong translate="no">{{ selectedWaybill }}</strong>
          <button ref="closeButton" type="button" @click="closeDetail">关闭详情</button>
        </header>
        <p v-if="detailLoading" role="status">正在查件…</p>
        <template v-else-if="detailError">
          <p class="error" role="alert">{{ detailError }}</p>
          <button type="button" @click="loadDetail(selectedWaybill)">重试查件</button>
        </template>
        <template v-else-if="detail">
          <StaffParcelDetail
            :key="detail.parcelId"
            :parcel="detail"
            :can-view-settlement="true"
            :active="!!selectedWaybill"
            v-model:settlement-expanded="showSettlement"
            @session-expired="sessionExpired"
          />
        </template>
      </aside>
    </div>
    <details v-if="overview" class="secondary-metrics">
      <summary>查看各状态数量</summary>
      <div class="overview-metrics">
        <button v-for="metric in overview.current" :key="metric.filter.displayState" type="button"
          @click="emit('open-parcels', metric.filter)">
          {{ displayMeta(metric.filter.displayState).label }}
          <strong>{{ metric.count }}</strong>
        </button>
      </div>
    </details>
  </section>
</template>

<style scoped>
.dispatch-overview { display: grid; gap: 14px; min-width: 0; padding: 0; background: transparent; border: 0; box-shadow: none; }
.dispatch-overview :is(h1, h2, h3, p) { margin: 0; }
.dispatch-overview h1 { font-size: 25px; font-weight: 700; letter-spacing: -.02em; }
.dispatch-overview h2 { font-size: 16px; }
.dispatch-overview small { display: block; color: var(--c-muted); font-weight: 400; font-size: 12px; }
.overview-heading, .overview-header, .waybill-search, .overview-meta, .metrics-caption, .card-heading { display: flex; align-items: center; gap: 12px; }
.overview-heading, .overview-header, .overview-meta, .metrics-caption, .card-heading { justify-content: space-between; }
.overview-heading { margin-bottom: 0; flex-wrap: wrap; }
.overview-heading .muted { margin-top: 3px; }
.overview-meta { font-size: 12px; color: var(--c-muted); min-height: 20px; justify-content: flex-end; margin-top: -5px; }
.overview-meta p { margin-right: auto; }
.header-tools { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.waybill-search { gap: 5px; }
.waybill-search input { width: min(22vw, 245px); min-width: 160px; min-height: 36px; }
.overview-heading button, .overview-detail button { min-height: 36px; }
.sync-toggle { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: var(--c-muted); cursor: pointer; white-space: nowrap; }
.sync-toggle input { margin: 0; }
.overview-error { background: var(--c-red-soft); border: 1px solid var(--c-red-line); border-radius: 8px; padding: 9px 12px; }
.metrics-caption { margin-top: 4px; }
.metrics-caption div { display: flex; align-items: baseline; gap: 10px; flex-wrap: wrap; }
.metrics-caption .muted { font-size: 12px; }
.key-metrics { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 12px; }
.key-metrics button {
  position: relative; min-width: 0; min-height: 113px; display: flex; flex-direction: column; align-items: flex-start;
  gap: 4px; padding: 13px 15px; text-align: left; background: var(--c-surface); border: 1px solid var(--c-border); border-radius: 10px;
  box-shadow: 0 1px 2px rgb(15 23 42 / 4%); font-size: 13px; color: var(--c-muted);
}
.key-metrics button::after { content: '↗'; position: absolute; top: 12px; right: 12px; font-size: 15px; color: #94a3b8; }
.key-metrics strong { font-size: 31px; font-weight: 700; color: var(--c-text); line-height: 1.15; font-variant-numeric: tabular-nums; letter-spacing: -.035em; }
.key-metrics button.attention { border-color: var(--c-orange-line); background: #fffdfa; color: var(--c-orange); }
.key-metrics button.attention strong { color: var(--c-orange); }
.key-metrics button.completed strong { color: var(--c-green-strong); }
.key-metrics button:hover { border-color: var(--c-blue-line); background: var(--c-blue-soft); }
.key-metrics button small { margin-top: 2px; }
.overview-layout { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; align-items: start; }
.overview-operational { display: grid; grid-template-columns: minmax(0, 1.05fr) minmax(0, 1fr); gap: 14px; align-items: start; min-width: 0; }
.overview-layout.with-detail { grid-template-columns: minmax(0, 1fr) minmax(300px, 360px); }
.overview-layout.with-detail .overview-operational { grid-template-columns: 1fr; }
.operations-card, .overview-detail, .secondary-metrics { border: 1px solid var(--c-border); border-radius: 10px; background: var(--c-surface); padding: 16px; min-width: 0; display: grid; gap: 13px; }
.card-heading { align-items: flex-start; min-width: 0; }
.card-heading h2 { margin-bottom: 3px; }
.text-action, .inline-jump { min-height: 30px; padding: 4px 8px; color: var(--c-brand-strong); font-size: 12px; border-color: var(--c-blue-line); white-space: nowrap; }
.quiet-state { display: flex; align-items: center; gap: 12px; background: var(--c-surface-2); border: 1px solid var(--c-border); border-radius: 8px; padding: 18px 12px; }
.quiet-state strong { font-size: 14px; }
.quiet-state p { font-size: 12px; color: var(--c-muted); margin-top: 3px; }
.quiet-mark { display: grid; place-items: center; flex: 0 0 30px; height: 30px; border-radius: 50%; color: var(--c-green-strong); background: var(--c-green-soft); font-weight: 700; }
.exception-list { display: grid; list-style: none; padding: 0; margin: 0; }
.exception-item { display: grid; grid-template-columns: minmax(0, 1fr) minmax(110px, auto); gap: 12px; align-items: center; border-top: 1px solid var(--c-border); padding: 11px 0; }
.exception-main { min-width: 0; }
.exception-main .badge { margin-right: 5px; }
.exception-main p { margin-top: 5px; font-size: 13px; color: var(--c-muted); }
.exception-action { display: grid; justify-items: end; text-align: right; gap: 5px; max-width: 155px; }
.waybill-button { font-family: var(--font-mono); min-height: 28px; padding: 2px 4px; border: 0; color: var(--c-brand-strong); max-width: 100%; overflow-wrap: anywhere; }
.queue-scroll { overflow-x: auto; }
.queue-scroll table { width: 100%; border-collapse: collapse; font-size: 13px; }
.queue-scroll :is(th, td) { padding: 9px 5px; border-bottom: 1px solid var(--c-border); text-align: center; }
.queue-scroll thead th { background: var(--c-surface-2); font-family: inherit; letter-spacing: 0; font-weight: 600; border-bottom: 1px solid var(--c-border); }
.queue-scroll th:first-child { text-align: left; }
.worker-identity { min-width: 110px; }
.worker-identity div { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; }
.worker-name { font-size: 13px; font-weight: 650; color: var(--c-text); }
.worker-identity small { margin-top: 2px; }
.duty-status { display: inline-block; font-size: 10px; font-weight: 600; padding: 1px 5px; border-radius: 999px; color: var(--c-green-strong); background: var(--c-green-soft); white-space: nowrap; }
.duty-status.leave { color: var(--c-orange); background: var(--c-orange-soft); }
.load-number { color: var(--c-brand-strong); font-weight: 650; font-variant-numeric: tabular-nums; min-width: 28px; min-height: 29px; border-color: transparent; background: var(--c-surface-2); padding: 3px 6px; }
.load-number.blocked-number { color: var(--c-red-strong); background: var(--c-red-soft); }
.quiet-line { padding-top: 10px; }
.overview-detail { max-height: 42rem; overflow-y: auto; }
.overview-detail time { display: block; }
.secondary-metrics { gap: 8px; padding: 12px 16px; }
.secondary-metrics summary { font-size: 13px; color: var(--c-muted); }
.overview-metrics { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
.overview-metrics button { display: flex; align-items: center; gap: 10px; min-height: 34px; padding: 4px 8px; font-size: 12px; }
.overview-metrics strong { font-variant-numeric: tabular-nums; font-size: 16px; }
@media (max-width: 1250px) {
  .overview-operational { grid-template-columns: minmax(0, 1fr); }
}
@media (max-width: 920px) {
  .overview-layout.with-detail { grid-template-columns: 1fr; }
  .overview-detail { grid-row: 1; }
  .key-metrics { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 600px) {
  .dispatch-overview { gap: 10px; }
  .overview-heading h1 { font-size: 21px; }
  .header-tools { width: 100%; }
  .waybill-search { flex: 1; min-width: 0; }
  .waybill-search input { flex: 1; width: 100%; min-width: 0; }
  .key-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
  .key-metrics button { min-height: 100px; padding: 12px; }
  .key-metrics strong { font-size: 28px; }
  .overview-meta { flex-wrap: wrap; justify-content: space-between; gap: 4px; margin-top: 0; }
  .operations-card { padding: 13px; }
  .exception-item { grid-template-columns: 1fr; gap: 6px; }
  .exception-action { max-width: none; display: flex; justify-content: space-between; text-align: left; align-items: center; }
}
</style>
