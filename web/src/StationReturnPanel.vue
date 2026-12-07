<script setup lang="ts">
import { nextTick, ref } from 'vue'
import { ApiError } from './api'
import { needsDeliveryRetry, scanStationReturn } from './courierDeliveryApi'

const props = defineProps<{ demoCandidates?: { waybillNo: string; label: string }[] }>()
const emit = defineEmits<{ sessionExpired: []; returned: [waybillNo: string] }>()
const input = ref<HTMLInputElement | null>(null)
const waybill = ref('')
const simulatedWaybill = ref('')
const pending = ref<{ waybill: string; key: string } | null>(null)
const busy = ref(false)
const feedback = ref('')

function emitToast(message: string, kind: 'success' | 'error' | 'warning' = 'success') {
  globalThis.window?.dispatchEvent?.(new CustomEvent('app-toast', { detail: { message, kind } }))
}

function pickSimulated() {
  const chosen = simulatedWaybill.value.trim()
  if (!chosen || busy.value || pending.value) return
  waybill.value = chosen
  simulatedWaybill.value = ''
  void receive()
}

async function receive() {
  if (busy.value || !waybill.value.trim()) return
  const scan = pending.value ?? { waybill: waybill.value.trim(), key: crypto.randomUUID() }
  busy.value = true
  feedback.value = ''
  try {
    const result = await scanStationReturn(scan.waybill, scan.key)
    pending.value = null
    waybill.value = ''
    feedback.value = `${result.waybillNo} 已返站收回。`
    emitToast(feedback.value, 'success')
    emit('returned', result.waybillNo)
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      emit('sessionExpired')
    } else {
      const retry = needsDeliveryRetry(error)
      pending.value = retry ? scan : null
      feedback.value = retry ? '结果待确认，请重试本次返站。'
        : error instanceof ApiError ? error.message : '返站收回失败。'
      emitToast(feedback.value, retry ? 'warning' : 'error')
    }
  } finally {
    busy.value = false
    await nextTick()
    input.value?.focus()
    if (!pending.value) input.value?.select()
  }
}
</script>

<template>
  <section class="panel return-panel" aria-labelledby="station-return-heading">
    <h2 id="station-return-heading">返站收回</h2>
    <div v-if="props.demoCandidates?.length" class="sim-scan">
      <span>模拟扫码：</span>
      <select
        v-model="simulatedWaybill"
        aria-label="模拟扫码待返站运单"
        :disabled="busy || !!pending"
        @change="pickSimulated"
      >
        <option value="">点选待返站运单立即收回（{{ props.demoCandidates.length }} 票）</option>
        <option v-for="item in props.demoCandidates" :key="item.waybillNo" :value="item.waybillNo">
          {{ item.label }}
        </option>
      </select>
    </div>
    <p v-else-if="props.demoCandidates" class="empty-note">当前暂无待返站运单，全部异常件已收回。</p>
    <form @submit.prevent="receive">
      <label for="station-return-waybill">待返站运单号</label>
      <input id="station-return-waybill" ref="input" v-model="waybill" type="text" maxlength="64"
        placeholder="扫描或输入待返站运单号…" autocomplete="off" :readonly="busy || !!pending" required />
      <button type="submit" :disabled="busy || !waybill.trim()">
        {{ pending ? '重试本次返站' : '确认实物收回' }}
      </button>
    </form>
    <p v-if="feedback" class="return-feedback" role="status">{{ feedback }}</p>
  </section>
</template>

<style scoped>
.return-panel { display: grid; gap: 12px; }
form {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
form label { font-size: 14px; font-weight: 500; }
form input {
  flex: 1 1 200px;
  font-family: var(--font-mono);
  letter-spacing: .04em;
}
input,
button {
  min-height: 44px;
}
.return-feedback { font-size: 14px; color: var(--c-green-strong); font-weight: 500; }
</style>
