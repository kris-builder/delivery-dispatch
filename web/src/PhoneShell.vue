<script setup lang="ts">
defineProps<{ title: string; subtitle?: string }>()
</script>

<template>
  <div class="phone-stage">
    <a class="skip-link" href="#phone-main">跳到主要内容</a>
    <div class="phone-shell">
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
