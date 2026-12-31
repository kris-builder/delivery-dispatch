<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ApiError, requestJson } from './api'
import SettlementLedgerPanel from './SettlementLedgerPanel.vue'
import StaffParcelDetail from './StaffParcelDetail.vue'
import { createStationTime } from './stationTime'
import {
  DISPLAY_STATES, displayMeta, eventTitle, holderLabel, listStaffParcels, reassignHomeParcels, sortRows,
  type BoardRow, type DisplayState, type ParcelActivity, type ParcelFilter, type ReassignResult,
} from './parcelBoard'

const props = defineProps<{ initialFilter?: ParcelFilter }>()
const emit = defineEmits<{ (e: 'session-expired'): void }>()
const stationTime = createStationTime()

const INBOUND_LABEL: Record<string, string> = {
  EXPECTED: '待入站',
  PENDING_AREA: '待分区',
  RECEIVED: '已入站',
  QUARANTINED: '隔离中',
  RETURNED_UPSTREAM: '已退回上游',
  DAMAGED_CLOSED: '已报损结案',
}

const rows = ref<BoardRow[]>([])
const loading = ref(true)
const error = ref('')
const filterError = ref('')
type StateSelection = DisplayState | 'all'
const bucket = ref<StateSelection>(props.initialFilter?.displayState ?? 'all')
const detail = ref<BoardRow | null>(null)
const detailView = ref<'tracking' | 'settlement'>('tracking')
const query = ref(props.initialFilter?.q ?? '')
const area = ref('')
const activity = ref<ParcelActivity | ''>(props.initialFilter?.activity ?? '')
const businessDate = ref(props.initialFilter?.businessDate ?? '')
const scope = ref<ParcelFilter | undefined>(props.initialFilter)
const onLeaveUncollected = ref(props.initialFilter?.onLeaveUncollected ?? false)
const filters = ref({ q: query.value, area: '', activity: activity.value, businessDate: businessDate.value, onLeaveUncollected: onLeaveUncollected.value })
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const sortDir = ref<'asc' | 'desc'>('desc')
const closeBtn = ref<HTMLButtonElement | null>(null)
const couriers = ref<{ id: string; displayName: string }[]>([])
const selectedIds = ref<Set<string>>(new Set())
const targetWorkerId = ref('')
const reassignReason = ref('')
const reassigning = ref(false)
const reassignError = ref('')
const reassignResult = ref<ReassignResult | null>(null)
let pending: AbortController | undefined

// 宽屏详情为不遮罩的右侧栏（ShipStation 式），窄屏才回落底部 sheet
const narrowQuery = typeof matchMedia === 'function' ? matchMedia('(max-width: 920px)') : null
const narrow = ref(narrowQuery?.matches ?? false)
function syncNarrow() { narrow.value = narrowQuery?.matches ?? false }
narrowQuery?.addEventListener('change', syncNarrow)

const buckets = computed<{ key: StateSelection; label: string }[]>(() => [
  { key: 'all', label: '全部' },
  ...DISPLAY_STATES.filter(state => state.key !== 'PENDING_STATION_RETURN' || bucket.value === state.key),
])
const visible = computed(() => sortRows(rows.value, sortDir.value))

function toggleSort() {
  sortDir.value = sortDir.value === 'desc' ? 'asc' : 'desc'
}

function applyFilters() {
  if (activity.value && !businessDate.value) {
    filterError.value = '请选择发生日期后再查询。'
    return
  }
  filterError.value = ''
  filters.value = {
    q: query.value, area: area.value, activity: activity.value,
    businessDate: businessDate.value, onLeaveUncollected: onLeaveUncollected.value,
  }
  void load(1)
}

function canReassign(row: BoardRow): boolean {
  return !!row.parcel.area && row.bucket === 'IN_STATION' && row.parcel.holder?.kind === 'NETWORK'
}

function toggleSelect(parcelId: string) {
  const next = new Set(selectedIds.value)
  if (next.has(parcelId)) next.delete(parcelId)
  else next.add(parcelId)
  selectedIds.value = next
}

function assigneeLabel(row: BoardRow): string {
  const assignee = row.parcel.assignee
  if (!assignee?.workerName) return '未分配'
  return assignee.onLeave ? `${assignee.workerName}（请假）` : assignee.workerName
}

async function loadCouriers() {
  try {
    const res = await requestJson<{ items: { id: string; displayName: string }[] }>('/staff/workers?page=1&pageSize=100')
    couriers.value = res.items
  } catch {
    // 非调度角色（如操作员）无权读取人员名册时静默隐藏改派栏
    couriers.value = []
  }
}

async function submitReassign() {
  if (loading.value || error.value || reassigning.value) return
  const items = rows.value
    .filter(r => canReassign(r) && selectedIds.value.has(r.parcelId))
    .map(r => ({
      parcelId: r.parcelId,
      expectedParcelVersion: r.parcel.parcelVersion ?? undefined,
    }))
  if (!items.length || !targetWorkerId.value || !reassignReason.value.trim()) {
    reassignError.value = '请先勾选待改派运单、选择目标配送员并填写原因。'
    return
  }
  reassigning.value = true
  reassignError.value = ''
  reassignResult.value = null
  try {
    reassignResult.value = await reassignHomeParcels(
      targetWorkerId.value, reassignReason.value.trim(), items, crypto.randomUUID(),
    )
    selectedIds.value = new Set()
    reassignReason.value = ''
    await load(page.value)
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) {
      emit('session-expired')
      return
    }
    reassignError.value = reason instanceof ApiError ? reason.message : '改派失败，请重试。'
  } finally {
    reassigning.value = false
  }
}

function selectState(state: StateSelection) {
  if (state === bucket.value) return
  bucket.value = state
  void load(1)
}

watch(() => props.initialFilter, initialFilter => {
  scope.value = initialFilter
  onLeaveUncollected.value = initialFilter?.onLeaveUncollected ?? false
  bucket.value = initialFilter?.displayState ?? 'all'
  query.value = initialFilter?.q ?? ''
  area.value = ''
  activity.value = initialFilter?.activity ?? ''
  businessDate.value = initialFilter?.businessDate ?? ''
  applyFilters()
})

async function load(targetPage = page.value) {
  selectedIds.value = new Set()
  rows.value = []
  pending?.abort()
  const request = new AbortController()
  pending = request
  loading.value = true
  error.value = ''
  closeDetail()
  try {
    const { q, area, activity, businessDate, onLeaveUncollected: leaveOnly } = filters.value
    const state = bucket.value
    const facts: ParcelFilter = activity ? { activity, businessDate } : {}
    const params = {
      ...facts, q, area, pageSize: pageSize.value,
      batchId: scope.value?.batchId, status: scope.value?.status,
      workerId: scope.value?.workerId, workload: scope.value?.workload,
      displayState: state === 'all' ? undefined : state,
      onLeaveUncollected: leaveOnly || undefined,
    }
    let result = await listStaffParcels({ ...params, page: targetPage }, request.signal)
    const lastPage = Math.max(1, Math.ceil(result.total / result.pageSize))
    if (result.page > lastPage) {
      result = await listStaffParcels({ ...params, page: lastPage }, request.signal)
    }
    if (request.signal.aborted) return
    page.value = result.page
    pageSize.value = result.pageSize
    total.value = result.total
    rows.value = result.items.map(parcel => {
      const last = parcel.events.at(-1)
      const meta = displayMeta(parcel.displayState)
      return {
        parcel,
        parcelId: parcel.parcelId,
        waybillNo: parcel.waybillNo,
        bucket: parcel.displayState,
        stageLabel: meta.label,
        tone: meta.tone,
        latestTitle: eventTitle(last?.type),
        latestAt: last?.occurredAt ?? null,
        areaName: parcel.area?.name ?? '待分区',
        inboundLabel: INBOUND_LABEL[parcel.status] ?? parcel.status,
        address: parcel.address || '—',
      }
    })
  } catch (reason) {
    if (request.signal.aborted) return
    rows.value = []
    total.value = 0
    page.value = targetPage
    if (reason instanceof ApiError && reason.status === 401) {
      emit('session-expired')
      return
    }
    error.value = reason instanceof ApiError ? reason.message : '读取运单清单失败，请重试。'
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && detail.value) closeDetail()
}

async function openDetail(row: BoardRow) {
  detailView.value = 'tracking'
  detail.value = row
  await nextTick()
  closeBtn.value?.focus()
}

function closeDetail() {
  detail.value = null
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown)
  load()
  void loadCouriers()
})
onUnmounted(() => {
  pending?.abort()
  window.removeEventListener('keydown', onKeydown)
  narrowQuery?.removeEventListener('change', syncNarrow)
})
</script>

<template>
  <section class="panel board" aria-label="运单工作台">
    <header class="board-head">
      <div>
        <h2>运单</h2>
        <p class="muted">点击运单查看收件信息、保管历史与凭证；勾选在站件可改派。</p>
      </div>
      <button type="button" :disabled="loading" @click="load()">{{ loading ? '同步中…' : '刷新' }}</button>
    </header>

    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <form class="board-toolbar" @submit.prevent="applyFilters">
      <input
        v-model="query"
        type="search"
        aria-label="搜索运单号或收件地址"
        placeholder="运单号 / 收件人 / 手机尾号 / 地址"
      />
      <select :value="bucket" aria-label="运单状态" @change="selectState(($event.target as HTMLSelectElement).value as StateSelection)">
        <option v-for="item in buckets" :key="item.key" :value="item.key">{{ item.label }}</option>
      </select>
      <label v-if="activity" class="business-date-filter">
        {{ activity === 'RECEIVED' ? '有效入站日期' : '实际签收日期' }}
        <input v-model="businessDate" type="date" aria-label="发生日期（北京时间）" required />
      </label>
      <button type="submit">搜索</button>
      <span v-if="!loading && !error" class="muted board-count">共 {{ total }} 票</span>
      <details class="extra-filters" :open="!!activity || !!area || onLeaveUncollected">
        <summary>其他筛选</summary>
        <div class="extra-filter-fields">
          <input v-model="area" aria-label="片区 ID 或名称" placeholder="片区名称或编号" />
          <select v-model="activity" aria-label="履约发生量">
            <option value="">全部日期</option>
            <option value="RECEIVED">有效入站</option>
            <option value="DELIVERED">实际签收</option>
          </select>
          <label class="leave-toggle">
            <input v-model="onLeaveUncollected" type="checkbox" @change="applyFilters" />
            仅看请假未领件
          </label>
        <button type="submit">应用筛选</button>
        </div>
      </details>
      <button v-if="scope?.scopeLabel" type="button" @click="scope = undefined; applyFilters()">
        {{ scope.scopeLabel }} ×
      </button>
    </form>
    <p v-if="filterError" role="alert" class="error">{{ filterError }}</p>

    <div v-if="couriers.length && selectedIds.size" class="reassign-bar" data-testid="reassign-bar">
      <span>已选 <strong>{{ selectedIds.size }}</strong> 票</span>
      <select v-model="targetWorkerId" aria-label="改派目标配送员" :disabled="reassigning">
        <option disabled value="">选择目标配送员</option>
        <option v-for="c in couriers" :key="c.id" :value="c.id">{{ c.displayName }}</option>
      </select>
      <input v-model="reassignReason" aria-label="改派原因" placeholder="改派原因" maxlength="500" :disabled="reassigning" />
      <button type="button" :disabled="loading || !!error || reassigning || !selectedIds.size || !targetWorkerId || !reassignReason.trim()" @click="submitReassign">
        {{ reassigning ? '改派中…' : '改派选中运单' }}
      </button>
    </div>
    <p v-if="reassignError" class="error" role="alert">{{ reassignError }}</p>
    <p v-if="reassignResult" role="status" data-testid="reassign-result">
      改派完成：成功 {{ reassignResult.reassignedCount }} 票，失败 {{ reassignResult.failedCount }} 票（目标：{{ reassignResult.targetWorkerName }}）。
      <span v-if="reassignResult.failed.length">
        失败明细：{{ reassignResult.failed.map(f => `${f.waybillNo ?? f.parcelId}(${f.message})`).join('；') }}
      </span>
    </p>

    <div class="board-layout" :class="{ 'with-detail': detail }">
      <div class="board-table-wrap">
        <div v-if="loading" class="skeleton-stack" role="status" aria-label="正在读取运单">
          <div class="skeleton skeleton-line" v-for="n in 5" :key="n" />
        </div>
        <p v-else-if="!error && !visible.length" class="empty-state">暂无符合筛选条件的运单。</p>
        <table v-else-if="!error" class="board-table">
          <thead>
            <tr>
              <th v-if="couriers.length" scope="col">选</th>
              <th scope="col">运单号</th>
              <th scope="col">状态</th>
              <th scope="col">片区 / 负责人</th>
              <th scope="col">当前保管方</th>
              <th scope="col" :aria-sort="sortDir === 'desc' ? 'descending' : 'ascending'">
                <button type="button" class="th-sort" title="排序当前页" @click="toggleSort">
                  更新时间<span aria-hidden="true">{{ sortDir === 'desc' ? ' ↓' : ' ↑' }}</span>
                </button>
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="row in visible"
              :key="row.parcelId"
              tabindex="0"
              :class="{ selected: detail?.parcelId === row.parcelId }"
              @click="openDetail(row)"
              @keydown.enter.prevent="openDetail(row)"
            >
              <td v-if="couriers.length" @click.stop>
                <label class="reassign-select">
                  <input
                    type="checkbox"
                    :disabled="!canReassign(row)"
                    :checked="selectedIds.has(row.parcelId)"
                    :aria-label="`选择运单 ${row.waybillNo}`"
                    @change="toggleSelect(row.parcelId)"
                  />
                </label>
              </td>
              <td><code class="waybill-code" translate="no">{{ row.waybillNo }}</code><small v-if="row.parcel.recipientName" class="row-note">{{ row.parcel.recipientName }}</small></td>
              <td><span class="badge" :class="`badge--${row.tone}`">{{ row.stageLabel }}</span></td>
              <td>{{ row.areaName }}<small class="row-note">{{ assigneeLabel(row) }}</small></td>
              <td>{{ holderLabel(row.parcel.holder) }}</td>
              <td>
                <time v-if="row.latestAt" :datetime="row.latestAt">{{ stationTime.format(row.latestAt) }}</time>
                <span v-else class="muted">—</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="detail" class="drawer-overlay" @click.self="closeDetail">
        <aside class="board-drawer" role="dialog" aria-label="运单详情" :aria-modal="narrow ? 'true' : 'false'">
          <header class="drawer-head">
            <strong translate="no">{{ detail.waybillNo }}</strong>
            <button type="button" ref="closeBtn" aria-label="关闭详情" @click="closeDetail">✕</button>
          </header>
          <div class="drawer-views" role="group" aria-label="运单详情内容">
            <button type="button" :aria-pressed="detailView === 'tracking'" @click="detailView = 'tracking'">履约详情</button>
            <button type="button" :aria-pressed="detailView === 'settlement'" @click="detailView = 'settlement'">派费流水</button>
          </div>
          <template v-if="detailView === 'tracking'">
            <StaffParcelDetail
              :key="detail.parcelId"
              :parcel="detail.parcel"
              :can-view-settlement="true"
              :hide-settlement-toggle="true"
              :active="detailView === 'tracking'"
              @session-expired="emit('session-expired')"
            />
          </template>
          <SettlementLedgerPanel v-else :key="detail.parcelId" :waybill-no="detail.waybillNo"
            @session-expired="emit('session-expired')" />
        </aside>
      </div>
    </div>
    <nav v-if="!error && (page > 1 || total > pageSize)" class="board-pagination" aria-label="运单分页">
      <button type="button" :disabled="loading || page <= 1" @click="load(page - 1)">上一页</button>
      <span>第 {{ page }} 页</span>
      <button type="button" :disabled="loading || page * pageSize >= total" @click="load(page + 1)">下一页</button>
    </nav>
  </section>
</template>

<style scoped>
/* 入场用 CSS animation：不依赖 rAF，后台标签恢复时也不会卡在 enter-from */
@keyframes board-fade { from { opacity: 0; } }
@keyframes board-slide { from { transform: translateY(24px); opacity: 0; } }
@media (prefers-reduced-motion: reduce) {
  .drawer-overlay, .board-drawer { animation: none; }
}
.board-toolbar, .board-pagination, .reassign-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; margin: 10px 0; }
.leave-toggle { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; }
.reassign-bar { padding: 8px 12px; border: 1px solid var(--c-hair); border-radius: var(--radius-sm); background: var(--c-surface-2); font-size: 13px; }
.reassign-bar select { width: auto; max-width: 100%; }
.reassign-bar input { flex: 1 1 180px; width: auto; min-width: 0; }
.board-pagination { justify-content: center; }
.board-toolbar input[type="search"] { flex: 0 1 320px; min-height: 36px; }
.business-date-filter { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; font-size: 13px; }
.business-date-filter input { width: auto; min-height: 36px; }
.reassign-select { display: inline-grid; place-items: center; vertical-align: middle; min-width: 36px; min-height: 36px; cursor: pointer; }
.reassign-select:has(input:disabled) { cursor: default; }
.board-toolbar select { width: auto; max-width: 100%; }
.extra-filters { flex: 1 1 100%; color: var(--c-muted); font-size: 13px; }
.extra-filters summary { cursor: pointer; }
.extra-filter-fields { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 8px; }
.extra-filter-fields input:not([type=checkbox]), .extra-filter-fields select { width: auto; max-width: 100%; }
.row-note { display: block; margin-top: 3px; color: var(--c-muted); font-size: 12px; }
.board-count { font-size: 12px; white-space: nowrap; }
.skeleton-stack { display: grid; gap: 6px; padding: 8px 0; }
.v-timeline { list-style: none; margin: 8px 0; padding: 0; display: grid; gap: 12px; }
.v-node { display: grid; grid-template-columns: 14px 1fr; gap: 10px; }
.v-dot {
  width: 10px;
  height: 10px;
  margin-top: 4px;
  border-radius: 50%;
  background: var(--c-hair);
  box-shadow: 0 0 0 3px var(--c-surface-2);
}
.v-node.latest .v-dot { background: var(--c-blue, #2563eb); }
.v-head { display: flex; align-items: center; gap: 8px; }
.v-content time { font-size: 12px; color: var(--c-muted); font-variant-numeric: tabular-nums; }
.tz-note { font-size: 12px; color: var(--c-muted); }
.board-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
.board-layout { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; align-items: start; }
.board-layout.with-detail { grid-template-columns: minmax(0, 1fr) minmax(300px, 360px); }
/* 宽屏：详情作为第三列侧栏，不遮罩主表（ShipStation 式） */
.drawer-overlay { display: contents; }
.board-table-wrap { min-width: 0; max-height: 560px; overflow: auto; }
.board-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.board-table th {
  position: sticky;
  top: 0;
  z-index: 1;
  padding: 8px 10px;
  border-bottom: 1px solid var(--c-hair);
  background: var(--c-surface);
  color: var(--c-muted);
  font-weight: 500;
  text-align: left;
  white-space: nowrap;
}
.th-sort { padding: 0; border: 0; background: none; font: inherit; color: inherit; cursor: pointer; }
.th-sort:hover { color: var(--c-brand-strong); }
.board-table td { padding: 9px 10px; border-bottom: 1px solid var(--c-hair); vertical-align: top; }
.board-table tbody tr { cursor: pointer; transition: background var(--motion-state, 200ms) ease-out; }
.board-table tbody tr:hover, .board-table tbody tr:focus-visible { background: var(--c-surface-2); }
.board-table tbody tr.selected { background: var(--c-blue-soft); }
.board-drawer {
  position: static;
  width: auto;
  max-height: 660px;
  padding: 16px;
  overflow-y: auto;
  overscroll-behavior: contain;
  background: var(--c-surface);
  border: 1px solid var(--c-hair);
  border-radius: var(--radius-sm);
  animation: board-fade var(--dur-enter, 240ms) var(--ease-out, ease-out);
}
.drawer-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 10px; }
.drawer-views { display: flex; gap: 8px; margin-bottom: 12px; }
.drawer-views button[aria-pressed="true"] {
  background: var(--c-blue-soft);
  color: var(--c-brand-strong);
  font-weight: 600;
}
@media (max-width: 920px) {
  .board-layout, .board-layout.with-detail { grid-template-columns: 1fr; }
  .drawer-overlay {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 40;
    background: rgb(15 23 42 / .32);
    animation: board-fade var(--dur-enter, 240ms) var(--ease-out, ease-out);
  }
  .board-drawer {
    position: fixed;
    inset: auto 0 0 0;
    width: 100%;
    max-height: 78vh;
    border: 0;
    border-top: 1px solid var(--c-hair);
    border-radius: 0;
    box-shadow: var(--shadow-2);
    animation: board-slide var(--dur-enter, 240ms) var(--ease-out, ease-out);
  }
}

/* Parcel workspace: one calm table surface, compact filter bar and an uncluttered detail pane. */
.board { display: grid; gap: 13px; min-width: 0; padding: 20px; border-radius: 10px; }
.board-head { align-items: center; }
.board-head h2 { font-size: 23px; margin-bottom: 3px; }
.board-head .muted { font-size: 13px; }
.board-toolbar { margin: 0; gap: 8px; padding: 12px; background: var(--c-surface-2); border: 1px solid var(--c-border); border-radius: 8px; }
.board-toolbar input[type="search"] { flex: 1 1 260px; min-width: 0; width: auto; max-width: 420px; }
.board-toolbar select, .board-toolbar button, .board-toolbar input:not([type=checkbox]) { min-height: 36px; }
.board-toolbar .board-count { margin-left: auto; }
.extra-filters { flex: 1 1 100%; padding-top: 6px; border-top: 1px solid var(--c-border); }
.extra-filters summary { font-size: 12px; }
.extra-filter-fields { margin-top: 10px; }
.board-layout { gap: 13px; }
.board-table-wrap { max-height: min(67vh, 660px); border: 1px solid var(--c-border); border-radius: 8px; }
.board-table { min-width: 620px; }
.board-table th { background: var(--c-surface-2); padding: 10px 11px; color: var(--c-muted); border-bottom: 1px solid var(--c-border); font-family: inherit; font-weight: 600; letter-spacing: 0; }
.board-table td { padding: 10px 11px; border-color: var(--c-border); vertical-align: middle; }
.board-table tr:last-child td { border-bottom: 0; }
.board-table th:first-child, .board-table td:first-child { padding-left: 9px; }
.board-table .waybill-code { color: var(--c-brand-strong); font-size: 13px; font-weight: 650; white-space: nowrap; }
.board-table time { color: var(--c-muted); font-size: 12px; font-variant-numeric: tabular-nums; }
.th-sort { min-height: 0; }
.board-table tbody tr.selected { box-shadow: inset 3px 0 var(--c-brand); }
.reassign-bar { margin: 0; }
.board-pagination { margin: 0; justify-content: flex-end; font-size: 13px; }
.board-pagination button { min-height: 34px; }
.board-drawer { border-radius: 9px; border-color: var(--c-border); max-height: min(75vh, 760px); }
@media (min-width: 921px) and (max-width: 1250px) {
  /* Medium screens retain a full table and an in-flow, nonmodal detail panel. */
  .board-layout.with-detail { grid-template-columns: 1fr; }
}
@media (max-width: 920px) {
  .drawer-overlay { display: block; position: fixed; inset: 0; z-index: 80; background: rgb(15 23 42 / .30); }
  .board-drawer { position: fixed; inset: 0 0 0 auto; width: min(100%, 440px); max-height: 100%; border-radius: 0; border: 0; box-shadow: var(--shadow-lg); }
}
@media (max-width: 600px) {
  .board { padding: 13px; gap: 11px; }
  .board-head h2 { font-size: 20px; }
  .board-toolbar { padding: 9px; }
  .board-toolbar input[type=search] { flex-basis: 100%; max-width: none; }
  .board-toolbar .board-count { margin-left: 0; }
  .board-table-wrap { max-height: 62vh; }
  .board-drawer { inset: auto 0 0; max-height: 86dvh; width: 100%; border-radius: 12px 12px 0 0; }
}

</style>
