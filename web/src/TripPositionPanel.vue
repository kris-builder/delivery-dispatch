<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { ApiError, requestJson } from './api'
import { BEIJING_ZONE } from './stationTime'

type Position = {
  longitude: number
  latitude: number
  coordinateSystem: string
  accuracyMeters: number
  capturedAt: string
  expiresAt: string
}
type TripPosition = {
  status: 'AVAILABLE' | 'UNAVAILABLE' | 'NOT_IN_DELIVERY'
  courierName: string | null
  position: Position | null
}

const props = defineProps<{ parcelId: string }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const view = ref<TripPosition | null>(null)
const failed = ref(false)
const lifetime = new AbortController()
let expiryTimer: ReturnType<typeof setTimeout> | undefined
const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  dateStyle: 'medium', timeStyle: 'medium', timeZone: BEIJING_ZONE,
})

onMounted(async () => {
  try {
    const result = await requestJson<TripPosition>(
      `/staff/parcels/${encodeURIComponent(props.parcelId)}/trip-position`, { signal: lifetime.signal },
    )
    if (lifetime.signal.aborted) return
    if (result.position) {
      const remaining = Date.parse(result.position.expiresAt) - Date.now()
      if (remaining <= 0) result.position = null
      else expiryTimer = setTimeout(() => {
        if (view.value) view.value.position = null
      }, remaining)
    }
    view.value = result
  } catch (error) {
    if (lifetime.signal.aborted) return
    failed.value = true
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
  }
})

onUnmounted(() => {
  lifetime.abort()
  clearTimeout(expiryTimer)
})
</script>

<template>
  <section v-if="failed || (view && view.status !== 'NOT_IN_DELIVERY')" aria-label="配送员位置">
    <strong>配送员位置</strong>
    <p v-if="view?.courierName">{{ view.courierName }}</p>
    <template v-if="view?.position">
      <p>经度 {{ view.position.longitude.toFixed(6) }}，纬度 {{ view.position.latitude.toFixed(6) }}
        （{{ view.position.coordinateSystem }}，精度 {{ Math.round(view.position.accuracyMeters) }} 米）</p>
      <p>采集于 <time :datetime="view.position.capturedAt">{{ timeFormatter.format(new Date(view.position.capturedAt)) }}</time>（北京时间）</p>
    </template>
    <p v-else>暂无有效位置。</p>
  </section>
</template>
