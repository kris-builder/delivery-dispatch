<script setup lang="ts">
import { onUnmounted, ref } from 'vue'
import { ApiError, postJson } from './api'
import { beijingScanTime } from './batchScanApi'

const props = defineProps<{ tripId: string }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const busy = ref(false)
const feedback = ref('')
const lifetime = new AbortController()

function report() {
  if (busy.value) return
  if (!window.isSecureContext || !navigator.geolocation) {
    feedback.value = '当前位置无法采集，请在 HTTPS 页面或本机回环地址打开工作台。'
    return
  }
  busy.value = true
  feedback.value = '正在获取当前位置…'
  navigator.geolocation.getCurrentPosition(async ({ coords, timestamp }) => {
    if (lifetime.signal.aborted) return
    try {
      const { status } = await postJson<{ status: 'STORED' | 'EXPIRED' | 'NOT_NEWER' }>(
        `/staff/delivery-trips/${encodeURIComponent(props.tripId)}/positions`, {
          longitude: coords.longitude,
          latitude: coords.latitude,
          accuracyMeters: coords.accuracy,
          coordinateSystem: 'WGS84',
          capturedAt: beijingScanTime(new Date(timestamp)),
        }, { signal: lifetime.signal },
      )
      feedback.value = {
        STORED: '已上报当前位置。',
        EXPIRED: '本次定位已过期，请重新获取。',
        NOT_NEWER: '网点已有同一时刻或更新的位置。',
      }[status]
    } catch (error) {
      if (lifetime.signal.aborted) return
      if (error instanceof ApiError && error.status === 401) emit('sessionExpired')
      else feedback.value = error instanceof ApiError ? error.message : '位置上报失败，请重试。'
    } finally {
      busy.value = false
    }
  }, error => {
    if (lifetime.signal.aborted) return
    busy.value = false
    feedback.value = error.code === 1 ? '定位权限未获授权，可在浏览器站点设置中开启。' : '未能获取当前位置，请重试。'
  }, { enableHighAccuracy: true, maximumAge: 0, timeout: 10_000 })
}

onUnmounted(() => lifetime.abort())
</script>

<template>
  <div>
    <button type="button" :disabled="busy" @click="report">上报当前位置</button>
    <p v-if="feedback" role="status">{{ feedback }}</p>
  </div>
</template>
