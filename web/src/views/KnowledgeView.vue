<script setup lang="ts">
// 知识库以卡片目录进入独立详情，文档、检索和处理任务继续使用同一套真实接口。
import {computed, onMounted, onUnmounted, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import Icon from '../components/Icon.vue'
import Pagination from '../components/Pagination.vue'
import PageState from '../components/PageState.vue'
import EmptyState from '../components/EmptyState.vue'
import Modal from '../components/Modal.vue'
import StatusBadge from '../components/StatusBadge.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import KnowledgeEditor from '../components/KnowledgeEditor.vue'
import {api, ApiError, apiPage, copy, report, resourcesByIds, upload} from '../lib/api'
import {canDeleteResource, state, toast} from '../lib/state'
import {readPageState, writePageState} from '../lib/pageState'
import type {KnowledgeUploadItem} from '../lib/knowledgeUploads'
import {uploadKnowledgeSelection} from '../lib/knowledgeUploads'
import type {Json, Resource} from '../lib/types'
import {can, formatDate, pretty} from '../lib/types'

const route = useRoute(), router = useRouter()
const selected = computed(() => typeof route.params.id === 'string' ? route.params.id : '')
const spaces = ref<Resource[]>([]), models = ref<Resource[]>([]), documents = ref<Json[]>([]), jobs = ref<Json[]>([])
const loading = ref(false), catalogLoading = ref(false), error = ref(''), catalogError = ref(''), tab = ref(route.query.tab === 'jobs' ? 'jobs' : 'documents')
const catalogPage = ref(1), catalogPageSize = ref(12), catalogTotal = ref(0), catalogSearch = ref(''), selectedSpace = ref<Resource>()
const documentPage = ref(1), documentPageSize = ref(20), documentTotal = ref(0), documentSearch = ref(''), jobPage = ref(1), jobPageSize = ref(20), jobTotal = ref(0), jobQuery = ref(''), jobSearch = ref(''), jobStatus = ref('ALL')
const chunkPage = ref(1), chunkPageSize = ref(20), chunkTotal = ref(0), chunkQuery = ref(''), chunkSearch = ref('')
const versionDocument = ref<Json>(), documentVersions = ref<Json[]>([]), versionPage = ref(1), versionPageSize = ref(20), versionTotal = ref(0), versionsLoading = ref(false), versionsError = ref('')
const query = ref(''), typeFilter = ref('ALL'), fileQuery = ref(''), fileStatus = ref('ALL'), fileSort = ref('NEWEST')
const editor = ref(false), editing = ref<Resource>(), saving = ref(false), uploading = ref(false), publishing = ref(false)
const deletionTarget = ref<Resource>(), deleting = ref(false), deletionError = ref('')
const searchQuery = ref(''), topK = ref(5), results = ref<Json[]>([]), searching = ref(false), searched = ref(false)
const chunks = ref<Json[]>(), chunkDocument = ref<Json>(), chunksLoading = ref(false), chunksError = ref('')
const statistics = ref<Json>({}), catalogStatistics = ref<Record<string, Json>>({}), catalogStatErrors = ref<Record<string, string>>({})
const searchMode = ref(''), searchWarnings = ref<Json[]>([]), uploadItems = ref<KnowledgeUploadItem[]>([])
const space = computed(() => selectedSpace.value?.id === selected.value ? selectedSpace.value : spaces.value.find(item => item.id === selected.value))
const readable = computed(() => can(space.value, 'VIEW'))
// 目录与文档筛选由服务端完成，浏览器只展示返回页。
const filteredSpaces = computed(() => spaces.value)
const filteredDocuments = computed(() => documents.value)
const knownDocumentStatuses = ref(['PENDING', 'QUEUED', 'PROCESSING', 'RUNNING', 'READY', 'INDEXED', 'FAILED', 'INTERRUPTED'])
const documentStatuses = computed(() => [...new Set([...knownDocumentStatuses.value, ...documents.value.map(doc => String(doc.status || ''))])].filter(Boolean))
const activeJobs = computed(() => jobs.value.filter(job => ['RUNNING', 'QUEUED'].includes(job.status)).length)
const activeJobTotal = ref(0)
let spaceRequest = 0, searchRequest = 0, chunkRequest = 0, catalogRequest = 0, catalogStatsRequest = 0, editorRequest = 0, versionsRequest = 0, progressInFlight = false
let catalogTimer: ReturnType<typeof setTimeout> | undefined, documentTimer: ReturnType<typeof setTimeout> | undefined, jobTimer: ReturnType<typeof setTimeout> | undefined, chunkTimer: ReturnType<typeof setTimeout> | undefined, progressTimer: ReturnType<typeof setInterval> | undefined

// 在注册查询watcher前恢复目录条件；缓存仅含筛选和页码，返回时仍重新请求真实数据。
const catalogUserId = String(state.actor?.userId || '')
type CatalogState = { query: string; typeFilter: string; page: number; pageSize: number }
const catalogState = readPageState<CatalogState>(catalogUserId, '/knowledge')
query.value = catalogState.query ?? ''; catalogSearch.value = query.value.trim(); typeFilter.value = catalogState.typeFilter ?? 'ALL'
catalogPage.value = catalogState.page ?? 1; catalogPageSize.value = catalogState.pageSize ?? 12
watch([query, typeFilter, catalogPage, catalogPageSize], () => {
  if (selected.value) return
  // 输入尚在防抖时保存第一页，避免返回后将新搜索词套用到旧页码。
  writePageState(catalogUserId, '/knowledge', { query: query.value, typeFilter: typeFilter.value, page: query.value.trim() !== catalogSearch.value ? 1 : catalogPage.value, pageSize: catalogPageSize.value })
}, { flush: 'sync' })

// 文件数来自已有统计接口；无权限或读取失败时不伪造为零，也不阻断卡片目录。
async function loadCatalogStatistics() {
  const version = ++catalogStatsRequest
  await Promise.all(spaces.value.filter(item => can(item, 'VIEW') || can(item, 'USE')).map(async item => {
    try { const value = await api(`/knowledge-spaces/${item.id}/statistics`); if (version === catalogStatsRequest) { catalogStatistics.value[item.id] = value; delete catalogStatErrors.value[item.id] } }
    catch (cause) { if (version === catalogStatsRequest) catalogStatErrors.value[item.id] = (cause as Error).message }
  }))
}
/** 知识库目录按类型和关键词分页，统计仅补充当前页卡片。 */
async function loadCatalog() {
  const request = ++catalogRequest
  catalogLoading.value = true; catalogError.value = ''
  try {
    const result = await apiPage<Resource>('/resources', { page: catalogPage.value, pageSize: catalogPageSize.value, type: 'KNOWLEDGE', actions: 'USE,VIEW,EDIT,PUBLISH,ASSIGN', q: catalogSearch.value, retrievalMode: typeFilter.value === 'ALL' ? undefined : typeFilter.value })
    if (request !== catalogRequest || selected.value) return
    catalogTotal.value = result.total
    if (catalogPage.value > Math.max(1, result.totalPages)) { catalogPage.value = Math.max(1, result.totalPages); return }
    spaces.value = result.items; void loadCatalogStatistics()
    // 卡片只回显当前页明确配置的模型名，未配置时不请求模型目录。
    void resourcesByIds(result.items.map(item => item.config?.embeddingModelId)).then(items => {
      if (request === catalogRequest && !selected.value) models.value = items
    }).catch(report)
  } catch (cause) { if (request === catalogRequest) { catalogError.value = (cause as Error).message; report(cause) } }
  finally { if (request === catalogRequest) catalogLoading.value = false }
}
/** 详情精确读取目标，目录翻页和筛选不影响已授权知识库的独立路由。 */
async function load() {
  if (!selected.value) { await loadCatalog(); return }
  await loadSpace(true, true)
}
// 切换知识库后只接收当前路由的响应，旧详情、任务和切片不能覆盖新页面。
async function loadSpace(showLoading = true, refreshResource = false) {
  if (!showLoading && progressInFlight) return
  const id = selected.value, version = ++spaceRequest
  if (!id) return
  if (!showLoading) progressInFlight = true
  if (showLoading) loading.value = true
  error.value = ''
  try {
    const target = !refreshResource && space.value ? space.value : await api<Resource>(`/resources/${encodeURIComponent(id)}`)
    if (version !== spaceRequest || selected.value !== id) return
    selectedSpace.value = target
    const mayRead = can(target, 'VIEW')
    // 活动任务计数独立于当前文档页和任务筛选，翻页不会中断后台进度观察。
    const data = await Promise.all([(mayRead || can(target, 'USE')) ? api<Json>(`/knowledge-spaces/${id}/statistics`) : Promise.resolve({}), mayRead ? apiPage<Json>(`/knowledge-spaces/${id}/documents`, { page: documentPage.value, pageSize: documentPageSize.value, q: documentSearch.value, status: fileStatus.value === 'ALL' ? undefined : fileStatus.value, sort: fileSort.value }) : Promise.resolve({ items: [], total: 0, totalPages: 1 }), mayRead ? apiPage<Json>('/jobs', { resourceId: id, page: jobPage.value, pageSize: jobPageSize.value, q: jobSearch.value, status: jobStatus.value === 'ALL' ? undefined : jobStatus.value }) : Promise.resolve({ items: [], total: 0, totalPages: 1 }), mayRead ? apiPage<Json>('/jobs', { resourceId: id, page: 1, pageSize: 1, status: 'RUNNING' }) : Promise.resolve({ total: 0 }), mayRead ? apiPage<Json>('/jobs', { resourceId: id, page: 1, pageSize: 1, status: 'QUEUED' }) : Promise.resolve({ total: 0 })])
    if (version !== spaceRequest || selected.value !== id) return
    statistics.value = data[0]; catalogStatistics.value[id] = data[0]
    documents.value = data[1].items; documentTotal.value = data[1].total; jobs.value = data[2].items; jobTotal.value = data[2].total
    activeJobTotal.value = data[3].total + data[4].total
    if (documentPage.value > Math.max(1, data[1].totalPages)) documentPage.value = Math.max(1, data[1].totalPages)
    if (jobPage.value > Math.max(1, data[2].totalPages)) jobPage.value = Math.max(1, data[2].totalPages)
    if (!mayRead) tab.value = 'search'
  } catch (cause) { if (version === spaceRequest && selected.value === id) { error.value = (cause as Error).message; report(cause) } }
  finally { if (!showLoading) progressInFlight = false; if (version === spaceRequest) loading.value = false }
}
/** 筛选变更统一回到第一页，文本输入只在停顿后提交。 */
function resetCatalog() { if (!selected.value) { if (catalogPage.value === 1) void loadCatalog(); else catalogPage.value = 1 } }
function resetDocuments() { if (selected.value) { if (documentPage.value === 1) void loadSpace(); else documentPage.value = 1 } }
function resetJobs() { if (selected.value) { if (jobPage.value === 1) void loadSpace(); else jobPage.value = 1 } }
watch(query, value => { clearTimeout(catalogTimer); ++catalogRequest; catalogTimer = setTimeout(() => { const text = value.trim(); if (catalogSearch.value === text) resetCatalog(); else catalogSearch.value = text }, 250) })
watch(fileQuery, value => { clearTimeout(documentTimer); ++spaceRequest; documentTimer = setTimeout(() => { const text = value.trim(); if (documentSearch.value === text) resetDocuments(); else documentSearch.value = text }, 250) })
watch(jobQuery, value => { clearTimeout(jobTimer); ++spaceRequest; jobTimer = setTimeout(() => { const text = value.trim(); if (jobSearch.value === text) resetJobs(); else jobSearch.value = text }, 250) })
watch([catalogSearch, typeFilter, catalogPageSize], resetCatalog)
watch(catalogPage, () => { if (!selected.value) void loadCatalog() })
watch([documentSearch, fileStatus, fileSort, documentPageSize], resetDocuments)
watch(documentPage, () => { if (selected.value) void loadSpace() })
watch([jobSearch, jobStatus, jobPageSize], resetJobs)
watch(jobPage, () => { if (selected.value) void loadSpace() })
onMounted(() => {
  void load()
  // 保留处理进度观察，不对后台任务执行增加任何新的前置条件。
  progressTimer = setInterval(() => { if (selected.value && !loading.value && !progressInFlight && (activeJobTotal.value || activeJobs.value || documents.value.some(doc => ['PENDING', 'QUEUED', 'PROCESSING', 'RUNNING'].includes(doc.status)))) void loadSpace(false) }, 3000)
})
watch(selected, () => {
  ++spaceRequest; ++searchRequest; ++chunkRequest; ++catalogRequest; ++versionsRequest; loading.value = false; catalogLoading.value = false; error.value = ''; catalogError.value = ''; selectedSpace.value = undefined; statistics.value = {}; documents.value = []; jobs.value = []; activeJobTotal.value = 0
  clearTimeout(documentTimer); clearTimeout(jobTimer); clearTimeout(chunkTimer)
  results.value = []; searched.value = false; searching.value = false; searchWarnings.value = []; searchMode.value = ''; chunkDocument.value = undefined; versionDocument.value = undefined
  fileQuery.value = ''; documentSearch.value = ''; fileStatus.value = 'ALL'; jobQuery.value = ''; jobSearch.value = ''; jobStatus.value = 'ALL'; documentPage.value = 1; jobPage.value = 1; uploadItems.value = []; tab.value = route.query.tab === 'jobs' ? 'jobs' : 'documents'
  void load()
})
watch(() => route.query.tab, value => { if (value === 'jobs' && readable.value) tab.value = 'jobs' })
onUnmounted(() => { ++spaceRequest; ++searchRequest; ++chunkRequest; ++catalogRequest; ++catalogStatsRequest; ++editorRequest; ++versionsRequest; clearTimeout(catalogTimer); clearTimeout(documentTimer); clearTimeout(jobTimer); clearTimeout(chunkTimer); clearInterval(progressTimer) })
function openSpace(item: Resource, jobsTab = false) { void router.push({ path: `/knowledge/${encodeURIComponent(item.id)}`, query: jobsTab ? { tab: 'jobs' } : {} }) }
function configure(item?: Resource) { ++editorRequest; editing.value = item; editor.value = true }
function closeEditor() { ++editorRequest; editor.value = false }

function confirmSpaceDeletion(item: Resource) {
  deletionError.value = ''
  deletionTarget.value = item
}

async function removeSpace() {
  const item = deletionTarget.value
  if (!item || deleting.value) return
  deleting.value = true
  deletionError.value = ''
  try {
    await api(`/resources/${encodeURIComponent(item.id)}`, 'DELETE')
    deletionTarget.value = undefined
    toast('知识库已删除')
    await loadCatalog()
  } catch (cause) {
    deletionError.value = cause instanceof ApiError && cause.traceId ? `${cause.message} · ${cause.traceId}` : (cause as Error).message
  } finally {
    deleting.value = false
  }
}
function modelName(item: Resource) { const id = item.config?.embeddingModelId; return id ? models.value.find(model => model.id === id)?.name || '已配置嵌入模型' : item.config ? '未配置嵌入模型' : '模型信息未公开' }
function createdLabel(value?: string) { if (!value) return '创建时间未登记'; const date = new Date(value); return date.toDateString() === new Date().toDateString() ? '今天创建' : `${date.toLocaleDateString('zh-CN')} 创建` }
async function save(value: Json) {
  const request = ++editorRequest, sourcePath = route.fullPath, resourceId = editing.value?.id
  saving.value = true
  try {
    const item = await api<Resource>(resourceId ? `/resources/${resourceId}` : '/resources', resourceId ? 'PUT' : 'POST', value)
    // 保存已由后端受理；用户关闭、重新打开或离开页面后，迟到响应不能关闭新表单或抢回路由。
    if (request !== editorRequest || route.fullPath !== sourcePath) return
    editor.value = false; toast(resourceId ? '知识库配置已保存' : '知识库已创建'); await load()
    if (request === editorRequest && route.fullPath === sourcePath && (!selected.value || selected.value !== item.id)) openSpace(item)
  } catch (cause) { if (request === editorRequest && route.fullPath === sourcePath) report(cause) } finally { saving.value = false }
}
async function publish() { if (!space.value) return; publishing.value = true; try { await api(`/resources/${space.value.id}/publish`, 'POST'); toast('知识库已发布'); await load() } catch (cause) { report(cause) } finally { publishing.value = false } }
// 继续逐项上传本次显式选择的文件，失败项及后台处理进度分别展示。
async function addDocuments(event: Event) {
  const input = event.target as HTMLInputElement, id = selected.value
  if (!id) return
  uploading.value = true
  try { const result = await uploadKnowledgeSelection([...(input.files || [])], '', uploadItems.value, stored => api(`/knowledge-spaces/${id}/documents`, 'POST', { fileId: stored.id })); toast(`已提交 ${result.succeeded} 个文档，失败 ${result.failed} 个；索引进度请查看处理任务`); if (selected.value === id) await loadSpace() }
  catch (cause) { report(cause) } finally { uploading.value = false; input.value = '' }
}
async function removeDocument(doc: Json) { try { await api(`/knowledge-spaces/${selected.value}/documents/${doc.id}`, 'DELETE'); toast('删除请求已完成，请关注索引清理任务'); await loadSpace() } catch (cause) { report(cause) } }
async function rebuild() { try { await api(`/knowledge-spaces/${selected.value}/rebuild`, 'POST'); toast('已提交知识库重建'); await loadSpace() } catch (cause) { report(cause) } }
async function retry(item: Json, isJob = false) { try { await api(isJob ? `/jobs/${item.id}/retry` : `/knowledge-spaces/${selected.value}/documents/${item.id}/retry`, 'POST'); toast('已提交重试'); await loadSpace() } catch (cause) { report(cause) } }
/** 切片和原文版本分别分页，不一次下载整份文档切片。 */
async function showChunks(doc: Json) { chunkDocument.value = doc; chunks.value = []; chunkQuery.value = ''; chunkSearch.value = ''; chunkPage.value = 1; await loadChunks() }
async function loadChunks() {
  const id = selected.value, doc = chunkDocument.value, version = ++chunkRequest
  if (!doc) return
  chunksLoading.value = true; chunksError.value = ''
  try { const result = await apiPage<Json>(`/knowledge-spaces/${id}/documents/${doc.id}/chunks`, { page: chunkPage.value, pageSize: chunkPageSize.value, q: chunkSearch.value }); if (version === chunkRequest && id === selected.value) { chunks.value = result.items; chunkTotal.value = result.total } }
  catch (cause) { if (version === chunkRequest) { chunksError.value = (cause as Error).message; report(cause) } } finally { if (version === chunkRequest) chunksLoading.value = false }
}
watch(chunkQuery, value => { clearTimeout(chunkTimer); ++chunkRequest; chunkTimer = setTimeout(() => { const text = value.trim(); if (chunkSearch.value === text) { if (chunkPage.value === 1) void loadChunks(); else chunkPage.value = 1 } else chunkSearch.value = text }, 250) })
watch([chunkSearch, chunkPageSize], () => { if (chunkPage.value === 1) void loadChunks(); else chunkPage.value = 1 })
watch(chunkPage, loadChunks)
async function showDocumentVersions(doc: Json) { const reset = versionPage.value !== 1; versionDocument.value = doc; documentVersions.value = []; versionPage.value = 1; if (!reset) await loadDocumentVersions() }
async function loadDocumentVersions() {
  const id = selected.value, doc = versionDocument.value, request = ++versionsRequest
  if (!doc) return
  versionsLoading.value = true; versionsError.value = ''
  try { const result = await apiPage<Json>(`/knowledge-spaces/${id}/documents/${doc.id}/versions`, { page: versionPage.value, pageSize: versionPageSize.value }); if (request === versionsRequest && selected.value === id) { documentVersions.value = result.items; versionTotal.value = result.total } }
  catch (cause) { if (request === versionsRequest) { versionsError.value = (cause as Error).message; report(cause) } }
  finally { if (request === versionsRequest) versionsLoading.value = false }
}
watch(versionPage, loadDocumentVersions)
watch(versionPageSize, () => { if (versionPage.value === 1) void loadDocumentVersions(); else versionPage.value = 1 })
async function newVersion(event: Event, doc: Json) { const input = event.target as HTMLInputElement, file = input.files?.[0], id = selected.value; if (!file) return; try { const stored = await upload(file); await api(`/knowledge-spaces/${id}/documents/${doc.id}/versions`, 'POST', { fileId: stored.id }); toast('新文档版本已提交'); if (selected.value === id) await loadSpace() } catch (cause) { report(cause) } finally { input.value = '' } }
async function search() {
  // 检索与后台进度刷新拥有独立代次，轮询不会丢弃用户已经发起的有效检索结果。
  const id = selected.value, version = ++searchRequest
  searching.value = true; searched.value = true; results.value = []; searchWarnings.value = []; searchMode.value = ''
  try { const result = await api(`/knowledge-spaces/${id}/search`, 'POST', { query: searchQuery.value, topK: topK.value }); if (selected.value === id && searchRequest === version) { results.value = result.items || []; searchMode.value = result.mode || ''; searchWarnings.value = result.warnings || [] } }
  catch (cause) { if (selected.value === id && searchRequest === version) report(cause) } finally { if (selected.value === id && searchRequest === version) searching.value = false }
}
</script>

<template>
  <div class="knowledge-page">
    <template v-if="!selected">
      <div class="knowledge-catalog-heading"><div><span class="knowledge-section-label">资料目录</span><h1>知识库 <span>{{ catalogTotal }}</span></h1><p>管理团队资料，构建可追溯的知识来源</p></div></div>
      <div class="knowledge-catalog-toolbar">
        <div class="search-input"><Icon name="Search" :size="16" /><input v-model="query" aria-label="搜索知识库" placeholder="搜索知识库..."></div>
        <UiSelect v-model="typeFilter" class="compact-select" aria-label="知识库类型"><option value="ALL">全部类型</option><option value="GENERAL">通用知识库</option><option value="KEYWORD">关键词知识库</option></UiSelect>
        <button class="icon-button" title="刷新知识库" aria-label="刷新知识库" @click="load"><Icon name="RefreshCw" :size="16" /></button>
        <button class="button primary knowledge-create" @click="configure()">
          <Icon :size="17" name="Plus"/>
          新建知识库
        </button>
      </div>
      <PageState :loading="catalogLoading" :error="catalogError" @retry="load">
        <EmptyState v-if="!filteredSpaces.length" :title="catalogSearch || typeFilter !== 'ALL' ? '没有匹配的知识库' : '创建你的第一个知识库'" :description="catalogSearch || typeFilter !== 'ALL' ? '试试其他名称或类型。' : '上传业务资料，统一管理文档与检索。'" icon="Library" />
        <div v-else class="knowledge-card-grid">
          <article v-for="item in filteredSpaces" :key="item.id" class="knowledge-card" :data-space-id="item.id">
            <button class="knowledge-card-main" @click="openSpace(item)"><span class="knowledge-card-title"><span class="knowledge-library-icon"><Icon name="Database" :size="21" /></span><span><strong>{{ item.name }}</strong><small :title="catalogStatErrors[item.id] || ''">{{ createdLabel(item.createdAt) }}<span> · </span>{{ catalogStatistics[item.id] ? `${catalogStatistics[item.id].documentCount} 文件` : catalogStatErrors[item.id] ? '文件数读取失败' : '文件数待更新' }}</small></span></span><p>{{ item.description || '暂无描述' }}</p></button>
            <details class="knowledge-card-menu">
              <summary :aria-label="`${item.name}的更多操作`" title="更多操作">
                <Icon :size="18" name="Ellipsis"/>
              </summary>
              <div class="knowledge-card-menu-items">
                <button @click="openSpace(item)">打开知识库</button>
                <button v-if="can(item,'VIEW')" @click="openSpace(item,true)">处理任务</button>
                <button v-if="can(item,'VIEW') || can(item,'EDIT')" @click="configure(item)">配置知识库</button>
                <button @click="copy(item.id)">复制 ID</button>
                <button v-if="canDeleteResource(item)" class="knowledge-delete-button"
                        @click="confirmSpaceDeletion(item)">删除知识库
                </button>
              </div>
            </details>
            <div class="knowledge-card-tags"><span class="knowledge-author" :title="item.authorName || item.ownerId">{{ item.authorName || item.ownerId || '未登记' }}</span><StatusBadge :status="item.status" /><span :title="modelName(item)">{{ modelName(item) }}</span></div>
          </article>
        </div>
      </PageState>
      <Pagination v-model:page="catalogPage" v-model:page-size="catalogPageSize" :total="catalogTotal" :loading="catalogLoading" />
    </template>

    <template v-else>
      <header class="knowledge-detail-header">
        <nav class="knowledge-breadcrumb" aria-label="知识库导航"><RouterLink to="/knowledge">知识库</RouterLink><Icon name="ChevronRight" :size="14" /><strong>{{ space?.name || '知识库详情' }}</strong></nav>
        <div v-if="space" class="knowledge-tabs" role="tablist" aria-label="知识库功能"><button v-if="readable" role="tab" :aria-selected="tab === 'documents'" :class="{active:tab === 'documents'}" @click="tab = 'documents'">文件管理</button><button role="tab" :aria-selected="tab === 'search'" :class="{active:tab === 'search'}" @click="tab = 'search'">检索测试</button><button v-if="readable" role="tab" :aria-selected="tab === 'jobs'" :class="{active:tab === 'jobs'}" @click="tab = 'jobs'">处理任务<span v-if="jobTotal" :class="{running:activeJobs}">{{ jobTotal }}</span></button></div>
        <div v-if="space" class="button-row"><button class="button small" @click="copy(space.id)"><Icon name="Copy" :size="14" />复制 ID</button><button v-if="can(space,'VIEW') || can(space,'EDIT')" class="button primary small" @click="configure(space)"><Icon name="Pencil" :size="14" />配置</button><button v-if="can(space,'PUBLISH') && (space.status === 'DRAFT' || space.hasUnpublishedChanges)" class="button small" :disabled="publishing" @click="publish">{{ publishing ? '发布中…' : '发布' }}</button></div>
      </header>
      <PageState :loading="catalogLoading" :error="catalogError" @retry="load">
        <template v-if="space">
          <PageState :loading="loading" :error="error" @retry="loadSpace()">
            <div class="knowledge-document-toolbar">
              <div class="button-row wrap" v-if="tab === 'documents' && can(space,'EDIT')"><details class="knowledge-upload-menu"><summary class="button primary small"><Icon name="Upload" :size="15" />{{ uploading ? '上传中…' : '上传' }}<Icon name="ChevronDown" :size="13" /></summary><div class="knowledge-upload-options"><label>上传文件<input class="visually-hidden" type="file" multiple :disabled="uploading" @change="addDocuments"></label><label>上传文件夹<input class="visually-hidden" type="file" webkitdirectory multiple :disabled="uploading" @change="addDocuments"></label></div></details><ConfirmAction label="重建索引" :dangerous="false" message="提交知识库重建？请在处理任务中核对真实索引进度。" @confirm="rebuild" /></div>
              <div v-else class="knowledge-section-caption"><Icon :name="tab === 'jobs' ? 'Activity' : 'Search'" :size="16" />{{ tab === 'jobs' ? '跟踪文档解析与索引进度' : tab === 'search' ? '验证知识检索效果' : '文档与索引概览' }}</div>
              <div class="knowledge-statistics" aria-label="当前知识库索引概览"><span><Icon name="FileText" :size="14" /><strong>{{ statistics.documentCount ?? '—' }}</strong>文件</span><span><Icon name="Database" :size="14" /><strong>{{ statistics.chunkCount ?? '—' }}</strong>Chunks</span><span title="依据实际活动索引元数据计算"><Icon name="Gauge" :size="14" />向量覆盖 <strong>{{ statistics.vectorCoverage === undefined ? '—' : `${Number(statistics.vectorCoverage).toFixed(1)}%` }}</strong></span><span v-if="statistics.failedDocumentCount" class="knowledge-failed"><Icon name="CircleAlert" :size="14" /><strong>{{ statistics.failedDocumentCount }}</strong>失败</span></div>
            </div>
            <div v-if="statistics.rebuildRequired" class="notice-box knowledge-index-notice"><Icon name="RefreshCw" /><p>活动索引与当前配置不一致，或缺少旧版策略快照。请由维护人员重建索引后再检索。</p></div>
            <section v-if="tab === 'documents'" class="knowledge-files-panel">
              <div class="knowledge-files-heading"><h2>全部文件 <span>{{ documentTotal }}</span></h2><div class="knowledge-file-filters"><div class="search-input"><Icon name="Search" :size="14" /><input v-model="fileQuery" aria-label="搜索文件" placeholder="搜索文件"></div><UiSelect v-model="fileStatus" aria-label="文档状态" class="compact-select"><option value="ALL">全部状态</option><option v-for="status in documentStatuses" :key="status" :value="status">{{ status }}</option></UiSelect><button class="icon-button" :title="fileSort === 'NEWEST' ? '按名称排序' : '按时间排序'" :aria-label="fileSort === 'NEWEST' ? '按名称排序' : '按时间排序'" @click="fileSort = fileSort === 'NEWEST' ? 'NAME' : 'NEWEST'"><Icon name="ArrowDownUp" :size="16" /></button><button class="icon-button" title="刷新文档" aria-label="刷新文档" @click="loadSpace()"><Icon name="RefreshCw" :size="16" /></button></div></div>
              <div v-if="uploadItems.length" class="knowledge-upload-progress"><p>上传完成后将在“处理任务”中继续解析与索引。</p><div v-for="(item,index) in uploadItems" :key="index" class="knowledge-upload-item"><span>{{ item.path }} · {{ item.status }} · {{ item.progress }}%</span><progress :value="item.progress" max="100" /><small v-if="item.error" class="text-danger">{{ item.error }}<span v-if="item.fileId"> · 原件已保存在个人文件空间</span></small></div></div>
              <EmptyState v-if="!documents.length" :title="documentSearch || fileStatus !== 'ALL' ? '没有匹配的文件' : '还没有入库文档'" :description="documentSearch || fileStatus !== 'ALL' ? '请调整文件名或状态筛选。' : '上传 PDF、Office、文本或图片，处理任务会展示真实进度。'" icon="Files" /><EmptyState v-else-if="!filteredDocuments.length" title="没有匹配的文件" description="请调整文件名或状态筛选。" icon="FileSearch" />
              <div v-else class="table-wrap"><table class="knowledge-file-table"><thead><tr><th>文件名</th><th>内容量</th><th>版本</th><th>状态</th><th>时间</th><th>操作</th></tr></thead><tbody><tr v-for="doc in filteredDocuments" :key="doc.id"><td><div class="knowledge-file-name"><span class="knowledge-file-icon"><Icon name="FileText" :size="15" /></span><div><button class="knowledge-file-title" @click="showChunks(doc)">{{ doc.name }}</button><small v-if="doc.error" class="text-danger">{{ doc.errorCode }} · {{ doc.error }}</small></div></div></td><td>{{ doc.chunkCount || 0 }} Chunks</td><td>v{{ doc.sourceVersion || 1 }}</td><td><StatusBadge :status="doc.status" /></td><td>{{ formatDate(doc.createdAt) }}</td><td><div class="knowledge-document-actions"><button class="text-button" @click="showChunks(doc)">切片</button><button class="text-button" @click="showDocumentVersions(doc)">版本</button><a :href="doc.downloadUrl || `/api/files/${doc.fileId}/download`" class="text-button">原文</a><template v-if="can(space,'EDIT')"><button v-if="['FAILED','INTERRUPTED'].includes(doc.status)" class="text-button" @click="retry(doc)">重试</button><label class="text-button knowledge-update-version" tabindex="0">更新版本<input class="visually-hidden" type="file" @change="newVersion($event,doc)"></label><ConfirmAction :message="`删除「${doc.name}」并提交索引清理？`" @confirm="removeDocument(doc)" /></template></div></td></tr></tbody></table></div>
              <Pagination v-model:page="documentPage" v-model:page-size="documentPageSize" :total="documentTotal" :loading="loading" />
            </section>
            <section v-if="tab === 'search'" class="knowledge-search-panel panel">
              <form class="search-form" @submit.prevent="search"><label class="field grow"><span>检索问题</span><input v-model="searchQuery" placeholder="输入想查找的知识" required></label><label class="field top-k"><span>Top K</span><input v-model.number="topK" type="number" min="1" max="50"></label><button class="button primary" :disabled="searching || !can(space,'USE')"><Icon name="Search" />{{ searching ? '检索中…' : '检索' }}</button></form>
              <p class="knowledge-search-hint"><Icon name="ShieldCheck" :size="14" />查看命中片段、得分与来源，原文下载仍以独立授权为准。</p><div v-if="searchMode" class="notice-box"><p>实际检索模式：{{ searchMode }}。<span v-for="(warning,index) in searchWarnings" :key="index">{{ warning.code }} · {{ warning.message }}（{{ warning.status || '索引未就绪' }}） </span></p></div>
              <EmptyState v-if="!searched" description="输入业务问题，查看命中片段、得分、页码与来源。"
                          icon="Search" title="验证知识的检索效果"/>
              <EmptyState v-else-if="!results.length && !searching" description="可调整问题、Top K，或核对文档入库状态。"
                          title="本次未命中内容"/>
              <article v-for="(item,index) in results" :key="item.id || index" class="search-result">
                <div><span class="result-number">{{
                    index + 1
                  }}</span><strong>{{ item.source?.documentId || item.documentId }}</strong><span
                    v-if="item.chunkRole === 'PARENT'" class="badge">父块</span><span
                    class="badge">得分 {{ Number(item.score || 0).toFixed(4) }}</span></div>
                <p>{{ item.text }}</p>
                <footer><span>页码 {{ item.page || '—' }}</span><span>{{ item.documentId }}</span><a v-if="item.fileId"
                                                                                                     :href="`/api/files/${item.fileId}/download`"
                                                                                                     class="text-button">查看来源
                  <Icon :size="14" name="ArrowUpRight"/>
                </a></footer>
              </article>
            </section>
            <section v-if="tab === 'jobs'" class="knowledge-files-panel knowledge-jobs-panel"><div class="knowledge-files-heading"><h2>处理任务 <span>{{ jobTotal }}</span></h2><div class="knowledge-file-filters"><div class="search-input"><Icon name="Search" :size="14" /><input v-model="jobQuery" aria-label="搜索处理任务" placeholder="搜索任务"></div><UiSelect v-model="jobStatus" aria-label="任务状态" class="compact-select"><option value="ALL">全部状态</option><option v-for="status in ['QUEUED','RUNNING','SUCCEEDED','FAILED','INTERRUPTED']" :key="status" :value="status">{{ status }}</option></UiSelect><button class="button small" @click="loadSpace()"><Icon name="RefreshCw" :size="14" />刷新进度</button></div></div><EmptyState v-if="!jobs.length" title="暂无处理任务" description="上传文档后，可在这里查看解析、切片和索引进度。" icon="Activity" /><div v-else class="table-wrap"><table><thead><tr><th>任务</th><th>阶段</th><th>状态</th><th>尝试次数</th><th>更新于</th><th>操作</th></tr></thead><tbody><tr v-for="job in jobs" :key="job.id"><td><strong>{{ job.kind }}</strong><small class="table-sub">{{ job.documentId }}</small><small v-if="job.error" class="text-danger">{{ job.errorCode }} · {{ job.error }}</small></td><td>{{ job.stage || '—' }}</td><td><StatusBadge :status="job.status" /></td><td>{{ job.attempts || 0 }}</td><td>{{ formatDate(job.updatedAt) }}</td><td><button v-if="can(space,'EDIT') && ['FAILED','INTERRUPTED'].includes(job.status)" class="text-button" @click="retry(job,true)">重试</button><span v-else class="text-muted">—</span></td></tr></tbody></table></div><Pagination v-model:page="jobPage" v-model:page-size="jobPageSize" :total="jobTotal" :loading="loading" /></section>
          </PageState>
        </template>
        <EmptyState v-else title="知识库不存在或当前不可见" description="返回目录选择当前身份有权访问的知识库。" icon="Library"><RouterLink to="/knowledge" class="button">返回知识库</RouterLink></EmptyState>
      </PageState>
    </template>
    <Modal v-if="editor" :title="editing ? `${can(editing,'EDIT') ? '配置' : '查看'}知识库` : '新建知识库'" wide :busy="saving" v-slot="{ close }" @close="closeEditor"><KnowledgeEditor :key="editing?.id || 'new'" :resource="editing" :readonly="!!editing && !can(editing,'EDIT')" :saving="saving" @save="save" @cancel="close" /></Modal>
    <Modal v-if="deletionTarget" :busy="deleting" title="删除知识库" @close="deletionTarget = undefined">
      <div class="confirm-copy knowledge-delete-copy">
        <Icon :size="24" name="CircleAlert"/>
        <p>删除「{{ deletionTarget.name }}」后，它将从目录移除，引用它的后续检索将不可用。</p>
      </div>
      <p v-if="deletionError" class="text-danger knowledge-delete-error" role="alert">{{ deletionError }}</p>
      <template #footer="{ close }">
        <button :disabled="deleting" autofocus class="button" @click="close">取消</button>
        <button :disabled="deleting" class="button danger-solid" @click="removeSpace">{{
            deleting ? '删除中…' : '确认删除'
          }}
        </button>
      </template>
    </Modal>
    <Modal v-if="chunkDocument" :title="`${chunkDocument.name} · 文档切片`" wide
           @close="chunkDocument = undefined; ++chunkRequest">
      <div class="search-input">
        <Icon :size="14" name="Search"/>
        <input v-model="chunkQuery" aria-label="搜索文档切片" placeholder="搜索切片内容"></div>
      <PageState :error="chunksError" :loading="chunksLoading" @retry="loadChunks">
        <EmptyState v-if="!chunks?.length" description="请确认文档已完成解析和切片。" title="暂无切片"/>
        <article v-for="(chunk,index) in chunks" :key="chunk.id || index" class="search-result"><strong>切片
          {{ (chunkPage - 1) * chunkPageSize + index + 1 }} ·
          {{ chunk.chunkRole === 'PARENT' ? '父块' : chunk.chunkRole === 'CHILD' ? '子块' : '普通切片' }} · 第
          {{ chunk.page || '—' }} 页</strong><small v-if="chunk.parentChunkId" class="table-sub">父块
          {{ chunk.parentChunkId }}</small>
          <p>{{ chunk.text || chunk.content }}</p>
          <details>
            <summary>元数据</summary>
            <pre>{{ pretty(chunk) }}</pre>
          </details>
        </article>
      </PageState>
      <Pagination v-model:page="chunkPage" v-model:page-size="chunkPageSize" :loading="chunksLoading"
                  :total="chunkTotal"/>
    </Modal>
    <Modal v-if="versionDocument" :title="`${versionDocument.name} · 原文版本`" wide @close="versionDocument = undefined; ++versionsRequest"><PageState :loading="versionsLoading" :error="versionsError" @retry="loadDocumentVersions"><EmptyState v-if="!documentVersions.length" title="暂无原文版本" /><details v-for="version in documentVersions" :key="version.id || version.sourceVersion" class="record-details"><summary>v{{ version.sourceVersion || version.version }} · {{ formatDate(version.createdAt) }}</summary><pre>{{ pretty(version) }}</pre></details></PageState><Pagination v-model:page="versionPage" v-model:page-size="versionPageSize" :total="versionTotal" :loading="versionsLoading" /></Modal>
  </div>
</template>

<style scoped>
.knowledge-page {
  --primary: #137d90;
  --knowledge-border: #e5eaec;
  min-height: calc(100vh - 182px);
  color: #47555c
}

.knowledge-page .button.primary {
  background: #147e91;
  border-color: #147e91;
  box-shadow: 0 1px 2px #147e9115
}

.knowledge-page .button.primary:hover {
  background: #116d7e
}

.knowledge-catalog-heading {
  margin-bottom: 22px
}

.knowledge-catalog-heading h1 {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 22px;
  font-weight: 600;
  color: #28383f
}

.knowledge-catalog-heading h1 > span {
  font-size: 11px;
  background: #f0f3f4;
  border-radius: 5px;
  padding: 3px 7px;
  font-weight: 500;
  color: #8c989f
}

.knowledge-catalog-heading p {
  font-size: 12px;
  color: #929da4;
  margin-top: 7px
}

.knowledge-catalog-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 18px
}

.knowledge-catalog-toolbar .search-input {
  width: 280px;
  border-color: #dce2e4
}

.knowledge-catalog-toolbar input {
  font-size: 12px
}

.knowledge-catalog-toolbar select {
  width: 125px;
  border-color: #dce2e4;
  color: #5b686f
}

.knowledge-create {
  margin-left: auto;
  font-size: 12px;
  padding: 9px 14px
}

.knowledge-card-grid {
  display: grid;
  grid-template-columns:repeat(auto-fill, minmax(285px, 1fr));
  gap: 17px;
  align-items: start
}

.knowledge-card {
  position: relative;
  min-width: 0;
  border: 1px solid #dce2e5;
  background: #f9fbfb;
  border-radius: 9px;
  transition: border-color .15s, box-shadow .15s
}

.knowledge-card:hover {
  border-color: #9dbbc2;
  box-shadow: 0 3px 12px #173e4b06
}

.knowledge-card-main {
  display: block;
  text-align: left;
  width: 100%;
  border: 0;
  background: transparent;
  padding: 19px 16px 10px;
  min-width: 0;
  color: inherit
}

.knowledge-card-title {
  display: flex;
  align-items: center;
  gap: 10px;
  padding-right: 25px
}

.knowledge-library-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 33px;
  height: 33px;
  border-radius: 7px;
  border: 1px solid #e4e9eb;
  background: white;
  color: #718489;
  flex-shrink: 0
}

.knowledge-card-title > span:last-child {
  min-width: 0
}

.knowledge-card-title strong {
  display: block;
  font-size: 13px;
  color: #34464d;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap
}

.knowledge-card-title small {
  display: block;
  font-size: 10px;
  margin-top: 5px;
  color: #94a0a5;
  white-space: nowrap
}

.knowledge-card-main > p {
  height: 37px;
  line-height: 1.7;
  margin-top: 17px;
  font-size: 12px;
  color: #8d999e;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere
}

.knowledge-card-tags {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 16px 16px;
  min-width: 0
}

.knowledge-card-tags > span {
  font-size: 10px;
  background: #eef2f3;
  color: #87949b;
  border-radius: 4px;
  padding: 3px 7px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  max-width: 140px
}

.knowledge-card-tags .knowledge-author {
  color: #3282b6;
  background: #eaf5fb;
  max-width: 100px
}

.knowledge-card-tags :deep(.badge) {
  font-size: 9px;
  padding: 3px 6px;
  background: #eef2f3;
  color: #7d8c93
}

.knowledge-card-tags :deep(.status-dot) {
  display: none
}

.knowledge-card-menu {
  position: absolute;
  top: 22px;
  right: 12px;
  z-index: 2
}

.knowledge-card-menu > summary {
  cursor: pointer;
  list-style: none;
  color: #9aa7ab;
  display: flex;
  padding: 3px;
  border-radius: 4px
}

.knowledge-card-menu > summary::-webkit-details-marker, .knowledge-upload-menu > summary::-webkit-details-marker {
  display: none
}

.knowledge-card-menu[open] {
  z-index: 5
}

.knowledge-card-menu-items {
  position: absolute;
  right: 0;
  top: 100%;
  min-width: 130px;
  background: white;
  border: 1px solid var(--knowledge-border);
  box-shadow: 0 5px 20px #223b4712;
  border-radius: 7px;
  padding: 5px
}

.knowledge-card-menu-items button {
  display: block;
  background: transparent;
  color: #677980;
  width: 100%;
  text-align: left;
  font-size: 11px;
  padding: 8px;
  border-radius: 4px
}

.knowledge-card-menu-items button:hover {
  background: #f2f8f9;
  color: #147e91
}

.knowledge-detail-header {
  display: flex;
  align-items: center;
  gap: 22px;
  flex-wrap: wrap;
  min-height: 45px;
  margin-bottom: 22px
}

.knowledge-breadcrumb {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  font-size: 12px;
  flex: 1
}

.knowledge-breadcrumb a {
  color: #8b979c;
  white-space: nowrap
}

.knowledge-breadcrumb strong {
  color: #344850;
  font-weight: 600;
  max-width: 300px;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis
}

.knowledge-breadcrumb > svg {
  color: #b5bfc3;
  flex-shrink: 0
}

.knowledge-detail-header > .button-row {
  margin-left: auto
}

.knowledge-tabs {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-shrink: 0
}

.knowledge-tabs > button {
  background: transparent;
  border-radius: 20px;
  padding: 8px 13px;
  color: #8a969b;
  font-size: 12px;
  display: flex;
  gap: 6px;
  align-items: center;
  white-space: nowrap
}

.knowledge-tabs > button.active {
  background: #edf3f3;
  color: #344b52;
  font-weight: 600
}

.knowledge-tabs > button > span {
  font-size: 10px;
  padding: 1px 4px;
  background: #e4ecee;
  border-radius: 4px
}

.knowledge-tabs > button > span.running {
  background: #e2f1f7;
  color: #3383a6
}

.knowledge-document-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 15px;
  min-height: 38px;
  margin-bottom: 10px;
  flex-wrap: wrap
}

.knowledge-statistics {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-left: auto
}

.knowledge-statistics > span {
  display: flex;
  gap: 5px;
  align-items: center;
  border: 1px solid var(--knowledge-border);
  border-radius: 6px;
  background: white;
  padding: 7px 10px;
  font-size: 10px;
  color: #98a1a5;
  white-space: nowrap
}

.knowledge-statistics > span > svg {
  color: #8c989d
}

.knowledge-statistics strong {
  font-size: 11px;
  color: #5c6d74;
  font-weight: 500
}

.knowledge-statistics .knowledge-failed {
  border-color: #f2dcda;
  color: #b2746b
}

.knowledge-section-caption {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11px;
  color: #98a3a8
}

.knowledge-upload-menu {
  position: relative;
  z-index: 4
}

.knowledge-upload-menu > summary {
  list-style: none;
  cursor: pointer;
  display: flex
}

.knowledge-upload-options {
  position: absolute;
  left: 0;
  top: 38px;
  background: white;
  border: 1px solid var(--knowledge-border);
  box-shadow: 0 5px 20px #223b4712;
  border-radius: 7px;
  padding: 5px;
  min-width: 130px
}

.knowledge-upload-options > label {
  display: block;
  padding: 9px;
  font-size: 12px;
  color: #64767d;
  cursor: pointer;
  white-space: nowrap
}

.knowledge-upload-options > label:hover {
  background: #eff7f8
}

.knowledge-files-panel {
  border: 1px solid var(--knowledge-border);
  border-radius: 10px;
  background: white;
  min-height: calc(100vh - 290px);
  overflow: hidden
}

.knowledge-files-heading {
  display: flex;
  gap: 15px;
  align-items: center;
  justify-content: space-between;
  min-height: 52px;
  padding: 10px 15px;
  border-bottom: 1px solid var(--knowledge-border);
  flex-wrap: wrap
}

.knowledge-files-heading h2 {
  font-size: 13px;
  font-weight: 500;
  color: #42565f;
  display: flex;
  gap: 8px;
  align-items: center
}

.knowledge-files-heading h2 span {
  font-size: 10px;
  color: #99a7ad
}

.knowledge-file-filters {
  display: flex;
  align-items: center;
  gap: 8px
}

.knowledge-file-filters .search-input {
  width: 180px;
  min-width: 130px;
  border-radius: 6px;
  border-color: #e3e8ea;
  padding: 0 9px
}

.knowledge-file-filters .search-input input {
  padding: 6px 0;
  font-size: 11px
}

.knowledge-file-filters select {
  max-width: 130px;
  font-size: 10px;
  padding: 6px 24px 6px 9px;
  border-color: #e3e8ea
}

.knowledge-file-filters .icon-button {
  width: 28px;
  height: 28px;
  border: 1px solid #e3e8ea;
  border-radius: 6px
}

.knowledge-file-table {
  white-space: nowrap
}

.knowledge-file-table thead {
  background: white;
  color: #9ba5aa
}

.knowledge-file-table th, .knowledge-file-table td {
  padding: 13px 15px;
  font-size: 11px
}

.knowledge-file-table th:first-child {
  min-width: 220px
}

.knowledge-file-table td {
  color: #8a979e
}

.knowledge-file-name {
  display: flex;
  gap: 9px;
  align-items: center;
  min-width: 0
}

.knowledge-file-name > div {
  display: grid;
  gap: 6px
}

.knowledge-file-icon {
  width: 20px;
  height: 24px;
  border-radius: 4px;
  background: #f0edff;
  color: #8179cc;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0
}

.knowledge-file-title {
  font-size: 12px;
  color: #40545e;
  font-weight: 500;
  text-align: left;
  background: transparent;
  padding: 2px 0;
  max-width: 330px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis
}

.knowledge-file-title:hover {
  color: #147e91
}

.knowledge-file-name small {
  max-width: 300px;
  white-space: normal;
  line-height: 1.5
}

.knowledge-document-actions {
  display: flex;
  align-items: center;
  gap: 10px
}

.knowledge-document-actions .text-button {
  font-size: 10px;
  color: #77949d
}

.knowledge-document-actions :deep(.button) {
  font-size: 10px;
  padding: 3px 6px
}
/* 让隐藏文件选择框随单元格滚动，避免窄屏时撑宽整个页面。 */
.knowledge-update-version{position:relative;cursor:pointer}
.knowledge-upload-progress{padding:12px 17px;background:#f9fbfc;border-bottom:1px solid var(--knowledge-border)}.knowledge-upload-progress>p{font-size:10px;color:#8d9fa7;margin-bottom:10px}.knowledge-upload-item{display:grid;gap:4px;margin:10px 0;font-size:11px;overflow-wrap:anywhere}.knowledge-upload-item progress{width:100%;height:6px;accent-color:#147e91}.knowledge-index-notice{margin:12px 0}.knowledge-search-panel{padding:22px;min-height:calc(100vh - 290px);border-color:var(--knowledge-border);box-shadow:none}.knowledge-search-hint{font-size:11px;display:flex;gap:6px;align-items:center;color:#97a5ad;margin:15px 0}.knowledge-jobs-panel th,.knowledge-jobs-panel td{font-size:11px;padding:13px 15px}.knowledge-jobs-panel td .text-danger{display:block;max-width:340px;white-space:normal;line-height:1.7}.knowledge-page :deep(.empty-state){padding:70px 20px}.knowledge-card-main:focus-visible,.knowledge-card-menu summary:focus-visible,.knowledge-tabs button:focus-visible{outline:2px solid #428e9d;outline-offset:3px}@media(min-width:1500px){.knowledge-card-grid{grid-template-columns:repeat(4,minmax(0,1fr))}}@media(max-width:1100px){.knowledge-detail-header{gap:12px}.knowledge-tabs{order:3;flex-basis:100%}.knowledge-card-grid{grid-template-columns:repeat(auto-fill,minmax(265px,1fr))}}@media(max-width:600px){.knowledge-catalog-toolbar{flex-wrap:wrap}.knowledge-catalog-toolbar .search-input{width:auto;flex:1;min-width:150px}.knowledge-catalog-toolbar select{width:105px;max-width:none;font-size:11px}.knowledge-catalog-toolbar>.icon-button{display:none}.knowledge-create{margin-left:0}.knowledge-card-grid{grid-template-columns:1fr}.knowledge-detail-header>.button-row{gap:5px}.knowledge-detail-header .button{font-size:10px;padding:6px 8px}.knowledge-breadcrumb{flex-basis:100%}.knowledge-detail-header>.button-row{margin-left:0}.knowledge-tabs{flex-basis:auto;margin-left:auto;order:0;overflow-x:auto;max-width:100%}.knowledge-tabs>button{padding:7px 9px;font-size:11px}.knowledge-statistics{margin-left:0;width:100%;gap:5px}.knowledge-statistics>span{font-size:9px;padding:6px 8px}.knowledge-files-heading{padding:10px;gap:10px}.knowledge-file-filters{gap:5px;width:100%}.knowledge-file-filters .search-input{flex:1;min-width:100px;width:auto}.knowledge-file-filters select{max-width:100px}.knowledge-file-table th,.knowledge-file-table td{padding:12px 10px}.knowledge-files-panel{min-height:420px}.knowledge-search-panel{padding:16px}.knowledge-page :deep(.empty-state){padding:55px 15px}}
.knowledge-page{--knowledge-border:var(--border);color:var(--text);min-width:0}
.knowledge-section-label{display:block;margin-bottom:7px;color:var(--primary);font-size:11px;font-weight:700}
.knowledge-catalog-heading h1,.knowledge-breadcrumb strong,.knowledge-card-title strong,.knowledge-files-heading h2,.knowledge-file-title{color:var(--text)}
.knowledge-catalog-heading p,.knowledge-card-main>p,.knowledge-section-caption,.knowledge-search-hint{color:var(--muted);font-size:12px}
.knowledge-catalog-toolbar{padding:12px 0;border-top:1px solid var(--border);border-bottom:1px solid var(--border)}
.knowledge-card{background:var(--surface);border-color:var(--border);border-radius:7px}
.knowledge-card:hover{border-color:var(--primary)}
.knowledge-library-icon,.knowledge-statistics>span,.knowledge-files-panel,.knowledge-card-menu-items,.knowledge-upload-options{background:var(--surface);border-color:var(--border)}
.knowledge-library-icon{color:var(--primary)}
.knowledge-card-title strong{font-size:15px}
.knowledge-card-title small,.knowledge-card-tags>span,.knowledge-card-menu-items button,.knowledge-file-table td,.knowledge-jobs-panel td{color:var(--muted);font-size:11px}
.knowledge-card-main>p{min-height:37px;height:auto;margin-top:12px}
.knowledge-card-tags{border-top:1px solid var(--border);padding-top:12px}
.knowledge-card-tags>span,.knowledge-card-tags .knowledge-author,.knowledge-card-tags :deep(.badge){background:var(--soft);color:var(--text)}
.knowledge-card-menu>summary,.knowledge-file-filters .icon-button{min-width:40px;min-height:40px;align-items:center;justify-content:center}
.knowledge-card-menu{top:12px;right:8px}
.knowledge-card-menu-items button,.knowledge-upload-options>label{min-height:40px;font-size:12px}
.knowledge-card-menu-items button,.knowledge-upload-options>label{color:var(--text)}
.knowledge-card-menu-items button:hover,.knowledge-upload-options>label:hover{background:var(--soft);color:var(--primary)}

.knowledge-card-menu-items .knowledge-delete-button {
  color: var(--danger)
}

.knowledge-card-menu-items .knowledge-delete-button:hover {
  background: var(--danger-soft);
  color: var(--danger)
}

.knowledge-delete-copy {
  color: var(--text)
}

.knowledge-delete-copy > svg {
  color: var(--danger);
  flex-shrink: 0
}

.knowledge-delete-error {
  margin-top: 10px;
  overflow-wrap: anywhere
}
.knowledge-catalog-toolbar .search-input,.knowledge-file-filters .search-input,.knowledge-file-filters .icon-button{border-color:var(--border)}
.knowledge-page .button.primary{background:var(--primary);border-color:var(--primary);box-shadow:none}
.knowledge-page .button.primary:hover{background:color-mix(in srgb,var(--primary) 84%,var(--text))}
.knowledge-detail-header{padding-bottom:10px;border-bottom:1px solid var(--border);margin-bottom:14px}
.knowledge-tabs{gap:2px;min-width:0;overflow-x:auto}
.knowledge-tabs>button{min-height:40px;border-radius:5px;color:var(--muted);font-size:12px}
.knowledge-tabs>button.active{background:var(--soft);color:var(--primary)}
.knowledge-document-toolbar{padding:12px 0 16px;align-items:flex-start}
.knowledge-statistics{margin-left:auto}
.knowledge-statistics>span{min-height:38px;color:var(--muted);font-size:11px}
.knowledge-statistics strong{color:var(--text);font-size:13px;font-weight:650}
.knowledge-files-panel{border-radius:6px;min-width:0}
.knowledge-files-heading{min-height:68px;padding:12px 18px}
.knowledge-files-heading h2{font-size:15px;font-weight:650}
.knowledge-file-filters{flex-wrap:wrap}
.knowledge-file-filters .search-input{width:220px}
.knowledge-file-table th,.knowledge-file-table td,.knowledge-jobs-panel th,.knowledge-jobs-panel td{font-size:12px;padding:14px 16px}
.knowledge-file-table thead{background:var(--surface);color:var(--muted)}
.knowledge-file-icon{background:var(--soft);color:var(--primary)}
.knowledge-file-title{font-size:13px}
.knowledge-file-table .knowledge-document-actions .text-button{font-size:12px}
.knowledge-files-panel .table-wrap{max-width:100%;overflow-x:auto}
.knowledge-files-panel table{min-width:800px}
.knowledge-search-panel{background:var(--surface);border-radius:6px}
.knowledge-search-panel .search-result{background:var(--surface)}
.knowledge-upload-progress{background:var(--soft)}
.knowledge-page :deep(.empty-state){color:var(--muted)}
@media(max-width:768px){.knowledge-document-toolbar{display:block}.knowledge-statistics{margin:14px 0 0}.knowledge-card-grid{grid-template-columns:repeat(auto-fill,minmax(min(100%,270px),1fr))}.knowledge-detail-header{gap:8px}.knowledge-tabs{order:3;flex-basis:100%}.knowledge-files-heading{align-items:stretch}.knowledge-file-filters{width:100%}.knowledge-file-filters .search-input{flex:1;min-width:160px}}
@media(max-width:430px){.knowledge-catalog-toolbar{gap:8px}.knowledge-create{margin-left:auto}.knowledge-statistics>span{flex:1;justify-content:center}.knowledge-tabs>button{padding:8px 10px}.knowledge-file-filters :deep(.ui-select){max-width:130px}}
</style>
