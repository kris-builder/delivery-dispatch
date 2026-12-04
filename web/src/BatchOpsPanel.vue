<script setup lang="ts">
import { computed, ref } from 'vue'
import { DEMO_WAYBILLS } from './demoData'

/**
 * 批量签收 / 批量问题件「演示骨架」。
 * 真实批量作业需要后端批量接口（一次事务多票、逐票幂等、部分失败回滚明细）。
 * 当前用本地合成待送清单演示「勾选 → 批量动作」的交互形态，不代表真实履约落库。
 */
interface BatchItem { waybillNo: string; address: string; status: '待送' | '已签收' | '问题件'; reason?: string }
const items = ref<BatchItem[]>(DEMO_WAYBILLS.slice(0, 4).map(w => ({ waybillNo: w.waybillNo, address: w.address, status: '待送' })))
const selected = ref<Set<string>>(new Set())
const problemReason = ref('RECIPIENT_UNREACHABLE')
const reasons = [
  { value: 'RECIPIENT_UNREACHABLE', label: '联系不上收件人' },
  { value: 'ACCESS_BLOCKED', label: '无法进入小区/楼栋' },
  { value: 'DAMAGED', label: '外箱破损拒收' },
]
const selectable = computed(() => items.value.filter(item => item.status === '待送'))
const allChecked = computed(() => selectable.value.length > 0 && selectable.value.every(item => selected.value.has(item.waybillNo)))
const selectedCount = computed(() => selectable.value.filter(item => selected.value.has(item.waybillNo)).length)

function toggle(no: string) {
  const next = new Set(selected.value)
  if (next.has(no)) next.delete(no); else next.add(no)
  selected.value = next
}
function toggleAll() {
  selected.value = allChecked.value ? new Set() : new Set(selectable.value.map(item => item.waybillNo))
}
function batchSign() {
  for (const item of items.value) if (selected.value.has(item.waybillNo) && item.status === '待送') item.status = '已签收'
  selected.value = new Set()
}
function batchProblem() {
  for (const item of items.value) if (selected.value.has(item.waybillNo) && item.status === '待送') { item.status = '问题件'; item.reason = problemReason.value }
  selected.value = new Set()
}
function reset() {
  items.value = DEMO_WAYBILLS.slice(0, 4).map(w => ({ waybillNo: w.waybillNo, address: w.address, status: '待送' }))
  selected.value = new Set()
}
</script>

<template>
  <section class="panel batch" aria-label="批量作业（演示）">
    <div class="batch-head">
      <strong>批量签收 / 批量问题件</strong>
      <span class="badge badge--violet">演示 · 待后端批量接口</span>
    </div>
    <label class="batch-all">
      <input type="checkbox" :checked="allChecked" :disabled="!selectable.length" @change="toggleAll">
      全选待送（{{ selectable.length }} 件）
    </label>
    <ul class="batch-list">
      <li v-for="item in items" :key="item.waybillNo">
        <input type="checkbox" :checked="selected.has(item.waybillNo)" :disabled="item.status !== '待送'"
               :aria-label="`选择 ${item.waybillNo}`" @change="toggle(item.waybillNo)">
        <div class="batch-info">
          <code>{{ item.waybillNo }}</code>
          <span class="batch-addr">{{ item.address }}</span>
        </div>
        <span class="badge" :class="item.status === '待送' ? 'badge--blue' : item.status === '已签收' ? 'badge--green' : 'badge--red'">
          {{ item.status }}{{ item.reason ? ' · ' + reasons.find(r => r.value === item.reason)?.label : '' }}
        </span>
      </li>
    </ul>
    <div class="batch-problem">
      <label>问题件原因
        <select v-model="problemReason">
          <option v-for="r in reasons" :key="r.value" :value="r.value">{{ r.label }}</option>
        </select>
      </label>
    </div>
    <div class="batch-actions">
      <button type="button" class="primary" :disabled="!selectedCount" @click="batchSign">批量签收（{{ selectedCount }}）</button>
      <button type="button" class="danger" :disabled="!selectedCount" @click="batchProblem">批量做问题件（{{ selectedCount }}）</button>
      <button type="button" @click="reset">重置演示</button>
    </div>
    <p class="batch-note">真实批量须一次事务多票、逐票幂等、部分失败返回明细；当前仅本地演示勾选与状态流转。</p>
  </section>
</template>

<style scoped>
.batch { display: grid; gap: 10px; border-top: 3px solid var(--c-brand); }
.batch-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.batch-all { display: flex; align-items: center; gap: 8px; font-size: 13px; font-weight: 600; }
.batch-all input, .batch-list input { width: auto; min-height: auto; }
.batch-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.batch-list li { display: flex; align-items: center; gap: 8px; padding: 8px 10px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); }
.batch-info { flex: 1; display: grid; gap: 2px; min-width: 0; }
.batch-info code { font-weight: 600; font-size: 13px; }
.batch-addr { font-size: 12px; color: var(--c-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.batch-problem label { display: grid; gap: 4px; font-size: 13px; }
.batch-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.batch-actions button { flex: 1 1 140px; }
.batch-problem select { width: 100%; }
.batch-actions .danger { color: var(--c-red-strong); border-color: var(--c-red-line); background: var(--c-red-soft); font-weight: 600; }
.batch-note { margin: 0; font-size: 12px; color: var(--c-muted); line-height: 1.5; }
</style>