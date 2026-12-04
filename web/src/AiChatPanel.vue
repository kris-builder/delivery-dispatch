<script setup lang="ts">
import { nextTick, onBeforeUnmount, reactive, ref } from 'vue'

/**
 * 收件人端「智能客服」演示会话。
 * 真实对话接口（SSE 流式）与转人工工单系统待后端 Stage 8 接入；
 * 当前用本地预设话术 + 逐字流式动画演示交互形态，不代表真实客服应答。
 * 话术依据国内快递真实规则：在途拦截须发件人发起、收件人可拒收；改址跨片区需重新分拣。
 */
const props = defineProps<{ waybillNo?: string }>()
const emit = defineEmits<{ close: [] }>()

interface ChatMessage { id: number; role: 'user' | 'assistant' | 'ticket'; text: string; streaming?: boolean; ticket?: { no: string; type: string; priority: string; sla: string } }
const messages = ref<ChatMessage[]>([])
const input = ref('')
const listRef = ref<HTMLElement | null>(null)
let seq = 0
let timer: ReturnType<typeof setInterval> | null = null

const intents = [
  { key: 'urge', label: '催件' },
  { key: 'address', label: '修改地址' },
  { key: 'intercept', label: '拦截包裹' },
  { key: 'complaint', label: '投诉建议' },
]

function waybillText() {
  return props.waybillNo ? `【${props.waybillNo}】` : '您的包裹'
}

function replyFor(key: string): string {
  switch (key) {
    case 'urge':
      return `已为您登记催件。${waybillText()}当前由网点安排派送，预计今日 18:00 前送达；若超时仍未收到，可再次催件或转人工跟进，我们会督促配送员优先派送。（演示回复）`
    case 'address':
      return `派送中可尝试联系配送员协商改址；若新地址跨片区，包裹需退回网点重新分拣，时效会顺延。已为您生成改址申请，待配送员确认后生效。（演示回复）`
    case 'intercept':
      return `按行业规则，在途拦截须由【发件人】向发件网点发起并核验身份，收件人无法直接拦截。您可在包裹送达时当面拒收，由网点安排退回发件人。已为您生成「联系发件人发起拦截」指引，建议先与商家沟通。（演示回复）`
    default:
      return `已收到您的反馈。${waybillText()}的履约进度可在「运单详情」查看；如需人工介入，点右上角「转人工」生成工单，客服将在 30 分钟内响应。（演示回复）`
  }
}

function stopStream() {
  if (timer) { clearInterval(timer); timer = null }
}

async function scrollBottom() {
  await nextTick()
  if (listRef.value) listRef.value.scrollTop = listRef.value.scrollHeight
}

function streamReply(full: string) {
  stopStream()
  const msg = reactive<ChatMessage>({ id: ++seq, role: 'assistant', text: '', streaming: true })
  messages.value.push(msg)
  let i = 0
  timer = setInterval(() => {
    i += 2
    msg.text = full.slice(0, i)
    if (i >= full.length) { msg.streaming = false; stopStream() }
    void scrollBottom()
  }, 24)
  void scrollBottom()
}

function pushUser(text: string) {
  messages.value.push({ id: ++seq, role: 'user', text })
}

function sendIntent(key: string, label: string) {
  pushUser(label)
  if (key === 'complaint') { createTicket('投诉建议'); return }
  streamReply(replyFor(key))
}

function sendFree() {
  const text = input.value.trim()
  if (!text) return
  input.value = ''
  pushUser(text)
  if (/拦截|退回|拒收/.test(text)) streamReply(replyFor('intercept'))
  else if (/地址|改址|改送/.test(text)) streamReply(replyFor('address'))
  else if (/催|快点|多久|什么时候/.test(text)) streamReply(replyFor('urge'))
  else if (/投诉|态度|破损|丢/.test(text)) createTicket('投诉建议')
  else streamReply(replyFor('default'))
}

function createTicket(type: string) {
  stopStream()
  const no = `CS-DEMO-${String(Math.floor(1000 + Math.random() * 9000))}`
  messages.value.push({
    id: ++seq, role: 'ticket', text: '',
    ticket: { no, type, priority: type === '投诉建议' ? '高' : '普通', sla: '30 分钟内响应' },
  })
  void scrollBottom()
}

onBeforeUnmount(stopStream)
</script>

<template>
  <section class="panel ai-chat" aria-label="智能客服（演示）">
    <div class="ai-head">
      <div class="ai-title">
        <strong>智能客服</strong>
        <span class="badge badge--violet">演示 · 待后端 SSE 接入</span>
      </div>
      <div class="ai-head-actions">
        <button type="button" class="human-btn" @click="createTicket('人工跟进')">转人工</button>
        <button type="button" class="close-btn" aria-label="关闭客服" @click="emit('close')">✕</button>
      </div>
    </div>

    <div ref="listRef" class="ai-list" aria-live="polite">
      <div class="ai-msg assistant">
        <p>您好，我是末端配送智能助手（演示）。可帮您催件、改址、了解拦截规则或登记投诉，复杂问题随时「转人工」。</p>
      </div>
      <template v-for="msg in messages" :key="msg.id">
        <div v-if="msg.role === 'user'" class="ai-msg user"><p>{{ msg.text }}</p></div>
        <div v-else-if="msg.role === 'assistant'" class="ai-msg assistant">
          <p>{{ msg.text }}<span v-if="msg.streaming" class="cursor">▌</span></p>
        </div>
        <div v-else class="ai-ticket">
          <div class="ticket-head">
            <strong>人工工单已生成</strong>
            <span class="badge badge--blue">演示工单</span>
          </div>
          <dl>
            <div><dt>工单号</dt><dd class="mono">{{ msg.ticket?.no }}</dd></div>
            <div><dt>类型</dt><dd>{{ msg.ticket?.type }}</dd></div>
            <div><dt>优先级</dt><dd>{{ msg.ticket?.priority }}</dd></div>
            <div><dt>预计响应</dt><dd>{{ msg.ticket?.sla }}</dd></div>
          </dl>
          <p class="ticket-note">后端工单系统接入后将真实流转并回访，当前为演示态。</p>
        </div>
      </template>
    </div>

    <div class="ai-intents">
      <button v-for="intent in intents" :key="intent.key" type="button" class="intent-chip" @click="sendIntent(intent.key, intent.label)">
        {{ intent.label }}
      </button>
    </div>
    <form class="ai-input" @submit.prevent="sendFree">
      <input v-model="input" maxlength="200" placeholder="输入您的问题…" aria-label="客服输入框">
      <button type="submit" class="primary">发送</button>
    </form>
  </section>
</template>

<style scoped>
.ai-chat { display: grid; gap: 10px; border-top: 3px solid var(--c-violet); }
.ai-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.ai-title { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.ai-head-actions { display: flex; gap: 6px; }
.human-btn { min-height: 34px; padding: 4px 12px; color: var(--c-violet-strong); border-color: var(--c-violet-line); background: var(--c-violet-soft); font-weight: 600; }
.close-btn { min-height: 34px; width: 34px; padding: 0; }
.ai-list { display: grid; gap: 8px; max-height: 320px; overflow-y: auto; padding: 4px; scrollbar-width: thin; }
.ai-msg { max-width: 88%; padding: 8px 12px; border-radius: 10px; font-size: 13px; line-height: 1.6; }
.ai-msg p { margin: 0; }
.ai-msg.assistant { justify-self: start; background: var(--c-surface-2); border: 1px solid var(--c-border); border-bottom-left-radius: 2px; }
.ai-msg.user { justify-self: end; background: var(--c-brand-soft); border: 1px solid var(--c-blue-line); color: var(--c-brand-strong); border-bottom-right-radius: 2px; }
.cursor { animation: blink 1s steps(2) infinite; color: var(--c-violet); }
@keyframes blink { 50% { opacity: 0; } }
.ai-ticket { justify-self: stretch; display: grid; gap: 8px; padding: 12px; border: 1px solid var(--c-blue-line); border-left: 3px solid var(--c-brand); border-radius: var(--radius-sm); background: var(--c-brand-soft); }
.ticket-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.ai-ticket dl { display: grid; gap: 4px; margin: 0; }
.ai-ticket dl div { display: flex; justify-content: space-between; gap: 12px; font-size: 13px; }
.ai-ticket dt { color: var(--c-muted); }
.ai-ticket dd { margin: 0; font-weight: 600; }
.mono { font-family: var(--font-mono); }
.ticket-note { margin: 0; font-size: 12px; color: var(--c-muted); }
.ai-intents { display: flex; gap: 6px; flex-wrap: wrap; }
.intent-chip { min-height: 34px; padding: 4px 12px; border-radius: 999px; font-size: 13px; color: var(--c-violet-strong); border-color: var(--c-violet-line); background: var(--c-violet-soft); }
.intent-chip:hover { border-color: var(--c-violet); }
.ai-input { display: flex; gap: 8px; }
.ai-input input { flex: 1; min-height: 42px; }
.ai-input .primary { min-height: 42px; }
</style>