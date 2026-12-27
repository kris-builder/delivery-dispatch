<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ApiError, postJson, requestJson, sessionChangeKey, showcaseAvailable } from './api'
import { DEMO_ROLES, type DemoRole } from './demoData'
import { notify } from './toast'
import ToastHost from './ToastHost.vue'
import PhoneShell from './PhoneShell.vue'
import StationQueryPanel from './StationQueryPanel.vue'
import InboundBatchPanel from './InboundBatchPanel.vue'
import WaybillLookupPanel from './WaybillLookupPanel.vue'
import AreaRulePanel from './AreaRulePanel.vue'
import CourierWorkbenchPanel from './CourierWorkbenchPanel.vue'
import StationReturnPanel from './StationReturnPanel.vue'
import NetworkTransferPanel from './NetworkTransferPanel.vue'
import TransferHandoverPanel from './TransferHandoverPanel.vue'
import AreaAssignmentPanel from './AreaAssignmentPanel.vue'
import SortCreditsPanel from './SortCreditsPanel.vue'
import SettlementLedgerPanel from './SettlementLedgerPanel.vue'
import DispatchOverviewPanel from './DispatchOverviewPanel.vue'
import ObservabilityPanel from './ObservabilityPanel.vue'
import ParcelBoardPanel from './ParcelBoardPanel.vue'
import { listStaffParcels, type ParcelFilter } from './parcelBoard'
import TransferDriverWorkbench from './TransferDriverWorkbench.vue'
import PickupStationWorkbench from './PickupStationWorkbench.vue'

interface EmployeeSession {
  type: 'EMPLOYEE'
  employeeId: string
  role: keyof typeof roleNames
  unitId: string
  unitName: string
  networkId: string
  workerId: string | null
  mustChangePassword: boolean
}

const roleNames = {
  NETWORK_DISPATCHER: '网点调度',
  NETWORK_OPERATOR: '网点操作员',
  NETWORK_COURIER: '网点配送员',
  NETWORK_TRANSFER_DRIVER: '网点转运司机',
  PICKUP_STATION_SORTER: '驿站分拣员',
  PICKUP_STATION_LEADER: '驿站站长',
}

const employee = ref<EmployeeSession | null>(null)
const courierWorkbench = ref<InstanceType<typeof CourierWorkbenchPanel> | null>(null)
const showCourierLedger = ref(false)
const recipientConnected = ref(false)
const loading = ref(true)
const working = ref(false)
const error = ref('')
const loginName = ref('')
const password = ref('')
const showcase = ref(false)
const passwordInput = ref<HTMLInputElement | null>(null)
const temporaryPassword = ref('')
const newPassword = ref('')

const consoleView = ref<'overview' | 'parcels' | 'inbound' | 'transfers' | 'settlement' | 'station' | 'observability'>('overview')
const boardFilter = ref<ParcelFilter>()
function gotoConsole(view: typeof consoleView.value, filter?: ParcelFilter) {
  boardFilter.value = filter
  consoleView.value = view
}
function openParcels(filter: ParcelFilter) {
  gotoConsole('parcels', filter)
}
watch(() => employee.value?.employeeId, () => {
  gotoConsole('overview')
  showCourierLedger.value = false
  operatorHandoverPending.value = 0
})

const pendingReturnCandidates = ref<{ waybillNo: string; label: string }[]>()

// 角色端分离：调度员走 PC 宽屏控制台；网点操作员与配送员一样走手机端极简作业页
const isDispatcher = computed(() =>
  employee.value?.role === 'NETWORK_DISPATCHER' && !employee.value.mustChangePassword,
)
const isOperator = computed(() =>
  employee.value?.role === 'NETWORK_OPERATOR' && !employee.value.mustChangePassword,
)
const isCourier = computed(() => employee.value?.role === 'NETWORK_COURIER' && !employee.value.mustChangePassword)
watch([() => employee.value?.employeeId, isOperator, showcase], () => {
  pendingReturnCandidates.value = undefined
  void refreshReturnCandidates()
})

// 操作员手机端：今日计件 + 扫码分拣 + 补分返站默认可见；交接有待办时突出提示，查件按需展开
const operatorCredits = ref(0)
const operatorHandoverPending = ref(0)
const operatorTab = ref<'scan' | 'aux' | 'handover' | 'lookup'>('scan')
const operatorInbound = ref<InstanceType<typeof InboundBatchPanel> | null>(null)
function operatorAssigned() {
  operatorCredits.value++
  void operatorInbound.value?.refresh()
}
function gotoOperatorTab(tab: 'scan' | 'aux' | 'handover' | 'lookup') {
  operatorTab.value = tab
  const target = document.getElementById(`op-${tab}`)
  if (target instanceof HTMLDetailsElement) target.open = true
  target?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

let sessionVersion = 0
function otherTabChangedSession(event: StorageEvent) {
  if (event.key !== sessionChangeKey || event.storageArea !== localStorage) return
  sessionVersion++
  recipientConnected.value = false
  if (employee.value) sessionExpired()
}

onUnmounted(() => window.removeEventListener('storage', otherTabChangedSession))
onMounted(async () => {
  window.addEventListener('storage', otherTabChangedSession)
  void showcaseAvailable().then(enabled => { showcase.value = enabled })
  try {
    await loadSession()
  } catch (reason) {
    if (!(reason instanceof ApiError && reason.status === 401)) displayError(reason)
  } finally {
    loading.value = false
  }
})

async function loadSession() {
  const version = sessionVersion
  const session = await requestJson<EmployeeSession | { type: 'RECIPIENT' }>('/auth/session')
  if (version !== sessionVersion) return
  recipientConnected.value = session.type === 'RECIPIENT'
  employee.value = session.type === 'EMPLOYEE' ? session : null
}

async function refreshReturnCandidates() {
  if (!isOperator.value || !showcase.value) return
  const owner = employee.value
  pendingReturnCandidates.value = undefined
  try {
    const pending = await listStaffParcels({ displayState: 'PENDING_STATION_RETURN' })
    if (employee.value !== owner) return
    pendingReturnCandidates.value = pending.items.map(({ waybillNo, recipientName, maskedPhone, address }) => ({
      waybillNo,
      label: [waybillNo, recipientName, maskedPhone, address].filter(Boolean).join(' · '),
    }))
  } catch (reason) {
    if (employee.value === owner && reason instanceof ApiError && reason.status === 401) sessionExpired()
  }
}

function displayError(reason: unknown) {
  error.value = reason instanceof ApiError ? reason.message : '服务连接失败，请重试。'
}

function sessionExpired() {
  employee.value = null
  error.value = '员工会话已失效，请重新登录。'
  notify('员工会话已失效，请重新登录。', 'warning')
}

async function login() {
  working.value = true
  error.value = ''
  try {
    employee.value = await postJson<EmployeeSession>('/employee-auth/login', { loginName: loginName.value, password: password.value })
    notify(`欢迎回来，${roleNames[employee.value.role]}`, 'success')
  } catch (reason) {
    displayError(reason)
  } finally {
    password.value = ''
    working.value = false
  }
}

async function switchDemoRole(role: DemoRole) {
  if (working.value || !showcase.value) return
  if (role.kind === 'recipient') {
    window.open('/recipient.html', '_blank', 'noopener,noreferrer')
    return
  }
  if (!role.loginName) return
  await logout()
  if (employee.value !== null) return
  loginName.value = role.loginName
  password.value = ''
  notify(`已切换至「${role.name}」登录页，请输入演示密码。`, 'info')
  await nextTick()
  passwordInput.value?.focus()
}

function selectDemoRole(role: DemoRole) {
  if (working.value || !showcase.value) return
  if (role.kind === 'recipient') {
    window.location.href = '/recipient.html'
    return
  }
  if (!role.loginName) return
  loginName.value = role.loginName
  password.value = ''
  error.value = ''
  passwordInput.value?.focus()
}

async function changePassword() {
  working.value = true
  error.value = ''
  try {
    employee.value = await postJson<EmployeeSession>('/employee-auth/password-changes', {
      temporaryPassword: temporaryPassword.value,
      newPassword: newPassword.value,
    })
    notify('密码已更新，已进入工作台', 'success')
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) {
      try {
        await loadSession()
        displayError(reason)
      } catch {
        sessionExpired()
      }
    } else displayError(reason)
  } finally {
    temporaryPassword.value = ''
    newPassword.value = ''
    working.value = false
  }
}

async function logout() {
  working.value = true
  error.value = ''
  try {
    await postJson<void>('/auth/logout')
    employee.value = null
    loginName.value = ''
    notify('已退出登录', 'info')
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) employee.value = null
    else displayError(reason)
  } finally {
    working.value = false
  }
}
</script>

<template>
  <ToastHost />
  <a class="skip-link" href="#app-main">跳到主要内容</a>

  <!-- 配送员手机仿真壳：单一工作台（单票/批量共用当前趟次，离线队列内嵌折叠） -->
  <PhoneShell
    v-if="isCourier && employee"
    title="配送员工作台"
    :subtitle="`${employee.unitName} · 今日任务`"
  >
    <template #actions>
      <select v-if="showcase" class="role-switch" aria-label="演示切换角色" :disabled="working"
        @change="e => { const r = DEMO_ROLES.find(x => x.id === (e.target as HTMLSelectElement).value); (e.target as HTMLSelectElement).value = ''; if (r) void switchDemoRole(r) }">
        <option value="">切角色…</option>
        <option v-for="role in DEMO_ROLES" :key="role.id" :value="role.id">{{ role.name }}</option>
      </select>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <CourierWorkbenchPanel
      ref="courierWorkbench"
      :key="employee.employeeId"
      :showcase="showcase"
      :account-scope="`${employee.unitId}:${employee.employeeId}:${employee.workerId}`"
      @session-expired="sessionExpired"
    />
    <details class="panel op-details" :open="showCourierLedger" @toggle="e => { showCourierLedger = (e.target as HTMLDetailsElement).open }">
      <summary>本人派费流水</summary>
      <div v-if="showCourierLedger" class="op-details-body">
        <SettlementLedgerPanel :key="`cu-ledger-${employee.employeeId}`" @session-expired="sessionExpired" />
      </div>
    </details>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </PhoneShell>

  <PhoneShell v-else-if="employee?.role === 'NETWORK_TRANSFER_DRIVER' && !employee.mustChangePassword"
              title="转运司机工作台" :subtitle="employee.unitName">
    <template #actions>
      <select v-if="showcase" class="role-switch" aria-label="演示切换角色" :disabled="working"
        @change="e => { const r = DEMO_ROLES.find(x => x.id === (e.target as HTMLSelectElement).value); (e.target as HTMLSelectElement).value = ''; if (r) void switchDemoRole(r) }">
        <option value="">切角色…</option>
        <option v-for="role in DEMO_ROLES" :key="role.id" :value="role.id">{{ role.name }}</option>
      </select>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <TransferDriverWorkbench :key="employee.employeeId" @session-expired="sessionExpired" />
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </PhoneShell>

  <!-- 网点操作员手机作业页：顶部计件 + 大字扫码 + 交接常显 + 补分/返站/查询折叠，底部 Tab 锚点切换 -->
  <PhoneShell v-else-if="isOperator && employee" title="网点操作员" :subtitle="`${employee.unitName} · 分拣作业`">
    <template #actions>
      <select v-if="showcase" class="role-switch" aria-label="演示切换角色" :disabled="working"
        @change="e => { const r = DEMO_ROLES.find(x => x.id === (e.target as HTMLSelectElement).value); (e.target as HTMLSelectElement).value = ''; if (r) void switchDemoRole(r) }">
        <option value="">切角色…</option>
        <option v-for="role in DEMO_ROLES" :key="role.id" :value="role.id">{{ role.name }}</option>
      </select>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <SortCreditsPanel :key="`credits-${employee.employeeId}`" :revision="operatorCredits" @session-expired="sessionExpired" />
    <div id="op-scan">
      <InboundBatchPanel ref="operatorInbound" :key="`inbound-${employee.employeeId}`" :dispatcher="false" :showcase="showcase" mobile
                         @credited="operatorCredits++" @session-expired="sessionExpired" />
    </div>
    <details id="op-aux" class="panel op-details" open>
      <summary>补分与返站</summary>
      <div class="op-details-body">
        <AreaAssignmentPanel :scanning="false" @assigned="operatorAssigned" @session-expired="sessionExpired" />
        <StationReturnPanel :key="`ret-${employee.employeeId}`" :demo-candidates="pendingReturnCandidates"
                            @returned="refreshReturnCandidates" @session-expired="sessionExpired" />
      </div>
    </details>
    <details id="op-handover" class="panel op-details" :class="{ 'op-handover-alert': operatorHandoverPending > 0 }" :open="operatorHandoverPending > 0">
      <summary>
        驿站分拨交接
        <span v-if="operatorHandoverPending > 0" class="badge badge--orange">待交接 {{ operatorHandoverPending }} 批</span>
      </summary>
      <div class="op-details-body">
        <TransferHandoverPanel
          :key="`handover-${employee.employeeId}`"
          role="operator"
          @pending-count="count => { operatorHandoverPending = count }"
          @session-expired="sessionExpired"
        />
      </div>
    </details>
    <details id="op-lookup" class="panel op-details">
      <summary>查件与片区</summary>
      <div class="op-details-body">
        <WaybillLookupPanel :key="`lookup-${employee.employeeId}`" @session-expired="sessionExpired" />
        <StationQueryPanel
          :key="`station-${employee.employeeId}`"
          :dispatcher="false"
          @session-expired="sessionExpired"
        />
      </div>
    </details>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <template #footer>
      <button type="button" :aria-pressed="operatorTab === 'scan'" @click="gotoOperatorTab('scan')">扫码</button>
      <button type="button" :aria-pressed="operatorTab === 'aux'" @click="gotoOperatorTab('aux')">补分·返站</button>
      <button type="button" :aria-pressed="operatorTab === 'handover'" @click="gotoOperatorTab('handover')">交接</button>
      <button type="button" :aria-pressed="operatorTab === 'lookup'" @click="gotoOperatorTab('lookup')">查询</button>
    </template>
  </PhoneShell>

  <template v-else>
    <header class="top">
      <div class="top-inner">
        <div class="brand">
          <span class="brand-mark" aria-hidden="true">配</span>
          <div>
            <strong>江岸末端配送</strong>
            <small v-if="employee">{{ employee.unitName }} · {{ roleNames[employee.role] }}</small>
            <small v-else>网点直派与履约协同平台</small>
          </div>
        </div>
        <nav class="top-nav">
          <a class="nav-pill" href="/recipient.html" target="_blank" rel="noopener noreferrer">收件人查件 ↗</a>
          <select v-if="showcase && employee" class="nav-pill role-switch-top" aria-label="演示快速切换角色" :disabled="working"
            @change="e => { const r = DEMO_ROLES.find(x => x.id === (e.target as HTMLSelectElement).value); (e.target as HTMLSelectElement).value = ''; if (r) void switchDemoRole(r) }">
            <option value="">演示切换角色…</option>
            <option v-for="role in DEMO_ROLES" :key="role.id" :value="role.id">{{ role.name }}（{{ role.badge }}）</option>
          </select>
          <button v-if="employee" type="button" class="nav-logout" :disabled="working" @click="logout">退出登录</button>
        </nav>
      </div>
    </header>

    <main id="app-main" :class="{ desktop: isDispatcher }">
      <p v-if="loading" class="panel" role="status">正在读取会话…</p>

      <section v-else-if="recipientConnected" class="panel auth">
        <h1>当前使用收件人会话</h1>
        <p class="muted">请在收件人入口退出后，再登录员工账号。</p>
        <a class="cta-link" href="/recipient.html">前往收件人入口 →</a>
      </section>

      <!-- 员工登录 + 演示快捷角色 -->
      <div v-else-if="!employee" class="login-wrap">
        <form class="panel auth" @submit.prevent="login">
          <div class="auth-head">
            <span class="badge badge--blue">员工运营入口</span>
            <h1>员工登录</h1>
            <p class="muted">输入网点员工账号和密码。</p>
          </div>
          <label>登录名 <input v-model="loginName" required maxlength="64" autocomplete="username"></label>
          <label>密码 <input ref="passwordInput" v-model="password" required type="password" autocomplete="current-password"></label>
          <button type="submit" :disabled="working">{{ working ? '登录中…' : '登录' }}</button>
          <a class="sub-link" href="/recipient.html">收件人登录 →</a>
        </form>

        <section v-if="showcase" class="panel demo-dock" aria-labelledby="demo-roles-title">
          <div class="demo-dock-head">
            <div>
              <h2 id="demo-roles-title">演示快捷角色</h2>
              <p class="muted">选择合成角色。员工账号仍需输入本机演示密码。</p>
            </div>
          </div>
          <div class="role-grid">
            <button
              v-for="role in DEMO_ROLES"
              :key="role.id"
              type="button"
              class="role-card"
              :disabled="working"
              @click="selectDemoRole(role)"
            >
              <div class="role-top">
                <strong>{{ role.name }}</strong>
                <span class="badge" :class="role.badge === '手机端' ? 'badge--orange' : 'badge--blue'">
                  {{ role.badge }}
                </span>
              </div>
              <p class="role-desc">{{ role.desc }}</p>
              <span class="role-account">{{ role.maskedPhone ?? role.loginName }}</span>
            </button>
          </div>
        </section>
      </div>

      <form v-else-if="employee.mustChangePassword" class="panel auth" @submit.prevent="changePassword">
        <h1>修改临时密码</h1>
        <p class="muted">{{ employee.unitName }} · {{ roleNames[employee.role] }}</p>
        <label>临时密码 <input v-model="temporaryPassword" required type="password" autocomplete="current-password"></label>
        <label>新密码 <input v-model="newPassword" required type="password" autocomplete="new-password"></label>
        <button type="submit" :disabled="working">保存新密码</button>
      </form>

      <!-- 调度员 PC 控制台：核心履约一级入口 + 更多业务/基础管理按需展开 -->
      <template v-else-if="isDispatcher">
        <div class="console-shell">
          <aside class="console-side">
            <div class="side-head">
              <span class="badge badge--blue">{{ roleNames[employee.role] }}</span>
              <strong>{{ employee.unitName }} · 运营工作台</strong>
            </div>
            <nav class="side-nav" aria-label="控制台模块导航">
              <button type="button" :aria-current="consoleView === 'overview' ? 'page' : undefined" @click="gotoConsole('overview')">调度概览</button>
              <button type="button" :aria-current="consoleView === 'inbound' ? 'page' : undefined" @click="gotoConsole('inbound')">入站批次</button>
              <button type="button" :aria-current="consoleView === 'parcels' ? 'page' : undefined" @click="gotoConsole('parcels')">运单</button>
              <details class="side-group" :open="consoleView === 'transfers' || consoleView === 'settlement'">
                <summary>更多业务</summary>
                <div class="side-subnav">
                  <a href="./planning-draft.html">人工调度（配送草案）</a>
                  <button type="button" :aria-current="consoleView === 'transfers' ? 'page' : undefined" @click="gotoConsole('transfers')">驿站交接</button>
                  <button type="button" :aria-current="consoleView === 'settlement' ? 'page' : undefined" @click="gotoConsole('settlement')">派费结算</button>
                </div>
              </details>
              <details class="side-group" :open="consoleView === 'station'">
                <summary>基础管理</summary>
                <div class="side-subnav">
                  <button type="button" :aria-current="consoleView === 'station' ? 'page' : undefined" @click="gotoConsole('station')">员工班次与片区</button>
                </div>
              </details>
              <button type="button" class="side-tech-entry" :aria-current="consoleView === 'observability' ? 'page' : undefined" @click="gotoConsole('observability')">
                {{ showcase ? '技术监控与演练' : '技术监控' }}
              </button>
            </nav>
          </aside>
          <div class="console-main">
            <p v-if="showcase" class="demo-banner">合成演示环境</p>
            <section v-if="consoleView === 'overview'" class="console-group" id="console-overview">
              <DispatchOverviewPanel :key="`overview-${employee.employeeId}`"
                @open-parcels="openParcels" @open-view="view => gotoConsole(view)" @session-expired="sessionExpired" />
            </section>

            <section v-else-if="consoleView === 'parcels'" class="console-group" id="console-parcels">
              <ParcelBoardPanel
                :key="`board-${employee.employeeId}`"
                :initial-filter="boardFilter"
                @session-expired="sessionExpired"
              />
            </section>

            <section v-else-if="consoleView === 'inbound'" class="console-group" id="console-ops">
              <header class="group-head">
                <h2>入站批次</h2>
                <p class="muted">本批预报、实收与履约追溯；需调整班次或人工调度时可进入「基础管理」或「更多业务」</p>
              </header>
              <InboundBatchPanel
                id="console-inbound"
                :key="`inbound-${employee.employeeId}`"
                :dispatcher="true" :showcase="showcase" :account-scope="`${employee.unitId}:${employee.employeeId}`"
                @open-parcels="openParcels"
                @session-expired="sessionExpired"
              />
            </section>

            <section v-else-if="consoleView === 'station'" class="console-group" id="console-station">
              <header class="group-head">
                <h2>员工班次与片区</h2>
                <p class="muted">当班运力查询、班次请假管理与片区地址规则</p>
              </header>
              <div class="group-grid group-grid--ops">
                <StationQueryPanel
                  id="console-areas"
                  :key="`station-${employee.employeeId}`"
                  :dispatcher="true"
                  @session-expired="sessionExpired"
                />
                <AreaRulePanel
                  :key="`rules-${employee.employeeId}`"
                  @session-expired="sessionExpired"
                />
              </div>
            </section>

            <section v-else-if="consoleView === 'transfers'" class="console-group" id="network-transfers">
              <header class="group-head">
                <h2>驿站交接</h2>
                <p class="muted">驿站自取分拨发布与转运司机交接</p>
              </header>
              <NetworkTransferPanel :key="employee.employeeId"
                                    :dispatcher="true"
                                    @session-expired="sessionExpired" />
            </section>

            <section v-else-if="consoleView === 'settlement'" class="console-group" id="console-settlement">
              <header class="group-head">
                <h2>派费结算</h2>
                <p class="muted">每票派费流水、人工对账差异与申诉冲正追溯</p>
              </header>
              <SettlementLedgerPanel :key="`settle-${employee.employeeId}`" :can-reconcile="true" :unit-name="employee.unitName" @session-expired="sessionExpired" />
            </section>

            <section v-else-if="consoleView === 'observability'" class="console-group" id="console-observability">
              <header class="group-head">
                <h2>{{ showcase ? '技术监控与故障演练' : '技术监控与巡检' }}</h2>
                <p class="muted">
                  {{ showcase ? '核心业务指标、Outbox/DLQ 故障恢复演练、6 维一致性巡检与治理状态' : '核心业务指标、Outbox 队列观测、6 维一致性巡检与治理状态' }}
                </p>
              </header>
              <ObservabilityPanel :key="`obs-${employee.employeeId}`" :showcase="showcase"
                @navigate="(view, filter) => gotoConsole(view, filter)" @session-expired="sessionExpired" />
            </section>
          </div>
        </div>
      </template>

      <PickupStationWorkbench v-else-if="employee.role === 'PICKUP_STATION_LEADER' || employee.role === 'PICKUP_STATION_SORTER'"
                              :key="employee.employeeId" :station-id="employee.unitId"
                              :leader="employee.role === 'PICKUP_STATION_LEADER'" @session-expired="sessionExpired" />

      <p v-if="error" class="error" role="alert">{{ error }}</p>
    </main>
  </template>
</template>

<style scoped>
.top {
  position: sticky;
  top: 0;
  z-index: 50;
  background: var(--c-nav);
  color: #f8fafc;
  border-bottom: 2px solid var(--c-brand);
  box-shadow: 0 2px 10px rgb(15 23 42 / 14%);
}
.top-inner {
  width: min(calc(100% - 32px), 1280px);
  margin: 0 auto;
  min-height: 64px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 16px;
  padding: 8px 0;
}
.brand { display: flex; align-items: center; gap: 12px; }
.brand-mark {
  width: 36px;
  height: 36px;
  border-radius: 6px;
  background: var(--c-brand);
  color: #fff;
  font-weight: 700;
  display: grid;
  place-items: center;
}
.brand small { display: block; font-size: 12px; color: #94a3b8; }
.top-nav { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.nav-pill {
  padding: 6px 14px;
  border-radius: 4px;
  color: #e2e8f0;
  text-decoration: none;
  font-size: 14px;
  border: 1px solid rgb(255 255 255 / 16%);
}
.nav-pill:hover { background: rgb(255 255 255 / 10%); }
button.nav-pill { background: transparent; font: inherit; cursor: pointer; }
button.nav-pill:hover { background: rgb(255 255 255 / 10%); }
.nav-pill.primary-link { background: var(--c-brand); border-color: var(--c-brand); color: #fff; font-weight: 600; }
.nav-logout {
  min-height: 34px;
  padding: 5px 14px;
  color: #fff;
  background: rgb(255 255 255 / 10%);
  border-color: rgb(255 255 255 / 22%);
}
.nav-logout:hover:not(:disabled) { background: rgb(255 255 255 / 20%); }
.role-switch-top { background: rgb(15 23 42 / 75%); color: #f8fafc; font-size: 13px; }
.role-switch-top option { color: #0f172a; background: #fff; }
.role-switch { font-size: 12px; padding: 3px 6px; border-radius: 4px; max-width: 96px; }

main {
  width: min(calc(100% - 32px), 840px);
  margin: 24px auto 40px;
  display: grid;
  gap: 14px;
}
main.desktop { width: min(calc(100% - 32px), 1280px); }

.login-wrap { display: grid; gap: 18px; max-width: 680px; width: 100%; justify-self: center; }
.auth { display: grid; gap: 14px; width: 100%; }
.auth-head { display: grid; gap: 6px; justify-items: start; }
.auth label { display: grid; gap: 5px; font-size: 14px; font-weight: 500; }
.sub-link { justify-self: end; font-size: 14px; text-decoration: none; }
.muted { color: var(--c-muted); font-size: 13px; }

.demo-dock { display: grid; gap: 14px; }
.demo-dock-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.role-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 12px; }
.role-card {
  display: grid;
  gap: 6px;
  padding: 14px;
  text-align: left;
  color: var(--c-text);
  background: var(--c-surface-2);
  border: 1px solid var(--c-border);
  border-radius: var(--radius);
}
.role-card:hover:not(:disabled) {
  background: #fff;
  border-color: var(--c-brand);
  box-shadow: 0 4px 14px rgb(37 99 235 / 12%);
}
.role-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.role-desc { font-size: 12px; color: var(--c-muted); font-weight: 400; }
.role-account { font-size: 12px; color: var(--c-brand-strong); font-family: var(--font-mono); }

.console-hero {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.hero-actions { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.cta-btn, .cta-link {
  display: inline-flex;
  align-items: center;
  min-height: 40px;
  padding: 8px 16px;
  border-radius: var(--radius-sm);
  background: var(--c-brand);
  color: #fff;
  text-decoration: none;
  font-weight: 600;
}
.cta-btn:hover, .cta-link:hover { background: var(--c-brand-strong); color: #fff; }

/* PC 控制台壳：左侧固定模块导航 + 右侧模块组（调研报告模块四 IA） */
.console-shell {
  display: grid;
  grid-template-columns: 208px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.console-side {
  position: sticky;
  top: 68px;
  display: grid;
  gap: 12px;
  padding: 12px;
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
  background: var(--c-surface);
}
.side-head { display: grid; gap: 6px; justify-items: start; }
.side-head strong { font-size: 14px; line-height: 1.4; }
.side-nav { display: grid; gap: 4px; }
.side-nav a, .side-nav button {
  padding: 8px 10px;
  border: 0;
  border-left: 3px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--c-text);
  text-decoration: none;
  text-align: left;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
}
.side-nav a:hover, .side-nav button:hover { background: var(--c-brand-soft); color: var(--c-brand-strong); border-left-color: var(--c-brand); }
.side-nav button[aria-current="page"] { background: var(--c-brand-soft); color: var(--c-brand-strong); border-left-color: var(--c-brand); font-weight: 600; }
.side-group { border-top: 1px solid var(--c-border); padding-top: 6px; margin-top: 4px; }
.side-group summary { cursor: pointer; padding: 6px 8px; font-size: 12px; font-weight: 600; color: var(--c-muted); list-style: none; }
.side-subnav { display: grid; gap: 3px; padding-left: 6px; }
.side-tech-entry { border-top: 1px solid var(--c-border); margin-top: 4px; padding-top: 8px; color: var(--c-muted); }
.op-handover-alert { border-left: 3px solid var(--c-orange); }
.side-actions { display: grid; gap: 8px; }
.console-main { display: grid; gap: 20px; min-width: 0; }
.console-group { display: grid; gap: 12px; }
.group-head { display: grid; gap: 2px; padding-bottom: 8px; border-bottom: 2px solid var(--c-text); }
.group-head h1 { margin: 0; font-size: 20px; }
.group-head h2 { margin: 0; font-size: 17px; }
.group-head p { margin: 0; font-size: 12px; }
.group-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 14px;
  align-items: start;
}
.group-grid--ops { grid-template-columns: minmax(0, 1.15fr) minmax(0, 0.85fr); }
@media (max-width: 920px) {
  .console-shell { grid-template-columns: minmax(0, 1fr); }
  .console-side { position: static; }
  .side-nav { display: flex; overflow-x: auto; scrollbar-width: thin; }
  .side-nav a, .side-nav button { flex: 0 0 auto; border-left: 0; border-bottom: 3px solid transparent; }
  .side-nav button[aria-current="page"] { border-bottom-color: var(--c-brand); }
  .side-actions { display: flex; flex-wrap: wrap; }
  .group-grid, .group-grid--ops { grid-template-columns: minmax(0, 1fr); }
}

.workspace-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(0, 0.85fr);
  gap: 14px;
  align-items: start;
}
.workspace-col { display: grid; gap: 14px; min-width: 0; }
@media (max-width: 920px) {
  .workspace-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
