<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { ApiError, requestJson } from './api'
import { createStationTime } from './stationTime'

interface WorkloadItem {
  employeeId: string
  employeeName: string
  role: string
  sortCount: number
  deliveredCount: number
  openIssueCount: number
}

interface Workload {
  businessDate: string
  items: WorkloadItem[]
}

withDefaults(defineProps<{ team?: boolean }>(), { team: false })
const emit = defineEmits<{ sessionExpired: [] }>()
const stationTime = createStationTime()
const businessDate = ref(stationTime.nowInput().slice(0, 10))
const result = ref<Workload | null>(null)
const error = ref('')
const loading = ref(false)
let active: AbortController | undefined

const roleNames: Record<string, string> = {
  NETWORK_DISPATCHER: '网点调度',
  NETWORK_OPERATOR: '网点操作员',
  NETWORK_COURIER: '网点配送员',
  PICKUP_STATION_LEADER: '驿站站长',
  PICKUP_STATION_SORTER: '驿站分拣员',
}

async function load() {
  active?.abort()
  result.value = null
  error.value = ''
  if (!businessDate.value) {
    loading.value = false
    return
  }
  const current = active = new AbortController()
  loading.value = true
  try {
    const query = new URLSearchParams({ businessDate: businessDate.value })
    const data = await requestJson<Workload>(`/staff/workload?${query}`, { signal: current.signal })
    if (!current.signal.aborted) result.value = data
  } catch (reason) {
    if (current.signal.aborted) return
    if (reason instanceof ApiError && reason.status === 401) emit('sessionExpired')
    else error.value = reason instanceof ApiError ? reason.message : '暂时无法读取作业量，请重试。'
  } finally {
    if (!current.signal.aborted) loading.value = false
  }
}

onMounted(() => { void load() })
onUnmounted(() => active?.abort())
</script>

<template>
  <section class="workload" :class="{ panel: team }" :aria-label="team ? '人员作业量' : '我的作业量'">
    <h2 v-if="team">人员作业量</h2>
    <form class="workload-controls" @submit.prevent="load">
      <label>作业日期（北京时间）<input v-model="businessDate" type="date" required></label>
      <button type="submit" :disabled="loading || !businessDate">{{ loading ? '查询中…' : '查询作业量' }}</button>
    </form>
    <p class="muted">分拣和有效妥投按所选日期统计，结果更正后按仍有效的记录计数。异常仅指当前明确归属该员工的未结工单，未归属工单不累计到个人，也不代表员工过错。</p>
    <p v-if="loading" role="status">正在读取作业量…</p>
    <p v-else-if="error" class="error" role="alert">{{ error }}</p>
    <template v-else-if="result">
      <p class="muted">统计日期：<time :datetime="result.businessDate">{{ result.businessDate }}</time></p>
      <p v-if="!result.items.length" role="status">没有可查看的作业记录。</p>
      <div v-else-if="team" class="workload-table">
        <table>
          <thead><tr><th scope="col">人员</th><th scope="col">有效分拣</th><th scope="col">有效妥投</th><th scope="col">当前未结异常</th></tr></thead>
          <tbody>
            <tr v-for="item in result.items" :key="item.employeeId" :data-workload-employee="item.employeeId">
              <th scope="row">{{ item.employeeName }} <small class="muted">{{ roleNames[item.role] ?? item.role }}</small></th>
              <td data-workload-sort>{{ item.sortCount }}</td><td data-workload-delivered>{{ item.deliveredCount }}</td><td>{{ item.openIssueCount }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <dl v-else-if="result.items[0]" class="workload-self">
        <div><dt>有效分拣</dt><dd>{{ result.items[0].sortCount }}</dd></div>
        <div><dt>有效妥投</dt><dd>{{ result.items[0].deliveredCount }}</dd></div>
        <div><dt>当前未结异常</dt><dd>{{ result.items[0].openIssueCount }}</dd></div>
      </dl>
    </template>
  </section>
</template>

<style scoped>
.workload { display: grid; gap: 12px; min-width: 0; }
.workload h2, .workload p { margin: 0; }
.workload-controls { display: flex; flex-wrap: wrap; align-items: end; gap: 8px; }
.workload-controls label { display: grid; gap: 4px; }
.workload-table { overflow-x: auto; }
.workload-table table { width: 100%; border-collapse: collapse; min-width: 350px; }
.workload-table th, .workload-table td { padding: 8px; text-align: left; border-bottom: 1px solid var(--c-border); }
.workload-table th small { font-weight: normal; white-space: nowrap; }
.workload-self { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; margin: 0; }
.workload-self > div { padding: 8px 4px; text-align: center; border: 1px solid var(--c-border); border-radius: var(--radius-sm); }
.workload-self dt { font-size: 12px; }
.workload-self dd { margin: 2px 0 0; font-size: 20px; font-weight: 700; }
</style>
