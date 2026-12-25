<script setup lang="ts">
// 知识库专用表单优先展示业务字段，高级设置保留原配置与显式依赖，保存仍走资源接口。
import {computed, onMounted, reactive, ref} from 'vue'
import Icon from './Icon.vue'
import JsonEditor from './JsonEditor.vue'
import KnowledgeVectorCredential from './KnowledgeVectorCredential.vue'
import ResourceBinding from './ResourceBinding.vue'
import ResourcePicker from './ResourcePicker.vue'
import OrganizationPicker from './OrganizationPicker.vue'
import type {Json, Resource} from '../lib/types'
import {resourceTypes} from '../lib/types'
import {useEditorDraft} from '../lib/editorGuard'
import {api, report, resourceReferenceIds, resourcesByIds} from '../lib/api'
import {state} from '../lib/state'

const props = defineProps<{ resource?: Resource; readonly?: boolean; saving?: boolean }>()
const emit = defineEmits<{ save: [value: Json]; cancel: [] }>()
const form = reactive<Json>(props.resource ? JSON.parse(JSON.stringify(props.resource)) : {
  type: 'KNOWLEDGE',
  name: '',
  description: '',
  ownerOrgId: state.actor?.orgIds[0] || '',
  category: '',
  tags: [],
  emoji: '',
  versionNotes: '',
  config: {chunkStrategy: 'RECURSIVE', chunkSize: 1000, chunkOverlap: 150, vectorMode: 'DEFAULT'}, explicitBindings: [],
})
// Qdrant 地址由服务端配置；过滤旧配置，并在提交边界再次剔除高级 JSON 注入值。
delete form.config.qdrantUrl
form.explicitBindings ??= []
// 稳定的自身排除列表避免元数据回显触发候选目录重复刷新。
const excludedResourceIds = computed(() => form.id ? [String(form.id)] : [])
const resources = ref<Resource[]>([]), loading = ref(true), loadError = ref('')
const policyResources = ref<Resource[]>([]), policyLoading = ref(false), policyError = ref('')
const projectIds = ref<string[]>([]), projectLoading = ref(false), projectError = ref('')
const projectOptions = ref<{ code: string; name: string }[]>([])
const loadedProjectPolicy = ref('')
const jsonValidity = reactive<Record<string, boolean>>({})
const vectorValid = ref(true), vectorCredentialPending = ref(false), vectorCredentialSaving = ref(false)
// 缺省模型用空选项展示；仅用户主动选择时写回，避免编辑旧资源时无意补写配置。
const embeddingSelection = computed({ get: () => form.config.embeddingModelId ?? '', set: (value: string) => { form.config.embeddingModelId = value } })
const rerankSelection = computed({ get: () => form.config.rerankModelId ?? '', set: (value: string) => { form.config.rerankModelId = value } })
const policyResourceSelection = computed({
  get: () => form.config.policyResourceId ?? '',
  set: (value: string) => {
    if (!value) {
      delete form.config.policyResourceId;
      delete form.config.policyType;
      delete form.config.projectId
      projectIds.value = [];
      projectOptions.value = [];
      loadedProjectPolicy.value = '';
      return
    }
    const selected = policyResources.value.find(item => item.id === value) || resources.value.find(item => item.id === value)
    form.config.policyResourceId = value
    form.config.policyType = selected?.policyType || form.config.policyType || ''
    if (form.config.policyType !== 'INVESTMENT_PROJECT_V1') {
      delete form.config.projectId;
      projectIds.value = [];
      projectOptions.value = [];
      loadedProjectPolicy.value = ''
    } else void loadProjects(value)
  },
})
const policyType = computed(() => String(form.config.policyType || ''))
const policyResource = computed(() => policyResources.value.find(item => item.id === policyResourceSelection.value) || resources.value.find(item => item.id === policyResourceSelection.value))
const projectChoices = computed(() => {
  const names = new Map(projectOptions.value.map(item => [item.code, item.name]))
  return projectIds.value.map(code => ({code, name: names.get(code) || code}))
})
// 旧资源缺失或空白策略按 General 展示，但只在用户选择时写入完整配置。
const chunkStrategySelection = computed({
  get: () => form.config.chunkStrategy == null || (typeof form.config.chunkStrategy === 'string' && !form.config.chunkStrategy.trim()) ? 'GENERAL' : form.config.chunkStrategy,
  set: (value: string) => {
    form.config.chunkStrategy = value
  },
})
const chunkSizeSelection = computed({
  get: () => form.config.chunkSize == null ? 1000 : form.config.chunkSize,
  set: (value: number) => {
    form.config.chunkSize = value
  },
})
const chunkOverlapSelection = computed({
  get: () => form.config.chunkOverlap == null ? 150 : form.config.chunkOverlap,
  set: (value: number) => {
    form.config.chunkOverlap = value
  },
})
// 父块缺省仅供界面展示；只有用户显式编辑时才写入配置。
const parentChunkSizeSelection = computed({
  get: () => form.config.parentChunkSize == null ? 4000 : form.config.parentChunkSize,
  set: (value: number) => {
    form.config.parentChunkSize = value
  },
})
const chunkingErrors = computed(() => {
  const errors: string[] = []
  const size = chunkSizeSelection.value, overlap = chunkOverlapSelection.value
  const strategy = chunkStrategySelection.value
  if (!['GENERAL', 'RECURSIVE', 'HEADING', 'PARENT_CHILD'].includes(strategy)) errors.push(`不支持的分块策略：${strategy}`)
  if (!Number.isInteger(size) || size < 64 || size > 16000) errors.push('切片长度必须是 64 到 16000 之间的整数。')
  if (!Number.isInteger(overlap) || overlap < 0 || overlap > 15999) errors.push(strategy === 'HEADING'
      ? '章节策略不使用字符重叠；保留的重叠参数必须是 0 到 15999 之间的整数，请切换策略调整。'
      : '切片重叠长度必须是 0 到 15999 之间的整数。')
  else if (strategy !== 'HEADING' && Number.isInteger(size) && overlap >= size) errors.push('固定长度和递归策略的重叠长度必须小于切片长度。')
  const parentSize = parentChunkSizeSelection.value
  const explicitParentSize = form.config.parentChunkSize
  if (Object.hasOwn(form.config, 'parentChunkSize') && explicitParentSize != null && (!Number.isInteger(explicitParentSize) || explicitParentSize < 64 || explicitParentSize > 16000)) errors.push('父块长度必须是 64 到 16000 之间的整数。')
  if (strategy === 'PARENT_CHILD' && (!Number.isInteger(parentSize) || parentSize < 64 || parentSize > 16000 || parentSize <= size)) errors.push('父块长度必须大于子块长度。')
  return errors
})
const bindingTypes = resourceTypes.filter(item => !['AGENT', 'HTTP_REQUEST'].includes(item.value))
const bindingValues = (type: string) => computed<string[]>({
  get: () => form.explicitBindings.filter((id: string) => resources.value.find(item => item.id === id)?.type === type),
  set: ids => {
    // 同类型依赖独立更新，保留其他类型和未解析的历史 ID。
    const retained = form.explicitBindings.filter((id: string) => resources.value.find(item => item.id === id)?.type !== type)
    form.explicitBindings = [...retained, ...ids.filter(id => !retained.includes(id))]
  },
})
const unknownBindings = computed(() => form.explicitBindings.filter((id: string) => !resources.value.some(item => item.id === id)))
const unknownOptions = computed(() => unknownBindings.value.map((id: string) => ({ id, name: `已有依赖 · ${id}`, description: '未在当前目录中解析的历史引用' })))
const tagsText = computed({ get: () => (form.tags || []).join(', '), set: (value: string) => { form.tags = [...new Set(value.split(/[,，]/).map(item => item.trim()).filter(Boolean))] } })

function hasPlainVectorCredential(value: unknown): boolean {
  if (Array.isArray(value)) return value.some(hasPlainVectorCredential)
  if (!value || typeof value !== 'object') return false
  const credentialFields = ['apikey', 'vectorapikey', 'password', 'token', 'secret', 'authorization', 'cookie']
  const hasValue = (nested: unknown): boolean => nested != null && (typeof nested !== 'string' || !!nested.trim())
  return Object.entries(value).some(([key, nested]) => {
    const normalizedKey = key.replace(/_/g, '').toLowerCase()
    return (credentialFields.includes(normalizedKey) && hasValue(nested)) || hasPlainVectorCredential(nested)
  })
}

const vectorJsonCredentialError = computed(() => hasPlainVectorCredential(form.config))
const policyValid = computed(() => {
  if (!policyResourceSelection.value || policyType.value !== 'INVESTMENT_PROJECT_V1') return true
  if (props.resource) return !!String(form.config.projectId || '').trim()
  return !projectLoading.value && !projectError.value && !!String(form.config.projectId || '').trim() && projectIds.value.includes(String(form.config.projectId))
})
const validJson = computed(() => Object.values(jsonValidity).every(Boolean) && (form.tags || []).length <= 5 && chunkingErrors.value.length === 0 && vectorValid.value && !vectorCredentialPending.value && !vectorJsonCredentialError.value && policyValid.value)

// 初始化只解析旧依赖；嵌入与重排候选由服务端按能力和权限分页。
async function loadOptions() {
  loading.value = true; loadError.value = ''
  try {
    resources.value = await resourcesByIds(resourceReferenceIds(form))
  } catch (cause) { loadError.value = (cause as Error).message; report(cause) } finally { loading.value = false }
}

async function loadPolicies() {
  policyLoading.value = true;
  policyError.value = ''
  try {
    policyResources.value = await api<Resource[]>('/knowledge-policies')
    const selected = policyResources.value.find(item => item.id === policyResourceSelection.value)
    if (selected && !form.config.policyType) form.config.policyType = selected.policyType
    if (policyType.value === 'INVESTMENT_PROJECT_V1' && policyResourceSelection.value && !props.resource) void loadProjects(policyResourceSelection.value)
  } catch (cause) {
    policyError.value = (cause as Error).message;
    report(cause)
  } finally {
    policyLoading.value = false
  }
}

async function loadProjects(policyId: string) {
  if (props.resource || loadedProjectPolicy.value === policyId || projectLoading.value) return
  projectLoading.value = true;
  projectError.value = ''
  try {
    const result = await api<{
      projectIds: string[];
      projects?: { code: string; name: string }[]
    }>(`/knowledge-policies/projects?policyResourceId=${encodeURIComponent(policyId)}`)
    projectIds.value = result.projectIds || []
    projectOptions.value = (result.projects || []).filter(item => item && item.code && item.name)
    loadedProjectPolicy.value = policyId
  } catch (cause) {
    projectError.value = (cause as Error).message;
    projectIds.value = [];
    projectOptions.value = [];
    report(cause)
  } finally {
    projectLoading.value = false
  }
}

onMounted(() => {
  void Promise.allSettled([loadOptions(), loadPolicies()])
})
/** 将分页候选返回项并入元数据缓存，保证已选依赖可回显。 */
function rememberResources(items: Resource[]) {
  const byId = new Map(resources.value.map(item => [item.id, item]))
  for (const item of items) byId.set(item.id, { ...byId.get(item.id), ...item })
  resources.value = [...byId.values()]
}
/** 移除未知依赖时保留已识别的资源引用。 */
function updateUnknownBindings(ids: string[]) {
  const known = form.explicitBindings.filter((id: string) => resources.value.some(item => item.id === id))
  form.explicitBindings = [...known, ...ids]
}

// 旧资源的 General 与缺省长度仅用于展示；未显式调整时保留原配置字段形态。
function submit() {
  if (props.saving || vectorCredentialSaving.value || !validJson.value) return
  const config = { ...form.config }
  delete config.qdrantUrl
  if (!config.policyResourceId) {
    delete config.policyResourceId;
    delete config.policyType;
    delete config.projectId
  }
  emit('save', { type: 'KNOWLEDGE', name: form.name, description: form.description, ownerOrgId: form.ownerOrgId,
    category: form.category || '', tags: form.tags || [], emoji: form.emoji || '', versionNotes: form.versionNotes || '',
    config, explicitBindings: form.explicitBindings, ...(form.recordVersion ? { recordVersion: form.recordVersion } : {}) })
}
// 表单快照与无效 JSON 都参与关闭保护，浏览候选与切换标签不算修改。
useEditorDraft(() => form, {
  readonly: () => !!props.readonly,
  invalid: () => Object.values(jsonValidity).some(value => !value) || vectorCredentialPending.value,
  busy: () => !!props.saving || vectorCredentialSaving.value
})
</script>

<template>
  <form class="knowledge-editor" @submit.prevent="submit">
    <div v-if="loadError" class="notice-box"><p>{{ loadError }}</p><button type="button" class="text-button" @click="loadOptions">重新加载</button></div>
    <fieldset :disabled="readonly || saving || vectorCredentialSaving" class="knowledge-fields">
      <section class="knowledge-basic-fields">
        <label class="field"><span>知识库名称 <b>*</b></span><input v-model="form.name" autofocus required maxlength="160" placeholder="为知识库起一个清晰的名称"></label>
        <div class="knowledge-model-row">
          <ResourcePicker v-model="embeddingSelection" title="嵌入模型" resource-type="MODEL" capability="EMBEDDING" actions="USE,VIEW,EDIT,PUBLISH,ASSIGN" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" />
          <label class="field"><span>分块策略</span>
            <UiSelect v-model="chunkStrategySelection" aria-label="分块策略">
              <option v-if="!['GENERAL', 'RECURSIVE', 'HEADING', 'PARENT_CHILD'].includes(chunkStrategySelection)"
                      :value="chunkStrategySelection" disabled>未知策略（不支持保存）
              </option>
              <option value="GENERAL">固定长度（General）</option>
              <option value="RECURSIVE">递归文本（Recursive）</option>
              <option value="HEADING">章节结构（Heading）</option>
              <option value="PARENT_CHILD">父子分块</option>
            </UiSelect>
            <small v-if="chunkStrategySelection === 'GENERAL'">按固定字符窗口切分文本。</small>
            <small v-else-if="chunkStrategySelection === 'RECURSIVE'">优先按段落和句子切分，超长内容再细分。</small>
            <small
                v-else-if="chunkStrategySelection === 'HEADING'">按标题层级分节，超长章节再细分；无标题时退回递归切分，章节间不重叠。</small>
            <small v-else-if="chunkStrategySelection === 'PARENT_CHILD'">子块用于检索，命中后返回父块。</small>
            <small v-else class="text-danger">当前配置使用了不支持的分块策略，选择有效策略后才能保存。</small>
          </label>
        </div>
        <label class="field"><span>知识权限策略</span>
          <UiSelect v-if="!readonly && !resource" v-model="policyResourceSelection"
                    :disabled="policyLoading || saving || !!policyError || !policyResources.length">
            <option value="">不启用业务策略</option>
            <option v-for="item in policyResources" :key="item.id" :value="item.id">{{ item.name }} · {{
                item.policyType
              }}
            </option>
          </UiSelect>
          <span v-else class="readonly-value">{{ policyResource?.name || form.config.policyResourceId }} · {{
              policyType
            }}</span>
          <small v-if="policyError" class="text-danger">策略资源加载失败：{{ policyError }}</small>
          <small v-else-if="policyLoading">正在加载当前账号可用的策略资源…</small>
          <small v-else-if="!policyResources.length && !form.config.policyResourceId">当前账号暂无已授权的已发布策略资源；如需使用投资项目策略，请联系平台管理员预置策略资源并授予“使用”权限。</small>
          <small v-else>仅能选择当前账号有“使用”权限的已发布策略资源；创建后策略和项目归属只读。</small>
        </label>
        <label v-if="policyType === 'INVESTMENT_PROJECT_V1'" class="field"><span>绑定投资项目 <b>*</b></span>
          <UiSelect v-if="!readonly && !resource" v-model="form.config.projectId" :disabled="projectLoading || saving">
            <option value="">请选择项目</option>
            <option v-for="project in projectChoices" :key="project.code" :value="project.code">{{ project.name }} ·
              {{ project.code }}
            </option>
          </UiSelect>
          <span v-else class="readonly-value">{{ form.config.projectId || '未绑定' }}</span>
          <small v-if="projectLoading">正在查询当前用户可用项目…</small>
          <small v-else-if="projectError" class="text-danger">项目权限查询失败：{{ projectError }}</small>
          <small v-else-if="!projectIds.length && !resource">当前策略没有可绑定的项目，或当前用户暂无项目权限。</small>
        </label>
        <label class="field"><span>知识库描述</span><small>描述包含的内容、适用任务和使用限制。</small><textarea v-model="form.description" rows="4" placeholder="说明这个知识库包含哪些资料，适合解决什么问题"></textarea></label>
      </section>
      <details class="knowledge-advanced">
        <summary><Icon name="Settings2" :size="16" /><span>高级设置</span><small>组织、检索与分块参数</small></summary>
        <div class="knowledge-advanced-body">
          <div class="form-grid">
            <div class="field"><span>维护组织 <b>*</b></span>
              <OrganizationPicker v-model="form.ownerOrgId" :disabled="readonly || saving" label="维护组织" required/>
            </div>
            <ResourcePicker v-model="rerankSelection" title="重排模型" resource-type="MODEL" capability="RERANK" actions="USE,VIEW,EDIT,PUBLISH,ASSIGN" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" />
            <label v-if="chunkStrategySelection === 'PARENT_CHILD'" class="field"><span>父块长度（字符）</span><input
                v-model.number="parentChunkSizeSelection" aria-label="父块长度（字符）" max="16000" min="64" step="1"
                type="number"><small>父块长度必须大于子块长度。</small></label>
            <label class="field"><span>{{
                chunkStrategySelection === 'PARENT_CHILD' ? '子块长度（字符）' : '切片长度（字符）'
              }}</span><input v-model.number="chunkSizeSelection" :aria-label="chunkStrategySelection === 'PARENT_CHILD' ? '子块长度（字符）' : '切片长度'" max="16000" min="64" step="1"
                              type="number"></label>
            <label v-if="chunkStrategySelection !== 'HEADING'" class="field"><span>{{
                chunkStrategySelection === 'PARENT_CHILD' ? '子块重叠（字符）' : '切片重叠长度（字符）'
              }}</span><input v-model.number="chunkOverlapSelection" :aria-label="chunkStrategySelection === 'PARENT_CHILD' ? '子块重叠（字符）' : '切片重叠长度'" :max="Math.min(15999, Number(chunkSizeSelection) - 1)"
                              min="0" step="1"
                              type="number"><small>{{
                chunkStrategySelection === 'PARENT_CHILD' ? '重叠长度须小于子块长度。' : '重叠长度须小于切片长度。'
              }}</small></label>
            <p v-else class="hint span-2">
              章节策略不使用字符重叠。保留的重叠参数不参与章节切分，切换回其他策略时仍会显示。</p>
            <p v-if="chunkingErrors.length" class="text-danger span-2" role="alert">{{ chunkingErrors.join(' ') }}</p>
            <p class="hint span-2">修改分块策略或长度后，已有文档需要重新构建索引后生效。</p>
            <KnowledgeVectorCredential
                :credential-ref="form.config.vectorCredentialRef"
                :credential-ref-present="Object.hasOwn(form.config, 'vectorCredentialRef')"
                :mode="form.config.vectorMode"
                :readonly="readonly"
                :resource-id="form.id ? String(form.id) : undefined"
                :saving="saving"
                :type="form.config.vectorType"
                :type-present="Object.hasOwn(form.config, 'vectorType')"
                :url="form.config.vectorUrl"
                :url-present="Object.hasOwn(form.config, 'vectorUrl')"
                class="span-2"
                @mode="form.config.vectorMode = $event"
                @pending="vectorCredentialPending = $event"
                @type="form.config.vectorType = $event"
                @url="form.config.vectorUrl = $event"
                @valid="vectorValid = $event"
                @credential-ref="form.config.vectorCredentialRef = $event"
                @credential-busy="vectorCredentialSaving = $event"
            />
            <p v-if="vectorJsonCredentialError" class="text-danger span-2" role="alert">完整配置不能包含 apiKey 或
              secret 明文，请移除后改用密钥保存。</p>
            <label class="field"><span>分类</span><input v-model="form.category" placeholder="例如：项目资料"></label>
            <label class="field"><span>Emoji 图标</span><input v-model="form.emoji" placeholder="例如：📚"></label>
            <label class="field span-2"><span>标签（最多 5 个）</span><input v-model="tagsText" placeholder="用逗号分隔"><small v-if="(form.tags || []).length > 5" class="text-danger">最多填写 5 个标签</small></label>
            <label class="field span-2"><span>版本说明</span><textarea v-model="form.versionNotes" rows="2"></textarea></label>
          </div>
          <details class="knowledge-extra"><summary>额外绑定依赖</summary><ResourceBinding v-for="item in bindingTypes" :key="item.value" :model-value="bindingValues(item.value).value" :title="item.label" :resource-type="item.value" :icon="item.icon" :resources="resources" :exclude-ids="excludedResourceIds" :disabled="readonly || saving || loading" :readonly="readonly" @update:model-value="bindingValues(item.value).value = $event" @resolved="rememberResources" /><ResourceBinding :model-value="unknownBindings" title="未解析的历史依赖" :options="unknownOptions" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @update:model-value="updateUnknownBindings" /></details>
          <details class="knowledge-extra"><summary>完整配置</summary><JsonEditor v-model="form.config" :rows="12" label="知识库完整配置" @valid="jsonValidity.config = $event" /></details>
        </div>
      </details>
    </fieldset>
    <div class="knowledge-editor-actions"><span v-if="loading" class="text-muted">正在加载可选资源…</span>
      <button :disabled="saving || vectorCredentialSaving" class="button" type="button"
              @click="!saving && !vectorCredentialSaving && emit('cancel')">{{ readonly ? '关闭' : '取消' }}
      </button>
      <button v-if="!readonly" :disabled="saving || vectorCredentialSaving || !validJson" class="button primary">
        {{ saving ? '保存中…' : resource ? '保存配置' : '创建知识库' }}
      </button>
    </div>
  </form>
</template>

<style scoped>
.knowledge-editor {
  --primary: #147d91;
  --primary-soft: #eef7f8
}

.knowledge-fields {
  border: 0;
  padding: 0;
  margin: 0;
  min-width: 0
}

.knowledge-basic-fields {
  padding: 20px;
  background: #f8fafb;
  border: 1px solid #e9edef;
  border-radius: 9px;
  display: grid;
  gap: 20px
}

.knowledge-editor .field {
  margin: 0;
  gap: 7px
}

.knowledge-editor .field > span {
  color: #3d4b50;
  font-size: 12px;
  font-weight: 600
}

.knowledge-editor .field b {
  color: #db6666
}

.knowledge-editor .field small {
  font-size: 11px;
  line-height: 1.7;
  color: #99a2a6
}

.knowledge-editor input, .knowledge-editor select, .knowledge-editor textarea {
  font-size: 12px;
  background: white;
  border-color: #dce3e6;
  border-radius: 7px;
  min-width: 0
}

.knowledge-editor input:focus, .knowledge-editor select:focus, .knowledge-editor textarea:focus {
  border-color: #72abb5;
  box-shadow: 0 0 0 3px #147d9110
}

.knowledge-editor textarea {
  line-height: 1.8;
  resize: vertical
}

.knowledge-model-row {
  display: grid;
  grid-template-columns:1fr 1fr;
  gap: 18px
}

.readonly-value {
  display: block;
  min-height: 34px;
  padding: 9px 11px;
  background: #f3f6f7;
  border: 1px solid #e0e7e9;
  border-radius: 7px;
  color: #5f7178;
  font-size: 12px;
  word-break: break-all
}

.knowledge-advanced {
  border: 1px solid #e9edef;
  border-radius: 8px;
  margin-top: 16px
}

.knowledge-advanced > summary {
  display: flex;
  gap: 9px;
  align-items: center;
  padding: 13px 16px;
  cursor: pointer;
  color: #66777d;
  font-size: 12px;
  list-style: none
}

.knowledge-advanced > summary small {
  margin-left: auto;
  color: #a0aaae;
  font-size: 10px
}

.knowledge-advanced[open] > summary {
  border-bottom: 1px solid #edf0f2
}

.knowledge-advanced-body {
  padding: 18px
}

.knowledge-extra {
  margin-top: 18px;
  font-size: 12px
}

.knowledge-extra > summary {
  cursor: pointer;
  color: #71828a;
  padding: 7px 0
}

.knowledge-extra :deep(.field) {
  margin-top: 12px
}

.knowledge-bindings {
  max-height: 220px;
  overflow: auto;
  display: grid;
  gap: 8px;
  padding-top: 12px
}

.knowledge-bindings label {
  display: flex;
  align-items: center;
  gap: 9px;
  font-size: 11px
}

.knowledge-bindings label small {
  margin-left: auto;
  color: #a0aaae
}

.knowledge-editor-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  padding-top: 20px
}

.knowledge-editor-actions > span {
  margin-right: auto;
  font-size: 11px
}

.knowledge-editor .button.primary {
  background: #147d91;
  border-color: #147d91
}

.knowledge-editor .button.primary:hover {
  background: #116b7d
}

@media (max-width: 600px) {
  .knowledge-basic-fields {
    padding: 16px
  }

  .knowledge-model-row {
    grid-template-columns:1fr;
    gap: 18px
  }

  .knowledge-advanced > summary small {
    display: none
  }

  .knowledge-advanced-body {
    padding: 14px
  }
}

:global(:root[data-theme="dark"] .knowledge-editor .knowledge-basic-fields) {
  background: var(--soft);
  border-color: var(--border)
}

:global(:root[data-theme="dark"] .knowledge-editor .field>span) {
  color: var(--text)
}

:global(:root[data-theme="dark"] .knowledge-editor input), :global(:root[data-theme="dark"] .knowledge-editor select), :global(:root[data-theme="dark"] .knowledge-editor textarea) {
  background: var(--surface);
  border-color: var(--border);
  color: var(--text)
}
</style>
