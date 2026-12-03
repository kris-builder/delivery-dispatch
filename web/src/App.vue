<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import {
  classifyFromEventType, DEMO_PASSWORD, DEMO_ROLES, DEMO_WAYBILL_MAP, type DemoRole,
} from './demoData'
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

interface BatchSummary { id: string; sourceBatchNo: string }
interface BatchDetail { expected: { waybillNo: string }[] }
interface ParcelLookup { waybillNo: string; events: { type: string; occurredAt: string }[] }

const roleNames = {
  NETWORK_DISPATCHER: '网点调度',
  NETWORK_OPERATOR: '网点操作员',
  NETWORK_COURIER: '网点配送员',
  NETWORK_TRANSFER_DRIVER: '网点转运司机',
  PICKUP_STATION_SORTER: '驿站分拣员',
  PICKUP_STATION_LEADER: '驿站站长',
}

const employee = ref<EmployeeSession | null>(null)
const recipientConnected = ref(false)
const loading = ref(true)
const working = ref(false)
const error = ref('')
const loginName = ref('')
const password = ref('')
const temporaryPassword = ref('')
const newPassword = ref('')

// 桌面后台概览指标 + 操作员待返站模拟扫码候选
const overviewLoading = ref(false)
const overview = ref({ inStation: 0, outForDelivery: 0, pendingReturn: 0, delivered: 0, total: 0 })
const pendingReturnCandidates = ref<{ waybillNo: string; label: string }[]>([])

const isDesktopStaff = computed(() =>
  !!employee.value
  && !employee.value.mustChangePassword
  && ['NETWORK_DISPATCHER', 'NETWORK_OPERATOR'].includes(employee.value.role),
)
const isCourier = computed(() => employee.value?.role === 'NETWORK_COURIER' && !employee.value.mustChangePassword)

onMounted(async () => {
  try {
    await loadSession()
    if (isDesktopStaff.value) void loadOverview()
  } catch (reason) {
    if (!(reason instanceof ApiError && reason.status === 401)) displayError(reason)
  } finally {
    loading.value = false
  }
})

async function loadSession() {
  const session = await requestJson<EmployeeSession | { type: 'RECIPIENT' }>('/auth/session')
  recipientConnected.value = session.type === 'RECIPIENT'
  employee.value = session.type === 'EMPLOYEE' ? session : null
}

async function loadOverview() {
  if (!isDesktopStaff.value) return
  overviewLoading.value = true
  try {
    const batches = await requestJson<BatchSummary[]>('/staff/inbound-batches')
    const counts = { inStation: 0, outForDelivery: 0, pendingReturn: 0, delivered: 0, total: 0 }
    const returnList: { waybillNo: string; label: string }[] = []
    if (batches.length) {
      const detail = await requestJson<BatchDetail>(`/staff/inbound-batches/${batches[0].id}`)
      const lookups = await Promise.all(
        detail.expected.slice(0, 30).map(line =>
          requestJson<ParcelLookup>(`/staff/parcels?${new URLSearchParams({ waybillNo: line.waybillNo })}`).catch(() => null),
        ),
      )
      for (const item of lookups) {
        if (!item) continue
        counts.total++
        const latest = item.events.length ? item.events[item.events.length - 1].type : null
        const meta = classifyFromEventType(latest)
        if (meta.stage === 'DELIVERED') counts.delivered++
        else if (meta.stage === 'PENDING_STATION_RETURN') {
          counts.pendingReturn++
          const demo = DEMO_WAYBILL_MAP.get(item.waybillNo)
          returnList.push({
            waybillNo: item.waybillNo,
            label: demo ? `${item.waybillNo} · ${demo.recipientName}（${demo.maskedPhone}）` : item.waybillNo,
          })
        } else if (meta.stage === 'OUT_FOR_DELIVERY') counts.outForDelivery++
        else counts.inStation++
      }
    }
    overview.value = counts
    pendingReturnCandidates.value = returnList
  } catch {
    // 概览刷新失败不阻塞主操作区
  } finally {
    overviewLoading.value = false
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
    if (isDesktopStaff.value) void loadOverview()
  } catch (reason) {
    displayError(reason)
  } finally {
    password.value = ''
    working.value = false
  }
}

async function quickLogin(role: DemoRole) {
  if (working.value) return
  if (role.kind === 'recipient') {
    window.location.href = '/recipient.html?demo=zhang'
    return
  }
  if (!role.loginName) return
  working.value = true
  error.value = ''
  try {
    employee.value = await postJson<EmployeeSession>('/employee-auth/login', {
      loginName: role.loginName,
      password: DEMO_PASSWORD,
    })
    notify(`已一键登录：${role.name}`, 'success')
    if (isDesktopStaff.value) void loadOverview()
  } catch (reason) {
    displayError(reason)
    notify('演示登录失败，请确认后端已启用 demo-showcase 配置', 'error')
  } finally {
    working.value = false
  }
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
    if (isDesktopStaff.value) void loadOverview()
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

  <!-- 配送员手机仿真壳 -->
  <PhoneShell
    v-if="isCourier && employee"
    title="配送员工作台"
    :subtitle="`${employee.unitName} · 小陈`"
  >
    <template #actions>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <CourierWorkbenchPanel :key="employee.employeeId" @session-expired="sessionExpired" />
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </PhoneShell>

  <PhoneShell v-else-if="employee?.role === 'NETWORK_TRANSFER_DRIVER' && !employee.mustChangePassword"
              title="转运司机工作台" :subtitle="employee.unitName">
    <template #actions>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <TransferDriverWorkbench :key="employee.employeeId" @session-expired="sessionExpired" />
    <p v-if="error" class="error" role="alert">{{ error }}</p>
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
          <a v-if="employee?.role === 'NETWORK_DISPATCHER' && !employee.mustChangePassword"
             class="nav-pill primary-link" href="./planning-draft.html">配送草案</a>
          <a class="nav-pill" href="/recipient.html">收件人查件</a>
          <a v-if="isDesktopStaff" class="nav-pill" href="#network-transfers">驿站分拨</a>
          <button v-if="employee" type="button" class="nav-logout" :disabled="working" @click="logout">退出登录</button>
        </nav>
      </div>
    </header>

    <main :class="{ desktop: isDesktopStaff }">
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
            <p class="muted">输入网点员工账号，或直接点选下方演示角色一键体验。</p>
          </div>
          <label>登录名 <input v-model="loginName" required maxlength="64" autocomplete="username" placeholder="例如 dispatcher-zhou"></label>
          <label>密码 <input v-model="password" required type="password" autocomplete="current-password" placeholder="请输入登录密码"></label>
          <button type="submit" :disabled="working">{{ working ? '登录中…' : '登录' }}</button>
          <a class="sub-link" href="/recipient.html">收件人登录 →</a>
        </form>

        <section class="panel demo-dock" aria-labelledby="demo-roles-title">
          <div class="demo-dock-head">
            <div>
              <h2 id="demo-roles-title">演示快捷角色</h2>
              <p class="muted">一键切换四端视角，免输账号密码与验证码</p>
            </div>
            <span class="badge badge--green">投屏演示就绪</span>
          </div>
          <div class="role-grid">
            <button
              v-for="role in DEMO_ROLES"
              :key="role.id"
              type="button"
              class="role-card"
              :disabled="working"
              @click="quickLogin(role)"
            >
              <div class="role-top">
                <strong>{{ role.name }}</strong>
                <span class="badge" :class="role.kind === 'recipient' || role.id === 'courier' ? 'badge--orange' : 'badge--blue'">
                  {{ role.badge }}
                </span>
              </div>
              <p class="role-desc">{{ role.desc }}</p>
              <span class="role-account">{{ role.loginName ?? role.maskedPhone }}</span>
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

      <!-- 调度员 / 操作员桌面后台 -->
      <template v-else-if="isDesktopStaff">
        <section class="console-hero">
          <div>
            <span class="badge badge--blue">{{ roleNames[employee.role] }}</span>
            <h1>{{ employee.unitName }} · 履约控制台</h1>
            <p class="muted">实时掌握网点在站、派送中、失败待返站与已签收履约状态</p>
          </div>
          <div class="hero-actions">
            <button type="button" :disabled="overviewLoading" @click="loadOverview">
              {{ overviewLoading ? '同步中…' : '刷新指标' }}
            </button>
            <a v-if="employee.role === 'NETWORK_DISPATCHER'" class="cta-btn" href="./planning-draft.html">
              打开配送草案 →
            </a>
          </div>
        </section>

        <section class="metric-grid" aria-label="网点运单概览">
          <div class="metric blue">
            <span class="metric-label">在站（含待派草案）</span>
            <strong class="metric-value">{{ overview.inStation }}</strong>
            <span class="metric-hint">最新批次共 {{ overview.total }} 票</span>
          </div>
          <div class="metric orange">
            <span class="metric-label">派送中（已领在途）</span>
            <strong class="metric-value">{{ overview.outForDelivery }}</strong>
            <span class="metric-hint">配送员上门派送中</span>
          </div>
          <div class="metric red">
            <span class="metric-label">失败待返站</span>
            <strong class="metric-value">{{ overview.pendingReturn }}</strong>
            <span class="metric-hint">待操作员扫码实物收回</span>
          </div>
          <div class="metric green">
            <span class="metric-label">已签收</span>
            <strong class="metric-value">{{ overview.delivered }}</strong>
            <span class="metric-hint">已妥投交付收件人</span>
          </div>
        </section>

        <div class="workspace-grid">
          <div class="workspace-col">
            <StationReturnPanel
              v-if="employee.role === 'NETWORK_OPERATOR'"
              :key="`ret-${employee.employeeId}`"
              :demo-candidates="pendingReturnCandidates"
              @returned="loadOverview"
              @session-expired="sessionExpired"
            />
            <WaybillLookupPanel
              :key="`lookup-${employee.employeeId}`"
              @session-expired="sessionExpired"
            />
            <InboundBatchPanel
              :key="`inbound-${employee.employeeId}`"
              :dispatcher="employee.role === 'NETWORK_DISPATCHER'"
              @session-expired="sessionExpired"
            />
          </div>
          <div class="workspace-col">
            <StationQueryPanel
              :key="`station-${employee.employeeId}`"
              :dispatcher="employee.role === 'NETWORK_DISPATCHER'"
              @session-expired="sessionExpired"
            />
            <AreaRulePanel
              v-if="employee.role === 'NETWORK_DISPATCHER'"
              :key="`rules-${employee.employeeId}`"
              @session-expired="sessionExpired"
            />
          </div>
        </div>
        <NetworkTransferPanel id="network-transfers" :key="employee.employeeId"
                              :dispatcher="employee.role === 'NETWORK_DISPATCHER'"
                              @session-expired="sessionExpired" />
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
  background: var(--c-nav);
  color: #f8fafc;
  box-shadow: 0 2px 10px rgb(15 23 42 / 14%);
}
.top-inner {
  width: min(calc(100% - 32px), 1200px);
  margin: 0 auto;
  min-height: 64px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.brand { display: flex; align-items: center; gap: 12px; }
.brand-mark {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: linear-gradient(135deg, #14b8a6, #0f766e);
  color: #fff;
  font-weight: 700;
  display: grid;
  place-items: center;
}
.brand small { display: block; font-size: 12px; color: #94a3b8; }
.top-nav { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.nav-pill {
  padding: 6px 14px;
  border-radius: 999px;
  color: #e2e8f0;
  text-decoration: none;
  font-size: 14px;
  border: 1px solid rgb(255 255 255 / 16%);
}
.nav-pill:hover { background: rgb(255 255 255 / 10%); }
.nav-pill.primary-link { background: var(--c-brand); border-color: var(--c-brand); color: #fff; font-weight: 600; }
.nav-logout {
  min-height: 34px;
  padding: 5px 14px;
  color: #fff;
  background: rgb(255 255 255 / 10%);
  border-color: rgb(255 255 255 / 22%);
}
.nav-logout:hover:not(:disabled) { background: rgb(255 255 255 / 20%); }

main {
  width: min(calc(100% - 32px), 840px);
  margin: 28px auto 48px;
  display: grid;
  gap: 18px;
}
main.desktop { width: min(calc(100% - 32px), 1200px); }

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
  border-radius: 10px;
}
.role-card:hover:not(:disabled) {
  background: #fff;
  border-color: var(--c-brand);
  box-shadow: 0 4px 14px rgb(15 118 110 / 12%);
}
.role-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.role-desc { font-size: 12px; color: var(--c-muted); font-weight: 400; }
.role-account { font-size: 12px; color: var(--c-brand); font-family: ui-monospace, Consolas, monospace; }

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
.cta-btn:hover, .cta-link:hover { background: var(--c-brand-strong); }

.workspace-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(0, 0.85fr);
  gap: 18px;
  align-items: start;
}
.workspace-col { display: grid; gap: 18px; min-width: 0; }
@media (max-width: 920px) {
  .workspace-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
