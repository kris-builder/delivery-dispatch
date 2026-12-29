<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { requestJson } from './api'
import { batchesPath, useStationActions, type Batch, type Handover } from './stationApi'

const props = defineProps<{ role: 'operator' | 'leader' | 'dispatcher' }>()
const emit = defineEmits<{ 'session-expired': []; changed: []; 'pending-count': [count: number] }>()
const { busy, error, status, write, run } = useStationActions(() => emit('session-expired'))
const readOnly = props.role === 'dispatcher'
const base = batchesPath
const batches = ref<Batch[]>([])
const view = ref<Handover | null>(null)
const selected = ref('')
const phase = computed(() => props.role === 'leader' ? 'arrival' : 'load')
const returnScan = ref('')
const returnEvidence = ref('')
const returnId = ref('')
const scan = ref('')
const scanInput = ref<HTMLInputElement | null>(null)
const wrongOnly = ref(false)

type Outcome = 'RECEIVE' | 'DAMAGED' | 'MISSING' | 'WRONG' | 'RECEIVE_APPROVED'
type Line = { outcome: Outcome | ''; evidence: string; observedWaybillNo: string }
const marked = ref<string[]>([])
const checks = ref<Record<string, Line>>({})
const wrongScan = ref('')
const wrongEvidence = ref('')
const itemLabels = { PENDING_SEND: '待实发', SENT: '已实发', RECEIVED: '已实收', REJECTED: '验收差异', RETURNED: '已收回' }
const batchLabels = { PUBLISHED: '交接中', RECEIVED: '已实收', CLOSED: '已结清' }
const differenceLabels = { DAMAGED: '破损', MISSING: '缺件', WRONG: '错件' }
const returnLabels = { MISSING: '待查', RETURNED: '网点已收回', PENDING_RETURN: '待网点收回' }

const pending = computed(() => (view.value?.items ?? []).filter(item => item.status === 'PENDING_SEND'))
const sent = computed(() => (view.value?.items ?? []).filter(item => item.status === 'SENT'))
const returns = computed(() => (view.value?.differences ?? [])
  .filter(row => row.returnStatus === 'PENDING_RETURN'))
const active = computed(() => view.value?.batch.status === 'PUBLISHED')

function clearForm() {
  marked.value = []
  scan.value = ''
  const blank: Line = { outcome: '', evidence: '', observedWaybillNo: '' }
  checks.value = Object.fromEntries(sent.value.map(item => [item.id, { ...blank }]))
  wrongOnly.value = false
  wrongScan.value = ''
  wrongEvidence.value = ''
  returnScan.value = ''
  returnEvidence.value = ''
  returnId.value = ''
}

async function loadDetail(id: string) {
  view.value = await requestJson<Handover>(`${base}/${id}/handover`)
  selected.value = id
  clearForm()
}

function loadBatch(id: string) {
  return run(() => loadDetail(id))
}

function reload() {
  return run(async () => {
    const result = await requestJson<{ items: Batch[] }>(base)
    batches.value = result.items
    emit('pending-count', result.items.filter(b => b.status === 'PUBLISHED').length)
    if (selected.value) await loadDetail(selected.value)
  })
}

onMounted(reload)

function markScan() {
  const waybill = scan.value.trim()
  if (!pending.value.some(item => item.waybillNo === waybill)) {
    error.value = '该运单不在待实发清单。'
    scanInput.value?.select()
    return
  }
  if (!marked.value.includes(waybill)) marked.value.push(waybill)
  scan.value = ''
  error.value = ''
  scanInput.value?.focus()
}

function markNormal() {
  for (const item of sent.value) {
    if (!item.approvalId && !checks.value[item.id].outcome) checks.value[item.id].outcome = 'RECEIVE'
  }
}

function selections() {
  if (phase.value === 'load') return marked.value.map(waybillNo => ({ outcome: 'SEND', waybillNo }))
  const items = sent.value.flatMap(item => {
    const line = checks.value[item.id]
    if (wrongOnly.value || !line.outcome) return []
    return [{
      outcome: line.outcome,
      waybillNo: item.waybillNo,
      evidence: line.outcome === 'RECEIVE' ? undefined : line.evidence.trim(),
      observedWaybillNo: line.outcome === 'WRONG' ? line.observedWaybillNo.trim() : undefined,
      approvalId: line.outcome === 'RECEIVE_APPROVED' ? item.approvalId : undefined,
    }]
  })
  if (wrongOnly.value) {
    return [{ outcome: 'WRONG', observedWaybillNo: wrongScan.value.trim(), evidence: wrongEvidence.value.trim() }]
  }
  return items
}

function submit() {
  return run(async () => {
    const current = view.value
    if (!current) return
    const items = selections()
    if (!items.length) {
      error.value = '请先核对并勾选交接运单。'
      return
    }
    const path = `${base}/${current.batch.id}`
    const body = { expectedVersion: current.batch.version, items }
    view.value = await write<Handover>(`${path}/${phase.value === 'load' ? 'loads' : 'receipts'}`, body)
    clearForm()
    status.value = phase.value === 'load' ? '已登记装车实发。' : '已登记驿站验收。'
    emit('changed')
  })
}

function submitReturn() {
  return run(async () => {
    const current = view.value
    if (!current) return
    view.value = await write<Handover>(`${base}/${current.batch.id}/return-receipts`, {
      expectedVersion: current.batch.version,
      differenceId: returnId.value,
      waybillNo: returnScan.value.trim(),
      evidence: returnEvidence.value.trim(),
    })
    clearForm()
    status.value = '已登记网点扫码收回。'
  })
}

async function focusScan() {
  await nextTick()
  scanInput.value?.focus()
}

defineExpose({ loadBatch })
</script>

<template>
  <section class="panel transfer-stack" aria-label="驿站交接">
    <div class="transfer-row">
      <h2>驿站交接</h2>
      <button type="button" :disabled="busy" @click="reload">刷新批次</button>
    </div>
    <p v-if="!batches.length && !busy" class="muted">当前没有待交接批次。</p>
    <ul v-else class="transfer-list">
      <li v-for="batch in batches" :key="batch.id">
        <button type="button" :disabled="busy" :aria-pressed="selected === batch.id"
                @click="loadBatch(batch.id)">{{ batch.batchNo }} · {{ batch.targetName }}</button>
      </li>
    </ul>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <p v-if="status" role="status">{{ status }}</p>
    <template v-if="view">
      <div class="transfer-row">
        <h3>{{ view.batch.batchNo }} · {{ view.batch.targetName }}</h3>
        <span class="badge badge--blue">{{ batchLabels[view.batch.status] }}</span>
      </div>
      <p>应发 {{ view.items.length }} 件 · 实发 {{ view.items.filter(item => item.sentEventId).length }} 件 ·
        实收 {{ view.items.filter(item => item.status === 'RECEIVED').length }} 件 · 差异 {{ view.differences.length }} 条</p>
      <details>
        <summary>逐票清单</summary>
        <ul class="transfer-list">
          <li v-for="item in view.items" :key="item.id"><code>{{ item.waybillNo }}</code> · {{ itemLabels[item.status] }}</li>
        </ul>
      </details>
      <ul v-if="view.differences.length" class="transfer-list" aria-label="交接差异">
        <li v-for="row in view.differences" :key="row.id">
          <code>{{ row.observedWaybillNo ?? row.waybillNo }}</code> · {{ differenceLabels[row.type] }} ·
          {{ returnLabels[row.returnStatus] }} <span v-if="row.evidence">· {{ row.evidence }}</span>
        </li>
      </ul>

      <form v-if="active && !readOnly && ((phase === 'load' && pending.length)
               || (phase === 'arrival' && view.items.some(item => item.sentEventId)))"
            class="transfer-stack" @submit.prevent="submit">
        <h3>{{ phase === 'load' ? '装车交接' : '到站验收' }}</h3>
        <fieldset :disabled="busy">
          <template v-if="phase === 'load'">
            <label>装车扫码
              <input ref="scanInput" v-model="scan" maxlength="64" @keydown.enter.prevent="markScan">
            </label>
            <button type="button" @click="markScan">加入实发清单</button>
            <p>已选 {{ marked.length }} 件。请核对实物后勾选或扫码。</p>
            <label v-for="item in pending" :key="item.id" class="transfer-check">
              <input v-model="marked" type="checkbox" :value="item.waybillNo"> {{ item.waybillNo }}
            </label>
          </template>
          <template v-else>
            <label class="transfer-check">
              <input v-model="wrongOnly" type="checkbox"> 登记无对应应收运单的错件
            </label>
            <template v-if="wrongOnly">
              <label>实扫错件运单 <input v-model="wrongScan" maxlength="64" required></label>
              <label>错件凭证 <input v-model="wrongEvidence" maxlength="500" required></label>
            </template>
            <template v-else>
              <button v-if="sent.length" type="button" @click="markNormal">批量标记正常件</button>
              <div v-for="item in sent" :key="item.id" class="transfer-line">
                <label>{{ item.waybillNo }} 验收结果
                  <select v-model="checks[item.id].outcome">
                    <option value="">暂不处理</option>
                    <option v-if="!item.approvalId" value="RECEIVE">正常接收</option>
                    <option v-else value="RECEIVE_APPROVED">按批准记录当面验收</option>
                    <option value="DAMAGED">破损拒收</option>
                    <option value="MISSING">缺件</option>
                    <option value="WRONG">错件</option>
                  </select>
                </label>
                <p v-if="item.approvalId">按批准接收时请单独提交此件。原凭证 {{ item.priorEvidence }}</p>
                <label v-if="checks[item.id].outcome === 'WRONG'">{{ item.waybillNo }} 实扫运单
                  <input v-model="checks[item.id].observedWaybillNo" maxlength="64" required>
                </label>
                <label v-if="checks[item.id].outcome && checks[item.id].outcome !== 'RECEIVE'">{{ item.waybillNo }} 现场凭证
                  <input v-model="checks[item.id].evidence" maxlength="500" required>
                </label>
              </div>
            </template>
          </template>
          <button type="submit">{{ phase === 'load' ? '确认装车实发' : '提交驿站验收' }}</button>
        </fieldset>
      </form>

      <form v-if="returns.length && role === 'operator'" class="transfer-stack" @submit.prevent="submitReturn">
        <h3>转运退件收回</h3>
        <fieldset :disabled="busy">
          <label>待回交差异
            <select v-model="returnId" required>
              <option value="">选择差异</option>
              <option v-for="row in returns" :key="row.id" :value="row.id">
                {{ row.observedWaybillNo ?? row.waybillNo }} · {{ differenceLabels[row.type] }}
              </option>
            </select>
          </label>
          <label>回交实扫运单 <input v-model="returnScan" maxlength="64" required></label>
          <label>回交凭证 <input v-model="returnEvidence" maxlength="500" required></label>
          <button type="submit">扫码确认收回</button>
        </fieldset>
      </form>
    </template>
  </section>
</template>

<style scoped>
.muted { color: var(--c-muted); font-size: 13px; }
.transfer-list { padding-left: 0; list-style: none; }
.transfer-list li { font-size: 13px; }
.transfer-list li > button { width: 100%; text-align: left; font-family: var(--font-mono); font-size: 13px; }
.transfer-list code { font-weight: 600; }
details {
  padding: 10px 12px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
}
details summary { font-size: 14px; }
details[open] { display: grid; gap: 10px; }
.transfer-line { gap: 8px; }
.transfer-line label { font-size: 13px; }
legend { font-size: 13px; font-weight: 600; color: var(--c-muted); padding: 0; }
h3 { font-size: 15px; }
</style>