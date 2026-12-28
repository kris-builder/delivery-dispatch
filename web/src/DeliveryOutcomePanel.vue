<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { deliveryProofLink, staffOutcome, startOutcomeRefresh, type ActualDelivery } from './deliveryOutcomeApi'
import { createStationTime } from './stationTime'

const stationTime = createStationTime()

const props = defineProps<{ parcelId?: string; actualDelivery?: ActualDelivery | null; refreshable?: boolean }>()
const emit = defineEmits<{ refresh: [] }>()
const outcome = ref<ActualDelivery | null>(props.actualDelivery ?? null)
const unavailable = ref(false)
const loading = ref(false)
let stop: (() => void) | null = null

const KIND: Record<string, string> = {
  DELIVERED_TO_RECIPIENT: '当面交接',
  HOME: '当面交接',
  DELIVERED_HOME: '当面交接',
  LOCKER: '投柜',
  DELIVERED_LOCKER: '投柜',
  SHOP: '交给代收点',
  STATION_PICKED_UP: '驿站领取',
}
const SIGN: Record<string, string> = { SELF: '本人签收', FAMILY: '家人代收', GUARD: '门卫或物业代收' }

function stopPolling() {
  stop?.()
  stop = null
}

async function load(signal: AbortSignal) {
  if (!props.parcelId) return
  const value = await staffOutcome(props.parcelId, signal)
  outcome.value = value.actualDelivery
  unavailable.value = false
  if (value.actualDelivery) stopPolling()
}

function start() {
  stopPolling()
  unavailable.value = false
  if (!props.parcelId || outcome.value) return
  stop = startOutcomeRefresh(async signal => {
    loading.value = true
    try {
      await load(signal)
    } finally {
      loading.value = false
    }
  }, () => { unavailable.value = true })
}

watch(() => props.parcelId, start, { immediate: true })
watch(() => props.actualDelivery, value => {
  if (value) {
    outcome.value = value
    unavailable.value = false
    stopPolling()
  }
})
onBeforeUnmount(stopPolling)

function refresh() {
  if (props.parcelId) {
    void load(new AbortController().signal).catch(() => { unavailable.value = true })
  } else {
    emit('refresh')
  }
}

function proofHref(actual: ActualDelivery) {
  const url = actual.proofUrl ?? (actual.proofRegistered && props.parcelId ? deliveryProofLink(props.parcelId) : null)
  if (!url || /[\u0000-\u001f]/.test(url)) return null
  if (url.startsWith('/') && !url.startsWith('//') && !url.startsWith('/\\')) return url
  if (url.startsWith('https://') || url.startsWith('http://')) return url
  return null
}
</script>

<template>
  <section class="outcome-panel" aria-label="实际交付">
    <template v-if="outcome">
      <h3>实际交付</h3>
      <p class="outcome-time">
        <time :datetime="outcome.deliveredAt">{{ stationTime.format(outcome.deliveredAt) }}</time>
        <span>{{ KIND[outcome.kind] ?? '实际交接' }}</span>
        <span v-if="outcome.signType && SIGN[outcome.signType]">{{ SIGN[outcome.signType] }}</span>
      </p>
      <p v-if="outcome.destination" class="outcome-dest">{{ outcome.destination }}</p>
      <p v-if="proofHref(outcome)" class="outcome-proof">
        <a :href="proofHref(outcome)!" target="_blank" rel="noopener">查看签收凭证</a>
      </p>
      <p v-else-if="outcome.proofRegistered" class="outcome-proof muted">凭证已登记，暂不可下载。</p>
    </template>
    <template v-else>
      <p class="muted">包裹尚未完成交接，签收后这里显示实际交付时间与凭证。</p>
      <p v-if="unavailable" class="outcome-error" role="status">实际交付信息暂不可用，稍后自动重试。</p>
      <button v-if="refreshable || parcelId" type="button" class="ghost" :disabled="loading" @click="refresh">
        {{ loading ? '刷新中…' : '刷新' }}
      </button>
    </template>
  </section>
</template>

<style scoped>
.outcome-panel { padding: 0.75rem 1rem; border: 1px solid var(--line, #d8dee6); border-radius: 8px; }
.outcome-panel h3 { margin: 0 0 0.4rem; font-size: 0.95rem; }
.outcome-time { display: flex; flex-wrap: wrap; gap: 0.5rem; margin: 0.2rem 0; }
.outcome-dest, .outcome-proof { margin: 0.25rem 0; }
.outcome-error { color: #b3261e; }
.muted { color: #6a737d; }
.ghost { background: none; border: 1px solid var(--line, #d8dee6); border-radius: 6px; padding: 0.25rem 0.7rem; cursor: pointer; }
</style>