<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { ApiError } from './api'
import { needsDeliveryRetry, scanStationReturn } from './courierDeliveryApi'

const emit = defineEmits<{ sessionExpired: [] }>()
const input = ref<HTMLInputElement | null>(null)
const waybill = ref('')
const pending = ref<{ waybill: string; key: string } | null>(null)
const busy = ref(false)
const feedback = ref('')

onMounted(() => input.value?.focus())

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
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) {
      emit('sessionExpired')
    } else {
      const retry = needsDeliveryRetry(error)
      pending.value = retry ? scan : null
      feedback.value = retry ? '结果待确认，请重试本次返站。'
        : error instanceof ApiError ? error.message : '返站收回失败。'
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
  <section class="panel" aria-labelledby="station-return-heading">
    <h2 id="station-return-heading">返站收回</h2>
    <form @submit.prevent="receive">
      <label for="station-return-waybill">待返站运单号</label>
      <input id="station-return-waybill" ref="input" v-model="waybill" type="text" maxlength="64"
        autocomplete="off" :readonly="busy || !!pending" required />
      <button type="submit" :disabled="busy || !waybill.trim()">
        {{ pending ? '重试本次返站' : '确认实物收回' }}
      </button>
    </form>
    <p v-if="feedback" role="status">{{ feedback }}</p>
  </section>
</template>

<style scoped>
form {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}
input,
button {
  min-height: 44px;
}
</style>
