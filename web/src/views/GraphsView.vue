<script setup lang="ts">
// 维护实体关系与来源，通过后端执行检索和流式抽取。
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import Icon from '../components/Icon.vue'
import Pagination from '../components/Pagination.vue'
import PageState from '../components/PageState.vue'
import Modal from '../components/Modal.vue'
import JsonEditor from '../components/JsonEditor.vue'
import EmptyState from '../components/EmptyState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import ResourceEditor from '../components/ResourceEditor.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import { api, apiPage, report, stream } from '../lib/api'
import { toast, capable } from '../lib/state'
import { can, pretty } from '../lib/types'
import type { Resource, Json } from '../lib/types'
const graphs = ref<Resource[]>([]), selected = ref(''), entities = ref<Json[]>([]), relations = ref<Json[]>([]), selectedEntity = ref<Json>(), mode = ref('explore'), query = ref(''), startId = ref(''), endId = ref(''), depth = ref(3), busy = ref(false), extractionText = ref(''), documentId = ref(''), extractionOutput = ref(''), editor = ref(false), entityModal = ref(false), relationModal = ref(false), editingId = ref(''), zoom = ref(1), resourceEditor = ref(false), sourceDetail = ref<Json>(), resultInfo = ref('')
const entityForm = ref<Json>({ name: '', type: '实体', properties: {}, sourceIds: [] }), relationForm = ref<Json>({ fromId: '', toId: '', type: '关联', properties: {}, sourceIds: [] }), sourceText = ref('')
const statistics = ref<Json>({}), relationEditingId = ref('')
const entityName = ref(''), entityType = ref(''), relationName = ref(''), relationType = ref('')
const graphPage = ref(1), graphPageSize = ref(12), graphTotal = ref(0), graphQuery = ref(''), graphSearch = ref(''), graphsLoading = ref(false), graphsError = ref(''), selectedGraph = ref<Resource>()
const versions = ref<Json[]>([]), versionsOpen = ref(false), versionsLoading = ref(false), versionsError = ref(''), versionPage = ref(1), versionPageSize = ref(20), versionTotal = ref(0)
let graphRequest = 0, dataRequest = 0, versionsRequest = 0, graphTimer: ReturnType<typeof setTimeout> | undefined
const graph = computed(() => selectedGraph.value?.id === selected.value ? selectedGraph.value : graphs.value.find(item => item.id === selected.value))
const nodes = computed<Json[]>(() => entities.value.map((item,index) => { const angle = index * 2.39996; const radius = Math.min(270, 85 + Math.sqrt(index) * 42); return { ...item, x: 430 + Math.cos(angle) * radius, y: 330 + Math.sin(angle) * radius } }))
const colors = ['#477de1','#19a58d','#9470d7','#d9973c','#d76f8e']
const types = computed(() => [...new Set(entities.value.map(item => item.type || '实体'))])
const color = (type: string) => colors[types.value.indexOf(type) % colors.length]
const nodeById = (id: string) => nodes.value.find(item => item.id === id)
/** 图谱空间候选使用后端分页，切换候选页不清除正在探索的图。 */
async function load() {
  const request = ++graphRequest
  graphsLoading.value = true; graphsError.value = ''
  try {
    const result = await apiPage<Resource>('/resources', { page: graphPage.value, pageSize: graphPageSize.value, type: 'GRAPH', actions: 'USE,VIEW,EDIT,PUBLISH,ASSIGN', q: graphSearch.value })
    if (request !== graphRequest) return
    graphs.value = result.items; graphTotal.value = result.total
    if (graphPage.value > Math.max(1, result.totalPages)) { graphPage.value = Math.max(1, result.totalPages); return }
    if (!selected.value) { selected.value = result.items[0]?.id || ''; await chooseGraph() }
    else if (!graph.value) { const id = selected.value, target = await api<Resource>(`/resources/${encodeURIComponent(id)}`); if (request !== graphRequest || selected.value !== id) return; selectedGraph.value = target; await loadData() }
  } catch (cause) { if (request === graphRequest) { graphsError.value = (cause as Error).message; report(cause) } }
  finally { if (request === graphRequest) graphsLoading.value = false }
}
/** 选中空间保留独立快照，避免翻动资源候选后丢失原有操作权限。 */
async function chooseGraph() {
  const id = selected.value, request = ++dataRequest
  busy.value = false
  ++versionsRequest; versionsOpen.value = false
  selectedGraph.value = graphs.value.find(item => item.id === selected.value)
  if (!selectedGraph.value && id) { try { const target = await api<Resource>(`/resources/${encodeURIComponent(id)}`); if (request !== dataRequest || selected.value !== id) return; selectedGraph.value = target } catch (cause) { if (request === dataRequest) report(cause); return } }
  await loadData()
}
watch(graphQuery, value => { clearTimeout(graphTimer); ++graphRequest; graphTimer = setTimeout(() => { const text = value.trim(); if (graphSearch.value === text) { if (graphPage.value === 1) void load(); else graphPage.value = 1 } else graphSearch.value = text }, 250) })
watch([graphSearch, graphPageSize], () => { if (graphPage.value === 1) void load(); else graphPage.value = 1 })
watch(graphPage, load)
onUnmounted(() => { clearTimeout(graphTimer); ++graphRequest; ++dataRequest; ++versionsRequest })
// 筛选交给后端在来源权限过滤后执行；计数不由当前屏幕节点数量推算。
function filters() { return { entityName: entityName.value, entityType: entityType.value, relationName: relationName.value, relationType: relationType.value } }
async function loadData() {
  const id = selected.value, target = graph.value, request = ++dataRequest
  if (!id) { entities.value = []; relations.value = []; statistics.value = {}; busy.value = false; return }
  busy.value = true
  try {
    const stats = can(target, 'VIEW') || can(target, 'USE') ? await api(`/graphs/${id}/statistics`) : {}
    // 节点和边属于同一个图查询，保留完整关系集合，不套用列表分页裁断边。
    const data = can(target, 'VIEW') ? await api(`/graphs/${id}/data?${new URLSearchParams(filters())}`) : { entities: [], relations: [] }
    if (request !== dataRequest || selected.value !== id) return
    statistics.value = stats; entities.value = data.entities || []; relations.value = data.relations || []
    selectedEntity.value = undefined; resultInfo.value = ''
  } catch (cause) { if (request === dataRequest) report(cause) } finally { if (request === dataRequest) busy.value = false }
}
/** 图谱变更历史独立分页，来源正文仍由服务端按原有授权过滤。 */
async function showVersions() { const reset = versionPage.value !== 1; versions.value = []; versionPage.value = 1; versionsOpen.value = true; if (!reset) await loadVersions() }
async function loadVersions() {
  const id = selected.value, request = ++versionsRequest
  if (!id || !versionsOpen.value) return
  versionsLoading.value = true; versionsError.value = ''
  try { const result = await apiPage<Json>(`/graphs/${id}/versions`, { page: versionPage.value, pageSize: versionPageSize.value }); if (request === versionsRequest && selected.value === id) { versions.value = result.items; versionTotal.value = result.total } }
  catch (cause) { if (request === versionsRequest) { versionsError.value = (cause as Error).message; report(cause) } }
  finally { if (request === versionsRequest) versionsLoading.value = false }
}
watch(versionPage, loadVersions)
watch(versionPageSize, () => { if (versionPage.value === 1) void loadVersions(); else versionPage.value = 1 })
onMounted(load)
function editEntity(item?: Json) { editingId.value = item?.id || ''; entityForm.value = item ? JSON.parse(JSON.stringify(item)) : { name: '', type: '实体', properties: {}, sourceIds: [] }; sourceText.value = entityForm.value.sourceIds.join(','); entityModal.value = true }
async function saveEntity() { try { await api(`/graphs/${selected.value}/entities${editingId.value ? `/${editingId.value}` : ''}`, editingId.value ? 'PUT' : 'POST', { name: entityForm.value.name, type: entityForm.value.type, properties: entityForm.value.properties, sourceIds: sourceText.value.split(',').map(item => item.trim()).filter(Boolean) }); toast('实体已保存'); entityModal.value = false; await loadData() } catch (cause) { report(cause) } }
async function deleteEntity(item: Json) { try { await api(`/graphs/${selected.value}/entities/${item.id}`, 'DELETE'); toast('实体已删除'); await loadData() } catch (cause) { report(cause) } }
function newRelation() { relationEditingId.value = ''; relationForm.value = { name: '', fromId: selectedEntity.value?.id || entities.value[0]?.id || '', toId: '', type: '关联', properties: {}, sourceIds: [] }; sourceText.value = ''; relationModal.value = true }
// 编辑保留来源和抽取标识，关系历史由服务端归档。
function editRelation(item: Json) { relationEditingId.value = item.id; relationForm.value = JSON.parse(JSON.stringify(item)); relationForm.value.name ||= item.type; sourceText.value = (item.sourceIds || []).join(','); relationModal.value = true }
async function saveRelation() { try { await api(`/graphs/${selected.value}/relations${relationEditingId.value ? `/${relationEditingId.value}` : ''}`, relationEditingId.value ? 'PUT' : 'POST', { ...relationForm.value, name: relationForm.value.name || relationForm.value.type, sourceIds: sourceText.value.split(',').map(item => item.trim()).filter(Boolean) }); toast('关系已保存'); relationModal.value = false; await loadData() } catch (cause) { report(cause) } }
async function deleteRelation(item: Json) { try { await api(`/graphs/${selected.value}/relations/${item.id}`, 'DELETE'); toast('关系已删除'); await loadData() } catch (cause) { report(cause) } }
async function search() {
  // 查询与全图加载共用代次，切换图谱后的迟到查询不得覆盖当前结果或 loading。
  const id = selected.value, request = ++dataRequest
  if (!id) return
  busy.value = true
  try {
    const result = await api(`/graphs/${id}/query`, 'POST', { ...filters(), query: query.value, startId: startId.value || undefined, endId: endId.value || undefined, maxDepth: depth.value })
    if (request !== dataRequest || selected.value !== id) return
    entities.value = result.entities || []; relations.value = result.relations || []; resultInfo.value = `${result.paths?.length || 0} 条路径${result.truncated ? ' · 结果已按限制截断' : ''}`
  } catch (cause) { if (request === dataRequest && selected.value === id) report(cause) }
  finally { if (request === dataRequest && selected.value === id) busy.value = false }
}
async function extract() { busy.value = true; extractionOutput.value = ''; try { await stream(`/graphs/${selected.value}/extract`, 'POST', { text: extractionText.value || undefined, documentId: documentId.value || undefined }, event => { const payload = event.payload || event as any; if (event.type?.endsWith('delta')) extractionOutput.value += payload.text || payload.delta || ''; if (event.type?.endsWith('failed')) report(new Error(payload.message || payload.error || '图谱抽取失败')); if (event.type?.endsWith('completed')) extractionOutput.value += '\n' + pretty(payload) }); await loadData() } catch (cause) { report(cause) } finally { busy.value = false } }
async function openSource(id: string) { try { sourceDetail.value = await api(`/graphs/${selected.value}/sources/${id}`) } catch (cause) { report(cause) } }
async function createGraph(value: Json) { try { const item = await api<Resource>('/resources', 'POST', value); selected.value = item.id; selectedGraph.value = item; resourceEditor.value = false; await load(); await loadData(); toast('图谱已创建') } catch (cause) { report(cause) } }
</script>
<template><div class="page-heading"><div><span class="eyebrow">CONNECTED INSIGHTS</span><h1>知识图谱</h1><p>以实体、关系和来源，构建可以探索的企业知识网络</p></div><div class="button-row"><UiSelect v-model="selected" class="compact-select" @change="chooseGraph"><option value="">选择图谱空间</option><option v-if="graph && !graphs.some(item => item.id === graph?.id)" :value="graph.id">{{ graph.name }}（当前）</option><option v-for="item in graphs" :key="item.id" :value="item.id">{{ item.name }}</option></UiSelect><button v-if="capable('RESOURCE_CREATE')" class="button primary" @click="resourceEditor = true"><Icon name="Plus" />新建图谱</button></div></div><div class="panel mb"><div class="toolbar"><div class="search-input"><Icon name="Search" :size="16" /><input v-model="graphQuery" aria-label="搜索图谱空间" placeholder="搜索图谱空间"></div><span class="hint">上方选择器显示当前候选页，翻页保留已选图谱。</span></div><PageState :loading="graphsLoading" :error="graphsError" @retry="load"><p v-if="!graphs.length" class="hint panel-content">没有匹配的图谱空间。</p></PageState><Pagination v-model:page="graphPage" v-model:page-size="graphPageSize" :total="graphTotal" :loading="graphsLoading" /></div><div v-if="graph" class="panel"><div class="panel-title"><Icon name="Network" /><h3>{{ graph.name }}</h3><StatusBadge :status="graph.status" /><span class="text-muted">{{ entities.length }} 个实体 · {{ relations.length }} 个关系</span><div class="toolbar-spacer"></div><button v-if="can(graph,'VIEW')" class="button small" @click="showVersions"><Icon name="History" :size="14" />变更版本</button><button class="icon-button" aria-label="刷新图谱" @click="loadData"><Icon name="RefreshCw" /></button></div><div class="stats-strip"><div><span>抽取覆盖率</span><strong>{{ Number(statistics.extractionCoverage || 0).toFixed(1) }}%</strong><small>{{ statistics.extractedSourceCount || 0 }} / {{ statistics.sourceCount || 0 }} 个当前获权来源</small></div><div><span>抽取记录 / 失败</span><strong>{{ statistics.extractionCount || 0 }} / {{ statistics.failedExtractionCount || 0 }}</strong></div><div class="strip-note"><span>覆盖范围为已绑定且获权的知识文档及显式文本；来源版本变化后须重新抽取。</span></div></div><form class="toolbar wrap" @submit.prevent="loadData"><label class="field"><span>实体名称</span><input v-model="entityName" placeholder="名称包含"></label><label class="field"><span>实体类型</span><input v-model="entityType" placeholder="精确类型"></label><label class="field"><span>关系名称</span><input v-model="relationName" placeholder="名称包含"></label><label class="field"><span>关系类型</span><input v-model="relationType" placeholder="精确类型"></label><button class="button small" :disabled="busy || !can(graph,'VIEW')">筛选</button></form><div class="tabs padded"><button :class="{ active: mode === 'explore' }" @click="mode = 'explore'">可视化探索</button><button v-if="can(graph,'VIEW') || can(graph,'EDIT')" :class="{ active: mode === 'entities' }" @click="mode = 'entities'">实体与关系</button><button v-if="can(graph,'EDIT')" :class="{ active: mode === 'extract' }" @click="mode = 'extract'">智能抽取</button></div><div v-if="mode === 'explore'" class="graph-layout"><div class="graph-main"><form class="graph-search" @submit.prevent="search"><div class="search-input"><Icon name="Search" :size="16" /><input v-model="query" placeholder="检索实体、关系"></div><button class="button primary small" :disabled="busy || !can(graph,'USE')">探索</button><button class="button small" type="button" @click="loadData">全图</button></form><div class="graph-svg-wrap"><div class="graph-zoom"><button class="icon-button" aria-label="缩小图谱" @click="zoom = Math.max(.5,zoom-.1)"><Icon name="Minus" /></button><span>{{ Math.round(zoom*100) }}%</span><button class="icon-button" aria-label="放大图谱" @click="zoom = Math.min(2,zoom+.1)"><Icon name="Plus" /></button><button class="icon-button" aria-label="重置缩放" @click="zoom = 1"><Icon name="Maximize2" /></button></div><svg v-if="entities.length" viewBox="0 0 860 660" class="graph-svg" role="img" aria-label="实体关系图"><defs><marker id="graph-arrow" viewBox="0 0 10 10" refX="26" refY="5" markerWidth="5" markerHeight="5" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z" fill="#a8b9ce" /></marker></defs><g :transform="`translate(${430*(1-zoom)},${330*(1-zoom)}) scale(${zoom})`"><g v-for="relation in relations" :key="relation.id"><template v-if="nodeById(relation.fromId) && nodeById(relation.toId)"><line :x1="nodeById(relation.fromId)!.x" :y1="nodeById(relation.fromId)!.y" :x2="nodeById(relation.toId)!.x" :y2="nodeById(relation.toId)!.y" stroke="#c5d4e7" stroke-width="1.8" marker-end="url(#graph-arrow)" /><text :x="(nodeById(relation.fromId)!.x+nodeById(relation.toId)!.x)/2" :y="(nodeById(relation.fromId)!.y+nodeById(relation.toId)!.y)/2-6" class="edge-label">{{ relation.name || relation.type }}</text></template></g><g v-for="node in nodes" :key="node.id" class="graph-node" tabindex="0" @click="selectedEntity = node" @keydown.enter="selectedEntity = node"><circle :cx="node.x" :cy="node.y" :r="selectedEntity?.id === node.id ? 30 : 24" :fill="color(node.type)" fill-opacity=".12" :stroke="color(node.type)" :stroke-width="selectedEntity?.id === node.id ? 3 : 1.5" /><text :x="node.x" :y="node.y+5" text-anchor="middle" :fill="color(node.type)" font-size="13">{{ node.name.slice(0,3) }}</text><text :x="node.x" :y="node.y+45" text-anchor="middle" class="node-label">{{ node.name }}</text></g></g></svg><EmptyState v-else title="图谱暂无实体" description="手动添加实体关系，或使用已配置模型从文本抽取。" icon="Network" /><div class="graph-legend"><span v-for="type in types" :key="type"><i :style="{background:color(type)}"></i>{{ type }}</span><small>{{ resultInfo }}</small></div></div></div><aside class="graph-inspector"><h3>探索与实体详情</h3><label class="field"><span>起点实体</span><UiSelect v-model="startId"><option value="">不限</option><option v-for="item in entities" :key="item.id" :value="item.id">{{ item.name }}</option></UiSelect></label><label class="field"><span>终点实体</span><UiSelect v-model="endId"><option value="">不限</option><option v-for="item in entities" :key="item.id" :value="item.id">{{ item.name }}</option></UiSelect></label><label class="field"><span>探索深度</span><input v-model.number="depth" type="number" min="1" max="10"></label><button class="button full" :disabled="busy || !can(graph,'USE')" @click="search">查询关系路径</button><template v-if="selectedEntity"><div class="form-section mt">{{ selectedEntity.name }}</div><dl class="detail-list"><dt>类型</dt><dd>{{ selectedEntity.type }}</dd><dt>标识</dt><dd>{{ selectedEntity.id }}</dd></dl><pre class="result-block">{{ pretty(selectedEntity.properties) }}</pre><h4>来源</h4><button v-for="source in selectedEntity.sourceIds" :key="source" class="source-link text-button" @click="openSource(source)"><Icon name="FileText" :size="14" />{{ source }}</button><div v-if="can(graph,'EDIT')" class="button-row mt"><button class="button small" @click="editEntity(selectedEntity)">编辑实体</button><button class="button small" @click="newRelation">添加关系</button></div></template><p v-else class="hint mt">点击图中的实体查看属性、来源与编辑入口。</p></aside></div><div v-if="mode === 'entities'" class="panel-content"><div class="button-row mb"><button v-if="can(graph,'EDIT')" class="button primary" @click="editEntity()"><Icon name="Plus" />添加实体</button><button v-if="can(graph,'EDIT')" class="button" @click="newRelation"><Icon name="Link" />添加关系</button></div><div class="table-wrap"><table><thead><tr><th>实体</th><th>类型</th><th>来源</th><th>属性</th><th>操作</th></tr></thead><tbody><tr v-for="item in entities" :key="item.id"><td>{{ item.name }}</td><td>{{ item.type }}</td><td>{{ item.sourceIds?.length || 0 }}</td><td><code>{{ JSON.stringify(item.properties) }}</code></td><td><div v-if="can(graph,'EDIT')" class="button-row"><button class="text-button" @click="editEntity(item)">编辑</button><ConfirmAction :message="`删除实体「${item.name}」？`" @confirm="deleteEntity(item)" /></div></td></tr></tbody></table></div><h3 class="mt">关系</h3><div class="table-wrap"><table><thead><tr><th>起点</th><th>关系名称 / 类型</th><th>终点</th><th>来源</th><th>操作</th></tr></thead><tbody><tr v-for="item in relations" :key="item.id"><td>{{ entities.find(entity => entity.id === item.fromId)?.name || item.fromId }}</td><td>{{ item.name || item.type }}<small class="table-sub">{{ item.type }}</small></td><td>{{ entities.find(entity => entity.id === item.toId)?.name || item.toId }}</td><td>{{ item.sourceIds?.length || 0 }}</td><td><div v-if="can(graph,'EDIT')" class="button-row"><button class="text-button" @click="editRelation(item)">编辑</button><ConfirmAction message="删除这条关系？" @confirm="deleteRelation(item)" /></div></td></tr></tbody></table></div></div><div v-if="mode === 'extract'" class="panel-content"><div class="notice-box"><Icon name="Sparkles" /><p>从已授权文档或明确输入的文本中抽取实体关系。真实模型返回通过 SSE 展示，完成后刷新图谱。</p></div><label class="field"><span>已有文档 ID（可选）</span><input v-model="documentId" placeholder="知识文档标识"></label><label class="field"><span>抽取文本</span><textarea v-model="extractionText" rows="10" placeholder="粘贴需要抽取的业务知识文本"></textarea></label><button class="button primary" :disabled="busy || (!documentId && !extractionText.trim()) || !can(graph,'EDIT')" @click="extract"><Icon :name="busy ? 'LoaderCircle' : 'Sparkles'" :class="{ spin: busy }" />{{ busy ? '正在抽取…' : '开始抽取' }}</button><pre v-if="extractionOutput" class="result-block">{{ extractionOutput }}</pre></div></div><EmptyState v-else title="创建你的知识图谱" description="以实体与关系组织知识，保留每条关联的原始来源。" icon="Network" /><Modal v-if="versionsOpen" title="图谱变更版本" wide @close="versionsOpen = false; ++versionsRequest"><PageState :loading="versionsLoading" :error="versionsError" @retry="loadVersions"><EmptyState v-if="!versions.length" title="暂无变更版本" /><details v-for="(version,index) in versions" :key="version.id || index" class="record-details"><summary>{{ version.name || version.type || '实体与关系快照' }} · v{{ version.version || 1 }}</summary><pre>{{ pretty(version) }}</pre></details></PageState><Pagination v-model:page="versionPage" v-model:page-size="versionPageSize" :total="versionTotal" :loading="versionsLoading" /></Modal><Modal v-if="sourceDetail" title="图谱来源" @close="sourceDetail = undefined"><a v-if="sourceDetail.downloadUrl" class="button primary" :href="sourceDetail.downloadUrl"><Icon name="Download" />下载已授权原文</a><p v-if="sourceDetail.text" class="source-text">{{ sourceDetail.text }}</p><dl class="detail-list"><dt>版本</dt><dd>{{ sourceDetail.sourceVersion || sourceDetail.version }}</dd><dt>来源标识</dt><dd>{{ sourceDetail.documentId || sourceDetail.id }}</dd></dl></Modal><Modal v-if="entityModal" :title="editingId ? '编辑实体' : '添加实体'" @close="entityModal = false"><form @submit.prevent="saveEntity"><label class="field"><span>实体名称</span><input v-model="entityForm.name" required></label><label class="field"><span>实体类型</span><input v-model="entityForm.type" required placeholder="组织、项目、设备、人员…"></label><label class="field"><span>来源标识（逗号分隔）</span><input v-model="sourceText"></label><JsonEditor v-model="entityForm.properties" label="实体属性" /><div class="editor-actions"><button class="button" type="button" @click="entityModal = false">取消</button><button class="button primary">保存实体</button></div></form></Modal><Modal v-if="relationModal" :title="relationEditingId ? '编辑关系' : '添加关系'" @close="relationModal = false"><form @submit.prevent="saveRelation"><label class="field"><span>关系名称</span><input v-model="relationForm.name" placeholder="默认使用关系类型"></label><label class="field"><span>起点实体</span><UiSelect v-model="relationForm.fromId" required><option v-for="item in entities" :key="item.id" :value="item.id">{{ item.name }}</option></UiSelect></label><label class="field"><span>关系类型</span><input v-model="relationForm.type" required></label><label class="field"><span>终点实体</span><UiSelect v-model="relationForm.toId" required><option value="">选择终点</option><option v-for="item in entities" :key="item.id" :value="item.id">{{ item.name }}</option></UiSelect></label><label class="field"><span>来源标识（逗号分隔）</span><input v-model="sourceText"></label><JsonEditor v-model="relationForm.properties" label="关系属性" /><div class="editor-actions"><button class="button" type="button" @click="relationModal = false">取消</button><button class="button primary">保存关系</button></div></form></Modal><Modal v-if="resourceEditor" title="新建知识图谱" wide @close="resourceEditor = false"><ResourceEditor type="GRAPH" @save="createGraph" @cancel="resourceEditor = false" /></Modal></template>
<style scoped>
.page-heading{margin-bottom:16px;align-items:end}
.page-heading h1{font-size:25px;color:var(--text)}
.page-heading p{font-size:12px;color:var(--muted)}
.page-heading .button-row{align-items:center;flex-wrap:wrap}
.page-heading :deep(.ui-select){min-width:220px}
.panel{min-width:0}
.panel.mb{margin-bottom:14px}
.panel.mb .toolbar{padding:10px 16px}
.panel.mb .search-input{width:min(100%,300px)}
.panel.mb .hint{font-size:11px;color:var(--muted)}
.panel-title{min-height:62px;gap:10px;flex-wrap:wrap}
.panel-title h3{font-size:16px;color:var(--text)}
.panel-title .text-muted{font-size:12px}
.stats-strip{margin:0;border-bottom:1px solid var(--border);background:var(--soft);gap:0}
.stats-strip>div{min-width:0}
.stats-strip strong{font-size:19px;color:var(--text)}
.stats-strip span,.stats-strip small{font-size:11px;color:var(--muted)}
.panel>.toolbar.wrap{padding:14px 18px;gap:12px;border-bottom:1px solid var(--border)}
.panel>.toolbar.wrap .field{min-width:135px;flex:1;margin:0}
.panel>.toolbar.wrap .field span{font-size:11px}
.panel>.tabs{overflow-x:auto;white-space:nowrap}
.panel>.tabs button{min-height:44px;font-size:12px}
.graph-layout{min-height:590px;max-width:100%;overflow:hidden}
.graph-main{min-width:0}
.graph-search{padding:12px 16px;flex-wrap:wrap;background:var(--surface)}
.graph-search .search-input{min-width:180px}
.graph-svg-wrap{min-width:0;min-height:500px;background-color:var(--soft);background-image:radial-gradient(circle,color-mix(in srgb,var(--border) 82%,transparent) .7px,transparent .8px)}
.graph-svg{display:block;width:100%;height:100%;min-height:500px;max-height:690px}
.graph-inspector{width:278px;padding:18px;border-color:var(--border);background:var(--surface);min-width:0}
.graph-inspector h3{font-size:14px;color:var(--text);margin:0 0 18px}
.graph-inspector .field span,.graph-inspector h4{font-size:11px;color:var(--muted)}
.graph-inspector .hint,.detail-list{font-size:12px;color:var(--muted)}
.detail-list dd{color:var(--text)}
.graph-zoom{gap:5px;padding:4px;background:var(--surface)}
.graph-zoom .icon-button{min-width:38px;min-height:38px}
.graph-zoom>span{font-size:11px;color:var(--text);min-width:44px;text-align:center}
.graph-legend{left:16px;right:16px;bottom:12px;padding:9px 12px;background:var(--surface);border:1px solid var(--border);border-radius:5px}
.graph-legend span,.graph-legend small{font-size:11px;color:var(--muted)}
.graph-node:focus-visible{outline:none}
.graph-node:focus-visible circle{stroke-width:4;filter:drop-shadow(0 0 3px var(--primary))}
.graph-node .node-label{fill:var(--text);font-size:12px}
.graph-node text:first-of-type{font-weight:650}
.edge-label{fill:var(--muted);stroke:var(--soft);font-size:10px}
.panel-content .table-wrap{max-width:100%;overflow-x:auto}
.panel-content table{min-width:660px}
@media(max-width:1050px){.graph-layout{flex-direction:column}.graph-inspector{width:100%;display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:12px;border-left:0;border-top:1px solid var(--border)}.graph-inspector h3,.graph-inspector .form-section,.graph-inspector .detail-list,.graph-inspector .result-block,.graph-inspector .hint{grid-column:1/-1}.graph-svg-wrap{min-height:440px}.graph-svg{min-height:440px}}
@media(max-width:600px){.page-heading .button-row{width:100%}.page-heading :deep(.ui-select){min-width:0;flex:1}.graph-inspector{grid-template-columns:repeat(2,minmax(0,1fr))}.graph-inspector .field:nth-of-type(3),.graph-inspector>.button{grid-column:1/-1}.graph-search .search-input{flex-basis:100%}.graph-svg-wrap,.graph-svg{min-height:420px}.graph-legend{max-height:80px;overflow:auto}.panel-title{padding:12px}.panel>.toolbar.wrap{padding:12px}}
</style>
