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
import ExceptionPoolPanel from './ExceptionPoolPanel.vue'
import HitlDeskPanel from './HitlDeskPanel.vue'
import CourierWorkbenchPanel from './CourierWorkbenchPanel.vue'
import StationReturnPanel from './StationReturnPanel.vue'
import NetworkTransferPanel from './NetworkTransferPanel.vue'
import TransferHandoverPanel from './TransferHandoverPanel.vue'
import AreaAssignmentPanel from './AreaAssignmentPanel.vue'
import SortCreditsPanel from './SortCreditsPanel.vue'
import SettlementLedgerPanel from './SettlementLedgerPanel.vue'
import ParcelBoardPanel from './ParcelBoardPanel.vue'
import OfflineSyncPanel from './OfflineSyncPanel.vue'
import BatchOpsPanel from './BatchOpsPanel.vue'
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
const courierScanRevision = ref(0)
const courierWorkbench = ref<InstanceType<typeof CourierWorkbenchPanel> | null>(null)

function refreshCourierWorkbench() {
  void courierWorkbench.value?.refresh()
}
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
const demoBannerDismissed = ref(false)
// PC 控制台对象式视图：一屏只处理一个业务对象（对标 ShipStation/AfterShip）
const consoleView = ref<'overview' | 'parcels' | 'inbound' | 'transfers' | 'settlement' | 'tickets'>('overview')
const boardBucket = ref<'all' | 'IN_STATION' | 'OUT_FOR_DELIVERY' | 'AWAITING_PICKUP' | 'PENDING_STATION_RETURN' | 'DELIVERED' | 'EXCEPTION'>('all')
function gotoConsole(view: typeof consoleView.value, bucket: typeof boardBucket.value = 'all') {
  boardBucket.value = bucket
  consoleView.value = view
}
const overview = ref({ inStation: 0, outForDelivery: 0, awaitingPickup: 0, pendingReturn: 0, delivered: 0, stale24: 0, total: 0 })
const pendingReturnCandidates = ref<{ waybillNo: string; label: string }[]>([])
const signRate = computed(() =>
  overview.value.total ? Math.round(overview.value.delivered / overview.value.total * 100) : 0,
)

// 角色端分离：调度员走 PC 宽屏控制台；网点操作员与配送员一样走手机端极简作业页
const isDispatcher = computed(() =>
  employee.value?.role === 'NETWORK_DISPATCHER' && !employee.value.mustChangePassword,
)
const isOperator = computed(() =>
  employee.value?.role === 'NETWORK_OPERATOR' && !employee.value.mustChangePassword,
)
const isCourier = computed(() => employee.value?.role === 'NETWORK_COURIER' && !employee.value.mustChangePassword)

// 操作员手机端：今日计件 + 底部 Tab 锚点导航（单页堆叠，分拨交接保持常显以兼容连续扫码作业）
const operatorCredits = ref(0)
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

const courierTab = ref<'work' | 'batch' | 'offline'>('work')
function gotoCourierTab(tab: 'work' | 'batch' | 'offline') {
  courierTab.value = tab
  document.getElementById(`cu-${tab}`)?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

onMounted(async () => {
  try {
    await loadSession()
    if (isDispatcher.value || isOperator.value) void loadOverview()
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
  if (!isDispatcher.value && !isOperator.value) return
  overviewLoading.value = true
  try {
    const batches = await requestJson<BatchSummary[]>('/staff/inbound-batches')
    const counts = { inStation: 0, outForDelivery: 0, awaitingPickup: 0, pendingReturn: 0, delivered: 0, stale24: 0, total: 0 }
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
        else if (meta.stage === 'AT_PICKUP_STATION') counts.awaitingPickup++
        else counts.inStation++
        // 24h 滞留预警：未妥投且最后一个履约事件已超过 24 小时（仅统计最新批次抽样）
        const lastAt = item.events.length ? item.events[item.events.length - 1].occurredAt : null
        if (meta.stage !== 'DELIVERED' && lastAt && Date.now() - Date.parse(lastAt) > 24 * 3600 * 1000) counts.stale24++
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
    if (isDispatcher.value || isOperator.value) void loadOverview()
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
    if (isDispatcher.value || isOperator.value) void loadOverview()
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
    if (isDispatcher.value || isOperator.value) void loadOverview()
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

  <!-- 配送员手机仿真壳 -->
  <PhoneShell
    v-if="isCourier && employee"
    title="配送员工作台"
    :subtitle="`${employee.unitName} · 小陈`"
  >
    <template #actions>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <div id="cu-work">
      <CourierWorkbenchPanel ref="courierWorkbench" :key="employee.employeeId" @session-expired="sessionExpired" />
    </div>
    <div id="cu-batch">
      <BatchOpsPanel :key="`batch-${employee.employeeId}`" :revision="courierScanRevision"
        @committed="refreshCourierWorkbench" @session-expired="sessionExpired" />
    </div>
    <div id="cu-offline">
      <OfflineSyncPanel :key="`offline-${employee.employeeId}`"
        :account-scope="`${employee.unitId}:${employee.employeeId}:${employee.workerId}`"
        @synced="courierScanRevision++; refreshCourierWorkbench()" @session-expired="sessionExpired" />
    </div>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
    <template #footer>
      <button type="button" :aria-pressed="courierTab === 'work'" @click="gotoCourierTab('work')">作业</button>
      <button type="button" :aria-pressed="courierTab === 'batch'" @click="gotoCourierTab('batch')">批量</button>
      <button type="button" :aria-pressed="courierTab === 'offline'" @click="gotoCourierTab('offline')">离线</button>
    </template>
  </PhoneShell>

  <PhoneShell v-else-if="employee?.role === 'NETWORK_TRANSFER_DRIVER' && !employee.mustChangePassword"
              title="转运司机工作台" :subtitle="employee.unitName">
    <template #actions>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <TransferDriverWorkbench :key="employee.employeeId" @session-expired="sessionExpired" />
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </PhoneShell>

  <!-- 网点操作员手机作业页：顶部计件 + 大字扫码 + 交接常显 + 补分/返站/查询折叠，底部 Tab 锚点切换 -->
  <PhoneShell v-else-if="isOperator && employee" title="网点操作员" :subtitle="`${employee.unitName} · 分拣作业`">
    <template #actions>
      <button type="button" :disabled="working" @click="logout">退出</button>
    </template>
    <SortCreditsPanel :key="`credits-${employee.employeeId}`" :revision="operatorCredits" @session-expired="sessionExpired" />
    <div id="op-scan">
      <InboundBatchPanel ref="operatorInbound" :key="`inbound-${employee.employeeId}`" :dispatcher="false" mobile
                         @credited="operatorCredits++" @session-expired="sessionExpired" />
    </div>
    <details id="op-aux" class="panel op-details">
      <summary>补分与返站</summary>
      <div class="op-details-body">
        <AreaAssignmentPanel :scanning="false" @assigned="operatorAssigned" @session-expired="sessionExpired" />
        <StationReturnPanel :key="`ret-${employee.employeeId}`" :demo-candidates="pendingReturnCandidates"
                            @returned="loadOverview" @session-expired="sessionExpired" />
      </div>
    </details>
    <div id="op-handover">
      <TransferHandoverPanel :key="`handover-${employee.employeeId}`" role="operator" @session-expired="sessionExpired" />
    </div>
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
          <a v-if="employee?.role === 'NETWORK_DISPATCHER' && !employee.mustChangePassword"
             class="nav-pill primary-link" href="./planning-draft.html">配送草案</a>
          <a class="nav-pill" href="/recipient.html">收件人查件</a>
          <button v-if="isDispatcher" type="button" class="nav-pill" @click="gotoConsole('transfers')">驿站分拨</button>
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
            <p class="muted">输入网点员工账号，或直接点选下方演示角色一键体验。</p>
          </div>
          <label>登录名 <input v-model="loginName" required maxlength="64" autocomplete="username" placeholder="例如 dispatcher-zhou…"></label>
          <label>密码 <input v-model="password" required type="password" autocomplete="current-password" placeholder="请输入登录密码…"></label>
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
                <span class="badge" :class="role.badge === '手机端' ? 'badge--orange' : 'badge--blue'">
                  {{ role.badge }}
                </span>
              </div>
              <p class="role-desc">{{ role.desc }}</p>
              <span class="role-account">{{ role.maskedPhone ?? '免密一键进入' }}</span>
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

      <!-- 调度员 PC 控制台：左侧模块导航 + 五大模块组（调研报告模块四） -->
      <template v-else-if="isDispatcher">
        <div class="console-shell">
          <aside class="console-side">
            <div class="side-head">
              <span class="badge badge--blue">{{ roleNames[employee.role] }}</span>
              <strong>{{ employee.unitName }} · 运营工作台</strong>
            </div>
            <nav class="side-nav" aria-label="控制台模块导航">
              <button type="button" :aria-current="consoleView === 'overview' ? 'page' : undefined" @click="gotoConsole('overview')">今日概览</button>
              <button type="button" :aria-current="consoleView === 'parcels' ? 'page' : undefined" @click="gotoConsole('parcels')">运单</button>
              <button type="button" :aria-current="consoleView === 'inbound' ? 'page' : undefined" @click="gotoConsole('inbound')">入站批次</button>
              <button type="button" :aria-current="consoleView === 'transfers' ? 'page' : undefined" @click="gotoConsole('transfers')">驿站交接</button>
              <button type="button" :aria-current="consoleView === 'settlement' ? 'page' : undefined" @click="gotoConsole('settlement')">结算与冲正</button>
              <button type="button" :aria-current="consoleView === 'tickets' ? 'page' : undefined" @click="gotoConsole('tickets')">客服工单</button>
            </nav>
            <div class="side-actions">
              <button type="button" :disabled="overviewLoading" @click="loadOverview">
                {{ overviewLoading ? '同步中…' : '刷新指标' }}
              </button>
              <a class="cta-btn" href="./planning-draft.html">打开配送草案 →</a>
            </div>
          </aside>
          <div class="console-main">
            <p v-if="!demoBannerDismissed" class="demo-banner" role="status">
              演示模式：异常工单、客服工单与结算台账为演示数据；入站、派送、驿站与收件人查件连接真实本地服务。
              <button type="button" @click="demoBannerDismissed = true">知道了</button>
            </p>
            <section v-if="consoleView === 'overview'" class="console-group" id="console-overview">
              <header class="group-head">
                <h1>今日概览</h1>
                <p class="muted">点指标卡直达对应运单状态桶处理</p>
              </header>
              <section class="metric-grid" aria-label="网点运单概览">
                <button type="button" class="metric blue" @click="gotoConsole('parcels', 'IN_STATION')">
                  <span class="metric-label">待派送（在站）</span>
                  <strong class="metric-value">{{ overview.inStation }}</strong>
                  <span class="metric-hint">最新批次共 {{ overview.total }} 票</span>
                </button>
                <button type="button" class="metric orange" @click="gotoConsole('parcels', 'OUT_FOR_DELIVERY')">
                  <span class="metric-label">派送中</span>
                  <strong class="metric-value">{{ overview.outForDelivery }}</strong>
                  <span class="metric-hint">配送员上门派送中</span>
                </button>
                <button type="button" class="metric violet" @click="gotoConsole('parcels', 'AWAITING_PICKUP')">
                  <span class="metric-label">待取件</span>
                  <strong class="metric-value">{{ overview.awaitingPickup }}</strong>
                  <span class="metric-hint">驿站已备好，待收件人领取</span>
                </button>
                <button type="button" class="metric red" @click="gotoConsole('parcels', 'PENDING_STATION_RETURN')">
                  <span class="metric-label">待返站</span>
                  <strong class="metric-value">{{ overview.pendingReturn }}</strong>
                  <span class="metric-hint">待操作员扫码实物收回</span>
                </button>
                <button type="button" class="metric green" @click="gotoConsole('parcels', 'DELIVERED')">
                  <span class="metric-label">已签收</span>
                  <strong class="metric-value">{{ overview.delivered }}</strong>
                  <span class="metric-hint">已妥投交付收件人</span>
                </button>
                <div class="metric violet">
                  <span class="metric-label">今日签收率</span>
                  <strong class="metric-value">{{ signRate }}%</strong>
                  <span class="metric-hint">最新批次抽样 {{ overview.delivered }} / {{ overview.total }} 票</span>
                </div>
                <div class="metric red">
                  <span class="metric-label">超 24h 未更新</span>
                  <strong class="metric-value">{{ overview.stale24 }}</strong>
                  <span class="metric-hint">超 24 小时无新履约事件</span>
                </div>
              </section>

              <div class="group-grid">
                <WaybillLookupPanel
                  id="console-lookup"
                  :key="`lookup-${employee.employeeId}`"
                  @session-expired="sessionExpired"
                />
              </div>
            </section>

            <section v-else-if="consoleView === 'parcels'" class="console-group" id="console-parcels">
              <ParcelBoardPanel
                :key="`board-${employee.employeeId}`"
                :initial-bucket="boardBucket"
                @session-expired="sessionExpired"
              />
            </section>

            <section v-else-if="consoleView === 'inbound'" class="console-group" id="console-ops">
              <header class="group-head">
                <h2>入站批次</h2>
                <p class="muted">批次实收、格口分区规则与当班运力</p>
              </header>
              <div class="group-grid group-grid--ops">
                <div class="workspace-col">
                  <InboundBatchPanel
                    id="console-inbound"
                    :key="`inbound-${employee.employeeId}`"
                    :dispatcher="true"
                    @session-expired="sessionExpired"
                  />
                  <AreaRulePanel
                    :key="`rules-${employee.employeeId}`"
                    @session-expired="sessionExpired"
                  />
                </div>
                <StationQueryPanel
                  id="console-areas"
                  :key="`station-${employee.employeeId}`"
                  :dispatcher="true"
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
                <h2>结算与冲正</h2>
                <p class="muted">不可变派费流水、扣罚申诉与冲正追溯</p>
              </header>
              <SettlementLedgerPanel :key="`settle-${employee.employeeId}`" />
            </section>

            <section v-else class="console-group" id="console-hitl">
              <header class="group-head">
                <h2>客服工单</h2>
                <p class="muted">异常工单池 + 三栏人机协同坐席</p>
              </header>
              <div class="group-grid">
                <ExceptionPoolPanel :key="`pool-${employee.employeeId}`" />
                <HitlDeskPanel :key="`hitl-${employee.employeeId}`" />
              </div>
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
