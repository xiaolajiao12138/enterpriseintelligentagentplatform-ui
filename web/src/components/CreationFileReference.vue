<script setup lang="ts">
import { ref } from 'vue'
import { apiPage, upload } from '../lib/api'
import type { Json } from '../lib/types'
const props = defineProps<{ modelValue: string[]; label: string; purpose: string; disabled?: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: string[]] }>()
const files = ref<Json[]>([]), page = ref(1), total = ref(0), query = ref(''), busy = ref(false), error = ref('')
async function load() {
  busy.value = true; error.value = ''
  try { const result = await apiPage<Json>('/files', { page: page.value, pageSize: 20, q: query.value }); files.value = result.items; total.value = result.total }
  catch (cause) { error.value = (cause as Error).message } finally { busy.value = false }
}
async function add(event: Event) {
  const file = (event.target as HTMLInputElement).files?.[0]
  if (!file) return
  busy.value = true; error.value = ''
  try { const saved = await upload(file); emit('update:modelValue', [saved.id]); await load() }
  catch (cause) { error.value = (cause as Error).message } finally { busy.value = false }
}
</script>
<template>
  <fieldset :disabled="disabled || busy" class="creation-file-reference">
    <legend>{{ label }}</legend><p>个人上传仅作参考；知识材料只有另行勾选共享并确认创建后才加入新库。每步骤一个文件。</p>
    <div class="button-row"><input v-model="query" aria-label="搜索本人文件" placeholder="搜索本人文件" @keydown.enter.prevent="page = 1; load()"><button class="button small" type="button" @click="page = 1; load()">读取文件目录</button><input type="file" :accept="purpose === 'SKILL_PACKAGE' ? '.zip' : undefined" aria-label="上传材料" @change="add"></div>
    <select :value="modelValue[0] || ''" aria-label="材料文件" @change="emit('update:modelValue', ($event.target as HTMLSelectElement).value ? [($event.target as HTMLSelectElement).value] : [])"><option value="">不选择文件</option><option v-if="modelValue[0] && !files.some(file => file.id === modelValue[0])" :value="modelValue[0]">已选文件 {{ modelValue[0] }}</option><option v-for="file in files" :key="file.id" :value="file.id">{{ file.name }} · {{ file.status }}</option></select>
    <div class="button-row"><button class="button small" type="button" :disabled="page === 1" @click="page--; load()">上一页</button><span>{{ page }} / {{ Math.max(1, Math.ceil(total / 20)) }}</span><button class="button small" type="button" :disabled="page * 20 >= total" @click="page++; load()">下一页</button></div><p v-if="error" role="alert">{{ error }}</p>
  </fieldset>
</template>
