<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { requestJson } from './api'
import TransferHandoverPanel from './TransferHandoverPanel.vue'
import { batchesPath, stationsPath, useStationActions, type Candidate, type Page } from './stationApi'

const props = defineProps<{ dispatcher: boolean }>()
const emit = defineEmits<{ 'session-expired': [] }>()
const { busy, error, status, write, run } = useStationActions(() => emit('session-expired'))
const handover = ref<InstanceType<typeof TransferHandoverPanel> | null>(null)
const stations = ref<{ id: string; code: string; name: string; address: string }[]>([])
const drivers = ref<{ id: string; workerNo: string; displayName: string }[]>([])
const areas = ref<{ id: string; code: string; name: string; active: boolean }[]>([])
const target = ref('')
const driver = ref('')
const scan = ref('')
const scanInput = ref<HTMLInputElement | null>(null)
const candidates = ref<Candidate[]>([])
const linkStation = ref(false)
const stationId = ref('')
const stationCode = ref('')
const stationName = ref('')
const areaId = ref('')
const address = ref('')
const workerNo = ref('')
const workerName = ref('')

async function all<T>(path: string) {
  const items: T[] = []
  for (let page = 1; ; page++) {
    const data = await requestJson<Page<T>>(`${path}?page=${page}&pageSize=100`)
    items.push(...data.items)
    if (items.length >= data.total || !data.items.length) return items
  }
}

async function roster() {
  const [sites, workers, deliveryAreas] = await Promise.all([
    all<(typeof stations.value)[number]>(stationsPath),
    all<(typeof drivers.value)[number]>('/staff/transfer-drivers'),
    all<(typeof areas.value)[number]>('/staff/areas'),
  ])
  stations.value = sites
  drivers.value = workers
  areas.value = deliveryAreas.filter(area => area.active)
}

onMounted(() => { if (props.dispatcher) void run(roster) })

function registerStation() {
  return run(async () => {
    const identity = linkStation.value ? { stationId: stationId.value.trim() }
      : { code: stationCode.value.trim(), name: stationName.value.trim() }
    await write(stationsPath, { ...identity, areaId: areaId.value, address: address.value.trim() })
    stationId.value = stationCode.value = stationName.value = address.value = ''
    status.value = '已登记驿站自取点。'
    await roster()
  })
}

function registerDriver() {
  return run(async () => {
    await write('/staff/transfer-drivers', { workerNo: workerNo.value.trim(), displayName: workerName.value.trim() })
    workerNo.value = workerName.value = ''
    status.value = '已登记转运司机档案。'
    await roster()
  })
}

async function addCandidate() {
  await run(async () => {
    const waybillNo = scan.value.trim()
    if (!waybillNo || !target.value) return
    const item = await requestJson<Candidate>(`${batchesPath}/candidates?${new URLSearchParams({
      targetUnitId: target.value, waybillNo,
    })}`)
    if (!candidates.value.some(existing => existing.parcelId === item.parcelId)) candidates.value.push(item)
    scan.value = ''
  })
  await nextTick()
  if (error.value) scanInput.value?.select()
  else scanInput.value?.focus()
}

function publish() {
  return run(async () => {
    const result = await write<{ id: string; batchNo: string }>(batchesPath, {
      targetUnitId: target.value,
      driverId: driver.value,
      items: candidates.value.map(({ parcelId, expectedParcelVersion }) => ({ parcelId, expectedParcelVersion })),
    })
    candidates.value = []
    status.value = `${result.batchNo} 已发布。`
    await handover.value?.loadBatch(result.id)
  })
}
</script>

<template>
  <div class="transfer-stack nt-root">
    <template v-if="dispatcher">
      <section class="panel transfer-stack" aria-label="驿站和转运司机名册">
        <div class="transfer-row">
          <h2>驿站和转运司机名册</h2>
          <button type="button" :disabled="busy" @click="run(roster)">刷新名册</button>
        </div>
        <p v-if="error" class="error" role="alert">{{ error }}</p>
        <p v-if="status" role="status">{{ status }}</p>
        <details>
          <summary>下属驿站（{{ stations.length }}）</summary>
          <ul class="transfer-list">
            <li v-for="site in stations" :key="site.id">{{ site.name }} · {{ site.code }} · {{ site.address }}</li>
          </ul>
          <form @submit.prevent="registerStation">
            <fieldset :disabled="busy">
              <legend>登记驿站自取点</legend>
              <label class="transfer-check"><input v-model="linkStation" type="checkbox"> 关联已有驿站</label>
              <label v-if="linkStation">已有驿站 ID <input v-model="stationId" inputmode="numeric" pattern="[0-9]+" required></label>
              <template v-else>
                <label>驿站编码 <input v-model="stationCode" maxlength="32" required></label>
                <label>驿站名称 <input v-model="stationName" maxlength="128" required></label>
              </template>
              <label>所属片区
                <select v-model="areaId" required>
                  <option value="">选择片区</option>
                  <option v-for="area in areas" :key="area.id" :value="area.id">{{ area.name }} · {{ area.code }}</option>
                </select>
              </label>
              <label>取件地址 <input v-model="address" maxlength="512" required></label>
              <button type="submit">登记驿站</button>
            </fieldset>
          </form>
        </details>
        <details>
          <summary>转运司机（{{ drivers.length }}）</summary>
          <ul class="transfer-list">
            <li v-for="worker in drivers" :key="worker.id">{{ worker.displayName }} · {{ worker.workerNo }}</li>
          </ul>
          <form @submit.prevent="registerDriver">
            <fieldset :disabled="busy">
              <legend>登记转运司机</legend>
              <label>司机工号 <input v-model="workerNo" maxlength="64" required></label>
              <label>司机姓名 <input v-model="workerName" maxlength="128" required></label>
              <button type="submit">登记司机</button>
            </fieldset>
          </form>
        </details>
      </section>

      <section class="panel transfer-stack" aria-label="发布自取分拨">
        <h2>发布自取分拨</h2>
        <form @submit.prevent="addCandidate">
          <fieldset :disabled="busy">
            <label>目标驿站
              <select v-model="target" required @change="candidates = []">
                <option value="">选择目标驿站</option>
                <option v-for="site in stations" :key="site.id" :value="site.id">{{ site.name }} · {{ site.code }}</option>
              </select>
            </label>
            <label>分拨扫码 <input ref="scanInput" v-model="scan" maxlength="64" required></label>
            <button type="submit">加入分拨清单</button>
          </fieldset>
        </form>
        <form @submit.prevent="publish">
          <fieldset :disabled="busy">
            <label>指派司机
              <select v-model="driver" required>
                <option value="">选择转运司机</option>
                <option v-for="worker in drivers" :key="worker.id" :value="worker.id">{{ worker.displayName }} · {{ worker.workerNo }}</option>
              </select>
            </label>
            <p>待发布 {{ candidates.length }} 件</p>
            <ul class="transfer-list">
              <li v-for="item in candidates" :key="item.parcelId" class="transfer-row">
                <code>{{ item.waybillNo }}</code>
                <button type="button" :aria-label="`移除 ${item.waybillNo}`"
                        @click="candidates = candidates.filter(row => row !== item)">
移除
</button>
              </li>
            </ul>
            <p v-if="error" class="error">{{ error }}</p>
            <p v-if="status">{{ status }}</p>
            <button type="submit" :disabled="!candidates.length">发布分拨</button>
          </fieldset>
        </form>
      </section>
    </template>
    <TransferHandoverPanel ref="handover" :role="dispatcher ? 'dispatcher' : 'operator'"
                           @session-expired="emit('session-expired')" />
  </div>
</template>

<style scoped>
/* 宽屏：名册 / 发布分拨 双栏并排，交接横贯整行，避免整宽长条表单 */
@media (min-width: 921px) {
  .nt-root { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); align-items: start; }
  .nt-root > :last-child { grid-column: 1 / -1; }
}
details {
  padding: 10px 12px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
}
details summary { font-size: 14px; }
details[open] { display: grid; gap: 10px; }
.transfer-list { padding-left: 0; list-style: none; }
.transfer-list li {
  padding: 6px 10px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface);
  font-size: 13px;
}
.transfer-list code { font-weight: 600; }
legend { font-size: 13px; font-weight: 600; color: var(--c-muted); padding: 0; }
</style>
