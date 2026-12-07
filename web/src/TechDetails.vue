<script setup lang="ts">
/** 技术详情折叠件：原始 ID / TraceID 等调试信息默认收起，业务面只留人话。 */
withDefaults(defineProps<{ label?: string }>(), { label: '技术详情（调试）' })
</script>

<template>
  <details class="tech-details">
    <summary>{{ label }}</summary>
    <div class="tech-details-body">
      <slot />
    </div>
  </details>
</template>