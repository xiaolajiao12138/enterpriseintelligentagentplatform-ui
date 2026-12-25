<script setup lang="ts">
// 统一维护资源 ID 绑定，并通过独立草稿让跨页选择可取消。
import {computed, onBeforeUnmount, ref, watch} from 'vue'
import Icon from './Icon.vue'
import Modal from './Modal.vue'
import Pagination from './Pagination.vue'
import UiSelect from './UiSelect.vue'
import {apiPage} from '../lib/api'
import type {PageResult, Resource} from '../lib/types'

type StaticOption = { id: string; name: string; description?: string; type?: string; icon?: string }
const props = withDefaults(defineProps<{
  modelValue: string[]; title: string; resourceType?: string; icon?: string; resources?: Resource[]
  actions?: string; excludeIds?: string[]; disabled?: boolean; readonly?: boolean
  single?: boolean; capability?: string; status?: string
  typeFilter?: boolean; toolKind?: string
  options?: StaticOption[]
}>(), { actions: 'USE', resources: () => [], excludeIds: () => [], disabled: false, readonly: false, typeFilter: false })
const emit = defineEmits<{ 'update:modelValue': [ids: string[]]; resolved: [items: Resource[]] }>()

const open = ref(false), query = ref(''), page = ref(1), pageSize = ref(10), total = ref(0)
const rows = ref<Resource[]>([]), loading = ref(false), error = ref(''), draft = ref(new Set<string>())
const selectedType = ref('')
const typeOptions = [
  { value: '', label: '全部' }, { value: 'AGENT', label: '智能体' }, { value: 'WORKFLOW', label: '工作流' },
  { value: 'KNOWLEDGE', label: '知识库' }, { value: 'TOOL', label: '查询工具' }, { value: 'SCRIPT', label: '固定脚本' },
  { value: 'SKILL', label: '业务技能' }, { value: 'MCP', label: 'MCP' }, { value: 'MODEL', label: '模型' },
  { value: 'GRAPH', label: '图谱' }, { value: 'WEB_SEARCH', label: '联网搜索' },
]
// 记录本次弹窗中的主动操作；新解析出的旧绑定可以补入草稿，但不能撤销用户的取消选择。
const touched = new Set<string>()
let generation = 0, debounceTimer: ReturnType<typeof setTimeout> | undefined
const staticMode = computed(() => props.options !== undefined)
const showTypeFilter = computed(() => props.typeFilter && !staticMode.value && !props.resourceType)
const actionQuery = computed(() => props.actions === 'USE,ASSIGN' || props.actions === 'ASSIGN,USE' ? 'USE,ASSIGN' : props.actions)
const selectedToolKind = computed(() => {
  const type = props.resourceType || selectedType.value
  return type === 'WEB_SEARCH' ? 'WEB_SEARCH' : type === 'TOOL' ? '!WEB_SEARCH' : undefined
})
const shownRows = computed(() => staticMode.value
  ? (props.options || []).filter(item => !query.value || `${item.name} ${item.description || ''} ${item.id}`.toLocaleLowerCase().includes(query.value.toLocaleLowerCase())).slice((page.value - 1) * pageSize.value, page.value * pageSize.value).map(item => ({ id: item.id, name: item.name, description: item.description, type: item.type || 'MENU', status: 'PUBLISHED', publishedVersion: 0, ownerOrgId: '', config: {}, bindings: [], actions: [], icon: item.icon } as Resource))
  : rows.value)
const selectedCount = computed(() => props.modelValue.length)
// 静态菜单与历史引用也使用同一份回显元数据，选择后始终显示名称而不是裸 ID。
const metadata = computed(() => new Map([...((props.options || []) as Resource[]), ...(props.resources || []), ...rows.value].map(item => [item.id, item])))
const staticTotal = computed(() => (props.options || []).filter(item => !query.value || `${item.name} ${item.description || ''} ${item.id}`.toLocaleLowerCase().includes(query.value.toLocaleLowerCase())).length)

watch([query, selectedType, () => props.resourceType, () => props.toolKind, () => props.actions, () => props.capability, () => props.status, () => [...new Set(props.excludeIds)].sort().join(',')], () => {
  page.value = 1
  if (open.value && !staticMode.value) scheduleLoad()
})
watch(() => props.modelValue, ids => {
  if (!open.value) return
  const additions = ids.filter(id => !touched.has(id) && !draft.value.has(id))
  if (additions.length) draft.value = new Set([...draft.value, ...additions])
}, { deep: true })
watch([() => props.disabled, () => props.readonly], () => { if (props.disabled || props.readonly) close() })
watch(() => props.options, () => { page.value = 1 }, { deep: true })
onBeforeUnmount(() => { generation++; if (debounceTimer) clearTimeout(debounceTimer) })

function scheduleLoad() {
  if (debounceTimer) clearTimeout(debounceTimer)
  // 输入变化时立刻淘汰旧请求，避免防抖窗口内的迟到响应覆盖新筛选。
  generation++; loading.value = false
  debounceTimer = setTimeout(() => { void loadPage() }, query.value ? 250 : 0)
}
async function loadPage() {
  if (!open.value || staticMode.value) return
  const request = ++generation
  loading.value = true; error.value = ''
  try {
    // 候选目录按服务端授权和分页返回，total 不由前端筛选推算。
    const result: PageResult<Resource> = await apiPage<Resource>('/resources', {
      page: page.value, pageSize: 10,
      type: (props.resourceType || selectedType.value) === 'WEB_SEARCH' ? 'TOOL' : props.resourceType || selectedType.value || undefined,
      toolKind: props.toolKind || selectedToolKind.value,
      actions: actionQuery.value,
      q: query.value || undefined, excludeIds: props.excludeIds.length ? props.excludeIds.join(',') : undefined,
      capability: props.capability || undefined, status: props.status || undefined,
    })
    if (request !== generation || !open.value) return
    rows.value = result.items || []; total.value = result.total
    if (rows.value.length) emit('resolved', rows.value)
  } catch (cause) {
    if (request === generation) error.value = cause instanceof Error ? cause.message : String(cause)
  } finally { if (request === generation) loading.value = false }
}
function begin() {
  if (props.disabled || props.readonly) return
  touched.clear(); draft.value = new Set(props.modelValue); query.value = ''; selectedType.value = ''; page.value = 1; open.value = true
  if (staticMode.value) total.value = staticTotal.value
  else void loadPage()
}
function close() { generation++; open.value = false; loading.value = false }
function toggle(id: string) {
  if (props.disabled || props.readonly) return
  touched.add(id)
  const next = new Set(draft.value)
  // 单选字段仍复用跨页草稿；只有用户主动选中候选时才替换原有引用。
  if (props.single) { draft.value = next.has(id) ? new Set() : new Set([id]); return }
  if (next.has(id)) next.delete(id); else next.add(id)
  draft.value = next
}
function confirm() { if (props.disabled || props.readonly) return; emit('update:modelValue', [...draft.value]); close() }
function clear() { if (!props.disabled && !props.readonly) emit('update:modelValue', []) }
function removeItem(id: string) { if (!props.disabled && !props.readonly) emit('update:modelValue', props.modelValue.filter(value => value !== id)) }
watch(staticTotal, value => { if (staticMode.value) total.value = value })
</script>

<template>
  <section class="resource-binding" :class="{ 'is-disabled': disabled, 'is-single': single }">
    <header class="binding-heading">
      <div class="binding-title"><Icon :name="icon || 'Link'" :size="17" /><strong>{{ title }}</strong><span>{{ selectedCount }}</span></div>
      <div v-if="!readonly" class="binding-actions">
        <button class="button binding-pick" type="button" :disabled="disabled" @click="begin"><Icon name="Plus" :size="15" />选择{{ title }}</button>
        <button v-if="modelValue.length" class="text-button" type="button" :disabled="disabled" @click="clear">清空</button>
      </div>
    </header>
    <div v-if="!modelValue.length" class="binding-empty">尚未绑定{{ title }}</div>
    <div v-else class="binding-selected">
      <article v-for="id in modelValue" :key="id" class="binding-item">
        <span class="binding-item-icon"><Icon :name="metadata.get(id)?.emoji ? 'Sparkles' : (metadata.get(id)?.type === 'AGENT' ? 'Bot' : icon || 'Box')" :size="18" /></span>
        <div class="binding-item-copy"><strong>{{ metadata.get(id)?.name || `已有资源 · ${id}` }}</strong><small>{{ metadata.get(id)?.description || (metadata.has(id) ? metadata.get(id)?.type : '') }}</small></div>
        <button v-if="!readonly" class="icon-button binding-remove" type="button" :disabled="disabled" :aria-label="`移除${metadata.get(id)?.name || id}`" @click="removeItem(id)"><Icon name="X" :size="15" /></button>
      </article>
    </div>
  </section>

  <Modal v-if="open" :title="`选择${title}`" wide @close="close">
    <div class="binding-picker">
      <div class="binding-picker-tools">
        <label class="binding-search"><Icon name="Search" :size="16" /><input v-model="query" :aria-label="`搜索${title}`" :placeholder="`搜索${title}`"></label>
        <label v-if="showTypeFilter" class="binding-type-filter"><span>资源类别</span><UiSelect v-model="selectedType"><option v-for="item in typeOptions" :key="item.value" :value="item.value">{{ item.label }}</option></UiSelect></label>
        <span class="binding-total">{{ staticMode ? staticTotal : total }} 项</span>
      </div>
      <p v-if="error" class="binding-error" role="alert">{{ error }} <button class="text-button" type="button" @click="loadPage">重试</button></p>
      <p v-else-if="loading" class="binding-state" role="status">正在加载候选资源…</p>
      <div v-else-if="shownRows.length" class="binding-candidates">
        <button v-for="item in shownRows" :key="item.id" class="binding-candidate" :class="{ selected: draft.has(item.id) }" type="button" :disabled="disabled || readonly" :aria-pressed="draft.has(item.id)" @click="toggle(item.id)">
          <span class="binding-item-icon"><Icon :name="item.icon || (item.type === 'AGENT' ? 'Bot' : icon || 'Box')" :size="19" /></span>
          <span class="binding-item-copy"><strong>{{ item.name }}</strong><small>{{ item.description || item.type }}</small></span>
          <span class="binding-check" aria-hidden="true"><Icon v-if="draft.has(item.id)" name="Check" :size="14" /></span>
        </button>
      </div>
      <p v-else class="binding-state">没有匹配的{{ title }}</p>
      <Pagination v-if="!staticMode" v-model:page="page" :page-size="10" :page-sizes="[10]" :total="total" :loading="loading" @update:page="loadPage" />
      <Pagination v-else v-model:page="page" :page-size="10" :page-sizes="[10]" :total="staticTotal" />
    </div>
    <template #footer><span class="binding-footer-count">已选 {{ draft.size }} 项</span><button class="button" type="button" @click="close">取消</button><button class="button primary" type="button" :disabled="disabled || readonly" @click="confirm">确认选择</button></template>
  </Modal>
</template>

<style scoped>
.resource-binding{border:1px solid var(--border);border-radius:12px;background:var(--surface);padding:16px;color:var(--text)}
/* 单值配置使用同一分页选择器，窄列内只展示一个当前资源。 */
.is-single .binding-selected{grid-template-columns:1fr}.is-single .binding-heading{flex-wrap:wrap}.is-single .binding-title>span{display:none}
.resource-binding+.resource-binding{margin-top:16px}.binding-heading{display:flex;align-items:center;justify-content:space-between;gap:14px}.binding-title,.binding-actions{display:flex;align-items:center;gap:9px;min-width:0}.binding-title{color:var(--primary)}.binding-title strong{color:var(--text);font-size:14px}.binding-title>span{display:grid;place-items:center;min-width:23px;height:23px;padding:0 6px;background:var(--soft);border-radius:7px;font-size:11px;color:var(--muted)}.binding-pick{display:inline-flex;align-items:center;gap:6px;border-color:color-mix(in srgb,var(--primary) 24%,var(--border));font-size:12px;padding:6px 10px;color:var(--primary)}.binding-empty,.binding-state{padding:20px 6px 7px;color:var(--muted);font-size:12px}.binding-selected{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin-top:16px}.binding-item,.binding-candidate{display:flex;align-items:center;gap:11px;min-width:0;border:1px solid var(--border);border-radius:10px;background:var(--surface);padding:12px}.binding-item-icon{display:grid;place-items:center;flex:0 0 36px;width:36px;height:36px;border-radius:10px;color:var(--primary);background:color-mix(in srgb,var(--primary) 8%,var(--surface))}.binding-item-copy{display:flex;flex-direction:column;gap:5px;min-width:0;flex:1}.binding-item-copy strong{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:13px;color:var(--text);font-weight:550}.binding-item-copy small{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;color:var(--muted);font-size:11px}.binding-remove{flex:0 0 auto}.binding-picker-tools{display:flex;align-items:center;gap:12px;margin-bottom:16px}.binding-search{display:flex;align-items:center;gap:9px;flex:1;min-width:140px;border:1px solid var(--border);border-radius:9px;padding:0 12px;background:var(--soft);color:var(--muted)}.binding-search:focus-within{border-color:color-mix(in srgb,var(--primary) 50%,var(--border));box-shadow:0 0 0 3px color-mix(in srgb,var(--primary) 8%,transparent)}.binding-search input{width:100%;min-width:0;border:0;outline:0;padding:10px 0;background:transparent;color:var(--text);box-shadow:none!important;font-size:12px}.binding-total{font-size:12px;color:var(--muted);white-space:nowrap}.binding-type-filter{display:flex;align-items:center;gap:8px;flex:0 0 auto;color:var(--muted);font-size:12px}.binding-type-filter :deep(.ui-select){min-width:126px}.binding-candidates{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px}.binding-candidate{text-align:left;cursor:pointer;transition:background .15s,border-color .15s,box-shadow .15s}.binding-candidate:hover,.binding-candidate.selected{border-color:color-mix(in srgb,var(--primary) 50%,var(--border));background:color-mix(in srgb,var(--primary) 4%,var(--surface))}.binding-candidate.selected{box-shadow:0 0 0 1px color-mix(in srgb,var(--primary) 12%,transparent)}.binding-check{display:grid;place-items:center;flex:0 0 22px;width:22px;height:22px;border:1px solid var(--border);border-radius:7px;color:white}.binding-candidate.selected .binding-check{border-color:var(--primary);background:var(--primary)}.binding-error{color:#c34d57;font-size:13px}.binding-footer-count{margin-right:auto;color:var(--muted);font-size:12px}.binding-actions button:disabled,.binding-remove:disabled{cursor:not-allowed;opacity:.5}.binding-picker>.pagination{margin:16px -24px -24px}
@media(max-width:640px){.resource-binding{padding:13px}.binding-selected,.binding-candidates{grid-template-columns:1fr}.binding-heading{align-items:flex-start;flex-wrap:wrap}.binding-actions{margin-left:auto}.binding-picker-tools{flex-wrap:wrap}.binding-picker>.pagination{margin:14px -17px -17px}}
@media(prefers-reduced-motion:reduce){.binding-candidate{transition:none}}
</style>
