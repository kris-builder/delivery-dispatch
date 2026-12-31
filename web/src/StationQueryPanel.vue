<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import StationSchedulingPanel from './StationSchedulingPanel.vue'

interface Page<T> { items: T[]; page: number; pageSize: number; total: number }
interface Worker { id: string; displayName: string }
interface Area { id: string; code: string; name: string; regularWorker: Worker | null }
interface FixedOwner { areaId: string; workerId: string | null; version: string | null }

function todayBeijingDate(): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  }).formatToParts(new Date())
  const byType = Object.fromEntries(parts.map((part) => [part.type, part.value]))
  return `${byType.year}-${byType.month}-${byType.day}`
}

const props = defineProps<{ dispatcher: boolean }>()
const emit = defineEmits<{ sessionExpired: [] }>()
const lifetime = new AbortController()
const areas = ref<Page<Area> | null>(null)
const workers = ref<Page<Worker> | null>(null)
const areaLoading = ref(false)
const workerLoading = ref(false)
const areaError = ref('')
const workerError = ref('')
const dateInput = ref(todayBeijingDate())
const currentDate = ref('')
const editing = ref<Area | null>(null)
const owner = ref<FixedOwner | null>(null)
const ownerChoices = ref<Worker[]>([])
const proposedWorker = ref('')
const ownerLoading = ref(false)
const ownerSaving = ref(false)
const ownerError = ref('')
const ownerStatus = ref('')
const pendingOwnerKeys = new Map<string, string>()

async function editOwner(area: Area) {
  if (!props.dispatcher || areaLoading.value || ownerLoading.value || ownerSaving.value) return
  editing.value = area
  owner.value = null
  ownerChoices.value = []
  ownerError.value = ''
  ownerStatus.value = ''
  ownerLoading.value = true
  try {
    const current = await requestJson<FixedOwner>('/staff/areas/' + area.id + '/fixed-owner', { signal: lifetime.signal })
    const eligible: Worker[] = []
    for (let page = 1; ; page++) {
      const next = await requestJson<Page<Worker>>('/staff/shift-couriers?page=' + page + '&pageSize=100', { signal: lifetime.signal })
      eligible.push(...next.items)
      if (next.page * next.pageSize >= next.total) break
    }
    if (lifetime.signal.aborted) return
    owner.value = current
    ownerChoices.value = eligible
    proposedWorker.value = eligible.some(worker => worker.id === current.workerId) ? current.workerId! : ''
  } catch (reason) {
    ownerError.value = reportError(reason)
  } finally {
    ownerLoading.value = false
  }
}

async function saveOwner() {
  if (!props.dispatcher || ownerLoading.value || ownerSaving.value || !editing.value || !owner.value ||
      !proposedWorker.value || proposedWorker.value === owner.value.workerId) return
  const area = editing.value
  const path = '/staff/areas/' + area.id + '/fixed-owner'
  const body = { workerId: proposedWorker.value, expectedVersion: owner.value.version }
  const signature = JSON.stringify([path, body])
  const key = pendingOwnerKeys.get(signature) ?? crypto.randomUUID()
  pendingOwnerKeys.set(signature, key)
  ownerSaving.value = true
  ownerError.value = ''
  ownerStatus.value = ''
  try {
    await postJson<FixedOwner>(path, body, { operationKey: key, signal: lifetime.signal })
    pendingOwnerKeys.delete(signature)
    if (lifetime.signal.aborted) return
    editing.value = null
    owner.value = null
    ownerStatus.value = '固定负责人已修改，仅影响后续新自动分配件。'
    await loadAreas(areas.value?.page ?? 1)
  } catch (reason) {
    // On ambiguous transport/server failures retain the same request key for an identical retry.
    if (reason instanceof ApiError && reason.status < 500) pendingOwnerKeys.delete(signature)
    ownerError.value = reportError(reason)
  } finally {
    ownerSaving.value = false
  }
}

function reportError(reason: unknown) {
  if (lifetime.signal.aborted) return ''
  if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
  return reason instanceof ApiError ? reason.message : '查询失败，请重试。'
}

async function loadAreas(page: number) {
  areaLoading.value = true
  areaError.value = ''
  try {
    areas.value = await requestJson<Page<Area>>(`/staff/areas?page=${page}`, { signal: lifetime.signal })
  } catch (reason) {
    areaError.value = reportError(reason)
  } finally {
    areaLoading.value = false
  }
}

async function loadWorkers(page: number, date: string) {
  workerLoading.value = true
  workerError.value = ''
  try {
    const query = new URLSearchParams({ date, page: String(page) })
    workers.value = await requestJson<Page<Worker>>(`/staff/workers?${query}`, { signal: lifetime.signal })
    currentDate.value = date
  } catch (reason) {
    workerError.value = reportError(reason)
  } finally {
    workerLoading.value = false
  }
}

function queryWorkers() {
  const date = dateInput.value.trim()
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) {
    workerError.value = '请选择有效的北京时间日期。'
    return
  }
  void loadWorkers(1, date)
}

function queryToday() {
  dateInput.value = todayBeijingDate()
  queryWorkers()
}

onMounted(() => {
  void loadAreas(1)
  if (props.dispatcher) queryWorkers()
})
onBeforeUnmount(() => lifetime.abort())
</script>

<template>
  <section class="panel station" aria-labelledby="station-title">
    <h2 id="station-title">{{ dispatcher ? '片区与当日出勤' : '本网点片区' }}</h2>
    <div class="station-results" :class="{ dispatcher }">
      <section aria-label="启用片区">
        <table v-if="areas?.items.length">
          <caption>启用片区</caption>
          <thead>
            <tr><th scope="col">片区</th><th scope="col">固定负责人</th><th v-if="dispatcher" scope="col">操作</th></tr>
          </thead>
          <tbody>
            <tr v-for="area in areas.items" :key="area.id">
              <th scope="row">{{ area.name }}</th>
              <td>{{ area.regularWorker?.displayName ?? '未配置' }}</td>
              <td v-if="dispatcher"><button type="button" :disabled="areaLoading || ownerLoading || ownerSaving"
                :aria-label="'修改固定片区负责人 · ' + area.name" @click="editOwner(area)">修改</button></td>
            </tr>
          </tbody>
        </table>
        <form v-if="dispatcher && editing" class="owner-editor" aria-label="修改固定片区负责人" @submit.prevent="saveOwner">
          <h3>修改固定片区负责人 · {{ editing.name }}</h3>
          <p class="hint">仅影响修改后新自动分配件，不修改已分配或派送中的运单。当日在岗替班人仍优先；请假人员仍不参与当日新分配。</p>
          <p v-if="ownerLoading" role="status">正在查询最新负责人及可选配送员</p>
          <p v-if="ownerError" role="alert" class="error">{{ ownerError }}</p>
          <template v-if="owner && !ownerLoading">
            <p>当前固定负责人：{{ ownerChoices.find(w => w.id === owner?.workerId)?.displayName
              ?? (owner.workerId ? '原负责人（当前不可选）' : '未配置') }}</p>
            <label>新固定负责人
              <select v-model="proposedWorker" required :disabled="ownerSaving">
                <option value="" disabled>请选择配送员</option>
                <option v-for="worker in ownerChoices" :key="worker.id" :value="worker.id">{{ worker.displayName }}</option>
              </select>
            </label>
            <button type="submit" :disabled="ownerSaving || !proposedWorker || proposedWorker === owner.workerId">保存固定负责人</button>
          </template>
          <button v-if="ownerError" type="button" :disabled="ownerLoading || ownerSaving" @click="editOwner(editing)">重新读取负责人</button>
          <button type="button" :disabled="ownerLoading || ownerSaving" @click="editing = null; ownerError = ''">取消</button>
        </form>
        <p v-if="ownerStatus" role="status">{{ ownerStatus }}</p>
        <p v-if="areaLoading" role="status">正在查询片区</p>
        <p v-else-if="areas && !areas.total">当前没有启用片区。</p>
        <p v-if="areaError" role="alert" class="error">{{ areaError }}</p>
        <button v-if="areaError" type="button" :disabled="areaLoading || ownerSaving" @click="loadAreas(areas?.page ?? 1)">重查片区</button>
        <div v-if="areas && areas.total > areas.pageSize" class="pager">
          <button type="button" :disabled="areaLoading || ownerLoading || ownerSaving || areas.page <= 1" @click="loadAreas(areas.page - 1)">上一页</button>
          <button type="button" :disabled="areaLoading || ownerLoading || ownerSaving || areas.page * areas.pageSize >= areas.total" @click="loadAreas(areas.page + 1)">下一页</button>
        </div>
      </section>
      <section v-if="dispatcher" class="roster" aria-labelledby="roster-title">
        <h3 id="roster-title">当日在岗配送员</h3>
        <form class="query" @submit.prevent="queryWorkers">
          <label>业务日期（北京时间） <input v-model="dateInput" required type="date"></label>
          <button :disabled="workerLoading">查出勤</button>
          <button type="button" :disabled="workerLoading" @click="queryToday">今天</button>
        </form>
        <p v-if="workerLoading" role="status">正在查询当日在岗人员</p>
        <p v-if="workerError" role="alert" class="error">{{ workerError }}</p>
        <div v-if="workers" aria-live="polite">
          <p><time :datetime="currentDate">{{ currentDate }}（北京时间）</time> · {{ workers.total }} 人在岗</p>
          <ul v-if="workers.items.length">
            <li v-for="worker in workers.items" :key="worker.id">{{ worker.displayName }}</li>
          </ul>
          <div v-if="workers.total > workers.pageSize" class="pager">
            <button type="button" :disabled="workerLoading || workers.page <= 1" @click="loadWorkers(workers.page - 1, currentDate)">上一页</button>
            <button type="button" :disabled="workerLoading || workers.page * workers.pageSize >= workers.total" @click="loadWorkers(workers.page + 1, currentDate)">下一页</button>
          </div>
        </div>
      </section>
    </div>
    <StationSchedulingPanel
      v-if="dispatcher && currentDate"
      :date="currentDate"
      @updated="loadWorkers(1, currentDate)"
      @session-expired="emit('sessionExpired')"
    />
  </section>
</template>

<style scoped>
.station, .roster { display: grid; gap: 10px; }
.station-results { display: grid; gap: 14px; align-items: start; }
.station-results.dispatcher { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
table { width: 100%; border-collapse: collapse; }
caption, h3 { margin: 0 0 5px; text-align: left; font-size: 15px; font-weight: 700; }
th, td { text-align: left; padding: 6px 8px 6px 0; border-bottom: 1px solid var(--c-border); }
thead th { color: var(--c-muted); font-weight: 500; font-family: var(--font-mono); font-size: 12px; letter-spacing: .04em; border-bottom: 2px solid var(--c-text); }
tbody th { font-weight: 500; }
.query { display: flex; flex-wrap: wrap; gap: 6px; align-items: end; }
.query label { display: grid; gap: 4px; min-width: 0; }
.roster ul { margin: 5px 0 0; padding-left: 22px; }
.pager { display: flex; gap: 6px; margin-top: 8px; }
.owner-editor { display: grid; gap: 8px; margin-top: 8px; padding: 10px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); }
.owner-editor .hint { margin: 0; font-size: 12px; color: var(--c-muted); }
@media (max-width: 560px) {
  .station-results.dispatcher { grid-template-columns: minmax(0, 1fr); }
}

.station { container-type: inline-size; padding: 17px; gap: 15px; border-radius: 10px; }
.station-results.dispatcher { grid-template-columns: minmax(0, 1fr); gap: 14px; }
.station-results > section { min-width: 0; }
.station-results > section + section { border-top: 1px solid var(--c-border); padding-top: 14px; }
.station-results table { font-size: 13px; }
.station-results caption { margin-bottom: 9px; }
.station-results thead th { font-family: inherit; letter-spacing: 0; background: var(--c-surface-2); border-bottom: 1px solid var(--c-border); font-weight: 600; }
.station-results :is(th,td) { padding: 9px 6px; }
.station-results td button { white-space: nowrap; min-height: 31px; font-size: 12px; padding: 4px 8px; color: var(--c-brand-strong); }
.owner-editor { background: var(--c-surface-2); padding: 13px; border-radius: 9px; }
.owner-editor label { font-size: 13px; }
.owner-editor select { max-width: 100%; }
.roster .query { align-items: end; }
.roster .query label { flex: 1 1 140px; font-size: 12px; }
.roster .query input { width: 100%; min-height: 36px; }
.roster .query button { min-height: 36px; font-size: 12px; padding: 5px 10px; }
.roster ul { display: flex; flex-wrap: wrap; gap: 5px; margin: 8px 0 0; padding: 0; list-style: none; font-size: 12px; }
.roster ul li { padding: 3px 8px; border-radius: 5px; background: var(--c-green-soft); color: var(--c-green-strong); }
@container (min-width: 550px) {
  .station-results.dispatcher { grid-template-columns: minmax(0, 1.12fr) minmax(0, .88fr); }
  .station-results > section + section { border-top: 0; border-left: 1px solid var(--c-border); padding: 0 0 0 13px; }
}

</style>
