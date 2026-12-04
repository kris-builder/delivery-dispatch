<script setup lang="ts">
import { ref } from 'vue'

/** 演示态：风控驾驶舱异常工单池（对标圆通管理驾驶舱）。真实工单/DLQ 接口待 Stage 4/6 接入。 */
interface PoolRow {
  way: string
  trace: string
  type: string
  level: 'danger' | 'warn'
  age: string
  status: string
  steps: string[]
}

const rows: PoolRow[] = [
  { way: '000726080003', trace: 'TRC-8F21-0003', type: '虚假签收申诉', level: 'danger', age: '4h', status: '申诉中', steps: ['入站扫码', '分区东片区', '领件派送', '签收(争议)', '申诉受理'] },
  { way: '000726080008', trace: 'TRC-8F21-0008', type: '在途拦截', level: 'danger', age: '1h', status: '已拦截', steps: ['入站扫码', '分区西片区', '拦截指令下发', '分拣红屏拦下', '待返站'] },
  { way: '000726080006', trace: 'TRC-8F21-0006', type: '24h 滞留', level: 'warn', age: '26h', status: '待处理', steps: ['入站扫码', '分区东片区', '待派草案', '超时无新事件'] },
  { way: '000726080002', trace: 'TRC-8F21-0002', type: '二次投诉', level: 'warn', age: '9h', status: '待质检', steps: ['入站扫码', '派送中', '首诉工单', '二次投诉升级'] },
]

const selected = ref<PoolRow>(rows[0])
const drillLog = ref<string[]>([])
const detailOpen = ref(false)

function select(row: PoolRow) {
  selected.value = row
  detailOpen.value = true
}
function drill(kind: string) {
  const at = new Date().toLocaleTimeString('zh-CN', { hour12: false })
  drillLog.value = [`${at} ${kind} · ${selected.value.way}（演示触发，未触达后端）`, ...drillLog.value].slice(0, 4)
}
</script>

<template>
  <section class="panel pool" aria-label="异常工单池">
    <div class="pool-head">
      <h2>异常工单池</h2>
      <span class="badge badge--orange">演示数据 · 工单接口待接入</span>
    </div>
    <div class="pool-table-wrap">
      <table class="pool-table">
        <thead>
          <tr><th>运单 / TraceID</th><th>异常类型</th><th>时长</th><th>状态</th></tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.way" :class="{ active: selected.way === row.way, danger: row.level === 'danger' }" @click="select(row)">
            <td><span class="mono">{{ row.way }}</span><br><span class="mono trace">{{ row.trace }}</span></td>
            <td>{{ row.type }}</td>
            <td class="mono">{{ row.age }}</td>
            <td><span class="badge" :class="row.level === 'danger' ? 'badge--red' : 'badge--orange'">{{ row.status }}</span></td>
          </tr>
        </tbody>
      </table>
    </div>
    <details class="pool-detail-wrap" :open="detailOpen">
      <summary>状态机轨迹与演练 · <span class="mono">{{ selected.way }}</span></summary>
      <div class="pool-detail">
        <strong class="mono">{{ selected.way }}</strong>
        <ol class="pool-steps">
          <li v-for="(step, i) in selected.steps" :key="step" :class="{ last: i === selected.steps.length - 1 }">{{ step }}</li>
        </ol>
        <p class="muted pool-photo">送达拍照留痕：待签收拍照上传接口接入后展示缩略图</p>
        <div class="pool-actions">
          <button type="button" @click="drill('并发/乱序演练')">并发/乱序演练</button>
          <button type="button" @click="drill('DLQ 死信重放')">DLQ 死信重放</button>
        </div>
        <p v-for="line in drillLog" :key="line" class="muted pool-log" role="status">{{ line }}</p>
      </div>
    </details>
  </section>
</template>

<style scoped>
.pool { display: grid; gap: 10px; align-content: start; }
.pool-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.pool-head h2 { margin: 0; font-size: 16px; }
.pool-table-wrap { overflow-x: auto; }
.pool-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.pool-table th, .pool-table td { padding: 6px 8px; border-bottom: 1px solid var(--c-hair); text-align: left; vertical-align: top; }
.pool-table tbody tr { cursor: pointer; }
.pool-table tbody tr:hover { background: var(--c-surface-2); }
.pool-table tbody tr.active { background: var(--c-brand-soft); }
.pool-table tbody tr.danger td:first-child { box-shadow: inset 3px 0 0 var(--c-red); }
.mono { font-family: var(--font-mono); }
.trace { color: var(--c-muted); font-size: 12px; }
.pool-detail-wrap > summary { cursor: pointer; font-size: 13px; color: var(--c-muted); }
.pool-detail-wrap[open] > summary { margin-bottom: 8px; color: var(--c-brand-strong); }
.pool-detail { display: grid; gap: 8px; padding: 10px 12px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); }
.pool-steps { display: flex; flex-wrap: wrap; gap: 6px; margin: 0; padding: 0; list-style: none; counter-reset: step; }
.pool-steps li { counter-increment: step; padding: 3px 8px; border: 1px solid var(--c-border); border-radius: 999px; background: var(--c-surface); font-size: 12px; color: var(--c-muted); }
.pool-steps li::before { content: counter(step) ' '; color: var(--c-brand); font-weight: 600; }
.pool-steps li.last { border-color: var(--c-brand); color: var(--c-brand-strong); font-weight: 600; }
.pool-photo { margin: 0; font-size: 12px; }
.pool-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.pool-log { margin: 0; font-size: 12px; }
</style>