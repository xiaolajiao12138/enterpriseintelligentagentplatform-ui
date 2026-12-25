<script setup lang="ts">
// 区分加载、错误与真实数据，错误提供显式重试。
import Icon from './Icon.vue'

defineProps<{ loading?: boolean; error?: string }>()
defineEmits<{ retry: [] }>()
</script>
<template>
  <div v-if="loading" class="loading-state">
    <Icon class="spin" name="LoaderCircle"/>
    正在加载…
  </div>
  <div v-else-if="error" class="error-state">
    <Icon name="CircleAlert"/>
    <span>{{ error }}</span>
    <button class="button small" type="button" @click="$emit('retry')">重试</button>
  </div>
  <slot v-else/>
</template>
