<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { ApiError, postJson, requestJson } from './api'
import { failureReasons } from './courierDeliveryApi'

/**
 * 问题件两岗处理（任务书 18B/2.3）：调度员与操作员共用同一列表与处理入口，
 * 复用 GET /staff/delivery-problems 与 POST /staff/delivery-problems/{id}/resolve。
 * 改派仍走调度改派入口；核实退回/破损/驿站沿用既有流程，本面板只记录真实处理结果。
 */
type ProblemItem = {
  exceptionId: string
  waybillNo: string
  status: string
  discoveredPhase: string
  discoveredAt: string
  assignedWorkerId: string | null
  workerName: string | null
  lastReason: string | null
}
type ResolveResult = {
  exceptionId: string
  parcelId: string
  waybillNo: string
  status: string
  resolvedBy: string
  resolvedAt: string
  eventId: string
}

const emit = defineEmits<{ sessionExpired: []; resolved: [waybillNo: string] }>()
const items = ref<ProblemItem[]>([])
const loading = ref(false)
const error = ref('')
const keyword = ref('')
const notes = ref<Record<string, string>>({})
const busyId = ref('')
const feedback = ref('')
const pending = ref<{ exceptionId: string; key: string; note: string } | null>(null)
let disposed = false
let listController: AbortController | undefined
let resolveController: AbortController | undefined

const reasonLabels = new Map<string, string>(failureReasons.map(reason => [reason.code, reason.label]))
const phaseLabels: Record<string, string> = {
  OUT_FOR_DELIVERY: '派送受阻',
  IN_STATION: '问题回库',
  PENDING_STATION_RETURN: '历史待返站',
}

function reasonLabel(code: string | null) {
  return code ? reasonLabels.get(code) ?? code : '原因待补充'
}
function phaseLabel(phase: string) {
  return phaseLabels[phase] ?? phase
}
function formatTime(value: string) {
  const at = new Date(value)
  return Number.isNaN(at.getTime()) ? value : at.toLocaleString('zh-CN', { hour12: false, timeZone: 'Asia/Shanghai' })
}

const visibleItems = computed(() => {
  const text = keyword.value.trim().toLowerCase()
  if (!text) return items.value
  return items.value.filter(item =>
    item.waybillNo.toLowerCase().includes(text)
    || reasonLabel(item.lastReason).toLowerCase().includes(text)
    || (item.workerName ?? '').toLowerCase().includes(text))
})

function emitToast(message: string, kind: 'success' | 'error' | 'warning' = 'success') {
  globalThis.window?.dispatchEvent?.(new CustomEvent('app-toast', { detail: { message, kind } }))
}

async function load() {
  listController?.abort()
  const controller = listController = new AbortController()
  loading.value = true
  error.value = ''
  try {
    const result = await requestJson<ProblemItem[]>('/staff/delivery-problems', { signal: controller.signal })
    if (disposed || controller.signal.aborted) return
    items.value = result
  } catch (reason) {
    if (disposed || controller.signal.aborted) return
    if (reason instanceof ApiError && reason.status === 401) {
      emit('sessionExpired')
      return
    }
    error.value = reason instanceof ApiError ? reason.message : '问题件列表加载失败，请重试。'
  } finally {
    if (!disposed && !controller.signal.aborted) loading.value = false
  }
}

async function resolve(item: ProblemItem) {
  if (busyId.value) return
  const note = (pending.value?.exceptionId === item.exceptionId ? pending.value.note : notes.value[item.exceptionId] ?? '').trim()
  if (!note) {
    feedback.value = '请填写真实处理结果后再提交。'
    emitToast(feedback.value, 'warning')
    return
  }
  const attempt = pending.value?.exceptionId === item.exceptionId
    ? pending.value
    : { exceptionId: item.exceptionId, key: crypto.randomUUID(), note }
  busyId.value = item.exceptionId
  feedback.value = ''
  resolveController?.abort()
  const controller = resolveController = new AbortController()
  try {
    const result = await postJson<ResolveResult>(
      `/staff/delivery-problems/${item.exceptionId}/resolve`,
      { resultNote: attempt.note },
      { operationKey: attempt.key, signal: controller.signal },
    )
    if (disposed || controller.signal.aborted) return
    pending.value = null
    notes.value[item.exceptionId] = ''
    feedback.value = `${result.waybillNo} 处理结果已记录。`
    emitToast(feedback.value, 'success')
    emit('resolved', result.waybillNo)
    await load()
  } catch (reason) {
    if (disposed || controller.signal.aborted) return
    if (reason instanceof ApiError && reason.status === 401) {
      emit('sessionExpired')
      return
    }
    if (reason instanceof ApiError && reason.code === 'EXCEPTION_ALREADY_RESOLVED') {
      pending.value = null
      feedback.value = '该问题已被处理，列表已刷新。'
      emitToast(feedback.value, 'warning')
      await load()
      return
    }
    const retry = !(reason instanceof ApiError) || reason.status >= 500 || reason.code === 'CSRF_INVALID'
    pending.value = retry ? attempt : null
    if (retry) notes.value[item.exceptionId] = attempt.note
    feedback.value = retry ? '结果待确认，请重试本次处理（沿用原操作标识）。'
      : reason instanceof ApiError ? reason.message : '处理失败，请重试。'
    emitToast(feedback.value, retry ? 'warning' : 'error')
  } finally {
    if (!disposed && !controller.signal.aborted) busyId.value = ''
  }
}

onMounted(() => { void load() })
onUnmounted(() => {
  disposed = true
  listController?.abort()
  resolveController?.abort()
})
</script>

<template>
  <section class="panel problems-panel" aria-labelledby="delivery-problems-heading">
    <header class="problems-head">
      <h2 id="delivery-problems-heading">问题件处理</h2>
      <button type="button" class="ghost" :disabled="loading" @click="load">刷新</button>
    </header>
    <p class="muted">调度员与操作员均可记录真实处理结果；改派请走调度改派入口，核实退回、破损与驿站沿用既有流程。</p>
    <label class="problems-filter">
      <span>按运单号 / 原因 / 负责人筛选</span>
      <input v-model="keyword" type="search" placeholder="输入运单号、原因或负责人…" aria-label="筛选问题件" />
    </label>
    <p v-if="error" class="problems-error" role="alert">{{ error }}</p>
    <p v-if="feedback" class="problems-feedback" role="status">{{ feedback }}</p>
    <p v-if="loading && !items.length" class="empty-note">加载中…</p>
    <p v-else-if="!visibleItems.length" class="empty-note" data-testid="problems-empty">
      {{ keyword.trim() ? '筛选范围内暂无问题件。' : '当前暂无待处理问题件。' }}
    </p>
    <ul v-else class="problems-list">
      <li v-for="item in visibleItems" :key="item.exceptionId" class="problem-item" data-testid="problem-item">
        <div class="problem-meta">
          <strong class="problem-waybill">{{ item.waybillNo }}</strong>
          <span class="badge badge--orange">{{ reasonLabel(item.lastReason) }}</span>
          <span class="muted">{{ phaseLabel(item.discoveredPhase) }} · {{ formatTime(item.discoveredAt) }}</span>
          <span class="muted">负责人：{{ item.workerName ?? '待分配' }}</span>
        </div>
        <form class="problem-resolve" @submit.prevent="resolve(item)">
          <input
            v-model="notes[item.exceptionId]"
            type="text"
            maxlength="500"
            :aria-label="`处理结果 ${item.waybillNo}`"
            placeholder="填写真实处理结果，如：已联系收件人，约定今日再次派送…"
            :disabled="busyId === item.exceptionId"
            :readonly="pending?.exceptionId === item.exceptionId"
            required
          />
          <button type="submit" :disabled="busyId === item.exceptionId || (!(notes[item.exceptionId] ?? '').trim() && pending?.exceptionId !== item.exceptionId)">
            {{ pending?.exceptionId === item.exceptionId ? '重试本次处理' : '记录处理结果' }}
          </button>
        </form>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.problems-panel { display: grid; gap: 12px; }
.problems-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.problems-filter { display: grid; gap: 4px; font-size: 14px; }
.problems-filter input { min-height: 44px; }
.problems-error { color: var(--c-red-strong, #b3261e); font-size: 14px; }
.problems-feedback { color: var(--c-green-strong); font-size: 14px; font-weight: 500; }
.problems-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 12px; }
.problem-item { display: grid; gap: 8px; padding: 12px; border: 1px solid var(--c-border, #d8dee6); border-radius: 10px; }
.problem-meta { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.problem-waybill { font-family: var(--font-mono); letter-spacing: .04em; }
.problem-resolve { display: flex; flex-wrap: wrap; gap: 8px; }
.problem-resolve input { flex: 1 1 220px; min-height: 44px; }
.problem-resolve button { min-height: 44px; }
</style>