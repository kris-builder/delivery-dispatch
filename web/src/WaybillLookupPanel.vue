<script setup lang="ts">
import { onMounted, ref } from 'vue'
import StaffParcelDetail from './StaffParcelDetail.vue'
import { ApiError } from './api'
import { getStaffParcel, type StaffParcel } from './parcelBoard'

const emit = defineEmits<{ sessionExpired: [] }>()
const props = defineProps<{ initialWaybill?: string; dispatcher?: boolean }>()
const waybillNo = ref(props.initialWaybill ?? '')
onMounted(() => { if (props.initialWaybill) void lookup() })
const result = ref<StaffParcel | null>(null)
const loading = ref(false)
const error = ref('')

async function lookup() {
  const waybill = waybillNo.value.trim()
  if (!waybill || loading.value) return
  result.value = null
  error.value = ''
  loading.value = true
  try {
    result.value = await getStaffParcel(waybill)
  } catch (failure) {
    if (failure instanceof ApiError && failure.status === 401) emit('sessionExpired')
    else error.value = failure instanceof ApiError ? failure.message : '暂时无法查件，请重试。'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <section class="panel lookup" aria-labelledby="waybill-heading">
    <h2 id="waybill-heading">网点内部查件</h2>
    <form @submit.prevent="lookup">
      <label>
        完整运单号
        <input v-model="waybillNo" required maxlength="64" autocomplete="off" spellcheck="false">
      </label>
      <button type="submit" :disabled="loading">{{ loading ? '查询中…' : '查询运单' }}</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <div v-if="result" class="lookup-result" aria-live="polite">
      <div class="result-head">
        <code translate="no">{{ result.waybillNo }}</code>
      </div>
      <StaffParcelDetail
        :key="result.parcelId"
        :parcel="result"
        :can-view-settlement="!!dispatcher"
        :show-barcode-button="true"
        :active="true"
        @session-expired="emit('sessionExpired')"
      />
    </div>
  </section>
</template>

<style scoped>
.lookup, .lookup-result, label { display: grid; gap: 10px; }
form { display: flex; gap: 8px; align-items: end; flex-wrap: wrap; }
label { flex: 1 1 180px; font-size: 14px; font-weight: 500; }
.result-head { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.result-head code { font-size: 16px; font-weight: 700; letter-spacing: .03em; }
</style>
