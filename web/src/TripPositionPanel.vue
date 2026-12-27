<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { ApiError, requestJson } from './api'
import { type DisplayState } from './parcelBoard'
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
  remainingStops: number | null
  nearbyAddress: string | null
}
type RoadEstimate = { distanceMeters: number; roadSeconds: number }
type RemainingRoute = {
  progress: TripPosition
  routeStatus: 'AVAILABLE' | 'NO_CONFIRMED_STOP' | 'NO_POSITION' | 'MAP_UNAVAILABLE' | 'STALE'
  route: RoadEstimate | null
}

const props = withDefaults(defineProps<{
  parcelId: string
  displayState?: DisplayState
  visible?: boolean
}>(), {
  displayState: 'OUT_FOR_DELIVERY',
  visible: true,
})
const emit = defineEmits<{ sessionExpired: [] }>()
const view = ref<TripPosition | null>(null)
const route = ref<RoadEstimate | null>(null)
const busy = ref(false)
const message = ref('')
let activeRequest: AbortController | undefined
let requestGeneration = 0
let expiryTimer: ReturnType<typeof setTimeout> | undefined
const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  dateStyle: 'medium', timeStyle: 'medium', timeZone: BEIJING_ZONE,
})
const kilometers = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 3 })

const canQuery = computed(() =>
  Boolean(props.parcelId) && props.visible && props.displayState === 'OUT_FOR_DELIVERY',
)

const routeMessages = {
  AVAILABLE: '',
  NO_CONFIRMED_STOP: '目标件暂无待送的确认站点。',
  NO_POSITION: '暂无有效点位，暂无法算路。',
  MAP_UNAVAILABLE: '道路距离和耗时暂不可用。',
  STALE: '查询期间配送进度或点位已变化，请重新查询。',
}

function expirePosition() {
  if (view.value) {
    view.value.position = null
    view.value.nearbyAddress = null
  }
  route.value = null
}

function cancelPending() {
  requestGeneration++
  activeRequest?.abort()
  activeRequest = undefined
  clearTimeout(expiryTimer)
  expiryTimer = undefined
  busy.value = false
}

async function load(mode: 'position' | 'details' | 'route') {
  if (!canQuery.value) return
  cancelPending()
  const gen = requestGeneration
  const targetParcelId = props.parcelId
  const controller = activeRequest = new AbortController()
  const path = `/staff/parcels/${encodeURIComponent(targetParcelId)}`
  busy.value = true
  message.value = ''
  route.value = null
  try {
    if (mode === 'route') {
      const result = await requestJson<RemainingRoute>(path + '/remaining-route', { signal: controller.signal })
      if (controller.signal.aborted || gen !== requestGeneration || props.parcelId !== targetParcelId || !canQuery.value) return
      view.value = result.progress
      route.value = result.route
      message.value = routeMessages[result.routeStatus]
    } else {
      const result = await requestJson<TripPosition>(
        path + '/trip-position' + (mode === 'details' ? '?details=true' : ''),
        { signal: controller.signal },
      )
      if (controller.signal.aborted || gen !== requestGeneration || props.parcelId !== targetParcelId || !canQuery.value) return
      view.value = result
      if (mode === 'details' && result.position && !result.nearbyAddress) message.value = '附近地址暂不可用。'
    }

    clearTimeout(expiryTimer)
    if (view.value?.status !== 'NOT_IN_DELIVERY' && view.value?.position) {
      const remaining = Date.parse(view.value.position.expiresAt) - Date.now()
      if (remaining <= 0) expirePosition()
      else expiryTimer = setTimeout(expirePosition, remaining)
    }
  } catch (error) {
    if (controller.signal.aborted || gen !== requestGeneration || props.parcelId !== targetParcelId) return
    message.value = '查询暂不可用，请重试。'
    if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
  } finally {
    if (gen === requestGeneration) busy.value = false
  }
}

watch([() => props.parcelId, canQuery], ([, eligible]) => {
  cancelPending()
  view.value = null
  route.value = null
  message.value = ''
  if (eligible) void load('position')
}, { immediate: true })

onUnmounted(() => {
  cancelPending()
})
</script>

<template>
  <section v-if="canQuery && (message || (view && view.status !== 'NOT_IN_DELIVERY'))" aria-label="配送员位置与剩余路程">
    <strong>配送员位置与剩余路程</strong>
    <p v-if="view?.courierName">{{ view.courierName }}</p>
    <p v-if="view?.remainingStops != null">目标站前还有 {{ view.remainingStops }} 站。</p>
    <p v-else-if="view?.courierName">目标件暂无待送的确认站点。</p>
    <template v-if="view?.position">
      <p>经度 {{ view.position.longitude.toFixed(6) }}，纬度 {{ view.position.latitude.toFixed(6) }}
        （{{ view.position.coordinateSystem }}，精度 {{ Math.round(view.position.accuracyMeters) }} 米）</p>
      <p>采集于 <time :datetime="view.position.capturedAt">{{ timeFormatter.format(new Date(view.position.capturedAt)) }}</time>（北京时间）</p>
      <p v-if="view.nearbyAddress">附近地址 {{ view.nearbyAddress }}</p>
    </template>
    <p v-else-if="view?.courierName">暂无有效位置。</p>
    <div v-if="view?.courierName" class="position-actions">
      <button v-if="view.position" type="button" :disabled="busy" @click="load('details')">查看位置详情</button>
      <button v-if="view.remainingStops != null" type="button" :disabled="busy" @click="load('route')">计算剩余路程</button>
      <button type="button" :disabled="busy" @click="load('position')">刷新配送进度</button>
    </div>
    <p v-if="route" role="status">道路距离 {{ kilometers.format(route.distanceMeters / 1000) }} 公里，
      行驶时间 {{ Math.ceil(route.roadSeconds / 60) }} 分钟。</p>
    <p v-if="message" role="status">{{ message }}</p>
  </section>
</template>

<style scoped>
.position-actions { display: flex; gap: 8px; flex-wrap: wrap; }
</style>
