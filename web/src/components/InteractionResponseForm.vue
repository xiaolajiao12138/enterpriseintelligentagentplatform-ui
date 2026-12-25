<script setup lang="ts">
// 人工节点按服务端字段提交对象，同时保留自由文本和高级 JSON 响应。
import { computed, ref } from 'vue'
import JsonEditor from './JsonEditor.vue'
import type { Json } from '../lib/types'
const props=defineProps<{interaction:Json;busy?:boolean}>()
const emit=defineEmits<{submit:[response:unknown]}>()
const fields=computed<Json[]>(()=>{
  const source=props.interaction.fields
  if(Array.isArray(source))return source.map((field:any)=>typeof field==='string'?{name:field,label:field,type:'string'}:field)
  const schema=source?.properties?source:props.interaction.schema
  return Object.entries(schema?.properties||{}).map(([name,definition])=>({name,...definition as Json,required:schema.required?.includes(name)}))
})
const mode=ref(fields.value.length?'fields':'text'),text=ref(''),jsonText=ref('{}')
const values=ref<Json>(Object.fromEntries(fields.value.map(field=>[field.name,field.default??(field.type==='boolean'?false:field.type==='object'?{}:field.type==='array'?[]:'')])))
const jsonError=computed(()=>{try{JSON.parse(jsonText.value);return ''}catch{return '请填写有效 JSON'}})
const ready=computed(()=>mode.value==='fields'?fields.value.length>0:mode.value==='json'?!jsonError.value:!!text.value.trim())
function choose(option:any){const value=option?.value??option;if(mode.value==='fields'&&value&&typeof value==='object'&&!Array.isArray(value))values.value={...values.value,...value};else if(typeof value==='object'||typeof value==='boolean'||typeof value==='number'){mode.value='json';jsonText.value=JSON.stringify(value,null,2)}else{mode.value='text';text.value=String(value)}}
function submit(){if(!ready.value)return;emit('submit',mode.value==='fields'?values.value:mode.value==='json'?JSON.parse(jsonText.value):text.value)}
</script>
<template><form class="interaction-response-form" @submit.prevent="submit"><div class="response-modes"><label><span>响应方式</span><UiSelect v-model="mode" :disabled="busy"><option v-if="fields.length" value="fields">字段表单</option><option value="text">自由文本</option><option value="json">JSON 对象</option></UiSelect></label></div><div v-if="interaction.options?.length" class="checkbox-list mb"><button v-for="(option,index) in interaction.options" :key="index" class="button small" type="button" :disabled="busy" @click="choose(option)">{{ option.label || option.value || option }}</button></div><fieldset :disabled="busy"><template v-if="mode==='fields'"><label v-for="field in fields" :key="field.name" class="field"><span>{{ field.label || field.title || field.name }}{{ field.required?' *':'' }}</span><UiSelect v-if="field.enum || field.options" v-model="values[field.name]" :required="field.required"><option v-for="option in field.enum || field.options" :key="String(option.value??option)" :value="option.value??option">{{ option.label??option }}</option></UiSelect><input v-else-if="field.type==='boolean'" v-model="values[field.name]" type="checkbox"><JsonEditor v-else-if="['object','array'].includes(field.type)" v-model="values[field.name]" :label="field.description || '结构化值'" :rows="3" /><input v-else-if="['number','integer'].includes(field.type)" v-model.number="values[field.name]" type="number" :step="field.type==='integer'?1:'any'" :required="field.required"><textarea v-else-if="field.multiline" v-model="values[field.name]" :required="field.required" rows="3"></textarea><input v-else v-model="values[field.name]" :required="field.required" :placeholder="field.description || field.name"><small v-if="field.description">{{ field.description }}</small></label></template><label v-else-if="mode==='json'" class="field"><span>结构化响应</span><textarea v-model="jsonText" rows="5" class="code-input" aria-label="结构化响应 JSON"></textarea><small v-if="jsonError" class="text-danger">{{ jsonError }}</small></label><textarea v-else v-model="text" rows="3" placeholder="填写需要补充的信息" aria-label="人工补充文本"></textarea></fieldset><button class="button primary small" type="submit" :disabled="busy || !ready">{{ busy?'正在提交…':'提交本项并继续' }}</button></form></template>
