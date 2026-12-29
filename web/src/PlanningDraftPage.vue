<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import { createStationTime, formatShiftCode } from './stationTime'

type Session = { role: string; mustChangePassword: boolean }
type Batch = { id: string; sourceBatchNo: string; receivedCount: number }
type Shift = { shiftId: string; code: string; startsAt: string; endsAt: string }
type Item = {
  parcelId: string; waybillNo: string; parcelVersion: string
  proposedWorkerName: string | null; pendingReason: string | null
  hasAgreementSnapshot: boolean; released: boolean
}
type Group = { areaId: string | null; areaName: string | null; total: number; assigned: number; pending: number; items: Item[] }
type Worker = { id: string; displayName: string }
type Adjustment = {
  parcelId: string; waybillNo: string; planVersion: string; oldWorkerName: string | null
  newWorkerName: string | null; reason: string; changedByName: string; changedAt: string
}
type Draft = {
  id: string; version: string; createdBy: string; createdAt: string; evaluatedAt: string
  batchNumber: string; shiftId: string; total: number; assigned: number; pending: number; groups: Group[]
  adjustments: Adjustment[]
}
type Release = {
  releaseId: string; planVersion: string; publishedAt: string; validUntil: string
  items: { parcelId: string; waybillNo: string; authorizedWorkerName: string }[]
}
type ReleaseAttempt = {
  planId: string; key: string
  body: { expectedVersion: string; items: { parcelId: string; expectedParcelVersion: string }[] }
}
type DraftSummary = {
  id: string; batchNumber: string; status: string; version: string; createdAt: string
  total: number; assigned: number; pending: number
}

const time = createStationTime()
const verified = ref(false)
const ready = ref(false)
const busy = ref(false)
const error = ref('')
const status = ref('')
const batches = ref<Batch[]>([])
const shifts = ref<Shift[]>([])
const batchId = ref('')
const shiftId = ref('')
const at = ref(time.toInput(new Date().toISOString()))
const queriedAt = ref('')
const reopenId = ref('')
const recentDrafts = ref<DraftSummary[]>([])
const draft = ref<Draft | null>(null)
const workers = ref<Worker[]>([])
const selected = ref<string[]>([])
const supportWorkerId = ref('')
const reason = ref('')
const releaseAttempt = ref<ReleaseAttempt | null>(null)
const releaseResult = ref<Release | null>(null)
const editingDisabled = computed(() => busy.value || releaseAttempt.value !== null)
const releaseSelection = computed(() => {
  const items = draft.value?.groups.flatMap(group => group.items)
    .filter(item => selected.value.includes(item.parcelId)) ?? []
  return items.every(item => item.proposedWorkerName && !item.pendingReason && !item.released && item.hasAgreementSnapshot)
    ? items : []
})
const pendingLabels: Record<string, string> = {
  AREA_UNCONFIRMED: '片区待确认',
  NO_REGULAR_WORKER: '无常规责任人',
  REGULAR_WORKER_UNAVAILABLE: '责任人缺岗',
  DISPATCHER_HOLD: '调度留站',
}

async function run(action: () => Promise<void>) {
  busy.value = true
  error.value = ''
  status.value = ''
  try {
    await action()
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : '操作失败。'
  } finally {
    busy.value = false
  }
}

async function queryShifts() {
  shifts.value = []
  shiftId.value = ''
  queriedAt.value = ''
  const timestamp = time.fromInput(at.value)
  if (!timestamp) throw new Error('请输入有效的北京时间。')
  const found: Shift[] = []
  let page = 1
  for (;;) {
    const result = await requestJson<{ items: Shift[]; total: number }>(
      `/staff/delivery-plans/eligible-shifts?${new URLSearchParams({ at: timestamp, page: String(page), pageSize: '100' })}`,
    )
    found.push(...result.items)
    if (found.length >= result.total || result.items.length === 0) break
    page++
  }
  shifts.value = found
  shiftId.value = shifts.value[0]?.shiftId ?? ''
  queriedAt.value = timestamp
}

watch(at, () => {
  queriedAt.value = ''
  shifts.value = []
  shiftId.value = ''
})

watch(status, (message) => {
  if (message) {
    globalThis.window?.dispatchEvent?.(new CustomEvent('app-toast', { detail: { message, kind: 'success' } }))
  }
})

onMounted(() => run(async () => {
  const session = await requestJson<Session>('/auth/session')
  if (session.role !== 'NETWORK_DISPATCHER' || session.mustChangePassword) {
    throw new Error('请返回员工入口，使用已改密的网点调度账号登录。')
  }
  verified.value = true
  batches.value = await requestJson<Batch[]>('/staff/inbound-batches')
  batchId.value = batches.value[0]?.id ?? ''
  ready.value = true
  await queryShifts()
  recentDrafts.value = await requestJson<DraftSummary[]>('/staff/delivery-plans?limit=10')
}))

async function refreshRecent() {
  recentDrafts.value = await requestJson<DraftSummary[]>('/staff/delivery-plans?limit=10')
}

function openRecent(id: string) {
  reopenId.value = id
  return reopenDraft()
}

function createDraft() {
  return run(async () => {
    draft.value = null
    releaseResult.value = null
    const saved = await postJson<Draft>('/staff/delivery-plans', {
      batchId: batchId.value, shiftId: shiftId.value, at: queriedAt.value,
    })
    await showDraft(saved)
    status.value = '草案已保存。'
    await refreshRecent()
  })
}

function reopenDraft() {
  return run(async () => {
    await showDraft(await requestJson<Draft>(`/staff/delivery-plans/${encodeURIComponent(reopenId.value)}`))
    releaseResult.value = null
    status.value = '已重新读取保存的草案。'
    await refreshRecent()
  })
}

async function showDraft(saved: Draft) {
  draft.value = saved
  reopenId.value = saved.id
  selected.value = []
  supportWorkerId.value = ''
  reason.value = ''
  workers.value = []
  const found: Worker[] = []
  for (let page = 1; ; page++) {
    const result = await requestJson<{ items: Worker[]; total: number }>(
      `/staff/delivery-plans/${saved.id}/support-workers?page=${page}&pageSize=100`,
    )
    found.push(...result.items)
    if (found.length >= result.total || result.items.length === 0) break
  }
  workers.value = found
}

function toggleGroup(group: Group) {
  const ids = group.items.filter(item => !item.released).map(item => item.parcelId)
  if (ids.every(id => selected.value.includes(id))) {
    selected.value = selected.value.filter(id => !ids.includes(id))
  } else {
    selected.value = [...new Set([...selected.value, ...ids])]
  }
}

function publishSelected() {
  const current = draft.value
  if (!current || busy.value) return
  if (!releaseAttempt.value && releaseSelection.value.length) {
    releaseAttempt.value = {
      planId: current.id, key: crypto.randomUUID(),
      body: {
        expectedVersion: current.version,
        items: releaseSelection.value.map(item => ({
          parcelId: item.parcelId, expectedParcelVersion: item.parcelVersion,
        })),
      },
    }
  }
  const attempt = releaseAttempt.value
  if (!attempt) return
  return run(async () => {
    const path = `/staff/delivery-plans/${attempt.planId}`
    let result: Release
    try {
      result = await postJson<Release>(`${path}/releases`, attempt.body, {
        operationKey: attempt.key, signal: AbortSignal.timeout(8000),
      })
    } catch (failure) {
      if (failure instanceof ApiError && [400, 409].includes(failure.status)) {
        releaseAttempt.value = null
        throw failure
      }
      const detail = failure instanceof Error ? failure.message : ''
      throw new Error(`发布结果待确认，请重试原请求。 ${detail}`)
    }
    releaseAttempt.value = null
    releaseResult.value = result
    current.version = result.planVersion
    const releasedIds = new Set(result.items.map(item => item.parcelId))
    for (const item of current.groups.flatMap(group => group.items)) {
      if (releasedIds.has(item.parcelId)) item.released = true
    }
    selected.value = []
    try {
      await showDraft(await requestJson<Draft>(path, { signal: AbortSignal.timeout(8000) }))
    } catch (failure) {
      const detail = failure instanceof Error ? failure.message : ''
      error.value = `发布已确认，草案刷新失败。 ${detail}`
    }
  })
}

function assignSupport() {
  if (supportWorkerId.value) return submitAdjustment({ workerId: supportWorkerId.value })
}

function holdSelected() {
  return submitAdjustment({ action: 'HOLD' })
}

function submitAdjustment(action: { workerId: string } | { action: 'HOLD' }) {
  const current = draft.value
  if (!current || !selected.value.length || !reason.value.trim()) return
  const hold = 'action' in action
  return run(async () => {
    const csrf = await requestJson<{ headerName: string; token: string }>('/auth/csrf')
    const updated = await requestJson<Draft>(`/staff/delivery-plans/${current.id}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json', [csrf.headerName]: csrf.token },
      body: JSON.stringify({
        ...action, expectedVersion: current.version, parcelIds: selected.value, reason: reason.value,
      }),
    })
    if (updated.version === current.version) {
      status.value = hold ? '所选运单已留站。' : '所选运单的拟领件人已是该配送员。'
    } else {
      status.value = hold ? '留站已保存。' : '调整已保存。'
    }
    try {
      await showDraft(updated)
    } catch (failure) {
      error.value = failure instanceof Error ? `候选人刷新失败。 ${failure.message}` : '候选人刷新失败。'
    }
  })
}
</script>

<template>
  <a class="skip-link" href="#draft-main">跳到主要内容</a>
  <header class="draft-top">
    <div class="draft-top-inner">
      <div class="brand">
        <span class="brand-mark" aria-hidden="true">配</span>
        <div>
          <strong>江岸末端配送 · 配送草案</strong>
          <small>上门直派拟派与领件授权发布</small>
        </div>
      </div>
      <nav class="draft-nav">
        <a class="nav-pill" href="/">返回运营控制台</a>
        <a class="nav-pill" href="/recipient.html">收件人查件</a>
      </nav>
    </div>
  </header>
  <main id="draft-main" class="draft-main">
    <p v-if="status" class="panel status-banner" role="status">{{ status }}</p>
    <p v-if="error" class="panel error" role="alert">{{ error }}</p>

    <div class="draft-top-grid">
      <section v-if="ready" class="panel" aria-labelledby="create-title">
        <h2 id="create-title">保存草案</h2>
        <p v-if="!batches.length" class="empty-note">当前网点暂无入站批次。</p>
        <form @submit.prevent="createDraft">
          <label>入站批次
            <select v-model="batchId" :disabled="editingDisabled" required>
              <option v-for="batch in batches" :key="batch.id" :value="batch.id">
                {{ batch.sourceBatchNo }} · 已实收 {{ batch.receivedCount }} 票
              </option>
            </select>
          </label>
          <label>北京时间
            <input v-model="at" type="datetime-local" :disabled="editingDisabled" required>
          </label>
          <button type="button" :disabled="editingDisabled" @click="run(queryShifts)">查班次</button>
          <label>班次
            <select v-model="shiftId" :disabled="editingDisabled" required>
              <option v-for="shift in shifts" :key="shift.shiftId" :value="shift.shiftId">
                {{ formatShiftCode(shift.code) }} · {{ time.formatRange(shift.startsAt, shift.endsAt) }}
              </option>
            </select>
          </label>
          <button type="submit" :disabled="editingDisabled || !batchId || !shiftId || !queriedAt">生成并保存</button>
          <p v-if="queriedAt && !shifts.length" class="empty-note">该北京时间暂无有效班次。</p>
        </form>
      </section>

      <section v-if="verified" class="panel" aria-labelledby="reopen-title">
        <h2 id="reopen-title">最近草案</h2>
        <ul v-if="recentDrafts.length" class="recent-drafts">
          <li v-for="d in recentDrafts" :key="d.id">
            <button type="button" :disabled="editingDisabled" @click="openRecent(d.id)">
              <strong>#{{ d.id }} · {{ d.batchNumber }}</strong>
              <span class="muted">{{ time.format(d.createdAt) }} · 总 {{ d.total }} / 已拟派 {{ d.assigned }} / 待安排 {{ d.pending }}</span>
            </button>
          </li>
        </ul>
        <p v-else class="empty-note">本网点暂无保存的草案。</p>
        <details class="reopen-manual">
          <summary>按编号打开</summary>
          <form @submit.prevent="reopenDraft">
            <label>草案编号 <input v-model.trim="reopenId" inputmode="numeric" pattern="[1-9][0-9]*" placeholder="例如 1…" required></label>
            <button type="submit" :disabled="editingDisabled">查草案</button>
          </form>
        </details>
      </section>
    </div>

    <section v-if="draft" class="panel draft-detail" aria-labelledby="draft-title">
      <div class="draft-head">
        <div>
          <h2 id="draft-title">草案 #{{ draft.id }} · 版本 {{ draft.version }}</h2>
          <p class="muted">{{ draft.batchNumber }} · 班次 {{ draft.shiftId }} · 创建人账号 {{ draft.createdBy }}</p>
          <p class="muted">北京时间 {{ time.format(draft.createdAt) }} 创建 · 按 {{ time.format(draft.evaluatedAt) }} 的班次计算</p>
        </div>
      </div>

      <div class="metric-grid">
        <div class="metric blue">
          <span class="metric-label">草案总票数</span>
          <strong class="metric-value">{{ draft.total }}</strong>
        </div>
        <div class="metric green">
          <span class="metric-label">已拟派</span>
          <strong class="metric-value">{{ draft.assigned }}</strong>
        </div>
        <div class="metric orange">
          <span class="metric-label">待安排</span>
          <strong class="metric-value">{{ draft.pending }}</strong>
        </div>
      </div>

      <details v-for="group in draft.groups" :key="group.areaId ?? 'unconfirmed'" class="group-box" open>
        <summary>
          <strong>{{ group.areaName ?? '待分区' }}</strong>
          <span class="muted">总数 {{ group.total }} / 已拟派 {{ group.assigned }} / 待安排 {{ group.pending }}</span>
        </summary>
        <div class="group-actions">
          <button v-if="group.areaId && group.items.some(item => !item.released)" type="button" :disabled="editingDisabled" @click="toggleGroup(group)">
            {{ group.items.every(item => item.released || selected.includes(item.parcelId)) ? '取消整组选中' : '选中整组' }}
          </button>
        </div>
        <table>
          <thead><tr><th scope="col">选择</th><th scope="col">运单号</th><th scope="col">拟领件人</th><th scope="col">草案状态</th></tr></thead>
          <tbody><tr v-for="item in group.items" :key="item.parcelId">
            <td>
              <input v-if="group.areaId && !item.released" v-model="selected" type="checkbox" :value="item.parcelId"
                :aria-label="`选择运单 ${item.waybillNo}`" :disabled="editingDisabled">
            </td>
            <td><code>{{ item.waybillNo }}</code></td><td>{{ item.proposedWorkerName ?? '—' }}</td>
            <td v-if="item.released"><span class="badge badge--green">已发布</span></td>
            <td v-else-if="item.pendingReason"><span class="badge badge--orange">{{ pendingLabels[item.pendingReason] ?? item.pendingReason }}</span></td>
            <td v-else><span class="badge badge--blue">{{ item.hasAgreementSnapshot ? '已拟派' : '需重新生成草案后发布' }}</span></td>
          </tr></tbody>
        </table>
      </details>

      <div class="action-block">
        <h3>调整选中运单</h3>
        <form @submit.prevent="assignSupport">
          <label v-if="workers.length">当班配送员
            <select v-model="supportWorkerId" :disabled="editingDisabled">
              <option value="" disabled>请选择</option>
              <option v-for="worker in workers" :key="worker.id" :value="worker.id">{{ worker.displayName }}</option>
            </select>
          </label>
          <p v-else class="empty-note">该班次暂无在岗配送员。</p>
          <label>调整原因 <input v-model="reason" maxlength="500" :disabled="editingDisabled" placeholder="例如：东片区高峰支援…" required></label>
          <button v-if="workers.length" type="submit" :disabled="editingDisabled || !selected.length || !supportWorkerId || !reason.trim()">
            安排选中 {{ selected.length }} 票
          </button>
          <button type="button" :disabled="editingDisabled || !selected.length || !reason.trim()" @click="holdSelected">
            留站选中 {{ selected.length }} 票
          </button>
        </form>
      </div>

      <div class="action-block">
        <h3>发布领件授权</h3>
        <button type="button" class="primary" :disabled="busy || (!releaseAttempt && !releaseSelection.length)" @click="publishSelected">
          {{ releaseAttempt ? '重试原发布请求' : `确认发布选中 ${releaseSelection.length} 票` }}
        </button>
        <p v-if="selected.length && !releaseSelection.length" class="muted">请选择已拟派且具备约定快照的运单。</p>
        <div v-if="releaseResult" class="release-banner" role="status">
          <p><strong>发布单 #{{ releaseResult.releaseId }}</strong> · 草案版本 {{ releaseResult.planVersion }} · 北京时间 {{ time.format(releaseResult.publishedAt) }}</p>
          <p class="muted">授权截止于北京时间 {{ time.format(releaseResult.validUntil) }}</p>
          <ul><li v-for="item in releaseResult.items" :key="item.parcelId"><code>{{ item.waybillNo }}</code> · {{ item.authorizedWorkerName }}</li></ul>
        </div>
      </div>

      <template v-if="draft.adjustments.length">
        <h3>调整记录</h3>
        <table>
          <thead><tr><th scope="col">运单号</th><th scope="col">前后拟领件人</th><th scope="col">原因</th><th scope="col">操作人与时间（北京时间）</th></tr></thead>
          <tbody>
            <tr v-for="change in draft.adjustments" :key="`${change.planVersion}-${change.parcelId}`">
              <td><code>{{ change.waybillNo }}</code></td><td>{{ change.oldWorkerName ?? '待安排' }} → {{ change.newWorkerName ?? '调度留站' }}</td>
              <td>{{ change.reason }}</td><td>{{ change.changedByName }} · {{ time.format(change.changedAt) }}</td>
            </tr>
          </tbody>
        </table>
      </template>
    </section>
  </main>
</template>

<style scoped>
.draft-top { background: var(--c-nav); color: #f8fafc; border-bottom: 2px solid var(--c-brand); box-shadow: 0 2px 10px rgb(15 23 42 / 14%); }
.draft-top-inner {
  width: min(calc(100% - 32px), 1280px);
  margin: 0 auto;
  min-height: 64px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.brand { display: flex; align-items: center; gap: 12px; }
.brand-mark {
  width: 36px;
  height: 36px;
  border-radius: 6px;
  background: var(--c-brand);
  color: #fff;
  font-weight: 700;
  display: grid;
  place-items: center;
}
.brand small { display: block; font-size: 12px; color: #94a3b8; }
.draft-nav { display: flex; gap: 10px; flex-wrap: wrap; }
.nav-pill {
  padding: 6px 14px;
  border-radius: 4px;
  color: #e2e8f0;
  text-decoration: none;
  font-size: 14px;
  border: 1px solid rgb(255 255 255 / 18%);
}
.nav-pill:hover { background: rgb(255 255 255 / 12%); }
.draft-main {
  width: min(calc(100% - 32px), 1280px);
  margin: 24px auto 48px;
  display: grid;
  gap: 18px;
}
.draft-top-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.5fr) minmax(0, 0.8fr);
  gap: 18px;
  align-items: start;
}
@media (max-width: 820px) { .draft-top-grid { grid-template-columns: minmax(0, 1fr); } }
.draft-detail { display: grid; gap: 16px; }
.status-banner { border-left: 4px solid var(--c-green); color: var(--c-green); font-weight: 500; }
.muted { color: var(--c-muted); font-size: 13px; }
form { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 12px; }
label { display: grid; gap: 5px; font-size: 14px; font-weight: 500; flex: 1 1 180px; }
input[type='checkbox'] { width: 18px; min-height: 18px; }
.group-box {
  padding: 12px 14px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
}
.group-box summary { display: flex; align-items: center; justify-content: space-between; gap: 8px; cursor: pointer; }
.group-actions { margin: 10px 0 4px; }
.action-block { display: grid; gap: 10px; padding-top: 8px; border-top: 1px solid var(--c-border); }
.release-banner {
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  background: var(--c-green-soft);
  border: 1px solid var(--c-green-line);
  border-left: 3px solid var(--c-green);
  display: grid;
  gap: 6px;
}
.release-banner ul { list-style: none; margin: 0; padding: 0; display: grid; gap: 4px; font-size: 13px; }
.release-banner code { font-weight: 600; }
.recent-drafts { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.recent-drafts button {
  width: 100%; display: grid; gap: 2px; text-align: start; padding: 8px 12px;
  border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2);
  font: inherit; cursor: pointer;
}
.recent-drafts button:hover:not(:disabled) { border-color: var(--c-brand); }
.recent-drafts .muted { font-size: 12px; }
.reopen-manual { margin-top: 10px; }
.reopen-manual summary { cursor: pointer; font-size: 13px; color: var(--c-muted); }
.reopen-manual form { margin-top: 8px; }
</style>
