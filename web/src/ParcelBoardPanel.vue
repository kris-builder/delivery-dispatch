<script setup lang="ts">
/** 运单对象工作台：状态桶 + 主表 + 侧滑详情。全部数据来自真实后端逐票查询，无演示造数。 */
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ApiError, requestJson } from './api'
import { createStationTime } from './stationTime'
import {
  BUCKETS, bucketOf, buildBuckets, eventTitle, filterRows, searchRows, sortRows, stageMeta,
  type BoardRow, type BucketKey,
} from './parcelBoard'

const props = withDefaults(defineProps<{ initialBucket?: BucketKey }>(), { initialBucket: 'all' })
const emit = defineEmits<{ (e: 'session-expired'): void }>()
const stationTime = createStationTime()

interface LookupResult {
  parcelId: string
  waybillNo: string
  status: string
  area: { id: string; name: string } | null
  events: { type: string; occurredAt: string }[]
}

const INBOUND_LABEL: Record<string, string> = {
  EXPECTED: '待入站',
  PENDING_AREA: '待分区',
  RECEIVED: '已入站',
  QUARANTINED: '隔离中',
  RETURNED_UPSTREAM: '已退回上游',
}

const rows = ref<BoardRow[]>([])
const loading = ref(true)
const error = ref('')
const bucket = ref<BucketKey>(props.initialBucket)
const detail = ref<LookupResult | null>(null)
const detailLoading = ref(false)
const query = ref('')
const sortDir = ref<'asc' | 'desc'>('desc')
const etaByParcel = ref<Record<string, string>>({})
const closeBtn = ref<HTMLButtonElement | null>(null)

// 宽屏详情为不遮罩的右侧栏（ShipStation 式），窄屏才回落底部 sheet
const narrowQuery = typeof matchMedia === 'function' ? matchMedia('(max-width: 920px)') : null
const narrow = ref(narrowQuery?.matches ?? false)
function syncNarrow() { narrow.value = narrowQuery?.matches ?? false }
narrowQuery?.addEventListener('change', syncNarrow)

const buckets = computed(() => buildBuckets(rows.value))
const visible = computed(() =>
  sortRows(searchRows(filterRows(rows.value, bucket.value), query.value), sortDir.value))

function toggleSort() {
  sortDir.value = sortDir.value === 'desc' ? 'asc' : 'desc'
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    const batches = await requestJson<{ id: string; sourceBatchNo: string }[]>('/staff/inbound-batches')
    if (!batches.length) {
      rows.value = []
      return
    }
    const detailBatch = await requestJson<{ expected: { waybillNo: string; street?: string; community?: string }[] }>(
      `/staff/inbound-batches/${batches[0].id}`)
    const ways = detailBatch.expected.map(item => item.waybillNo)
    const addressByWay = new Map(detailBatch.expected.map(item =>
      [item.waybillNo, [item.community, item.street].filter(Boolean).join('')]))
    const results: LookupResult[] = []
    // 限并发逐票查询，避免一次性打满后端
    for (let i = 0; i < ways.length; i += 4) {
      const chunk = ways.slice(i, i + 4)
      const settled = await Promise.all(chunk.map(way =>
        requestJson<LookupResult>(`/staff/parcels?waybillNo=${encodeURIComponent(way)}`)))
      results.push(...settled)
    }
    rows.value = results.map(result => {
      const last = result.events.at(-1)
      const key = bucketOf(result.status, last?.type)
      const meta = stageMeta(key)
      return {
        parcelId: result.parcelId,
        waybillNo: result.waybillNo,
        bucket: key,
        stageLabel: meta.label,
        tone: meta.tone,
        latestTitle: eventTitle(last?.type),
        latestAt: last?.occurredAt ?? null,
        areaName: result.area?.name ?? '待分区',
        inboundLabel: INBOUND_LABEL[result.status] ?? result.status,
        address: addressByWay.get(result.waybillNo) || '—',
      }
    })
    await loadEta(rows.value)
  } catch (reason) {
    if (reason instanceof ApiError && (reason.status === 401 || reason.status === 403)) {
      emit('session-expired')
      return
    }
    error.value = reason instanceof ApiError ? reason.message : '读取运单清单失败，请重试。'
  } finally {
    loading.value = false
  }
}

/** 派送中运单补 staff 侧 ETA（真实 /parcels/{id}/route-estimate），失败静默降级为 — */
async function loadEta(list: BoardRow[]) {
  const targets = list.filter(row => row.bucket === 'OUT_FOR_DELIVERY')
  const next: Record<string, string> = {}
  for (let i = 0; i < targets.length; i += 4) {
    const chunk = targets.slice(i, i + 4)
    const settled = await Promise.all(chunk.map(async row => {
      try {
        const est = await requestJson<{
          availabilityStatus?: string; etaFrom?: string | null; etaUntil?: string | null
        }>(`/parcels/${row.parcelId}/route-estimate`)
        if (est.availabilityStatus === 'AVAILABLE' && est.etaFrom && est.etaUntil) {
          return [row.parcelId, stationTime.formatRange(est.etaFrom, est.etaUntil)] as const
        }
        return [row.parcelId, '估时暂不可用'] as const
      } catch {
        return [row.parcelId, '—'] as const
      }
    }))
    for (const [id, label] of settled) next[id] = label
  }
  etaByParcel.value = next
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape' && (detail.value || detailLoading.value)) closeDetail()
}

watch(detail, async value => {
  if (value) {
    await nextTick()
    closeBtn.value?.focus()
  }
})

async function openDetail(row: BoardRow) {
  detailLoading.value = true
  detail.value = null
  try {
    detail.value = await requestJson<LookupResult>(
      `/staff/parcels?waybillNo=${encodeURIComponent(row.waybillNo)}`)
  } catch (reason) {
    if (reason instanceof ApiError && (reason.status === 401 || reason.status === 403)) {
      emit('session-expired')
      return
    }
    error.value = reason instanceof ApiError ? reason.message : '读取运单详情失败，请重试。'
  } finally {
    detailLoading.value = false
  }
}

function closeDetail() {
  detail.value = null
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown)
  load()
})
onUnmounted(() => {
  window.removeEventListener('keydown', onKeydown)
  narrowQuery?.removeEventListener('change', syncNarrow)
})
</script>

<template>
  <section class="panel board" aria-label="运单工作台">
    <header class="board-head">
      <div>
        <h2>运单</h2>
        <p class="muted">按状态桶处理当前批次运单，点击行查看完整轨迹</p>
      </div>
      <button type="button" :disabled="loading" @click="load">{{ loading ? '同步中…' : '刷新' }}</button>
    </header>

    <p v-if="error" class="error" role="alert">{{ error }}</p>

    <div class="board-toolbar">
      <input
        v-model="query"
        type="search"
        aria-label="搜索运单号或收件地址"
        placeholder="搜索运单号 / 收件地址…"
      />
      <span class="muted board-count">共 {{ rows.length }} 票 · 当前 {{ visible.length }} 票</span>
    </div>

    <div class="board-layout" :class="{ 'with-detail': detail || detailLoading }">
      <aside class="board-buckets" aria-label="运单状态桶">
        <button
          v-for="item in buckets"
          :key="item.key"
          type="button"
          :aria-current="bucket === item.key ? 'true' : undefined"
          @click="bucket = item.key"
        >
          <span>{{ item.label }}</span>
          <strong class="bucket-count">{{ item.count }}</strong>
        </button>
      </aside>

      <div class="board-table-wrap">
        <div v-if="loading" class="skeleton-stack" role="status" aria-label="正在读取运单">
          <div class="skeleton skeleton-line" v-for="n in 5" :key="n" />
        </div>
        <p v-else-if="!visible.length" class="empty-state">📭 该状态下暂无匹配的运单。</p>
        <table v-else class="board-table">
          <thead>
            <tr>
              <th scope="col">运单号</th>
              <th scope="col">收件地址</th>
              <th scope="col">状态</th>
              <th scope="col">最新进度</th>
              <th scope="col">预计送达</th>
              <th scope="col">片区</th>
              <th scope="col" :aria-sort="sortDir === 'desc' ? 'descending' : 'ascending'">
                <button type="button" class="th-sort" @click="toggleSort">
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
              @keydown.enter="openDetail(row)"
            >
              <td><code class="waybill-code" translate="no">{{ row.waybillNo }}</code></td>
              <td class="cell-addr" :title="row.address">{{ row.address }}</td>
              <td><span class="badge" :class="`badge--${row.tone}`">{{ row.stageLabel }}</span></td>
              <td>{{ row.latestTitle }}</td>
              <td class="cell-eta">{{ etaByParcel[row.parcelId] ?? '—' }}</td>
              <td>{{ row.areaName }}</td>
              <td>
                <time v-if="row.latestAt" :datetime="row.latestAt">{{ stationTime.format(row.latestAt) }}</time>
                <span v-else class="muted">—</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="detail || detailLoading" class="drawer-overlay" @click.self="closeDetail">
        <aside class="board-drawer" role="dialog" aria-label="运单详情" :aria-modal="narrow ? 'true' : 'false'">
          <header class="drawer-head">
            <strong translate="no">{{ detail?.waybillNo ?? '读取中…' }}</strong>
            <button type="button" ref="closeBtn" aria-label="关闭详情" @click="closeDetail">✕</button>
          </header>
          <div v-if="detailLoading" class="skeleton-stack" role="status">
            <div class="skeleton skeleton-line" v-for="n in 4" :key="n" />
          </div>
          <template v-else-if="detail">
            <p class="detail-meta">入站状态：{{ INBOUND_LABEL[detail.status] ?? detail.status }}</p>
            <p class="detail-meta">片区：{{ detail.area?.name ?? '待分区' }}</p>
            <p v-if="etaByParcel[detail.parcelId]" class="detail-meta">预计送达：{{ etaByParcel[detail.parcelId] }}</p>
            <h3 class="panel-title">物流详情</h3>
            <p v-if="!detail.events.length" class="empty-state">暂无可公开的履约进度。</p>
            <ol v-else class="v-timeline" aria-label="物流详情（北京时间）">
              <li v-for="(event, index) in [...detail.events].reverse()" :key="index" class="v-node"
                  :class="{ latest: index === 0, done: index > 0 }">
                <span class="v-dot" aria-hidden="true" />
                <div class="v-content">
                  <div class="v-head">
                    <strong>{{ eventTitle(event.type) }}</strong>
                    <span v-if="index === 0" class="badge badge--blue">最新</span>
                  </div>
                  <time :datetime="event.occurredAt">{{ stationTime.format(event.occurredAt) }}</time>
                </div>
              </li>
            </ol>
            <p class="tz-note">所有节点均按北京时间（UTC+08:00）展示。</p>
          </template>
        </aside>
      </div>
    </div>
  </section>
</template>

<style scoped>
/* 入场用 CSS animation：不依赖 rAF，后台标签恢复时也不会卡在 enter-from */
@keyframes board-fade { from { opacity: 0; } }
@keyframes board-slide { from { transform: translateY(24px); opacity: 0; } }
@media (prefers-reduced-motion: reduce) {
  .drawer-overlay, .board-drawer { animation: none; }
}
.board-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin: 10px 0; }
.board-toolbar input[type="search"] { flex: 0 1 320px; min-height: 36px; }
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
.board-layout { display: grid; grid-template-columns: 168px minmax(0, 1fr); gap: 14px; align-items: start; }
.board-layout.with-detail { grid-template-columns: 168px minmax(0, 1fr) 360px; }
/* 宽屏：详情作为第三列侧栏，不遮罩主表（ShipStation 式） */
.drawer-overlay { display: contents; }
.board-buckets { display: grid; gap: 4px; }
.board-buckets button {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-height: 36px;
  padding: 6px 10px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  font-size: 13px;
  text-align: left;
}
.board-buckets button[aria-current="true"] {
  border-color: var(--c-hair);
  background: var(--c-surface-2);
  font-weight: 600;
}
.bucket-count { font-variant-numeric: tabular-nums; color: var(--c-muted); }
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
.cell-addr { max-width: 220px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cell-eta { white-space: nowrap; font-variant-numeric: tabular-nums; }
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
@media (max-width: 920px) {
  .board-layout, .board-layout.with-detail { grid-template-columns: 1fr; }
  .board-buckets { grid-auto-flow: column; grid-auto-columns: max-content; overflow-x: auto; }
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
</style>