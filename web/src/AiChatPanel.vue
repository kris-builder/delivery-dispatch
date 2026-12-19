<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ApiError } from './api'
import { askSupport, streamSupport, type ManualSupport, type SupportReply } from './recipientSupportApi'
import { fallbackReasonText, holderText } from './supportStream'
import { notify } from './toast'

const props = defineProps<{ parcelId: string; waybillNo?: string }>()
const emit = defineEmits<{ close: [] }>()

interface ChatMessage {
  id: number
  role: 'user' | 'assistant' | 'system'
  text: string
  streaming?: boolean
  cancelled?: boolean
  failed?: boolean
  reply?: SupportReply
  traceId?: string
}

const PRESETS = ['还要多久送到', '现在谁在保管', '为什么显示未妥投', '实际怎么交接的', '现在能去驿站取件吗']

const deliveryKinds: Record<string, string> = {
  DELIVERED_TO_RECIPIENT: '当面交接',
  LOCKER: '投柜',
  STATION_PICKED_UP: '驿站领取',
}

const messages = ref<ChatMessage[]>([])
const input = ref('')
const busy = ref(false)
const fatal = ref('')
const pinnedManual = ref<ManualSupport | null>(null)
const listRef = ref<HTMLElement | null>(null)
const rootRef = ref<HTMLElement | null>(null)
let seq = 0
let controller: AbortController | null = null

const timeFmt = new Intl.DateTimeFormat('zh-CN', {
  month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  timeZone: 'Asia/Shanghai', hourCycle: 'h23',
})

function fmt(iso: string | null | undefined) {
  if (!iso) return ''
  return `${timeFmt.format(new Date(iso))}（北京时间）`
}

async function scrollBottom() {
  await nextTick()
  if (listRef.value) listRef.value.scrollTop = listRef.value.scrollHeight
}

function lastManual(): ManualSupport | null {
  for (let i = messages.value.length - 1; i >= 0; i--) {
    const manual = messages.value[i].reply?.manualSupport
    if (manual) return manual
  }
  return null
}

async function copySummary(manual: ManualSupport) {
  const text = `${manual.verificationSummary}\n人工客服：${manual.contactName} ${manual.contactPhone}`
  if (!navigator.clipboard) {
    notify('当前环境不支持自动复制，请手动记录核实摘要', 'warning')
    return
  }
  try {
    await navigator.clipboard.writeText(text)
    notify('核实摘要已复制，可直接发给人工客服', 'success')
  } catch {
    notify('复制失败，请手动记录核实摘要', 'warning')
  }
}

function toHumanError(reason: unknown): string {
  if (reason instanceof ApiError && reason.status === 404) return '该包裹不在当前登录账号下，请返回包裹列表重新选择。'
  if (reason instanceof ApiError && reason.status === 401) return '登录已失效，请重新登录后再咨询。'
  if (reason instanceof ApiError && reason.status === 400) return reason.message
  return '客服服务暂不可用，请稍后重试或直接联系人工。'
}

async function send(question: string) {
  const text = question.trim()
  if (!text || busy.value || fatal.value) return
  input.value = ''
  messages.value.push({ id: ++seq, role: 'user', text })
  const msg: ChatMessage = { id: ++seq, role: 'assistant', text: '', streaming: true }
  messages.value.push(msg)
  busy.value = true
  controller = new AbortController()
  const signal = controller.signal
  void scrollBottom()
  try {
    let done = false
    await streamSupport(props.parcelId, text, {
      onMeta: meta => { msg.traceId = meta.traceId },
      onDelta: delta => { msg.text += delta; void scrollBottom() },
      onDone: reply => { msg.reply = reply; msg.text = reply.answer; done = true },
    }, signal)
    if (!done) throw new Error('STREAM_INCOMPLETE')
    msg.streaming = false
    if (msg.reply?.degraded) pinnedManual.value = msg.reply.manualSupport
  } catch (reason) {
    if (signal.aborted) {
      msg.streaming = false
      msg.cancelled = true
      msg.text = msg.text || '（已取消本次回答）'
    } else if (reason instanceof ApiError && (reason.status === 404 || reason.status === 401)) {
      messages.value.pop()
      fatal.value = toHumanError(reason)
    } else {
      // 流式失败回退非流式，保证有答可用
      try {
        const reply = await askSupport(props.parcelId, text, signal)
        msg.reply = reply
        msg.text = reply.answer
        msg.streaming = false
        if (reply.degraded) pinnedManual.value = reply.manualSupport
      } catch (fallbackReason) {
        if (signal.aborted) {
          msg.streaming = false
          msg.cancelled = true
        } else if (fallbackReason instanceof ApiError && (fallbackReason.status === 404 || fallbackReason.status === 401)) {
          messages.value.pop()
          fatal.value = toHumanError(fallbackReason)
        } else {
          msg.streaming = false
          msg.failed = true
          msg.text = toHumanError(fallbackReason)
        }
      }
    }
  } finally {
    busy.value = false
    controller = null
    void scrollBottom()
  }
}

function cancel() {
  controller?.abort()
}

function retry(msg: ChatMessage) {
  messages.value = messages.value.filter(item => item.id !== msg.id)
  const lastUser = [...messages.value].reverse().find(item => item.role === 'user')
  if (lastUser) void send(lastUser.text)
}

function toHuman() {
  const manual = lastManual()
  if (manual) {
    pinnedManual.value = manual
    notify('已展开人工核实信息', 'info')
    void scrollBottom()
  } else {
    notify('先提一个问题，AI 回复会附上人工核实联系方式', 'info')
  }
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') emit('close')
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown)
  rootRef.value?.focus()
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  controller?.abort()
})
</script>

<template>
  <section ref="rootRef" class="ai-chat drawer-panel" role="dialog" aria-modal="true" aria-label="AI 智能客服" tabindex="-1">
    <div class="ai-head">
      <div class="ai-title">
        <strong>AI 智能客服</strong>
        <code v-if="waybillNo" class="mono ai-waybill" translate="no">{{ waybillNo }}</code>
      </div>
      <div class="ai-head-actions">
        <button type="button" class="human-btn" @click="toHuman">联系人工客服</button>
        <button type="button" class="close-btn" aria-label="关闭客服" @click="emit('close')">✕</button>
      </div>
    </div>

    <div ref="listRef" class="ai-list" aria-live="polite">
      <div class="ai-msg assistant">
        <p>可查询本票履约记录。改址、拦截等办理事项请联系网点。</p>
      </div>

      <div v-if="pinnedManual" class="manual-card pinned">
        <strong>人工核实</strong>
        <p class="manual-line">{{ pinnedManual.contactName }} · <a :href="`tel:${pinnedManual.contactPhone}`">{{ pinnedManual.contactPhone }}</a></p>
        <p class="manual-summary">{{ pinnedManual.verificationSummary }}</p>
        <button type="button" class="copy-btn" @click="copySummary(pinnedManual)">复制核实摘要</button>
      </div>

      <template v-for="msg in messages" :key="msg.id">
        <div v-if="msg.role === 'user'" class="ai-msg user"><p>{{ msg.text }}</p></div>
        <div v-else-if="msg.role === 'system'" class="ai-msg system"><p>{{ msg.text }}</p></div>
        <div v-else class="ai-msg assistant" :class="{ failed: msg.failed }">
          <p v-if="msg.streaming">{{ msg.text || '正在核对履约记录…' }}</p>
          <p v-else>{{ msg.text }}</p>
          <p v-if="msg.cancelled" class="msg-note">已取消。</p>
          <button v-if="msg.failed" type="button" class="retry-btn" @click="retry(msg)">重试</button>

          <template v-if="msg.reply">
            <div v-if="msg.reply.degraded" class="degraded-banner" role="status">
              {{ fallbackReasonText(msg.reply.fallbackReason) }}
            </div>
            <div v-if="msg.reply.degraded && msg.reply.manualSupport" class="manual-card">
              <strong>人工核实</strong>
              <p class="manual-line">{{ msg.reply.manualSupport.contactName }} · <a :href="`tel:${msg.reply.manualSupport.contactPhone}`">{{ msg.reply.manualSupport.contactPhone }}</a></p>
              <p class="manual-summary">{{ msg.reply.manualSupport.verificationSummary }}</p>
              <button type="button" class="copy-btn" @click="copySummary(msg.reply.manualSupport)">复制核实摘要</button>
            </div>
            <details class="tech-details basis">
              <summary>回复依据 · 履约事实</summary>
              <div class="tech-details-body basis-body">
                <span>{{ msg.reply.facts.statusSummary }}</span>
                <span v-if="msg.reply.facts.holderKind">当前保管：{{ msg.reply.facts.holderKind === 'RECIPIENT' ? '收件人' : holderText(msg.reply.facts.holderKind) }}</span>
                <span v-if="msg.reply.facts.latestEvent">最新节点：{{ msg.reply.facts.latestEvent.label }} · {{ fmt(msg.reply.facts.latestEvent.occurredAt) }}</span>
                <span v-if="msg.reply.facts.eta">预计送达：{{ fmt(msg.reply.facts.eta.etaFrom) }} – {{ fmt(msg.reply.facts.eta.etaUntil) }}</span>
                <span v-if="msg.reply.facts.actualDelivery">实际交接：{{ deliveryKinds[msg.reply.facts.actualDelivery.kind] ?? '履约交接' }} · {{ fmt(msg.reply.facts.actualDelivery.deliveredAt) }}</span>
                <span v-if="msg.reply.facts.openExceptions.length">未结异常：{{ msg.reply.facts.openExceptions.length }} 项</span>
                <span v-if="msg.traceId" translate="no">TraceID：{{ msg.traceId }}</span>
              </div>
            </details>
          </template>
        </div>
      </template>

      <p v-if="fatal" class="ai-fatal" role="alert">{{ fatal }}</p>
    </div>

    <div class="ai-intents" aria-label="快捷问题">
      <button v-for="preset in PRESETS" :key="preset" type="button" class="intent-chip" :disabled="busy || !!fatal" @click="send(preset)">
        {{ preset }}
      </button>
    </div>
    <form class="ai-input" @submit.prevent="send(input)">
      <input v-model="input" maxlength="500" placeholder="输入您的问题…" aria-label="客服输入框" autocomplete="off" :disabled="!!fatal">
      <span class="char-count mono" aria-hidden="true">{{ input.length }}/500</span>
      <button v-if="busy" type="button" class="cancel-btn" @click="cancel">取消</button>
      <button v-else type="submit" class="primary" :disabled="!input.trim() || !!fatal">发送</button>
    </form>
  </section>
</template>

<style scoped>
.ai-chat { gap: 10px; padding: 14px 16px calc(14px + env(safe-area-inset-bottom, 0px)); border-top: 3px solid var(--c-violet); outline: none; }
.ai-chat:focus-visible { outline: 2px solid var(--c-violet); outline-offset: -2px; }
.ai-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.ai-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; min-width: 0; }
.ai-waybill { font-size: 12px; color: var(--c-muted); }
.ai-head-actions { display: flex; gap: 6px; }
.human-btn { min-height: 34px; padding: 4px 12px; color: var(--c-violet-strong); border-color: var(--c-violet-line); background: var(--c-violet-soft); font-weight: 600; }
.close-btn { min-height: 34px; width: 34px; padding: 0; }
.ai-list { flex: 1; min-height: 0; display: grid; gap: 8px; align-content: start; overflow-y: auto; overscroll-behavior: contain; padding: 4px; scrollbar-width: thin; }
.ai-msg { max-width: 92%; padding: 8px 12px; border-radius: 10px; font-size: 13px; line-height: 1.6; display: grid; gap: 6px; }
.ai-msg p { margin: 0; overflow-wrap: anywhere; }
.ai-msg.assistant { justify-self: start; background: var(--c-surface-2); border: 1px solid var(--c-border); border-bottom-left-radius: 2px; }
.ai-msg.assistant.failed { border-color: var(--c-red-line); background: var(--c-red-soft); }
.ai-msg.user { justify-self: end; background: var(--c-brand-soft); border: 1px solid var(--c-blue-line); color: var(--c-brand-strong); border-bottom-right-radius: 2px; }
.ai-msg.system { justify-self: stretch; background: var(--c-orange-soft); border: 1px solid var(--c-orange-line); color: var(--c-orange); }
.msg-note { font-size: 12px; color: var(--c-muted); }
.retry-btn { justify-self: start; min-height: 32px; padding: 2px 12px; font-size: 12px; }
.degraded-banner { padding: 6px 10px; border-radius: var(--radius-xs); background: var(--c-orange-soft); border: 1px solid var(--c-orange-line); color: var(--c-orange); font-size: 12px; font-weight: 600; }
.manual-card { display: grid; gap: 6px; padding: 10px 12px; border: 1px solid var(--c-blue-line); border-left: 3px solid var(--c-brand); border-radius: var(--radius-sm); background: var(--c-brand-soft); }
.manual-card.pinned { border-left-color: var(--c-violet); background: var(--c-violet-soft); border-color: var(--c-violet-line); }
.manual-card strong { font-size: 13px; }
.manual-line { margin: 0; font-size: 13px; font-weight: 600; }
.manual-summary { margin: 0; font-size: 12px; color: var(--c-muted); overflow-wrap: anywhere; }
.copy-btn { justify-self: start; min-height: 32px; padding: 2px 12px; font-size: 12px; color: var(--c-brand-strong); border-color: var(--c-blue-line); background: #fff; }
.basis { background: var(--c-surface); }
.basis-body { font-family: inherit; font-size: 12px; }
.ai-fatal { margin: 0; padding: 8px 10px; border-radius: var(--radius-sm); background: var(--c-red-soft); border: 1px solid var(--c-red-line); color: var(--c-red-strong); font-size: 13px; }
.ai-intents { display: flex; gap: 6px; flex-wrap: wrap; }
.intent-chip { min-height: 34px; padding: 4px 12px; border-radius: 999px; font-size: 13px; color: var(--c-violet-strong); border-color: var(--c-violet-line); background: var(--c-violet-soft); }
.intent-chip:hover:not(:disabled) { border-color: var(--c-violet); }
.ai-input { display: flex; gap: 8px; align-items: center; }
.ai-input input { flex: 1; min-height: 42px; min-width: 0; }
.char-count { font-size: 11px; color: var(--c-muted); }
.cancel-btn { min-height: 42px; }
.ai-input .primary { min-height: 42px; }
.mono { font-family: var(--font-mono); }
</style>
