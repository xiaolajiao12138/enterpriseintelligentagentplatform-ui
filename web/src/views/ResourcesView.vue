<script lang="ts">
/** 对齐服务端草稿字段并忽略对象键顺序，目录状态和记录时间不计入内容变更。 */
export function changedDraftFields(draft: Record<string, any>, published: Record<string, any>) {
  function ordered(value: any): any { if (Array.isArray(value)) return value.map(ordered); if (value && typeof value === 'object') return Object.fromEntries(Object.keys(value).sort().map(key => [key, ordered(value[key])])); return value }
  return ['name', 'description', 'ownerOrgId', 'category', 'tags', 'emoji', 'versionNotes', 'config', 'bindings', 'explicitBindings'].filter(key => JSON.stringify(ordered(draft[key])) !== JSON.stringify(ordered(published[key])))
}
</script>
<script setup lang="ts">
// 资源目录与发布维护使用后端 actions，不在浏览器推断资源授权。
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import Icon from '../components/Icon.vue'
import Pagination from '../components/Pagination.vue'
import Modal from '../components/Modal.vue'
import OrganizationPicker from '../components/OrganizationPicker.vue'
import ResourceEditor from '../components/ResourceEditor.vue'
import SkillPackagePreview from '../components/SkillPackagePreview.vue'
import KnowledgeEditor from '../components/KnowledgeEditor.vue'
import AgentEditor from '../components/AgentEditor.vue'
import AgentAvatar from '../components/AgentAvatar.vue'
import {resourceCatalogPath} from '../lib/agentAssets'
import { isWebSearch } from '../lib/webSearch'
import ModelWizard from '../components/ModelWizard.vue'
import McpImport from '../components/McpImport.vue'
import EmptyState from '../components/EmptyState.vue'
import PageState from '../components/PageState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import JsonEditor from '../components/JsonEditor.vue'
import SchemaInputForm from '../components/SchemaInputForm.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import {api, apiPage, download, report, stream} from '../lib/api'
import { readPageState, writePageState } from '../lib/pageState'
import {state, toast, capable, canDeleteResource} from '../lib/state'
import { can, formatDate, pretty, resourceTypes, typeLabel } from '../lib/types'
import type { Json, Resource, RunEvent } from '../lib/types'
import {schemaDefaults, schemaError, serializeSchemaInput} from '../lib/schemaInput.mjs'
const route = useRoute(), router = useRouter()
const pageStateUserId = String(state.actor?.userId || ''), pageStatePath = route.path
// 独立配置页固定查询对应类型，通用资源页的类型切换通过真实路由完成。
const fixedType = computed(() => String(route.meta.resourceType || ''))
const filter = computed(() => fixedType.value || String(route.params.type || 'ALL'))
const catalogToolKind = (type: string) => type === 'WEB_SEARCH' ? 'WEB_SEARCH' : type === 'TOOL' ? '!WEB_SEARCH' : undefined
const catalogAccess = {actions: 'USE,VIEW,EDIT,PUBLISH,ASSIGN', excludeInternal: 'true'}
const catalogTypes = [...resourceTypes.filter(item => !['AGENT', 'MODEL', 'WORKFLOW'].includes(item.value)), { value: 'WEB_SEARCH', label: '联网搜索', icon: 'Search' }]
const pageTitle = computed(() => fixedType.value ? String(route.meta.title) : filter.value === 'WEB_SEARCH' ? '联网搜索' : '能力目录')
const catalogMode = computed(() => fixedType.value || (filter.value === 'WEB_SEARCH' ? 'WEB_SEARCH' : 'CATALOG'))
// 组合 Emoji 按一个图标处理，普通多字文本缩小显示，避免在图标框内换行。
const iconCharacters = new Intl.Segmenter('zh', { granularity: 'grapheme' })
const isTextIcon = (value: string) => Array.from(iconCharacters.segment(value.trim())).length > 1
const catalogDescription = computed(() => ({
  CATALOG: '管理知识、工具与技能，供智能体和工作流使用。',
  WEB_SEARCH: '管理搜索服务及智能体的联网搜索能力。',
  MODEL: '管理模型连接、能力与发布版本。',
  WORKFLOW: '编排、发布和运行工作流。',
  AGENT: '使用已授权的智能体，或维护自己创建的应用。',
} as Record<string, string>)[catalogMode.value])
const createLabel = computed(() => ({ AGENT: '新建智能体', MODEL: '添加模型', WORKFLOW: '新建工作流', WEB_SEARCH: '新建联网搜索', HTTP_REQUEST: '新建 HTTP 请求' } as Record<string, string>)[filter.value] || '新建资源')
const resources = ref<Resource[]>([]), loading = ref(false), error = ref(''), total = ref(0), page = ref(1), pageSize = ref(12)
const searchText = ref(''), focusedResource = ref<Resource>()
const onlyFavorites = ref(false)
const versionPage = ref(1), versionPageSize = ref(20), versionTotal = ref(0), versionsLoading = ref(false), versionsError = ref(''), latestVersion = ref<Json>()
let listRequest = 0, versionsRequest = 0, routeRequest = 0, facetsRequest = 0, searchTimer: ReturnType<typeof setTimeout> | undefined
const query = ref(''), view = ref('cards'), status = ref('ALL'), category = ref('ALL'), tag = ref('ALL'), provider = ref('ALL'), protocol = ref('ALL'), capability = ref('ALL'), onlyMine = ref(false), modelWizard = ref(false), mcpImport = ref(false)
const savedPageState = readPageState<{
  query: string; searchText: string; page: number; pageSize: number; view: string
  status: string; category: string; tag: string; provider: string; protocol: string
  capability: string; onlyMine: boolean; onlyFavorites: boolean
}>(pageStateUserId, pageStatePath)
query.value = typeof savedPageState.query === 'string' ? savedPageState.query.trim() : ''
searchText.value = query.value
page.value = Number.isInteger(savedPageState.page) && savedPageState.page! > 0 ? savedPageState.page! : 1
pageSize.value = [12, 20, 50].includes(savedPageState.pageSize || 0) ? savedPageState.pageSize! : 12
view.value = savedPageState.view === 'table' ? 'table' : 'cards'
status.value = savedPageState.status || 'ALL'; category.value = savedPageState.category || 'ALL'; tag.value = savedPageState.tag || 'ALL'
provider.value = savedPageState.provider || 'ALL'; protocol.value = savedPageState.protocol || 'ALL'; capability.value = savedPageState.capability || 'ALL'
onlyMine.value = savedPageState.onlyMine === true; onlyFavorites.value = savedPageState.onlyFavorites === true
function savePageState() {
  writePageState(pageStateUserId, pageStatePath, {
    query: query.value.trim(), searchText: query.value.trim(), page: query.value.trim() !== searchText.value ? 1 : page.value, pageSize: pageSize.value,
    view: view.value, status: status.value, category: category.value, tag: tag.value,
    provider: provider.value, protocol: protocol.value, capability: capability.value,
    onlyMine: onlyMine.value, onlyFavorites: onlyFavorites.value,
  })
}
const editing = ref<Resource>(), editor = ref(false), readonly = ref(false), saving = ref(false), versions = ref<any[]>(), versionResource = ref<Resource>()
const debug = ref<Resource>(), debugArgs = ref<Json>({}), debugEvents = ref<RunEvent[]>([]), debugRunning = ref(false), mcpToolName = ref(''), debugResult = ref<any>(), debugPreview = ref<Json>(), debugPreviewLoading = ref(false)
const debugHttpContract = ref<Json>(), debugHttpArguments = ref(''), debugHttpArgumentsValid = ref(true), debugHttpLoading = ref(false), debugHttpError = ref('')
const skillPreview = ref<Resource>(), downloadingSkill = ref('')
const packageName = ref(''), packageOrg = ref(''), packageResource = ref<Resource>(), packageKind = ref('skill'), packageFile = ref<File>(), interpreter = ref('python3'), argumentOrder = ref(''), importing = ref(false)
const favorites = computed(() => [...resources.value, ...(focusedResource.value ? [focusedResource.value] : [])].filter(item => item.favorite).map(item => item.id))
const routeResourceError = ref(''), focusedResourceId = ref(''), routeResourceNotice = ref('')
let followedRouteKey = ''
let debugController: AbortController | undefined
let debugHttpGeneration = 0
const discoveredTools = computed<Json[]>(() => { const result = debugResult.value?.tools || debugResult.value?.items || []; return Array.isArray(result) ? result : [] })
watch(debugArgs, () => { debugPreview.value = undefined }, { deep: true })
// 候选累计保留，切换分页或筛选时不让已经出现的选项消失。
const knownCategories = ref<string[]>([]), knownTags = ref<string[]>([]), knownProviders = ref<string[]>([]), knownProtocols = ref<string[]>([])
const options = (known: string[], selected: string) => [...new Set([...known, ...(selected === 'ALL' ? [] : [selected])])].sort()
const categories = computed(() => options(knownCategories.value, category.value))
const tags = computed(() => options(knownTags.value, tag.value))
const modelValue = (item: Resource, key: string) => item.config?.[key] ?? item[key]
const modelCapabilities = (item: Resource): string[] => Array.isArray(modelValue(item, 'capabilities')) ? modelValue(item, 'capabilities').filter((value: unknown) => typeof value === 'string') : []
const workflowNodes = (item: Resource): Json[] => Array.isArray(item.config?.nodes) ? item.config.nodes.filter((node: unknown) => node && typeof node === 'object') : []
const workflowEdges = (item: Resource): Json[] => Array.isArray(item.config?.edges) ? item.config.edges : []
const nodeLabel = (node: Json) => String(node.label || node.name || node.type || node.id || '未命名节点')
const modelProviders = computed(() => options(knownProviders.value, provider.value))
const modelProtocols = computed(() => options(knownProtocols.value, protocol.value))
const modelCapabilityTabs = [
  {value: 'ALL', label: '全部', icon: 'LayoutGrid', query: undefined},
  {value: 'CHAT', label: '对话', icon: 'MessageSquare', query: 'CHAT'},
  {value: 'EMBEDDING', label: 'Embedding', icon: 'ChartNoAxesCombined', query: 'EMBEDDING'},
  {value: 'RERANK', label: 'ReRank', icon: 'ListFilter', query: 'RERANK'},
  {value: 'VISION', label: '视觉', icon: 'Image', query: 'VISION'},
  {value: 'VOICE', label: '语音', icon: 'Volume2', query: 'ASR,TTS'},
] as const
const selectedModelCapability = computed(() => ['ASR', 'TTS', 'ASR,TTS'].includes(capability.value) ? 'VOICE' : capability.value || 'ALL')
const capabilityCounts = ref<Record<string, number>>({}), capabilityCountsLoading = ref(false)
let capabilityCountsRequest = 0
// 精确深链接可额外定位当前页外的授权资源，列表总数仍只采用服务端分页结果。
const filtered = computed(() => focusedResource.value && !resources.value.some(item => item.id === focusedResource.value?.id) ? [focusedResource.value, ...resources.value] : resources.value)
/** 目录筛选与分页均在服务端完成，迟到响应不能覆盖后来选择的目录。 */
async function reload() {
  const request = ++listRequest
  loading.value = true; error.value = ''
  try {
    const result = await apiPage<Resource>('/resources', {
      page: page.value,
      pageSize: pageSize.value,
      type: filter.value === 'ALL' ? undefined : filter.value === 'WEB_SEARCH' ? 'TOOL' : filter.value,
      toolKind: catalogToolKind(filter.value),
      ...catalogAccess,
      q: searchText.value,
      status: status.value === 'ALL' ? undefined : status.value,
      category: category.value === 'ALL' ? undefined : category.value,
      tag: tag.value === 'ALL' ? undefined : tag.value,
      provider: filter.value === 'MODEL' && provider.value !== 'ALL' ? provider.value : undefined,
      protocol: filter.value === 'MODEL' && protocol.value !== 'ALL' ? protocol.value : undefined,
      capability: filter.value === 'MODEL' && capability.value !== 'ALL' ? capability.value === 'VOICE' ? 'ASR,TTS' : capability.value : undefined,
      onlyMine: onlyMine.value,
      onlyFavorites: onlyFavorites.value
    })
    if (request !== listRequest) return
    total.value = result.total
    if (page.value > Math.max(1, result.totalPages)) { page.value = Math.max(1, result.totalPages); return }
    resources.value = result.items
    knownCategories.value = [...new Set([...knownCategories.value, ...result.items.map(item => item.category).filter(Boolean)])]
    knownTags.value = [...new Set([...knownTags.value, ...result.items.flatMap(item => item.tags || [])])]
    knownProviders.value = [...new Set([...knownProviders.value, ...result.items.filter(item => item.type === 'MODEL').map(item => modelValue(item, 'provider') || '未登记')])]
    knownProtocols.value = [...new Set([...knownProtocols.value, ...result.items.filter(item => item.type === 'MODEL').map(item => modelValue(item, 'protocol') || 'OPENAI_COMPATIBLE')])]
  } catch (cause) { if (request === listRequest) { error.value = (cause as Error).message; report(cause) } }
  finally { if (request === listRequest) loading.value = false }
}

function modelCapabilityFilters(capabilityQuery?: string) {
  return {
    page: 1,
    pageSize: 1,
    type: 'MODEL',
    ...catalogAccess,
    q: searchText.value,
    status: status.value === 'ALL' ? undefined : status.value,
    category: category.value === 'ALL' ? undefined : category.value,
    tag: tag.value === 'ALL' ? undefined : tag.value,
    provider: provider.value === 'ALL' ? undefined : provider.value,
    protocol: protocol.value === 'ALL' ? undefined : protocol.value,
    capability: capabilityQuery,
    onlyMine: onlyMine.value,
    onlyFavorites: onlyFavorites.value,
  }
}

/** 能力标签计数沿用同一权限和筛选条件，只请求总数，不拉取完整模型配置。 */
async function loadModelCapabilityCounts() {
  const request = ++capabilityCountsRequest
  if (filter.value !== 'MODEL') {
    capabilityCounts.value = {};
    capabilityCountsLoading.value = false;
    return
  }
  capabilityCountsLoading.value = true
  try {
    const entries = await Promise.all(modelCapabilityTabs.map(async tab => {
      const query = tab.value === 'VOICE' && ['ASR', 'TTS'].includes(capability.value) ? capability.value : tab.query
      const result = await apiPage<Resource>('/resources', modelCapabilityFilters(query))
      return [tab.value, result.total] as const
    }))
    if (request === capabilityCountsRequest) capabilityCounts.value = Object.fromEntries(entries)
  } catch (cause) {
    if (request === capabilityCountsRequest) {
      capabilityCounts.value = {};
      report(cause)
    }
  } finally {
    if (request === capabilityCountsRequest) capabilityCountsLoading.value = false
  }
}
/** 更改筛选先回第一页，每次只触发当前条件的一次列表请求。 */
function resetPage() { focusedResource.value = undefined; if (page.value === 1) void reload(); else page.value = 1 }
watch(query, value => { clearTimeout(searchTimer); ++listRequest; searchTimer = setTimeout(() => { const text = value.trim(); if (searchText.value === text) resetPage(); else searchText.value = text }, 250) })
watch([filter, searchText, status, category, tag, provider, protocol, capability, onlyMine, onlyFavorites, pageSize], resetPage)
watch(page, reload)
watch(view, value => { pageSize.value = value === 'cards' ? 12 : 20 })
watch([query, page, pageSize, view, status, category, tag, provider, protocol, capability, onlyMine, onlyFavorites], savePageState)
/** 候选来自完整获权目录，不用当前页推断分类、标签或模型厂商。 */
async function loadFacets() {
  const request = ++facetsRequest
  const params = new URLSearchParams(catalogAccess)
  if (filter.value === 'WEB_SEARCH') params.set('type', 'TOOL')
  else if (filter.value !== 'ALL') params.set('type', filter.value)
  const toolKind = catalogToolKind(filter.value)
  if (toolKind) params.set('toolKind', toolKind)
  try {
    const data = await api<Json>(`/resources/facets?${params}`)
    if (request !== facetsRequest) return
    knownCategories.value = data.categories || []; knownTags.value = data.tags || []; knownProviders.value = data.providers || []; knownProtocols.value = data.protocols || []
  } catch (cause) { if (request === facetsRequest) report(cause) }
}
watch(filter, loadFacets, { immediate: true })
watch([filter, searchText, status, category, tag, provider, protocol, onlyMine, onlyFavorites], () => {
  void loadModelCapabilityCounts()
}, {immediate: true})
onUnmounted(() => {
  savePageState();
  clearTimeout(searchTimer);
  ++listRequest;
  ++versionsRequest;
  ++routeRequest;
  ++facetsRequest;
  ++capabilityCountsRequest;
  debugController?.abort()
})
// 比较当前草稿和最近发布快照，版本元信息不影响内容差异判断。
const draftChanges = computed(() => {
  const latest = latestVersion.value, draft = versionResource.value
  if (!latest || !draft) return []
  return changedDraftFields(draft, latest).map(key => ({ key, published: latest[key], draft: draft[key] }))
})
onMounted(reload)
// 深链接使用精确详情接口，目标不在当前页也沿用后端原有授权。
watch([() => route.query.resource, () => route.path, loading], followRouteResource)
async function followRouteResource() {
  if (loading.value || error.value) return
  const requested = route.query.resource, key = JSON.stringify([route.path, requested])
  if (key === followedRouteKey && !routeResourceError.value) return
  const request = ++routeRequest
  followedRouteKey = key; focusedResource.value = undefined; routeResourceError.value = ''; routeResourceNotice.value = ''; focusedResourceId.value = ''
  skillPreview.value = undefined
  editor.value = false; editing.value = undefined; modelWizard.value = false; mcpImport.value = false; versionResource.value = undefined; versions.value = undefined; packageKind.value = ''; closeDebug()
  if (requested === undefined) return
  if (typeof requested !== 'string' || !requested.trim()) { routeResourceError.value = 'resource查询参数必须是一个有效资源ID'; return }
  let target: Resource
  try {
    target = await api<Resource>(`/resources/${encodeURIComponent(requested)}?excludeInternal=${catalogAccess.excludeInternal}`)
  }
  catch (cause) { if (request === routeRequest) routeResourceError.value = (cause as Error).message; return }
  if (request !== routeRequest || JSON.stringify([route.path, route.query.resource]) !== key) return
  const requestedType = filter.value
  if (requestedType !== 'ALL' && (requestedType === 'WEB_SEARCH' ? !isWebSearch(target) : requestedType === 'TOOL' ? target.type !== 'TOOL' || isWebSearch(target) : target.type !== requestedType)) { routeResourceError.value = '指定资源与当前目录类型不匹配'; return }
  if (!fixedType.value && ['AGENT', 'MODEL', 'WORKFLOW'].includes(target.type)) { await router.replace({ path: resourceCatalogPath(target.type), query: route.query, hash: route.hash }); return }
  // 清除本页本地筛选，保证被授权的精确目标可见；不选择其他资源作为替代。
  query.value = ''; searchText.value = ''; status.value = 'ALL'; category.value = 'ALL'; tag.value = 'ALL'; provider.value = 'ALL'; protocol.value = 'ALL'; capability.value = 'ALL'; onlyMine.value = false; onlyFavorites.value = false; view.value = 'cards'; focusedResourceId.value = target.id
  await nextTick()
  clearTimeout(searchTimer)
  if (request !== routeRequest || JSON.stringify([route.path, route.query.resource]) !== key) return
  focusedResource.value = target
  if (can(target, 'VIEW') || can(target, 'EDIT')) { openEditor(target, !can(target, 'EDIT')); return }
  routeResourceNotice.value = `已定位「${target.name}」，页外目标额外展示，可使用卡片中已授权的操作。`
  await nextTick()
  if (followedRouteKey !== key) return
  const card = document.getElementById(`catalog-resource-${target.id}`)
  card?.scrollIntoView({ block: 'center', behavior: 'smooth' }); card?.focus({ preventScroll: true })
}

/** 智能体、模型、工作流总是进入各自配置入口；仅授权草稿可进入画布。 */
function openEditor(resource?: Resource, inspect = false) {
  if (resource && ['AGENT', 'MODEL', 'WORKFLOW'].includes(resource.type) && fixedType.value !== resource.type) { void router.push({ path: resourceCatalogPath(resource.type), query: { resource: resource.id } }); return }
  if (resource && !can(resource, 'VIEW') && !can(resource, 'EDIT')) return
  if (resource?.type === 'WORKFLOW') { void router.push({ path: `/workflows/${encodeURIComponent(resource.id)}/canvas`, query: route.query, hash: route.hash }); return }
  if (!resource && filter.value === 'MODEL') { editing.value = undefined; modelWizard.value = true; return }
  editing.value = resource; readonly.value = inspect; editor.value = true
}
/** 写操作的返回值立即同步页内与页外缓存，下一次编辑始终使用最新记录版本。 */
function rememberResource(item: Resource) {
  resources.value = resources.value.map(resource => resource.id === item.id ? item : resource)
  if (focusedResource.value?.id === item.id) focusedResource.value = item
}
/** 智能体可显式保存并发布；发布失败保留已保存草稿和最新记录版本，便于重试。 */
async function save(value: Json, activate = false) {
  saving.value = true
  let saved: Resource | undefined
  try {
    const created = !editing.value
    saved = await api<Resource>(editing.value ? `/resources/${editing.value.id}` : '/resources', editing.value ? 'PUT' : 'POST', value)
    rememberResource(saved)
    if (activate && saved.type === 'AGENT') { saved = await api<Resource>(`/resources/${saved.id}/publish`, 'POST', { recordVersion: saved.recordVersion }); rememberResource(saved) }
    toast(activate && saved.type === 'AGENT' ? '智能体已生效，下一轮对话使用新配置' : '资源草稿已保存'); editor.value = false; modelWizard.value = false
    if (created && saved.type === 'WORKFLOW') { await router.push(`/workflows/${encodeURIComponent(saved.id)}/canvas`); return }
    await reload()
  } catch (cause) {
    if (saved && activate && saved.type === 'AGENT') { editing.value = saved; toast('草稿已保存，发布失败；请按错误提示处理后重试', 'error') }
    report(cause)
  } finally { saving.value = false }
}
function runApplication(item: Resource, debug = false) { void router.push({ path: `/agents/${encodeURIComponent(item.id)}/chat`, query: debug ? { debug: 'true' } : {} }) }

async function action(item: Resource, name: string) { try { rememberResource(await api<Resource>(`/resources/${item.id}/${name}`, 'POST')); toast(name === 'publish' ? '资源已发布' : '资源已停用'); await reload() } catch (cause) { report(cause) } }
/** 删除页外深链目标时同时移除定位参数，避免旧缓存继续显示已删除资源。 */
async function remove(item: Resource) {
  try {
    await api(`/resources/${item.id}`, 'DELETE')
    if (focusedResource.value?.id === item.id) focusedResource.value = undefined
    if (route.query.resource === item.id) { const nextQuery = { ...route.query }; delete nextQuery.resource; await router.replace({ query: nextQuery }) }
    toast('资源已删除'); await reload()
  } catch (cause) { report(cause) }
}
/** 发布快照分页独立于目录页，草稿比较固定使用第一页的最近发布快照。 */
async function showVersions(item: Resource) { const reset = versionPage.value !== 1; versionResource.value = item; versions.value = []; latestVersion.value = undefined; versionPage.value = 1; if (!reset) await loadVersions() }
async function loadVersions() {
  const id = versionResource.value?.id, request = ++versionsRequest
  if (!id) return
  versionsLoading.value = true; versionsError.value = ''
  try {
    const result = await apiPage<Json>(`/resources/${encodeURIComponent(id)}/versions`, { page: versionPage.value, pageSize: versionPageSize.value })
    if (request !== versionsRequest || versionResource.value?.id !== id) return
    versions.value = result.items; versionTotal.value = result.total
    if (versionPage.value === 1) latestVersion.value = result.items[0]
  } catch (cause) { if (request === versionsRequest) { versionsError.value = (cause as Error).message; report(cause) } }
  finally { if (request === versionsRequest) versionsLoading.value = false }
}
watch(versionPage, loadVersions)
watch(versionPageSize, () => { if (versionPage.value === 1) void loadVersions(); else versionPage.value = 1 })
async function favorite(id: string) { try { const result = await api(`/resources/${id}/favorite`, 'POST', { favorite: !favorites.value.includes(id) }); const item = resources.value.find(item => item.id === id) || (focusedResource.value?.id === id ? focusedResource.value : undefined); if (item) item.favorite = result.favorite; if (onlyFavorites.value) await reload() } catch (cause) { report(cause) } }
function openDebug(item: Resource) {
  debug.value = item; debugEvents.value = []; debugResult.value = undefined; debugPreview.value = undefined; debugHttpContract.value = undefined; debugHttpError.value = ''; debugHttpArguments.value = '{}'; debugHttpArgumentsValid.value = true; debugArgs.value = isWebSearch(item) ? { query: '...', count: 5 } : {}
  if (item.type === 'HTTP_REQUEST' && !can(item, 'EDIT')) void loadHttpCallContract(item)
}
async function loadHttpCallContract(item: Resource) {
  const request = ++debugHttpGeneration
  debugHttpLoading.value = true; debugHttpError.value = ''
  try {
    const contract = await api<Json>(`/http-requests/${encodeURIComponent(item.id)}/contract?publishedVersion=${item.publishedVersion}`)
    if (request !== debugHttpGeneration || debug.value?.id !== item.id) return
    debugHttpContract.value = contract
    debugHttpArguments.value = serializeSchemaInput(schemaDefaults(contract.inputSchema || {}))
  } catch (cause) {
    if (request === debugHttpGeneration) { debugHttpError.value = (cause as Error).message; report(cause) }
  } finally { if (request === debugHttpGeneration) debugHttpLoading.value = false }
}
async function previewHttpRequest() {
  if (!debug.value || debug.value.type !== 'HTTP_REQUEST') return
  debugPreviewLoading.value = true; debugPreview.value = undefined
  try { debugPreview.value = await api(`/http-requests/${encodeURIComponent(debug.value.id)}/preview`, 'POST', { arguments: debugArgs.value }) }
  catch (cause) { report(cause) } finally { debugPreviewLoading.value = false }
}
async function runDebug() {
  if (!debug.value) return
  const item = debug.value; debugEvents.value = []; debugResult.value = undefined; debugRunning.value = true; debugController = new AbortController()
  try {
    if (item.type === 'HTTP_REQUEST') {
      const args = can(item, 'EDIT') ? debugArgs.value : JSON.parse(debugHttpArguments.value || '{}')
      if (!can(item, 'EDIT') && schemaError(args, debugHttpContract.value?.inputSchema || {})) throw new Error(schemaError(args, debugHttpContract.value?.inputSchema || {}))
      debugResult.value = await api(`/http-requests/${encodeURIComponent(item.id)}/${can(item, 'EDIT') ? 'test' : 'invoke'}`, 'POST', { arguments: args })
    }
    else if (item.type === 'MCP') { debugResult.value = await api(`/mcp-connections/${item.id}/discover`, 'POST'); mcpToolName.value = discoveredTools.value[0]?.name || '' }
    else await stream(item.type === 'MODEL' ? `/models/${item.id}/check` : `/tools/${item.id}/invoke`, 'POST', item.type === 'MODEL' ? {} : { arguments: debugArgs.value }, event => { debugEvents.value.push(event); if (/failed|failure|error/.test(event.type || '')) report(new Error(event.payload?.message || event.payload?.error || '能力调用失败')) }, debugController.signal)
  } catch (cause) { report(cause) } finally { debugRunning.value = false }
}
async function invokeMcp() { if (!debug.value || !mcpToolName.value) return; debugRunning.value = true; debugController = new AbortController(); try { await stream(`/tools/${debug.value.id}/invoke`, 'POST', { arguments: { toolName: mcpToolName.value, arguments: debugArgs.value } }, event => { debugEvents.value.push(event); if (/failed|failure|error/.test(event.type || '')) report(new Error(event.payload?.message || event.payload?.error?.message || 'MCP 调用失败')) }, debugController.signal) } catch (cause) { report(cause) } finally { debugRunning.value = false } }
async function saveDiscoveredTools() {
  if (!debug.value) return
  const id = debug.value.id, allowedTools = discoveredTools.value.map(tool => tool.name)
  try {
    // 发现接口已经写入config.tools，读取最新草稿再合并允许列表，避免旧弹窗覆盖发现快照或其他配置。
    const latest = await api<Resource>(`/resources/${id}`)
    const saved = await api<Resource>(`/resources/${id}`, 'PUT', { config: { ...latest.config, allowedTools }, recordVersion: latest.recordVersion })
    if (debug.value?.id === id) debug.value = saved
    toast('已将发现工具写入草稿允许列表；请核对后显式发布'); await reload()
  } catch (cause) { report(cause) }
}
function closeDebug() { debugController?.abort(); ++debugHttpGeneration; debug.value = undefined; debugHttpLoading.value = false }

async function downloadSkill(item: Resource) {
  if (downloadingSkill.value) return
  downloadingSkill.value = item.id
  try {
    await download(`/skills/${encodeURIComponent(item.id)}/package`, `${item.name}.zip`)
  } catch (cause) {
    report(cause)
  } finally {
    downloadingSkill.value = ''
  }
}
function importPackage(item?: Resource, kind = 'skill') { packageResource.value = item; packageKind.value = kind; packageFile.value = undefined; packageName.value = item?.name || ''; packageOrg.value = item?.ownerOrgId || state.actor?.orgIds[0] || '' }
async function doImport() {
  if (!packageFile.value) return
  importing.value = true
  try {
    if (packageKind.value === 'skill' && !packageResource.value) packageResource.value = await api('/resources', 'POST', { type: 'SKILL', name: packageName.value || packageFile.value.name.replace(/\.zip$/i, ''), description: '', ownerOrgId: packageOrg.value, config: {}, bindings: [] })
    const form = new FormData(); form.append('file', packageFile.value)
    const metadata = packageKind.value === 'script' ? { interpreter: interpreter.value, argumentOrder: argumentOrder.value.split(',').map(item => item.trim()).filter(Boolean), argumentsSchema: packageResource.value?.config.argumentsSchema || {}, description: packageResource.value?.description } : { resourceId: packageResource.value?.id, name: packageResource.value?.name || packageFile.value.name.replace(/\.zip$/i, '') }
    form.append('metadata', JSON.stringify(metadata))
    await api(packageKind.value === 'script' ? `/scripts/${packageResource.value?.id}/versions` : '/skills/import', 'POST', form)
    toast('服务端已接收资源包，请核对版本后发布'); packageKind.value = ''; await reload()
  } catch (cause) { report(cause) } finally { importing.value = false }
}
packageKind.value = ''
</script>
<template>
<div class="catalog-page" :class="'mode-' + catalogMode.toLowerCase()">
  <div class="page-heading">
    <div><h1>{{ pageTitle }}</h1>
      <p>{{ catalogDescription }}</p></div>
    <div class="button-row wrap">
      <button v-if="!fixedType && capable('RESOURCE_CREATE')" class="button" @click="mcpImport = true"><Icon name="Plug" />导入 MCP JSON</button>
      <button v-if="!fixedType && capable('RESOURCE_CREATE')" class="button" @click="importPackage()"><Icon name="PackagePlus" />导入 Skill 包</button>
      <button v-if="capable('RESOURCE_CREATE')" class="button primary" @click="openEditor()"><Icon name="Plus" />{{ createLabel }}</button>
      <button v-if="capable('RESOURCE_CREATE') && filter === 'AGENT'" class="button" @click="router.push({ path: '/workbench', query: { create: 'AGENT' } })">让智能体帮我创建</button>
    </div>
  </div>
  <div v-if="routeResourceError" class="notice-box text-danger" role="alert">{{ routeResourceError }}</div>
  <div v-if="routeResourceNotice" class="notice-box" role="status">{{ routeResourceNotice }}</div>
  <div class="catalog-layout">
    <aside v-if="!fixedType" class="catalog-rail" aria-label="能力类别">
      <div class="rail-heading"><Icon name="Boxes" :size="18" /><h2>能力类别</h2></div>
      <nav aria-label="浏览能力类型">
        <button :class="{ active: filter === 'ALL' }" :aria-current="filter === 'ALL' ? 'page' : undefined"
                @click="router.push('/resources')">
          <Icon name="LayoutGrid"/>
          <span><strong>全部资源</strong></span>
          <Icon name="ChevronRight" :size="14"/>
        </button>
        <button v-for="item in catalogTypes" :key="item.value" :class="{ active: filter === item.value }"
                :aria-current="filter === item.value ? 'page' : undefined"
                @click="router.push(resourceCatalogPath(item.value))">
          <Icon :name="item.icon"/>
          <span><strong>{{ item.label }}</strong></span>
          <Icon name="ChevronRight" :size="14"/>
        </button>
      </nav>
    </aside>
    <div class="catalog-main panel">
      <div class="toolbar discovery-toolbar">
        <label class="search-input"><Icon name="Search" :size="17" /><input v-model="query" :placeholder="catalogMode === 'MODEL' ? '搜索模型名称、说明或作者' : catalogMode === 'AGENT' ? '搜索智能体名称、用途或作者' : catalogMode === 'WORKFLOW' ? '搜索流程名称、用途或作者' : '搜索能力名称、用途、标签或作者'" :aria-label="catalogMode === 'CATALOG' ? '搜索能力目录' : '搜索' + pageTitle"></label>
        <div class="segmented" role="group" aria-label="展示方式"><button :class="{ active: view === 'cards' }" :aria-pressed="view === 'cards'" :aria-label="catalogMode === 'MODEL' ? '接入视图' : '卡片视图'" @click="view = 'cards'"><Icon :name="catalogMode === 'MODEL' ? 'Cpu' : 'LayoutGrid'" :size="16" /></button><button :class="{ active: view === 'table' }" :aria-pressed="view === 'table'" aria-label="列表视图" @click="view = 'table'"><Icon name="List" :size="16" /></button></div>
        <button class="icon-button" aria-label="刷新资源" @click="reload"><Icon name="RefreshCw" :size="17" /></button>
        <span class="result-count">共 <strong>{{ total }}</strong> 项</span>
      </div>
      <div v-if="catalogMode !== 'MODEL'" class="toolbar catalog-filters">
        <UiSelect v-model="status" class="compact-select" aria-label="资源状态"><option value="ALL">全部状态</option><option value="PUBLISHED">已发布</option><option value="DRAFT">草稿</option><option value="DISABLED">已停用</option></UiSelect>
        <UiSelect v-model="category" class="compact-select" aria-label="资源分类"><option value="ALL">全部分类</option><option v-for="item in categories" :key="item" :value="item">{{ item }}</option></UiSelect>
        <UiSelect v-model="tag" class="compact-select" aria-label="资源标签"><option value="ALL">全部标签</option><option v-for="item in tags" :key="item" :value="item">{{ item }}</option></UiSelect>
        <button class="button small" :class="{ selected: onlyMine }" :aria-pressed="onlyMine" @click="onlyMine = !onlyMine"><Icon name="UserRound" :size="16" />本人创建</button>
        <button class="button small" :class="{ selected: onlyFavorites }" :aria-pressed="onlyFavorites" @click="onlyFavorites = !onlyFavorites"><Icon name="Star" :size="16" />收藏</button>
      </div>
      <div v-if="filter === 'MODEL'" :aria-busy="capabilityCountsLoading" aria-label="模型能力" class="model-capability-tabs"
           role="tablist">
        <button v-for="tab in modelCapabilityTabs" :key="tab.value" :aria-label="`${tab.label}，${capabilityCounts[tab.value] ?? '正在加载'}项`" :aria-selected="selectedModelCapability === tab.value"
                :class="{ active: selectedModelCapability === tab.value }" class="model-capability-tab"
                role="tab"
                type="button"
                @click="capability = tab.value">
          <Icon :name="tab.icon" :size="18"/>
          <span>{{ tab.label }}</span>
          <span aria-hidden="true"
                class="capability-count">{{ capabilityCounts[tab.value] ?? (capabilityCountsLoading ? '…' : '—') }}</span>
        </button>
      </div>
      <div v-if="filter === 'MODEL'" class="toolbar model-filters">
        <UiSelect v-model="provider" class="compact-select" aria-label="模型厂商"><option value="ALL">全部厂商</option><option v-for="item in modelProviders" :key="item" :value="item">{{ item }}</option></UiSelect>
        <UiSelect v-model="protocol" class="compact-select" aria-label="模型协议"><option value="ALL">全部协议</option><option v-for="item in modelProtocols" :key="item" :value="item">{{ item }}</option></UiSelect>
        <template v-if="catalogMode === 'MODEL'">
          <UiSelect v-model="status" class="compact-select" aria-label="资源状态"><option value="ALL">全部状态</option><option value="PUBLISHED">已发布</option><option value="DRAFT">草稿</option><option value="DISABLED">已停用</option></UiSelect>
          <button class="button small" :class="{ selected: onlyMine }" :aria-pressed="onlyMine" @click="onlyMine = !onlyMine"><Icon name="UserRound" :size="16" />本人创建</button>
          <button class="button small" :class="{ selected: onlyFavorites }" :aria-pressed="onlyFavorites" @click="onlyFavorites = !onlyFavorites"><Icon name="Star" :size="16" />收藏</button>
          <details class="model-extra-filters"><summary>分类与标签<span v-if="category !== 'ALL' || tag !== 'ALL'"> · 已筛选</span></summary><div><UiSelect v-model="category" class="compact-select" aria-label="资源分类"><option value="ALL">全部分类</option><option v-for="item in categories" :key="item" :value="item">{{ item }}</option></UiSelect><UiSelect v-model="tag" class="compact-select" aria-label="资源标签"><option value="ALL">全部标签</option><option v-for="item in tags" :key="item" :value="item">{{ item }}</option></UiSelect></div></details>
        </template>
      </div>
      <PageState :loading="loading" :error="error" @retry="reload">
        <EmptyState v-if="!filtered.length" :title="catalogMode === 'MODEL' ? '还没有匹配的模型接入' : catalogMode === 'WORKFLOW' ? '还没有匹配的工作流' : catalogMode === 'AGENT' ? '还没有匹配的智能体' : '还没有匹配的能力'" :description="capable('RESOURCE_CREATE') ? '可调整搜索或筛选条件，也可以创建新的资源。' : '可调整搜索条件，或联系管理员分配资源。'"><button v-if="capable('RESOURCE_CREATE')" class="button primary" @click="openEditor()"><Icon name="Plus" />{{ createLabel }}</button></EmptyState>
        <div v-else-if="view === 'cards'" class="catalog-items" :class="'items-' + catalogMode.toLowerCase()">
          <article v-for="item in filtered" :key="item.id" :id="`catalog-resource-${item.id}`" class="catalog-item" :class="{ 'route-resource-focus': focusedResourceId === item.id }" tabindex="-1">
            <template v-if="catalogMode === 'MODEL'">
              <div class="model-identity"><span class="catalog-item-icon"><Icon name="Cpu" :size="24" /></span><div><span class="model-provider">{{ modelValue(item,'provider') || '未登记厂商' }}</span><h3><button v-if="can(item,'VIEW') || can(item,'EDIT')" @click="openEditor(item,!can(item,'EDIT'))">{{ item.name }}</button><span v-else>{{ item.name }}</span></h3><p>{{ item.description || '尚未填写接入说明' }}</p><div v-if="item.category || item.tags?.length" class="catalog-tags model-tags"><span v-if="item.category" class="badge category-badge">{{ item.category }}</span><span v-for="label in item.tags || []" :key="label" class="badge">{{ label }}</span></div></div></div>
              <dl class="connection-details"><div><dt>模型 ID</dt><dd><code>{{ modelValue(item,'model') || '未登记' }}</code></dd></div><div><dt>接入协议</dt><dd>{{ modelValue(item,'protocol') || '未登记' }}</dd></div><div><dt>上下文窗口</dt><dd>{{ modelValue(item,'contextWindow') ? modelValue(item,'contextWindow') + ' Token' : '未登记' }}</dd></div><div class="model-capabilities"><dt>声明能力</dt><dd class="catalog-tags"><span v-for="value in modelCapabilities(item)" :key="value" class="badge">{{ value }}</span><span v-if="!modelCapabilities(item).length" class="hint">未登记能力</span></dd></div></dl>
              <div class="model-publication"><StatusBadge :status="item.status" /><span class="catalog-version">发布版本 v{{ item.publishedVersion || 0 }}</span><span class="model-author">作者 {{ item.authorName || item.ownerId || '未登记' }}</span><span v-if="item.hasUnpublishedChanges" class="unpublished-label">有未发布修改</span><button class="icon-button" :class="{ favorited: favorites.includes(item.id) }" :aria-pressed="favorites.includes(item.id)" :aria-label="(favorites.includes(item.id) ? '取消收藏 ' : '收藏 ') + item.name" @click="favorite(item.id)"><Icon name="Star" :size="17" /></button></div>
            </template>
            <template v-else>
              <div class="catalog-item-top"><span class="catalog-item-icon" :class="item.type.toLowerCase()"><AgentAvatar
                  v-if="item.type === 'AGENT'" :resource="item"/><span v-else-if="item.emoji" role="img"
                                                                       :class="{ 'catalog-text-icon': isTextIcon(item.emoji) }"
                                                                       :aria-label="item.name + '图标'"
                                                                       :title="item.emoji">{{ item.emoji }}</span><Icon
                  v-else
                  :name="isWebSearch(item) ? 'Search' : resourceTypes.find(type => type.value === item.type)?.icon || 'Box'"
                  :size="24"/></span>
                <div class="catalog-item-heading">
                  <h3>
                    <button v-if="can(item,'VIEW') || can(item,'EDIT')" @click="openEditor(item,!can(item,'EDIT'))">
                      {{ item.name }}
                    </button>
                    <span v-else>{{ item.name }}</span></h3>
                  <span class="catalog-kind">{{
                      catalogMode === 'AGENT' ? '智能体' : isWebSearch(item) ? '联网搜索' : typeLabel(item.type)
                    }}</span></div>
                <button class="icon-button favorite-button" :class="{ favorited: favorites.includes(item.id) }"
                        :aria-pressed="favorites.includes(item.id)"
                        :aria-label="(favorites.includes(item.id) ? '取消收藏 ' : '收藏 ') + item.name"
                        @click="favorite(item.id)">
                  <Icon name="Star" :size="17"/>
                </button>
              </div>
              <p class="catalog-purpose">{{ item.description || '尚未填写用途说明' }}</p>
              <div v-if="catalogMode === 'WORKFLOW'" class="workflow-preview">
                <template v-if="workflowNodes(item).length"><div class="workflow-preview-heading"><span>草稿节点概览</span><span>{{ workflowNodes(item).length }} 节点 · {{ workflowEdges(item).length }} 连线</span></div><ul class="workflow-nodes" aria-label="草稿节点，按定义顺序展示"><li v-for="(node,index) in workflowNodes(item).slice(0,4)" :key="node.id || index"><Icon name="Component" :size="14" /><span>{{ nodeLabel(node) }}</span></li><li v-if="workflowNodes(item).length > 4" class="remaining-nodes">另 {{ workflowNodes(item).length - 4 }} 个节点</li></ul></template>
                <p v-else class="workflow-no-preview"><Icon name="Workflow" :size="20" />{{ can(item,'VIEW') || can(item,'EDIT') ? '暂无节点摘要，打开画布继续编排' : '节点配置未在当前目录提供' }}</p>
              </div>
              <div v-else-if="catalogMode === 'AGENT'" class="agent-entry">
                <button v-if="can(item,'USE')" class="button" @click="runApplication(item)">
                  <Icon name="MessageSquare" :size="17"/>
                  开始对话
                  <Icon name="ArrowRight" :size="15"/>
                </button>
                <span v-else class="hint">当前未获对话使用权限</span><span
                  class="agent-dependencies">{{ item.bindings?.length || 0 }} 个绑定能力</span></div>
              <div class="catalog-tags"><span v-if="item.category" class="badge category-badge">{{ item.category }}</span><span v-for="label in item.tags || []" :key="label" class="badge">{{ label }}</span></div>
              <div class="catalog-item-facts"><StatusBadge :status="item.status" /><span class="catalog-version">v{{ item.publishedVersion || 0 }}</span><span v-if="item.hasUnpublishedChanges" class="unpublished-label">有未发布修改</span><span v-if="catalogMode === 'CATALOG'" class="dependency-count">{{ item.bindings?.length || 0 }} 个依赖</span></div>
            </template>
            <div v-if="catalogMode !== 'MODEL'" class="catalog-maintainer"><span>作者 {{ item.authorName || item.ownerId || '未登记' }}</span><span v-if="catalogMode === 'WORKFLOW'">更新于 {{ formatDate(item.updatedAt) }}</span></div>
            <div class="catalog-item-actions">
              <template v-if="item.type === 'SKILL' && can(item,'VIEW')">
                <button type="button" class="text-button" @click="skillPreview = item">
                  <Icon name="FileSearch" :size="15"/>
                  预览文件
                </button>
                <button type="button" class="text-button" :disabled="!!downloadingSkill || !item.config?.skillVersionId"
                        :title="!item.config?.skillVersionId ? '请先导入 Skill 包' : undefined"
                        @click="downloadSkill(item)">
                  <Icon :name="downloadingSkill === item.id ? 'LoaderCircle' : 'Download'"
                        :class="{ spin: downloadingSkill === item.id }" :size="15"/>
                  {{ downloadingSkill === item.id ? '下载中…' : '下载压缩包' }}
                </button>
              </template>
              <button v-if="can(item,'VIEW') || can(item,'EDIT')" :class="catalogMode === 'WORKFLOW' ? 'button small canvas-entry' : 'text-button'" @click="openEditor(item,!can(item,'EDIT'))"><Icon v-if="catalogMode === 'WORKFLOW'" name="Workflow" :size="15" />{{ item.type === 'WORKFLOW' ? '打开画布' : can(item,'EDIT') ? '配置' : '详情' }}<Icon name="ArrowUpRight" :size="14" /></button>
              <button v-if="can(item,'USE') && ['AGENT','WORKFLOW'].includes(item.type) && catalogMode !== 'AGENT'" class="text-button" @click="runApplication(item)">运行</button>
              <button v-if="(can(item,'USE') || (['MODEL','HTTP_REQUEST'].includes(item.type) && can(item,'EDIT'))) && ['MODEL','TOOL','SCRIPT','MCP','HTTP_REQUEST'].includes(item.type)" class="text-button" @click="openDebug(item)">{{ item.type === 'MODEL' ? '检查能力' : item.type === 'MCP' ? '发现工具' : item.type === 'HTTP_REQUEST' ? can(item,'EDIT') ? '试跑' : '调用' : '调试' }}</button>
              <button v-if="can(item,'EDIT') && ['AGENT','WORKFLOW'].includes(item.type)" class="text-button" @click="runApplication(item,true)">调试</button>
              <button v-if="can(item,'PUBLISH')" class="text-button" @click="action(item,'publish')">发布</button>
              <button v-if="can(item,'VIEW')" class="text-button" @click="showVersions(item)"><Icon name="History" :size="15" />版本</button>
              <details v-if="catalogMode === 'MODEL' && (can(item,'EDIT') || can(item,'PUBLISH'))" class="model-management"><summary>管理</summary><div><button v-if="can(item,'PUBLISH') && item.status !== 'DISABLED'" class="text-button muted" @click="action(item,'disable')">停用</button><ConfirmAction v-if="can(item,'EDIT')" :message="`删除资源「${item.name}」？历史运行记录由服务端保留。`" @confirm="remove(item)" /></div></details>
            </div>
            <div v-if="catalogMode !== 'MODEL' && (can(item,'EDIT') || can(item,'PUBLISH'))" class="catalog-maintenance-actions">
              <button v-if="can(item,'EDIT') && item.type === 'SCRIPT'" class="text-button" @click="importPackage(item,'script')">上传脚本版本</button>
              <button v-if="can(item,'EDIT') && item.type === 'SKILL'" class="text-button" @click="importPackage(item)">更新资源包</button>
              <button v-if="can(item,'PUBLISH') && item.status !== 'DISABLED'" class="text-button muted" @click="action(item,'disable')">停用</button>
              <ConfirmAction v-if="canDeleteResource(item)"
                             :message="`删除资源「${item.name}」？历史运行记录由服务端保留。`" @confirm="remove(item)"/>
            </div>
          </article>
        </div>
        <div v-else class="table-wrap catalog-table">
          <table>
            <thead>
            <tr>
              <th>{{
                  catalogMode === 'MODEL' ? '模型接入' : catalogMode === 'WORKFLOW' ? '工作流 / 用途' : catalogMode === 'AGENT' ? '智能体 / 用途' : '能力 / 用途'
                }}
              </th>
              <th>分类 / 标签</th>
              <th>作者</th>
              <th>{{
                  catalogMode === 'MODEL' ? '接入信息' : catalogMode === 'WORKFLOW' ? '草稿节点' : '类型'
                }}
              </th>
              <th>状态</th>
              <th>发布版本</th>
              <th>更新于</th>
              <th>操作</th>
            </tr>
            </thead>
            <tbody>
            <tr v-for="item in filtered" :key="item.id">
              <td>
                <div class="catalog-name"><span v-if="item.type === 'AGENT'" class="catalog-table-avatar"><AgentAvatar
                    :resource="item" :size="18"/></span>
                  <button v-if="can(item,'VIEW') || can(item,'EDIT')" class="text-button"
                          @click="openEditor(item,!can(item,'EDIT'))"><strong>{{ item.name }}</strong></button>
                  <strong v-else>{{ item.name }}</strong></div>
                <small class="table-sub">{{ item.description || '尚未填写用途说明' }}</small></td>
              <td>{{ item.category || '—' }}<small class="table-sub">{{ (item.tags || []).join('、') }}</small></td>
              <td>{{ item.authorName || item.ownerId || '—' }}</td>
              <td>
                <template v-if="item.type === 'MODEL'">{{ modelValue(item, 'provider') || '未登记厂商' }} /
                  {{ modelValue(item, 'protocol') || '未登记协议' }}<small
                      class="table-sub">{{ modelValue(item, 'model') || '未登记模型 ID' }} ·
                    {{ modelCapabilities(item).join(' / ') || '未登记能力' }}</small><small class="table-sub">上下文 {{
                      modelValue(item, 'contextWindow') ? modelValue(item, 'contextWindow') + ' Token' : '未登记'
                    }}</small></template>
                <template v-else-if="catalogMode === 'WORKFLOW'">
                  {{ workflowNodes(item).length ? workflowNodes(item).length + ' 个节点' : '暂无节点摘要' }}<small
                    v-if="workflowNodes(item).length" class="table-sub">{{ workflowEdges(item).length }} 条连线</small>
                </template>
                <template v-else>{{ isWebSearch(item) ? '联网搜索' : typeLabel(item.type) }}</template>
              </td>
              <td>
                <StatusBadge :status="item.status"/>
              </td>
              <td>v{{ item.publishedVersion || 0 }}<small v-if="item.hasUnpublishedChanges"
                                                          class="table-sub">有未发布修改</small></td>
              <td>{{ formatDate(item.updatedAt) }}</td>
              <td>
                <div class="button-row">
                  <template v-if="item.type === 'SKILL' && can(item,'VIEW')">
                    <button type="button" class="text-button" @click="skillPreview = item">
                      <Icon name="FileSearch" :size="15"/>
                      预览文件
                    </button>
                    <button type="button" class="text-button"
                            :disabled="!!downloadingSkill || !item.config?.skillVersionId"
                            :title="!item.config?.skillVersionId ? '请先导入 Skill 包' : undefined"
                            @click="downloadSkill(item)">
                      <Icon :name="downloadingSkill === item.id ? 'LoaderCircle' : 'Download'"
                            :class="{ spin: downloadingSkill === item.id }" :size="15"/>
                      {{ downloadingSkill === item.id ? '下载中…' : '下载压缩包' }}
                    </button>
                  </template>
                  <button v-if="catalogMode === 'AGENT' && can(item,'USE')" class="text-button"
                          @click="runApplication(item)">开始对话
                  </button>
                  <button v-if="can(item,'VIEW') || can(item,'EDIT')" class="text-button"
                          @click="openEditor(item,!can(item,'EDIT'))">
                    {{ item.type === 'WORKFLOW' ? '打开画布' : can(item, 'EDIT') ? '配置' : '查看' }}
                  </button>
                  <button v-if="can(item,'PUBLISH')" class="text-button" @click="action(item,'publish')">发布</button>
                  <button v-if="can(item,'VIEW')" class="text-button" @click="showVersions(item)">版本</button>
                </div>
              </td>
            </tr>
            </tbody>
          </table>
        </div>
      </PageState>
      <Pagination v-model:page="page" v-model:page-size="pageSize" :total="total" :loading="loading" />
    </div>
  </div>
</div>
  <SkillPackagePreview v-if="skillPreview" :key="skillPreview.id" :resource="skillPreview"
                       @close="skillPreview = undefined"/>
<Modal v-if="editor" :title="editing ? `${readonly ? '查看' : '配置'} · ${editing.name}` : createLabel" wide :busy="saving" v-slot="{ close }" @close="editor = false"><p v-if="saving" class="notice-box">正在保存，请稍候…</p><AgentEditor v-if="(editing?.type || filter) === 'AGENT'" :key="editing ? `${editing.id}:${editing.recordVersion}` : 'new-agent'" :resource="editing" :readonly="readonly" :saving="saving" @save="save" @cancel="close" /><KnowledgeEditor v-else-if="(editing?.type || filter) === 'KNOWLEDGE'" :key="editing?.id || 'new-knowledge'" :resource="editing" :readonly="readonly" :saving="saving" @save="save" @cancel="close" /><ResourceEditor v-else :key="editing?.id || 'new-resource'" :resource="editing" :type="filter === 'ALL' ? undefined : filter" :readonly="readonly || saving" @save="save" @cancel="close" /></Modal>
<Modal v-if="modelWizard" title="添加模型 · 分步配置" wide :busy="saving" v-slot="{ close }" @close="modelWizard = false"><ModelWizard :saving="saving" @save="save" @cancel="close" /></Modal>
<Modal v-if="mcpImport" title="导入 MCP JSON 为草稿" wide v-slot="{ close }" @close="mcpImport = false"><McpImport @imported="reload" @cancel="close" /></Modal>
<Modal v-if="versionResource" :title="`${versionResource.name} · 发布版本`" @close="versionResource = undefined; ++versionsRequest"><PageState :loading="versionsLoading" :error="versionsError" @retry="loadVersions"><EmptyState v-if="!versions?.length" title="暂无发布版本" description="发布资源后将形成不可变快照。" /><div v-if="latestVersion" class="mt"><h3>当前草稿与最近发布版本比较</h3><p v-if="!draftChanges.length" class="hint">内容一致，没有未发布的修改。</p><details v-for="change in draftChanges" :key="change.key" class="record-details"><summary>{{ change.key }} 已修改</summary><p>已发布</p><pre>{{ pretty(change.published) }}</pre><p>当前草稿</p><pre>{{ pretty(change.draft) }}</pre></details></div><details v-for="version in versions" :key="version.publishedVersion || version.version || version.id" class="record-details"><summary>v{{ version.version || version.publishedVersion || version.data?.publishedVersion }} · {{ formatDate(version.publishedAt || version.createdAt) }}</summary><p>{{ version.versionNotes || '本版本未填写说明' }}</p><pre>{{ pretty(version) }}</pre></details></PageState><Pagination v-model:page="versionPage" v-model:page-size="versionPageSize" :total="versionTotal" :loading="versionsLoading" /></Modal>
<Modal v-if="debug" :title="`${debug.name} · ${debug.type === 'MODEL' ? '能力检查' : debug.type === 'MCP' ? '工具发现' : debug.type === 'HTTP_REQUEST' ? can(debug,'EDIT') ? '请求试跑' : 'HTTP 请求调用' : '调用调试'}`" wide @close="closeDebug"><div class="notice-box"><Icon name="Radio" /><p>调用实际后端能力；未配置、超时和权限错误会如实返回。关闭窗口仅停止观察。</p></div><JsonEditor v-if="['TOOL','SCRIPT'].includes(debug.type) || debug.type === 'HTTP_REQUEST' && can(debug,'EDIT')" v-model="debugArgs" label="调用参数" /><template v-if="debug.type === 'HTTP_REQUEST' && !can(debug,'EDIT')"><p v-if="debugHttpLoading" class="hint" role="status">正在读取已发布的调用契约…</p><p v-else-if="debugHttpError" class="text-danger" role="alert">无法读取输入契约：{{ debugHttpError }} <button class="text-button" type="button" @click="loadHttpCallContract(debug)">重试</button></p><SchemaInputForm v-if="debugHttpContract" v-model="debugHttpArguments" :schema="debugHttpContract.inputSchema || {}" @valid="debugHttpArgumentsValid=$event" /></template><div class="button-row mt"><template v-if="debug.type === 'HTTP_REQUEST' && can(debug,'EDIT')"><button class="button" :disabled="debugPreviewLoading || debugRunning" @click="previewHttpRequest"><Icon :name="debugPreviewLoading ? 'LoaderCircle' : 'Eye'" :class="{ spin: debugPreviewLoading }" />{{ debugPreviewLoading ? '生成预览…' : '预览请求' }}</button><button class="button primary" :disabled="debugRunning || debugPreviewLoading" @click="runDebug"><Icon :name="debugRunning ? 'LoaderCircle' : 'Play'" :class="{ spin: debugRunning }" />{{ debugRunning ? '执行中…' : '发送请求' }}</button></template><button v-else-if="debug.type === 'HTTP_REQUEST'" class="button primary" :disabled="debugRunning || debugHttpLoading || !debugHttpContract || !debugHttpArgumentsValid" @click="runDebug"><Icon :name="debugRunning ? 'LoaderCircle' : 'Play'" :class="{ spin: debugRunning }" />{{ debugRunning ? '调用中…' : '调用' }}</button><button v-else class="button primary" :disabled="debugRunning" @click="runDebug"><Icon :name="debugRunning ? 'LoaderCircle' : 'Play'" :class="{ spin: debugRunning }" />{{ debugRunning ? '执行中…' : '开始检查 / 调用' }}</button></div><div v-if="debugPreview" class="result-block"><strong>请求预览 · 凭证值已脱敏</strong><pre>{{ pretty(debugPreview) }}</pre></div><div v-if="debug.type === 'MCP' && discoveredTools.length" class="mt"><div class="button-row mb"><h3>远端工具调试</h3><button v-if="can(debug,'EDIT')" class="text-button" @click="saveDiscoveredTools">写入草稿允许列表</button></div><label class="field"><span>工具名称</span><UiSelect v-model="mcpToolName"><option v-for="tool in discoveredTools" :key="tool.name" :value="tool.name">{{ tool.name }} · {{ tool.description }}</option></UiSelect></label><JsonEditor v-model="debugArgs" label="工具业务参数" /><button class="button primary" :disabled="debugRunning || !can(debug,'USE')" @click="invokeMcp"><Icon name="Play" :size="15" />调用已发布工具</button><p class="hint mt">请先将所需工具加入 allowedTools 并发布。发现成功不代表执行权限已开放。</p></div><div v-if="debugResult" class="result-block"><pre>{{ pretty(debugResult) }}</pre></div><div v-for="(event,index) in debugEvents" :key="index" class="event-row"><span class="badge">{{ event.type }}</span><pre>{{ pretty(event.payload || event) }}</pre></div></Modal>
  <Modal v-if="packageKind" v-slot="{ close }"
         :busy="importing"
         :draft="{ packageName, packageOrg, fileName: packageFile?.name, fileSize: packageFile?.size, interpreter, argumentOrder }"
         :title="packageKind === 'script' ? '上传固定脚本版本' : '导入 Skill ZIP 包'" @close="packageKind = ''">
    <form @submit.prevent="doImport">
      <template v-if="packageKind === 'skill' && !packageResource"><label
          class="field"><span>新建 Skill 名称</span><input v-model="packageName" required></label>
        <div class="field"><span>维护组织</span>
          <OrganizationPicker v-model="packageOrg" label="维护组织" required/>
        </div>
      </template>
      <div class="upload-zone">
        <Icon :size="32" name="UploadCloud"/>
        <strong>选择{{ packageKind === 'script' ? '维护者固定脚本' : '完整 Skill ZIP 资源包' }}</strong><input
          :accept="packageKind === 'script' ? '.py,.js,.mjs,.sh' : '.zip'" required type="file"
          @change="packageFile = ($event.target as HTMLInputElement).files?.[0]"><small>{{
          packageFile?.name || '文件由服务端校验并形成版本'
        }}</small></div>
      <template v-if="packageKind === 'script'"><label class="field"><span>解释器</span>
        <UiSelect v-model="interpreter">
          <option>python3</option>
          <option>node</option>
          <option>bash</option>
        </UiSelect>
      </label><label class="field"><span>参数顺序（逗号分隔）</span><input v-model="argumentOrder"
                                                                         placeholder="inputFile,outputName"></label>
      </template>
      <div class="editor-actions">
        <button class="button" type="button" @click="close">取消</button>
        <button :disabled="importing || !packageFile" class="button primary">{{
            importing ? '上传中…' : '上传并登记'
          }}
        </button>
      </div>
    </form>
  </Modal>
</template>

<style scoped>
.catalog-page { min-width:0; }
.catalog-page .page-heading > div:first-child { max-width:680px; min-width:0; }

.catalog-layout {
  display: grid;
  grid-template-columns:160px minmax(0, 1fr);
  gap: 20px;
  align-items: start;
}
.mode-model .catalog-layout,.mode-agent .catalog-layout,.mode-workflow .catalog-layout { grid-template-columns:minmax(0,1fr); }

.catalog-rail {
  padding: 4px 0;
}
.rail-heading { display:flex; align-items:center; gap:9px; color:var(--text-secondary); padding:0 10px 17px; }
.rail-heading h2 { font-size:14px; }
.catalog-rail nav { display:grid; gap:5px; }

.catalog-rail nav button {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 40px;
  width: 100%;
  padding: 9px 10px;
  text-align: left;
  color: var(--text-secondary);
  background: transparent;
  border-radius: 6px;
}
.catalog-rail nav button > span { flex:1; min-width:0; }
.catalog-rail nav strong { display:block; font-size:13px; font-weight:550; }
.catalog-rail nav small { display:block; margin-top:5px; color:var(--muted); font-size:12px; line-height:1.6; }
.catalog-rail nav button > svg:last-child { color:var(--muted); }
.catalog-rail nav button:hover { background:var(--soft); }

.catalog-rail nav button.active {
  background: var(--surface);
  color: var(--text);
  box-shadow: inset 2px 0 var(--primary);
}
.catalog-main { min-width:0; }
.result-count { color:var(--muted); font-size:12px; flex-shrink:0; }
.result-count strong { font-weight:600; font-variant-numeric:tabular-nums; color:var(--text); }

.discovery-toolbar {
  padding: 18px 20px 14px;
  min-height: 0;
  gap: 10px;
  flex-wrap: wrap;
}
.discovery-toolbar .search-input { flex:1; width:auto; max-width:none; min-width:0; min-height:44px; }
.discovery-toolbar .search-input input { font-size:14px; min-width:0; }
.discovery-toolbar .segmented { margin-left:0; flex-shrink:0; }
.discovery-toolbar .icon-button { width:38px; height:38px; }
.catalog-filters { min-height:0; padding:0 24px 22px; gap:9px; border-bottom:1px solid var(--border); }
.catalog-filters :deep(.ui-select),.model-filters :deep(.ui-select) { max-width:100%; min-width:110px; flex:0 1 auto; }

.model-capability-tabs {
  display: flex;
  align-items: stretch;
  gap: 2px;
  min-width: 0;
  padding: 0 20px;
  border-bottom: 1px solid var(--border);
  overflow-x: auto;
  scrollbar-width: none;
}

.model-capability-tabs::-webkit-scrollbar {
  display: none;
}

.model-capability-tab {
  position: relative;
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 0 0 auto;
  min-height: 58px;
  padding: 10px 14px;
  color: var(--muted);
  background: transparent;
  border-radius: 0;
  font-size: 13px;
  white-space: nowrap;
  transition: color .18s, background .18s;
}

.model-capability-tab:hover {
  color: var(--text-secondary);
  background: var(--soft);
}

.model-capability-tab.active {
  color: var(--primary);
  font-weight: 600;
}

.model-capability-tab.active::after {
  content: "";
  position: absolute;
  right: 10px;
  bottom: -1px;
  left: 10px;
  height: 2px;
  background: var(--primary);
}

.model-capability-tab > svg {
  color: currentColor;
  flex-shrink: 0;
}

.capability-count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 22px;
  height: 22px;
  padding: 0 5px;
  border-radius: 999px;
  background: var(--soft);
  color: var(--muted);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  font-weight: 600;
}

.model-capability-tab.active .capability-count {
  background: var(--primary-soft);
  color: var(--primary);
}
.model-filters { min-height:0; padding:15px 24px; gap:10px; background:var(--soft); border-bottom:1px solid var(--border); }
.catalog-items { display:grid; gap:18px; padding:24px; grid-template-columns:repeat(2,minmax(0,1fr)); }

.catalog-item {
  display: flex;
  flex-direction: column;
  min-width: 0;
  padding: 22px 22px 0;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface);
  transition: border-color .15s;
}

.catalog-item:hover {
  border-color: color-mix(in srgb, var(--text-secondary) 35%, var(--border));
}
.catalog-item-top { display:flex; align-items:center; gap:10px; margin-bottom:18px; }

.catalog-item-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 36px;
  height: 36px;
  border-radius: 6px;
  background: var(--soft);
  color: var(--text-secondary);
  font-size: 24px;
}
.catalog-item-icon > span[role="img"] { display:block; max-width:100%; overflow:hidden; text-overflow:ellipsis; white-space:nowrap; line-height:1.25; }
.catalog-item-icon > .catalog-text-icon { font-size:16px; }

.catalog-item-icon.knowledge, .catalog-item-icon.graph {
  background: var(--soft);
  color: var(--text-secondary);
}

.catalog-item-heading {
  min-width: 0;
  flex: 1;
}

.catalog-kind {
  display: block;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
  margin-top: 3px;
}
.catalog-item h3 { font-size:17px; font-weight:600; line-height:1.5; overflow-wrap:anywhere; }
.catalog-item h3 button { color:inherit; background:transparent; padding:0; text-align:left; line-height:inherit; font:inherit; overflow-wrap:anywhere; }
.catalog-item h3 button:hover { color:var(--primary-ink); }
.catalog-purpose { margin-top:10px; margin-bottom:18px; min-height:46px; color:var(--text-secondary); font-size:13px; line-height:1.8; overflow-wrap:anywhere; }
.catalog-tags { display:flex; flex-wrap:wrap; align-items:center; gap:6px; margin-bottom:14px; }
.catalog-tags .badge { max-width:100%; white-space:normal; overflow-wrap:anywhere; }

.category-badge {
  color: var(--text-secondary);
  background: var(--soft);
}
.catalog-item-facts { display:flex; align-items:center; gap:10px; flex-wrap:wrap; font-size:12px; color:var(--muted); }
.catalog-version { color:var(--muted); font-size:12px; }
.unpublished-label { font-size:12px; color:var(--warning); }
.dependency-count { margin-left:auto; }
.catalog-maintainer { display:flex; flex-wrap:wrap; gap:6px 16px; margin-top:auto; padding-top:15px; padding-bottom:16px; color:var(--muted); font-size:12px; overflow-wrap:anywhere; }
.catalog-item-actions { display:flex; align-items:center; flex-wrap:wrap; gap:4px 17px; border-top:1px solid var(--border); padding:8px 0; min-height:53px; }
.catalog-item-actions .text-button,.catalog-maintenance-actions .text-button { min-height:32px; color:var(--primary-ink); }
.catalog-item-actions .canvas-entry { color:var(--primary-ink); border-color:color-mix(in srgb,var(--primary) 25%,var(--border)); background:var(--primary-soft); margin-right:auto; }
.catalog-maintenance-actions { display:flex; align-items:center; flex-wrap:wrap; gap:2px 14px; padding:7px 0; border-top:1px dashed var(--border); }
.catalog-maintenance-actions :deep(.button) { min-height:32px; }
.favorite-button { margin-left:auto; }
.favorited { color:var(--warning); background:var(--warning-soft); }
.favorited:hover { color:var(--warning); }
.items-agent { grid-template-columns:repeat(3,minmax(0,1fr)); }
.items-agent .catalog-item { padding-top:26px; }
.items-agent .catalog-item-top { align-items:start; }
.items-agent .catalog-item-icon { width:54px; height:54px; border-radius:16px; }
.items-agent .catalog-kind { margin-top:8px; }
.agent-entry { display:flex; align-items:center; flex-wrap:wrap; gap:12px; margin:0 0 20px; }
.agent-entry .button { min-height:42px; }
.agent-dependencies { font-size:12px; color:var(--muted); }
.workflow-preview { border:1px solid var(--border); border-radius:9px; background:var(--soft); padding:14px; margin-bottom:18px; }
.workflow-preview-heading { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:7px; margin-bottom:12px; font-size:12px; color:var(--muted); }
.workflow-preview-heading > span:first-child { font-weight:550; color:var(--text-secondary); }
.workflow-nodes { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:8px; margin:0; padding:0; list-style:none; }
.workflow-nodes li { display:flex; align-items:center; gap:7px; padding:9px; background:var(--surface); border:1px solid var(--border); border-radius:7px; font-size:12px; color:var(--text-secondary); min-width:0; }
.workflow-nodes li span { overflow-wrap:anywhere; min-width:0; }
.workflow-nodes li svg { color:var(--primary-ink); }
.workflow-nodes li.remaining-nodes { background:transparent; border:0; color:var(--muted); }
.workflow-no-preview { display:flex; align-items:center; gap:10px; font-size:12px; color:var(--muted); min-height:60px; }
.mode-model .page-heading { margin-bottom:20px; }
.mode-model .discovery-toolbar { padding-top:20px; padding-bottom:12px; }
.mode-model .model-filters { padding-top:0; padding-bottom:16px; background:transparent; gap:8px; }
.mode-model .model-filters :deep(.ui-select) { min-width:110px; flex:1 1 110px; max-width:170px; }
.mode-model .model-filters .button { min-height:36px; }
.model-extra-filters { padding:0; min-width:0; }
.model-extra-filters summary,.model-management summary { display:list-item; margin:0; padding:8px 4px; font-size:12px; line-height:20px; color:var(--primary-ink); cursor:pointer; }
.model-extra-filters summary span { color:var(--muted); }
.model-extra-filters > div { display:flex; flex-wrap:wrap; gap:8px; padding:7px 0 0; }
.model-extra-filters > div :deep(.ui-select) { min-width:120px; }
.items-model { grid-template-columns:minmax(0,1fr); gap:12px; padding-top:18px; }
.items-model .catalog-item { display:grid; grid-template-columns:minmax(0,1fr) minmax(0,1.7fr); gap:12px 24px; padding:18px 20px 0; }
.model-identity { display:flex; align-items:start; gap:12px; min-width:0; }
.model-identity > div { min-width:0; }
.model-identity .catalog-item-icon { width:38px; height:38px; border-radius:10px; }
.model-provider { display:block; color:var(--accent-ink); font-size:12px; font-weight:550; margin-bottom:3px; overflow-wrap:anywhere; }
.model-identity h3 { font-size:16px; }
.model-identity p { font-size:12px; line-height:1.7; color:var(--muted); margin-top:5px; overflow-wrap:anywhere; }
.model-tags { margin:8px 0 0; gap:5px; }
.model-tags .badge { padding-block:2px; }
.connection-details { display:grid; grid-template-columns:minmax(0,1.2fr) minmax(0,1fr); align-content:start; gap:12px 22px; margin:0; }
.connection-details > div { min-width:0; }
.connection-details dt,.detail-label { font-size:12px; color:var(--muted); }
.connection-details dd { font-size:13px; color:var(--text-secondary); margin:4px 0 0; overflow-wrap:anywhere; }
.connection-details code { font-size:13px; }
.model-capabilities .catalog-tags { margin:4px 0 0; gap:5px; }
.model-capabilities .badge { padding:2px 6px; }
.model-publication { display:flex; align-items:center; flex-wrap:wrap; gap:6px 10px; grid-column:1; grid-row:2; border-top:1px solid var(--border); padding:8px 0; color:var(--muted); }
.model-publication .icon-button { margin-left:auto; }
.model-author { font-size:12px; overflow-wrap:anywhere; }
.items-model .catalog-item-actions { grid-column:2; grid-row:2; min-height:0; padding:8px 0; margin:0; justify-content:flex-end; align-content:center; gap:4px 16px; }
.model-management { padding:0; }
.model-management summary { min-height:32px; padding:6px 2px; }
.model-management > div { display:flex; flex-wrap:wrap; gap:12px; padding:4px 0; }
.model-management :deep(.button) { min-height:32px; }
.catalog-table { max-width:100%; }
.catalog-name { display:flex; align-items:center; gap:9px; }
.catalog-table-avatar { display:inline-flex; width:28px; height:28px; border-radius:8px; background:var(--soft); font-size:20px; flex-shrink:0; }
.catalog-table .table-sub { white-space:normal; overflow-wrap:anywhere; min-width:140px; }
.catalog-table .button-row { flex-wrap:wrap; }
/* 深链接命中的使用资源保留可见焦点，支持仅 USE 身份定位。 */
.route-resource-focus { outline:2px solid var(--primary); outline-offset:3px; }
@media (min-width:1440px) { .items-catalog { grid-template-columns:repeat(2,minmax(0,1fr)); } }
@media (max-width:1250px) {
  .catalog-layout {
    grid-template-columns:152px minmax(0, 1fr);
    gap: 18px;
  }
  .catalog-rail { padding-inline:8px; }
  .catalog-rail nav button { gap:8px; padding-inline:8px; }
  .catalog-rail nav button > svg:last-child { display:none; }
  .items-catalog { grid-template-columns:minmax(0,1fr); }
  .items-agent { grid-template-columns:repeat(2,minmax(0,1fr)); }
  .catalog-item { padding-inline:18px; }
}
@media (max-width:1024px) {
  .items-model .catalog-item { grid-template-columns:minmax(0,1fr) minmax(0,1.25fr); gap:12px 20px; }
  .model-publication { grid-column:1 / -1; grid-row:2; padding-bottom:0; }
  .items-model .catalog-item-actions { grid-column:1 / -1; grid-row:3; justify-content:flex-start; border-top:0; padding-top:0; margin-top:-8px; }
  .mode-model .model-filters :deep(.ui-select) { max-width:none; }
}
@media (max-width:900px) {
  .catalog-layout { grid-template-columns:minmax(0,1fr); }
  .catalog-rail { padding:15px; }
  .rail-heading { padding:0 0 12px; }
  .catalog-rail nav { grid-template-columns:repeat(4,minmax(0,1fr)); gap:8px; }
  .catalog-rail nav button { min-height:44px; gap:7px; padding:10px 8px; background:var(--soft); }
  .catalog-rail nav strong { font-size:12px; }
  .catalog-rail nav button.active { box-shadow:inset 0 -2px var(--primary); }
  .items-catalog { grid-template-columns:repeat(2,minmax(0,1fr)); }
  .items-workflow { grid-template-columns:minmax(0,1fr); }
}
@media (max-width:600px) {
  .catalog-page .page-heading { align-items:flex-start; }
  .catalog-page .page-heading > .button-row { gap:8px; }
  .catalog-page .page-heading .button { min-height:44px; font-size:12px; padding-inline:11px; }
  .catalog-layout { gap:14px; }
  .catalog-rail nav { grid-template-columns:repeat(2,minmax(0,1fr)); }
  .result-count { margin-top:9px; }
  .discovery-toolbar { padding:0 16px 14px; flex-wrap:wrap; }
  .discovery-toolbar .search-input { flex-basis:100%; }
  .discovery-toolbar .search-input input { font-size:16px; }
  .discovery-toolbar .segmented { margin-left:auto; }
  .discovery-toolbar .segmented button { min-width:44px; min-height:38px; }
  .discovery-toolbar .icon-button { width:44px; height:44px; }
  .catalog-filters,.model-filters { padding-inline:16px; }

  .model-capability-tabs {
    padding-inline: 16px;
  }

  .model-capability-tab {
    min-height: 54px;
    padding-inline: 12px;
  }
  .catalog-filters :deep(.ui-select),.model-filters :deep(.ui-select) { flex:1 1 120px; min-width:0; }
  .catalog-filters :deep(.ui-select-trigger),.model-filters :deep(.ui-select-trigger) { min-height:44px; }
  .catalog-filters .button { min-height:44px; }
  .catalog-items { grid-template-columns:minmax(0,1fr); padding:16px; gap:14px; }
  .catalog-item { padding:18px 16px 0; }
  .catalog-item .icon-button { width:44px; height:44px; }
  .catalog-purpose { font-size:14px; min-height:0; }
  .catalog-item-actions,.catalog-maintenance-actions { gap:4px 17px; }
  .catalog-item-actions .text-button,.catalog-maintenance-actions .text-button,.catalog-maintenance-actions :deep(.button) { min-height:44px; }
  .catalog-item h3 button { min-height:32px; }
  .agent-entry .button { min-height:44px; }
  .mode-model .discovery-toolbar { padding-top:16px; }
  .mode-model .discovery-toolbar .result-count { margin:0 auto 0 0; order:1; }
  .mode-model .discovery-toolbar .segmented { order:2; margin-left:0; }
  .mode-model .discovery-toolbar > .icon-button { order:3; }
  .mode-model .model-filters :deep(.ui-select) { flex-basis:120px; min-width:0; }
  .mode-model .model-filters :deep(.ui-select-trigger),.mode-model .model-filters .button { min-height:44px; }
  .model-extra-filters summary,.model-management summary { min-height:44px; padding-block:12px; }
  .model-extra-filters > div { width:100%; }
  .items-model .catalog-item { grid-template-columns:minmax(0,1fr); padding:18px 16px 0; gap:16px; }
  .connection-details { grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px 16px; }
  .connection-details > div:first-child { grid-column:1 / -1; }
  .model-publication { grid-column:1; grid-row:auto; padding-top:12px; }
  .model-publication .icon-button { margin-left:auto; }
  .items-model .catalog-item-actions { grid-column:1; grid-row:auto; padding-top:0; margin-top:-10px; gap:4px 18px; }
  .model-management :deep(.button),.model-management .text-button { min-height:44px; }
  .workflow-nodes { grid-template-columns:minmax(0,1fr); }
  .catalog-table .text-button { min-height:44px; }
}
@media (prefers-reduced-motion:reduce) { .catalog-item { transition:none; } }
/* 目录采用中等密度与自适应列宽；模型接入列表沿用独立布局。 */
.catalog-page:not(.mode-model) .page-heading { margin-bottom:18px; }
.catalog-page:not(.mode-model) .catalog-layout { gap:16px; }

.catalog-page:not(.mode-model) .catalog-rail {
  padding: 4px 0;
}
.catalog-page:not(.mode-model) .rail-heading { gap:8px; padding:0 9px 12px; }
.catalog-page:not(.mode-model) .rail-heading h2 { font-size:13px; }
.catalog-page:not(.mode-model) .catalog-rail nav { gap:3px; }

.catalog-page:not(.mode-model) .catalog-rail nav button {
  min-height: 42px;
  padding: 9px;
  gap: 8px;
}
.catalog-page:not(.mode-model) .catalog-rail nav small { margin-top:3px; }

.catalog-page:not(.mode-model) .discovery-toolbar {
  padding: 18px 20px 12px;
  gap: 10px;
}
.catalog-page:not(.mode-model) .catalog-filters { padding:0 20px 18px; gap:10px; }

.catalog-page:not(.mode-model) .catalog-items {
  padding: 20px;
  gap: 14px;
}
.catalog-page:not(.mode-model) .items-catalog,
.catalog-page:not(.mode-model) .items-web_search { grid-template-columns:repeat(auto-fill,minmax(min(100%,300px),1fr)); }
.catalog-page:not(.mode-model) .items-agent { grid-template-columns:repeat(auto-fill,minmax(min(100%,300px),1fr)); }
.catalog-page:not(.mode-model) .items-workflow { grid-template-columns:repeat(auto-fill,minmax(min(100%,380px),1fr)); }

.catalog-page:not(.mode-model) .catalog-item {
  padding: 18px 18px 0;
  border-radius: 8px;
}

.catalog-page:not(.mode-model) .catalog-item-top {
  gap: 12px;
  margin-bottom: 8px;
  align-items: center;
}

.catalog-page:not(.mode-model) .catalog-item-icon {
  width: 36px;
  height: 36px;
  border-radius: 6px;
  font-size: 24px;
}
.catalog-page:not(.mode-model) .catalog-item-icon :deep(svg) { width:22px; height:22px; }

.catalog-page:not(.mode-model) .catalog-kind {
  font-size: 12px;
  line-height: 1.5;
  margin-top: 3px;
}
.catalog-page:not(.mode-model) .catalog-item h3 { font-size:16px; line-height:1.5; }
.catalog-page:not(.mode-model) .catalog-purpose { margin:8px 0 14px; min-height:0; font-size:13px; line-height:1.7; }
.catalog-page:not(.mode-model) .catalog-tags { gap:6px; margin-bottom:12px; }
.catalog-page:not(.mode-model) .catalog-item :deep(.badge) { font-size:11px; padding:3px 7px; line-height:16px; max-width:100%; white-space:normal; overflow-wrap:anywhere; }
.catalog-page:not(.mode-model) .catalog-tags .badge { flex:0 0 auto; }
.catalog-page:not(.mode-model) .catalog-item-facts { gap:6px 8px; font-size:12px; }
.catalog-page:not(.mode-model) .catalog-maintainer { gap:5px 14px; padding-top:12px; padding-bottom:12px; }
.catalog-page:not(.mode-model) .catalog-item-actions { gap:3px 14px; min-height:44px; padding:6px 0; }
.catalog-page:not(.mode-model) .catalog-item-actions .text-button { min-height:32px; font-size:12px; }
.catalog-page:not(.mode-model) .catalog-item-actions .canvas-entry { min-height:32px; padding:5px 10px; font-size:12px; }
.catalog-page:not(.mode-model) .catalog-maintenance-actions { gap:3px 14px; padding:4px 0; }
.catalog-page:not(.mode-model) .catalog-maintenance-actions .text-button { min-height:32px; font-size:12px; }
.catalog-page:not(.mode-model) .catalog-maintenance-actions :deep(.button) { min-height:32px; padding:4px 10px; font-size:12px; }

.catalog-page:not(.mode-model) .catalog-item .icon-button {
  width: 34px;
  height: 34px;
  flex-shrink: 0;
}
.catalog-page:not(.mode-model) .agent-entry { gap:10px; margin-bottom:14px; }
.catalog-page:not(.mode-model) .agent-entry .button { min-height:38px; padding:7px 12px; font-size:13px; gap:7px; }
.catalog-page:not(.mode-model) .workflow-preview { padding:12px; margin-bottom:14px; border-radius:9px; }
.catalog-page:not(.mode-model) .workflow-preview-heading { gap:6px; margin-bottom:10px; }
.catalog-page:not(.mode-model) .workflow-nodes { gap:8px; }
.catalog-page:not(.mode-model) .workflow-nodes li { padding:8px; gap:6px; }
.catalog-page:not(.mode-model) .workflow-no-preview { min-height:44px; gap:8px; }

/* 智能体以名称和用途为主，状态与维护操作位于卡片下方。 */
.catalog-page.mode-agent .catalog-item {
  padding: 20px 20px 0;
  border-radius: 8px;
}

.catalog-page.mode-agent .catalog-item-top {
  margin-bottom: 8px;
}

.catalog-page.mode-agent .catalog-item-icon {
  width: 40px;
  height: 40px;
  border-radius: 6px;
}
.catalog-page.mode-agent .catalog-item-icon :deep(svg) { width:26px; height:26px; }

.catalog-page.mode-agent .catalog-item h3 {
  font-size: 16px;
}

.catalog-page.mode-agent .catalog-purpose {
  margin: 6px 0 16px;
  font-size: 13px;
}
.catalog-page.mode-agent .agent-entry { margin-bottom:16px; }
.catalog-page.mode-agent .agent-entry .button { min-height:42px; padding:9px 14px; }
/* 工作流略收紧节点区与上下留白，保持内容自然换行。 */
.catalog-page.mode-workflow .catalog-item { padding:16px 16px 0; }
.catalog-page.mode-workflow .catalog-item-top { margin-bottom:12px; }

.catalog-page.mode-workflow .catalog-item-icon {
  width: 36px;
  height: 36px;
  border-radius: 6px;
}
.catalog-page.mode-workflow .catalog-purpose { margin-bottom:12px; }
.catalog-page.mode-workflow .workflow-preview { padding:10px; margin-bottom:12px; }
.catalog-page.mode-workflow .workflow-preview-heading { margin-bottom:8px; }
.catalog-page.mode-workflow .workflow-nodes { gap:6px; }
.catalog-page.mode-workflow .workflow-nodes li { padding:6px; }
.catalog-page.mode-workflow .catalog-maintainer { padding-top:10px; padding-bottom:10px; }
.catalog-page.mode-workflow .catalog-item-actions { min-height:40px; padding:4px 0; }
@media (max-width:900px) {
  .catalog-page:not(.mode-model) .catalog-rail nav button { min-height:44px; }
}
@media (max-width:600px) {
  .catalog-page:not(.mode-model) .catalog-items { grid-template-columns:minmax(0,1fr); padding:14px; gap:14px; }
  .catalog-page:not(.mode-model) .discovery-toolbar { padding-inline:14px; }
  .catalog-page:not(.mode-model) .catalog-filters { padding-inline:14px; }
  .catalog-page:not(.mode-model) .catalog-item { padding:16px 16px 0; }
  .catalog-page.mode-agent .catalog-item { padding:18px 18px 0; }
  .catalog-page:not(.mode-model) .catalog-item .icon-button { width:44px; height:44px; }
  .catalog-page:not(.mode-model) .catalog-item h3 button { min-height:32px; }
  .catalog-page:not(.mode-model) .catalog-item-actions .text-button,
  .catalog-page:not(.mode-model) .catalog-item-actions .canvas-entry,
  .catalog-page:not(.mode-model) .catalog-maintenance-actions .text-button,
  .catalog-page:not(.mode-model) .catalog-maintenance-actions :deep(.button),
  .catalog-page:not(.mode-model) .agent-entry .button { min-height:44px; }
}
</style>
