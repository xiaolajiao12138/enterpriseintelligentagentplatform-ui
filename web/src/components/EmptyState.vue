<script setup lang="ts">
// 统一空态说明与操作插槽。
import Icon from './Icon.vue'
withDefaults(defineProps<{ title?: string; description?: string; icon?: string }>(), { title: '暂无内容', description: '创建第一条记录，开始使用平台能力。', icon: 'Inbox' })
</script>
<template><div class="empty-state"><div class="empty-symbol"><Icon :name="icon" :size="30" /></div><h3>{{ title }}</h3><p>{{ description }}</p><slot /></div></template>
