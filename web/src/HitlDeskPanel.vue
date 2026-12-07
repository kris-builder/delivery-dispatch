<script setup lang="ts">
import { computed, ref } from 'vue'

/** 演示态：HITL 人工客服坐席台（对标网易智企工单协同 / GB/T 47746—2026 人机协同）。
 *  三栏：左排队会话（高危标红置顶）｜中对话流｜右运单摘要 + AI 建议 + 一键工单。真实 SSE/工单接口待接入。 */
interface Session {
  id: string
  user: string
  tag: string
  level: 'danger' | 'warn' | 'normal'
  wait: string
  way: string
  state: string
  preference: string
  msgs: { from: 'user' | 'ai' | 'agent'; text: string }[]
  advice: string
}

const sessions: Session[] = [
  {
    id: 'CS-2026-1188', user: '李女士', tag: '二次投诉 · 虚假签收', level: 'danger', wait: '12m',
    way: '000726080003', state: '签收(争议) → 申诉受理', preference: '必须送货上门',
    msgs: [
      { from: 'user', text: '我人不在家，谁签的字？门口也没有照片！' },
      { from: 'ai', text: '已为您核对：该票签收留痕缺失，符合虚假签收申诉受理条件，已升级人工坐席。' },
      { from: 'user', text: '我要赔偿，还要保证下次送上门。' },
    ],
    advice: '建议：受理虚假签收申诉 → 一键建理赔工单；同步下发「必须上门」偏好至分拣端。',
  },
  {
    id: 'CS-2026-1191', user: '张先生', tag: '在途改址', level: 'warn', wait: '3m',
    way: '000726080001', state: '派送中 → 改址资格校验', preference: '必须送货上门',
    msgs: [
      { from: 'user', text: '我今天在公司，能改送到汉口写字楼吗？' },
      { from: 'ai', text: '该票仍在派送途中，具备在途改址资格；改址将触发分拣端拦截提醒，需人工确认运费差。' },
    ],
    advice: '建议：同意在途改址 → 一键建拦截工单通知分拣端红屏拦下，改址后重新分区。',
  },
  {
    id: 'CS-2026-1192', user: '王先生', tag: '取件码故障', level: 'normal', wait: '1m',
    way: '000726080005', state: '驿站自取 → 取件码补发', preference: '驿站自取',
    msgs: [
      { from: 'user', text: '驿站说我的取件码刷不出来。' },
      { from: 'ai', text: '已检测到取件码下发故障，可凭手机号后四位 + 人工核验兜底取件，参考菜鸟取件码故障兜底口径。' },
    ],
    advice: '建议：补发取件码并通知驿站人工核验兜底，无需建理赔工单。',
  },
]

const activeId = ref(sessions[0].id)
const active = computed(() => sessions.find(s => s.id === activeId.value) ?? sessions[0])
const takenOver = ref(false)
const tickets = ref<string[]>([])
const draft = ref('')

function pick(s: Session) {
  activeId.value = s.id
  takenOver.value = false
}
function createTicket(kind: string) {
  const no = `${kind === '拦截' ? 'IL' : 'CL'}-DEMO-${String(1000 + tickets.value.length + 1)}`
  tickets.value = [`${no} · ${active.value.way} · ${kind}工单已创建（演示）`, ...tickets.value].slice(0, 3)
}
function send() {
  if (!draft.value.trim()) return
  active.value.msgs.push({ from: 'agent', text: draft.value.trim() })
  draft.value = ''
}
</script>

<template>
  <section class="panel hitl" aria-label="人机协同人工坐席台">
    <div class="hitl-head">
      <h2>人工客服坐席台（HITL）</h2>
      <span class="badge badge--orange">演示数据 · SSE/工单接口待接入</span>
    </div>
    <div class="hitl-grid">
      <aside class="hitl-queue" aria-label="排队会话">
        <strong class="hitl-col-title">排队会话（{{ sessions.length }}）</strong>
        <button v-for="s in sessions" :key="s.id" type="button" class="queue-item" :class="[s.level, { active: s.id === activeId }]" @click="pick(s)">
          <span class="queue-top"><span class="mono">{{ s.id }}</span><span class="queue-wait mono">{{ s.wait }}</span></span>
          <span class="queue-user">{{ s.user }} · {{ s.tag }}</span>
        </button>
      </aside>
      <div class="hitl-talk" aria-label="对话流">
        <strong class="hitl-col-title">{{ active.user }} · {{ active.tag }}</strong>
        <div class="talk-flow">
          <p v-for="(m, i) in active.msgs" :key="i" class="msg" :class="m.from">
            <span class="msg-from">{{ m.from === 'user' ? '收件人' : m.from === 'ai' ? 'AI' : '坐席' }}</span>{{ m.text }}
          </p>
        </div>
        <p v-if="takenOver" class="taken" role="status">人工已接管：AI 停止自动回复，仅保留建议卡片。</p>
        <form class="talk-input" @submit.prevent="send">
          <input v-model="draft" placeholder="坐席回复（演示本地追加）…" aria-label="坐席回复">
          <button type="button" @click="takenOver = true">转人工接管</button>
          <button type="submit">发送</button>
        </form>
      </div>
      <aside class="hitl-side" aria-label="运单摘要与AI建议">
        <strong class="hitl-col-title">运单摘要</strong>
        <dl class="side-summary">
          <div><dt>运单号</dt><dd class="mono">{{ active.way }}</dd></div>
          <div><dt>状态机</dt><dd>{{ active.state }}</dd></div>
          <div><dt>收货偏好</dt><dd>{{ active.preference }}</dd></div>
          <div><dt>拍照留痕</dt><dd class="muted">待上传接口接入</dd></div>
        </dl>
        <div class="ai-card">
          <strong>AI 建议处理</strong>
          <p>{{ active.advice }}</p>
        </div>
        <div class="side-actions">
          <button type="button" @click="createTicket('拦截')">一键建拦截工单</button>
          <button type="button" @click="createTicket('理赔')">一键建理赔工单</button>
        </div>
        <p v-for="t in tickets" :key="t" class="muted ticket-log" role="status">{{ t }}</p>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.hitl { display: grid; gap: 10px; }
.hitl-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.hitl-head h2 { margin: 0; font-size: 16px; }
.hitl-grid { display: grid; grid-template-columns: 220px minmax(0, 1fr) 280px; gap: 12px; height: 440px; }
.hitl-queue, .hitl-talk, .hitl-side { display: grid; gap: 8px; align-content: start; min-width: 0; padding: 10px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); overflow-y: auto; }
.hitl-col-title { font-size: 13px; color: var(--c-muted); }
.queue-item { display: grid; gap: 4px; padding: 8px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface); text-align: left; cursor: pointer; font-size: 12px; }
.queue-item.danger { border-left: 3px solid var(--c-red); }
.queue-item.warn { border-left: 3px solid var(--c-orange); }
.queue-item.active { border-color: var(--c-brand); background: var(--c-brand-soft); }
.queue-top { display: flex; justify-content: space-between; gap: 6px; }
.queue-wait { color: var(--c-muted); }
.queue-user { color: var(--c-text); }
.mono { font-family: var(--font-mono); }
.hitl-talk { grid-template-rows: auto minmax(0, 1fr) auto auto; }
.talk-flow { display: grid; gap: 8px; align-content: start; overflow-y: auto; }
.msg { margin: 0; padding: 8px 10px; border-radius: var(--radius-sm); font-size: 13px; background: var(--c-surface); border: 1px solid var(--c-hair); }
.msg.user { border-left: 3px solid var(--c-muted); }
.msg.ai { border-left: 3px solid var(--c-violet); background: var(--c-violet-soft, var(--c-surface)); }
.msg.agent { border-left: 3px solid var(--c-green); }
.msg-from { display: block; font-size: 11px; color: var(--c-muted); margin-bottom: 2px; }
.taken { margin: 0; font-size: 12px; color: var(--c-green); }
.talk-input { display: flex; gap: 6px; }
.talk-input input { flex: 1; min-width: 0; }
.side-summary { display: grid; gap: 6px; margin: 0; }
.side-summary div { display: grid; gap: 2px; }
.side-summary dt { font-size: 11px; color: var(--c-muted); }
.side-summary dd { margin: 0; font-size: 13px; }
.ai-card { padding: 8px 10px; border: 1px solid var(--c-violet); border-radius: var(--radius-sm); background: var(--c-surface); display: grid; gap: 4px; }
.ai-card strong { font-size: 12px; color: var(--c-violet); }
.ai-card p { margin: 0; font-size: 12px; }
.side-actions { display: grid; gap: 6px; }
.ticket-log { margin: 0; font-size: 12px; }
@media (max-width: 1100px) {
  .hitl-grid { grid-template-columns: 180px minmax(0, 1fr); height: auto; }
  .hitl-side { grid-column: 1 / -1; }
}
@media (max-width: 700px) {
  .hitl-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>