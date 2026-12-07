<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { TOAST_EVENT, type ToastDetail } from './toast'

interface Toast extends ToastDetail { id: number }

const toasts = ref<Toast[]>([])
const icons = { success: '✓', error: '!', warning: '!', info: 'i' }
let nextId = 1

function onToast(event: Event) {
  const detail = (event as CustomEvent<ToastDetail>).detail
  if (!detail?.message) return
  const toast = { id: nextId++, message: detail.message, kind: detail.kind ?? 'success' }
  toasts.value = [...toasts.value, toast].slice(-4)
  setTimeout(() => dismiss(toast.id), toast.kind === 'error' ? 5200 : 3200)
}

function dismiss(id: number) {
  toasts.value = toasts.value.filter(toast => toast.id !== id)
}

onMounted(() => window.addEventListener(TOAST_EVENT, onToast))
onUnmounted(() => window.removeEventListener(TOAST_EVENT, onToast))
</script>

<template>
  <div class="toast-host" aria-live="polite">
    <TransitionGroup name="toast">
      <div v-for="toast in toasts" :key="toast.id" class="toast" :class="toast.kind">
        <span class="toast-icon" aria-hidden="true">{{ icons[toast.kind] }}</span>
        <span class="toast-msg">{{ toast.message }}</span>
        <button type="button" class="toast-close" aria-label="关闭提示" @click="dismiss(toast.id)">✕</button>
      </div>
    </TransitionGroup>
  </div>
</template>
