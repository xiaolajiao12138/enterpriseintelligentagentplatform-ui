<script setup lang="ts">
import { computed, reactive, watch } from 'vue'
import Icon from './Icon.vue'
import UiSelect from './UiSelect.vue'
import CredentialField from './CredentialField.vue'
import JsonEditor from './JsonEditor.vue'
import ToolParametersEditor from './ToolParametersEditor.vue'
import { createWebSearchConfig, defaultWebSearchInputSchema, switchWebSearchProvider, type WebSearchProvider } from '../lib/webSearch'
import { isDefaultSchema, isObject, renameParameterMapping, validateSearchParameters } from '../lib/toolParameters.mjs'
import type { Json } from '../lib/types'

const props = withDefaults(defineProps<{ modelValue: Json; readonly?: boolean; saving?: boolean; jsonOnly?: boolean }>(), { readonly: false, saving: false, jsonOnly: false })
const emit = defineEmits<{ 'update:modelValue': [value: Json]; valid: [value: boolean] }>()
const config = computed(() => props.modelValue || createWebSearchConfig())
const body = computed<Json>(() => isObject(config.value.body) ? config.value.body : {})
const provider = computed<WebSearchProvider>(() => ['ALIYUN', 'TAVILY', 'CUSTOM'].includes(body.value.provider) ? body.value.provider : 'CUSTOM')
const maxAllowed = computed(() => provider.value === 'TAVILY' ? 20 : provider.value === 'ALIYUN' && body.value.engineType === 'CNAuto' ? 10 : 50)
const defaultMode = computed(() => isDefaultSchema(config.value.inputSchema))
const inputSchema = computed(() => defaultMode.value ? defaultWebSearchInputSchema(config.value) : config.value.inputSchema)
const parameterNames = computed(() => isObject(inputSchema.value?.properties) ? Object.keys(inputSchema.value.properties) : [])
const parameterErrors = computed(() => validateSearchParameters(config.value, inputSchema.value))
const jsonValidity = reactive({ headers: true, parameters: true, outputMapping: true, inputSchema: true, parameterMapping: true })
const maxValid = computed(() => Number.isInteger(body.value.maxResults ?? 5) && Number(body.value.maxResults ?? 5) >= 1 && Number(body.value.maxResults ?? 5) <= maxAllowed.value)
const valid = computed(() => Object.entries(jsonValidity).every(([key, value]) => key === 'parameterMapping' && provider.value !== 'CUSTOM' || value) && !parameterErrors.value.length && maxValid.value && Number.isInteger(config.value.timeoutSeconds ?? 30) && Number(config.value.timeoutSeconds ?? 30) >= 1 && Number(config.value.timeoutSeconds ?? 30) <= 300 && !!String(config.value.url || '').trim() && isObject(config.value.headers ?? {}) && isObject(config.value.outputMapping ?? {}) && isObject(body.value.parameters ?? {}))
watch(valid, value => emit('valid', value), { immediate: true })

function update(patch: Json) {
  if (props.readonly || props.saving) return
  const next: Json = { ...config.value, ...patch, kind: 'WEB_SEARCH', readOnly: true }
  const nextProvider = patch.body?.provider || provider.value
  if (nextProvider !== 'CUSTOM') {
    next.method = 'POST'; next.credentialPrefix = 'Bearer '
    next.body = { ...body.value, ...(patch.body || {}), credentialHeader: 'Authorization' }
  }
  emit('update:modelValue', next)
}
function updateBody(patch: Json) { update({ body: { ...body.value, ...patch } }) }
function selectProvider(value: WebSearchProvider) { jsonValidity.parameterMapping = true; update(switchWebSearchProvider(config.value, value)) }
function selectMode(value: string) {
  if (props.readonly || props.saving) return
  const next: Json = { ...config.value, body: { ...body.value } }
  if (value === 'default') {
    delete next.inputSchema
    delete next.body.queryInputField; delete next.body.countInputField
  } else {
    next.inputSchema = defaultWebSearchInputSchema(config.value)
    next.body.queryInputField = body.value.queryInputField || 'query'; next.body.countInputField = body.value.countInputField || 'count'
  }
  emit('update:modelValue', next)
}
function renameParameter(previous: string, next: string) {
  const patch: Json = { body: { ...body.value } }
  if ((body.value.queryInputField || 'query') === previous) patch.body.queryInputField = next
  if ((body.value.countInputField || 'count') === previous) patch.body.countInputField = next
  if (config.value.parameterMapping !== undefined) patch.parameterMapping = renameParameterMapping(config.value.parameterMapping, previous, next)
  update(patch)
}
</script>

<template>
  <fieldset class="web-search-editor" :disabled="readonly || saving">
    <div v-if="!jsonOnly" class="form-section span-2"><Icon name="Search" />联网搜索服务</div>
    <template v-if="!jsonOnly">
      <label class="field"><span>服务商</span><UiSelect :model-value="provider" :disabled="readonly || saving" @update:model-value="selectProvider"><option value="ALIYUN">阿里云 IQS</option><option value="TAVILY">Tavily</option><option value="CUSTOM">自定义 HTTP 服务</option></UiSelect></label>
      <label class="field"><span>最大结果数</span><input :value="body.maxResults ?? 5" type="number" min="1" :max="maxAllowed" :aria-invalid="!maxValid" @input="updateBody({ maxResults: Number(($event.target as HTMLInputElement).value) })"><small :class="!maxValid ? 'text-danger' : 'text-muted'">填写 1–{{ maxAllowed }} 的整数；模型请求数量不能超过此值。</small></label>
      <label class="field span-2"><span>完整接口地址</span><input :value="config.url || ''" required @input="update({ url: ($event.target as HTMLInputElement).value })"></label>
      <label class="field"><span>HTTP 方法</span><UiSelect v-if="provider === 'CUSTOM'" :model-value="config.method || 'POST'" :disabled="readonly || saving" @update:model-value="update({ method: $event })"><option value="GET">GET</option><option value="POST">POST</option></UiSelect><strong v-else>POST</strong></label>
      <label class="field"><span>超时（秒）</span><input :value="config.timeoutSeconds ?? 30" type="number" min="1" max="300" @input="update({ timeoutSeconds: Number(($event.target as HTMLInputElement).value) })"></label>
      <label class="field span-2"><span>API Key 凭证引用</span><CredentialField :model-value="config.credentialRef || ''" @update:model-value="update({ credentialRef: $event })" /><small>凭证原文只保存在服务端。自定义服务可填写空前缀以原样发送 API Key。</small></label>
      <label class="field"><span>凭证请求头</span><input v-if="provider === 'CUSTOM'" :value="body.credentialHeader || 'Authorization'" @input="updateBody({ credentialHeader: ($event.target as HTMLInputElement).value })"><strong v-else>Authorization</strong></label>
      <label class="field"><span>凭证前缀</span><input v-if="provider === 'CUSTOM'" :value="config.credentialPrefix ?? 'Bearer '" placeholder="Bearer " @input="update({ credentialPrefix: ($event.target as HTMLInputElement).value })"><strong v-else>Bearer</strong></label>
      <label v-if="provider === 'ALIYUN'" class="field span-2"><span>引擎类型</span><UiSelect :model-value="body.engineType || 'CNLiteBasic'" :disabled="readonly || saving" @update:model-value="updateBody({ engineType: $event })"><option value="CNLiteBasic">CNLiteBasic</option><option value="CNAuto">CNAuto</option><option value="GlobalAdvanced">GlobalAdvanced</option></UiSelect></label>
    </template>

    <div class="form-section span-2"><Icon name="ListFilter" />模型调用参数</div>
    <label class="field span-2"><span>参数模式</span><UiSelect :model-value="defaultMode ? 'default' : 'custom'" :disabled="readonly || saving" @update:model-value="selectMode"><option value="default">默认参数</option><option value="custom">自定义参数</option></UiSelect><small>{{ defaultMode ? '沿用服务端默认定义，不将默认 Schema 固化到配置。' : '完整保存自定义定义；更换服务商和最大结果数不会覆盖此定义。' }}</small></label>
    <p class="hint span-2">搜索词用于公开网页检索；结果数量表示本次期望返回条数。默认参数省略数量时使用最大结果数，自定义参数按 Schema 默认值和范围执行。数量始终受服务商与最大结果数限制。</p>
    <ToolParametersEditor :key="defaultMode ? 'default' : 'custom'" :model-value="inputSchema" :readonly="readonly || defaultMode" :saving="saving" :allow-add="provider === 'CUSTOM'" class="span-2" @update:model-value="update({ inputSchema: $event })" @valid="jsonValidity.inputSchema = $event" @rename="renameParameter" />
    <template v-if="!defaultMode">
      <label class="field"><span>搜索词参数</span><UiSelect :model-value="body.queryInputField || 'query'" :disabled="readonly || saving" @update:model-value="updateBody({ queryInputField: $event })"><option v-for="name in parameterNames" :key="name" :value="name">{{ name }}</option></UiSelect><small>请选择 string 类型的必填参数。</small></label>
      <label class="field"><span>结果数量参数</span><UiSelect :model-value="body.countInputField || 'count'" :disabled="readonly || saving" @update:model-value="updateBody({ countInputField: $event })"><option v-for="name in parameterNames" :key="name" :value="name">{{ name }}</option></UiSelect><small>请选择 integer 类型参数；预置服务只支持这两个角色。</small></label>
    </template>
    <div v-if="parameterErrors.length" class="span-2" aria-live="polite"><p v-for="error in parameterErrors" :key="error" class="text-danger">{{ error }}</p></div>
    <template v-if="provider === 'CUSTOM'">
      <div class="form-section span-2"><Icon name="ArrowRightLeft" />下游 HTTP 参数</div>
      <label class="field"><span>默认下游搜索词字段</span><input :value="body.queryField || 'query'" @input="updateBody({ queryField: ($event.target as HTMLInputElement).value })"></label>
      <label class="field"><span>默认下游数量字段</span><input :value="body.countField || 'count'" @input="updateBody({ countField: ($event.target as HTMLInputElement).value })"></label>
      <p class="hint span-2">模型参数名与下游字段名可不同。新增业务参数默认同名传递；下方映射可覆盖目标名称，GET 的 in 必须为 query，POST 必须为 body。动态参数不得覆盖静态参数或重复映射到同一字段。</p>
      <JsonEditor :model-value="config.parameterMapping || {}" label="下游参数映射 JSON（模型参数名 → { name, in }）" class="span-2" @update:model-value="update({ parameterMapping: $event })" @valid="jsonValidity.parameterMapping = $event" />
    </template>
    <JsonEditor :model-value="config.headers || {}" label="请求头 JSON" class="span-2" @update:model-value="update({ headers: $event })" @valid="jsonValidity.headers = $event" />
    <JsonEditor :model-value="body.parameters || {}" label="静态请求参数 JSON（固定值，不由模型填写）" class="span-2" @update:model-value="updateBody({ parameters: $event })" @valid="jsonValidity.parameters = $event" />
    <JsonEditor :model-value="config.outputMapping || {}" label="输出字段映射 JSON" class="span-2" @update:model-value="update({ outputMapping: $event })" @valid="jsonValidity.outputMapping = $event" />
    <p class="hint span-2">results 可填写 JSON Pointer；空字符串表示响应根数组。source 与 publishedAt 映射可省略。</p>
  </fieldset>
</template>

<style scoped>
.web-search-editor{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:18px;min-width:0}.web-search-editor>.text-danger,.web-search-editor .text-danger{overflow-wrap:anywhere;font-size:12px}@media(max-width:600px){.web-search-editor{grid-template-columns:1fr}.span-2{grid-column:auto}}
</style>
