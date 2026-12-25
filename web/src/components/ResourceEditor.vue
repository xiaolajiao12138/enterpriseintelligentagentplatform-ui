<script setup lang="ts">
// 按资源类型提供实用表单，高级 JSON 保留明确配置扩展。
import {computed, onMounted, reactive, ref, watch} from 'vue'
import Icon from './Icon.vue'
import JsonEditor from './JsonEditor.vue'
import CredentialField from './CredentialField.vue'
import ResourceBinding from './ResourceBinding.vue'
import ResourcePicker from './ResourcePicker.vue'
import OrganizationPicker from './OrganizationPicker.vue'
import WebSearchEditor from './WebSearchEditor.vue'
import ToolParametersEditor from './ToolParametersEditor.vue'
import {useEditorDraft} from '../lib/editorGuard'
import {api, report, resourceReferenceIds, resourcesByIds} from '../lib/api'
import {state} from '../lib/state'
import {createWebSearchConfig, isWebSearch} from '../lib/webSearch'
import {
  isDefaultSchema,
  renameParameterMapping,
  validateDescriptionOverride,
  validateHttpParameterMapping,
  validateParameterSchema
} from '../lib/toolParameters.mjs'
import type {Json, Resource} from '../lib/types'
import {resourceTypes} from '../lib/types'

const props = defineProps<{ resource?: Resource; type?: string; readonly?: boolean; saving?: boolean }>()
const emit = defineEmits<{ save: [value: Json]; cancel: [] }>()
const form = reactive<Json>(props.resource ? JSON.parse(JSON.stringify(props.resource)) : { type: props.type || 'TOOL', name: '', description: '', ownerOrgId: '', category: '', tags: [], emoji: '', versionNotes: '', config: props.type === 'WEB_SEARCH' ? createWebSearchConfig() : {}, bindings: [], explicitBindings: [] })
// 后端兼容投影负责辨认历史绑定来源；表单只维护主动选择项，避免保存时固化旧的自动依赖。
form.explicitBindings ??= []
if (isWebSearch(form)) form.type = 'WEB_SEARCH'
// 稳定的自身排除列表避免元数据回显触发候选目录重复刷新。
const excludedResourceIds = computed(() => form.id ? [String(form.id)] : [])
const loading = ref(true)
const resources = ref<Resource[]>([]), javaTools = ref<Json[]>([]),
    jsonValidity = reactive<Record<string, boolean>>({}), tab = ref('basic')
// 能力不反向选择 Agent，历史引用仍留在原数组中；独立配置类型仅由各自目录创建。
const bindingTypes = computed(() => resourceTypes.filter(item => !['AGENT', 'HTTP_REQUEST'].includes(item.value)))
const bindingValues = (type: string) => computed<string[]>({
  get: () => form.explicitBindings.filter((id: string) => resources.value.find(item => item.id === id)?.type === type),
  set: ids => {
    // 同类型引用单独更新，未加载的旧引用和其他类型保持不变。
    const retained = form.explicitBindings.filter((id: string) => resources.value.find(item => item.id === id)?.type !== type)
    form.explicitBindings = [...retained, ...ids.filter(id => !retained.includes(id))]
  },
})
const unknownBindings = computed(() => form.explicitBindings.filter((id: string) => !resources.value.some(item => item.id === id)))
const unknownOptions = computed(() => unknownBindings.value.map((id: string) => ({ id, name: `已有依赖 · ${id}`, description: '未在当前目录中解析的历史引用' })))
const editableTypes = computed(() => [...resourceTypes.filter(item => !['AGENT', 'MODEL', 'WORKFLOW'].includes(item.value) || item.value === props.type || item.value === props.resource?.type), { value: 'WEB_SEARCH', label: '联网搜索', icon: 'Search' }])
const mcpAllowedTools = computed({ get: () => (form.config.allowedTools || []).join(', '), set: (value: string) => { form.config.allowedTools = value.split(',').map(item => item.trim()).filter(Boolean) } })
const tagsText = computed({ get: () => (form.tags || []).join(', '), set: (value: string) => { form.tags = [...new Set(value.split(/[,，]/).map(item => item.trim()).filter(Boolean))] } })
const fixedParameters = computed(() => form.type === 'TOOL' && ['JAVA', 'SCRIPT'].includes(form.config.kind))
const fixedScript = computed(() => form.type === 'TOOL' && form.config.kind === 'SCRIPT' ? resources.value.find(item => item.type === 'SCRIPT' && item.id === form.config.scriptId) : undefined)
const scriptParameterSchemas = ref<Record<string, Json>>({})
const httpCredentialRows = ref([{ name: '', value: '' }]), httpCredentialBusy = ref(false), httpCredentialConfigured = ref(false)
const linkedHttpContract = ref<Json>(), linkedHttpContractError = ref('')
const linkedHttpKey = computed(() => form.type === 'TOOL' && form.config.kind === 'HTTP_REQUEST' ? String(form.config.httpRequestId || '') : '')
watch(linkedHttpKey, async id => {
  linkedHttpContract.value = undefined; linkedHttpContractError.value = ''
  if (!id) return
  try {
    const contract = await api<Json>(`/http-requests/${encodeURIComponent(id)}/contract`)
    if (linkedHttpKey.value !== id) return
    linkedHttpContract.value = contract
  } catch (error) { if (linkedHttpKey.value === id) linkedHttpContractError.value = (error as Error).message }
}, { immediate: true })
watch(() => form.config.authMode, mode => {
  if (mode === 'GIMS') delete jsonValidity.httpHeaders
}, { immediate: true })
watch(() => form.config.bodyEncoding, mode => { if (mode === 'NONE') delete jsonValidity.httpRequestBody }, { immediate: true })
watch(() => form.config.method, method => {
  if (form.type !== 'HTTP_REQUEST') return
  if (method !== 'POST') form.config.bodyEncoding = 'NONE'
  if (method === 'HEAD') form.config.responseType = 'EMPTY'
})
const fixedScriptKey = computed(() => fixedScript.value ? `${fixedScript.value.id}:${fixedScript.value.publishedVersion}` : '')
const fixedBaseSchema = computed(() => form.config.kind === 'JAVA'
  ? javaTools.value.find(item => item.handlerId === form.config.handlerId)?.inputSchema
  : Number(fixedScript.value?.publishedVersion) > 0 ? scriptParameterSchemas.value[fixedScriptKey.value] : fixedScript.value?.config?.argumentsSchema)
// 脚本目录可能含未发布草稿；只读版本接口返回实际发布契约，USE投影不额外申请查看权限。
watch(() => [fixedScriptKey.value, fixedScript.value?.actions?.includes('VIEW')], async () => {
  const script = fixedScript.value, key = fixedScriptKey.value
  if (!script || Number(script.publishedVersion) < 1 || !script.actions?.includes('VIEW') || scriptParameterSchemas.value[key]) return
  try {
    const versions = await api<Json[] | { items: Json[] }>(`/resources/${encodeURIComponent(script.id)}/versions?page=1&pageSize=1`)
    const published = (Array.isArray(versions) ? versions : versions.items).find(item => Number(item.publishedVersion) === Number(script.publishedVersion))
    if (published?.config?.argumentsSchema && typeof published.config.argumentsSchema === 'object' && !Array.isArray(published.config.argumentsSchema)) scriptParameterSchemas.value[key] = published.config.argumentsSchema
  } catch (error) { report(error) }
}, { immediate: true })
const toolInputSchema = computed({ get: () => form.config.inputSchema, set: (value: any) => { if (value === undefined) delete form.config.inputSchema; else form.config.inputSchema = value } })
const parameterErrors = computed(() => fixedParameters.value ? validateDescriptionOverride(fixedBaseSchema.value, form.config.inputSchema)
  : form.type === 'TOOL' && form.config.kind === 'HTTP' ? [...validateParameterSchema(isDefaultSchema(form.config.inputSchema) ? {} : form.config.inputSchema), ...validateHttpParameterMapping(form.config.parameterMapping, form.config.inputSchema)]
  : form.type === 'SCRIPT' ? validateParameterSchema(isDefaultSchema(form.config.argumentsSchema) ? {} : form.config.argumentsSchema) : [])
const webSearch = computed(() => isWebSearch(form))
const activeJsonKeys = computed(() => {
  if (tab.value === 'advanced') return webSearch.value ? ['webSearch'] : ['advanced']
  if (webSearch.value) return ['webSearch']
  if (form.type === 'HTTP_REQUEST') return [
    'httpInputSchema', 'httpMapping', 'httpStatuses', 'httpOutputSchema',
    ...(form.config.responseType === 'JSON' ? ['httpOutputMapping', 'httpSuccessCondition'] : []),
    ...(form.config.authMode === 'GIMS' ? [] : ['httpHeaders']),
    ...(form.config.bodyEncoding === 'NONE' ? [] : ['httpRequestBody'])
  ]
  if (form.type === 'TOOL' && form.config.kind === 'HTTP_REQUEST') return []
  if (form.type === 'TOOL') return form.config.kind === 'HTTP' ? ['toolParameters', 'outputSchema', 'headers', 'httpBody', 'parameterMapping', 'outputMapping'] : ['toolParameters', 'outputSchema']
  if (form.type === 'AGENT') return ['promptVariables', 'inputSchema', 'outputSchema']
  if (form.type === 'SCRIPT') return ['argumentsSchema']
  if (form.type === 'MCP') return ['identityMapping', ...(form.config.transport === 'STDIO' ? ['environmentRefs', 'arguments'] : [])]
  return []
})
const validJson = computed(() => activeJsonKeys.value.every(key => jsonValidity[key] !== false) && !parameterErrors.value.length && (form.tags || []).length <= 5)
const mcpEnvironmentName = ref('MCP_API_KEY')
const mcpEnvironmentCredential = computed({ get: () => form.config.environmentRefs?.[mcpEnvironmentName.value] || '', set: (value: string) => { form.config.environmentRefs = { ...(form.config.environmentRefs || {}), [mcpEnvironmentName.value]: value } } })
const capabilities = ['CHAT', 'VISION', 'EMBEDDING', 'RERANK', 'ASR', 'TTS']
function defaults() {
  const values: Record<string, Json> = {
    AGENT: { systemPrompt: '你是企业智能助手。依据已授权的资料与工具准确回答，明确区分事实、推断和未知。', maxSteps: 10, inputSchema: { type: 'object', properties: {} }, outputSchema: {}, promptVariables: {}, replyStyle: '', reasoningEffort: '' },
    MODEL: { provider: '自定义', protocol: 'OPENAI_COMPATIBLE', contextWindow: 32768, supportedReasoningEfforts: [], baseUrl: '', model: '', capabilities: ['CHAT'], maxTokens: 4096, temperature: 0.7, rerankProtocol: 'OPENAI_COMPATIBLE', asrProtocol: 'OPENAI_MULTIPART', ttsProtocol: 'OPENAI_AUDIO' },
    KNOWLEDGE: { chunkSize: 1000, chunkOverlap: 150 },
    TOOL: { kind: 'HTTP', method: 'GET', url: '', readOnly: true, timeoutSeconds: 30, headers: {}, inputSchema: { type: 'object', properties: {} }, outputMapping: {}, outputSchema: {} },
    HTTP_REQUEST: { method: 'GET', url: '', timeoutSeconds: 30, bodyEncoding: 'NONE', headers: {}, body: {}, inputSchema: { type: 'object', properties: {} }, parameterMapping: {}, outputMapping: {}, outputSchema: {}, responseType: 'JSON', successStatusCodes: [], authMode: 'NONE', readOnly: true },
    SCRIPT: { kind: 'SCRIPT', scriptId: '', argumentsSchema: { type: 'object', properties: {} }, timeoutSeconds: 60 },
    MCP: { transport: 'STREAMABLE_HTTP', url: '', timeoutSeconds: 30, readOnly: true, allowedTools: [] },
    SKILL: { skillId: '', description: '' }, GRAPH: { extractionModelId: '' }, WORKFLOW: { nodes: [], edges: [], inputSchema: { type: 'object', properties: {} } },
  }
  form.config = form.type === 'WEB_SEARCH' ? createWebSearchConfig() : { ...(values[form.type] || {}) }; form.bindings = []; form.explicitBindings = []; for (const key of Object.keys(jsonValidity)) delete jsonValidity[key]
}
if (!props.resource) defaults()
// 知识库地址由服务端配置；隐藏历史值并在保存时过滤完整 JSON 中重新加入的值。
if (form.type === 'KNOWLEDGE') delete form.config.qdrantUrl
if (form.type === 'MODEL') { form.config.supportedReasoningEfforts ??= []; form.config.protocol ??= 'OPENAI_COMPATIBLE' }
if (form.type === 'AGENT') { form.config.promptVariables ??= {}; form.config.inputSchema ??= { type: 'object', properties: {} }; form.config.outputSchema ??= {}; form.config.reasoningEffort ??= '' }
onMounted(async () => {
  try {
    const values = await Promise.all([resourcesByIds(resourceReferenceIds(form)), api<Json[]>('/java-tools')]);
    resources.value = values[0];
    javaTools.value = values[1]
  } catch (error) {
    report(error)
  } finally {
    loading.value = false
  }
})
/** 将分页候选的资源元数据并入缓存，确保所选项能正确回显。 */
function rememberResources(items: Resource[]) {
  const byId = new Map(resources.value.map(item => [item.id, item]))
  for (const item of items) byId.set(item.id, { ...byId.get(item.id), ...item })
  resources.value = [...byId.values()]
}
/** 主动移除未知历史引用时保留已识别资源绑定。 */
function updateUnknownBindings(ids: string[]) {
  const known = form.explicitBindings.filter((id: string) => resources.value.some(item => item.id === id))
  form.explicitBindings = [...known, ...ids]
}
function configureMcpTransport() { if (form.config.transport === 'STDIO') { form.config.arguments ??= []; form.config.environmentRefs ??= {} } }
function resetParameterOverride() { delete form.config.inputSchema; jsonValidity.toolParameters = true }
function renameToolParameter(previous: string, next: string) {
  if (form.config.kind === 'HTTP' && form.config.parameterMapping !== undefined) form.config.parameterMapping = renameParameterMapping(form.config.parameterMapping, previous, next)
}
function configureToolKind() { resetParameterOverride(); if (form.config.kind === 'HTTP') form.config.inputSchema = { type: 'object', properties: {} }; if (form.config.kind === 'HTTP_REQUEST') form.config.readOnly = true }
async function saveHttpCredentials() {
  if (!props.resource?.id) return
  const headers = Object.fromEntries(httpCredentialRows.value.filter(item => item.name.trim() && item.value).map(item => [item.name.trim(), item.value]))
  if (!Object.keys(headers).length) return
  httpCredentialBusy.value = true
  try {
    await api(`/http-requests/${encodeURIComponent(props.resource.id)}/credentials`, 'PUT', { headers })
    httpCredentialRows.value = [{ name: '', value: '' }]; httpCredentialConfigured.value = true
  } catch (error) { report(error) } finally { httpCredentialBusy.value = false }
}
// 切换实现后，已卸载的参数编辑器不再阻止新实现保存。
watch(() => [form.type, form.config.kind], () => { for (const key of ['toolParameters', 'argumentsSchema', 'inputSchema', 'parameterMapping', 'httpBody']) delete jsonValidity[key] })
if (form.type === 'MCP') configureMcpTransport()
function toggleCapability(value: string) { const values = form.config.capabilities || []; form.config.capabilities = values.includes(value) ? values.filter((item: string) => item !== value) : [...values, value] }
// 保存只提交编辑字段与乐观锁版本，分类和版本说明也参与发布差异比较。
function submit() {
  if (props.readonly || props.saving || loading.value || !validJson.value) return
  let config = { ...form.config }
  if (form.type === 'KNOWLEDGE') delete config.qdrantUrl
  if (form.type === 'TOOL' && config.kind === 'HTTP_REQUEST') {
    config = { kind: 'HTTP_REQUEST', httpRequestId: String(config.httpRequestId || ''), readOnly: true }
  }
  if (form.type === 'HTTP_REQUEST') {
    if (config.bodyEncoding === 'NONE') delete config.body
    if (config.responseType !== 'JSON') {
      delete config.outputMapping
      delete config.successCondition
    }
  }
  emit('save', {
    type: webSearch.value ? 'TOOL' : form.type, name: form.name, description: form.description,
    ownerOrgId: form.ownerOrgId, category: form.category || '', tags: form.tags || [], emoji: form.emoji || '',
    versionNotes: form.versionNotes || '', config, explicitBindings: form.explicitBindings,
    ...(webSearch.value ? { bindings: form.bindings } : {}),
    ...(form.recordVersion !== undefined ? { recordVersion: form.recordVersion } : {})
  })
}
// 表单快照与无效 JSON 都参与关闭保护，浏览候选与切换标签不算修改。
useEditorDraft(() => form, {
  readonly: () => !!props.readonly,
  invalid: () => Object.values(jsonValidity).some(value => !value),
  busy: () => !!props.saving
})
</script>
<template>
  <form class="resource-form" @submit.prevent="submit">
    <div class="tabs">
      <button
          v-for="item in [{id:'basic',label:'基本信息与配置'},{id:'bindings',label:'绑定依赖'},{id:'advanced',label:'高级参数'}]"
          :key="item.id" :class="{ active: tab === item.id }" type="button" @click="tab = item.id">{{ item.label }}
      </button>
    </div><!-- 保存期间冻结所有字段及其原生嵌套控件，响应成功后直接关闭不会丢失后续输入。 -->
    <fieldset :disabled="readonly || saving">
      <div v-show="tab === 'basic'" class="form-grid"><label class="field"><span>资源类型 <b>*</b></span>
        <UiSelect v-model="form.type" :disabled="!!resource || !!type" @change="defaults">
          <option v-for="item in editableTypes" :key="item.value" :value="item.value">{{ item.label }}</option>
        </UiSelect>
      </label>
        <div class="field"><span>维护组织 <b>*</b></span>
          <OrganizationPicker v-model="form.ownerOrgId" :disabled="readonly || saving" label="维护组织" required/>
        </div>
        <label class="field span-2"><span>资源名称 <b>*</b></span><input v-model="form.name" maxlength="160" placeholder="例如：能源项目知识助手"
                                                                         required></label><label
            class="field span-2"><span>资源说明</span><textarea v-model="form.description" placeholder="简要描述用途与适用场景"
                                                                rows="2"></textarea></label>
<label class="field"><span>分类</span><input v-model="form.category" placeholder="例如：经营分析"></label><label class="field"><span>Emoji 图标</span><input v-model="form.emoji" placeholder="例如：⚡"></label><label class="field span-2"><span>标签（逗号分隔，最多5个）</span><input v-model="tagsText" placeholder="项目查询, 财务, 知识问答"><small :class="(form.tags || []).length > 5 ? 'text-danger' : 'text-muted'">已填写 {{ (form.tags || []).length }} / 5 个标签</small></label><label class="field span-2"><span>本次版本说明</span><textarea v-model="form.versionNotes" rows="2" placeholder="说明本次发布的内容变化"></textarea></label>
<template v-if="form.type === 'AGENT'"><div class="form-section span-2"><Icon name="Bot" />智能体配置</div><ResourcePicker v-model="form.config.modelId" title="对话模型" resource-type="MODEL" capability="CHAT,VISION" actions="USE,VIEW,EDIT,PUBLISH,ASSIGN" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" /><label class="field"><span>最大执行步数</span><input v-model.number="form.config.maxSteps" type="number" min="1" max="100"></label><label class="field span-2"><span>系统提示词</span><textarea v-model="form.config.systemPrompt" rows="7" placeholder="定义职责、回答风格与业务规则"></textarea></label><label class="field"><span>回复风格</span><input v-model="form.config.replyStyle" placeholder="例如：简洁、依据清晰，先给结论"></label><label class="field"><span>推理等级</span><UiSelect v-model="form.config.reasoningEffort"><option value="">沿用模型默认</option><option value="low">low</option><option value="medium">medium</option><option value="high">high</option></UiSelect><small>只有模型显式登记支持的档位才能使用。</small></label><div class="notice-box span-2"><Icon name="Info" /><p v-pre>模板支持 {{input.field}}、{{field}} 读取输入字段，{{input}} 表示完整输入 JSON；promptVariables 是变量名到默认值的对象，实际输入覆盖默认值。</p></div><JsonEditor v-model="form.config.promptVariables" label="提示变量默认值（对象）" class="span-2" @valid="jsonValidity.promptVariables = $event" /><JsonEditor v-model="form.config.inputSchema" label="输入参数 Schema" class="span-2" @valid="jsonValidity.inputSchema = $event" /><JsonEditor v-model="form.config.outputSchema" label="结构化输出 Schema（空对象表示不启用）" class="span-2" @valid="jsonValidity.outputSchema = $event" /></template>
<template v-if="form.type === 'MODEL'"><div class="form-section span-2"><Icon name="Cpu" />模型连接</div><label class="field"><span>厂商</span><input v-model="form.config.provider" placeholder="OpenAI / 自定义"></label><label class="field"><span>协议标识</span><UiSelect v-model="form.config.protocol"><option value="OPENAI_COMPATIBLE">OpenAI-compatible</option><option value="DASHSCOPE">DashScope 专用能力</option></UiSelect><small>聊天、视觉和向量仅使用 OpenAI-compatible；专用能力由下方适配器决定。</small></label><label class="field"><span>上下文窗口（Token）</span><input v-model.number="form.config.contextWindow" type="number" min="1"></label><div class="field"><span>支持的推理等级（仅真实支持时勾选）</span><div class="checkbox-list"><label v-for="effort in ['low','medium','high']" :key="effort" class="check-chip"><input v-model="form.config.supportedReasoningEfforts" type="checkbox" :value="effort">{{ effort }}</label></div></div><label class="field"><span>服务地址</span><input v-model="form.config.baseUrl" placeholder="https://model.example/v1"></label><label class="field"><span>模型标识</span><input v-model="form.config.model" placeholder="服务端模型名称"></label><label class="field span-2"><span>凭证引用</span><CredentialField v-model="form.config.credentialRef" /><small>密钥仅保存在服务端，不在页面中回显。</small></label><div class="field span-2"><span>模型能力</span><div class="checkbox-list"><label v-for="item in capabilities" :key="item" class="check-chip"><input type="checkbox" :checked="form.config.capabilities?.includes(item)" @change="toggleCapability(item)">{{ item }}</label></div></div><label v-if="form.config.capabilities?.includes('RERANK')" class="field"><span>重排适配器</span><UiSelect v-model="form.config.rerankProtocol"><option value="OPENAI_COMPATIBLE">OpenAI-compatible /rerank</option><option value="DASHSCOPE">DashScope 专用重排</option><option value="TEI">TEI</option><option value="COHERE">Cohere 兼容重排</option></UiSelect></label><label v-if="form.config.capabilities?.includes('ASR')" class="field"><span>语音识别适配器</span><UiSelect v-model="form.config.asrProtocol"><option value="OPENAI_MULTIPART">OpenAI multipart</option><option value="DASHSCOPE_CHAT_AUDIO">DashScope chat input_audio</option></UiSelect></label><label v-if="form.config.capabilities?.includes('TTS')" class="field"><span>语音合成适配器</span><UiSelect v-model="form.config.ttsProtocol"><option value="OPENAI_AUDIO">OpenAI audio</option><option value="DASHSCOPE">DashScope 专用语音合成</option></UiSelect></label><p v-if="form.config.protocol === 'DASHSCOPE'" class="hint span-2">DashScope 重排/合成基础地址为 /api/v1；聊天/向量/识别兼容入口为 /compatible-mode/v1。不同根地址请分别建立模型资源。</p><label class="field"><span>最大输出 Token</span><input v-model.number="form.config.maxTokens" type="number" min="1"></label><label class="field"><span>Temperature</span><input v-model.number="form.config.temperature" type="number" min="0" max="2" step="0.1"></label></template>
<template v-if="form.type === 'HTTP_REQUEST'">
  <div class="form-section span-2"><Icon name="Globe" />HTTP 请求能力</div>
  <label class="field"><span>请求方式</span><UiSelect v-model="form.config.method"><option>GET</option><option>POST</option><option>HEAD</option><option>OPTIONS</option></UiSelect></label>
  <label class="field"><span>超时（秒）</span><input v-model.number="form.config.timeoutSeconds" type="number" min="1" max="60"></label>
  <label class="field span-2"><span>请求地址</span><input v-model="form.config.url" type="url" required :placeholder="form.config.authMode === 'GIMS' ? 'https://gims.example/gims/rest/业务接口路径' : 'https://api.example/query'"><small v-if="form.config.authMode === 'GIMS'">协议、域名和端口须与 GIMS 部署配置一致，接口路径可更换。请求方式以接口文档为准。</small></label>
  <label class="field"><span>鉴权方式</span><UiSelect v-model="form.config.authMode"><option value="NONE">无鉴权</option><option value="HEADERS">专用请求头</option><option v-if="state.actor?.platformAdmin || form.config.authMode === 'GIMS'" value="GIMS" :disabled="!state.actor?.platformAdmin">GIMS 服务端签名{{ !state.actor?.platformAdmin ? '（仅平台管理员）' : '' }}</option></UiSelect></label>
  <label class="field"><span>请求体格式</span><UiSelect v-model="form.config.bodyEncoding" :disabled="form.config.method !== 'POST'"><option value="NONE">无请求体</option><option value="JSON">JSON</option><option value="FORM">表单</option></UiSelect></label>
  <div class="notice-box span-2">
    <Icon name="ShieldCheck" />
    <p>系统请求头 <code>x-agentPlatform-user</code> 固定发送执行人的登录账号。试跑预览可查看实际值。</p>
  </div>
  <JsonEditor v-if="form.config.authMode !== 'GIMS'" v-model="form.config.headers" label="自定义静态请求头（不含凭证）" class="span-2" @valid="jsonValidity.httpHeaders = $event" />
  <JsonEditor v-if="form.config.bodyEncoding !== 'NONE'" v-model="form.config.body" label="固定请求体" class="span-2" @valid="jsonValidity.httpRequestBody = $event" />
  <ToolParametersEditor v-model="toolInputSchema" label="调用入参 Schema" :readonly="readonly" :saving="saving" class="span-2" @valid="jsonValidity.httpInputSchema = $event" />
  <JsonEditor v-model="form.config.parameterMapping" label="请求参数映射（参数名 → {in,name}）" class="span-2" @valid="jsonValidity.httpMapping = $event" />
  <JsonEditor v-if="form.config.responseType === 'JSON'" v-model="form.config.outputMapping" label="结果字段映射（字段名 → JSON Pointer）" class="span-2" @valid="jsonValidity.httpOutputMapping = $event" />
  <label class="field"><span>响应格式</span><UiSelect v-model="form.config.responseType" :disabled="form.config.method === 'HEAD'"><option value="JSON">JSON</option><option value="TEXT">纯文本</option><option value="EMPTY">空响应</option></UiSelect></label>
  <JsonEditor v-model="form.config.successStatusCodes" label="接受的状态码（数组）" class="span-2" @valid="jsonValidity.httpStatuses = $event" />
  <JsonEditor v-if="form.config.responseType === 'JSON'" v-model="form.config.successCondition" label="业务成功条件（可选）" class="span-2" @valid="jsonValidity.httpSuccessCondition = $event" />
  <JsonEditor v-model="form.config.outputSchema" label="输出 Schema" class="span-2" @valid="jsonValidity.httpOutputSchema = $event" />
  <template v-if="resource?.id && form.config.authMode === 'HEADERS'">
    <div class="form-section span-2"><Icon name="KeyRound" />独立凭证</div>
    <p class="hint span-2">{{ httpCredentialConfigured ? '凭证已保存。提交本次输入会整体替换已存凭证请求头。' : '新凭证会通过独立接口保存，不会写入资源配置。' }}</p>
    <div v-for="(item,index) in httpCredentialRows" :key="index" class="credential-row span-2"><label class="field"><span>请求头名称</span><input v-model="item.name" placeholder="Authorization" autocomplete="off"></label><label class="field"><span>凭证值</span><input v-model="item.value" type="password" autocomplete="new-password" placeholder="Bearer …"></label><button v-if="httpCredentialRows.length>1" type="button" class="icon-button" :aria-label="`移除凭证头 ${index+1}`" @click="httpCredentialRows.splice(index,1)"><Icon name="X" /></button></div>
    <button type="button" class="button span-2" @click="httpCredentialRows.push({name:'',value:''})"><Icon name="Plus" />添加凭证请求头</button>
    <button type="button" class="button span-2" :disabled="httpCredentialBusy || !httpCredentialRows.some(item=>item.name.trim() && item.value)" @click="saveHttpCredentials">{{ httpCredentialBusy ? '保存中…' : '单独保存凭证' }}</button>
  </template>
</template>
<template v-if="form.type === 'TOOL' && !webSearch">
  <div class="form-section span-2"><Icon name="Wrench" />业务查询工具</div>
  <label class="field span-2"><span>实现类型</span><UiSelect v-model="form.config.kind" @change="configureToolKind"><option value="HTTP">只读 HTTP 查询（独立配置）</option><option value="HTTP_REQUEST">引用 HTTP 请求能力</option><option value="JAVA">平台固定 Java 能力</option><option value="SCRIPT">已发布固定脚本</option></UiSelect></label>
  <template v-if="form.config.kind === 'HTTP_REQUEST'">
    <ResourcePicker v-model="form.config.httpRequestId" title="已发布 HTTP 请求能力" resource-type="HTTP_REQUEST" actions="USE" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" />
    <div class="notice-box span-2"><Icon name="ShieldCheck" /><p>工具引用 HTTP 请求能力发布版本，继承该版本的输入和输出契约；维护者更新发布后，工具需显式重新绑定。</p></div>
    <p v-if="linkedHttpContractError" class="text-danger span-2" role="alert">无法读取能力契约：{{ linkedHttpContractError }}</p>
    <ToolParametersEditor v-if="linkedHttpContract" :model-value="linkedHttpContract.inputSchema" :base-schema="linkedHttpContract.inputSchema" :readonly="true" :saving="saving" class="span-2" @valid="jsonValidity.toolParameters = $event" />
    <p v-else class="hint span-2">选择能力后加载已发布的输入契约。</p>
  </template>
  <template v-else-if="form.config.kind === 'HTTP'">
    <label class="field"><span>HTTP 方法</span><UiSelect v-model="form.config.method"><option>GET</option><option>POST</option></UiSelect></label><label class="field"><span>超时（秒）</span><input v-model.number="form.config.timeoutSeconds" type="number" min="1"></label>
    <label class="field span-2"><span>完整接口地址</span><input v-model="form.config.url" placeholder="https://api.example/query"></label><label class="field span-2"><span>凭证引用</span><CredentialField v-model="form.config.credentialRef" /></label>
    <div class="notice-box span-2"><Icon name="Info" /><p>查询工具用于读取外部业务数据。POST 也可用于只读查询；业务含义由维护人员确认。</p></div>
    <JsonEditor v-model="form.config.headers" label="请求头配置（不含凭证）" class="span-2" @valid="jsonValidity.headers = $event" /><JsonEditor v-model="form.config.body" label="静态请求体 JSON（固定值，不由模型填写）" class="span-2" @valid="jsonValidity.httpBody = $event" /><JsonEditor v-model="form.config.parameterMapping" label="参数传递映射 JSON（高级，可选）" class="span-2" @valid="jsonValidity.parameterMapping = $event" /><p class="hint span-2">模型参数默认同名传递：GET 进入 query，POST 进入 body；可用 {模型参数名: {name: 下游字段名, in: query/body/path}} 显式映射。</p><JsonEditor v-model="form.config.outputMapping" label="输出字段映射" class="span-2" @valid="jsonValidity.outputMapping = $event" />
  </template>
  <template v-else-if="form.config.kind === 'JAVA'"><label class="field span-2"><span>固定 Java Handler</span><UiSelect v-model="form.config.handlerId" @change="resetParameterOverride"><option value="">选择服务端登记能力</option><option v-for="tool in javaTools" :key="tool.handlerId" :value="tool.handlerId">{{ tool.name }} · {{ tool.handlerId }}</option></UiSelect><small>{{ javaTools.find(item => item.handlerId === form.config.handlerId)?.description || '只允许服务端固定注册能力，不接受任意类名或代码。' }}</small></label></template>
  <template v-else-if="form.config.kind === 'SCRIPT'"><ResourcePicker v-model="form.config.scriptId" @update:model-value="resetParameterOverride" class="span-2" title="已发布固定脚本" resource-type="SCRIPT" actions="USE,VIEW,EDIT,PUBLISH,ASSIGN" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" /><div class="notice-box span-2"><Icon name="ShieldCheck" /><p>工具绑定 SCRIPT 资源的发布快照，只接受结构化参数，不指定或替换脚本版本。</p></div></template>
  <ToolParametersEditor v-if="form.config.kind !== 'HTTP_REQUEST'" v-model="toolInputSchema" :fixed="fixedParameters" :base-schema="fixedBaseSchema" :readonly="readonly" :saving="saving" class="span-2" @valid="jsonValidity.toolParameters = $event" @rename="renameToolParameter" />
  <p v-for="error in parameterErrors" :key="error" class="text-danger span-2">{{ error }}</p>
  <JsonEditor v-if="form.config.kind !== 'HTTP_REQUEST'" v-model="form.config.outputSchema" label="输出 Schema（可选，空对象不校验）" class="span-2" @valid="jsonValidity.outputSchema = $event" /><p v-if="form.config.kind !== 'HTTP_REQUEST'" class="hint span-2">输出Schema校验最终返回对象；HTTP未配置字段映射时返回 {data: 原始JSON}，请在Schema中包含data。</p>
</template>
<template v-if="form.type === 'SCRIPT'"><div class="form-section span-2"><Icon name="FileCode2" />固定脚本</div><div class="notice-box span-2"><Icon name="ShieldCheck" /><p>保存后可在资源详情上传维护者固定脚本版本。运行使用发布版本，用户只提交结构化参数。</p></div><label class="field"><span>脚本标识</span><input v-model="form.config.scriptId" placeholder="服务端固定脚本 ID"></label><label class="field"><span>超时（秒）</span><input v-model.number="form.config.timeoutSeconds" type="number" min="1"></label><ToolParametersEditor v-model="form.config.argumentsSchema" label="脚本调用参数" :readonly="readonly" :saving="saving" class="span-2" @valid="jsonValidity.argumentsSchema = $event" /></template>
<template v-if="form.type === 'MCP'"><div class="form-section span-2"><Icon name="Plug" />MCP 连接</div><label class="field"><span>协议</span><UiSelect v-model="form.config.transport" @change="configureMcpTransport"><option value="STREAMABLE_HTTP">Streamable HTTP</option><option value="SSE">兼容 SSE</option><option value="STDIO">受管理 Stdio</option></UiSelect></label><label class="field"><span>超时（秒）</span><input v-model.number="form.config.timeoutSeconds" type="number" min="1"></label><label v-if="form.config.transport !== 'STDIO'" class="field span-2"><span>服务地址</span><input v-model="form.config.url" placeholder="https://mcp.example/mcp"></label><template v-else><label class="field span-2"><span>固定脚本发布版本 ID</span><input v-model="form.config.scriptVersionId" placeholder="已发布 SCRIPT 的 scriptVersionId"></label><p class="hint span-2">Stdio 使用服务端受管理配置，不接受用户或模型任意命令。</p></template><label v-if="form.config.transport !== 'STDIO'" class="field span-2"><span>凭证引用</span><CredentialField v-model="form.config.credentialRef" /></label><template v-else><label class="field"><span>环境变量名</span><input v-model="mcpEnvironmentName" placeholder="MCP_API_KEY"></label><label class="field"><span>该环境变量的凭证引用</span><CredentialField v-model="mcpEnvironmentCredential" /></label><JsonEditor v-model="form.config.environmentRefs" label="环境凭证引用映射（DB引用）" class="span-2" @valid="jsonValidity.environmentRefs = $event" /><JsonEditor v-model="form.config.arguments" label="固定启动参数（字符串数组）" class="span-2" @valid="jsonValidity.arguments = $event" /></template><label class="field span-2"><span>允许调用的工具名（逗号分隔）</span><input v-model="mcpAllowedTools" placeholder="发现远端工具后选择允许发布的工具"><small>运行仅允许发布版本中的工具，发现结果不会自动开放执行。</small></label><JsonEditor v-model="form.config.identityMapping" label="可信用户身份映射（可选）" class="span-2" @valid="jsonValidity.identityMapping = $event" /></template>
<template v-if="form.type === 'KNOWLEDGE'"><div class="form-section span-2"><Icon name="Library" />解析与检索配置</div><ResourcePicker v-model="form.config.embeddingModelId" title="Embedding 模型" resource-type="MODEL" capability="EMBEDDING" actions="USE,VIEW,EDIT,PUBLISH,ASSIGN" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" /><ResourcePicker v-model="form.config.rerankModelId" title="重排模型（可选）" resource-type="MODEL" capability="RERANK" actions="USE,VIEW,EDIT,PUBLISH,ASSIGN" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" /><label class="field"><span>切片长度</span><input v-model.number="form.config.chunkSize" type="number" min="100"></label><label class="field"><span>切片重叠长度</span><input v-model.number="form.config.chunkOverlap" type="number" min="0"></label></template>
<template v-if="form.type === 'GRAPH'"><div class="form-section span-2"><Icon name="Network" />知识抽取</div><ResourcePicker v-model="form.config.extractionModelId" title="实体关系抽取模型" resource-type="MODEL" capability="CHAT,VISION" actions="USE,VIEW,EDIT,PUBLISH,ASSIGN" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" /></template>
<template v-if="form.type === 'SKILL'"><div class="notice-box span-2"><Icon name="PackageOpen" /><p>使用“导入 Skill 包”上传包含 SKILL.md 和资源的 ZIP。导入后在此管理说明、依赖和发布版本。</p></div><label class="field span-2"><span>原生完整 Skill ID</span><input v-model="form.config.skillId" placeholder="导入后由服务端登记"></label></template>
<template v-if="form.type === 'WORKFLOW'"><div class="notice-box span-2"><Icon name="Workflow" /><p>保存资源后前往流程画布编辑节点、变量、连线和运行配置。</p></div></template>
</div><div v-show="tab === 'basic' || tab === 'advanced'" class="form-grid"><WebSearchEditor v-if="webSearch" v-model="form.config" :readonly="readonly" :saving="saving" :json-only="tab === 'advanced'" class="span-2" @valid="jsonValidity.webSearch = $event" /></div><div v-show="tab === 'bindings'"><div class="notice-box"><Icon name="Link" /><p>配置中的模型、流程节点等依赖由后端自动维护。这里维护额外显式绑定；即使以后更换模型或删除节点，显式绑定仍会保留。独立查看、编辑和下载依赖仍需单独授权。</p></div><ResourceBinding v-for="item in bindingTypes" :key="item.value" :model-value="bindingValues(item.value).value" :title="item.label" :resource-type="item.value" :icon="item.icon" :resources="resources" :exclude-ids="excludedResourceIds" :disabled="readonly || saving || loading" :readonly="readonly" @update:model-value="bindingValues(item.value).value = $event" @resolved="rememberResources" /><ResourceBinding :model-value="unknownBindings" title="未解析的历史依赖" :options="unknownOptions" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @update:model-value="updateUnknownBindings" /></div><div v-show="tab === 'advanced'"><p v-for="error in parameterErrors" :key="error" class="text-danger">{{ error }}</p><JsonEditor v-if="!webSearch" v-model="form.config" :rows="18" label="完整资源配置" @valid="jsonValidity.advanced = $event" /></div></fieldset><div class="editor-actions"><button type="button" class="button" :disabled="saving" @click="emit('cancel')">{{ readonly ? '关闭' : '取消' }}</button><button v-if="!readonly" class="button primary" :disabled="saving || loading || !validJson"><Icon name="Save" />{{ saving ? '保存中…' : '保存草稿' }}</button></div></form></template>

<style scoped>
.credential-row{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1fr) auto;align-items:end;gap:12px;min-width:0}
@media(max-width:640px){.credential-row{grid-template-columns:minmax(0,1fr)}.credential-row>.icon-button{justify-self:end}}
</style>
