<script setup lang="ts">
import { computed, reactive, ref, shallowRef, watch, watchEffect } from 'vue'
import { ApiError } from './api'
import { getLedger, getLedgerSummary, getReconcileDiffs, runSettlementReconcile, type LedgerFilters } from './settlementApi'

const props = withDefaults(defineProps<{ waybillNo?: string; canReconcile?: boolean; unitName?: string }>(), {
  canReconcile: false,
})
const emit = defineEmits<{ sessionExpired: [] }>()
const pageSize = 20
const draft = reactive({ waybillNo: '', workerId: '', startDate: '', endDate: '' })
const filters = shallowRef<LedgerFilters>({})
const ledgerPage = ref(1)
const diffDateDraft = ref('')
const diffFilters = shallowRef({ businessDate: '' })
const diffPage = ref(1)
const refreshToken = ref(0)
let expired = false

function beijingDateOffset(daysOffset: number): string {
  const shifted = new Date(Date.now() + (daysOffset * 24 + 8) * 3600 * 1000)
  return shifted.toISOString().slice(0, 10)
}

const beijingToday = computed(() => beijingDateOffset(0))
const reconcileDate = ref(beijingDateOffset(-1))
const reconcileAllowToday = ref(false)
const confirmCompensate = ref(false)
const reconcileBusy = ref(false)
const reconcileFeedback = ref('')
const reconcileError = ref('')
const isReconcilingToday = computed(() => reconcileDate.value === beijingToday.value)

async function executeReconcile(autoCompensate: boolean) {
  if (reconcileBusy.value || !reconcileDate.value) return
  if (autoCompensate && !confirmCompensate.value) {
    confirmCompensate.value = true
    reconcileError.value = ''
    return
  }
  if (isReconcilingToday.value && !reconcileAllowToday.value) {
    reconcileError.value = '所选日期为北京时间当日，请先勾选确认包含当日未完结业务日。'
    return
  }
  reconcileBusy.value = true
  reconcileError.value = ''
  reconcileFeedback.value = ''
  try {
    const res = await runSettlementReconcile({
      businessDate: reconcileDate.value,
      autoCompensate,
      allowToday: isReconcilingToday.value && reconcileAllowToday.value,
    })
    confirmCompensate.value = false
    reconcileFeedback.value = autoCompensate
      ? `人工对账补差完成（${res.businessDate}）：检出漏记 ${res.detected} 笔，补记流水 ${res.compensated} 笔。`
      : `差异核查完成（${res.businessDate}，未写入补记流水）：检出漏记 ${res.detected} 笔。`
    diffDateDraft.value = reconcileDate.value
    diffPage.value = 1
    diffFilters.value = { businessDate: reconcileDate.value }
    refreshToken.value++
  } catch (error: unknown) {
    if (error instanceof ApiError && error.status === 401) {
      if (!expired) {
        expired = true
        emit('sessionExpired')
      }
      reconcileError.value = '登录已失效，请重新登录。'
    } else {
      reconcileError.value = error instanceof ApiError ? error.message : '人工对账执行失败，请重试。'
    }
  } finally {
    reconcileBusy.value = false
  }
}

const labels: Record<string, string> = {
  DELIVERY_FEE: '每票派费',
  PENALTY_DEDUCTION: '扣减',
  APPEAL_REVERSAL: '申诉冲正',
  RECONCILE_COMPENSATION: '对账补记',
  MISSING_DELIVERY_FEE: '缺少派费流水',
  OPEN: '待处理',
  COMPENSATED: '已补记',
  IGNORED: '已关闭',
}
const name = (code: string) => labels[code] ?? code
const money = (amount: string, currency: string) => `${amount} ${currency}`

function applyLedgerFilters() {
  ledgerPage.value = 1
  filters.value = { ...draft, waybillNo: draft.waybillNo.trim(), workerId: draft.workerId.trim() }
}

function applyDiffDate() {
  diffPage.value = 1
  diffFilters.value = { businessDate: diffDateDraft.value }
}

function ledgerFilters(): LedgerFilters {
  return { ...filters.value, waybillNo: props.waybillNo ?? filters.value.waybillNo }
}

function useQuery<T>(load: (signal: AbortSignal) => Promise<T> | undefined) {
  const data = shallowRef<T | null>(null)
  const status = ref('')
  watchEffect(onCleanup => {
    const controller = new AbortController()
    onCleanup(() => controller.abort())
    data.value = null
    const request = load(controller.signal)
    if (!request) {
      status.value = ''
      return
    }
    status.value = '加载中…'
    request.then(result => {
      if (controller.signal.aborted) return
      data.value = result
      status.value = ''
    }).catch((error: unknown) => {
      if (controller.signal.aborted) return
      if (error instanceof ApiError && error.status === 401) {
        status.value = '登录已失效，请重新登录。'
        if (!expired) {
          expired = true
          emit('sessionExpired')
        }
      } else if (error instanceof ApiError && error.status === 403) {
        status.value = '当前账号无权查看。'
      } else {
        status.value = error instanceof ApiError ? `加载失败：${error.message}` : '加载失败，请重试。'
      }
    })
  })
  return { data, status }
}

watch(() => props.waybillNo, () => {
  ledgerPage.value = 1
}, { flush: 'sync' })
const { data: ledger, status: ledgerStatus } = useQuery(signal => {
  void refreshToken.value
  return getLedger(ledgerFilters(), ledgerPage.value, pageSize, signal)
})
const { data: summary, status: summaryStatus } = useQuery(signal => {
  void refreshToken.value
  return getLedgerSummary(ledgerFilters(), signal)
})
const { data: diffs, status: diffStatus } = useQuery(signal => {
  void refreshToken.value
  if (props.waybillNo !== undefined) return
  return getReconcileDiffs(diffFilters.value.businessDate, diffPage.value, pageSize, signal)
})
</script>

<template>
  <section class="panel settlement" aria-label="派费流水与对账">
    <h2 v-if="waybillNo === undefined">派费流水与对账</h2>
    <form v-if="waybillNo === undefined" class="settle-filters" @submit.prevent="applyLedgerFilters">
      <label>运单号<input v-model="draft.waybillNo" maxlength="64" placeholder="输入完整运单号" /></label>
      <label>配送员系统编号<input v-model="draft.workerId" inputmode="numeric" pattern="[0-9]+" /></label>
      <label>开始日期<input v-model="draft.startDate" type="date" /></label>
      <label>结束日期<input v-model="draft.endDate" type="date" /></label>
      <button type="submit">查询流水</button>
    </form>
    <p v-if="waybillNo === undefined" class="muted">
      业务日期按北京时间；仅统计每票派费流水与对账，不代表实发工资。日期留空时，按运单查全部历史，总览查当天。
    </p>

    <section aria-label="派费汇总">
      <h3>筛选范围汇总</h3>
      <p v-if="summaryStatus" role="status">{{ summaryStatus }}</p>
      <p v-else-if="summary && !summary.totals.length" role="status">筛选范围内暂无派费汇总。</p>
      <div v-else-if="summary" class="settle-metrics">
        <div class="settle-metric"><span>净额</span><strong>{{ money(summary.netAmount, summary.currency) }}</strong></div>
        <div v-for="total in summary.totals" :key="total.bizType" class="settle-metric">
          <span>{{ name(total.bizType) }} · {{ total.entries }} 笔</span>
          <strong>{{ money(total.amount, summary.currency) }}</strong>
        </div>
      </div>
    </section>

    <section aria-label="派费流水列表">
      <h3>派费流水</h3>
      <p v-if="ledgerStatus" role="status">{{ ledgerStatus }}</p>
      <template v-else-if="ledger">
        <p v-if="!ledger.items.length" role="status">筛选范围内暂无派费流水。</p>
        <ul v-else-if="waybillNo !== undefined" class="parcel-ledger">
          <li v-for="row in ledger.items" :key="row.id">
            <div class="parcel-entry-head">
              <strong>{{ name(row.bizType) }}</strong>
              <strong class="mono">{{ money(row.amount, row.currency) }}</strong>
            </div>
            <div class="muted">{{ row.businessDate }} · 配送员 {{ row.accountId }}</div>
            <div>流水 <code>{{ row.id }}</code></div>
            <div v-if="row.refLedgerId">原流水 <code>{{ row.refLedgerId }}</code></div>
            <div v-if="row.sourceEventId">来源事件 <code>{{ row.sourceEventId }}</code></div>
            <div v-if="row.remark">{{ row.remark }}</div>
          </li>
        </ul>
        <div v-else class="table-wrap">
          <table class="settle-table">
            <thead>
              <tr><th scope="col">业务日期</th><th scope="col">运单号</th><th scope="col">配送员系统编号</th>
                <th scope="col">流水类型</th><th scope="col">金额</th><th scope="col">核对记录</th></tr>
            </thead>
            <tbody>
              <tr v-for="row in ledger.items" :key="row.id">
                <td>{{ row.businessDate }}</td><td class="mono">{{ row.waybillNo }}</td><td>{{ row.accountId }}</td>
                <td>{{ name(row.bizType) }}</td><td class="mono">{{ money(row.amount, row.currency) }}</td>
                <td><details class="audit-record">
                  <summary>查看</summary>
                  <div>流水编号：<code>{{ row.id }}</code></div>
                  <div v-if="row.refLedgerId">原流水：<code>{{ row.refLedgerId }}</code></div>
                  <div v-if="row.sourceEventId">来源事件：<code>{{ row.sourceEventId }}</code></div>
                  <div v-if="row.remark">{{ row.remark }}</div>
                </details></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="ledger.total > 0 || ledgerPage > 1" class="settle-pages">
          <button type="button" :disabled="ledger.page <= 1" @click="ledgerPage--">上一页</button>
          <span>第 {{ ledger.page }} 页 · 共 {{ ledger.total }} 笔</span>
          <button type="button" :disabled="ledger.page * ledger.pageSize >= ledger.total" @click="ledgerPage++">下一页</button>
        </div>
      </template>
    </section>

    <section v-if="waybillNo === undefined" aria-label="对账差异">
      <h3>对账差异</h3>
      <form class="settle-filters" @submit.prevent="applyDiffDate">
        <label>对账业务日期<input v-model="diffDateDraft" type="date" /></label>
        <button type="submit">查询对账差异</button>
      </form>
      <p v-if="!diffFilters.businessDate" class="muted">日期留空时查询北京时间昨天。</p>
      <p v-if="diffStatus" role="status">{{ diffStatus }}</p>
      <template v-else-if="diffs">
        <p v-if="!diffs.items.length" role="status">所查业务日期暂无对账差异。</p>
        <div v-else class="table-wrap">
          <table class="settle-table">
            <thead>
              <tr><th scope="col">业务日期</th><th scope="col">运单号</th><th scope="col">配送员系统编号</th>
                <th scope="col">差异类型</th><th scope="col">应计</th><th scope="col">实计</th>
                <th scope="col">状态</th><th scope="col">补记记录</th></tr>
            </thead>
            <tbody>
              <tr v-for="row in diffs.items" :key="row.id">
                <td>{{ row.businessDate }}</td><td class="mono">{{ row.waybillNo }}</td><td>{{ row.accountId }}</td>
                <td>{{ name(row.diffType) }}</td><td class="mono">{{ money(row.expectedAmount, row.currency) }}</td>
                <td class="mono">{{ money(row.actualAmount, row.currency) }}</td><td>{{ name(row.status) }}</td>
                <td><details v-if="row.compensatedLedgerId" class="audit-record">
                  <summary>查看</summary><code>{{ row.compensatedLedgerId }}</code>
                </details><span v-else>—</span></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="diffs.total > 0 || diffPage > 1" class="settle-pages">
          <button type="button" :disabled="diffs.page <= 1" @click="diffPage--">上一页</button>
          <span>第 {{ diffs.page }} 页 · 共 {{ diffs.total }} 笔</span>
          <button type="button" :disabled="diffs.page * diffs.pageSize >= diffs.total" @click="diffPage++">下一页</button>
        </div>
      </template>

      <div v-if="canReconcile" class="reconcile-box" data-testid="manual-reconcile-panel">
        <h4>人工对账与漏记补差</h4>
        <p class="muted">
          作用网点：<strong>{{ unitName || '当前网点' }}</strong>。查询只核对差异；确认补差后才会追加缺失派费。
        </p>
        <div class="settle-filters">
          <label>
            对账日期（北京时间）
            <input v-model="reconcileDate" type="date" :disabled="reconcileBusy" @change="confirmCompensate = false" />
          </label>
          <button type="button" :disabled="reconcileBusy || !reconcileDate" @click="executeReconcile(false)">
            核查差异（不写补记）
          </button>
          <button type="button" class="danger-btn" :disabled="reconcileBusy || !reconcileDate" @click="confirmCompensate = true">
            准备执行漏记补差
          </button>
        </div>
        <label v-if="isReconcilingToday" class="today-confirm">
          <input v-model="reconcileAllowToday" type="checkbox" :disabled="reconcileBusy" />
          所选日期为北京时间当日，确认对当日已签收运单执行核查/补差（当日仍有在途运单）
        </label>
        <div v-if="confirmCompensate" class="confirm-box" role="alertdialog" aria-label="确认执行人工补差">
          <p>
            <strong>确认执行漏记补差：</strong>
            网点「{{ unitName || '当前网点' }}」 · 日期 <code>{{ reconcileDate }}</code> · 范围：该日全部已签收但缺派费运单。
            影响：仅追加对账补记流水，不改删历史记录。
          </p>
          <div class="confirm-actions">
            <button type="button" class="primary" :disabled="reconcileBusy || (isReconcilingToday && !reconcileAllowToday)"
              @click="executeReconcile(true)">
              {{ reconcileBusy ? '执行中…' : '确认执行补差' }}
            </button>
            <button type="button" :disabled="reconcileBusy" @click="confirmCompensate = false">取消</button>
          </div>
        </div>
        <p v-if="reconcileError" class="error" role="alert">{{ reconcileError }}</p>
        <p v-if="reconcileFeedback" class="ok-note" role="status">{{ reconcileFeedback }}</p>
      </div>
    </section>
  </section>
</template>

<style scoped>
.settlement { display: grid; gap: 14px; min-width: 0; border-top: 3px solid var(--c-brand); }
.settlement h2, .settlement h3 { margin: 0 0 8px; }
.muted { color: var(--c-muted); font-size: 13px; margin: 4px 0; }
.settle-filters, .settle-pages { display: flex; align-items: end; gap: 8px 12px; flex-wrap: wrap; }
.settle-filters label { display: grid; gap: 4px; min-width: 0; }
.settle-filters input { width: 100%; }
.settle-pages { align-items: center; margin-top: 8px; }
.settle-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; }
.settle-metric { display: grid; gap: 4px; padding: 12px 14px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); }
.settle-metric span { font-size: 12px; color: var(--c-muted); }
.settle-metric strong, .mono { font-family: var(--font-mono); }
.parcel-ledger { display: grid; gap: 8px; padding: 0; margin: 0; list-style: none; }
.parcel-ledger li { padding: 10px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); overflow-wrap: anywhere; }
.parcel-entry-head { display: flex; justify-content: space-between; gap: 6px 12px; flex-wrap: wrap; }
.table-wrap { overflow-x: auto; }
.audit-record summary { cursor: pointer; color: var(--c-brand-strong); }
.audit-record div { white-space: normal; overflow-wrap: anywhere; }
.settle-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.settle-table th, .settle-table td { padding: 8px 10px; text-align: left; border-bottom: 1px solid var(--c-border); white-space: nowrap; }
.settle-table th { font-size: 12px; color: var(--c-muted); font-weight: 600; background: var(--c-surface-2); }
.reconcile-box {
  margin-top: 12px;
  padding: 12px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
  display: grid;
  gap: 8px;
}
.reconcile-box h4 { margin: 0; font-size: 14px; }
.today-confirm { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--c-orange); }
.today-confirm input { width: auto; min-height: auto; }
.confirm-box {
  padding: 10px 12px;
  border: 1px solid var(--c-orange-line);
  border-left: 3px solid var(--c-orange);
  border-radius: var(--radius-sm);
  background: var(--c-orange-soft);
  display: grid;
  gap: 8px;
  font-size: 13px;
}
.confirm-box p { margin: 0; }
.confirm-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.danger-btn { color: var(--c-red-strong); border-color: var(--c-red-line); background: var(--c-red-soft); font-weight: 600; }
.ok-note { margin: 0; font-size: 13px; color: var(--c-green-strong); font-weight: 600; }

/* Business ledger shares the parcel board's visual density; audit detail remains available. */
.settlement { border-top: 1px solid var(--c-border); border-radius: 10px; gap: 16px; padding: 18px; container-type: inline-size; }
.settlement h2 { font-size: 19px; margin-bottom: 0; }
.settlement h3 { font-size: 15px; margin-bottom: 10px; }
.settlement > section { min-width: 0; }
.settlement > section + section { border-top: 1px solid var(--c-border); padding-top: 16px; }
.settlement > form.settle-filters { display: grid; grid-template-columns: repeat(4, minmax(100px, 1fr)) auto; gap: 10px; align-items: end; }
.settle-filters label { font-size: 12px; font-weight: 550; color: var(--c-muted); }
.settle-filters input, .settle-filters button { min-height: 36px; font-size: 13px; }
.settle-filters button { white-space: nowrap; }
.settle-metrics { grid-template-columns: repeat(auto-fit, minmax(125px, 1fr)); }
.settle-metric { padding: 13px; border-radius: 9px; background: var(--c-surface-2); }
.settle-metric strong { font-family: inherit; font-variant-numeric: tabular-nums; font-size: clamp(17px, 1.8vw, 25px); letter-spacing: -.02em; color: var(--c-text); overflow-wrap: anywhere; }
.settle-metric:first-child strong { color: var(--c-green-strong); }
.table-wrap { border: 1px solid var(--c-border); border-radius: 8px; }
.settle-table { font-size: 13px; min-width: 600px; }
.settle-table th { font-family: inherit; font-weight: 600; letter-spacing: 0; }
.settle-table th, .settle-table td { padding: 10px; }
.settle-table tbody tr:last-child td { border-bottom: 0; }
.reconcile-box { border-radius: 9px; padding: 13px; }
@container (max-width: 680px) {
  .settlement > form.settle-filters { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .settlement > form.settle-filters > button { grid-column: 1 / -1; }
}
@media (max-width: 600px) {
  .settlement { padding: 12px; gap: 12px; }
  .settle-filters input { min-width: 0; }
}

</style>
