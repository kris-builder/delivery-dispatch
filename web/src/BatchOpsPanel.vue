<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import { failureReasons, type ScanRejection } from './batchScanApi'

const props = defineProps<{ revision: number }>()
const emit = defineEmits<{ committed: []; sessionExpired: [] }>()
interface Item { parcelId: string; waybillNo: string; homeAddress: string; stage: string }
type Operation = 'signoffs' | 'failures'
interface Submission {
  operation: Operation
  items: { parcelId: string; waybillNo: string; clientEventId: string; reasonCode?: string }[]
}

const items = ref<Item[]>([])
const selected = ref(new Set<string>())
const reasonCode = ref<string>(failureReasons[0].value)
const submission = ref<Submission | null>(null)
const busy = ref(false)
const loading = ref(false)
const error = ref('')
const status = ref('')
const failed = ref<{ waybillNo?: string; message: string }[]>([])
const allChecked = computed(() => items.value.length > 0 && items.value.every(item => selected.value.has(item.parcelId)))

async function refresh() {
  if (loading.value) return
  loading.value = true
  try {
    const { trip } = await requestJson<{ trip: { items: Item[] } | null }>('/staff/me/delivery-trips/current')
    items.value = (trip?.items ?? []).filter(item => item.stage === 'OUT_FOR_DELIVERY').slice(0, 100)
    selected.value = new Set(items.value.filter(item => selected.value.has(item.parcelId)).map(item => item.parcelId))
  } catch (reason) {
    handleError(reason)
  } finally {
    loading.value = false
  }
}

function handleError(reason: unknown) {
  if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
  error.value = reason instanceof Error ? reason.message : '请求失败，请重试。'
}

async function submit(operation: Operation) {
  if (busy.value || loading.value) return
  if (!submission.value) {
    const picked = items.value.filter(item => selected.value.has(item.parcelId))
    if (!picked.length) return
    submission.value = {
      operation,
      items: picked.map(item => ({ parcelId: item.parcelId, waybillNo: item.waybillNo,
        clientEventId: crypto.randomUUID(), reasonCode: operation === 'failures' ? reasonCode.value : undefined })),
    }
  }
  const current = submission.value
  busy.value = true
  error.value = ''
  status.value = ''
  try {
    const result = await postJson<{ succeeded: string[]; failed: ScanRejection[] }>(
      `/staff/delivery-${current.operation}/batch`, {
        items: current.items.map(({ parcelId, clientEventId, reasonCode }) => ({
          parcelId, clientEventId, reasonCode, signType: current.operation === 'signoffs' ? 'SELF' : undefined,
        })),
      },
    )
    const waybills = new Map(current.items.map(item => [item.clientEventId, item.waybillNo]))
    failed.value = result.failed.map(item => ({ waybillNo: waybills.get(item.clientEventId), message: item.message }))
    status.value = `成功 ${result.succeeded.length} 件，失败 ${result.failed.length} 件。`
    selected.value = new Set()
    submission.value = null
    if (result.succeeded.length) emit('committed')
    await refresh()
  } catch (reason) {
    handleError(reason)
  } finally {
    busy.value = false
  }
}

onMounted(refresh)
watch(() => props.revision, refresh)
</script>

<template>
  <section class="panel batch" aria-label="批量作业">
    <div class="batch-head">
      <strong>批量本人签收 / 批量问题件</strong>
      <p>仅勾选已交给本人并确认签收的运单。家人或门卫代收请逐票登记。</p>
      <button type="button" :disabled="busy || loading || !!submission" @click="refresh">刷新待送件</button>
    </div>
    <label class="batch-all">
      <input type="checkbox" :checked="allChecked" :disabled="!items.length || busy || loading || !!submission"
        @change="selected = allChecked ? new Set() : new Set(items.map(item => item.parcelId))">
      全选待送（{{ items.length }} 件）
    </label>
    <ul class="batch-list">
      <li v-for="item in items" :key="item.parcelId">
        <input v-model="selected" type="checkbox" :value="item.parcelId" :disabled="busy || loading || !!submission"
          :aria-label="`选择 ${item.waybillNo}`">
        <div class="batch-info">
          <code>{{ item.waybillNo }}</code>
          <span class="batch-addr">{{ item.homeAddress }}</span>
        </div>
      </li>
    </ul>
    <div class="batch-problem">
      <label>问题件原因
        <select v-model="reasonCode" :disabled="busy || !!submission">
          <option v-for="choice in failureReasons" :key="choice.value" :value="choice.value">{{ choice.label }}</option>
        </select>
      </label>
    </div>
    <div class="batch-actions">
      <button v-if="submission" type="button" class="primary" :disabled="busy || loading"
        @click="submit(submission.operation)">重试原批次</button>
      <template v-else>
        <button type="button" class="primary" :disabled="!selected.size || busy || loading"
          @click="submit('signoffs')">批量本人签收（{{ selected.size }}）</button>
        <button type="button" class="danger" :disabled="!selected.size || busy || loading"
          @click="submit('failures')">批量做问题件（{{ selected.size }}）</button>
      </template>
    </div>
    <p v-if="status" role="status">{{ status }}</p>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <ul v-if="failed.length">
      <li v-for="item in failed" :key="item.waybillNo">{{ item.waybillNo }} · {{ item.message }}</li>
    </ul>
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
</style>
