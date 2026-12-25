<script setup lang="ts">
// 入口表单只消费可公开的 inputSchema，不读取提示词、模型或绑定依赖。
import { computed, ref, watch } from 'vue'
import type { Json } from '../lib/types'
import { parseSchemaInput, schemaDefaults, schemaError, serializeSchemaInput } from '../lib/schemaInput.mjs'
const props = defineProps<{ schema: Json; modelValue: string; disabled?: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: string]; valid: [valid: boolean] }>()
const mode = ref('fields'), values = ref<Json>({}), rawFields = ref<Record<string, string>>({}), jsonText = ref(''), rawErrors = ref<Record<string, string>>({})
const objectSchema = computed(() => props.schema.type === 'object' || !!props.schema.properties)
const fields = computed<Json[]>(() => Object.entries(props.schema.properties || {}).map(([name, field]) => ({ name, ...field as Json, required: props.schema.required?.includes(name) })))
const fieldType = (field: Json) => Array.isArray(field.type) ? field.type.find((type: string) => type !== 'null') || 'string' : field.type || 'string'
const error = computed(() => Object.values(rawErrors.value).find(Boolean) || schemaError(parseSchemaInput(props.modelValue, props.schema), props.schema))
// 切换资源时按该发布版本的 Schema 重建默认输入，防止把上一个应用的字段带入。
watch(() => props.schema, schema => { const existing=parseSchemaInput(props.modelValue,schema); const defaults=schemaDefaults(schema); const initial=existing===undefined?defaults:objectSchema.value && existing && typeof existing==='object' && !Array.isArray(existing)?{...defaults,...existing}:existing; mode.value = objectSchema.value ? 'fields' : 'json'; values.value = initial || {}; rawFields.value = {}; rawErrors.value = {}; jsonText.value = serializeSchemaInput(initial); emit('update:modelValue', jsonText.value) }, { immediate: true })
watch(error, value => emit('valid', !value), { immediate: true })
watch(() => props.modelValue, value => { if (mode.value === 'json') jsonText.value = value; else {const parsed=parseSchemaInput(value,props.schema);if(parsed && typeof parsed==='object' && !Array.isArray(parsed))values.value=parsed} })
function updateField(field: Json, event: Event) {
  const input = event.target as HTMLInputElement, type = fieldType(field), raw = input.value
  delete rawErrors.value[field.name]
  if (!raw && type !== 'boolean') { delete values.value[field.name]; delete rawFields.value[field.name] }
  else if (type === 'object' || type === 'array') { rawFields.value[field.name] = raw; try { values.value[field.name] = JSON.parse(raw) } catch { rawErrors.value[field.name] = `${field.title || field.name}：请填写有效 JSON` } }
  else values.value[field.name] = type === 'boolean' ? input.checked : type === 'number' || type === 'integer' ? Number(raw) : raw
  emit('update:modelValue', serializeSchemaInput(values.value))
}
function switchMode() {
  rawErrors.value = {}
  if (mode.value === 'fields') { const parsed = parseSchemaInput(props.modelValue, props.schema); if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) values.value = parsed; rawFields.value = {} }
  else jsonText.value = props.modelValue
}
</script>
<template><div class="schema-input"><label class="field"><span>任务输入方式</span><UiSelect v-model="mode" :disabled="disabled" @change="switchMode"><option v-if="objectSchema" value="fields">结构化表单</option><option value="json">高级 JSON 输入</option></UiSelect></label><fieldset :disabled="disabled"><div v-if="mode==='fields'" class="schema-fields"><label v-for="field in fields" :key="field.name" class="field"><span>{{ field.title || field.name }}{{ field.required?' *':'' }}</span><UiSelect v-if="field.enum" :value="JSON.stringify(values[field.name])" @change="values[field.name]=JSON.parse(($event.target as HTMLSelectElement).value);emit('update:modelValue',serializeSchemaInput(values))"><option v-if="!field.required" value="null">未选择</option><option v-for="(option,index) in field.enum" :key="index" :value="JSON.stringify(option)">{{ option }}</option></UiSelect><input v-else-if="fieldType(field)==='boolean'" type="checkbox" :checked="values[field.name]===true" @change="updateField(field,$event)"><textarea v-else-if="['object','array'].includes(fieldType(field))" :value="rawFields[field.name] ?? (values[field.name] === undefined ? '' : JSON.stringify(values[field.name],null,2))" rows="3" class="code-input" @input="updateField(field,$event)"></textarea><input v-else-if="['number','integer'].includes(fieldType(field))" :value="values[field.name]" type="number" :step="fieldType(field)==='integer'?1:'any'" :min="field.minimum" :max="field.maximum" @input="updateField(field,$event)"><textarea v-else-if="field.multiline" :value="values[field.name]" rows="3" @input="updateField(field,$event)"></textarea><input v-else :value="values[field.name]" :placeholder="field.description || field.name" @input="updateField(field,$event)"><small v-if="field.description">{{ field.description }}</small><button v-if="Object.hasOwn(values,field.name)" class="text-button" type="button" @click="delete values[field.name];delete rawFields[field.name];delete rawErrors[field.name];emit('update:modelValue',serializeSchemaInput(values))">清除该字段</button></label><p v-if="!fields.length" class="hint">此 Schema 未声明字段，可切换高级 JSON 输入。</p></div><label v-else class="field"><span>符合入口 Schema 的 JSON</span><textarea v-model="jsonText" class="code-input" rows="5" aria-label="结构化任务 JSON" @input="emit('update:modelValue',jsonText)"></textarea></label></fieldset><small v-if="error" class="text-danger">{{ error }}</small><details><summary>查看入口 Schema</summary><pre>{{ JSON.stringify(schema,null,2) }}</pre></details></div></template>
<style scoped>.schema-input{max-height:330px;overflow:auto;padding:12px 14px;border:1px solid #e3eaf3;border-radius:12px;margin-bottom:10px;text-align:left}.schema-fields{display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:8px 14px}.schema-input .field{margin-bottom:8px}.schema-input pre{white-space:pre-wrap;font-size:12px}.schema-input summary{cursor:pointer;font-size:12px;color:#64748b;margin-top:8px}</style>
