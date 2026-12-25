<script setup lang="ts">
// 智能体独立配置模型、能力与协作智能体；候选权限直接复用服务端 actions。
import {computed, onMounted, reactive, ref} from 'vue'
import Icon from './Icon.vue'
import AgentAvatar from './AgentAvatar.vue'
import JsonEditor from './JsonEditor.vue'
import ResourceBinding from './ResourceBinding.vue'
import ResourcePicker from './ResourcePicker.vue'
import OrganizationPicker from './OrganizationPicker.vue'
import {useEditorDraft} from '../lib/editorGuard'
import {api, ApiError, report, resourceReferenceIds, resourcesByIds, upload} from '../lib/api'
import type {Json, Resource} from '../lib/types'
import {can, resourceTypes} from '../lib/types'
import {isWebSearch} from '../lib/webSearch'
import {state, toast} from '../lib/state'

const props = defineProps<{ resource?: Resource; readonly?: boolean; saving?: boolean }>()
const emit = defineEmits<{ save: [value: Json, activate: boolean]; cancel: [] }>()
const clone = <T,>(value: T): T => JSON.parse(JSON.stringify(value))
const form = reactive<Json>(props.resource ? clone(props.resource) : {
  type: 'AGENT',
  name: '',
  description: '',
  ownerOrgId: state.actor?.orgIds[0] || '',
  category: '',
  tags: [],
  emoji: '',
  versionNotes: '',
  explicitBindings: [],
  config: {
    avatarFileId: '',
    modelId: '',
    systemPrompt: '你是企业智能助手。依据已授权的资料与工具准确回答，明确区分事实、推断和未知。',
    maxSteps: 10,
    inputSchema: {},
    outputSchema: {},
    promptVariables: {},
    replyStyle: '',
    reasoningEffort: ''
  },
})
form.config ??= {};
form.explicitBindings ??= []
// 历史分类不再作为可编辑配置；保存时统一提交兼容值 MAIN。
delete form.config.agentRole
const resources = ref<Resource[]>([]), loading = ref(false), loadError = ref(''), tab = ref('basic')
const uploading = ref(false), uploadError = ref(''), preview = ref<string | undefined>()
const optimizing = ref(false), optimizationError = ref('')
// 稳定的自身排除列表避免元数据回显触发候选目录重复刷新。
const excludedResourceIds = computed(() => form.id ? [String(form.id)] : [])
const jsonValidity = reactive<Record<string, boolean>>({})
const groups = [ { type: 'KNOWLEDGE', label: '知识库', icon: 'Library' }, { type: 'SKILL', label: 'Skill / 业务技能', icon: 'Sparkles' }, { type: 'TOOL', label: '工具', icon: 'Wrench' }, { type: 'WEB_SEARCH', label: '联网搜索', icon: 'Search' }, { type: 'SCRIPT', label: '脚本', icon: 'FileCode2' }, { type: 'MCP', label: 'MCP', icon: 'Plug' } ]
const matchesBindingType = (resource: Resource | undefined, type: string) => type === 'WEB_SEARCH' ? isWebSearch(resource) : type === 'TOOL' ? resource?.type === 'TOOL' && !isWebSearch(resource) : resource?.type === type
const bindingTypes = [...new Set([...groups.map(group => group.type), 'AGENT', ...resourceTypes.map(item => item.value)])]
const groupValues = Object.fromEntries(bindingTypes.map(type => [type, computed<string[]>({
  get: () => form.explicitBindings.filter((id: string) => matchesBindingType(resources.value.find(item => item.id === id), type)),
  set: (selected: string[]) => {
    // 仅替换当前已识别类型的引用，未知 ID 和其他类型绑定保持原样。
    const retained = form.explicitBindings.filter((id: string) => !matchesBindingType(resources.value.find(item => item.id === id), type))
    form.explicitBindings = [...retained, ...selected.filter(id => !retained.includes(id))]
  },
})])) as Record<string, ReturnType<typeof computed<string[]>>>
const bindingGroups = (type: string) => groupValues[type]!
// 不可见或不在分组内的旧依赖仍保留引用，只有维护者主动移除时才更新。
const unknownBindings = computed<string[]>(() => form.explicitBindings.filter((id: string) => !resources.value.some(item => item.id === id)))
const advancedTypes = resourceTypes.filter(item => !['AGENT', 'HTTP_REQUEST', ...groups.map(group => group.type), 'TOOL'].includes(item.value))
const advancedBindings = (type: string) => bindingGroups(type).value
const unknownOptions = computed(() => unknownBindings.value.map(id => ({ id, name: `已有依赖 · ${id}`, description: '未在当前目录中解析的历史引用' })))
const tagsText = computed({ get: () => (form.tags || []).join(', '), set: (value: string) => { form.tags = [...new Set(value.split(/[,，]/).map(item => item.trim()).filter(Boolean))] } })
const valid = computed(() => !uploading.value && Object.values(jsonValidity).every(Boolean) && (form.tags || []).length <= 5)
// 只根据服务端返回的发布权限展示生效操作，保留单独保存草稿的选择。
const canActivate = computed(() => !!props.resource && can(props.resource, 'PUBLISH'))
const avatarResource = computed(() => ({ ...props.resource, name: form.name, emoji: form.emoji, type: 'AGENT' } as Resource))

/** 按现有引用回显名称，候选目录只在选择器打开时分页读取。 */
async function loadOptions() {
  loading.value = true; loadError.value = ''
  try {
    resources.value = await resourcesByIds(resourceReferenceIds(form), 'USE')
  } catch (cause) { loadError.value = (cause as Error).message; report(cause) } finally { loading.value = false }
}
onMounted(loadOptions)
/** 将分页候选的展示元数据并入缓存，确保编辑器能回显当前选择。 */
function rememberResources(items: Resource[]) {
  const byId = new Map(resources.value.map(item => [item.id, item]))
  for (const item of items) byId.set(item.id, item)
  resources.value = [...byId.values()]
}
/** 子组件按资源类型更新选择，保留未知历史 ID 与其他类型绑定。 */
function updateBindings(type: string, ids: string[]) { groupValues[type]!.value = ids }

/** 更新其他依赖或未知引用时，仍保留能力组和协作智能体的现有选择。 */
function updateOtherBindings(type: string, ids: string[]) { groupValues[type]!.value = ids }
function updateUnknownBindings(ids: string[]) {
  const known = form.explicitBindings.filter((id: string) => resources.value.some(item => item.id === id))
  form.explicitBindings = [...known, ...ids]
}

/** 复用文件上传；替换或移除只修改头像引用，不删除原始文件。 */
async function uploadAvatar(event: Event) {
  const field = event.target as HTMLInputElement, file = field.files?.[0]; field.value = ''
  if (!file || uploading.value) return
  uploadError.value = ''
  if (!['image/png', 'image/jpeg', 'image/gif', 'image/webp'].includes(file.type)) { uploadError.value = '请选择 PNG、JPEG、GIF 或 WebP 图片'; return }
  uploading.value = true
  try {
    const result = await upload(file)
    form.config.avatarFileId = result.id
    // 新文件只在当前维护表单预览，保存后的目录头像使用服务端 avatarUrl。
    preview.value = result.previewUrl || result.downloadUrl || `/api/files/${encodeURIComponent(result.id)}/preview`
  } catch (cause) { uploadError.value = (cause as Error).message; report(cause) } finally { uploading.value = false }
}
function removeAvatar() { form.config.avatarFileId = ''; preview.value = ''; uploadError.value = '' }

async function optimizePrompt() {
  if (optimizing.value || props.readonly || props.saving || !form.config.modelId || !valid.value) return
  optimizing.value = true;
  optimizationError.value = ''
  try {
    const result = await api<{ systemPrompt: string }>('/agents/optimize-prompt', 'POST', {agent: clone(form)})
    form.config.systemPrompt = result.systemPrompt
    toast('提示词已更新，尚未保存')
  } catch (cause) {
    const error = cause as Error
    optimizationError.value = error instanceof ApiError
        ? `${error.message} · ${error.code}${error.traceId ? ` · ${error.traceId}` : ''}`
        : error.message
  } finally {
    optimizing.value = false
  }
}

/** 带上乐观锁版本保存完整配置；activate仅表达用户选择的发布动作。 */
function submit(activate = false) {
  if (!valid.value || props.saving || props.readonly || optimizing.value) return
  emit('save', clone({ type: 'AGENT', name: form.name, description: form.description, ownerOrgId: form.ownerOrgId,
    category: form.category || '', tags: form.tags || [], emoji: form.emoji || '', versionNotes: form.versionNotes || '',
    ...(form.metadata !== undefined ? {metadata: form.metadata} : {}),
    config: {...form.config, agentRole: 'MAIN'},
    explicitBindings: form.explicitBindings,
    ...(form.recordVersion !== undefined ? { recordVersion: form.recordVersion } : {}) }), activate)
}
// 表单快照与无效 JSON 都参与关闭保护，浏览候选与切换标签不算修改。
useEditorDraft(() => form, {
  readonly: () => !!props.readonly,
  invalid: () => Object.values(jsonValidity).some(value => !value),
  busy: () => !!props.saving || uploading.value || optimizing.value
})
</script>

<template>
  <form class="agent-editor resource-form" @submit.prevent="submit(canActivate)">
    <p v-if="resource?.hasUnpublishedChanges && resource.publishedVersion > 0" class="notice-box warning" role="status">当前有未生效的修改，对话仍使用 v{{ resource.publishedVersion }}。选择“保存并生效”后，已有会话的下一条消息即可使用更新的能力。</p>
    <div class="tabs">
      <button
          v-for="item in [{ id: 'basic', label: '基础配置' }, { id: 'capabilities', label: '能力绑定' }, { id: 'collaboration', label: '协作智能体' }, { id: 'advanced', label: '高级配置' }]"
          :key="item.id" :class="{ active: tab === item.id }" type="button" @click="tab = item.id">{{ item.label }}
      </button>
    </div>
    <div v-if="loadError" class="notice-box" role="alert"><p>{{ loadError }}</p><button class="text-button" type="button" @click="loadOptions">重新加载</button></div>
    <fieldset :disabled="readonly || saving || optimizing">
      <div v-show="tab === 'basic'" class="form-grid">
        <div class="agent-avatar-field span-2"><span class="agent-editor-avatar"><AgentAvatar :resource="avatarResource" :preview-url="preview" :size="30" /></span><div><label class="button small"><Icon :name="uploading ? 'LoaderCircle' : 'Upload'" :class="{ spin: uploading }" :size="15" />{{ uploading ? '上传中…' : '上传头像' }}<input type="file" accept="image/png,image/jpeg,image/gif,image/webp" class="visually-hidden" :disabled="uploading" @change="uploadAvatar"></label><button v-if="form.config.avatarFileId || resource?.avatarUrl" class="text-button" type="button" :disabled="uploading" @click="removeAvatar">移除头像</button><small>PNG、JPEG、GIF、WebP</small><p v-if="uploadError" class="text-danger" role="alert">{{ uploadError }}</p></div></div>
        <label class="field"><span>智能体名称 <b>*</b></span><input v-model="form.name" required maxlength="160" placeholder="例如：项目分析助手"></label>
        <div class="field"><span>维护组织 <b>*</b></span>
          <OrganizationPicker v-model="form.ownerOrgId" :disabled="readonly || saving" label="维护组织" required/>
        </div>
        <ResourcePicker v-model="form.config.modelId" title="对话模型" resource-type="MODEL" capability="CHAT,VISION" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @resolved="rememberResources" />
        <label class="field span-2"><span>智能体说明</span><textarea v-model="form.description" rows="2" placeholder="介绍职责与适用任务"></textarea></label>
        <div class="field span-2 prompt-field">
          <div class="prompt-heading"><label for="agent-system-prompt">系统提示词</label>
            <button v-if="!readonly" :disabled="optimizing || saving || !form.config.modelId || !valid" :title="!form.config.modelId ? '请先选择对话模型' : !valid ? '请先修正配置' : '根据当前智能体配置优化系统提示词'"
                    class="button small"
                    type="button"
                    @click="optimizePrompt">
              <Icon :class="{ spin: optimizing }" :name="optimizing ? 'LoaderCircle' : 'Sparkles'" :size="15"/>
              {{ optimizing ? '优化中…' : '优化提示词' }}
            </button>
          </div>
          <textarea id="agent-system-prompt" v-model="form.config.systemPrompt" :aria-describedby="optimizationError ? 'agent-prompt-error' : undefined"
                    placeholder="定义职责、回答风格与协作规则"
                    rows="8"></textarea><small
            v-if="optimizationError" id="agent-prompt-error" class="text-danger" role="alert">{{
            optimizationError
          }}</small></div>
        <label class="field"><span>最大执行步数</span><input v-model.number="form.config.maxSteps" type="number" min="1" max="100"></label>
        <label class="field"><span>推理等级</span><UiSelect v-model="form.config.reasoningEffort"><option value="">沿用模型默认</option><option value="low">low</option><option value="medium">medium</option><option value="high">high</option></UiSelect></label>
        <label class="field span-2"><span>回复风格</span><input v-model="form.config.replyStyle" placeholder="例如：简洁，先给结论并说明依据"></label>
      </div>
      <div v-show="tab === 'capabilities'">
        <p class="hint">选择智能体可使用的能力；“保存并生效”后下一轮对话使用新绑定，正在执行的任务保留原版本。</p>
        <ResourceBinding v-for="group in groups" :key="group.type" :model-value="bindingGroups(group.type).value" :title="group.label" :resource-type="group.type === 'WEB_SEARCH' ? 'TOOL' : group.type" :tool-kind="group.type === 'WEB_SEARCH' ? 'WEB_SEARCH' : group.type === 'TOOL' ? '!WEB_SEARCH' : undefined" :icon="group.icon" :resources="resources" :exclude-ids="excludedResourceIds" :disabled="readonly || saving || loading" :readonly="readonly" @update:model-value="updateBindings(group.type, $event)" @resolved="rememberResources" />
      </div>
      <div v-show="tab === 'collaboration'">
        <div class="notice-box">
          <Icon name="Bot"/>
          <p>
            当前智能体可以将任务分派给这里配置的协作智能体。每个智能体都可独立使用，并使用自己的提示词、模型和已绑定能力完成任务。</p>
        </div>
        <ResourceBinding :disabled="readonly || saving || loading" :exclude-ids="excludedResourceIds" :model-value="bindingGroups('AGENT').value" :readonly="readonly"
                         :resources="resources" icon="Bot"
                         resource-type="AGENT" title="协作智能体"
                         @resolved="rememberResources" @update:model-value="updateBindings('AGENT', $event)"/>
      </div>
      <div v-show="tab === 'advanced'" class="form-grid">
        <label class="field"><span>分类</span><input v-model="form.category"></label><label class="field"><span>备用 Emoji</span><input v-model="form.emoji" placeholder="头像未设置时展示"></label>
        <label class="field span-2"><span>标签（最多 5 个）</span><input v-model="tagsText"><small v-if="(form.tags || []).length > 5" class="text-danger">最多填写 5 个标签</small></label>
        <label class="field span-2"><span>版本说明</span><textarea v-model="form.versionNotes" rows="2"></textarea></label>
        <div class="notice-box span-2"><Icon name="Info" /><p v-pre>提示词支持 {{input.field}}、{{field}} 和 {{input}}；实际输入会覆盖提示变量默认值。</p></div>
        <JsonEditor v-model="form.config.promptVariables" label="提示变量默认值" class="span-2" @valid="jsonValidity.promptVariables = $event" /><JsonEditor v-model="form.config.inputSchema" label="输入参数 Schema" class="span-2" @valid="jsonValidity.inputSchema = $event" /><JsonEditor v-model="form.config.outputSchema" label="输出 Schema" class="span-2" @valid="jsonValidity.outputSchema = $event" />
        <details class="span-2"><summary>其他依赖</summary><ResourceBinding v-for="item in advancedTypes" :key="item.value" :model-value="advancedBindings(item.value)" :title="item.label" :resource-type="item.value" :icon="item.icon" :resources="resources" :exclude-ids="excludedResourceIds" :disabled="readonly || saving || loading" :readonly="readonly" @update:model-value="updateOtherBindings(item.value, $event)" @resolved="rememberResources" /><ResourceBinding :model-value="unknownBindings" title="未解析的历史依赖" :options="unknownOptions" :resources="resources" :disabled="readonly || saving || loading" :readonly="readonly" @update:model-value="updateUnknownBindings" /></details>
        <details class="span-2"><summary>完整智能体配置</summary><JsonEditor v-model="form.config" label="完整配置" :rows="16" @valid="jsonValidity.config = $event" /></details>
      </div>
    </fieldset>
    <div class="editor-actions"><span v-if="loading" class="text-muted">正在加载可选资源…</span>
      <button :disabled="saving || optimizing" class="button" type="button" @click="emit('cancel')">
        {{ readonly ? '关闭' : '取消' }}
      </button>
      <button v-if="!readonly && canActivate" :disabled="saving || optimizing || !valid" class="button" type="button"
              @click="submit(false)">仅保存草稿
      </button>
      <button v-if="!readonly" :disabled="saving || optimizing || !valid" class="button primary" type="submit">
        <Icon :size="16" name="Save"/>
        {{
          saving ? '保存中…' : canActivate ? (resource?.publishedVersion ? '保存并生效' : '保存并发布') : '保存智能体草稿'
        }}
      </button>
    </div>
  </form>
</template>
<style scoped>
.agent-avatar-field{display:flex;align-items:center;gap:18px}.agent-editor-avatar{display:inline-flex;width:72px;height:72px;border-radius:18px;background:var(--soft);font-size:36px;flex-shrink:0}.agent-avatar-field>div{display:grid;justify-items:start;gap:7px}.agent-avatar-field small{color:var(--muted);font-size:11px}.agent-binding-group{margin:22px 0}.agent-binding-group h3{display:flex;gap:8px;align-items:center;font-size:14px}.agent-editor details>summary{cursor:pointer;padding:10px 0;color:var(--muted)}.agent-editor .editor-actions>span{margin-right:auto;font-size:11px}.agent-editor .binding-option small{line-height:1.6}

.prompt-field {
  display: grid;
  gap: 8px
}

.prompt-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px
}

.prompt-heading label {
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550
}

.prompt-field textarea {
  width: 100%
}

.prompt-field small {
  overflow-wrap: anywhere
}
</style>
