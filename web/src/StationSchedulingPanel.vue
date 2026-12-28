<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import { createStationTime, formatShiftCode } from './stationTime'

interface Page<T> { items: T[]; page: number; pageSize: number; total: number }
interface Courier { id: string; displayName: string }
interface Member {
  shiftId: string
  workerId: string
  displayName: string
  code: string
  startsAt: string
  endsAt: string
  status: 'ON_DUTY' | 'ON_LEAVE'
  version: string
}

const props = defineProps<{ date: string }>()
const emit = defineEmits<{ updated: []; sessionExpired: [] }>()
const stationTime = createStationTime()
const lifetime = new AbortController()
let memberRequest: AbortController | undefined
const members = ref<Page<Member> | null>(null)
const couriers = ref<Page<Courier> | null>(null)
const memberLoading = ref(false)
const courierLoading = ref(false)
const saving = ref(false)
const memberError = ref('')
const courierError = ref('')
const writeError = ref('')
const confirmation = ref('')
const workerId = ref('')
const serviceDate = ref(props.date)

const conflictingWorkers = computed(() => {
  const byWorker = new Map<string, { name: string; statuses: Set<string> }>()
  for (const m of members.value?.items ?? []) {
    const entry = byWorker.get(m.workerId) ?? { name: m.displayName, statuses: new Set<string>() }
    entry.statuses.add(m.status)
    byWorker.set(m.workerId, entry)
  }
  return [...byWorker.values()].filter((e) => e.statuses.has('ON_DUTY') && e.statuses.has('ON_LEAVE')).map((e) => e.name)
})

function errorMessage(reason: unknown) {
  if (lifetime.signal.aborted) return ''
  if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
  return reason instanceof ApiError ? reason.message : '连接失败，请重试。'
}

async function loadMembers(page: number) {
  memberRequest?.abort()
  const request = new AbortController()
  memberRequest = request
  memberLoading.value = true
  memberError.value = ''
  try {
    const query = new URLSearchParams({ date: props.date, page: String(page) })
    const result = await requestJson<Page<Member>>(`/staff/shifts?${query}`, { signal: request.signal })
    if (!request.signal.aborted) members.value = result
  } catch (reason) {
    if (!request.signal.aborted) memberError.value = errorMessage(reason)
  } finally {
    if (!request.signal.aborted) memberLoading.value = false
  }
}

async function loadCouriers(page: number) {
  courierLoading.value = true
  courierError.value = ''
  try {
    couriers.value = await requestJson<Page<Courier>>(`/staff/shift-couriers?page=${page}`, { signal: lifetime.signal })
    workerId.value = ''
  } catch (reason) {
    courierError.value = errorMessage(reason)
  } finally {
    courierLoading.value = false
  }
}

async function save(action: () => Promise<unknown>, success: string, refreshOnConflict = false) {
  saving.value = true
  writeError.value = ''
  confirmation.value = ''
  try {
    await action()
    if (!lifetime.signal.aborted) {
      confirmation.value = success
      emit('updated')
      await loadMembers(members.value?.page ?? 1)
    }
  } catch (reason) {
    writeError.value = errorMessage(reason)
    if (!lifetime.signal.aborted && refreshOnConflict && reason instanceof ApiError && reason.status === 409) {
      emit('updated')
      await loadMembers(members.value?.page ?? 1)
    }
  } finally {
    saving.value = false
  }
}

async function schedule() {
  const day = serviceDate.value.trim()
  if (!/^\d{4}-\d{2}-\d{2}$/.test(day) || !workerId.value) {
    confirmation.value = ''
    writeError.value = '请选择配送员和有效的北京时间日期。'
    return
  }
  await save(() => postJson('/staff/shifts', {
    workerId: workerId.value, serviceDate: day, code: 'DAY',
  }), '当日在岗已登记。')
}

function changeStatus(member: Member) {
  const leave = member.status === 'ON_DUTY'
  return save(() => postJson(`/staff/shifts/${member.shiftId}/members/${member.workerId}/duty-status`, {
    status: leave ? 'ON_LEAVE' : 'ON_DUTY', expectedVersion: member.version,
  }), leave ? `${member.displayName}已登记请假。` : `${member.displayName}已恢复在岗。`, true)
}

watch(() => props.date, (nextDate) => {
  serviceDate.value = nextDate
  members.value = null
  void loadMembers(1)
}, { immediate: true })
onMounted(() => void loadCouriers(1))
onBeforeUnmount(() => {
  memberRequest?.abort()
  lifetime.abort()
})
</script>

<template>
  <section class="scheduling" aria-labelledby="scheduling-title">
    <h3 id="scheduling-title">当日排班与请假</h3>
    <p v-if="conflictingWorkers.length" class="error" role="alert">
      检测到同日同时存在在岗与请假记录（{{ conflictingWorkers.join('、') }}），系统已保守限制领件，请核对并统一状态。
    </p>
    <p v-if="memberLoading" role="status">正在查询排班</p>
    <p v-if="memberError" class="error" role="alert">{{ memberError }}</p>
    <button v-if="memberError" type="button" :disabled="memberLoading" @click="loadMembers(members?.page ?? 1)">重新查询排班</button>
    <ul v-if="members?.items.length" class="shift-members">
      <li v-for="member in members.items" :key="`${member.shiftId}/${member.workerId}`">
        <div>
          <strong>{{ member.displayName }}</strong> · {{ formatShiftCode(member.code) }} · {{ member.status === 'ON_LEAVE' ? '请假' : '在岗' }}
          <div>{{ stationTime.formatRange(member.startsAt, member.endsAt) }}</div>
        </div>
        <button
          type="button" :disabled="saving || memberLoading || !!memberError"
          :aria-label="`${member.status === 'ON_DUTY' ? '登记请假' : '恢复在岗'} · ${member.displayName}`"
          @click="changeStatus(member)"
        >{{ member.status === 'ON_DUTY' ? '登记请假' : '恢复在岗' }}</button>
      </li>
    </ul>
    <p v-else-if="members && !memberLoading">所选日期没有已登记的出勤人员。</p>
    <div v-if="members && members.total > members.pageSize" class="actions">
      <button type="button" :disabled="memberLoading || saving || members.page <= 1" @click="loadMembers(members.page - 1)">排班上一页</button>
      <button type="button" :disabled="memberLoading || saving || members.page * members.pageSize >= members.total" @click="loadMembers(members.page + 1)">排班下一页</button>
    </div>
    <details>
      <summary>安排当日在岗</summary>
      <form class="schedule-form" @submit.prevent="schedule">
        <label>配送员
          <select v-model="workerId" required :disabled="courierLoading || saving">
            <option disabled value="">请选择</option>
            <option v-for="courier in couriers?.items" :key="courier.id" :value="courier.id">{{ courier.displayName }}</option>
          </select>
        </label>
        <label>业务日期（北京时间） <input v-model="serviceDate" type="date" required></label>
        <div v-if="couriers && couriers.total > couriers.pageSize" class="actions">
          <button type="button" :disabled="courierLoading || saving || couriers.page <= 1" @click="loadCouriers(couriers.page - 1)">人员上一页</button>
          <button type="button" :disabled="courierLoading || saving || couriers.page * couriers.pageSize >= couriers.total" @click="loadCouriers(couriers.page + 1)">人员下一页</button>
        </div>
        <p v-if="courierError" class="error" role="alert">{{ courierError }}</p>
        <button v-if="courierError" type="button" @click="loadCouriers(couriers?.page ?? 1)">重新查询配送员</button>
        <button :disabled="saving || courierLoading || !workerId">确认安排在岗</button>
      </form>
    </details>
    <p v-if="writeError" class="error" role="alert">{{ writeError }}</p>
    <p v-if="confirmation" role="status">{{ confirmation }}</p>
  </section>
</template>

<style scoped>
.scheduling { display: grid; gap: 8px; padding-top: 12px; border-top: 1px solid var(--c-border); }
h3 { margin: 0; font-size: 15px; }
.shift-members { list-style: none; padding: 0; margin: 0; display: grid; gap: 6px; }
.shift-members li {
  display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap;
  gap: 8px; padding: 8px 12px; border: 1px solid var(--c-border); border-radius: var(--radius-sm);
  background: var(--c-surface-2); font-size: 14px;
}
.shift-members li > div { display: grid; gap: 2px; }
.shift-members li > div > div { font-size: 12px; color: var(--c-muted); font-family: var(--font-mono); }
.schedule-form { display: grid; gap: 8px; max-width: 390px; margin-top: 8px; }
.schedule-form label { display: grid; gap: 4px; font-size: 13px; font-weight: 500; }
.schedule-form select { min-height: 40px; font: inherit; }
.actions { display: flex; gap: 8px; }
details { padding: 10px 12px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); }
summary { cursor: pointer; font-size: 14px; }
</style>
