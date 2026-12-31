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

const nextAction = {
  PENDING_STATION_RETURN: '历史待返站：按问题件核实处理',
  QUARANTINED: '核对异常并跟进处理',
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
    <header class="overview-header">
      <h1>调度概览</h1>
      <div class="header-tools">
        <label class="sync-toggle">
          <input v-model="autoSync" type="checkbox">
          每 10 秒自动同步
        </label>
        <button type="button" :disabled="loading" @click="refreshOverview">刷新</button>
      </div>
    </header>
    <form class="waybill-search" @submit.prevent="openDetail(waybill)">
      <input v-model="waybill" type="search" aria-label="完整运单号" maxlength="64" placeholder="输入完整运单号" required />
      <button type="submit">查件</button>
    </form>
    <p v-if="loading" role="status">正在读取概览…</p>
    <p v-if="error" class="error" role="alert">刷新概览失败。{{ error }}</p>
    <template v-if="overview">
      <p class="muted" aria-live="polite">
        最近成功读取于 <time :datetime="overview.asOf">{{ stationTime.format(overview.asOf) }}</time>（北京时间）
      </p>
      <h2>待安排</h2>
      <div class="overview-metrics action-metrics">
        <button :class="{ attention: overview.pendingAreaCount > 0 }" type="button" @click="emit('open-parcels', { status: 'PENDING_AREA', scopeLabel: '待补分' })">
          待补分 <strong>{{ overview.pendingAreaCount }}</strong>
        </button>
        <button :class="{ attention: overview.unassignedCount > 0 }" type="button" @click="emit('open-parcels', { status: 'UNASSIGNED', scopeLabel: '待分配' })">
          待分配 <strong>{{ overview.unassignedCount }}</strong>
        </button>
        <button :class="{ attention: overview.onLeaveUncollectedCount > 0 }" type="button" @click="emit('open-parcels', { onLeaveUncollected: true })">
          请假未领 <strong>{{ overview.onLeaveUncollectedCount }}</strong>
        </button>
      </div>
      <h2>今日发生量 <small>{{ overview.businessDate }}</small></h2>
      <div class="overview-metrics">
        <button v-for="metric in overview.today" :key="metric.filter.activity" type="button"
          @click="emit('open-parcels', metric.filter)">
          {{ activityLabel(metric.filter.activity) }}
          <strong>{{ metric.count }}</strong>
        </button>
      </div>
      <details class="secondary-metrics">
        <summary>查看各状态数量</summary>
        <div class="overview-metrics">
          <button v-for="metric in overview.current" :key="metric.filter.displayState" type="button"
            @click="emit('open-parcels', metric.filter)">
            {{ displayMeta(metric.filter.displayState).label }}
            <strong>{{ metric.count }}</strong>
          </button>
        </div>
      </details>
    </template>

    <div class="overview-layout" :class="{ 'with-detail': overview && selectedWaybill }">
      <div v-if="overview" class="queue">
        <header class="overview-header">
          <h2>异常待办 <span v-if="overview.workQueue.length" class="badge badge--orange">{{ overview.workQueue.length }} 条近期记录</span></h2>
          <button type="button" class="inline-jump" @click="emit('open-view', 'problems')">处理问题件 →</button>
        </header>
        <p v-if="!overview.workQueue.length" class="muted">暂无返站或隔离待办。</p>
        <div v-else class="queue-scroll">
          <table>
            <thead>
              <tr>
                <th scope="col">运单号</th>
                <th scope="col">当前保管方</th>
                <th scope="col">最近动作</th>
                <th scope="col">距最近动作</th>
                <th scope="col">下一步</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in overview.workQueue" :key="item.waybillNo">
                <td><button type="button" class="waybill-button" @click="openDetail(item.waybillNo)">{{ item.waybillNo }}</button></td>
                <td>{{ holderLabel(item.holder) }}</td>
                <td>{{ eventTitle(item.lastEventType) }}</td>
                <td>{{ elapsedLabel(item.lastEventAt, overview.asOf) }}</td>
                <td>
                  <span>{{ nextAction[item.displayState] }}</span>
                  <button
                    v-if="item.displayState === 'QUARANTINED'"
                    type="button"
                    class="inline-jump"
                    @click="emit('open-view', 'inbound')"
                  >去入站核对 →</button>
                  <button
                    v-else
                    type="button"
                    class="inline-jump"
                    @click="emit('open-view', 'problems')"
                  >去问题件处理 →</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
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
    <template v-if="overview">
      <h2>配送安排</h2>
      <div class="queue-scroll">
        <table>
          <thead><tr>
            <th>配送员</th><th>片区</th><th>出勤</th>
            <th v-for="col in loadColumns" :key="col.key">{{ col.label }}</th>
          </tr></thead>
          <tbody>
            <tr v-for="worker in overview.workers" :key="worker.workerId">
              <th scope="row">{{ worker.name }}</th><td>{{ worker.areas || '—' }}</td>
              <td>{{ worker.onLeave ? '请假' : '在岗' }}</td>
              <td v-for="col in loadColumns" :key="col.key">
                <button type="button" class="waybill-button" :aria-label="worker.name + col.label + worker[col.key] + '票'"
                  @click="emit('open-parcels', { workerId: worker.workerId, workload: col.workload, scopeLabel: worker.name + ' · ' + col.label })">
                  {{ worker[col.key] }}
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>
  </section>
</template>

<style scoped>
.dispatch-overview { display: grid; gap: 10px; }
.dispatch-overview :is(h1, h2, h3, p) { margin: 0; }
.dispatch-overview h2 { font-size: 1.05rem; }
.dispatch-overview small { color: var(--c-muted); font-weight: 400; }
.overview-header, .waybill-search { display: flex; align-items: center; gap: 10px; }
.overview-header { justify-content: space-between; }
.header-tools { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.sync-toggle { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: var(--c-muted); cursor: pointer; }
.inline-jump { margin-left: 8px; font-size: 12px; padding: 2px 8px; }
.waybill-search input { width: min(100%, 22rem); flex: 0 1 22rem; }
.sync-toggle input { margin: 0; }
.secondary-metrics summary { cursor: pointer; font-size: 13px; color: var(--c-muted); padding: 4px 0; }
.secondary-metrics .overview-metrics { margin-top: 8px; }
.action-metrics button.attention { border-color: var(--c-orange-line); background: var(--c-orange-soft); color: var(--c-orange); }
.overview-metrics { display: flex; flex-wrap: wrap; gap: 8px; }
.overview-metrics button {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  min-width: 8rem; min-height: 36px; padding: 6px 10px; text-align: left;
}
.overview-metrics strong { font-size: 1.35rem; font-variant-numeric: tabular-nums; }
.overview-layout { display: grid; gap: 16px; align-items: start; }
.overview-layout.with-detail { grid-template-columns: minmax(0, 1fr) minmax(16rem, 20rem); }
.queue, .overview-detail { min-width: 0; display: grid; gap: 8px; }
.queue-scroll { overflow-x: auto; }
.queue-scroll table { width: 100%; border-collapse: collapse; }
.queue-scroll :is(th, td) { padding: 8px; border-bottom: 1px solid var(--c-hair); text-align: left; }
.waybill-button { font-variant-numeric: tabular-nums; min-height: 28px; padding: 3px 8px; }
.overview-detail {
  padding: 12px;
  max-height: 34rem;
  overflow-y: auto;
  border: 1px solid var(--c-hair);
  border-radius: var(--radius-sm);
  background: var(--c-surface);
}
.overview-detail time { display: block; }
@media (max-width: 920px) {
  .overview-layout.with-detail { grid-template-columns: 1fr; }
  .overview-detail { grid-row: 1; }
}
</style>
