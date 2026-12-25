<script lang="ts">
/** 解析导入预览，仅保留受支持配置；任何未支持或敏感字段都列为阻塞项，绝不静默丢弃。 */
export function previewMcpServers(text: string) {
  const root = JSON.parse(text)
  if (!root || typeof root !== 'object' || Array.isArray(root) || !root.mcpServers || typeof root.mcpServers !== 'object' || Array.isArray(root.mcpServers)) throw new Error('需要形如 {"mcpServers":{"服务标识":{...}}} 的 JSON 对象')
  const rootIssues = Object.keys(root).filter(key => key !== 'mcpServers').map(key => `根对象存在未支持字段 ${key}，请明确移除后再导入`)
  return Object.entries(root.mcpServers).map(([key, value]) => {
    const issues = [...rootIssues], config: Record<string, any> = { readOnly: true, timeoutSeconds: 30, allowedTools: [] }
    if (!value || typeof value !== 'object' || Array.isArray(value)) return { key, name: key, description: '', config, issues: [...issues, '服务配置必须为对象'] }
    const server = value as Record<string, any>
    const supported = ['name', 'description', 'type', 'transport', 'url', 'timeout', 'timeoutSeconds', 'scriptVersionId', 'arguments', 'headers', 'credentialRef', 'credentialPrefix', 'allowedTools', 'environmentRefs', 'identityMapping', 'protocolVersions', 'readOnly']
    for (const field of Object.keys(server)) if (!supported.includes(field)) issues.push(['command', 'args', 'env', 'cwd'].includes(field) ? `${field} 不能作为本机命令导入；Stdio 请改为已发布 scriptVersionId、arguments 和 environmentRefs 凭证引用` : `未支持字段 ${field}，请明确移除或转换后再导入`)
    if (server.type && server.transport && String(server.type).toUpperCase().replaceAll('-', '_') !== String(server.transport).toUpperCase().replaceAll('-', '_')) issues.push('type 与 transport 同时填写且不一致，请保留一种协议声明')
    const transport = String(server.transport || server.type || (server.scriptVersionId || server.command ? 'STDIO' : 'STREAMABLE_HTTP')).toUpperCase().replaceAll('-', '_')
    config.transport = ({ HTTP: 'STREAMABLE_HTTP', STREAMABLE_HTTP: 'STREAMABLE_HTTP', SSE: 'SSE', STDIO: 'STDIO' } as Record<string, string>)[transport]
    if (!config.transport) issues.push('仅支持 HTTP / Streamable HTTP、SSE 或受控 Stdio')
    for (const field of ['url', 'scriptVersionId', 'arguments', 'headers', 'credentialRef', 'credentialPrefix', 'allowedTools', 'environmentRefs', 'identityMapping', 'protocolVersions']) if (server[field] !== undefined) config[field] = server[field]
    if (server.timeout !== undefined && server.timeoutSeconds !== undefined && server.timeout !== server.timeoutSeconds) issues.push('timeout 与 timeoutSeconds 不一致，请保留一个秒数配置')
    config.timeoutSeconds = server.timeoutSeconds ?? server.timeout ?? 30
    if (!Number.isInteger(config.timeoutSeconds) || config.timeoutSeconds < 1 || config.timeoutSeconds > 600) issues.push('timeoutSeconds / timeout 必须是1至600之间的整数秒')
    if (server.readOnly !== undefined && server.readOnly !== true) issues.push('当前平台仅接入只读 MCP；readOnly 必须为 true')
    if (config.transport === 'STDIO') {
      if (!config.scriptVersionId || typeof config.scriptVersionId !== 'string') issues.push('Stdio 必须填写已发布固定脚本的 scriptVersionId')
      if (config.url || config.headers || config.credentialRef) issues.push('Stdio 不消费 url/headers/credentialRef，请使用 environmentRefs 引用凭证')
    } else {
      try { const url = new URL(config.url); if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.hash) throw new Error(); for (const field of url.searchParams.keys()) if (/(apikey|token|secret|password|authorization)/i.test(field.replaceAll(/[_-]/g, ''))) issues.push('url 查询参数可能包含明文凭证，请移除并使用 credentialRef') } catch { issues.push('HTTP/SSE 需要不含用户名、密码或片段的 HTTP(S) url') }
      for (const field of ['scriptVersionId', 'arguments', 'environmentRefs']) if (config[field] !== undefined) issues.push(`HTTP/SSE 不消费 ${field}，请明确移除`)
    }
    for (const field of ['arguments', 'allowedTools', 'protocolVersions']) if (config[field] !== undefined && (!Array.isArray(config[field]) || !config[field].every((item: unknown) => typeof item === 'string'))) issues.push(`${field} 必须为字符串数组`)
    for (const field of ['headers', 'environmentRefs', 'identityMapping']) if (config[field] !== undefined && (!config[field] || typeof config[field] !== 'object' || Array.isArray(config[field]))) issues.push(`${field} 必须为对象`)
    // 只报告字段路径，不在预览、通知或创建请求中回显明文凭证值。
    function inspectSecrets(value: unknown, path: string) {
      if (Array.isArray(value)) value.forEach((entry, index) => inspectSecrets(entry, `${path}[${index}]`))
      else if (value && typeof value === 'object') for (const [field, entry] of Object.entries(value)) { if (field === 'environmentRefs') continue; if (/(apikey|password|token|secret|authorization|cookie)$/i.test(field.replaceAll(/[_-]/g, '')) && entry !== null && String(entry).trim()) issues.push(`${path}.${field} 含明文凭证，请通过凭证入口保存并改用 credentialRef / environmentRefs`); inspectSecrets(entry, `${path}.${field}`) }
    }
    inspectSecrets(server, key)
    if (config.environmentRefs && typeof config.environmentRefs === 'object') for (const ref of Object.values(config.environmentRefs)) if (typeof ref !== 'string' || !/^DB:[A-Za-z0-9_.-]{1,120}$/.test(ref)) issues.push('environmentRefs 的每个值必须是 DB:名称 凭证引用')
    if (config.credentialRef !== undefined && (typeof config.credentialRef !== 'string' || (config.credentialRef && !/^DB:[A-Za-z0-9_.-]{1,120}$/.test(config.credentialRef)))) issues.push('credentialRef 必须是 DB:名称 凭证引用')
    // 阻塞项可能含秘密字段，预览只展示可导入项的安全配置。
    return { key, name: typeof server.name === 'string' ? server.name : key, description: typeof server.description === 'string' ? server.description : '', config: issues.length ? {} : config, issues }
  })
}
</script>
<script setup lang="ts">
// 仅批量创建可预览草稿；逐项返回服务端结果，不把部分成功当成整批成功。
import {computed, onBeforeUnmount, ref, watch} from 'vue'
import CredentialField from './CredentialField.vue'
import Icon from './Icon.vue'
import ResourcePicker from './ResourcePicker.vue'
import OrganizationPicker from './OrganizationPicker.vue'
import { useEditorDraft } from '../lib/editorGuard'
import { api, apiPage, report } from '../lib/api'
import type {Json, Resource} from '../lib/types'
const emit = defineEmits<{ imported: []; cancel: [] }>()
const source = ref('{\n  "mcpServers": {\n    "业务查询": {"type": "http", "url": "https://mcp.example/mcp"}\n  }\n}')
const ownerOrgId = ref(''), credentialRef = ref(''), environmentName = ref(''),
    parsed = ref<ReturnType<typeof previewMcpServers>>([]), error = ref(''), importing = ref(false),
    selected = ref<string[]>([]), results = ref<Json[]>([])
const previewed = ref('')
const stale = computed(() => !!previewed.value && previewed.value !== source.value)
const needsEnvironmentName = computed(() => !!credentialRef.value && parsed.value.some(entry => selected.value.includes(entry.key) && entry.config.transport === 'STDIO'))
const validEnvironmentName = computed(() => !needsEnvironmentName.value || /^[A-Za-z_][A-Za-z0-9_]*$/.test(environmentName.value))
// 脚本候选只在选择器打开后按VIEW和发布状态分页；版本只解析主动选中的单个脚本。
const scriptResources = ref<Resource[]>([]), selectedScriptId = ref(''), selectedScriptVersion = ref(''), scriptLoading = ref(false), scriptError = ref('')
let scriptRequest = 0
/** 合并当前页脚本元数据，所选脚本翻页后继续回显。 */
function rememberScripts(items: Resource[]) {
  const byId = new Map(scriptResources.value.map(item => [item.id, item]))
  for (const item of items) byId.set(item.id, item)
  scriptResources.value = [...byId.values()]
}
watch(selectedScriptId, async id => {
  const request = ++scriptRequest
  selectedScriptVersion.value = ''; scriptError.value = ''; scriptLoading.value = false
  const script = scriptResources.value.find(item => item.id === id)
  if (!script || !script.actions.includes('VIEW') || script.publishedVersion < 1) return
  scriptLoading.value = true
  try {
    // 发布历史按版本降序，读取最新一条并核对目录版本；不把草稿scriptVersionId当发布版本。
    const snapshots = await apiPage<Json>(`/resources/${encodeURIComponent(id)}/versions`, { page: 1, pageSize: 1 })
    if (request !== scriptRequest) return
    const published = snapshots.items.find(item => item.publishedVersion === script.publishedVersion)
    if (!published?.config?.scriptVersionId) throw new Error('所选脚本发布版本已变化或缺少固定版本，请重新选择')
    selectedScriptVersion.value = published.config.scriptVersionId
  } catch (cause) { if (request === scriptRequest) scriptError.value = (cause as Error).message }
  finally { if (request === scriptRequest) scriptLoading.value = false }
})
onBeforeUnmount(() => { ++scriptRequest })
function preview() { error.value = ''; results.value = []; try { parsed.value = previewMcpServers(source.value); selected.value = parsed.value.filter(item => !item.issues.length).map(item => item.key); previewed.value = source.value; if (!parsed.value.length) error.value = 'mcpServers 不能为空' } catch (cause) { parsed.value = []; error.value = cause instanceof Error ? cause.message : 'JSON 格式无效' } }
async function importDrafts() {
  if (stale.value || !selected.value.length || !ownerOrgId.value || !validEnvironmentName.value) return
  // 成功只确认本次提交的快照，等待响应期间修改的凭证引用仍算未保存。
  const submitted = { source: source.value, ownerOrgId: ownerOrgId.value, credentialRef: credentialRef.value, environmentName: environmentName.value }
  importing.value = true; results.value = []
  try {
    for (const entry of parsed.value.filter(item => selected.value.includes(item.key) && !item.issues.length)) {
      try {
        const config = { ...entry.config }; if (credentialRef.value) { if (config.transport === 'STDIO') config.environmentRefs = { ...(config.environmentRefs || {}), [environmentName.value]: credentialRef.value }; else config.credentialRef = credentialRef.value }
        const created = await api('/resources', 'POST', { type: 'MCP', name: entry.name, description: entry.description || '', ownerOrgId: ownerOrgId.value, config, bindings: [] })
        results.value.push({ key: entry.key, id: created.id, status: 'DRAFT' }); selected.value = selected.value.filter(key => key !== entry.key)
      } catch (cause) { results.value.push({ key: entry.key, status: 'FAILED' }); report(cause) }
    }
    if (results.value.some(item => item.status === 'DRAFT')) { if (!selected.value.length && results.value.every(item => item.status === 'DRAFT')) draftGuard.reset(submitted); emit('imported') }
  } finally { importing.value = false }
}
// 原始文本也进入快照，无效 JSON 与尚未导入的内容不会静默丢失。
const draftGuard = useEditorDraft(() => ({ source: source.value, ownerOrgId: ownerOrgId.value, credentialRef: credentialRef.value, environmentName: environmentName.value }), { busy: () => importing.value })
</script>
<template>
  <div>
    <div class="notice-box">
      <Icon name="Info"/>
      <p>粘贴 mcpServers
        JSON，先预览再创建草稿。不会启动连接或自动发布。未知字段、命令、环境变量原文与明文凭证会阻止对应项导入；请明确转换后重试。</p>
    </div>
    <label class="field"><span>mcpServers JSON</span><textarea v-model="source" :disabled="importing" class="code-input"
                                                               rows="10"
                                                               spellcheck="false"></textarea></label>
    <details class="record-details">
      <summary>查找可引用的当前已发布固定脚本版本</summary>
      <ResourcePicker v-model="selectedScriptId" :disabled="importing" :resources="scriptResources" actions="VIEW"
                      resource-type="SCRIPT" status="PUBLISHED" title="固定脚本"
                      @resolved="rememberScripts"/>
      <p v-if="scriptLoading" class="hint">正在读取所选脚本的发布版本…</p>
      <p v-else-if="scriptError" class="text-danger" role="alert">{{ scriptError }}</p>
      <p v-else-if="selectedScriptVersion">scriptVersionId：<code>{{ selectedScriptVersion }}</code></p></details>
    <p class="hint">受控 Stdio 使用 scriptVersionId 和 arguments；环境凭证使用 environmentRefs: {"变量名":"DB:凭证名"}。不接受
      command、args、env、cwd。HTTP 的 timeout 按秒解释。</p>
    <button :disabled="importing" class="button" type="button" @click="preview">校验并预览</button>
    <p v-if="error" class="text-danger">{{ error }}</p>
    <p v-if="stale" class="text-danger">JSON 已修改，请重新预览后导入。</p>
    <article v-for="entry in parsed" :key="entry.key" class="panel mt"><label class="check-chip"><input
        v-model="selected" :disabled="!!entry.issues.length || importing" :value="entry.key"
        type="checkbox">{{ entry.name }} · {{ entry.key }}</label>
      <ul v-if="entry.issues.length" class="text-danger">
        <li v-for="issue in entry.issues" :key="issue">{{ issue }}</li>
      </ul>
      <pre v-else>{{ JSON.stringify(entry.config, null, 2) }}</pre>
    </article>
    <div class="field mt"><span>维护组织</span>
      <OrganizationPicker v-model="ownerOrgId" :disabled="importing" label="维护组织" required/>
    </div>
    <label class="field"><span>统一凭证引用（可选；HTTP/SSE为鉴权头，Stdio为下方环境变量）</span>
      <CredentialField v-model="credentialRef"/>
    </label><label v-if="needsEnvironmentName" class="field"><span>Stdio 环境变量名</span><input
      v-model="environmentName" placeholder="例如：API_TOKEN"><small v-if="!validEnvironmentName" class="text-danger">为选中的Stdio配置有效环境变量名，凭证将以environmentRefs引用保存。</small></label>
    <p v-for="result in results" :key="result.key" :class="result.status === 'FAILED' ? 'text-danger' : 'hint'">
      {{ result.key }}：{{
        result.status === 'DRAFT' ? `草稿已创建 · ${result.id}` : '创建失败，请查看错误并重试此项'
      }}</p>
    <div class="editor-actions">
      <button :disabled="importing" class="button" type="button" @click="emit('cancel')">关闭</button>
      <button :disabled="importing || stale || !selected.length || !ownerOrgId || !validEnvironmentName"
              class="button primary"
              @click="importDrafts">{{ importing ? '创建中…' : `创建 ${selected.length} 个草稿` }}
      </button>
    </div>
  </div>
</template>
