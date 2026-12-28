<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError, requestJson } from './api'
import StationSchedulingPanel from './StationSchedulingPanel.vue'

interface Page<T> { items: T[]; page: number; pageSize: number; total: number }
interface Worker { id: string; displayName: string }
interface Area { id: string; code: string; name: string; regularWorker: Worker | null }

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
            <tr><th scope="col">片区</th><th scope="col">常规负责人</th></tr>
          </thead>
          <tbody>
            <tr v-for="area in areas.items" :key="area.id">
              <th scope="row">{{ area.name }}</th>
              <td>{{ area.regularWorker?.displayName ?? '未配置' }}</td>
            </tr>
          </tbody>
        </table>
        <p v-if="areaLoading" role="status">正在查询片区</p>
        <p v-else-if="areas && !areas.total">当前没有启用片区。</p>
        <p v-if="areaError" role="alert" class="error">{{ areaError }}</p>
        <button v-if="areaError && !areas" type="button" :disabled="areaLoading" @click="loadAreas(1)">重查片区</button>
        <div v-if="areas && areas.total > areas.pageSize" class="pager">
          <button type="button" :disabled="areaLoading || areas.page <= 1" @click="loadAreas(areas.page - 1)">上一页</button>
          <button type="button" :disabled="areaLoading || areas.page * areas.pageSize >= areas.total" @click="loadAreas(areas.page + 1)">下一页</button>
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
@media (max-width: 560px) {
  .station-results.dispatcher { grid-template-columns: minmax(0, 1fr); }
}
</style>
