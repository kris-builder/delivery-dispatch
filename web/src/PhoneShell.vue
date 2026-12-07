<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'

defineProps<{ title: string; subtitle?: string }>()

const clock = new Intl.DateTimeFormat('zh-CN', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZone: 'Asia/Shanghai' })
const now = ref(clock.format(new Date()))
let timer: ReturnType<typeof setInterval> | undefined

onMounted(() => { timer = setInterval(() => { now.value = clock.format(new Date()) }, 15000) })
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <div class="phone-stage">
    <a class="skip-link" href="#phone-main">跳到主要内容</a>
    <div class="phone-shell">
      <div class="phone-statusbar" aria-hidden="true">
        <span>{{ now }}</span>
        <span>5G ▮▮▮ 86%</span>
      </div>
      <div class="phone-appbar">
        <div>
          <strong>{{ title }}</strong>
          <small v-if="subtitle">{{ subtitle }}</small>
        </div>
        <slot name="actions" />
      </div>
      <div id="phone-main" class="phone-body">
        <slot />
      </div>
      <div v-if="$slots.footer" class="phone-tabbar">
        <slot name="footer" />
      </div>
    </div>
  </div>
</template>
