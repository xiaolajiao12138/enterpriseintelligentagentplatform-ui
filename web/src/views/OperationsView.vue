<script setup lang="ts">
// 运维跨用户追踪仅使用专用元数据接口；本人正文仍由原有本人接口保护。
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useRouter} from 'vue-router'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import EmptyState from '../components/EmptyState.vue'
import StatusBadge from '../components/StatusBadge.vue'
import PageState from '../components/PageState.vue'
import Pagination from '../components/Pagination.vue'
import RetentionPanel from '../components/RetentionPanel.vue'
import PersonPicker from '../components/PersonPicker.vue'
import OrganizationPicker from '../components/OrganizationPicker.vue'
import {api, ApiError, apiPage, report} from '../lib/api'
import {lookupOrganizations} from '../lib/organizations'
import {state, toast} from '../lib/state'
import type {Json, Organization, Person} from '../lib/types'
import {formatDate, pretty, resourceTypes, shortId} from '../lib/types'

const router=useRouter(),isAdmin=computed(()=>!!state.actor?.platformAdmin)
const tab = ref('overview'), runs = ref<Json[]>([]), usage = ref<Json[]>([]), audits = ref<Json[]>([]),
    mcpCalls = ref<Json[]>([]), quotas = ref<Json[]>([]), overview = ref<Json>(), integrity = ref<Json>(),
    detail = ref<Json>(), auditDetail = ref<Json>(), auditDetailId = ref(''), auditDetailLoading = ref(false),
    auditDetailError = ref(''), quotaForm = ref<Json>()
const personNames = ref<Record<string, string>>({}), filterPerson = ref<Person>(), quotaPerson = ref<Person>(),
    organizationNames = ref<Record<string, string>>({}), loading = ref(false), saving = ref(false),
    checking = ref(false), error = ref(''), retentionRefresh = ref(0), selected = ref<string[]>([])
const filters=ref({userId:'',orgId:'',resourceId:'',from:'',to:'',status:'',action:'',module:''}),range=ref('7D')
const personFilterOpen = ref(false)
const summary=computed(()=>overview.value?.summary||{}),trend=computed<Json[]>(()=>overview.value?.trend||[]),maxTokens=computed(()=>Math.max(1,...trend.value.map(day=>Number(day.tokens))))
const successRate=computed(()=>summary.value.successRate==null?'—':`${(summary.value.successRate*100).toFixed(1)}%`)
const statusOptions = computed(() => tab.value === 'runs' ? ['QUEUED', 'RUNNING', 'WAITING_INPUT', 'COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'] : tab.value === 'usage' ? ['RESERVED', 'SETTLED', 'UNKNOWN'] : tab.value === 'audits' ? ['SUCCEEDED', 'DENIED', 'FAILED', 'RECORDED'] : ['SUCCEEDED', 'FAILED', 'RECORDED'])
const auditModuleLabels: Record<string, string> = {
  ...Object.fromEntries(resourceTypes.map(({value, label}) => [value, label])),
  RESOURCE: '资源管理',
  RUNTIME: '运行',
  SESSION: '会话',
  API_KEY: 'API Key',
  API_KEY_BUNDLE: 'API Key 资源包',
  USER: '人员',
  USER_DIRECTORY: '人员目录',
  ORGANIZATION_DIRECTORY: '组织目录',
  ORGANIZATION_SYNC_BATCH: '组织同步批次',
  CREDENTIAL: '凭证',
  KNOWLEDGE_VECTOR_CREDENTIAL: '知识向量凭证',
  RETENTION_POLICY: '保留策略',
  RETENTION_ARCHIVE: '数据归档',
  SCHEDULE: '计划',
  SCHEDULE_TRIGGER: '计划触发',
  QUOTA: '配额',
  FILE: '文件',
  FILE_FOLDER: '文件夹',
  KNOWLEDGE_DOCUMENT: '知识文档',
  KNOWLEDGE_JOB: '知识任务',
  GRAPH: '知识图谱',
  GRAPH_ENTITY: '图谱实体',
  GRAPH_RELATION: '图谱关系',
  GRAPH_SOURCE: '图谱来源',
  SESSION_SHARE: '会话分享',
  ATTACHMENT_MIGRATION: '附件迁移',
}
const visibleAudits = computed(() => (tab.value === 'mcp' ? mcpCalls.value : audits.value).map(item => {
  const target = item.summary?.target
  const targetId = target?.id || item.resourceId
  const targetType = target?.type
  return {
    item,
    target,
    targetId,
    targetLabel: targetType ? auditModuleLabels[targetType] || targetType : '对象',
    relatedResourceId: item.resourceId === targetId ? undefined : item.resourceId,
  }
}))
const auditActionLabels: Record<string, string> = {
  RESOURCE_CREATED: '创建资源',
  RESOURCE_UPDATED: '更新资源',
  RESOURCE_PUBLISHED: '发布资源',
  RESOURCE_DISABLED: '停用资源',
  RESOURCE_ENABLED: '启用资源',
  RESOURCE_DELETED: '删除资源',
  RESOURCE_BUNDLE_CREATED: '创建资源包',
  RESOURCE_BUNDLE_UPDATED: '更新资源包',
  RESOURCE_BUNDLE_DELETED: '删除资源包',
  RESOURCE_BUNDLE_GRANTED: '分配资源包',
  RESOURCE_BUNDLE_GRANT_REVOKED: '撤销资源包分配',
  ROLE_SAVED: '保存角色',
  ROLE_ASSIGNED: '分配角色',
  ROLE_ASSIGNMENT_REVOKED: '撤销角色分配',
  SCRIPT_VERSION_UPLOADED: '上传脚本版本',
  SKILL_PACKAGE_IMPORTED: '导入 Skill 包',
  MCP_TOOLS_DISCOVERED: '发现 MCP 工具',
  SESSION_METADATA_UPDATED: '更新会话信息',
  SESSION_SHARE_CREATED: '创建会话分享',
  SESSION_SHARE_REVOKED: '撤销会话分享',
  CAPABILITY_SUCCEEDED: '调用成功',
  CAPABILITY_FAILED: '调用失败',
  API_KEY_CREATE: '创建 API Key',
  API_KEY_UPDATE: '更新 API Key',
  API_KEY_BINDINGS_UPDATE: '更新 API Key 资源包绑定',
  API_KEY_ROTATE: '轮换 API Key',
  API_KEY_DELETE: '删除 API Key',
  API_KEY_REVOKE: '吊销 API Key',
  USER_DIRECTORY_SYNC: '同步人员目录',
  USER_REFRESH: '同步人员信息',
  ORGANIZATION_SYNC: '同步组织目录',
  ORGANIZATION_SYNC_COMPLETED: '完成组织目录同步',
  CREDENTIAL_SAVED: '保存凭证',
  RETENTION_POLICY_SAVE: '保存保留策略',
  RETENTION_ARCHIVE_REQUESTED: '请求数据归档',
  RETENTION_ARCHIVE_FAILED: '数据归档失败',
  RETENTION_ARCHIVE_PARTIAL_FAILED: '数据归档部分失败',
  RETENTION_ARCHIVE_DISABLED_OR_EMPTY: '归档未执行',
  RETENTION_ARCHIVE_COMPLETED: '完成数据归档',
  QUOTA_SAVED: '保存配额',
  SCHEDULE_CREATE: '创建计划',
  SCHEDULE_UPDATE: '更新计划',
  SCHEDULE_DELETE: '删除计划',
  SCHEDULE_TRIGGER_ACCEPTED: '接受计划触发',
  SCHEDULE_TRIGGER_COMPLETED: '完成计划触发',
  SCHEDULE_TRIGGER_CANCELLED: '取消计划触发',
  FILE_UPLOADED: '上传文件',
  FILE_PREVIEW_OPENED: '预览文件',
  FILE_DOWNLOAD_OPENED: '下载文件',
  FILE_FOLDER_CREATED: '创建文件夹',
  FILE_FOLDER_MOVED: '移动文件夹',
  FILE_FOLDER_REMOVED: '移除文件夹',
  FILE_METADATA_UPDATED: '更新文件信息',
  FILE_REMOVED: '移除文件',
  KNOWLEDGE_DOCUMENT_ADDED: '添加知识文档',
  KNOWLEDGE_DOCUMENT_VERSION_ADDED: '添加知识文档版本',
  KNOWLEDGE_DOCUMENT_CHUNKS_READ: '查看文档切片',
  KNOWLEDGE_DOCUMENT_DELETED: '删除知识文档',
  KNOWLEDGE_DOCUMENT_RETRY_REQUESTED: '请求重试文档处理',
  KNOWLEDGE_REBUILD_REQUESTED: '请求重建知识索引',
  KNOWLEDGE_SEARCHED: '检索知识库',
  KNOWLEDGE_JOB_RETRY_REQUESTED: '请求重试知识任务',
  GRAPH_DATA_READ: '读取图谱数据',
  GRAPH_ENTITY_CREATED: '创建图谱实体',
  GRAPH_ENTITY_UPDATED: '更新图谱实体',
  GRAPH_ENTITY_DELETED: '删除图谱实体',
  GRAPH_ENTITIES_MERGED: '合并图谱实体',
  GRAPH_RELATION_CREATED: '创建图谱关系',
  GRAPH_RELATION_UPDATED: '更新图谱关系',
  GRAPH_RELATION_DELETED: '删除图谱关系',
  GRAPH_VERSIONS_READ: '查看图谱版本',
  GRAPH_SOURCE_READ: '查看图谱来源',
  GRAPH_QUERIED: '查询图谱',
  GRAPH_EXTRACTION_REQUESTED: '请求图谱抽取',
  GRAPH_EXTRACTION_EXECUTED: '执行图谱抽取',
  GRAPH_REBUILD_REQUESTED: '请求重建图谱',
  GRAPH_REBUILD_EXECUTED: '执行图谱重建',
  ATTACHMENT_MIGRATION_ACCEPTED: '接受附件迁移',
  ATTACHMENT_MIGRATION_JOB_LINKED: '关联附件迁移任务',
  ATTACHMENT_MIGRATION_COLLECTION_COMPLETED: '完成附件迁移采集',
  KNOWLEDGE_VECTOR_CREDENTIAL_CREATE: '创建知识向量凭证',
  SESSION_CREATED: '创建会话',
  SESSION_MESSAGES_READ: '读取会话消息',
  SESSION_DELETED: '删除会话',
  SESSION_SHARE_READ: '读取会话分享',
}

// 时间结束值为排他UTC上界，与后端及CSV导出采用同一契约。
function query(kind: string, includeDetails = false) {
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(filters.value)) {
    if (!value || (key === 'status' && kind !== tab.value)) continue
    if (key === 'action' || key === 'module') {
      if (kind !== 'audits' && kind !== 'mcp') continue
      const labels = key === 'action' ? auditActionLabels : auditModuleLabels
      const code = Object.entries(labels).find(([, label]) => label === value)?.[0]
      params.set(key, code ?? value)
    } else {
      params.set(key, value)
    }
  }
  if (kind === 'overview') params.set('range', range.value)
  if (kind === 'audits' && includeDetails) params.set('includeDetails', 'true')
  const search = params.toString()
  return search ? `?${search}` : ''
}
type OperationsList='runs'|'usage'|'quotas'|'audits'|'mcp'
const pages=ref<Record<OperationsList,{page:number;pageSize:number;total:number}>>({runs:{page:1,pageSize:20,total:0},usage:{page:1,pageSize:20,total:0},quotas:{page:1,pageSize:20,total:0},audits:{page:1,pageSize:20,total:0},mcp:{page:1,pageSize:20,total:0}})
const activePaging=computed(()=>pages.value[tab.value as OperationsList])
const listPaths:Record<OperationsList,string>={runs:'/operations/traces',usage:'/operations/usage-records',quotas:'/operations/quotas',audits:'/operations/audit-records',mcp:'/operations/mcp-calls'}
let changingTab = false, generation = 0, searchTimer: ReturnType<typeof setTimeout> | undefined
// 只读取活动列表的一页，概览仍使用独立全窗口聚合，CSV查询不带分页参数。
async function load() { clearTimeout(searchTimer); const current = ++generation, kind = tab.value as OperationsList, paging = pages.value[kind]; loading.value = true; error.value = ''; retentionRefresh.value++; try {
    const [summaryResult, result] = await Promise.all([api<Json>(`/operations/overview${query('overview')}`), paging ? apiPage<Json>(`${listPaths[kind]}${kind === 'quotas' ? '' : query(kind)}`, { page: paging.page, pageSize: paging.pageSize }) : Promise.resolve(undefined)]);
    if (current !== generation)
        return;
    overview.value = summaryResult;
    if (result && paging) {
        const target = { runs, usage, quotas, audits, mcp: mcpCalls }[kind];
      const userIds = kind === 'runs' ? result.items.map(item => item.userId) : kind === 'usage' ? result.items.map(item => item.userId) : kind === 'quotas' ? result.items.filter(item => item.subjectType === 'USER').map(item => item.subjectId) : []
      await Promise.all([loadPersonNames(userIds.filter((id: unknown): id is string => typeof id === 'string'), () => current === generation), (async () => {
        try {
          const organizations = await lookupOrganizations(kind === 'quotas' ? result.items.filter(item => item.subjectType === 'ORG').map(item => item.subjectId) : [])
          if (current === generation) rememberOrganizations(organizations)
        } catch (cause) {
          if (!(cause instanceof ApiError && cause.status === 403 && cause.code === 'PERMISSION_DENIED')) throw cause
        }
      })()])
      if (current !== generation)
        return;
        target.value = result.items;
        Object.assign(paging, { page: result.page, pageSize: result.pageSize, total: result.total });
        selected.value = selected.value.filter(id => quotas.value.some(item => item.id === id));
        if (!result.items.length && result.page > Math.max(1, result.totalPages)) {
            paging.page = Math.max(1, result.totalPages);
            if (result.total > 0)
                await load();
        }
    }
}
catch (cause) {
    if (current === generation) {
        error.value = (cause as Error).message;
        report(cause);
    }
}
finally {
    if (current === generation)
        loading.value = false;
} }
// 所有筛选均回第一页；文本输入防抖并同步作废旧请求。
function applyFilters(delay = 0) { for (const paging of Object.values(pages.value))
    paging.page = 1; selected.value = []; ++generation; clearTimeout(searchTimer); if (delay)
    searchTimer = setTimeout(() => void load(), delay);
else
    void load(); }
// 按新页码请求服务端列表，不对本地数组截取。
function changePage(value: number) { if (!activePaging.value)
    return; activePaging.value.page = value; selected.value = []; void load(); }
// 调整每页数量时返回第一页，并重新请求服务端。
function changePageSize(value: number) { if (!activePaging.value)
    return; activePaging.value.pageSize = value; activePaging.value.page = 1; selected.value = []; void load(); }
watch(()=>[filters.value.resourceId,filters.value.action,filters.value.module],()=>{if(!changingTab)applyFilters(250)},{flush:'sync'})
watch(() => [filters.value.userId, filters.value.orgId, filters.value.from, filters.value.to, filters.value.status, range.value], ([, orgId], [, previousOrgId]) => {
  if (orgId !== previousOrgId) {
    filterPerson.value = undefined
    if (filters.value.userId) {
      filters.value.userId = '';
      return
    }
  }
  if (!changingTab) applyFilters()
}, {flush: 'sync'})
onMounted(load)
// 标签切换清空仅属于上个列表的条件，避免旧状态值污染另一类查询。
function selectTab(value: string) { ++generation; clearTimeout(searchTimer); changingTab = true; tab.value = value; filters.value.status = ''; filters.value.action = ''; filters.value.module = ''; changingTab = false; if (activePaging.value)
    activePaging.value.page = 1; selected.value = []; void load(); }

onBeforeUnmount(() => {
  ++generation;
  clearTimeout(searchTimer)
})

function rememberOrganizations(items: Organization[]) {
  organizationNames.value = {...organizationNames.value, ...Object.fromEntries(items.map(item => [item.id, item.name]))}
}

async function loadPersonNames(ids: string[], isCurrent: () => boolean = () => true) {
  const unique = [...new Set(ids)];
  for (let offset = 0; offset < unique.length; offset += 100) {
    try {
      const people = await api<Person[]>(`/identity/users/lookup?${new URLSearchParams({ids: unique.slice(offset, offset + 100).join(',')})}`);
      if (!isCurrent()) return;
      personNames.value = {...personNames.value, ...Object.fromEntries(people.map(person => [person.id, person.name]))}
    } catch (cause) {
      if (isCurrent()) report(cause)
    }
  }
}

function personLabel(id?: string) {
  return id ? `${personNames.value[id] || id} · ${id}` : '—'
}

function selectFilterPerson(person: Person | undefined) {
  filterPerson.value = person
  if (person) personFilterOpen.value = false
}

function newQuota(item?: Json) {
  quotaForm.value = item ? JSON.parse(JSON.stringify(item)) : {
    subjectType: 'USER',
    subjectId: '',
    orgScope: 'SELF',
    period: 'DAY',
    enabled: true,
    enforcement: 'BLOCK',
    maxCalls: 100,
    maxConcurrent: 3,
    maxTokens: 100000
  };
  quotaForm.value!.enabled ??= true;
  quotaForm.value!.enforcement ??= 'BLOCK';
  quotaPerson.value = undefined
}

async function saveQuota() {
  if (!quotaForm.value || (quotaForm.value.subjectType === 'USER' && quotaPerson.value?.enabled !== true) || (quotaForm.value.subjectType === 'ORG' && !quotaForm.value.subjectId)) return;
  saving.value = true;
  try {
    const value = {...quotaForm.value};
    for (const key of ['maxCalls', 'maxConcurrent', 'maxTokens']) if (value[key] === '' || value[key] == null) delete value[key];
    await api('/operations/quotas', 'POST', value);
    toast('配额规则已保存');
    quotaForm.value = undefined;
    await load()
  } catch (cause) {
    report(cause)
  } finally {
    saving.value = false
  }
}
// 启停和批量操作逐条复用同一保存入口，报告真实成功数，不冒充原子批处理。
async function setEnabled(items:Json[],enabled:boolean){saving.value=true;let done=0;try{for(const item of items){try{await api('/operations/quotas','POST',{...item,enabled});done++}catch(cause){report(cause)}}toast(`已${enabled?'启用':'停用'} ${done}/${items.length} 条规则`,done===items.length?'success':'error');await load()}finally{saving.value=false}}
async function verifyChain(){checking.value=true;try{integrity.value=await api('/operations/audit-integrity')}catch(cause){report(cause)}finally{checking.value=false}}

async function exportCsv() {
  try {
    const response = await fetch(`/api/operations/audit-records.csv${query('audits', true)}`, {credentials: 'same-origin'});
    if (!response.ok) {
      const value = await response.json();
      throw new Error(value.message || `导出失败 HTTP ${response.status}`)
    }
    const url = URL.createObjectURL(await response.blob());
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = 'platform-audits.csv';
    document.body.append(anchor);
    anchor.click();
    anchor.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch (cause) {
    report(cause)
  }
}
function traceDetail(item:Json){detail.value=item}

let auditDetailRequest = 0

async function openAuditDetail(item: Json) {
  const request = ++auditDetailRequest
  auditDetailId.value = String(item.id || auditDetailId.value)
  auditDetail.value = undefined
  auditDetailError.value = ''
  auditDetailLoading.value = true
  const id = String(item.id)
  try {
    const result = await api<Json>(`/operations/audit-records/${encodeURIComponent(id)}`)
    if (request === auditDetailRequest) auditDetail.value = result
  } catch (cause) {
    if (request === auditDetailRequest) {
      auditDetailError.value = cause instanceof Error ? cause.message : String(cause)
      report(cause)
    }
  } finally {
    if (request === auditDetailRequest) auditDetailLoading.value = false
  }
}

function auditName(value: Json | undefined, fallback = '历史未记录') {
  if (!value) return fallback
  return value.name || (value.id ? `${value.id} · 历史未记录名称` : fallback)
}

function auditIdLabel(id: string) {
  return id.length > 8 ? `${shortId(id)}…` : id
}

function auditOutcome(value: unknown) {
  return ({
    SUCCEEDED: '成功',
    DENIED: '拒绝',
    FAILED: '失败',
    RECORDED: '历史记录'
  } as Record<string, string>)[String(value)] || String(value || '历史未记录')
}

function statusLabel(value: string) {
  return ({
    QUEUED: '排队中',
    RUNNING: '运行中',
    WAITING_INPUT: '等待输入',
    COMPLETED: '已完成',
    FAILED: '失败',
    CANCELLED: '已取消',
    INTERRUPTED: '已中断',
    RESERVED: '已预留',
    SETTLED: '已结算',
    UNKNOWN: '未知',
    SUCCEEDED: '成功',
    DENIED: '拒绝',
    RECORDED: '历史记录'
  } as Record<string, string>)[value] || value
}

function auditSource(value: unknown) {
  return ({
    DIRECT_BUNDLE: '直接资源包',
    DIRECT: '直接资源包',
    PLATFORM_ROLE: '平台角色',
    ROLE: '平台角色',
    API_KEY_BUNDLE: 'API Key 资源包'
  } as Record<string, string>)[String(value)] || String(value || '历史未记录')
}

function auditSubjectType(value: unknown) {
  return ({
    USER: '人员',
    ORG: '组织',
    API_KEY: 'API Key'
  } as Record<string, string>)[String(value)] || String(value || '历史未记录')
}

function auditScope(value: unknown) {
  return value === 'SELF' ? '仅本级' : value === 'SUBTREE' ? '本级及下级' : value || '历史未记录'
}

function auditNameSource(value: unknown, name?: unknown) {
  if (value === 'PUBLISHED_VERSION') return name ? '来自发布版本' : '历史未记录'
  if (value === 'BUSINESS_RECORD' || value === 'CURRENT_RECORD' || (value == null && name)) return '操作时记录'
  if (value === 'SYSTEM_TASK') return '系统任务'
  return '历史未记录'
}

function auditChangeValue(value: unknown) {
  return value == null ? '历史未记录' : typeof value === 'string' ? value : pretty(value)
}

function auditBundleDetails(items: Json[] | undefined) {
  return items?.length ? items.map(item => `${item.name || '历史未记录名称'} (ID ${item.id}, v${item.version ?? '历史未记录'}；动作 ${item.actions?.join('、') || '历史未记录'}；资源 ${auditMembers(item.resources)}；菜单 ${auditMembers(item.menus)})`).join('；') : '历史未记录'
}

function auditMembers(items: Json[] | undefined) {
  return items?.length ? items.map(item => `${item.name || '历史未记录名称'} (${item.type || '项目'} · ${item.id})`).join('；') : '无'
}
</script>
<template>
  <div class="page-heading"><div><span class="eyebrow">OBSERVE & GOVERN</span><h1>运行与治理</h1><p>真实用量、元数据诊断与可验证的内部审计一致性</p></div><button class="button" @click="load"><Icon name="RefreshCw" />刷新数据</button></div>
  <section aria-label="运行数据筛选" class="panel governance-filters">
    <div class="governance-filter-heading">
      <h2>
        <Icon :size="15" name="Settings2"/>
        筛选条件
      </h2>
      <p>时间范围采用 UTC，结束日期不含当天</p>
    </div>
    <div class="governance-filter-grid">
      <div class="governance-filter-field">
        <span>组织 · 含全部下级</span>
        <OrganizationPicker v-model="filters.orgId" class="governance-organization-filter" label="筛选组织"
                            placeholder="全部组织" @selected="rememberOrganizations"/>
      </div>
      <div v-if="isAdmin" class="governance-filter-field">
        <span>用户</span>
        <div class="governance-person-control">
          <button :aria-expanded="personFilterOpen" aria-haspopup="dialog" aria-label="选择筛选用户"
                  class="governance-person-trigger" type="button" @click="personFilterOpen=true">
            <Icon :size="15" name="UserRound"/>
            <span :title="filterPerson?.name">{{ filterPerson?.name || '全部用户' }}</span>
            <Icon :size="14" name="ChevronDown"/>
          </button>
          <button v-if="filters.userId" aria-label="清除用户筛选" class="icon-button" type="button"
                  @click="filters.userId='';filterPerson=undefined">
            <Icon :size="14" name="X"/>
          </button>
        </div>
      </div>
      <label class="governance-filter-field governance-resource-filter"><span>资源</span>
        <input v-model="filters.resourceId" aria-label="筛选资源" placeholder="输入资源 ID">
      </label>
      <label class="governance-filter-field"><span>开始日期 · UTC</span>
        <input v-model="filters.from" type="date">
      </label>
      <label class="governance-filter-field"><span>结束日期 · 不含</span>
        <input v-model="filters.to" type="date">
      </label>
      <button class="button primary governance-apply-filter" type="button" @click="applyFilters()">
        <Icon :size="15" name="Search"/>
        应用筛选
      </button>
    </div>
  </section>
  <div class="metric-grid"><article class="metric-card"><div><span>窗口内模型调用</span><Icon name="Activity" /></div><strong>{{ summary.calls??'—' }}</strong><small>真实账本，每次提供商调用一条</small></article><article class="metric-card"><div><span>已知 Token</span><Icon name="ChartNoAxesCombined" /></div><strong>{{ Number(summary.knownTokens||0).toLocaleString() }}</strong><small>另保留 {{ summary.reservedTokens||0 }}；未知 {{ summary.unknownCalls||0 }} 次</small></article><article class="metric-card"><div><span>调用成功率</span><Icon name="CircleCheck" /></div><strong>{{ successRate }}</strong><small>成功 /（成功 + 失败），待执行不计</small></article><article class="metric-card"><div><span>费用核算</span><Icon name="Gauge" /></div><strong class="cost-state">{{ summary.costStatus==='PRICE_NOT_CONFIGURED'?'价格未配置':'未核算' }}</strong><small>未知费用不显示为零成本</small></article></div>
  <div class="panel governance-workspace"><nav class="tabs padded governance-nav" aria-label="运行治理视图"><button v-for="[key,label] in [['overview','用量概览'],['runs','运行追踪'],['usage','用量账本'],['quotas','配额规则'],['audits','审计记录'],['mcp','MCP 调用日志']]" :key="key" :class="{active:tab===key}" :aria-current="tab===key ? 'page' : undefined" @click="selectTab(key!)">{{ label }}</button><button v-if="isAdmin" :class="{active:tab==='retention'}" :aria-current="tab==='retention' ? 'page' : undefined" @click="selectTab('retention')">保留与归档</button></nav>
    <div class="governance-main">
      <div v-if="['runs','usage','audits','mcp'].includes(tab)" class="toolbar">
        <UiSelect v-model="filters.status" class="compact-select">
          <option value="">全部状态</option>
          <option v-for="value in statusOptions" :key="value" :value="value">{{ statusLabel(value) }}</option>
        </UiSelect>
        <template v-if="['audits','mcp'].includes(tab)">
          <label class="audit-filter"><span>审计动作</span><input v-model.trim="filters.action" class="compact-select"
                                                                  placeholder="如发布资源"></label>
          <label v-if="tab==='audits'" class="audit-filter"><span>审计模块</span><input v-model.trim="filters.module"
                                                                                        class="compact-select"
                                                                                        placeholder="如知识库"></label>
          <button class="button small" @click="applyFilters()">查询</button>
          <button v-if="tab==='audits'" class="button small" @click="exportCsv">
            <Icon :size="15" name="Download"/>
            导出明细 CSV
          </button>
        </template>
      </div>
    <PageState :loading="loading" :error="error" @retry="load">
      <RetentionPanel v-if="tab==='retention'&&isAdmin" :key="retentionRefresh" />
      <section v-if="tab==='overview'" class="panel-content"><div class="button-row"><UiSelect v-model="range" class="compact-select"><option value="DAY">今日 UTC</option><option value="7D">近 7 日 UTC</option><option value="30D">近 30 日 UTC</option><option value="CUSTOM">自定义上方起止时间</option></UiSelect><span class="text-muted">{{ overview?.from }} 至 {{ overview?.to }}（不含）</span></div><h3 class="mb">真实 Token 用量趋势</h3><svg class="governance-trend" viewBox="0 0 720 180" role="img" aria-label="每日真实Token用量"><line x1="10" y1="145" x2="710" y2="145" stroke="currentColor" opacity=".25"/><g v-for="(day,index) in trend" :key="day.label"><rect :x="12+index*696/Math.max(trend.length,1)" :y="145-Number(day.tokens)/maxTokens*125" :width="Math.max(1,696/Math.max(trend.length,1)-5)" :height="Math.max(1,Number(day.tokens)/maxTokens*125)" fill="var(--preference-primary,#2563eb)"><title>{{ day.label }}：{{ day.tokens }} Token，{{ day.calls }} 次调用</title></rect><text v-if="index===0||index===trend.length-1||trend.length<10" :x="12+index*696/Math.max(trend.length,1)" y="165" font-size="10" fill="currentColor">{{ day.label.slice(5) }}</text></g></svg><h3>模型用量排行</h3><EmptyState v-if="!overview?.modelRanking?.length" title="当前窗口暂无模型调用" /><table v-else><thead><tr><th>模型</th><th>真实调用</th><th>已知 Token</th></tr></thead><tbody><tr v-for="item in overview?.modelRanking" :key="item.label"><td>{{ item.label }}</td><td>{{ item.calls }}</td><td>{{ item.tokens }}</td></tr></tbody></table></section>
      <template v-if="tab==='runs'">
        <div class="notice-box inset">
          <Icon name="ShieldCheck"/>
          <p>管理员跨用户只查看状态、时间、耗时和关联标识；不会获得 input、result、events
            或会话正文。无调用快照的组织筛选按当前成员关系，并在详情标明。</p></div>
        <EmptyState v-if="!runs.length" title="暂无匹配运行"/>
        <div v-else class="table-wrap">
          <table>
            <thead>
            <tr>
              <th>运行 / 用户</th>
              <th>资源</th>
              <th>状态</th>
              <th>创建时间</th>
              <th>耗时</th>
              <th>操作</th>
            </tr>
            </thead>
            <tbody>
            <tr v-for="item in runs" :key="item.id">
              <td>{{ shortId(item.id) }}<small class="table-sub">{{ personLabel(item.userId) }}</small></td>
              <td>{{ shortId(item.resourceId) }}</td>
              <td>
                <StatusBadge :status="item.status"/>
              </td>
              <td>{{ formatDate(item.createdAt) }}</td>
              <td>{{ item.durationMs ?? '—' }} ms</td>
              <td>
                <div class="button-row">
                  <button class="text-button" @click="traceDetail(item)">元数据</button>
                  <button v-if="item.userId===state.actor?.userId" class="text-button"
                          @click="router.push({path:'/workbench',query:{run:item.id}})">本人运行
                  </button>
                </div>
              </td>
            </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-if="tab==='usage'">
        <EmptyState v-if="!usage.length" title="暂无匹配用量"/>
        <div v-else class="table-wrap">
          <table>
            <thead>
            <tr>
              <th>用户 / 运行</th>
              <th>模型 / 能力</th>
              <th>已知 Token</th>
              <th>保留 Token</th>
              <th>计量 / 结果</th>
              <th>时间</th>
            </tr>
            </thead>
            <tbody>
            <tr v-for="item in usage" :key="item.id">
              <td>{{ personLabel(item.userId) }}<small class="table-sub">{{ shortId(item.runId) }}</small></td>
              <td>{{ item.modelId }}<small class="table-sub">{{ item.capability }}</small></td>
              <td>{{ item.totalTokens >= 0 ? item.totalTokens : '未知' }}</td>
              <td>{{ item.reservedTokens || 0 }}</td>
              <td>{{ item.status }} / {{ item.outcome || '进行中' }}</td>
              <td>{{ formatDate(item.startedAt) }}</td>
            </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-if="tab==='quotas'">
        <div class="toolbar"><span
            class="text-muted">停用规则不限制新调用；仅告警仍计量且不拦截。未填写额度表示不限。</span>
          <template v-if="isAdmin">
            <button class="button small primary" @click="newQuota()">新建配额</button>
            <button :disabled="!selected.length||saving" class="button small"
                    @click="setEnabled(quotas.filter(item=>selected.includes(item.id)),true)">批量启用
              {{ selected.length }}
            </button>
            <button :disabled="!selected.length||saving" class="button small"
                    @click="setEnabled(quotas.filter(item=>selected.includes(item.id)),false)">批量停用
              {{ selected.length }}
            </button>
          </template>
        </div>
        <EmptyState v-if="!quotas.length" title="暂无适用配额"/>
        <div v-else class="table-wrap">
          <table>
            <thead>
            <tr>
              <th v-if="isAdmin">选择</th>
              <th>主体 / 范围</th>
              <th>周期 UTC</th>
              <th>调用 / 并发 / Token</th>
              <th>模型 / 能力</th>
              <th>执行模式</th>
              <th v-if="isAdmin">操作</th>
            </tr>
            </thead>
            <tbody>
            <tr v-for="item in quotas" :key="item.id">
              <td v-if="isAdmin"><input v-model="selected" :aria-label="`选择配额 ${item.id}`" :value="item.id"
                                        type="checkbox"></td>
              <td>{{
                  item.subjectType === 'ORG' ? organizationNames[item.subjectId] || item.subjectId : item.subjectType === 'USER' ? personNames[item.subjectId] || item.subjectId : '全局'
                }}<small class="table-sub">{{ item.subjectType }} {{
                    item.orgScope === 'SUBTREE' ? '含下级' : '仅本级'
                  }}</small></td>
              <td>{{ item.period }}</td>
              <td>{{ item.maxCalls ?? '不限' }} / {{ item.maxConcurrent ?? '不限' }} / {{
                  item.maxTokens ?? '不限'
                }}
              </td>
              <td>{{ item.modelId || '全部模型' }}<small class="table-sub">{{ item.capability || '全部能力' }}</small>
              </td>
              <td>{{ item.enabled === false ? '已停用' : item.enforcement === 'WARN' ? '仅告警' : '硬限制' }}</td>
              <td v-if="isAdmin">
                <div class="button-row">
                  <button class="text-button" @click="newQuota(item)">编辑</button>
                  <button :disabled="saving" class="text-button" @click="setEnabled([item],item.enabled===false)">
                    {{ item.enabled === false ? '启用' : '停用' }}
                  </button>
                </div>
              </td>
            </tr>
            </tbody>
          </table>
        </div>
      </template>
      <template v-if="['audits','mcp'].includes(tab)">
        <div class="notice-box inset">
          <Icon name="ScrollText"/>
          <p>{{
              tab === 'mcp' ? 'MCP 实际能力调用元数据：调用名、失败码和耗时。此视图不提供请求参数或响应原文；历史缺失字段显示未记录。' : '动作和模块支持按中文名称或审计编码精确筛选。CSV 导出当前权限范围内的元数据。'
            }}</p></div>
        <div v-if="tab==='audits'&&isAdmin" class="panel-content">
          <button :disabled="checking" class="button small" @click="verifyChain">{{
              checking ? '正在校验' : '校验内部审计链'
            }}
          </button>
          <div v-if="integrity" class="notice-box"><p>状态 {{ integrity.status }}；纳链 {{ integrity.chainedRecords }}
            条；历史未纳链 {{ integrity.legacyUnverifiedRecords }}
            条。校验包括链头、序号、缺失与摘要；只证明内部一致性，不是不可篡改认证。</p></div>
          <pre v-if="integrity?.problems?.length" class="result-block">{{ pretty(integrity.problems) }}</pre>
        </div>
        <EmptyState v-if="!visibleAudits.length" title="暂无匹配审计记录"/>
        <div v-else class="table-wrap">
          <table class="audit-table">
            <thead>
            <tr>
              <th>操作</th>
              <th>操作者</th>
              <th>对象 / 受众</th>
              <th>资源与范围</th>
              <th>结果 / 失败码</th>
              <th>时间</th>
              <th>查看</th>
            </tr>
            </thead>
            <tbody>
            <tr v-for="{ item, target, targetId, targetLabel, relatedResourceId } in visibleAudits" :key="item.id">
              <td>{{ auditActionLabels[item.action] ?? item.action }}<small
                  class="table-sub">{{ auditModuleLabels[item.module] ?? item.module }}</small></td>
              <td :title="item.userId">
                {{ item.summary?.actorName || (item.userId ? auditIdLabel(item.userId) : '历史未记录') }}
                <small v-if="item.userId && item.summary?.actorName && item.summary.actorName !== item.userId"
                       class="table-sub audit-id">
                  ID {{ auditIdLabel(item.userId) }}
                </small>
              </td>
              <td class="audit-summary-cell">
                <strong :title="target?.name">{{
                    target?.name || (target || targetId ? targetLabel : '对象历史未记录')
                  }}</strong>
                <small v-if="target || targetId" :title="targetId" class="table-sub">
                  <template v-if="target?.name && target.type">{{ targetLabel }} ·</template>
                  <template v-if="targetId"><span class="audit-id">ID {{ auditIdLabel(targetId) }}</span> ·</template>
                  {{ target?.name ? auditNameSource(target.nameSource, target.name) : '名称历史未记录' }}
                </small>
                <small v-if="item.summary?.subject" class="table-sub">
                  {{ item.summary.subject.name || item.summary.subject.id }} ·
                  {{ auditSubjectType(item.summary.subject.type) }}
                </small>
              </td>
              <td>
                <span v-if="item.summary?.resourceCount != null">{{ item.summary.resourceCount }} 项资源</span>
                <span v-else-if="relatedResourceId" :title="relatedResourceId"
                      class="audit-id">ID {{ auditIdLabel(relatedResourceId) }}</span>
                <span v-else-if="!item.summary?.orgScope && !item.summary?.source">—</span>
                <small v-if="item.summary?.orgScope" class="table-sub">{{ auditScope(item.summary.orgScope) }}</small>
                <small v-if="item.summary?.source" class="table-sub">{{ auditSource(item.summary.source) }}</small>
              </td>
              <td>{{ auditOutcome(item.summary?.outcome || item.status) }}<small
                  class="table-sub">{{ item.summary?.errorCode || item.errorCode || item.errorType || '—' }}</small>
              </td>
              <td class="audit-time-cell">{{ formatDate(item.timestamp) }}</td>
              <td>
                <div class="audit-row-actions">
                  <button class="text-button" @click="openAuditDetail(item)">操作详情</button>
                  <button class="text-button" @click="detail=item">诊断</button>
                  <small>{{ item.chainStatus === 'CHAINED' ? '已纳链' : '历史未纳链' }}</small>
                </div>
              </td>
            </tr>
            </tbody>
          </table>
        </div>
      </template>
      <Pagination v-if="activePaging" :page="activePaging.page" :page-size="activePaging.pageSize" :total="activePaging.total" :loading="loading" @update:page="changePage" @update:page-size="changePageSize" />
    </PageState>
    </div>
  </div>
  <Modal v-if="personFilterOpen" title="选择筛选用户" @close="personFilterOpen=false">
    <p v-if="filters.orgId" class="governance-person-scope hint">仅显示{{
        organizationNames[filters.orgId] || '所选组织'
      }}及全部下级组织的人员。</p>
    <PersonPicker v-model="filters.userId" :initial-person="filterPerson" :org-id="filters.orgId"
                  @selected="selectFilterPerson"/>
  </Modal>
  <Modal v-if="auditDetailLoading || auditDetailError || auditDetail" title="审计操作详情" wide
         @close="auditDetailRequest++;auditDetailLoading=false;auditDetailError='';auditDetail=undefined">
    <div v-if="auditDetailLoading" class="audit-detail-state" role="status">
      <Icon class="spin" name="LoaderCircle"/>
      正在读取操作明细
    </div>
    <div v-else-if="auditDetailError" class="audit-detail-state audit-detail-error" role="alert">
      <span>{{ auditDetailError }}</span>
      <button class="button small" @click="openAuditDetail({id:auditDetailId})">重试</button>
    </div>
    <template v-else-if="auditDetail">
      <template v-for="operation in [auditDetail.operation || {}]" :key="auditDetail.id">
        <section class="audit-detail-section">
          <h3>操作与对象</h3>
          <dl class="audit-detail-grid">
            <div>
              <dt>操作者</dt>
              <dd>{{ operation.actorName || auditDetail.summary?.actorName || auditDetail.userId || '历史未记录' }}</dd>
            </div>
            <div>
              <dt>操作者 ID</dt>
              <dd>{{ auditDetail.userId || '历史未记录' }}</dd>
            </div>
            <div>
              <dt>请求 ID</dt>
              <dd>{{ auditDetail.requestId || '历史未记录' }}</dd>
            </div>
            <div>
              <dt>运行 ID</dt>
              <dd>{{ auditDetail.runId || '历史未记录' }}</dd>
            </div>
            <div>
              <dt>操作结果</dt>
              <dd>{{ auditOutcome(operation.outcome || auditDetail.summary?.outcome || auditDetail.status) }}<span
                  v-if="operation.errorCode || auditDetail.summary?.errorCode"> · {{
                  operation.errorCode || auditDetail.summary?.errorCode
                }}</span></dd>
            </div>
            <div>
              <dt>操作对象</dt>
              <dd>{{ auditName(operation.target || auditDetail.summary?.target) }}</dd>
            </div>
            <div>
              <dt>对象类型与 ID</dt>
              <dd>{{ (operation.target || auditDetail.summary?.target)?.type || '历史未记录' }} ·
                {{ (operation.target || auditDetail.summary?.target)?.id || auditDetail.resourceId || '历史未记录' }}
              </dd>
            </div>
            <div>
              <dt>记录版本</dt>
              <dd>{{ (operation.target || auditDetail.summary?.target)?.recordVersion ?? '历史未记录' }}</dd>
            </div>
            <div>
              <dt>发布版本</dt>
              <dd>{{ (operation.target || auditDetail.summary?.target)?.publishedVersion ?? '历史未记录' }}</dd>
            </div>
            <div>
              <dt>名称来源</dt>
              <dd>{{
                  auditNameSource((operation.target || auditDetail.summary?.target)?.nameSource, (operation.target || auditDetail.summary?.target)?.name)
                }}
              </dd>
            </div>
            <div>
              <dt>资源范围</dt>
              <dd>{{
                  auditDetail.summary?.resourceCount == null ? '历史未记录' : `${auditDetail.summary.resourceCount} 项`
                }}
              </dd>
            </div>
          </dl>
        </section>
        <section class="audit-detail-section">
          <h3>配置变更</h3>
          <p v-if="!operation.changes?.length && !operation.changedFields?.length" class="audit-detail-muted">
            历史未记录配置变更</p>
          <div v-for="(change, index) in operation.changes || []" :key="`${change.field}-${index}`"
               class="audit-change-row">
            <strong>{{ change.field }}</strong><span>{{ auditChangeValue(change.before) }}</span>
            <Icon :size="14" name="ArrowRight"/>
            <span>{{ auditChangeValue(change.after) }}</span>
          </div>
          <p v-if="operation.changedFields?.length" class="audit-detail-muted">
            变更字段：{{ operation.changedFields.join('、') }}</p>
        </section>
        <section v-if="operation.dependencies?.length" class="audit-detail-section">
          <h3>冻结依赖</h3>
          <ul class="audit-detail-list">
            <li v-for="item in operation.dependencies" :key="item.id"><strong>{{
                auditName(item)
              }}</strong><span>{{ item.type }} · ID {{ item.id }} · 发布版本 {{
                item.publishedVersion ?? '历史未记录'
              }}</span></li>
          </ul>
        </section>
        <section v-if="operation.assignment" class="audit-detail-section">
          <h3>授权关系</h3>
          <dl class="audit-detail-grid">
            <div>
              <dt>来源</dt>
              <dd>{{ auditSource(operation.assignment.source) }}</dd>
            </div>
            <div>
              <dt>关系 ID</dt>
              <dd>{{ operation.assignment.relationshipId || '历史未记录' }}</dd>
            </div>
            <div>
              <dt>受众</dt>
              <dd>{{ auditName(operation.assignment.subject) }} ·
                {{ auditSubjectType(operation.assignment.subject?.type) }}
              </dd>
            </div>
            <div>
              <dt>组织范围</dt>
              <dd>{{ auditScope(operation.assignment.orgScope) }}</dd>
            </div>
            <div v-if="operation.assignment.capabilities?.length">
              <dt>平台资格</dt>
              <dd>{{ operation.assignment.capabilities.join('、') }}</dd>
            </div>
          </dl>
        </section>
        <section v-if="operation.assignment?.bundles?.length" class="audit-detail-section">
          <h3>资源包与菜单</h3>
          <div v-for="bundle in operation.assignment.bundles" :key="bundle.id" class="audit-bundle">
            <strong>{{ bundle.name || '历史未记录名称' }}</strong><small>ID {{ bundle.id }} · 版本
            {{ bundle.version ?? '历史未记录' }}</small>
            <p>动作：{{ bundle.actions?.join('、') || '历史未记录' }}</p>
            <p>资源：{{
                bundle.resources?.length ? bundle.resources.map((item: Json) => `${item.name || '历史未记录名称'} (${item.type || '资源'} · ${item.id})`).join('；') : '历史未记录'
              }}</p>
            <p>菜单：{{
                bundle.menus?.length ? bundle.menus.map((item: Json) => `${item.name || '历史未记录名称'} (${item.id})`).join('；') : '历史未记录'
              }}</p>
          </div>
        </section>
        <section v-if="operation.bundles" class="audit-detail-section">
          <h3>资源包配置影响</h3>
          <dl class="audit-detail-grid">
            <div>
              <dt>变更前绑定</dt>
              <dd>{{ auditBundleDetails(operation.bundles.before) }}</dd>
            </div>
            <div>
              <dt>变更后绑定</dt>
              <dd>{{ auditBundleDetails(operation.bundles.after) }}</dd>
            </div>
            <div>
              <dt>新增资源</dt>
              <dd>{{ auditMembers(operation.bundles.addedResources) }}</dd>
            </div>
            <div>
              <dt>移除资源</dt>
              <dd>{{ auditMembers(operation.bundles.removedResources) }}</dd>
            </div>
            <div>
              <dt>新增菜单</dt>
              <dd>{{ auditMembers(operation.bundles.addedMenus) }}</dd>
            </div>
            <div>
              <dt>移除菜单</dt>
              <dd>{{ auditMembers(operation.bundles.removedMenus) }}</dd>
            </div>
          </dl>
        </section>
        <section v-if="operation.affectedAudiences?.length" class="audit-detail-section">
          <h3>受影响受众</h3>
          <ul class="audit-detail-list">
            <li v-for="(audience, index) in operation.affectedAudiences" :key="audience.relationshipId || index">
              <strong>{{ auditName(audience.subject) }}</strong><span>{{ auditSubjectType(audience.subject?.type) }} · ID {{
                audience.subject?.id
              }} · 关系 {{ audience.relationshipId || '历史未记录' }} · {{
                auditSource(audience.source)
              }} · 范围 {{ auditScope(audience.orgScope) }} · 角色 {{ audience.roleName || audience.roleId || '无' }} · 资源包 {{
                audience.bundleId || '无'
              }} · 动作 {{ audience.actions?.join('、') || '历史未记录' }}</span>
            </li>
          </ul>
        </section>
        <section v-if="operation.maintenance" class="audit-detail-section">
          <h3>维护信息</h3>
          <dl class="audit-detail-grid">
            <div v-if="operation.maintenance.packageVersionId">
              <dt>包版本 ID</dt>
              <dd>{{ operation.maintenance.packageVersionId }}</dd>
            </div>
            <div v-if="operation.maintenance.toolCount != null">
              <dt>发现工具数</dt>
              <dd>{{ operation.maintenance.toolCount }}</dd>
            </div>
          </dl>
        </section>
        <details class="audit-diagnostic">
          <summary>诊断元数据与原始字段</summary>
          <p class="audit-detail-muted">请求 ID：{{ auditDetail.requestId || '历史未记录' }} · 运行
            ID：{{ auditDetail.runId || '历史未记录' }}</p>
          <pre class="result-block">{{ pretty(auditDetail) }}</pre>
        </details>
      </template>
    </template>
    <p class="hint">管理权限不扩展到他人的会话正文。</p>
  </Modal>
  <Modal v-if="detail" title="诊断元数据" wide @close="detail=undefined"><p class="audit-detail-muted">请求
    ID：{{ detail.requestId || '历史未记录' }} · 运行 ID：{{ detail.runId || '历史未记录' }}</p>
    <pre class="result-block">{{ pretty(detail) }}</pre>
    <p class="hint">管理权限不扩展到他人的会话正文。</p></Modal>
  <Modal v-if="quotaForm" title="维护配额规则" @close="quotaForm=undefined">
    <form @submit.prevent="saveQuota">
      <div class="form-grid"><label class="field"><span>主体类型</span>
        <UiSelect v-model="quotaForm.subjectType" @change="quotaForm.subjectId='';quotaPerson=undefined">
          <option value="USER">指定用户</option>
          <option value="ORG">组织共享</option>
          <option value="GLOBAL">全局共享</option>
        </UiSelect>
      </label>
        <div v-if="quotaForm.subjectType==='USER'" class="field"><span>主体人员</span>
          <PersonPicker v-model="quotaForm.subjectId" :disabled="saving" :initial-person="quotaPerson"
                        @selected="quotaPerson=$event"/>
        </div>
        <div v-else-if="quotaForm.subjectType==='ORG'" class="field"><span>主体组织</span>
          <OrganizationPicker v-model="quotaForm.subjectId" :disabled="saving" label="主体组织" required
                              @selected="rememberOrganizations"/>
        </div>
        <label v-if="quotaForm.subjectType==='ORG'" class="field"><span>组织范围</span>
          <UiSelect v-model="quotaForm.orgScope">
            <option value="SELF">仅本级组织</option>
            <option value="SUBTREE">包含下级组织</option>
          </UiSelect>
        </label><label class="field"><span>账期（UTC）</span>
          <UiSelect v-model="quotaForm.period">
            <option value="DAY">每日</option>
            <option value="MONTH">每月</option>
            <option value="TOTAL">累计</option>
          </UiSelect>
        </label><label
            v-for="[field,label] in [['maxCalls','调用次数'],['maxConcurrent','并发数'],['maxTokens','Token']]"
            :key="field" class="field"><span>{{ label }}上限</span><input v-model.number="quotaForm[field!]"
                                                                          min="0" placeholder="留空不限" type="number"></label><label
            class="field"><span>模型 ID（可选）</span><input v-model="quotaForm.modelId"></label><label
            class="field"><span>能力（可选）</span>
          <UiSelect v-model="quotaForm.capability">
            <option value="">全部能力</option>
            <option v-for="value in ['CHAT','VISION','EMBEDDING','RERANK','ASR','TTS']" :key="value">{{
                value
              }}
            </option>
          </UiSelect>
        </label><label class="field"><span>执行模式</span>
          <UiSelect v-model="quotaForm.enforcement">
            <option value="BLOCK">硬限制：超限拦截</option>
            <option value="WARN">仅告警：继续计量</option>
          </UiSelect>
        </label></div>
      <label class="check-chip"><input v-model="quotaForm.enabled" type="checkbox">启用规则（停用不限制新调用）</label>
      <div class="editor-actions">
        <button class="button" type="button" @click="quotaForm=undefined">取消</button>
        <button :disabled="saving || (quotaForm.subjectType==='USER' && (!quotaForm.subjectId || quotaPerson?.enabled!==true)) || (quotaForm.subjectType==='ORG' && !quotaForm.subjectId)"
                class="button primary">
          保存
        </button>
      </div>
    </form>
  </Modal>
</template>
<style scoped>
/* 筛选区保持紧凑，完整人员目录仅在选择时展开。 */
.governance-trend {
  display: block;
  width: 100%;
  height: 200px;
  margin: 18px 0 25px
}

.cost-state {
  font-size: 24px !important
}

.panel .tabs {
  overflow: auto
}

.panel-content h3 {
  margin-top: 20px
}
.page-heading{margin-bottom:17px;align-items:end}
.page-heading h1{font-size:25px;color:var(--text)}
.page-heading p{font-size:12px;color:var(--muted)}

.governance-filters {
  border-radius: 8px;
  margin-bottom: 15px;
  padding: 16px 20px 18px
}

.governance-filter-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 16px
}

.governance-filter-heading h2 {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text)
}

.governance-filter-heading h2 svg {
  color: var(--muted)
}

.governance-filter-heading p {
  font-size: 11px;
  color: var(--muted);
  line-height: 1.5
}

.governance-filter-grid {
  display: grid;
  grid-template-columns:repeat(5, minmax(0, 1fr)) auto;
  align-items: start;
  gap: 14px
}

.governance-filter-field {
  display: grid;
  gap: 7px;
  min-width: 0;
  margin: 0
}

.governance-filter-field > span {
  font-size: 11px;
  color: var(--muted);
  line-height: 16px
}

.governance-filter-field > input {
  width: 100%;
  min-width: 0;
  height: 40px;
  padding: 9px 11px;
  font-size: 12px
}

.governance-person-control {
  display: flex;
  align-items: center;
  min-width: 0;
  height: 40px;
  border: 1px solid var(--border);
  border-radius: 7px;
  background: var(--surface)
}

.governance-person-control:focus-within {
  border-color: var(--primary)
}

.governance-person-trigger {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 1;
  min-width: 0;
  height: 100%;
  padding: 0 11px;
  border-radius: 7px;
  background: transparent;
  color: var(--text);
  text-align: left;
  font-size: 12px
}

.governance-person-trigger > span {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap
}

.governance-person-trigger > svg {
  color: var(--muted)
}

.governance-person-control > .icon-button {
  margin-right: 4px;
  width: 28px;
  height: 28px
}

.governance-person-control:hover {
  border-color: var(--primary)
}

.governance-person-scope {
  margin: 0 0 12px;
  line-height: 1.6;
  overflow-wrap: anywhere
}

.governance-organization-filter :deep(.organization-picker-trigger) {
  width: 100%;
  height: 40px;
  justify-content: flex-start;
  padding: 9px 11px;
  font-size: 12px;
  border-color: var(--border);
  background: var(--surface);
  color: var(--text)
}

.governance-organization-filter :deep(.organization-picker-summary) {
  font-size: 11px;
  line-height: 1.5
}

.governance-apply-filter {
  height: 40px;
  margin-top: 23px;
  padding: 9px 15px;
  font-size: 12px
}

@media (max-width: 1280px) {
  .governance-filter-grid {
    grid-template-columns:repeat(3, minmax(0, 1fr))
  }
}

@media (max-width: 760px) {
  .page-heading {
    align-items: flex-start;
    gap: 12px
  }

  .governance-filters {
    padding: 15px
  }

  .governance-filter-heading {
    align-items: flex-start;
    flex-direction: column;
    gap: 5px;
    margin-bottom: 14px
  }

  .governance-filter-grid {
    grid-template-columns:repeat(2, minmax(0, 1fr));
    gap: 12px
  }

  .governance-apply-filter {
    align-self: start
  }
}

@media (max-width: 480px) {
  .governance-resource-filter, .governance-apply-filter {
    grid-column: 1/-1
  }

  .governance-apply-filter {
    margin-top: 2px;
    width: 100%
  }
}
.metric-grid{grid-template-columns:1.25fr 1.25fr 1fr 1fr;gap:0;margin-bottom:15px;background:var(--surface);border:1px solid var(--border);border-radius:6px;overflow:hidden}
.metric-card{border:0;border-right:1px solid var(--border);border-radius:0;padding:17px 20px;min-width:0;background:transparent}
.metric-card:last-child{border:0}
.metric-card>div{font-size:11px;color:var(--muted)}
.metric-card>div svg{width:17px;height:17px;color:var(--primary)}
.metric-card strong{font-size:25px;color:var(--text);margin:10px 0 5px;overflow-wrap:anywhere}
.metric-card small{display:block;font-size:11px;line-height:1.45;color:var(--muted)}
.metric-card .cost-state{font-size:18px!important;line-height:1.45}
.governance-workspace{display:grid;grid-template-columns:185px minmax(0,1fr);min-width:0;overflow:hidden;border-radius:6px}
.governance-nav{display:flex;flex-direction:column;align-items:stretch;gap:2px;padding:16px 10px!important;border-right:1px solid var(--border);background:var(--soft);overflow:visible!important}
.governance-nav button{width:100%;min-height:42px;padding:10px 14px;text-align:left;color:var(--muted);font-size:12px;border-radius:4px;white-space:normal}
.governance-nav button.active{color:var(--primary);background:var(--surface);font-weight:650;box-shadow:inset 3px 0 var(--primary)}
.governance-main{min-width:0}
.governance-main>.toolbar{padding:12px 18px;border-bottom:1px solid var(--border);flex-wrap:wrap}
.governance-main>.toolbar .compact-select{min-height:36px}

.audit-filter {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  color: var(--text-secondary);
  font-size: 12px
}

.audit-filter > span {
  flex-shrink: 0
}

.audit-filter > input {
  min-width: 0
}
.governance-main .panel-content{padding:18px 22px}
.governance-main .panel-content>.button-row{align-items:center;flex-wrap:wrap;gap:12px}
.governance-main .panel-content h3{font-size:14px;color:var(--text);margin:22px 0 10px}
.governance-trend{height:210px;margin:8px 0 20px;color:var(--muted)}
.governance-main .table-wrap{max-width:100%;overflow-x:auto}
.governance-main table{min-width:700px}
.governance-main th,.governance-main td{font-size:12px}
.governance-main .notice-box.inset{margin:16px 18px;border-radius:5px}
.governance-main .notice-box p{font-size:11px;line-height:1.6}
.governance-main .text-button{font-size:12px}
.governance-main :deep(.pagination){padding:12px 18px}

.audit-table th, .audit-table td {
  padding-inline: 16px;
}

.audit-table td {
  white-space: normal;
  overflow-wrap: anywhere;
}

.audit-table .audit-id, .audit-table .audit-time-cell {
  white-space: nowrap;
}

.audit-summary-cell {
  min-width: 166px;
  max-width: 270px
}

.audit-summary-cell strong {
  display: block;
  font-weight: 600;
  color: var(--text)
}

.audit-row-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  min-width: 90px
}

.audit-row-actions small {
  width: 100%;
  color: var(--muted)
}

.audit-detail-section {
  padding: 16px 0;
  border-bottom: 1px solid var(--border)
}

.audit-detail-section h3 {
  margin: 0 0 12px;
  color: var(--text);
  font-size: 14px
}

.audit-detail-grid {
  display: grid;
  grid-template-columns:repeat(2, minmax(0, 1fr));
  gap: 12px 22px;
  margin: 0
}

.audit-detail-grid > div {
  min-width: 0
}

.audit-detail-grid dt {
  font-size: 11px;
  color: var(--muted);
  margin-bottom: 4px
}

.audit-detail-grid dd {
  margin: 0;
  overflow-wrap: anywhere;
  font-size: 13px;
  color: var(--text)
}

.audit-detail-muted {
  font-size: 12px;
  color: var(--muted)
}

.audit-change-row {
  display: grid;
  grid-template-columns:minmax(90px, .45fr) minmax(0, 1fr) 18px minmax(0, 1fr);
  gap: 10px;
  align-items: start;
  padding: 9px 0;
  border-bottom: 1px solid var(--border);
  font-size: 12px
}

.audit-change-row:last-of-type {
  border-bottom: 0
}

.audit-change-row strong {
  overflow-wrap: anywhere;
  color: var(--text)
}

.audit-change-row span {
  overflow-wrap: anywhere;
  white-space: pre-wrap;
  color: var(--text-secondary)
}

.audit-bundle {
  padding: 12px 0;
  border-top: 1px solid var(--border)
}

.audit-bundle strong, .audit-bundle small {
  display: block;
  overflow-wrap: anywhere
}

.audit-bundle small, .audit-bundle p {
  font-size: 12px;
  color: var(--muted);
  margin-top: 5px
}

.audit-detail-list {
  list-style: none;
  padding: 0;
  margin: 0
}

.audit-detail-list li {
  display: grid;
  gap: 5px;
  padding: 10px 0;
  border-bottom: 1px solid var(--border);
  font-size: 12px
}

.audit-detail-list li strong, .audit-detail-list li span {
  overflow-wrap: anywhere
}

.audit-detail-list li span {
  color: var(--text-secondary)
}

.audit-detail-state {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 20px 0;
  color: var(--text-secondary);
  font-size: 13px;
  overflow-wrap: anywhere
}

.audit-detail-error {
  justify-content: space-between;
  color: var(--danger, #b23c43)
}

.audit-diagnostic {
  padding: 14px 0
}

.audit-diagnostic summary {
  font-size: 12px
}

@media (max-width: 600px) {
  .audit-detail-grid {
    grid-template-columns:minmax(0, 1fr)
  }

  .audit-change-row {
    grid-template-columns:minmax(0, 1fr);
    gap: 6px
  }

  .audit-change-row svg {
    transform: rotate(90deg)
  }

  .audit-detail-state {
    align-items: flex-start;
    flex-wrap: wrap
  }
}
@media(max-width:1024px){.metric-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.metric-card:nth-child(2){border-right:0}.metric-card:nth-child(-n+2){border-bottom:1px solid var(--border)}}

@media (max-width: 768px) {
  .governance-workspace {
    display: block
  }

  .governance-nav {
    flex-direction: row;
    overflow-x: auto !important;
    border-right: 0;
    border-bottom: 1px solid var(--border);
    padding: 8px !important;
    gap: 4px
  }

  .governance-nav button {
    width: auto;
    flex: none;
    min-height: 44px;
    padding: 9px 12px;
    white-space: nowrap
  }

  .governance-nav button.active {
    box-shadow: inset 0 -3px var(--primary)
  }
}

@media (max-width: 430px) {
  .metric-card {
    padding: 14px
  }

  .metric-card strong {
    font-size: 21px
  }

  .metric-card small {
    font-size: 10px
  }

  .governance-main .panel-content {
    padding: 16px
  }

  .governance-trend {
    height: 175px
  }
}
</style>
