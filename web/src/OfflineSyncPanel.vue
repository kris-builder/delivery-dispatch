<script setup lang="ts">
import { computed, ref } from 'vue'

/**
 * 离线扫码队列「演示骨架」。
 * 真实离线作业需要：本地持久化队列 + 断点续传 + 网络恢复自动按序回传 + 冲突合并（后端幂等键）。
 * 当前仅用 localStorage 演示「弱网入队 / 恢复同步」的交互形态，不触碰真实扫码链路。
 */
interface QueueItem { id: number; waybillNo: string; action: string; at: string; status: '待同步' | '已同步' }
const KEY = 'demo-offline-queue'
const online = ref(true)
const waybill = ref('')
const action = ref('领件')
const queue = ref<QueueItem[]>(load())
let seq = Date.now()

function load(): QueueItem[] {
  try { return JSON.parse(localStorage.getItem(KEY) ?? '[]') as QueueItem[] } catch { return [] }
}
function persist() {
  try { localStorage.setItem(KEY, JSON.stringify(queue.value)) } catch { /* ignore */ }
}
const pending = computed(() => queue.value.filter(item => item.status === '待同步').length)

function enqueue() {
  const no = waybill.value.trim()
  if (!no) return
  queue.value.unshift({ id: ++seq, waybillNo: no, action: action.value, at: new Date().toLocaleTimeString('zh-CN', { hour12: false }), status: '待同步' })
  waybill.value = ''
  persist()
}
function sync() {
  if (!online.value || !pending.value) return
  for (const item of queue.value) if (item.status === '待同步') item.status = '已同步'
  persist()
}
function clearDone() {
  queue.value = queue.value.filter(item => item.status === '待同步')
  persist()
}
</script>

<template>
  <section class="panel offline" aria-label="离线扫码队列（演示）">
    <div class="off-head">
      <strong>离线扫码队列</strong>
      <span class="badge badge--violet">演示 · 待后端断点续传接口</span>
    </div>
    <div class="off-net">
      <span class="net-dot" :class="online ? 'on' : 'off'" aria-hidden="true" />
      <span>{{ online ? '网络正常' : '弱网 / 离线（演示）' }}</span>
      <button type="button" class="net-toggle" @click="online = !online">{{ online ? '模拟断网' : '恢复网络' }}</button>
      <span v-if="pending" class="badge badge--orange">待同步 {{ pending }} 件</span>
    </div>
    <form class="off-form" @submit.prevent="enqueue">
      <input v-model="waybill" maxlength="32" placeholder="扫入 / 输入运单号" aria-label="离线队列运单号">
      <select v-model="action" aria-label="离线作业类型">
        <option>领件</option><option>签收</option><option>问题件</option>
      </select>
      <button type="submit" class="primary">入队</button>
    </form>
    <p class="off-note">{{ online ? '在线时入队即演示自动回传；' : '离线时扫描先存本机，' }}恢复网络后按入队顺序回传，后端以幂等键去重。</p>
    <ul v-if="queue.length" class="off-list">
      <li v-for="item in queue.slice(0, 6)" :key="item.id">
        <code>{{ item.waybillNo }}</code>
        <span>{{ item.action }} · {{ item.at }}</span>
        <span class="badge" :class="item.status === '待同步' ? 'badge--orange' : 'badge--green'">{{ item.status }}</span>
      </li>
    </ul>
    <p v-else class="off-empty">暂无队列记录。断网后入队几条，再点「恢复网络」看同步。</p>
    <div class="off-actions">
      <button type="button" class="primary" :disabled="!online || !pending" @click="sync">恢复网络并同步</button>
      <button type="button" :disabled="!queue.length" @click="clearDone">清除已同步</button>
    </div>
  </section>
</template>

<style scoped>
.offline { display: grid; gap: 10px; border-top: 3px solid var(--c-orange); }
.off-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.off-net { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 13px; }
.net-dot { width: 9px; height: 9px; border-radius: 50%; }
.net-dot.on { background: var(--c-green-strong); }
.net-dot.off { background: var(--c-red-strong); }
.net-toggle { min-height: 32px; padding: 3px 10px; font-size: 12px; }
.off-form { display: flex; gap: 6px; flex-wrap: wrap; }
.off-form input { flex: 1 1 140px; min-height: 40px; font-family: var(--font-mono); }
.off-form select { flex: 0 1 auto; min-height: 40px; }
.off-form .primary { flex: 0 0 auto; }
.off-note { margin: 0; font-size: 12px; color: var(--c-muted); line-height: 1.5; }
.off-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.off-list li { display: flex; align-items: center; gap: 8px; padding: 6px 10px; border: 1px solid var(--c-border); border-radius: var(--radius-sm); background: var(--c-surface-2); font-size: 12px; }
.off-list code { font-weight: 600; }
.off-list span:nth-child(2) { flex: 1; color: var(--c-muted); }
.off-empty { margin: 0; font-size: 12px; color: var(--c-muted); }
.off-actions { display: flex; gap: 8px; flex-wrap: wrap; }
</style>