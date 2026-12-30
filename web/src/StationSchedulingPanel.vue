<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError, deleteJson, postJson, requestJson } from './api'

interface Page<T> { items: T[]; page: number; pageSize: number; total: number }
interface Courier { id: string; displayName: string }
interface Area { id: string; code: string; name: string; active: boolean }
interface Leave { id: string; workerId: string; displayName: string; startDate: string; endDate: string; reason: string | null; version: string }
interface Substitute { areaId: string; areaName: string; workerId: string; displayName: string }

const props = defineProps<{ date: string }>()
const emit = defineEmits<{ updated: []; sessionExpired: [] }>()
const lifetime = new AbortController()
const couriers = ref<Page<Courier> | null>(null)
const leaves = ref<Leave[]>([])
const areas = ref<Area[]>([])
const substitutes = ref<Substitute[]>([])
const loading = ref(false)
const saving = ref(false)
const loadError = ref('')
const writeError = ref('')
const confirmation = ref('')
const subAreaId = ref('')
const subWorkerId = ref('')

const leaveByWorker = computed(() => {
  const map = new Map<string, Leave>()
  for (const leave of leaves.value) map.set(leave.workerId, leave)
  return map
})

function errorMessage(reason: unknown) {
  if (lifetime.signal.aborted) return ''
  if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
  return reason instanceof ApiError ? reason.message : '连接失败，请重试。'
}

async function loadAll() {
  loading.value = true
  loadError.value = ''
  try {
    const query = new URLSearchParams({ date: props.date })
    const [courierPage, leaveList, subList] = await Promise.all([
      requestJson<Page<Courier>>('/staff/shift-couriers?page=1&pageSize=100', { signal: lifetime.signal }),
      requestJson<Leave[]>(`/staff/courier-leaves?${query}`, { signal: lifetime.signal }),
      requestJson<Substitute[]>(`/staff/area-substitutes?${query}`, { signal: lifetime.signal }),
    ])
    if (!lifetime.signal.aborted) {
      couriers.value = courierPage
      leaves.value = leaveList
      substitutes.value = subList
    }
  } catch (reason) {
    if (!lifetime.signal.aborted) loadError.value = errorMessage(reason)
  } finally {
    if (!lifetime.signal.aborted) loading.value = false
  }
}

async function loadAreas() {
  try {
    const page = await requestJson<Page<Area>>('/staff/areas?page=1&pageSize=100', { signal: lifetime.signal })
    if (!lifetime.signal.aborted) areas.value = page.items.filter((a) => a.active)
  } catch { /* 片区列表失败不阻塞出勤主面板 */ }
}

async function save(action: () => Promise<unknown>, success: string) {
  saving.value = true
  writeError.value = ''
  confirmation.value = ''
  try {
    await action()
    if (!lifetime.signal.aborted) {
      confirmation.value = success
      emit('updated')
      await loadAll()
    }
  } catch (reason) {
    writeError.value = errorMessage(reason)
  } finally {
    saving.value = false
  }
}

function toggleLeave(courier: Courier) {
  const leave = leaveByWorker.value.get(courier.id)
  if (leave) {
    return save(() => postJson(`/staff/courier-leaves/${leave.id}/cancel`, { expectedVersion: leave.version }),
      `${courier.displayName}已恢复在岗。`)
  }
  return save(() => postJson('/staff/courier-leaves', {
    workerId: courier.id, startDate: props.date, endDate: props.date,
  }), `${courier.displayName}已登记当日请假。`)
}

function setSubstitute() {
  if (!subAreaId.value || !subWorkerId.value) {
    writeError.value = '请选择片区和代班配送员。'
    return
  }
  return save(() => postJson('/staff/area-substitutes', {
    areaId: subAreaId.value, serviceDate: props.date, workerId: subWorkerId.value,
  }), '当日替班已登记，仅影响生效后新分配的件。')
}

function clearSubstitute(areaId: string) {
  return save(() => deleteJson(`/staff/area-substitutes?areaId=${areaId}&date=${props.date}`), '已清除当日替班。')
}

watch(() => props.date, () => { void loadAll() }, { immediate: true })
onMounted(() => void loadAreas())
onBeforeUnmount(() => lifetime.abort())
</script>

<template>
  <section class="scheduling" aria-labelledby="scheduling-title">
    <h3 id="scheduling-title">出勤与请假</h3>
    <p class="hint">在职配送员默认当日在岗，无需排班；请假当天不参与新件自动分配。</p>
    <p v-if="loading" role="status">正在查询出勤</p>
    <p v-if="loadError" class="error" role="alert">{{ loadError }}</p>
    <button v-if="loadError" type="button" :disabled="loading" @click="loadAll">重新查询</button>
    <ul v-if="couriers?.items.length" class="roster">
      <li v-for="courier in couriers.items" :key="courier.id">
        <div>
          <strong>{{ courier.displayName }}</strong>
          · {{ leaveByWorker.has(courier.id) ? '请假' : '在岗' }}
        </div>
        <button
          type="button" :disabled="saving || loading || !!loadError"
          :aria-label="`${leaveByWorker.has(courier.id) ? '恢复在岗' : '登记请假'} · ${courier.displayName}`"
          @click="toggleLeave(courier)"
        >{{ leaveByWorker.has(courier.id) ? '恢复在岗' : '登记请假' }}</button>
      </li>
    </ul>
    <p v-else-if="couriers && !loading">本网点没有有效配送员。</p>

    <details>
      <summary>当日临时替班</summary>
      <p class="hint">一天一片区一个生效代班人，仅影响生效后新分配的件；不重写存量。</p>
      <ul v-if="substitutes.length" class="roster">
        <li v-for="sub in substitutes" :key="sub.areaId">
          <div><strong>{{ sub.areaName }}</strong> · 代班 {{ sub.displayName }}</div>
          <button type="button" :disabled="saving" @click="clearSubstitute(sub.areaId)">清除替班</button>
        </li>
      </ul>
      <form class="sub-form" @submit.prevent="setSubstitute">
        <label>片区
          <select v-model="subAreaId" required :disabled="saving">
            <option disabled value="">请选择</option>
            <option v-for="area in areas" :key="area.id" :value="area.id">{{ area.name }}</option>
          </select>
        </label>
        <label>代班配送员
          <select v-model="subWorkerId" required :disabled="saving">
            <option disabled value="">请选择</option>
            <option v-for="courier in couriers?.items" :key="courier.id" :value="courier.id" :disabled="leaveByWorker.has(courier.id)">{{ courier.displayName }}</option>
          </select>
        </label>
        <button :disabled="saving || !subAreaId || !subWorkerId">登记当日替班</button>
      </form>
    </details>
    <p v-if="writeError" class="error" role="alert">{{ writeError }}</p>
    <p v-if="confirmation" role="status">{{ confirmation }}</p>
  </section>
</template>

<style scoped>
.scheduling { display: grid; gap: 8px; padding-top: 12px; border-top: 1px solid var(--c-border); }
h3 { margin: 0; font-size: 15px; }
.hint { margin: 0; font-size: 12px; color: var(--c-muted); }
.roster { list-style: none; padding: 0; margin: 0; display: grid; gap: 6px; }
.roster li {
  display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap;
  gap: 8px; padding: 8px 12px; border: 1px solid var(--c-border); border-radius: var(--radius-sm);
  background: var(--c-surface-2); font-size: 14px;
}
.sub-form { display: grid; gap: 8px; max-width: 390px; margin-top: 8px; }
.sub-form label { display: grid; gap: 4px; font-size: 13px; font-weight: 500; }
.sub-form select { min-height: 40px; font: inherit; }
details { padding: 10px 12px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); }
summary { cursor: pointer; font-size: 14px; }
</style>