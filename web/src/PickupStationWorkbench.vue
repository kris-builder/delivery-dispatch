<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { requestJson } from './api'
import TransferHandoverPanel from './TransferHandoverPanel.vue'
import { stationsPath, useStationActions, type Page } from './stationApi'

const props = defineProps<{ stationId: string; leader: boolean }>()
const emit = defineEmits<{ 'session-expired': [] }>()
const { busy, error, status, write, run } = useStationActions(() => emit('session-expired'))
const base = `${stationsPath}/${props.stationId}`
type Inventory = { parcelId: string; waybillNo: string; status: 'RECEIVED' | 'READY' }
type Action = 'shelvings' | 'pickup-confirmations'
const inventory = ref<Page<Inventory> | null>(null)
const search = ref('')
const phoneSearch = ref('')
const filter = ref('')
const waybill = ref('')
const scanInput = ref<HTMLInputElement | null>(null)
const action = ref<Action>('shelvings')
const pickupCode = ref('')
const manualVerified = ref(false)
const actionLabels = {
  shelvings: '确认可取',
  'pickup-confirmations': '核销自取',
}
function setAction(next: Action) {
  action.value = next
  manualVerified.value = false
  pickupCode.value = ''
}

async function load(page: number) {
  const query = new URLSearchParams({ page: String(page) })
  if (search.value.trim()) query.set('waybillNo', search.value.trim())
  if (phoneSearch.value.trim()) query.set('phone', phoneSearch.value.trim())
  if (filter.value) query.set('status', filter.value)
  inventory.value = await requestJson<Page<Inventory>>(`${base}/inventory?${query}`)
}

function refresh(page = 1) {
  return run(() => load(page))
}

onMounted(() => refresh())

async function submit() {
  let saved = false
  await run(async () => {
    const data: { waybillNo: string; pickupCode?: string; manualVerified?: boolean } = { waybillNo: waybill.value.trim() }
    if (action.value === 'pickup-confirmations') {
      if (pickupCode.value.trim()) data.pickupCode = pickupCode.value.trim()
      else if (manualVerified.value) data.manualVerified = true
      else throw new Error('请填写取件码或确认已完成当面核验。')
    }
    await write(`${base}/${action.value}`, data)
    saved = true
    status.value = `${data.waybillNo} · ${actionLabels[action.value]}已登记。`
    manualVerified.value = false
    waybill.value = pickupCode.value = ''
    await load(1)
  })
  await nextTick()
  if (saved) scanInput.value?.focus()
  else scanInput.value?.select()
}
</script>

<template>
  <div class="transfer-stack station-workbench">
    <h1>驿站工作台</h1>
    <TransferHandoverPanel v-if="leader" role="leader" @changed="refresh()"
                           @session-expired="emit('session-expired')" />
    <section class="panel transfer-stack" aria-label="驿站扫码作业">
      <h2>驿站扫码作业</h2>
      <p v-if="error" class="error" role="alert">{{ error }}</p>
      <p v-if="status" role="status">{{ status }}</p>
      <form @submit.prevent="submit">
        <fieldset :disabled="busy">
          <div v-if="leader" class="action-tabs" role="tablist" aria-label="驿站扫码操作">
            <button v-for="(label, value) in actionLabels" :key="value" type="button" role="tab"
              :aria-selected="action === value" :class="{ active: action === value }"
              @click="setAction(value)">{{ label }}</button>
          </div>
          <label>本站实物运单 <input ref="scanInput" v-model="waybill" @input="manualVerified = false" maxlength="64" required></label>
          <label v-if="action === 'pickup-confirmations'">取件码
            <input v-model.trim="pickupCode" @input="manualVerified = false" type="text" inputmode="numeric" maxlength="6" pattern="[0-9]{6}" autocomplete="off">
          </label>
          <label v-if="action === 'pickup-confirmations' && !pickupCode">
            <input v-model="manualVerified" type="checkbox" required>已当面核验运单和收件人手机号
          </label>
          <button type="submit">{{ actionLabels[action] }}</button>
        </fieldset>
      </form>
    </section>
    <details class="panel station-lookup" aria-label="本站包裹核对">
      <summary>按需核对本站包裹 <span v-if="inventory" class="muted">本站包裹 {{ inventory.total }} 件</span></summary>
      <form @submit.prevent="refresh()">
        <fieldset class="transfer-row" :disabled="busy">
          <label>运单号 <input v-model="search" maxlength="64"></label>
          <label>手机尾号 <input v-model="phoneSearch" maxlength="11" inputmode="numeric" placeholder="收件人手机尾号"></label>
          <label>取件状态
            <select v-model="filter">
              <option value="">全部</option>
              <option value="RECEIVED">已实收待确认</option>
              <option value="READY">可取件</option>
            </select>
          </label>
          <button type="submit">核对包裹</button>
        </fieldset>
      </form>
      <template v-if="inventory">
        <ul class="transfer-list">
          <li v-for="item in inventory.items" :key="item.parcelId">
            <code>{{ item.waybillNo }}</code> · {{ item.status === 'READY' ? '可取件' : '已实收待确认' }}
          </li>
        </ul>
        <div v-if="inventory.total > inventory.pageSize" class="transfer-row">
          <button type="button" :disabled="busy || inventory.page <= 1" @click="refresh(inventory.page - 1)">上一页</button>
          <span>第 {{ inventory.page }} 页</span>
          <button type="button" :disabled="busy || inventory.page * inventory.pageSize >= inventory.total"
                  @click="refresh(inventory.page + 1)">下一页</button>
        </div>
      </template>
    </details>

  </div>
</template>

<style scoped>
.station-lookup summary { cursor: pointer; font-weight: 600; }
.station-lookup summary span { margin-left: 8px; font-size: 12px; font-weight: 400; }
.station-lookup form { margin-top: 12px; }
.transfer-list { padding-left: 0; list-style: none; }
.transfer-list li {
  padding: 8px 12px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface-2);
  font-size: 13px;
}
.transfer-list code { font-weight: 600; font-size: 14px; }
input { font-family: var(--font-mono); letter-spacing: .03em; }
button[type='submit'] { min-height: 46px; font-size: 15px; }
.action-tabs { display: flex; gap: 6px; flex-wrap: wrap; margin-bottom: 4px; }
.action-tabs button {
  min-height: 40px; padding: 6px 14px; font-size: 14px; font-weight: 600;
  border: 1px solid var(--c-border); border-radius: var(--radius-sm);
  background: var(--c-surface-2); color: var(--c-muted);
}
.action-tabs button.active { border-color: var(--c-brand); background: var(--c-brand-soft); color: var(--c-brand-strong); }

.station-workbench { gap: 12px; }
.station-workbench > h1 { font-size: 22px; margin: 3px 0; }
.station-workbench .panel { border-radius: 10px; }
.station-workbench .action-tabs { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px; }
.station-workbench .action-tabs button { min-height: 44px; }
.station-workbench .station-lookup summary { display: flex; justify-content: space-between; align-items: center; gap: 5px; flex-wrap: wrap; }
@media (max-width: 600px) { .station-workbench > h1 { font-size: 20px; } .station-workbench .panel { padding: 13px; } }

</style>
