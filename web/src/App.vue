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
import DeliveryProblemsPanel from './DeliveryProblemsPanel.vue'
import NetworkTransferPanel from './NetworkTransferPanel.vue'
import TransferHandoverPanel from './TransferHandoverPanel.vue'
import AreaAssignmentPanel from './AreaAssignmentPanel.vue'
import WorkloadPanel from './WorkloadPanel.vue'
import DispatchOverviewPanel from './DispatchOverviewPanel.vue'
import ObservabilityPanel from './ObservabilityPanel.vue'
import ParcelBoardPanel from './ParcelBoardPanel.vue'
import { type ParcelFilter } from './parcelBoard'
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
  PICKUP_STATION_SORTER: '驿站分拣员',
  PICKUP_STATION_LEADER: '驿站站长',
}

const employee = ref<EmployeeSession | null>(null)
const courierWorkbench = ref<InstanceType<typeof CourierWorkbenchPanel> | null>(null)
const loading = ref(true)
const working = ref(false)
const error = ref('')
const loginName = ref('')
const password = ref('')
const showcase = ref(false)
const passwordInput = ref<HTMLInputElement | null>(null)
const temporaryPassword = ref('')
const newPassword = ref('')

const consoleView = ref<'overview' | 'parcels' | 'inbound' | 'problems' | 'transfers' | 'workload' | 'station' | 'observability'>('overview')
const boardFilter = ref<ParcelFilter>()
const myWorkloadOpen = ref(false)
function toggleMyWorkload(event: Event) {
  myWorkloadOpen.value = (event.currentTarget as HTMLDetailsElement).open
}
function gotoConsole(view: typeof consoleView.value, filter?: ParcelFilter) {
  boardFilter.value = filter
  consoleView.value = view
}
function openParcels(filter: ParcelFilter) {
  gotoConsole('parcels', filter)
}
watch(() => employee.value?.employeeId, () => {
  gotoConsole(new URLSearchParams(globalThis.location?.search).get('view') === 'observability' ? 'observability' : 'overview')
  operatorHandoverPending.value = 0
  myWorkloadOpen.value = false
})

// 角色端分离：调度员走 PC 宽屏控制台；网点操作员与配送员一样走手机端极简作业页
const isDispatcher = computed(() =>
  employee.value?.role === 'NETWORK_DISPATCHER' && !employee.value.mustChangePassword,
)
const isOperator = computed(() =>
  employee.value?.role === 'NETWORK_OPERATOR' && !employee.value.mustChangePassword,
)
const isCourier = computed(() => employee.value?.role === 'NETWORK_COURIER' && !employee.value.mustChangePassword)

// 操作员手机端：扫码、补分与问题、实物交接；单票核对按需展开
const operatorHandoverPending = ref(0)
const operatorTab = ref<'scan' | 'aux' | 'handover'>('scan')
const operatorInbound = ref<InstanceType<typeof InboundBatchPanel> | null>(null)
function operatorAssigned() {
  void operatorInbound.value?.refresh()
}
function gotoOperatorTab(tab: 'scan' | 'aux' | 'handover') {
  operatorTab.value = tab
  const target = document.getElementById(`op-${tab}`)
  if (target instanceof HTMLDetailsElement) target.open = true
  target?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

let sessionVersion = 0
function otherTabChangedSession(event: StorageEvent) {
  if (event.key !== sessionChangeKey || event.storageArea !== localStorage) return
  sessionVersion++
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
  const session = await requestJson<EmployeeSession>('/auth/session')
  if (version !== sessionVersion) return
  employee.value = session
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
    <details :key="`courier-workload-${employee.employeeId}`" class="panel my-workload" @toggle="toggleMyWorkload">
      <summary>我的作业量</summary>
      <WorkloadPanel v-if="myWorkloadOpen" @session-expired="sessionExpired" />
    </details>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </PhoneShell>

  <!-- 网点操作员手机作业页：扫码、补分与问题、实物交接，底部 Tab 锚点切换 -->
  <PhoneShell v-else-if="isOperator && employee" title="网点操作员" :subtitle="`${employee.unitName} · 分拣作业`">
    <template #actions>
      <select v-if="showcase" class="role-switch" aria-label="演示切换角色" :disabled="working"
        @change="e => { const r = DEMO_ROLES.find(x => x.id === (e.target as HTMLSelectElement).value); (e.target as HTMLSelectElement).value = ''; if (r) void switchDemoRole(r) }">
        <option value="">切角色…</option>
        <option v-for="role in DEMO_ROLES" :key="role.id" :value="role.id">{{ role.name }}</option>
      </select>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <div id="op-scan">
      <InboundBatchPanel ref="operatorInbound" :key="`inbound-${employee.employeeId}`" :dispatcher="false" :showcase="showcase" mobile
                         @session-expired="sessionExpired" />
    </div>
    <details id="op-aux" class="panel op-details" open>
      <summary>补分与问题处理</summary>
      <div class="op-details-body">
        <AreaAssignmentPanel :scanning="false" @assigned="operatorAssigned" @session-expired="sessionExpired" />
        <DeliveryProblemsPanel :key="`problems-${employee.employeeId}`" @session-expired="sessionExpired" />
        <details class="op-check">
          <summary>按运单核对异常或凭证</summary>
          <WaybillLookupPanel :key="employee.employeeId" @session-expired="sessionExpired" />
        </details>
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
    <details :key="`operator-workload-${employee.employeeId}`" class="panel my-workload" @toggle="toggleMyWorkload">
      <summary>我的作业量</summary>
      <WorkloadPanel v-if="myWorkloadOpen" @session-expired="sessionExpired" />
    </details>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <template #footer>
      <button type="button" :aria-pressed="operatorTab === 'scan'" @click="gotoOperatorTab('scan')">扫码</button>
      <button type="button" :aria-pressed="operatorTab === 'aux'" @click="gotoOperatorTab('aux')">补分·问题</button>
      <button type="button" :aria-pressed="operatorTab === 'handover'" @click="gotoOperatorTab('handover')">交接</button>
    </template>
  </PhoneShell>

  <template v-else>
    <header class="top" :class="{ 'console-top': isDispatcher }">
      <div class="top-inner">
        <div v-if="isDispatcher && employee" class="console-context">
          <span class="context-label">网点运营</span><span class="context-divider">/</span>
          <strong>{{ employee.unitName }}</strong>
          <p v-if="showcase" class="demo-banner">合成演示环境</p>
        </div>
        <div v-else class="brand">
          <span class="brand-mark" aria-hidden="true">配</span>
          <div>
            <strong>江岸末端配送</strong>
            <small v-if="employee">{{ employee.unitName }} · {{ roleNames[employee.role] }}</small>
            <small v-else>网点直派与履约协同平台</small>
          </div>
        </div>
        <nav class="top-nav">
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
              <span class="role-account">{{ role.loginName }}</span>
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

      <!-- 调度员 PC 控制台：核心履约、更多业务、基础管理分组常显 -->
      <template v-else-if="isDispatcher">
        <div class="console-shell">
          <aside class="console-side">
            <div class="side-head">
              <span class="brand-mark" aria-hidden="true">配</span>
              <div><strong>共配运营</strong><small>末端网点工作台</small></div>
            </div>
            <nav class="side-nav" aria-label="控制台模块导航">
              <span class="side-label">履约工作台</span>
              <button type="button" :aria-current="consoleView === 'overview' ? 'page' : undefined" @click="gotoConsole('overview')">调度概览</button>
              <button type="button" :aria-current="consoleView === 'inbound' ? 'page' : undefined" @click="gotoConsole('inbound')">入站批次</button>
              <button type="button" :aria-current="consoleView === 'parcels' ? 'page' : undefined" @click="gotoConsole('parcels')">运单</button>
              <div class="side-group">
                <span class="side-label">更多业务</span>
                <div class="side-subnav">
                  <button type="button" :aria-current="consoleView === 'problems' ? 'page' : undefined" @click="gotoConsole('problems')">问题件</button>
                  <button type="button" :aria-current="consoleView === 'transfers' ? 'page' : undefined" @click="gotoConsole('transfers')">驿站交接</button>
                  <button type="button" :aria-current="consoleView === 'workload' ? 'page' : undefined" @click="gotoConsole('workload')">人员作业量</button>
                </div>
              </div>
              <div class="side-group">
                <span class="side-label">基础管理</span>
                <div class="side-subnav">
                  <button type="button" :aria-current="consoleView === 'station' ? 'page' : undefined" @click="gotoConsole('station')">片区负责人与请假</button>
                </div>
              </div>
            </nav>
            <footer class="side-footer">
              <span class="side-user-mark" aria-hidden="true">调</span>
              <div><strong>{{ roleNames[employee.role] }}</strong><small>{{ employee.unitName }}</small></div>
            </footer>
          </aside>
          <div class="console-main">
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
                <p class="muted">查看预报、实收和交接记录。分配或改派请进入「运单」。</p>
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
                <h2>片区负责人与请假</h2>
                <p class="muted">设置固定负责人，登记请假、临时替班和地址规则。</p>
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

            <section v-else-if="consoleView === 'problems'" class="console-group" id="console-problems">
              <header class="group-head">
                <h2>问题件</h2>
                <p class="muted">查看已交回网点的问题件。核实后如需改派，请进入「运单」。</p>
              </header>
              <DeliveryProblemsPanel :key="`console-problems-${employee.employeeId}`" @session-expired="sessionExpired" />
            </section>

            <section v-else-if="consoleView === 'transfers'" class="console-group" id="network-transfers">
              <header class="group-head">
                <h2>驿站交接</h2>
                <p class="muted">驿站自取分拨发布与驿站交接</p>
              </header>
              <NetworkTransferPanel :key="employee.employeeId"
                                    :dispatcher="true"
                                    @session-expired="sessionExpired" />
            </section>

            <section v-else-if="consoleView === 'workload'" class="console-group" id="console-workload">
              <WorkloadPanel :key="`workload-${employee.employeeId}`" team @session-expired="sessionExpired" />
            </section>

            <section v-else-if="consoleView === 'observability'" class="console-group" id="console-observability">
              <header class="group-head">
                <h2>{{ showcase ? '技术监控与故障演练' : '技术监控与巡检' }}</h2>
                <p class="muted">
                  {{ showcase ? '核心业务指标、Outbox/DLQ 故障恢复演练、一致性巡检与治理状态' : '核心业务指标、Outbox 队列观测、一致性巡检与治理状态' }}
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
.cta-btn {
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
.cta-btn:hover { background: var(--c-brand-strong); color: #fff; }

.my-workload > summary { cursor: pointer; font-weight: 600; }
.my-workload[open] > summary { margin-bottom: 12px; }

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
.side-subnav { display: grid; gap: 3px; padding-left: 6px; }
.op-check summary { cursor: pointer; padding: 8px 0; color: var(--c-muted); font-size: 13px; }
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

/* Product shell: quiet app bar and full-height navigation; layout adapts before the data cards get cramped. */
.console-top { background: var(--c-surface); color: var(--c-text); border-bottom: 1px solid var(--c-border); box-shadow: none; }
.console-top .top-inner { width: 100%; min-height: 58px; padding: 8px 24px; gap: 8px 20px; }
.console-context { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; min-width: 0; font-size: 14px; }
.console-context strong { font-weight: 600; }
.context-label, .context-divider { color: var(--c-muted); font-size: 13px; }
.console-context .demo-banner { display: inline-flex; align-items: center; margin: 0 0 0 8px; padding: 2px 9px; background: var(--c-orange-soft); color: var(--c-orange); border: 1px solid var(--c-orange-line); border-radius: 999px; font-size: 11px; font-weight: 600; }
.console-top .top-nav { flex-wrap: nowrap; gap: 8px; }
.console-top .role-switch-top { width: auto; min-height: 34px; max-width: 210px; padding: 5px 8px; color: var(--c-muted); background: var(--c-surface); border: 1px solid var(--c-border); }
.console-top .nav-logout { color: var(--c-muted); background: var(--c-surface); border: 1px solid var(--c-border); white-space: nowrap; }
.console-top .nav-logout:hover { background: var(--c-surface-2); color: var(--c-text); }
main.desktop { display: block; width: auto; margin: 0; padding: 22px 24px 36px; }
.console-shell { display: block; }
.console-side { display: flex; flex-direction: column; gap: 22px; padding: 22px 14px 16px; border: 0; border-radius: 0; background: #142338; color: #edf3fb; }
.side-head { display: flex; align-items: center; gap: 11px; padding: 0 8px; }
.side-head .brand-mark { flex: 0 0 38px; width: 38px; height: 38px; border-radius: 10px; font-size: 17px; background: #3376f4; }
.side-head strong { display: block; font-size: 17px; letter-spacing: .025em; color: white; }
.side-head small { display: block; font-size: 11px; color: #a6b5c8; padding-top: 2px; }
.side-nav { gap: 3px; }
.side-label { display: block; padding: 5px 10px 4px; color: #a6b5c8; font-size: 11px; font-weight: 600; letter-spacing: .05em; }
.side-nav button { min-height: 40px; padding: 10px 12px; border: 0; border-radius: 7px; color: #d6e0ed; font-size: 13px; display: flex; gap: 10px; align-items: center; white-space: nowrap; }
.side-nav button::before { content: ''; width: 13px; height: 13px; flex: 0 0 13px; border: 1.5px solid currentColor; border-radius: 4px; opacity: .75; }
.side-nav button:hover { color: white; background: #223650; }
.side-nav button[aria-current="page"] { color: #fff; background: #245bba; box-shadow: inset 3px 0 #71a5ff; border: 0; }
.side-nav button[aria-current="page"]::before { background: #fff; border-color: #fff; box-shadow: inset 0 0 0 3px #245bba; }
.side-nav button:focus-visible { outline: 2px solid #a5c5ff; outline-offset: -2px; }
.side-group { border: 0; border-top: 1px solid #32455c; padding-top: 12px; margin-top: 11px; }
.side-subnav { display: grid; gap: 3px; padding-left: 0; }
.side-footer { display: flex; align-items: center; gap: 9px; min-width: 0; margin-top: auto; padding: 12px 5px 0; border-top: 1px solid #32455c; }
.side-user-mark { display: grid; place-items: center; width: 31px; height: 31px; flex: 0 0 31px; background: #304765; border-radius: 7px; font-size: 13px; }
.side-footer strong, .side-footer small { display: block; font-size: 12px; overflow-wrap: anywhere; }
.side-footer small { color: #a6b5c8; font-size: 11px; }
.console-main { display: grid; gap: 16px; min-width: 0; }
.console-group { gap: 15px; }
.group-head { border-bottom: 0; padding-bottom: 0; gap: 4px; }
.group-head h2 { font-size: 23px; font-weight: 650; letter-spacing: -.02em; }
.group-head p { font-size: 13px; }
.group-grid--ops { grid-template-columns: minmax(0, 1fr); gap: 14px; }
@media (min-width: 1050px) {
  .console-top { margin-left: 216px; }
  main.desktop { margin-left: 216px; }
  .console-side { position: fixed; z-index: 60; inset: 0 auto 0 0; width: 216px; overflow-y: auto; }
}
@media (max-width: 1049px) {
  .console-side { position: static; margin-bottom: 16px; padding: 11px 12px; gap: 10px; border-radius: 9px; }
  .side-head { padding: 0 4px; }
  .side-footer, .side-label { display: none; }
  .side-nav { display: flex; flex-wrap: nowrap; overflow-x: auto; gap: 4px; align-items: center; }
  .side-group { display: flex; flex: 0 0 auto; margin: 0; padding: 0; border: 0; }
  .side-subnav { display: flex; }
  .side-nav button { min-height: 36px; }
  .side-nav button::before { display: none; }
}
@media (max-width: 600px) {
  main.desktop { padding: 12px; }
  .console-top .top-inner { padding: 8px 12px; min-height: 56px; gap: 5px 10px; }
  .console-top .top-nav { margin-left: auto; }
  .console-top .role-switch-top { max-width: 122px; font-size: 12px; }
  .console-context .demo-banner { margin-left: 0; }
  .context-divider, .context-label { display: none; }
  .group-head h2 { font-size: 20px; }
}

/* Role-specific management cards use available content width, not the browser viewport alone. */
@media (min-width: 1320px) {
  .group-grid--ops { grid-template-columns: minmax(0, 1.35fr) minmax(0, 1fr); }
}
@media (max-width: 600px) {
  main:not(.desktop) { width: calc(100% - 24px); margin: 12px auto 28px; }
  .top:not(.console-top) .top-inner { width: calc(100% - 24px); gap: 8px; min-height: 60px; padding: 8px 0; }
  .top:not(.console-top) .brand { gap: 8px; }
  .top:not(.console-top) .brand-mark { width: 31px; height: 31px; }
  .top:not(.console-top) .brand strong { font-size: 14px; }
  .top:not(.console-top) .brand small { font-size: 11px; }
  .top:not(.console-top) .top-nav { gap: 6px; flex-wrap: nowrap; }
  .top:not(.console-top) .role-switch-top { max-width: 120px; }
  .top:not(.console-top) .nav-logout { padding: 4px 8px; }
}

</style>
