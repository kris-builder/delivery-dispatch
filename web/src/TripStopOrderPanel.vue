<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import EtaPanel from './EtaPanel.vue'

type Parcel = { parcelId: string; waybillNo: string }
type DraftStop = { displayName: string; parcels: Parcel[] }
type Stop = DraftStop & { stopNo: number; state: 'PENDING' | 'SKIPPED' }
type Route = { routeVersion: string; stops: Stop[]; unassigned: Parcel[] }
type OrderInput = { expectedRouteVersion: string; stops: { displayName: string; parcelIds: string[] }[] }
type SkipInput = { expectedRouteVersion: string; stopNo: number }

const props = defineProps<{ tripId: string; tripVersion: string }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const path = `/staff/delivery-trips/${encodeURIComponent(props.tripId)}/stop-orders`
const route = ref<Route | null>(null)
const draft = ref<DraftStop[] | null>(null)
const selected = ref('')
const busy = ref(false)
const message = ref('')
const etaPanel = ref<InstanceType<typeof EtaPanel> | null>(null)
const retry = ref<{ path: string; body: OrderInput | SkipInput; key: string } | null>(null)

const parcels = computed(() => route.value
  ? [...route.value.stops.flatMap(stop => stop.parcels), ...route.value.unassigned] : [])
const outsideDraft = computed(() => {
  const assigned = new Set(draft.value?.flatMap(stop => stop.parcels.map(parcel => parcel.parcelId)))
  return parcels.value.filter(parcel => !assigned.has(parcel.parcelId))
})

function report(reason: unknown) {
  if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
  message.value = reason instanceof ApiError ? reason.message : '无法连接服务，请重试。'
}

async function readRoute() {
  route.value = await requestJson<Route>(path)
  if (!parcels.value.some(parcel => parcel.parcelId === selected.value)) {
    selected.value = parcels.value[0]?.parcelId ?? ''
  }
}

async function refresh() {
  busy.value = true
  message.value = ''
  try {
    await readRoute()
    void etaPanel.value?.refresh()
  } catch (reason) {
    report(reason)
  } finally {
    busy.value = false
  }
}

function begin() {
  if (!route.value) return
  draft.value = route.value.stops
    .filter(stop => stop.state === 'PENDING')
    .map(stop => ({ displayName: stop.displayName, parcels: [...stop.parcels] }))
  if (route.value.routeVersion === '0') {
    route.value.unassigned.forEach(add)
  }
}

function add(parcel: Parcel) {
  draft.value?.push({ displayName: `运单 ${parcel.waybillNo}`, parcels: [parcel] })
}

function move(index: number, direction: number) {
  if (!draft.value) return
  const [stop] = draft.value.splice(index, 1)
  if (stop) draft.value.splice(index + direction, 0, stop)
}

function merge(index: number) {
  if (!draft.value) return
  const prior = draft.value[index - 1]
  const current = draft.value[index]
  if (!prior || !current) return
  prior.parcels.push(...current.parcels)
  draft.value.splice(index, 1)
}

function confirm() {
  if (!draft.value || !route.value || !draft.value.length) return
  const stops = draft.value.map(stop => ({
    displayName: stop.displayName.trim(), parcelIds: stop.parcels.map(parcel => parcel.parcelId),
  }))
  retry.value = { path, body: { expectedRouteVersion: route.value.routeVersion, stops }, key: crypto.randomUUID() }
  void submit()
}

function skip(stopNo: number) {
  if (!route.value) return
  retry.value = { path: path + '/skips', body: { expectedRouteVersion: route.value.routeVersion, stopNo },
    key: crypto.randomUUID() }
  void submit()
}

async function submit() {
  const change = retry.value
  if (!change || busy.value) return
  busy.value = true
  message.value = ''
  try {
    await postJson(change.path, change.body, { operationKey: change.key })
  } catch (reason) {
    report(reason)
    if (reason instanceof ApiError && reason.status >= 400 && reason.status < 500) {
      retry.value = null
      if (reason.status === 409) {
        draft.value = null
        route.value = null
        try { await readRoute() } catch { /* The refresh control remains available. */ }
        void etaPanel.value?.refresh()
      }
    }
    busy.value = false
    return
  }
  retry.value = null
  draft.value = null
  route.value = null
  void etaPanel.value?.refresh()
  try {
    await readRoute()
    message.value = '停靠顺序已更新。'
  } catch (reason) {
    report(reason)
  } finally {
    busy.value = false
  }
}

watch(() => props.tripVersion, () => {
  if (!busy.value && !draft.value && !retry.value) void refresh()
})
onMounted(() => void refresh())
</script>

<template>
  <section class="stop-order">
    <h3>配送停靠顺序</h3>
    <p v-if="message" role="status">{{ message }}</p>
    <button v-if="retry" type="button" :disabled="busy" @click="submit">重试本次提交</button>
    <template v-else-if="!draft">
      <button type="button" :disabled="busy" @click="refresh">刷新站序</button>
      <button v-if="parcels.length" type="button" :disabled="busy" @click="begin">
        {{ route?.routeVersion === '0' ? '安排停靠顺序' : '调整停靠顺序' }}
      </button>
      <p v-if="route && !route.stops.length">暂无已确认的待送站点。</p>
      <ul v-else-if="route">
        <li v-for="stop in route.stops" :key="stop.stopNo">
          第 {{ stop.stopNo }} 站 · {{ stop.displayName }}
          · {{ stop.parcels.map(parcel => parcel.waybillNo).join('、') }}
          <span v-if="stop.state === 'SKIPPED'">（已跳过）</span>
          <button v-else type="button" :disabled="busy" @click="skip(stop.stopNo)">跳过本站</button>
        </li>
      </ul>
    </template>
    <form v-if="draft" @submit.prevent="confirm">
      <fieldset :disabled="busy || !!retry">
        <legend>调整待配送站点</legend>
        <ol>
          <li v-for="(stop, index) in draft" :key="stop.parcels[0]?.parcelId">
            <label>站点名称 <input v-model="stop.displayName" required maxlength="128"></label>
            <p>{{ stop.parcels.map(parcel => parcel.waybillNo).join('、') }}</p>
            <button type="button" :disabled="index === 0" @click="move(index, -1)">上移</button>
            <button type="button" :disabled="index === draft.length - 1" @click="move(index, 1)">下移</button>
            <button type="button" :disabled="index === 0" @click="merge(index)">并入上一站</button>
            <button type="button" @click="draft.splice(index, 1)">从站序移除</button>
          </li>
        </ol>
        <ul v-if="outsideDraft.length">
          <li v-for="parcel in outsideDraft" :key="parcel.parcelId">
            {{ parcel.waybillNo }} <button type="button" @click="add(parcel)">加入站序</button>
          </li>
        </ul>
        <button type="submit" :disabled="!draft.length">确认停靠顺序</button>
        <button type="button" @click="draft = null">取消</button>
      </fieldset>
    </form>
    <label v-if="parcels.length">
      查本趟运单估时
      <select v-model="selected">
        <option v-for="parcel in parcels" :key="parcel.parcelId" :value="parcel.parcelId">{{ parcel.waybillNo }}</option>
      </select>
    </label>
    <EtaPanel v-if="route && selected" :key="selected" ref="etaPanel" :parcel-id="selected"
      @session-expired="emit('sessionExpired')" />
  </section>
</template>

<style scoped>
.stop-order { margin-block: 16px; }
.stop-order li { margin-block: 8px; overflow-wrap: anywhere; }
.stop-order button { margin: 4px; }
.stop-order > label { display: block; margin-top: 12px; }
</style>
