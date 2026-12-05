<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import EtaPanel from './EtaPanel.vue'

type Parcel = { parcelId: string; waybillNo: string }
type Coordinates = { longitude: number; latitude: number }
type DraftStop = { displayName: string; parcels: Parcel[]; longitude: number | ''; latitude: number | '' }
type Stop = { displayName: string; parcels: Parcel[]; coordinates: Coordinates | null } & { stopNo: number; state: 'PENDING' | 'SKIPPED' }
type Route = { routeVersion: string; stops: Stop[]; unassigned: Parcel[] }
type OrderInput = { expectedRouteVersion: string; stops: { displayName: string; parcelIds: string[]; coordinates?: Coordinates }[] }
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
    .map(stop => draftStop(stop.displayName, [...stop.parcels], stop.coordinates))
  if (route.value.routeVersion === '0') {
    route.value.unassigned.forEach(add)
  }
}

function draftStop(displayName: string, parcels: Parcel[], coordinates: Coordinates | null): DraftStop {
  return { displayName, parcels, longitude: coordinates?.longitude ?? '', latitude: coordinates?.latitude ?? '' }
}

function add(parcel: Parcel) {
  const skipped = route.value?.stops.find(stop => stop.state === 'SKIPPED'
    && stop.parcels.some(item => item.parcelId === parcel.parcelId))
  if (skipped) {
    const assigned = new Set(draft.value?.flatMap(stop => stop.parcels.map(item => item.parcelId)))
    draft.value?.push(draftStop(skipped.displayName,
      skipped.parcels.filter(item => !assigned.has(item.parcelId)), skipped.coordinates))
  } else {
    draft.value?.push(draftStop(`运单 ${parcel.waybillNo}`, [parcel], null))
  }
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
  if (prior.longitude !== current.longitude || prior.latitude !== current.latitude) {
    prior.longitude = ''
    prior.latitude = ''
  }
  prior.parcels.push(...current.parcels)
  draft.value.splice(index, 1)
}

function confirm() {
  if (!draft.value || !route.value || !draft.value.length) return
  if (draft.value.some(stop => (stop.longitude === '') !== (stop.latitude === ''))) {
    message.value = '请同时填写经度和纬度，或将两项留空。'
    return
  }
  const stops = draft.value.map(stop => ({
    displayName: stop.displayName.trim(), parcelIds: stop.parcels.map(parcel => parcel.parcelId),
    coordinates: typeof stop.longitude === 'number' && typeof stop.latitude === 'number'
      ? { longitude: stop.longitude, latitude: stop.latitude } : undefined,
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
    <div class="stop-head">
      <h3>配送停靠顺序</h3>
      <div class="stop-actions">
        <button v-if="retry" type="button" :disabled="busy" @click="submit">重试本次提交</button>
        <template v-else-if="!draft">
          <button type="button" :disabled="busy" @click="refresh">刷新站序</button>
          <button v-if="parcels.length" type="button" :disabled="busy" @click="begin">
            {{ route?.routeVersion === '0' ? '安排停靠顺序' : '调整停靠顺序' }}
          </button>
        </template>
      </div>
    </div>
    <p v-if="message" class="stop-message" role="status">{{ message }}</p>
    <template v-if="!draft && !retry">
      <p v-if="route && !route.stops.length" class="stop-empty">暂无已确认的待送站点。</p>
      <ul v-else-if="route" class="stop-list">
        <li v-for="stop in route.stops" :key="stop.stopNo" class="stop-row" :class="{ skipped: stop.state === 'SKIPPED' }">
          <span class="stop-no">第 {{ stop.stopNo }} 站</span>
          <div class="stop-info">
            <strong>{{ stop.displayName }}</strong>
            <code class="stop-waybills">{{ stop.parcels.map(parcel => parcel.waybillNo).join('、') }}</code>
          </div>
          <span v-if="stop.state === 'SKIPPED'" class="badge">已跳过</span>
          <button v-else type="button" :disabled="busy" @click="skip(stop.stopNo)">跳过本站</button>
        </li>
      </ul>
    </template>
    <form v-if="draft" class="draft-form" @submit.prevent="confirm">
      <fieldset :disabled="busy || !!retry">
        <legend>调整待配送站点</legend>
        <p class="stop-empty">站点坐标可选。使用 WGS84 坐标时可计算道路距离和耗时。</p>
        <ol class="draft-list">
          <li v-for="(stop, index) in draft" :key="stop.parcels[0]?.parcelId" class="draft-stop">
            <label>站点名称 <input v-model="stop.displayName" required maxlength="128"></label>
            <div class="stop-coordinates">
              <label>经度 <input v-model.number="stop.longitude" type="number" min="-180" max="180" step="any"></label>
              <label>纬度 <input v-model.number="stop.latitude" type="number" min="-90" max="90" step="any"></label>
            </div>
            <code class="stop-waybills">{{ stop.parcels.map(parcel => parcel.waybillNo).join('、') }}</code>
            <div class="draft-actions">
              <button type="button" :disabled="index === 0" @click="move(index, -1)">上移</button>
              <button type="button" :disabled="index === draft.length - 1" @click="move(index, 1)">下移</button>
              <button type="button" :disabled="index === 0" @click="merge(index)">并入上一站</button>
              <button type="button" class="danger" @click="draft.splice(index, 1)">从站序移除</button>
            </div>
          </li>
        </ol>
        <ul v-if="outsideDraft.length" class="outside-list">
          <li v-for="parcel in outsideDraft" :key="parcel.parcelId">
            <code>{{ parcel.waybillNo }}</code>
            <button type="button" @click="add(parcel)">加入站序</button>
          </li>
        </ul>
        <div class="draft-actions">
          <button type="submit" :disabled="!draft.length">确认停靠顺序</button>
          <button type="button" @click="draft = null">取消</button>
        </div>
      </fieldset>
    </form>
    <label v-if="parcels.length" class="eta-select">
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
.stop-order {
  display: grid;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
}
.stop-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.stop-head h3 { margin: 0; font-size: 15px; }
.stop-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.stop-actions button { min-height: 36px; padding: 5px 12px; font-size: 13px; }
.stop-message { font-size: 13px; color: var(--c-muted); overflow-wrap: anywhere; }
.stop-empty { font-size: 13px; color: var(--c-muted); }
.stop-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.stop-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
}
.stop-row.skipped { opacity: .6; }
.stop-no {
  flex: none;
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 600;
  color: var(--c-brand-strong);
  background: var(--c-brand-soft);
  border: 1px solid var(--c-blue-line);
  border-radius: 3px;
  padding: 2px 7px;
  white-space: nowrap;
}
.stop-info { display: grid; gap: 2px; min-width: 0; flex: 1; }
.stop-info strong { font-size: 14px; overflow-wrap: anywhere; }
.stop-waybills { font-size: 12px; color: var(--c-muted); overflow-wrap: anywhere; }
.stop-row button { flex: none; min-height: 34px; padding: 4px 10px; font-size: 13px; }
.draft-form fieldset { display: grid; gap: 10px; border: 0; margin: 0; padding: 0; min-width: 0; }
.draft-form legend { font-size: 13px; font-weight: 600; color: var(--c-muted); padding: 0; }
.draft-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 8px; }
.draft-stop {
  display: grid;
  gap: 6px;
  padding: 10px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
}
.draft-stop label { display: grid; gap: 4px; font-size: 13px; font-weight: 500; }
.stop-coordinates { display: grid; grid-template-columns: repeat(auto-fit, minmax(110px, 1fr)); gap: 8px; }
.draft-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.draft-actions button { min-height: 34px; padding: 4px 10px; font-size: 13px; }
.outside-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.outside-list li { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-size: 13px; }
.outside-list button { min-height: 32px; padding: 3px 10px; font-size: 12px; }
.eta-select { display: grid; gap: 4px; font-size: 13px; font-weight: 500; }
</style>
