<script setup lang="ts">
import { nextTick, onMounted, ref } from 'vue'
import { requestJson } from './api'
import TransferHandoverPanel from './TransferHandoverPanel.vue'
import { stationsPath, useStationActions, type Page } from './stationApi'

const props = defineProps<{ stationId: string; leader: boolean }>()
const emit = defineEmits<{ 'session-expired': [] }>()
const { busy, error, status, write, run } = useStationActions(() => emit('session-expired'))
const base = `${stationsPath}/${props.stationId}`
type Inventory = { parcelId: string; waybillNo: string; shelf: string | null; status: 'RECEIVED' | 'READY'; homeRequested: boolean }
type Action = 'shelvings' | 'pickup-confirmations' | 'home-delivery-requests'
const inventory = ref<Page<Inventory> | null>(null)
const search = ref('')
const phoneSearch = ref('')
const filter = ref('')
const waybill = ref('')
const scanInput = ref<HTMLInputElement | null>(null)
const action = ref<Action>('shelvings')
const pickupCode = ref('')
const manualVerified = ref(false)
const shelf = ref('')
const reason = ref('')
const actionLabels = {
  shelvings: '上架备货',
  'pickup-confirmations': '核销自取',
  'home-delivery-requests': '改上门诉求',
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
    const data: { waybillNo: string; pickupCode?: string; manualVerified?: boolean; shelf?: string; reason?: string } = { waybillNo: waybill.value.trim() }
    if (action.value === 'shelvings' && shelf.value.trim()) data.shelf = shelf.value.trim()
    if (action.value === 'pickup-confirmations') {
      if (pickupCode.value.trim()) data.pickupCode = pickupCode.value.trim()
      else if (manualVerified.value) data.manualVerified = true
      else throw new Error('请填写取件码或确认已完成当面核验。')
    }
    if (action.value === 'home-delivery-requests') data.reason = reason.value.trim()
    await write(`${base}/${action.value}`, data)
    saved = true
    status.value = action.value === 'home-delivery-requests'
      ? `${data.waybillNo} · 改上门诉求已登记，待网点跟进；当前自取保管与约定不变。`
      : `${data.waybillNo} · ${actionLabels[action.value]}已登记。`
    manualVerified.value = false
    waybill.value = reason.value = pickupCode.value = ''
    await load(1)
  })
  await nextTick()
  if (saved) scanInput.value?.focus()
  else scanInput.value?.select()
}
</script>

<template>
  <div class="transfer-stack">
    <h1>驿站工作台</h1>
    <TransferHandoverPanel v-if="leader" role="leader" @changed="refresh()"
                           @session-expired="emit('session-expired')" />
    <section class="panel transfer-stack" aria-label="本站库存">
      <h2>本站库存</h2>
      <form @submit.prevent="refresh()">
        <fieldset class="transfer-row" :disabled="busy">
          <label>运单号 <input v-model="search" maxlength="64"></label>
          <label>手机尾号 <input v-model="phoneSearch" maxlength="11" inputmode="numeric" placeholder="收件人手机尾号"></label>
          <label>备货状态
            <select v-model="filter">
              <option value="">全部</option>
              <option value="RECEIVED">已实收待上架</option>
              <option value="READY">已备好待取</option>
            </select>
          </label>
          <button type="submit">查询库存</button>
        </fieldset>
      </form>
      <template v-if="inventory">
        <p>本站库存 {{ inventory.total }} 件</p>
        <ul class="transfer-list">
          <li v-for="item in inventory.items" :key="item.parcelId">
            <code>{{ item.waybillNo }}</code> · {{ item.status === 'READY' ? '已备好待取' : '已实收待上架' }}
            <template v-if="item.shelf"> · 货架 {{ item.shelf }}</template>
            <span v-if="item.homeRequested" class="home-request-badge">改上门待跟进</span>
          </li>
        </ul>
        <div v-if="inventory.total > inventory.pageSize" class="transfer-row">
          <button type="button" :disabled="busy || inventory.page <= 1" @click="refresh(inventory.page - 1)">上一页</button>
          <span>第 {{ inventory.page }} 页</span>
          <button type="button" :disabled="busy || inventory.page * inventory.pageSize >= inventory.total"
                  @click="refresh(inventory.page + 1)">下一页</button>
        </div>
      </template>
    </section>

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
          <label v-if="action === 'shelvings'">货架位置（选填） <input v-model="shelf" maxlength="128"></label>
          <label v-if="action === 'home-delivery-requests'">收件人诉求 <input v-model="reason" maxlength="500" required></label>
          <button type="submit">{{ actionLabels[action] }}</button>
        </fieldset>
      </form>
    </section>
  </div>
</template>

<style scoped>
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
.home-request-badge {
  margin-inline-start: 6px; padding: 1px 8px; font-size: 12px; font-weight: 600;
  color: #874009; background: #fff4db; border: 1px solid #f0d9a8; border-radius: 999px;
}
</style>
