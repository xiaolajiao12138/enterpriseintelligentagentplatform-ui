<script setup lang="ts">
// JSON 编辑保留无效输入并阻止当前编辑器提交错误配置。
import { computed, ref, watch } from 'vue'
import { pretty } from '../lib/types'
const props = withDefaults(defineProps<{ modelValue: any; label?: string; rows?: number }>(), { label: '高级 JSON 配置', rows: 7 })
const emit = defineEmits<{ 'update:modelValue': [value: any]; valid: [valid: boolean] }>()
const text = ref(pretty(props.modelValue || {}))
const error = computed(() => { try { JSON.parse(text.value); return '' } catch (cause) { return (cause as Error).message } })
watch(() => props.modelValue, value => { if (!error.value && pretty(JSON.parse(text.value)) !== pretty(value)) text.value = pretty(value || {}) }, { deep: true })
function change(event: Event) { (event.target as HTMLTextAreaElement).setCustomValidity(error.value ? '请修正 JSON 格式' : ''); emit('valid', !error.value); if (!error.value) emit('update:modelValue', JSON.parse(text.value)) }
</script>
<template><label class="field"><span>{{ label }}</span><textarea v-model="text" :rows="rows" spellcheck="false" class="code-input" :class="{ invalid: error }" @input="change"></textarea><small v-if="error" class="text-danger">JSON 无效：{{ error }}</small><small v-else class="text-muted">仅填写接口支持的字段，凭证使用引用，不填写密钥原文。</small></label></template>
