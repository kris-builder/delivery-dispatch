<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { ApiError, requestJson, showcaseAvailable } from './api'
import { deliveryProofLink, startEtaRefresh, type ActualDelivery, type EtaEstimate, type StaffEstimate } from './etaApi'
import { createStationTime } from './stationTime'

const props = defineProps<{
  parcelId?: string
  estimate?: EtaEstimate | null
  actualDelivery?: ActualDelivery | null
  refreshError?: boolean
  refreshable?: boolean
}>()
const emit = defineEmits<{ sessionExpired: []; refresh: [] }>()
const staff = ref<StaffEstimate | null>(null)
const busy = ref(false)
const failed = ref(false)
const estimate = computed(() => props.parcelId ? staff.value : props.estimate)
const actual = computed(() => props.parcelId ? staff.value?.actualDelivery : props.actualDelivery)
const sampleProofPath = '/demo-proof/signoff-sample'
const handover = computed(() => {
  if (actual.value?.kind !== 'DELIVERED_TO_RECIPIENT') return '实际去向'
  const sign = actual.value.signType
  return sign && ({ SELF: '本人签收', FAMILY: '家人代收', GUARD: '门卫或物业代收' })[sign] || '已签收'
})
const rawProofLink = computed(() => deliveryProofLink(actual.value?.proofUrl))
const showSample = ref(false)
const proofLink = computed(() => rawProofLink.value === sampleProofPath && !showSample.value ? null : rawProofLink.value)
const isProtectedProofImage = computed(() => !!proofLink.value && /^\/api\/v1\/(?:me|staff)\/parcels\/[1-9]\d*\/proof$/.test(proofLink.value))
const proofImageFailed = ref(false)
watch(proofLink, () => { proofImageFailed.value = false })
watch(rawProofLink, link => {
  if (link === sampleProofPath) void showcaseAvailable().then(enabled => { showSample.value = enabled })
}, { immediate: true })
let stopRefresh: (() => void) | undefined
let pending: AbortController | undefined
let requestGen = 0

const { format } = createStationTime()

function stopActiveRefresh() {
  stopRefresh?.()
  stopRefresh = undefined
  pending?.abort()
  pending = undefined
}

async function refresh() {
  const parcelId = props.parcelId
  if (!parcelId || busy.value) return
  const gen = ++requestGen
  pending?.abort()
  const controller = pending = new AbortController()
  busy.value = true
  try {
    const result = await requestJson<StaffEstimate>(
      `/staff/parcels/${encodeURIComponent(parcelId)}/route-estimate`, { signal: controller.signal },
    )
    if (controller.signal.aborted || gen !== requestGen || props.parcelId !== parcelId) return
    staff.value = result
    failed.value = false
    if (result.actualDelivery) {
      stopRefresh?.()
      stopRefresh = undefined
    }
  } catch (reason) {
    if (controller.signal.aborted || gen !== requestGen || props.parcelId !== parcelId) return
    staff.value = null
    failed.value = true
    if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
  } finally {
    if (gen === requestGen) busy.value = false
  }
}

watch(() => props.parcelId, parcelId => {
  requestGen++
  stopActiveRefresh()
  staff.value = null
  failed.value = false
  busy.value = false
  if (!parcelId) return
  void refresh()
  stopRefresh = startEtaRefresh(() => {
    if (!actual.value) void refresh()
  })
}, { immediate: true })

onUnmounted(() => {
  requestGen++
  stopActiveRefresh()
})

defineExpose({ refresh })
</script>

<template>
  <section class="eta-panel" aria-label="配送时间">
    <div v-if="actual">
      <strong>实际交付</strong>
      <p><time :datetime="actual.deliveredAt">{{ format(actual.deliveredAt) }}</time>（北京时间）</p>
      <p>{{ handover }}<span v-if="actual.destination"> · {{ actual.destination }}</span></p>
      <div v-if="proofLink" class="proof-box">
        <a :href="proofLink" target="_blank" rel="noopener noreferrer">查看签收凭证</a>
        <a v-if="isProtectedProofImage" :href="`${proofLink}?download=true`" target="_blank" rel="noopener noreferrer">下载原图</a>
        <img v-if="isProtectedProofImage && !proofImageFailed" :src="proofLink" alt="签收凭证预览"
          class="proof-thumb" loading="lazy" @error="proofImageFailed = true" />
      </div>
      <p v-else-if="actual.proofRegistered">签收凭证已登记，请联系网点核验原件。</p>
    </div>
    <div v-else>
      <strong>预计送达</strong>
      <p v-if="estimate?.availabilityStatus === 'AVAILABLE' && estimate.etaFrom && estimate.etaUntil">
        <time :datetime="estimate.etaFrom">{{ format(estimate.etaFrom) }}</time>
        至 <time :datetime="estimate.etaUntil">{{ format(estimate.etaUntil) }}</time>（北京时间）
        <span v-if="estimate.fallbackLevel === 'DEFAULT'"> · 粗略预估</span>
      </p>
      <p v-else-if="failed || refreshError" role="status">暂时无法刷新预计送达时间。</p>
      <p v-else-if="busy && !estimate" role="status">正在读取配送时间…</p>
      <p v-else>暂无预计送达时间，请查看履约进度。</p>
      <p v-if="estimate?.remainingStops != null || estimate?.calculatedAt">
        <span v-if="estimate.remainingStops != null">前方 {{ estimate.remainingStops }} 站</span>
        <span v-if="estimate.calculatedAt"> · 更新于 <time :datetime="estimate.calculatedAt">{{ format(estimate.calculatedAt) }}</time>（北京时间）</span>
      </p>
      <p v-if="estimate?.basis && !estimate.basis.defaultOrder">
        路线版本 {{ estimate.routeVersion }} · 第 {{ estimate.basis.stopNo }} 站
        · 同类样本 {{ estimate.basis.narrowSampleCount }} 条，较宽范围样本 {{ estimate.basis.wideSampleCount }} 条
        <span v-if="estimate.fallbackLevel === 'WIDE'"> · 已使用较宽范围</span>
      </p>
      <button v-if="parcelId || refreshable" type="button" :disabled="busy"
        @click="parcelId ? refresh() : emit('refresh')">刷新估时</button>
    </div>
  </section>
</template>

<style scoped>
.eta-panel {
  margin-block: 4px;
  padding: 12px 14px;
  border: 1px solid var(--c-blue-line, #bfdbfe);
  border-left: 3px solid var(--c-brand, #2563eb);
  border-radius: var(--radius-sm, 4px);
  background: var(--c-brand-soft, #eff6ff);
}
.eta-panel > div { display: grid; gap: 6px; }
.eta-panel strong { font-size: 13px; color: var(--c-brand-strong, #1d4ed8); letter-spacing: .02em; }
.eta-panel p { margin: 0; font-size: 13px; color: var(--c-ink-2, #1e293b); overflow-wrap: anywhere; }
.eta-panel time { font-family: var(--font-mono, ui-monospace, Consolas, monospace); font-weight: 600; }
.eta-panel button {
  justify-self: start;
  min-height: 36px;
  padding: 5px 14px;
  font-size: 13px;
  background: #fff;
}
.proof-box { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.proof-thumb {
  display: block;
  width: 100%;
  max-width: 220px;
  max-height: 150px;
  object-fit: cover;
  border-radius: 4px;
  border: 1px solid var(--c-blue-line, #bfdbfe);
  background: #fff;
}
</style>
