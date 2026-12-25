<script setup lang="ts">
// 单值资源字段只做 ID 适配，搜索、分页与可取消草稿统一由 ResourceBinding 负责。
import { computed } from 'vue'
import ResourceBinding from './ResourceBinding.vue'
import type { Resource } from '../lib/types'

const props = withDefaults(defineProps<{
  modelValue?: string; title: string; resourceType: string; resources?: Resource[]; actions?: string
  capability?: string; status?: string; excludeIds?: string[]; toolKind?: string; disabled?: boolean; readonly?: boolean
}>(), { resources: () => [], actions: 'USE', disabled: false, readonly: false })
const emit = defineEmits<{ 'update:modelValue': [id: string]; resolved: [items: Resource[]] }>()
const ids = computed(() => props.modelValue ? [props.modelValue] : [])
</script>

<template>
  <ResourceBinding :model-value="ids" :title="title" :resource-type="resourceType" :resources="resources"
    :actions="actions" :capability="capability" :status="status" :exclude-ids="excludeIds" :tool-kind="toolKind" single
    :disabled="disabled" :readonly="readonly" @update:model-value="emit('update:modelValue', $event[0] || '')"
    @resolved="emit('resolved', $event)" />
</template>
