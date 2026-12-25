<script setup lang="ts">
// Key 审计只展示请求和模型用量元数据，不读取 prompt、请求正文或模型回答。
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import Icon from '../components/Icon.vue'
import EmptyState from '../components/EmptyState.vue'
import PageState from '../components/PageState.vue'
import Pagination from '../components/Pagination.vue'
import { api, apiPage, report } from '../lib/api'
import { formatDate, listData } from '../lib/types'
import type { Json, PageResult } from '../lib/types'

interface AuditItem extends Json { id:string;keyId:string;keyName:string;method:string;path:string;status:number;outcome:string;errorCode?:string;durationMs?:number;timestamp:string;traceId?:string;requestId?:string;runs:Json[];modelUsage:Json[] }
interface AuditSummary extends Json { requests?:number;succeeded?:number;failed?:number;denied?:number;modelCalls?:number;settledModelCalls?:number;unknownModelCalls?:number;reservedModelCalls?:number;inputTokens?:number;outputTokens?:number;totalTokens?:number;tokenTotalsKnown?:boolean }
const keys=ref<Json[]>([]),items=ref<AuditItem[]>([]),summary=ref<AuditSummary>({}),models=ref<Json[]>([])
const filters=ref({keyId:'',from:'',to:'',interface:'',method:'',status:'',requestId:''}),loading=ref(false),error=ref(''),expanded=ref('')
const outcomes=['SUCCESS','FAILED','DENIED','CANCELLED']
const statusText=(item:AuditItem)=>`${item.outcome}${item.status?` · HTTP ${item.status}`:''}`
// 日期控件采用日历日期；转换为后端接收的UTC Instant，并保持to为排他上界。
function query(){const params=new URLSearchParams();for(const [key,value] of Object.entries(filters.value)){if(!value)continue;params.set(key,key==='from'||key==='to'?`${value}T00:00:00Z`:value)}return params.size?`?${params}`:''}
const page=ref(1),pageSize=ref(20),total=ref(0)
let generation=0,metadataGeneration=0,searchTimer:ReturnType<typeof setTimeout>|undefined
// 明细分页与全筛选范围的汇总同一响应读取，汇总不会按当前页重新计算。
async function loadAudits() { const current = ++generation; loading.value = true; error.value = ''; try {
    const result = await apiPage<AuditItem>(`/api-key-audits${query()}`, { page: page.value, pageSize: pageSize.value }) as PageResult<AuditItem> & {
        summary: AuditSummary;
        models: Json[];
    };
    if (current !== generation)
        return;
    items.value = result.items;
    total.value = result.total;
    page.value = result.page;
    pageSize.value = result.pageSize;
    summary.value = result.summary || {};
    models.value = result.models || [];
    expanded.value = '';
    if (!result.items.length && result.page > Math.max(1, result.totalPages)) {
        page.value = Math.max(1, result.totalPages);
        if (result.total > 0)
            await loadAudits();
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
// 文本输入等待250毫秒，选择条件即时生效；两者均重置分页。
function applyFilters(delay = 0) { page.value = 1; ++generation; clearTimeout(searchTimer); if (delay)
    searchTimer = setTimeout(() => void loadAudits(), delay);
else
    void loadAudits(); }
// 按新页码请求服务端列表，不对本地数组截取。
function changePage(value: number) { page.value = value; void loadAudits(); }
// 调整每页数量时返回第一页，并重新请求服务端。
function changePageSize(value: number) { pageSize.value = value; applyFilters(); }
watch(()=>[filters.value.interface,filters.value.requestId],()=>applyFilters(250),{flush:'sync'})
watch(()=>[filters.value.keyId,filters.value.from,filters.value.to,filters.value.method,filters.value.status],()=>applyFilters(),{flush:'sync'})
// Key完整目录仅供筛选候选，不替代已分页的审计主列表。
async function load() { clearTimeout(searchTimer); const current = ++metadataGeneration; const listRequest = loadAudits(); try {
    const rows = await api('/api-keys').then(listData);
    if (current === metadataGeneration)
        keys.value = rows;
}
catch (cause) {
    if (current === metadataGeneration)
        report(cause);
} await listRequest; }
onBeforeUnmount(()=>{++generation;++metadataGeneration;clearTimeout(searchTimer)})
onMounted(load)
function knownToken(value:unknown){return value==null?'未知':Number(value).toLocaleString()}
function modelState(status:string){return status==='UNKNOWN'?'用量未知':status==='RESERVED'?'等待结算':status==='SETTLED'?'已结算':status||'未记录'}
</script>
<template>
  <div class="audit-heading"><div><span class="eyebrow">API KEY OBSERVABILITY</span><h1>Key 调用审计</h1><p>按接口请求追踪状态、耗时、Run 与模型账本</p></div><button class="button" @click="load"><Icon name="RefreshCw" />刷新审计</button></div>
  <section class="panel audit-filters"><div class="query-label"><Icon name="Search" :size="16" /><h2>查询条件</h2><span>时间范围采用 UTC，结束日期不包含在内</span></div><div class="toolbar"><UiSelect v-model="filters.keyId" class="compact-select" aria-label="按 API Key 筛选"><option value="">全部 API Key</option><option v-for="item in keys" :key="item.id" :value="item.id">{{ item.name }} · {{ item.secretPrefix }}</option></UiSelect><label>UTC 起<input v-model="filters.from" class="compact-select" type="date"></label><label>UTC 止（不含）<input v-model="filters.to" class="compact-select" type="date"></label><label class="interface-filter">接口路径<input v-model="filters.interface" class="compact-select" placeholder="精确匹配接口路径"></label><UiSelect v-model="filters.method" class="compact-select" aria-label="HTTP 方法"><option value="">全部方法</option><option v-for="method in ['GET','POST','PUT','PATCH','DELETE']" :key="method">{{ method }}</option></UiSelect><UiSelect v-model="filters.status" class="compact-select" aria-label="调用结果"><option value="">全部结果</option><option v-for="value in outcomes" :key="value">{{ value }}</option><option value="200">HTTP 200</option><option value="400">HTTP 400</option><option value="401">HTTP 401</option><option value="403">HTTP 403</option><option value="500">HTTP 500</option></UiSelect><label class="request-filter">Request ID<input v-model="filters.requestId" class="compact-select" placeholder="请求标识"></label><button class="button primary small" @click="applyFilters()">应用筛选</button></div></section>
  <div class="audit-summary-label">当前筛选范围汇总<span>汇总覆盖全部匹配记录，不限当前页</span></div><div class="audit-metrics"><article v-for="metric in [{label:'接口请求',value:summary.requests,icon:'Activity'},{label:'成功',value:summary.succeeded,icon:'CircleCheck'},{label:'失败 / 拒绝',value:`${summary.failed??'—'} / ${summary.denied??'—'}`,icon:'ShieldCheck'},{label:'模型调用',value:summary.modelCalls,icon:'Cpu'},{label:'已结算 / 未知 / 待结算',value:`${summary.settledModelCalls??'—'} / ${summary.unknownModelCalls??'—'} / ${summary.reservedModelCalls??'—'}`,icon:'ChartNoAxesCombined'},{label:'Input / Output / Total tokens',value:`${knownToken(summary.inputTokens)} / ${knownToken(summary.outputTokens)} / ${knownToken(summary.totalTokens)}`,icon:'Activity'}]" :key="metric.label" class="audit-metric"><div><span>{{ metric.label }}</span><Icon :name="metric.icon" /></div><strong>{{ metric.value??'—' }}</strong><small v-if="metric.label==='Input / Output / Total tokens'">{{ summary.tokenTotalsKnown===false?'账本含 UNKNOWN/RESERVED；未结算量不按 0 计算':'已结算账本聚合' }}</small></article></div>
  <section class="panel audit-list"><div class="panel-title"><div><h2>接口事件台账</h2><p>展开事件，核对 Run 与模型账本</p></div><span class="count-badge">{{ total }} 条匹配事件</span></div><PageState :loading="loading" :error="error" @retry="load"><EmptyState v-if="!items.length" title="暂无匹配的 Key 调用" description="筛选条件只查询服务端记录，不生成本地示例数据。" icon="ScrollText" /><div v-else class="table-wrap"><table><thead><tr><th>时间 / Key</th><th>接口</th><th>结果</th><th>耗时</th><th>错误</th><th>追踪标识</th><th></th></tr></thead><tbody><template v-for="item in items" :key="item.id"><tr><td>{{ formatDate(item.timestamp) }}<small class="table-sub">{{ item.keyName }} · {{ item.keyId }}</small></td><td><code>{{ item.method }} {{ item.path }}</code></td><td><span class="badge" :class="item.outcome==='SUCCESS'?'status-published':item.outcome==='DENIED'?'status-disabled':'status-draft'">{{ statusText(item) }}</span></td><td>{{ item.durationMs??'未记录' }} ms</td><td>{{ item.errorCode||'—' }}</td><td><small>trace {{ item.traceId||'未记录' }}</small><small class="table-sub">request {{ item.requestId||'未记录' }}</small></td><td><button class="icon-button" :aria-label="expanded===item.id?'收起调用详情':'展开调用详情'" :aria-expanded="expanded===item.id" @click="expanded=expanded===item.id?'':item.id"><Icon :name="expanded===item.id?'Minus':'Plus'" :size="16" /></button></td></tr><tr v-if="expanded===item.id" class="detail-row"><td colspan="7"><div class="execution-detail"><div><h3>关联 Run · {{ item.runs?.length||0 }}</h3><div v-if="!item.runs?.length" class="hint">无关联 Run</div><article v-for="run in item.runs||[]" :key="run.id" class="audit-child"><strong>{{ run.id }}</strong><span>{{ run.resourceId }}</span><span>{{ run.status }}</span><span>接受 {{ formatDate(run.acceptedAt) }}</span><span>错误 {{ run.errorCode||'—' }}</span><small>request {{ run.requestId||'—' }} · apiKey {{ run.apiKeyId||'—' }}</small></article></div><div><h3>模型用量 · {{ item.modelUsage?.length||0 }}</h3><div v-if="!item.modelUsage?.length" class="hint">无模型账本记录</div><article v-for="usage in item.modelUsage||[]" :key="usage.id" class="audit-child"><strong>{{ usage.modelName||usage.model||usage.modelId }} <span class="badge" :class="usage.status==='SETTLED'?'status-published':'status-draft'">{{ modelState(usage.status) }}</span></strong><span>{{ usage.capability }} · v{{ usage.modelVersion }}</span><span>Input {{ knownToken(usage.inputTokens) }} / Output {{ knownToken(usage.outputTokens) }} / Total {{ knownToken(usage.totalTokens) }}</span><span>{{ usage.outcome||usage.errorCode||'—' }}</span><small>Run {{ usage.runId||'—' }} · request {{ usage.requestId||'—' }} · {{ formatDate(usage.startedAt) }}</small></article></div></div></td></tr></template></tbody></table></div><Pagination :page="page" :page-size="pageSize" :total="total" :loading="loading" @update:page="changePage" @update:page-size="changePageSize" /></PageState></section>
  <details class="panel model-summary"><summary><Icon name="Cpu" /><h2>模型用量汇总</h2><span>按模型核对结算与未知用量</span><Icon name="ChevronDown" :size="16" /></summary><PageState :loading="loading" :error="error" @retry="load"><EmptyState v-if="!models.length" title="没有匹配的模型调用" description="成功、失败、未知与待结算状态均来自后端账本。" icon="ChartNoAxesCombined" /><div v-else class="table-wrap"><table><thead><tr><th>模型</th><th>调用</th><th>已结算 / 未知 / 待结算</th><th>Input tokens</th><th>Output tokens</th><th>Total tokens</th><th>汇总完整</th></tr></thead><tbody><tr v-for="model in models" :key="`${model.modelId}-${model.modelVersion}`"><td><strong>{{ model.modelName||model.model||model.modelId }}</strong><small class="table-sub">{{ model.modelId }} · v{{ model.modelVersion }}</small></td><td>{{ model.calls }}</td><td>{{ model.settledCalls }} / {{ model.unknownCalls }} / {{ model.reservedCalls }}</td><td>{{ knownToken(model.inputTokens) }}</td><td>{{ knownToken(model.outputTokens) }}</td><td>{{ knownToken(model.totalTokens) }}</td><td>{{ model.tokenTotalsKnown?'是':'否，含未结算或未知量' }}</td></tr></tbody></table></div></PageState></details>

</template>
<style scoped>
/* 明细展开只包含审计允许的接口和计量元数据。 */
.audit-filters{margin-bottom:18px}.audit-filters .toolbar{flex-wrap:wrap}.audit-filters label{display:grid;gap:3px;color:var(--muted);font-size:10px}.audit-filters .compact-select{max-width:220px}.interface-filter{min-width:210px}.request-filter{min-width:165px}.audit-metrics{grid-template-columns:repeat(3,minmax(0,1fr));margin-bottom:18px}.metric-card strong{overflow-wrap:anywhere}.model-summary,.audit-list{margin-bottom:18px}.model-summary .panel-title,.audit-list .panel-title{padding:17px;border-bottom:1px solid var(--border)}.detail-row>td{background:var(--soft);padding:16px}.execution-detail{display:grid;grid-template-columns:1fr 1fr;gap:18px}.execution-detail h3{margin-bottom:10px}.audit-child{display:grid;gap:5px;border:1px solid var(--border);border-radius:6px;background:var(--surface);padding:11px;margin:8px 0;font-size:11px;overflow-wrap:anywhere}.audit-child small{color:var(--muted)}.audit-child strong{display:flex;align-items:center;gap:8px;flex-wrap:wrap}@media(max-width:760px){.audit-metrics{grid-template-columns:repeat(2,minmax(0,1fr))}.execution-detail{grid-template-columns:1fr}.audit-filters .compact-select{max-width:none;flex:1}.interface-filter,.request-filter{min-width:150px}}

.audit-heading{display:flex;align-items:center;justify-content:space-between;gap:20px;margin-bottom:20px;padding-bottom:20px;border-bottom:1px solid var(--border)}.audit-heading h1{font-size:24px}.audit-heading .eyebrow{font-size:9px;letter-spacing:1.5px;color:var(--accent-ink)}.audit-heading p{font-size:12px;color:var(--muted);margin-top:5px}.query-label{display:flex;align-items:center;gap:9px;padding:16px 20px 0;color:var(--primary-ink)}.query-label h2{font-size:13px;color:var(--text)}.query-label>span{font-size:11px;color:var(--muted);margin-left:auto}.audit-filters .toolbar{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));align-items:end;padding:16px 20px 20px;gap:12px}.audit-filters .toolbar>label{font-size:11px;gap:5px;min-width:0}.audit-filters .compact-select{min-width:0;width:100%;max-width:none;min-height:38px}.audit-filters .interface-filter,.audit-filters .request-filter{min-width:0}.audit-filters .toolbar>.button{min-height:38px;align-self:end}.audit-summary-label{display:flex;gap:12px;flex-wrap:wrap;color:var(--text-secondary);font-size:12px;font-weight:600;margin:20px 0 10px}.audit-summary-label>span{color:var(--muted);font-size:11px;font-weight:400}.audit-metrics{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:0;border:1px solid var(--border);border-radius:12px;background:var(--surface);overflow:hidden;margin-bottom:20px}.audit-metric{padding:15px 20px;min-width:0;border-right:1px solid var(--border);border-bottom:1px solid var(--border)}.audit-metric:nth-child(3n){border-right:0}.audit-metric:nth-last-child(-n+3){border-bottom:0}.audit-metric>div{display:flex;align-items:center;justify-content:space-between;gap:8px;color:var(--muted);font-size:11px}.audit-metric>div>svg{width:15px;height:15px;color:var(--accent-ink)}.audit-metric>strong{display:block;font-size:20px;line-height:1.6;margin-top:5px;overflow-wrap:anywhere;font-variant-numeric:tabular-nums;font-weight:600;color:var(--text)}.audit-metric>small{display:block;font-size:10px;color:var(--muted);margin-top:3px;line-height:1.5}.audit-list{overflow:hidden}.audit-list .panel-title{display:flex;justify-content:space-between;gap:12px;flex-wrap:wrap;padding:18px 20px}.audit-list h2{font-size:16px}.audit-list .panel-title p{font-size:11px;color:var(--muted);margin-top:3px}.audit-list th,.audit-list td{padding:12px 15px;font-size:12px}.audit-list .table-wrap,.model-summary .table-wrap{overflow-x:auto;max-width:100%}.audit-list table{min-width:1050px}.audit-list td:nth-child(2){max-width:240px;overflow-wrap:anywhere}.audit-list td:nth-child(6){max-width:220px;overflow-wrap:anywhere;font-family:monospace}.audit-list .icon-button{width:36px;height:36px}.model-summary{overflow:hidden}.model-summary summary{display:flex;align-items:center;gap:10px;padding:18px 20px;cursor:pointer;list-style:none;color:var(--accent-ink)}.model-summary summary::-webkit-details-marker{display:none}.model-summary summary h2{font-size:14px;color:var(--text)}.model-summary summary>span{font-size:11px;color:var(--muted);flex:1}.model-summary[open] summary{border-bottom:1px solid var(--border)}.model-summary table{min-width:850px}
@media(max-width:1000px){.audit-filters .toolbar{grid-template-columns:repeat(2,minmax(0,1fr))}.audit-metric{padding:14px}.audit-metric>strong{font-size:18px}.query-label{flex-wrap:wrap}.query-label>span{margin-left:0;width:100%}}@media(max-width:600px){.audit-heading{align-items:flex-start;flex-direction:column;gap:14px}.audit-metrics{grid-template-columns:repeat(2,minmax(0,1fr))}.audit-metric:nth-child(3n){border-right:1px solid var(--border)}.audit-metric:nth-child(2n){border-right:0}.audit-metric:nth-last-child(-n+3){border-bottom:1px solid var(--border)}.audit-metric:nth-last-child(-n+2){border-bottom:0}.audit-metric>strong{font-size:17px}.audit-metric>div>svg{display:none}.audit-filters .toolbar{padding:14px;gap:10px}.query-label{padding:14px 14px 0}.audit-filters .toolbar>.ui-select{flex:none}.model-summary summary{flex-wrap:wrap}.model-summary summary>span{flex-basis:100%}.execution-detail{grid-template-columns:minmax(0,1fr)}}

</style>
