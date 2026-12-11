<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import EtaPanel from './EtaPanel.vue'
import { startEtaRefresh } from './etaApi'
import { ApiError, postJson, requestJson } from './api'
import { classifyFromEventType } from './demoData'
import { actorLabel } from './parcelBoard'
import { notify } from './toast'
import ToastHost from './ToastHost.vue'
import PhoneShell from './PhoneShell.vue'
import AiChatPanel from './AiChatPanel.vue'
import TechDetails from './TechDetails.vue'
import {
  getRecipientParcel, getRecipientPickupCode, listRecipientParcels, putRecipientPreference,
  type ContactPreference, type RecipientParcel, type RecipientParcelDetail, type RecipientParcelPage,
  type RecipientPickupCode,
} from './recipientApi'

type RecipientSession = { type: 'RECIPIENT'; recipientId: string }
type Session = RecipientSession | { type: 'EMPLOYEE' }
type Challenge = { challengeId: string; expiresAt: string }

const DEMO_RECIPIENT_PHONE = '+8610000000101'

const loading = ref(true)
const busy = ref(false)
const session = ref<Session | null>(null)
const phone = ref('')
const code = ref('')
const challenge = ref<Challenge | null>(null)
const error = ref('')
const parcels = ref<RecipientParcelPage | null>(null)
const detail = ref<RecipientParcelDetail | null>(null)
const etaFailed = ref(false)
const homeOnly = ref(false)
const timeWindow = ref('')
const leaveAtDoor = ref(false)
const contactPreference = ref<ContactPreference | ''>('')
const timeWindows = [
  { value: '09:00-12:00', label: '上午 09:00-12:00' },
  { value: '14:00-18:00', label: '下午 14:00-18:00' },
  { value: '18:00-21:00', label: '晚间 18:00-21:00' },
]
const customTimeWindow = computed(() =>
  timeWindow.value && !timeWindows.some(option => option.value === timeWindow.value)
    ? timeWindow.value : '',
)
const pickup = ref<RecipientPickupCode | null>(null)
const pickupLoading = ref(false)
const savingPreference = ref(false)
const chatOpen = ref(false)
const chatWaybill = ref('')
const chatParcelId = ref('')
const firstParcel = computed(() => parcels.value?.items[0] ?? null)
function setPreferenceForm(parcel: RecipientParcelDetail | null) {
  homeOnly.value = parcel?.homeOnly ?? false
  timeWindow.value = parcel?.preferenceTimeWindow ?? ''
  leaveAtDoor.value = parcel?.preferenceLeaveAtDoor ?? false
  contactPreference.value = parcel?.preferenceContactMode ?? ''
}

watch(() => detail.value?.parcelId, () => setPreferenceForm(detail.value))

async function savePreference() {
  const parcelId = detail.value?.parcelId
  if (!parcelId || savingPreference.value) return
  savingPreference.value = true
  try {
    const saved = await putRecipientPreference({
      parcelId,
      homeOnly: homeOnly.value,
      timeWindow: timeWindow.value || null,
      leaveAtDoor: leaveAtDoor.value,
      contactPreference: contactPreference.value || null,
    })
    if (detail.value?.parcelId === saved.parcelId) {
      detail.value = {
        ...detail.value,
        homeOnly: saved.homeOnly,
        preferenceTimeWindow: saved.timeWindow,
        preferenceLeaveAtDoor: saved.leaveAtDoor,
        preferenceContactMode: saved.contactPreference,
      }
      setPreferenceForm(detail.value)
    }
    notify('收件偏好已保存。', 'success')
  } catch (reason) {
    if (reason instanceof ApiError && reason.status === 401) showError(reason)
    else notify(reason instanceof Error ? reason.message : '保存偏好失败。', 'error')
  } finally {
    savingPreference.value = false
  }
}
function openChat(parcelId: string, waybillNo?: string) {
  chatParcelId.value = parcelId
  chatWaybill.value = waybillNo ?? ''
  chatOpen.value = true
}
// 倒序时间轴：最新节点置顶（对标商用查件页）
const timelineDesc = computed(() => [...(detail.value?.timeline ?? [])].reverse())
const heroEvent = computed(() => detail.value?.timeline.at(-1))
const pickupFact = computed(() => {
  const event = heroEvent.value
  return event?.eventType === 'STATION_PICKUP_READY' || event?.eventType === 'STATION_PICKED_UP' ? event : null
})
const readyAt = computed(() => pickupFact.value?.eventType === 'STATION_PICKUP_READY' ? pickupFact.value.occurredAt : null)
const visiblePickup = computed(() =>
  readyAt.value && pickup.value?.parcelId === detail.value?.parcelId ? pickup.value : null,
)
const recipientSubtitle = computed(() => {
  if (session.value?.type !== 'RECIPIENT') return '江岸末端配送 · 实时追踪'
  // 列表接口可只返回运单摘要。仅在有真实收件信息时显示姓名和掩码号码。
  const parcel = detail.value
  return [parcel?.recipientName, parcel?.maskedPhone].filter(Boolean).join(' · ') || '我的包裹'
})

watch([() => detail.value?.parcelId, readyAt], async ([parcelId, ready], _, onCleanup) => {
  pickup.value = null
  pickupLoading.value = false
  if (!parcelId || !ready) return
  const request = new AbortController()
  onCleanup(() => request.abort())
  pickupLoading.value = true
  try {
    const result = await getRecipientPickupCode(parcelId, request.signal)
    if (!request.signal.aborted) pickup.value = result
  } catch (reason) {
    if (request.signal.aborted) return
    if (reason instanceof ApiError && reason.status === 401) showError(reason)
    // 409 或其他暂不可用情况使用人工核验。
  } finally {
    if (!request.signal.aborted) pickupLoading.value = false
  }
})

// 横向四步进度（对标快递100/顺丰首屏 stepper）：驿站自取与上门派送两套文案
const stepper = computed(() => {
  const station = detail.value?.agreedMethod === 'PICKUP'
  const labels = station ? ['已揽收', '运输中', '待取件', '已领取'] : ['已揽收', '运输中', '派送中', '已签收']
  const type = heroEvent.value?.eventType
  const failed = type === 'DELIVERY_FAILED'
  let current = detail.value?.timeline.length ? 1 : 0
  if (type === 'COURIER_PICKED_UP' || type === 'STATION_PICKUP_READY' || failed) current = 2
  if (type === 'DELIVERED_TO_RECIPIENT' || type === 'STATION_PICKED_UP') current = 3
  return labels.map((label, index) => ({
    label: failed && index === 2 && !station ? '派送异常' : label,
    state: index < current ? 'done' : index === current ? (failed ? 'failed' : 'current') : 'todo',
  }))
})

// 节点标题用收件人视角人话；后端内部话术降级为描述行
const NODE_TITLES: Record<string, string> = {
  INBOUND_RECEIVED: '包裹到达派送网点',
  COURIER_PICKED_UP: '快递员已取件，正在派送',
  DELIVERY_FAILED: '本次派送未成功',
  DELIVERED_TO_RECIPIENT: '收件人已签收',
  STATION_PICKUP_READY: '驿站已备好，待取件',
  STATION_PICKED_UP: '已在驿站领取',
}
function nodeTitle(event: { eventType?: string | null; label?: string | null }) {
  return (event.eventType && NODE_TITLES[event.eventType]) || event.label || '暂无可公开的进度'
}

// 包裹卡片流按履约状态分组：待取件 → 派送中 → 在站 → 异常 → 已签收
const parcelGroups = computed(() => {
  const groups: { key: string; label: string; tone: string; items: RecipientParcel[] }[] = [
    { key: 'AT_PICKUP_STATION', label: '待取件', tone: 'blue', items: [] },
    { key: 'OUT_FOR_DELIVERY', label: '派送中', tone: 'orange', items: [] },
    { key: 'IN_STATION', label: '运输中', tone: 'blue', items: [] },
    { key: 'PENDING_STATION_RETURN', label: '异常', tone: 'red', items: [] },
    { key: 'DELIVERED', label: '已签收', tone: 'green', items: [] },
  ]
  for (const parcel of parcels.value?.items ?? []) {
    const stage = classifyFromEventType(parcel.latestEvent?.eventType).stage
    const group = groups.find(item => item.key === stage) ?? groups[2]
    group.items.push(parcel)
  }
  return groups.filter(group => group.items.length)
})

// 无法使用剪贴板时，保留当前凭证用于手工核验。
async function copyCredential(value: string) {
  if (!navigator.clipboard) {
    notify('当前环境不支持自动复制，请手动记录凭证', 'warning')
    return
  }
  try {
    await navigator.clipboard.writeText(value)
    notify('取件凭证已复制', 'success')
  } catch {
    notify('复制失败，请手动记录凭证', 'warning')
  }
}

watch(() => detail.value?.parcelId, (parcelId, _, onCleanup) => {
  etaFailed.value = false
  if (!parcelId) return
  let pending: AbortController | undefined
  const stopRefresh = startEtaRefresh(async () => {
    const current = detail.value
    if (pending || busy.value || savingPreference.value
        || !current || current.parcelId !== parcelId || current.actualDelivery) return
    const request = new AbortController()
    pending = request
    try {
      const fresh = await getRecipientParcel(parcelId, request.signal)
      if (!request.signal.aborted && detail.value === current) {
        detail.value = fresh
        etaFailed.value = false
      }
    } catch (reason) {
      if (request.signal.aborted || detail.value !== current) return
      if (reason instanceof ApiError && (reason.status === 401 || reason.status === 404)) {
        detail.value = null
        showError(reason)
      } else {
        detail.value = { ...current, eta: null }
        etaFailed.value = true
      }
    } finally {
      pending = undefined
    }
  })
  onCleanup(() => {
    stopRefresh()
    pending?.abort()
  })
})

const eventTime = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', timeZone: 'Asia/Shanghai', hourCycle: 'h23',
})
const expiryTime = new Intl.DateTimeFormat('zh-CN', {
  hour: '2-digit', minute: '2-digit', second: '2-digit', timeZone: 'Asia/Shanghai', hourCycle: 'h23',
})

function formatBeijingTime(iso: string) {
  return `${eventTime.format(new Date(iso))} (+08:00)`
}

function showError(reason: unknown) {
  if (session.value?.type === 'RECIPIENT' && reason instanceof ApiError && reason.status === 401) {
    clearSession()
  }
  error.value = reason instanceof ApiError ? reason.message : '服务暂不可用，请重试。'
}

onMounted(async () => {
  try {
    session.value = await requestJson<Session>('/auth/session')
    if (session.value.type === 'RECIPIENT') await loadParcels()
  } catch (reason) {
    if (!(reason instanceof ApiError && reason.status === 401)) showError(reason)
  } finally {
    loading.value = false
  }
  const params = new URLSearchParams(window.location.search)
  if (params.get('demo') === 'zhang' && session.value?.type !== 'RECIPIENT') {
    await quickDemoLogin()
  }
})

async function run(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await action()
  } catch (reason) {
    showError(reason)
  } finally {
    busy.value = false
  }
}

function clearChallenge() {
  challenge.value = null
  code.value = ''
}

function clearSession() {
  session.value = null
  parcels.value = null
  detail.value = null
}

async function loadParcels(page = 1) {
  parcels.value = await listRecipientParcels(page)
}

function changePage(page: number) {
  return run(() => loadParcels(page))
}

function openParcel(parcelId: string) {
  return run(async () => {
    try {
      detail.value = await getRecipientParcel(parcelId)
      etaFailed.value = false
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 404) detail.value = null
      throw reason
    }
  })
}

function closeParcel() {
  error.value = ''
  detail.value = null
}

function sendCode() {
  return run(async () => {
    challenge.value = await postJson<Challenge>('/recipient-auth/otp-challenges', { phone: phone.value })
    code.value = ''
    notify('验证码已发送，请查收', 'info')
  })
}

function login() {
  if (!challenge.value) return sendCode()
  const challengeId = challenge.value.challengeId
  return run(async () => {
    session.value = await postJson<RecipientSession>('/recipient-auth/login', { phone: phone.value, challengeId, code: code.value })
    clearChallenge()
    phone.value = ''
    await loadParcels()
    notify('登录成功，已同步您的包裹', 'success')
  })
}

async function quickDemoLogin() {
  await run(async () => {
    if (session.value?.type === 'EMPLOYEE') {
      try { await postJson<void>('/auth/logout') } catch { /* ignore */ }
      clearSession()
    }
    phone.value = DEMO_RECIPIENT_PHONE
    const issued = await postJson<Challenge>('/recipient-auth/otp-challenges', { phone: DEMO_RECIPIENT_PHONE })
    challenge.value = issued
    const otpResp = await fetch('/api/v1/recipient-auth/demo-otp').catch(() => null)
    if (otpResp?.ok) {
      const data = await otpResp.json() as { code?: string }
      if (data.code && /^\d{6}$/.test(data.code)) {
        session.value = await postJson<RecipientSession>('/recipient-auth/login', {
          phone: DEMO_RECIPIENT_PHONE,
          challengeId: issued.challengeId,
          code: data.code,
        })
        clearChallenge()
        phone.value = ''
        await loadParcels()
        notify('已一键登录：收件人-张先生', 'success')
        return
      }
    }
    notify('已为张先生发送演示验证码，请在收件箱查看 6 位验证码后登录', 'info')
  })
}

function logout() {
  return run(async () => {
    try {
      await postJson<void>('/auth/logout')
    } catch (reason) {
      if (!(reason instanceof ApiError && reason.status === 401)) throw reason
    }
    clearSession()
    notify('已退出登录', 'info')
  })
}
</script>

<template>
  <ToastHost />
  <PhoneShell
    title="收件人查件"
    :subtitle="recipientSubtitle"
  >
    <template #actions>
      <a class="bar-link" href="/">员工端</a>
      <button v-if="session?.type === 'RECIPIENT'" type="button" :disabled="busy" @click="logout">退出</button>
    </template>

    <p v-if="loading" class="panel skeleton-stack" role="status" aria-label="正在读取会话…">
      <span class="skeleton skeleton-line w-40" />
      <span class="skeleton skeleton-line w-60" />
      <span class="skeleton skeleton-card" />
    </p>

    <section v-else-if="session?.type === 'EMPLOYEE'" class="panel stack">
      <h1>当前使用员工会话</h1>
      <p class="muted">退出员工会话后即可登录收件人账号，或直接点下方一键切换。</p>
      <div class="btn-row">
        <button type="button" class="primary" :disabled="busy" @click="quickDemoLogin">一键切换：收件人-张先生</button>
        <button type="button" :disabled="busy" @click="logout">仅退出员工会话</button>
      </div>
    </section>

    <section v-else-if="session?.type === 'RECIPIENT'" class="panel stack">
      <div class="actions">
        <h1>{{ detail ? '包裹详情' : '我的包裹' }}</h1>
        <span v-if="!detail && parcels" class="badge badge--blue">共 {{ parcels.total }} 件</span>
        <button v-if="!detail && firstParcel" type="button" class="chat-entry" @click="openChat(firstParcel.parcelId, firstParcel.waybillNo)">问 AI</button>
      </div>
      <p v-if="busy" class="muted" role="status">正在同步最新履约进度…</p>
      <div v-if="busy && !parcels" class="skeleton-list" aria-hidden="true">
        <span v-for="i in 3" :key="i" class="skeleton skeleton-card" />
      </div>

      <Transition name="overlay">
        <button v-if="chatOpen" type="button" class="drawer-overlay" aria-label="关闭客服" @click="chatOpen = false" />
      </Transition>
      <Transition name="drawer">
        <AiChatPanel v-if="chatOpen" :parcel-id="chatParcelId" :waybill-no="chatWaybill" @close="chatOpen = false" />
      </Transition>

      <!-- 包裹详情 + 纵向物流详情 -->
      <template v-if="detail">
        <div class="detail-nav">
          <button type="button" class="back-btn" :disabled="busy" @click="closeParcel">← 返回包裹列表</button>
          <button type="button" class="chat-entry" @click="openChat(detail.parcelId, detail.waybillNo)">AI 客服</button>
        </div>

        <div class="detail-card">
          <div class="detail-top">
            <div>
              <span class="muted">运单号</span>
              <strong class="waybill-code">{{ detail.waybillNo }}</strong>
            </div>
            <span
              class="badge"
              :class="`badge--${classifyFromEventType(detail.timeline.at(-1)?.eventType).tone}`"
            >
              {{ classifyFromEventType(detail.timeline.at(-1)?.eventType).label }}
            </span>
          </div>
          <p class="hero-line">
            <strong class="hero-status">{{ classifyFromEventType(heroEvent?.eventType).label }}</strong>
            <span class="hero-sub">{{ heroEvent ? nodeTitle(heroEvent) : '暂无可公开的进度' }}</span>
          </p>
          <ol class="h-stepper" aria-label="履约进度">
            <li
              v-for="(step, index) in stepper"
              :key="index"
              :class="step.state"
              :aria-current="step.state === 'current' || step.state === 'failed' ? 'step' : undefined"
            >
              <span class="s-dot" aria-hidden="true" />
              <span class="s-label">{{ step.label }}</span>
            </li>
          </ol>
          <p v-if="detail.agreedMethod" class="detail-meta">
            约定方式：<strong>{{ detail.agreedMethod === 'HOME' ? '上门配送' : '驿站自取' }}</strong>
          </p>
          <p v-if="detail.recipientName || detail.maskedPhone" class="detail-meta">
            收件人：{{ detail.recipientName }} {{ detail.maskedPhone }}
          </p>
          <p v-if="detail.address" class="detail-meta">收货地址：{{ detail.address }}</p>
          <TechDetails>
            <span translate="no">parcelId：{{ detail.parcelId }}</span>
          </TechDetails>
        </div>

        <EtaPanel :estimate="detail.eta" :actual-delivery="detail.actualDelivery" :refresh-error="etaFailed"
          :refreshable="!busy" @refresh="openParcel(detail.parcelId)" />

        <section v-if="pickupFact" class="panel stack" aria-label="驿站自取">
          <h2 class="panel-title">{{ pickupFact.eventType === 'STATION_PICKED_UP' ? '驿站已领取' : '驿站已备好待取' }}</h2>
          <div v-if="pickupFact.eventType === 'STATION_PICKUP_READY'" class="pickup-credential">
            <p v-if="pickupLoading" role="status">正在读取取件码…</p>
            <template v-else-if="visiblePickup?.pickupCode">
              <span class="credential-label">取件码</span>
              <strong class="credential-code">{{ visiblePickup.pickupCode }}</strong>
              <button type="button" class="copy-btn" @click="copyCredential(visiblePickup.pickupCode)">复制取件码</button>
            </template>
            <template v-else>
              <span class="credential-label">取件凭证 · 运单号</span>
              <strong class="credential-code">{{ detail.waybillNo }}</strong>
              <button type="button" class="copy-btn" @click="copyCredential(detail.waybillNo)">复制运单号</button>
              <p class="credential-note" role="status">取件码暂不可用。请向驿站工作人员出示运单号与收件手机号，人工核验取件。</p>
            </template>
          </div>
          <strong v-if="visiblePickup?.stationName || pickupFact.stationName">{{ visiblePickup?.stationName || pickupFact.stationName }}</strong>
          <p v-if="visiblePickup?.stationAddress || pickupFact.stationAddress" class="detail-meta">{{ visiblePickup?.stationAddress || pickupFact.stationAddress }}</p>
          <time :datetime="visiblePickup?.readyAt || pickupFact.occurredAt">{{ formatBeijingTime(visiblePickup?.readyAt || pickupFact.occurredAt) }}</time>
        </section>
        <h2 class="panel-title">物流详情</h2>
        <section class="panel stack preference-card" aria-label="收件偏好">
          <strong>收件偏好</strong>
          <label class="preference-option">送货要求
            <select v-model="homeOnly" :disabled="savingPreference">
              <option :value="false">允许驿站或柜自取</option>
              <option :value="true">必须送货上门</option>
            </select>
          </label>
          <label class="preference-option">配送时间
            <select v-model="timeWindow" :disabled="savingPreference">
              <option value="">不限</option>
              <option v-if="customTimeWindow" :value="customTimeWindow">{{ customTimeWindow }}</option>
              <option v-for="option in timeWindows" :key="option.value" :value="option.value">{{ option.label }}</option>
            </select>
          </label>
          <label class="preference-option">联系偏好
            <select v-model="contactPreference" :disabled="savingPreference">
              <option value="">不限</option>
              <option value="CALL_BEFORE">派前电联</option>
              <option value="SMS_ONLY">短信通知</option>
              <option value="DO_NOT_CALL">勿电联</option>
            </select>
          </label>
          <label class="preference-option">
            <input v-model="leaveAtDoor" type="checkbox" :disabled="savingPreference" />允许放门口
          </label>
          <button type="button" class="primary" :disabled="savingPreference" @click="savePreference">保存偏好</button>
        </section>
        <p v-if="!detail.timeline.length" class="empty-state">暂无可公开的履约进度。</p>
        <ol v-else class="v-timeline" aria-label="物流详情（北京时间）">
          <li
            v-for="(event, index) in timelineDesc"
            :key="index"
            class="v-node"
            :class="{
              latest: index === 0,
              done: index > 0,
              toneRed: event.eventType === 'DELIVERY_FAILED',
              toneGreen: classifyFromEventType(event.eventType).tone === 'green',
              toneOrange: event.eventType === 'COURIER_PICKED_UP',
            }"
          >
            <span class="v-dot" aria-hidden="true" />
            <div class="v-content">
              <div class="v-head">
                <strong>{{ nodeTitle(event) }}</strong>
                <span v-if="index === 0" class="badge"
                      :class="`badge--${classifyFromEventType(event.eventType).tone}`">最新</span>
              </div>
              <p class="detail-meta node-raw">{{ event.label }}</p>
              <p v-if="event.actorName || event.actorRole" class="detail-meta">{{ actorLabel(event.actorName, event.actorRole) }}</p>
              <p v-if="event.stationName" class="detail-meta">
                {{ event.stationName }}<template v-if="event.stationAddress"> · {{ event.stationAddress }}</template>
              </p>
              <time :datetime="event.occurredAt">{{ formatBeijingTime(event.occurredAt) }}</time>
            </div>
          </li>
        </ol>
        <p v-if="detail.timeline.length" class="tz-note">所有节点均按北京时间（UTC+08:00）展示。</p>
      </template>

      <!-- 我的包裹列表 -->
      <template v-else-if="parcels">
        <p v-if="!parcels.items.length" class="empty-state">本页暂无包裹。</p>
        <template v-else>
          <section v-for="group in parcelGroups" :key="group.key" class="parcel-group">
            <div class="group-title">
              <span class="badge" :class="`badge--${group.tone}`">{{ group.label }}</span>
              <span class="group-count">{{ group.items.length }} 件</span>
            </div>
            <ul class="parcels">
              <li v-for="parcel in group.items" :key="parcel.parcelId">
                <button type="button" class="parcel-card" :disabled="busy" @click="openParcel(parcel.parcelId)">
                  <div class="parcel-row">
                    <code class="waybill-code">{{ parcel.waybillNo }}</code>
                    <span class="badge" :class="`badge--${classifyFromEventType(parcel.latestEvent?.eventType).tone}`">
                      {{ classifyFromEventType(parcel.latestEvent?.eventType).label }}
                    </span>
                  </div>
                  <p class="parcel-latest">{{ parcel.latestEvent ? nodeTitle(parcel.latestEvent) : '暂无可公开的进度' }}</p>
                  <p v-if="parcel.latestEvent?.stationName" class="parcel-addr">{{ parcel.latestEvent.stationName }}</p>
                  <p v-if="parcel.recipientName || parcel.maskedPhone" class="parcel-addr">
                    {{ parcel.recipientName }} {{ parcel.maskedPhone }}
                  </p>
                  <p v-if="parcel.address" class="parcel-addr">{{ parcel.address }}</p>
                  <div class="parcel-foot">
                    <time v-if="parcel.latestEvent?.occurredAt" :datetime="parcel.latestEvent.occurredAt">
                      {{ formatBeijingTime(parcel.latestEvent.occurredAt) }}
                    </time>
                    <span class="chevron">详情 ›</span>
                  </div>
                </button>
              </li>
            </ul>
          </section>
        </template>
        <nav v-if="parcels.page > 1 || parcels.total > parcels.pageSize" class="actions" aria-label="包裹分页">
          <button type="button" :disabled="busy || parcels.page <= 1" @click="changePage(parcels.page - 1)">上一页</button>
          <span class="muted">第 {{ parcels.page }} 页</span>
          <button type="button" :disabled="busy || parcels.page * parcels.pageSize >= parcels.total"
                  @click="changePage(parcels.page + 1)">下一页</button>
        </nav>
      </template>
      <button v-else-if="!busy" type="button" @click="changePage(1)">重新读取包裹</button>
    </section>

    <!-- 收件人登录 + 演示快捷入口 -->
    <template v-else>
      <form class="panel stack" @submit.prevent="login">
        <span class="badge badge--green">安全验证码登录</span>
        <h1>收件人登录</h1>
        <label>手机号
          <input v-model="phone" type="tel" autocomplete="tel" required maxlength="32"
                 placeholder="请输入收件手机号…" :disabled="busy" @input="clearChallenge">
        </label>
        <template v-if="challenge">
          <p class="muted" role="status">请求已受理，验证码有效至北京时间 {{ expiryTime.format(new Date(challenge.expiresAt)) }}。</p>
          <label>验证码
            <input v-model="code" autocomplete="one-time-code" inputmode="numeric" required pattern="[0-9]{6}"
                   maxlength="6" placeholder="6 位数字验证码…" :disabled="busy">
          </label>
          <button type="submit" :disabled="busy">登录</button>
          <button type="button" :disabled="busy" @click="sendCode">重新获取</button>
        </template>
        <button v-else type="submit" :disabled="busy">获取验证码</button>
      </form>

      <section class="panel stack demo-recipient-card">
        <div class="actions">
          <strong>演示快捷角色</strong>
          <span class="badge badge--orange">免输验证码</span>
        </div>
        <p class="muted">一键以「收件人-张先生（100****0101）」登录，体验 5 票真实包裹与纵向物流详情。</p>
        <button type="button" class="primary" :disabled="busy" @click="quickDemoLogin">
          {{ busy ? '正在登录…' : '一键登录：收件人-张先生' }}
        </button>
      </section>
    </template>

    <p v-if="error" class="error panel" role="alert">{{ error }}</p>
  </PhoneShell>
</template>

<style scoped>
.bar-link {
  color: #cbd5e1;
  font-size: 13px;
  text-decoration: none;
  margin-right: 6px;
}
.stack { display: grid; gap: 12px; }
.actions { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.btn-row { display: grid; gap: 8px; }
.muted { color: var(--c-muted); font-size: 13px; }
label { display: grid; gap: 5px; font-size: 14px; font-weight: 500; }

.parcels { display: grid; gap: 10px; margin: 0; padding: 0; list-style: none; }
.parcel-group { display: grid; gap: 8px; }
.group-title { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.group-count { font-size: 12px; color: var(--c-muted); font-family: var(--font-mono); }
.parcel-card {
  width: 100%;
  display: grid;
  gap: 6px;
  padding: 12px 14px;
  text-align: left;
  color: var(--c-text);
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-radius: 8px;
}
.parcel-card:hover:not(:disabled) {
  background: var(--c-surface-2);
  border-color: var(--c-brand);
}
.parcel-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.waybill-code {
  display: block;
  font-family: var(--font-mono);
  font-size: 15px;
  font-weight: 700;
  letter-spacing: .03em;
}
.detail-top .waybill-code { font-size: 18px; }
.parcel-latest { font-size: 14px; font-weight: 600; color: var(--c-text); }
.parcel-addr {
  font-size: 12px;
  color: var(--c-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.hero-line { display: flex; flex-direction: column; gap: 2px; margin: 10px 0 4px; }
.h-stepper { display: flex; list-style: none; margin: 14px 0 6px; padding: 0; }
.h-stepper li { flex: 1; display: grid; justify-items: center; gap: 6px; position: relative; }
.h-stepper li + li::before {
  content: '';
  position: absolute;
  top: 5px;
  right: 50%;
  width: 100%;
  height: 2px;
  background: var(--c-hair);
}
.h-stepper li.done + li::before, .h-stepper li.done::before { background: var(--c-green-strong); }
.h-stepper li.current::before, .h-stepper li.failed::before { background: var(--c-blue-line); }
.h-stepper li.failed::before { background: var(--c-red-line); }
.s-dot {
  z-index: 1;
  width: 12px;
  height: 12px;
  border-radius: 50%;
  background: var(--c-hair);
  box-shadow: 0 0 0 3px var(--c-surface);
}
.h-stepper li.done .s-dot { background: var(--c-green-strong); }
.h-stepper li.current .s-dot { background: var(--c-blue); }
.h-stepper li.failed .s-dot { background: var(--c-red-strong); }
.s-label { font-size: 12px; color: var(--c-muted); }
.h-stepper li.current .s-label { color: var(--c-text); font-weight: 600; }
.h-stepper li.failed .s-label { color: var(--c-red-strong); font-weight: 600; }
.hero-status { font-size: 24px; line-height: 1.2; letter-spacing: .01em; }
.hero-sub { font-size: 13px; color: var(--c-muted); }
.node-raw { opacity: .75; }
.parcel-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--c-muted);
  margin-top: 2px;
}
.chevron { color: var(--c-brand); font-weight: 600; }

.back-btn { justify-self: start; min-height: 34px; padding: 4px 12px; font-size: 13px; }
.detail-card {
  display: grid;
  gap: 6px;
  padding: 12px 14px;
  background: var(--c-surface);
  border: 1px solid var(--c-border);
  border-left: 3px solid var(--c-brand);
  border-radius: 8px;
}
.detail-top { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; }
.detail-meta { font-size: 13px; color: var(--c-muted); }

/* 取件凭证大卡：超大等宽运单号 + 一键复制（无取件码时的人工核验兜底） */
.pickup-credential {
  display: grid;
  justify-items: center;
  gap: 8px;
  padding: 16px 12px;
  text-align: center;
  background: var(--c-brand-soft);
  border: 1px dashed var(--c-blue-line);
  border-radius: var(--radius-sm);
}
.credential-label { font-size: 12px; color: var(--c-brand-strong); letter-spacing: .04em; }
.credential-code {
  font-family: var(--font-mono);
  font-size: 28px;
  font-weight: 700;
  letter-spacing: .06em;
  color: var(--c-text);
  word-break: break-all;
}
.copy-btn { min-height: 38px; padding: 5px 16px; font-size: 13px; color: var(--c-brand-strong); border-color: var(--c-blue-line); background: #fff; }
.credential-note { font-size: 12px; color: var(--c-muted); }

/* 收货偏好（真实 PUT /recipient/preferences） */
.preference-card { border-top: 3px solid var(--c-violet); }
.skeleton-stack { display: grid; gap: 8px; }
.skeleton-list { display: grid; gap: 10px; }
.detail-nav { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.chat-entry { min-height: 36px; padding: 5px 12px; color: var(--c-violet-strong); border-color: var(--c-violet-line); background: var(--c-violet-soft); font-weight: 600; }
.chat-entry:hover { border-color: var(--c-violet); }
.preference-options { display: grid; gap: 8px; }
.preference-option {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  font-size: 14px;
  font-weight: 500;
  background: var(--c-surface-2);
  border: 1px solid var(--c-border);
  border-radius: var(--radius-sm);
}
.preference-option input { width: auto; min-height: auto; }

/* 纵向履约时间轴 */
.v-timeline {
  list-style: none;
  margin: 0;
  padding: 4px 0 0 6px;
  display: grid;
  gap: 0;
}
.v-node {
  position: relative;
  padding: 0 0 18px 26px;
}
.v-node::before {
  content: '';
  position: absolute;
  left: 6px;
  top: 12px;
  bottom: 0;
  width: 2px;
  background: #cbd5e1;
}
.v-node:last-child { padding-bottom: 4px; }
.v-node:last-child::before { display: none; }
.v-node.done::before { background: var(--c-brand); }
.v-dot {
  position: absolute;
  left: 0;
  top: 4px;
  width: 14px;
  height: 14px;
  border-radius: 50%;
  background: var(--c-brand);
  border: 2px solid #fff;
  box-shadow: 0 0 0 2px var(--c-hair);
}
.v-node.latest .v-dot {
  width: 16px;
  height: 16px;
  left: -1px;
  top: 3px;
  background: var(--c-blue);
  box-shadow: 0 0 0 4px var(--c-blue-soft);
}
.v-node.latest.toneGreen .v-dot { background: var(--c-green); box-shadow: 0 0 0 4px var(--c-green-soft); }
.v-node.latest.toneOrange .v-dot { background: var(--c-orange); box-shadow: 0 0 0 4px var(--c-orange-soft); }
.v-node.latest.toneRed .v-dot { background: var(--c-red); box-shadow: 0 0 0 4px var(--c-red-soft); }
.v-content { display: grid; gap: 3px; }
.v-head { display: flex; align-items: center; gap: 8px; }
.v-node.latest strong { font-size: 15px; color: var(--c-text); }
.v-node.done strong { font-size: 14px; color: #334155; }
.v-content time { font-size: 12px; color: var(--c-muted); font-family: var(--font-mono); }
.tz-note { font-size: 12px; color: var(--c-muted); text-align: center; }
</style>
