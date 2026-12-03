<script setup lang="ts">
import TransferHandoverPanel from './TransferHandoverPanel.vue'
defineEmits<{ 'session-expired': [] }>()
</script>

<template>
  <TransferHandoverPanel role="driver" @session-expired="$emit('session-expired')" />
</template>
