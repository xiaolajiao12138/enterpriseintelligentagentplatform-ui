<script setup lang="ts">
// 统一显示服务端资源与运行状态。
import { statusLabel } from '../lib/types'
defineProps<{ status?: string }>()
</script>
<template><span class="badge" :class="`status-${(status || '').toLowerCase()}`"><span class="status-dot"></span>{{ statusLabel(status) }}</span></template>
