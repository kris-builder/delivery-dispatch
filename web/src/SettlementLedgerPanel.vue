<script setup lang="ts">
import { computed, ref } from 'vue'

/**
 * 派费结算与红冲台账「演示态」。
 * 真实结算/罚款/申诉接口待后端 Stage 6 接入；当前为合成数据，用于展示运营控制台应有的结算可视形态。
 * 数据口径参考国内加盟制网点真实规则：派费约 0.8–1.2 元/票、二次投诉罚 200、虚假签收罚 50、
 * 申诉手续费 10 元/笔（不成功不退）、申诉成功红冲返还、当月扣罚不超过应发工资 20% 硬上限。
 */
type Kind = 'income' | 'deduction' | 'reversal'
interface LedgerRow { date: string; ref: string; subject: string; kind: Kind; amount: number; status: string; tone: string }

const rows: LedgerRow[] = [
  { date: '12-01', ref: '000726080001', subject: '派费 · 送货上门', kind: 'income', amount: 1.20, status: '已结算', tone: 'green' },
  { date: '12-01', ref: '000726080002', subject: '派费 · 送货上门', kind: 'income', amount: 1.20, status: '待结算', tone: 'orange' },
  { date: '12-02', ref: 'SORT-2026-1202', subject: '分拣计件 · 32 票', kind: 'income', amount: 9.60, status: '已结算', tone: 'green' },
  { date: '12-03', ref: '000726080005', subject: '派费 · 驿站自取', kind: 'income', amount: 0.80, status: '待结算', tone: 'orange' },
  { date: '12-02', ref: 'CS-2026-1188', subject: '二次投诉罚款', kind: 'deduction', amount: -200.00, status: '已扣减', tone: 'red' },
  { date: '12-03', ref: '000726080003', subject: '虚假签收罚款', kind: 'deduction', amount: -50.00, status: '申诉中', tone: 'violet' },
  { date: '12-03', ref: '000726080004', subject: '超时未签罚款', kind: 'deduction', amount: -10.00, status: '已扣减', tone: 'red' },
  { date: '12-04', ref: 'AP-2026-0412', subject: '申诉成功红冲 · 虚假签收', kind: 'reversal', amount: 50.00, status: '已红冲', tone: 'blue' },
  { date: '12-04', ref: 'AP-2026-0413', subject: '申诉手续费（不退）', kind: 'deduction', amount: -10.00, status: '已扣减', tone: 'red' },
]

const tabs = [
  { key: 'all', label: '全部' },
  { key: 'income', label: '收入' },
  { key: 'deduction', label: '扣减' },
  { key: 'reversal', label: '红冲' },
] as const
const active = ref<'all' | Kind>('all')
const filtered = computed(() => active.value === 'all' ? rows : rows.filter(row => row.kind === active.value))

const sum = (kind: Kind) => rows.filter(row => row.kind === kind).reduce((total, row) => total + row.amount, 0)
const income = computed(() => sum('income'))
const deduction = computed(() => sum('deduction'))
const reversal = computed(() => sum('reversal'))
const net = computed(() => income.value + deduction.value + reversal.value)
const money = (value: number) => `${value >= 0 ? '+' : '−'}¥${Math.abs(value).toFixed(2)}`

// 共配品牌占比（演示）：多品牌共配是末端网点真实经营形态
const brands = [
  { name: '中通', share: 32, color: '#2563eb' },
  { name: '圆通', share: 24, color: '#7c3aed' },
  { name: '韵达', share: 18, color: '#0891b2' },
  { name: '申通', share: 14, color: '#ea580c' },
  { name: '极兔', share: 12, color: '#dc2626' },
]
</script>

<template>
  <section class="panel settlement" aria-label="派费结算与红冲台账（演示）">
    <div class="settle-head">
      <div>
        <h2>派费结算与红冲台账</h2>
        <p class="muted">2026 年 12 月 · 网点经营收支一目了然，扣罚可申诉、红冲可追溯</p>
      </div>
      <span class="badge badge--violet">演示数据 · 结算接口待 Stage 6 接入</span>
    </div>

    <div class="settle-metrics">
      <div class="settle-metric green">
        <span>本月派费收入</span>
        <strong>{{ money(income) }}</strong>
      </div>
      <div class="settle-metric red">
        <span>罚款扣减</span>
        <strong>{{ money(deduction) }}</strong>
      </div>
      <div class="settle-metric blue">
        <span>申诉红冲</span>
        <strong>{{ money(reversal) }}</strong>
      </div>
      <div class="settle-metric ink">
        <span>应结净额</span>
        <strong>{{ money(net) }}</strong>
      </div>
    </div>

    <p class="settle-rule">合规底线：当月扣罚合计不超过应发工资 20%；不得仅以用户投诉作为处罚唯一依据，误判可申诉澄清免责。</p>

    <div class="settle-tabs" role="tablist" aria-label="台账筛选">
      <button v-for="tab in tabs" :key="tab.key" type="button" role="tab"
              :aria-selected="active === tab.key" :aria-pressed="active === tab.key"
              @click="active = tab.key">{{ tab.label }}</button>
    </div>

    <div class="table-wrap">
      <table class="settle-table">
        <thead>
          <tr><th>日期</th><th>运单 / 工单</th><th>科目</th><th class="num">金额</th><th>状态</th></tr>
        </thead>
        <tbody>
          <tr v-for="row in filtered" :key="row.ref + row.subject">
            <td class="mono">{{ row.date }}</td>
            <td class="mono ref">{{ row.ref }}</td>
            <td>{{ row.subject }}</td>
            <td class="num mono" :class="row.amount >= 0 ? (row.kind === 'reversal' ? 'amt-blue' : 'amt-green') : 'amt-red'">
              {{ money(row.amount) }}
            </td>
            <td><span class="badge" :class="`badge--${row.tone}`">{{ row.status }}</span></td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="brand-block">
      <div class="brand-head">
        <strong>共配品牌占比</strong>
        <span class="muted">演示 · 多品牌共配摊薄单票成本</span>
      </div>
      <div class="brand-bar" aria-hidden="true">
        <span v-for="brand in brands" :key="brand.name" :style="{ width: `${brand.share}%`, background: brand.color }" />
      </div>
      <ul class="brand-legend">
        <li v-for="brand in brands" :key="brand.name">
          <i :style="{ background: brand.color }" />{{ brand.name }} {{ brand.share }}%
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.settlement { display: grid; gap: 14px; border-top: 3px solid var(--c-brand); }
.settle-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.settle-head h2 { margin: 0 0 4px; }
.muted { color: var(--c-muted); font-size: 13px; margin: 0; }
.settle-metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 10px; }
.settle-metric { display: grid; gap: 4px; padding: 12px 14px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); }
.settle-metric span { font-size: 12px; color: var(--c-muted); }
.settle-metric strong { font-family: var(--font-mono); font-size: 20px; }
.settle-metric.green strong { color: var(--c-green-strong); }
.settle-metric.red strong { color: var(--c-red-strong); }
.settle-metric.blue strong { color: var(--c-brand-strong); }
.settle-metric.ink { background: var(--c-nav); border-color: var(--c-nav); }
.settle-metric.ink span { color: #94a3b8; }
.settle-metric.ink strong { color: #fff; }
.settle-rule { margin: 0; padding: 8px 12px; border-left: 3px solid var(--c-orange); background: var(--c-orange-soft); border-radius: var(--radius-sm); font-size: 12px; color: var(--c-text); line-height: 1.6; }
.settle-tabs { display: flex; gap: 6px; flex-wrap: wrap; }
.settle-tabs button { min-height: 34px; padding: 4px 14px; font-size: 13px; }
.settle-tabs button[aria-pressed='true'] { color: var(--c-brand-strong); background: var(--c-brand-soft); border-color: var(--c-blue-line); font-weight: 600; }
.table-wrap { overflow-x: auto; }
.settle-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.settle-table th, .settle-table td { padding: 8px 10px; text-align: left; border-bottom: 1px solid var(--c-border); white-space: nowrap; }
.settle-table th { font-size: 12px; color: var(--c-muted); font-weight: 600; background: var(--c-surface-2); }
.settle-table .num { text-align: right; }
.mono { font-family: var(--font-mono); }
.ref { font-weight: 600; letter-spacing: .02em; }
.amt-green { color: var(--c-green-strong); font-weight: 600; }
.amt-red { color: var(--c-red-strong); font-weight: 600; }
.amt-blue { color: var(--c-brand-strong); font-weight: 600; }
.brand-block { display: grid; gap: 8px; }
.brand-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.brand-bar { display: flex; height: 12px; border-radius: 999px; overflow: hidden; }
.brand-legend { display: flex; gap: 14px; flex-wrap: wrap; list-style: none; margin: 0; padding: 0; font-size: 12px; color: var(--c-muted); }
.brand-legend li { display: flex; align-items: center; gap: 5px; }
.brand-legend i { width: 10px; height: 10px; border-radius: 2px; }
</style>