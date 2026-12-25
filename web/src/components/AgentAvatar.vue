<script setup lang="ts">
// 仅使用服务端授权后的头像 URL；加载失败回退原图标，不从文件引用推导公开地址。
import { computed, ref, watch } from 'vue'
import Icon from './Icon.vue'
import type { Resource } from '../lib/types'
const props = withDefaults(defineProps<{ resource?: Resource; previewUrl?: string; size?: number }>(), { size: 24 })
const failed = ref(false)
const url = computed(() => props.previewUrl ?? props.resource?.avatarUrl ?? '')
watch(url, () => { failed.value = false })
</script>
<template><span class="agent-avatar"><img v-if="url && !failed" :src="url" :alt="`${resource?.name || '智能体'}头像`" @error="failed = true"><span v-else-if="resource?.emoji" role="img" :aria-label="`${resource.name}图标`">{{ resource.emoji }}</span><Icon v-else :name="resource?.type === 'WORKFLOW' ? 'Workflow' : 'Bot'" :size="size" /></span></template>
<style scoped>
.agent-avatar{display:inline-flex;align-items:center;justify-content:center;width:100%;height:100%;border-radius:inherit;overflow:hidden;vertical-align:middle;flex-shrink:0}.agent-avatar img{display:block;width:100%;height:100%;object-fit:cover}
</style>
