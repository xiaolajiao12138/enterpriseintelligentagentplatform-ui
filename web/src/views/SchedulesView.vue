<script setup lang="ts">
// 计划由服务端调度，浏览器仅维护定义并观察真实触发记录。
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import JsonEditor from '../components/JsonEditor.vue'
import SchemaInputForm from '../components/SchemaInputForm.vue'
import {schemaDefaults, schemaError, serializeSchemaInput} from '../lib/schemaInput.mjs'
import EmptyState from '../components/EmptyState.vue'
import PageState from '../components/PageState.vue'
import Pagination from '../components/Pagination.vue'
import StatusBadge from '../components/StatusBadge.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import {api, apiPage, report} from '../lib/api'
import {state, toast} from '../lib/state'
import type {Json, PageResult, Resource} from '../lib/types'
import {formatDate, pretty} from '../lib/types'

const router=useRouter(),route=useRoute(),exactSchedule=ref<Json>(),exactError=ref('')
let exactGeneration=0
watch(()=>route.query.schedule,async value=>{const generation=++exactGeneration;exactSchedule.value=undefined;exactError.value='';if(typeof value!=='string'||!value)return;try{const result=await api<Json>(`/schedules/${encodeURIComponent(value)}`);if(generation===exactGeneration)exactSchedule.value=result}catch(cause){if(generation===exactGeneration)exactError.value=(cause as Error).message}},{immediate:true})
const schedules=ref<Json[]>([]),loading=ref(false),error=ref(''),page=ref(1),pageSize=ref(20),total=ref(0)
const isAdmin = computed(() => !!state.actor?.platformAdmin)
const isSystemHttp = (item: Json) => item.systemManaged === true && item.targetType === 'HTTP'
const visibleSchedules = computed(() => schedules.value.filter(item => !isSystemHttp(item) || isAdmin.value))
const scheduleSummary=ref<Json>({})
// 今日按服务端上海自然日聚合，成功率只统计已结束执行，未知或尚未返回时不伪造零值。
const todayStatistics=computed(()=>{const value=scheduleSummary.value;if(value.todaySucceeded==null||value.todayFailed==null)return {finished:'—',rate:'—'};const finished=Number(value.todaySucceeded)+Number(value.todayFailed);return {finished,rate:finished?`${Math.round(Number(value.todaySucceeded)/finished*100)}%`:'—'}})
const triggerPage=ref(1),triggerPageSize=ref(20),triggerTotal=ref(0),triggersLoading=ref(false),triggersError=ref('')
let generation=0,triggerGeneration=0,metadataGeneration=0,searchTimer:ReturnType<typeof setTimeout>|undefined
const resources=ref<Resource[]>([]),query=ref(''),editing=ref<Json>(),form=ref<Json>(),saving=ref(false),recordSchedule=ref<Json>(),triggers=ref<Json[]>([])
const httpContracts=ref<Record<string,Json>>({})
const httpContractLoading=ref(false),httpContractError=ref(''),initializeHttpParameters=ref(false)
const planMode=ref('HOURS'),planTime=ref('09:00'),weekDay=ref(1),monthDay=ref(1),everyHours=ref(1),taskInput=ref(''),inputValid=ref(true)
const selectedResource=computed(()=>resources.value.find(item=>item.id===form.value?.resourceId))
const isHttpTask=computed(()=>form.value?.targetType==='HTTP_REQUEST' || selectedResource.value?.type==='HTTP_REQUEST')
const httpContractVersion=computed(()=>isHttpTask.value ? Number(form.value?.publishedVersion || selectedResource.value?.publishedVersion || 0) : 0)
const httpContractKey=computed(()=>isHttpTask.value && selectedResource.value ? `${selectedResource.value.id}:${httpContractVersion.value}` : '')
const httpContract=computed(()=>httpContracts.value[httpContractKey.value])
const taskSchema=computed(()=>isHttpTask.value ? httpContract.value?.inputSchema || {} : selectedResource.value?.invocation?.inputSchema || {})
const hasTaskSchema=computed(()=>Object.keys(taskSchema.value).length>0)
const httpContractReady=computed(()=>!isHttpTask.value || !!httpContract.value)
function scheduledParametersValid(value:any,schema:any):boolean {
  let valid=true
  function normalize(input:any,definition:any):any {
    if(input && typeof input==='object' && !Array.isArray(input) && Object.hasOwn(input,'$source')) {
      if(Object.keys(input).length===1 && input.$source==='scheduledAt' && definition?.type==='string') return ''
      valid=false; return input
    }
    if(Array.isArray(input)) return input.map(item=>normalize(item,definition?.items))
    if(input && typeof input==='object') return Object.fromEntries(Object.entries(input).map(([key,item])=>[key,normalize(item,definition?.properties?.[key])]))
    return input
  }
  const normalized=normalize(value,schema)
  return valid && !schemaError(normalized,schema)
}
const httpParametersValid=computed(()=>!isHttpTask.value || httpContractReady.value && scheduledParametersValid(form.value?.parameters,taskSchema.value))
// 向导仅转换现有调度契约，不引入浏览器定时器或第二套调度引擎。
function schedulePlan(mode:string,time:string,weekday:number,monthday:number,hours:number) {
  if(!['DAILY','WEEKLY','MONTHLY','HOURS'].includes(mode))return {kind:mode}
  if(mode==='HOURS'){if(!Number.isInteger(hours)||hours<1)throw new Error('小时数必须是正整数');return {kind:'INTERVAL',intervalSeconds:hours*3600}}
  const [hour,minute]=time.split(':').map(Number)
  if(!Number.isInteger(hour)||!Number.isInteger(minute)||hour!<0||hour!>23||minute!<0||minute!>59)throw new Error('请选择有效时间')
  if(mode==='WEEKLY'&&(!Number.isInteger(weekday)||weekday<1||weekday>7))throw new Error('请选择星期')
  if(mode==='MONTHLY'&&(!Number.isInteger(monthday)||monthday<1||monthday>31))throw new Error('每月日期须为1至31日')
  return {kind:'CRON',cron:`0 ${minute} ${hour} ${mode==='MONTHLY'?monthday:'*'} * ${mode==='WEEKLY'?weekday:'*'}`}
}
const planPreview=computed(()=>{try{const value=schedulePlan(planMode.value,planTime.value,weekDay.value,monthDay.value,everyHours.value);return value.kind==='INTERVAL'?`每 ${value.intervalSeconds || form.value?.intervalSeconds} 秒`:value.cron || form.value?.cron || ''}catch{return '请补全周期参数'}})
function readPlan(value:Json) {planMode.value=value.kind;const parts=String(value.cron || '').trim().split(/\s+/);if(value.kind==='INTERVAL'&&value.intervalSeconds%3600===0){planMode.value='HOURS';everyHours.value=value.intervalSeconds/3600}else if(value.kind==='CRON'&&parts.length===6&&parts[0]==='0'&&/^\d+$/.test(parts[1]!)&&/^\d+$/.test(parts[2]!)&&parts[4]==='*'){planTime.value=`${parts[2]!.padStart(2,'0')}:${parts[1]!.padStart(2,'0')}`;if(parts[3]==='*'&&parts[5]==='*')planMode.value='DAILY';else if(parts[3]==='*'&&/^[1-7]$/.test(parts[5]!)){planMode.value='WEEKLY';weekDay.value=Number(parts[5])}else if(/^\d+$/.test(parts[3]!)&&parts[5]==='*'){planMode.value='MONTHLY';monthDay.value=Number(parts[3])}}}
// 计划列表按页读取，统计卡使用后端对同一筛选范围的聚合，不遍历触发记录。
async function reload() { const current = ++generation; loading.value = true; error.value = ''; try {
    const result = await apiPage<Json>('/schedules', { page: page.value, pageSize: pageSize.value, q: query.value }) as PageResult<Json> & {
        summary: Json;
    };
    if (current !== generation)
        return;
    scheduleSummary.value = result.summary || {};
    schedules.value = result.items;
    total.value = result.total;
    page.value = result.page;
    pageSize.value = result.pageSize;
    if (!result.items.length && result.page > Math.max(1, result.totalPages)) {
        page.value = Math.max(1, result.totalPages);
        if (result.total > 0)
            await reload();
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
// 搜索或页大小变化时重置第一页，并使旧请求失效。
function resetSchedules(delay = 0) { page.value = 1; ++generation; clearTimeout(searchTimer); if (delay)
    searchTimer = setTimeout(() => void reload(), delay);
else
    void reload(); }
// 按新页码请求服务端列表，不对本地数组截取。
function changePage(value: number) { page.value = value; void reload(); }
// 调整每页数量时返回第一页，并重新请求服务端。
function changePageSize(value: number) { pageSize.value = value; resetSchedules(); }
// 刷新当前筛选结果，并取消尚未发出的防抖请求。
function refreshAll() { clearTimeout(searchTimer); void reload(); }
watch(query,()=>resetSchedules(250),{flush:'sync'})
const resourceName=(id:string)=>resources.value.find(item=>item.id===id)?.name||id
onMounted(async()=>{const current=++metadataGeneration;void reload();try{const rows=await api<Resource[]>('/resources?action=USE');if(current===metadataGeneration)resources.value=rows.filter(item=>['AGENT','WORKFLOW','HTTP_REQUEST'].includes(item.type))}catch(cause){if(current===metadataGeneration)report(cause)}})
onBeforeUnmount(()=>{++generation;++triggerGeneration;++metadataGeneration;++httpContractRequest;clearTimeout(searchTimer)})
// 新建或切换入口时按当前契约初始化，避免把自由文本字段带进严格对象 Schema。
function resetTaskInput(){if(!form.value)return;if(selectedResource.value?.type==='HTTP_REQUEST'){form.value.targetType='HTTP_REQUEST';form.value.publishedVersion=selectedResource.value.publishedVersion;if(!editing.value)form.value.enabled=false;initializeHttpParameters.value=true;form.value.parameters=httpContract.value?schemaDefaults(taskSchema.value):{};inputValid.value=true;return}delete form.value.targetType;delete form.value.publishedVersion;initializeHttpParameters.value=false;form.value.parameters=hasTaskSchema.value?schemaDefaults(taskSchema.value):{input:''};taskInput.value=serializeSchemaInput(form.value.parameters);inputValid.value=!schemaError(form.value.parameters,taskSchema.value)}
function edit(item?:Json){editing.value=item;form.value=item?JSON.parse(JSON.stringify(item)):{name:'',resourceId:resources.value[0]?.id||'',kind:'INTERVAL',at:'',intervalSeconds:3600,cron:'0 0 9 * * *',timeZone:'Asia/Shanghai',misfirePolicy:'SKIP',overlapPolicy:'SKIP',maxQueued:10,enabled:resources.value[0]?.type!=='HTTP_REQUEST'};initializeHttpParameters.value=!!item&&Object.hasOwn(form.value!,'parameters')?false:!item&&selectedResource.value?.type==='HTTP_REQUEST';if(!item||!Object.hasOwn(form.value!,'parameters'))resetTaskInput();else{taskInput.value=JSON.stringify(form.value!.parameters || {},null,2);inputValid.value=isHttpTask.value || !schemaError(form.value!.parameters,taskSchema.value)}readPlan(form.value!);if(form.value!.kind==='ONCE' && form.value!.at){const date=new Date(form.value!.at);form.value!.at=new Date(date.getTime()-date.getTimezoneOffset()*60000).toISOString().slice(0,16)}}
let httpContractRequest=0
watch(httpContractKey,async key=>{const request=++httpContractRequest;httpContractError.value='';httpContractLoading.value=false;if(!key)return;if(httpContracts.value[key]){if(initializeHttpParameters.value&&form.value){form.value.parameters=schemaDefaults(httpContracts.value[key].inputSchema||{});initializeHttpParameters.value=false}return}const item=selectedResource.value,version=httpContractVersion.value;if(!item)return;httpContractLoading.value=true;try{const contract=await api<Json>(`/http-requests/${encodeURIComponent(item.id)}/contract?publishedVersion=${version}`);if(request!==httpContractRequest||httpContractKey.value!==key)return;httpContracts.value[key]=contract;if(initializeHttpParameters.value&&form.value){form.value.parameters=schemaDefaults(contract.inputSchema||{});initializeHttpParameters.value=false}}catch(cause){if(request===httpContractRequest){httpContractError.value=(cause as Error).message;report(cause)}}finally{if(request===httpContractRequest)httpContractLoading.value=false}},{immediate:true})
function updateHttpScheduleVersion(){if(!form.value||!selectedResource.value||selectedResource.value.type!=='HTTP_REQUEST')return;form.value.targetType='HTTP_REQUEST';form.value.publishedVersion=selectedResource.value.publishedVersion}
async function save(){if(!form.value)return;saving.value=true;try{const value:Json={...form.value,...schedulePlan(planMode.value,planTime.value,weekDay.value,monthDay.value,everyHours.value)};if(selectedResource.value?.type==='HTTP_REQUEST'){value.targetType='HTTP_REQUEST';value.publishedVersion=Number(form.value.publishedVersion||selectedResource.value.publishedVersion)}else if(value.targetType==='HTTP_REQUEST')delete value.targetType;if(hasTaskSchema.value&&!isHttpTask.value){if(!inputValid.value)throw new Error('请修正任务入口输入');value.parameters=JSON.parse(taskInput.value)}else if(isHttpTask.value&&!inputValid.value)throw new Error('请检查固定调用参数 JSON');if(isHttpTask.value&&!httpParametersValid.value)throw new Error('计划参数不符合所选发布版本的输入 Schema；计划触发时间仅支持字符串参数');if(value.kind==='ONCE'&&value.at)value.at=new Date(value.at).toISOString();await api(editing.value?`/schedules/${editing.value.id}`:'/schedules',editing.value?'PUT':'POST',value);toast('计划任务已保存');form.value=undefined;await reload()}catch(cause){report(cause)}finally{saving.value=false}}
async function toggle(item:Json){try{await api(`/schedules/${item.id}`,'PUT',{...item,enabled:!item.enabled});toast(item.enabled?'任务已停用':'任务已启用');await reload()}catch(cause){report(cause)}}
async function remove(item:Json){try{await api(`/schedules/${item.id}`,'DELETE');toast('计划任务已删除');await reload()}catch(cause){report(cause)}}
async function trigger(item:Json){try{const result=await api(`/schedules/${item.id}/trigger`,'POST');toast('触发请求已提交，运行结果请查看记录');await showTriggers(item);if(result?.runId)router.push({path:'/workbench',query:{run:result.runId}})}catch(cause){report(cause)}}
// 仅在打开记录时请求当前页，不再遍历全部计划拉取全部触发记录。
async function loadTriggers() { if (!recordSchedule.value)
    return; const id = recordSchedule.value.id, current = ++triggerGeneration; triggersLoading.value = true; triggersError.value = ''; try {
    const result = await apiPage<Json>(`/schedules/${encodeURIComponent(id)}/triggers`, { page: triggerPage.value, pageSize: triggerPageSize.value });
    if (current !== triggerGeneration || recordSchedule.value?.id !== id)
        return;
    triggers.value = result.items;
    triggerTotal.value = result.total;
    triggerPage.value = result.page;
    triggerPageSize.value = result.pageSize;
    if (!result.items.length && result.page > Math.max(1, result.totalPages)) {
        triggerPage.value = Math.max(1, result.totalPages);
        if (result.total > 0)
            await loadTriggers();
    }
}
catch (cause) {
    if (current === triggerGeneration) {
        triggersError.value = (cause as Error).message;
        report(cause);
    }
}
finally {
    if (current === triggerGeneration)
        triggersLoading.value = false;
} }
// 打开指定计划的记录，切换计划时从第一页开始。
async function showTriggers(item: Json) { if (recordSchedule.value?.id !== item.id) {
    triggerPage.value = 1;
    triggers.value = [];
    triggerTotal.value = 0;
} recordSchedule.value = item; await loadTriggers(); }
// 切换当前计划的触发记录页码。
function changeTriggerPage(value: number) { triggerPage.value = value; void loadTriggers(); }
// 调整触发记录页大小时返回第一页。
function changeTriggerPageSize(value: number) { triggerPageSize.value = value; triggerPage.value = 1; void loadTriggers(); }
// 关闭记录后使在途响应失效，避免污染下次打开的内容。
function closeTriggers() { ++triggerGeneration; recordSchedule.value = undefined; triggersLoading.value = false; }
const kindLabel=(kind:string)=>({ONCE:'单次',INTERVAL:'固定间隔',CRON:'Cron 周期'}[kind]||kind)
const triggerSucceeded = (item: Json) => ['SUCCEEDED', 'COMPLETED', 'SUCCESS'].includes(String(item.status || '').toUpperCase())
const triggerHttpResult = (item: Json) => item.httpResult || item.result?.http || item.result || undefined
const triggerProblem = (item: Json) => item.error || (!triggerSucceeded(item) ? item.reason : '')
const triggerProblemIsError = (item: Json) => Boolean(item.error) || !String(item.status || '').toUpperCase().startsWith('SKIPPED')
function cadence(item:Json) {
  if(item.kind==='ONCE')return item.at ? formatDate(item.at) : '指定时间未提供'
  if(item.kind==='INTERVAL') {
    const seconds=Number(item.intervalSeconds)
    if(!Number.isFinite(seconds)||seconds<=0)return '间隔未提供'
    if(seconds%3600===0)return `每 ${seconds/3600} 小时`
    if(seconds%60===0)return `每 ${seconds/60} 分钟`
    return `每 ${seconds} 秒`
  }
  const parts=String(item.cron || '').trim().split(/\s+/)
  if(item.kind==='CRON'&&parts.length===6&&parts[0]==='0'&&/^\d+$/.test(parts[1]!)&&/^\d+$/.test(parts[2]!)&&Number(parts[1])<60&&Number(parts[2])<24&&parts[4]==='*'){
    const time=`${parts[2]!.padStart(2,'0')}:${parts[1]!.padStart(2,'0')}`
    if(parts[3]==='*'&&parts[5]==='*')return `每天 ${time}`
    if(parts[3]==='*'&&/^[1-7]$/.test(parts[5]!))return `每周${['一','二','三','四','五','六','日'][Number(parts[5])-1]} ${time}`
    if(/^(?:[1-9]|[12]\d|3[01])$/.test(parts[3]!)&&parts[5]==='*')return `每月 ${parts[3]} 日 ${time}`
  }
  return item.cron || '表达式未提供'
}
</script>

<template>
  <div class="schedule-workspace">
    <header class="schedule-heading">
      <div>
        <span class="schedule-eyebrow">计划调度 / SCHEDULES</span>
        <h1>计划调度</h1>
        <p>查看计划的执行时间和每次触发的结果。</p>
      </div>
      <button class="button primary schedule-create" @click="edit()"><Icon name="Plus" :size="16" />新建计划</button>
    </header>
    <div v-if="exactSchedule && (!isSystemHttp(exactSchedule) || isAdmin)" class="notice-box" role="status">
      精确定位：{{ exactSchedule.name }} · {{ exactSchedule.id }} · {{
        exactSchedule.enabled ? '已启用' : '未启用，不会按计划执行'
      }}
      <button v-if="!isSystemHttp(exactSchedule)" class="button small" @click="edit(exactSchedule)">查看／配置</button>
    </div>
    <div v-if="exactError" class="notice-box warning" role="alert">{{ exactError }}</div>

    <div class="schedule-layout">
      <section class="schedule-main">
        <div class="schedule-toolbar">
          <div class="schedule-toolbar-title">
            <h2>执行计划</h2>
            <span v-if="!loading && !error" class="schedule-count">{{ total }} 项匹配</span>
          </div>
          <div class="schedule-filters">
            <label class="search-input schedule-search">
              <Icon name="Search" :size="17" />
              <span class="visually-hidden">搜索计划</span>
              <input v-model="query" aria-label="搜索计划名称" placeholder="搜索计划名称">
            </label>
            <button class="button small schedule-refresh" title="刷新计划" aria-label="刷新计划" @click="refreshAll"><Icon name="RefreshCw" :size="16" /><span>刷新</span></button>
          </div>
        </div>
        <PageState :loading="loading" :error="error" @retry="reload">
          <EmptyState v-if="!visibleSchedules.length" :description="query ? '没有匹配的计划，请尝试其他关键词。' : '新建计划后，可在这里查看运行节奏与触发记录。'"
                      icon="CalendarClock"
                      title="暂无执行计划"/>
          <div v-else class="schedule-list">
            <article v-for="item in visibleSchedules" :key="item.id" :class="{ 'is-paused': !item.enabled }"
                     class="schedule-item">
              <div class="schedule-item-top">
                <div class="schedule-identity">
                  <span class="schedule-kind-icon"><Icon :name="item.kind==='ONCE'?'CalendarClock':item.kind==='INTERVAL'?'RefreshCw':'History'" :size="19" /></span>
                  <div class="schedule-name-group">
                    <div class="schedule-name-line"><h3>{{ item.name }}</h3><span :class="item.enabled ? 'is-enabled' : 'is-disabled'"
                                                                                  class="schedule-status"><span
                        class="schedule-status-dot"></span>{{ item.enabled ? '已启用' : '已暂停' }}</span><span
                        v-if="isSystemHttp(item)" class="schedule-system-label">系统内置 · HTTP</span></div>
                    <p v-if="!isSystemHttp(item)">执行资源 · {{ resourceName(item.resourceId) }}</p>
                  </div>
                </div>
                <div class="schedule-primary-actions">
                  <button class="button small schedule-run" :title="`立即触发「${item.name}」`" @click="trigger(item)"><Icon name="Play" :size="14" />立即触发</button>
                  <button class="button small" @click="showTriggers(item)"><Icon name="History" :size="14" />触发记录</button>
                </div>
              </div>
              <div class="schedule-item-body">
                <div class="schedule-cadence">
                  <span class="schedule-data-label">执行节奏</span>
                  <strong>{{ cadence(item) }}</strong>
                  <span class="schedule-cadence-meta">{{ kindLabel(item.kind) }} · {{ item.timeZone || '时区未提供' }}</span>
                </div>
                <div class="schedule-time"><span class="schedule-data-label">最近计划触发</span><strong>{{ item.lastScheduledAt ? formatDate(item.lastScheduledAt) : '暂无记录' }}</strong></div>
                <div class="schedule-time"><span class="schedule-data-label">下次计划触发</span><strong>{{ !item.enabled ? '暂停期间不触发' : item.nextAt ? formatDate(item.nextAt) : '未提供' }}</strong></div>
              </div>
              <div class="schedule-item-foot">
                <div class="schedule-secondary-actions">
                  <template v-if="!isSystemHttp(item)">
                    <button class="text-button" @click="edit(item)">
                      <Icon :size="14" name="Pencil"/>
                      编辑
                    </button>
                    <button class="text-button" @click="toggle(item)">
                      <Icon :name="item.enabled ? 'Minus' : 'Play'" :size="14"/>
                      {{ item.enabled ? '暂停' : '启用' }}
                    </button>
                    <ConfirmAction :message="`删除计划「${item.name}」？现有运行记录会保留。`" @confirm="remove(item)"/>
                  </template>
                </div>
              </div>
            </article>
          </div>
          <Pagination :page="page" :page-size="pageSize" :total="total" :loading="loading" @update:page="changePage" @update:page-size="changePageSize" />
        </PageState>
      </section>

      <aside class="schedule-overview" aria-label="当前筛选范围运行概况">
        <div class="schedule-overview-head"><Icon name="Activity" :size="18" /><h2>运行概况</h2></div>
        <p class="schedule-overview-scope">当前搜索范围内全部计划</p>
        <div class="schedule-overview-total"><span>计划总数</span><strong>{{ loading || error ? '—' : scheduleSummary.total ?? total }}</strong></div>
        <div class="schedule-overview-split">
          <div><span>已启用</span><strong>{{ loading || error ? '—' : scheduleSummary.enabled ?? '—' }}</strong></div>
          <div><span>已暂停</span><strong>{{ loading || error ? '—' : scheduleSummary.disabled ?? '—' }}</strong></div>
        </div>
        <div class="schedule-overview-today">
          <h3>今日触发</h3>
          <strong>{{ loading || error ? '—' : scheduleSummary.todayTotal ?? '—' }}</strong>
          <p>已结束 {{ loading || error ? '—' : todayStatistics.finished }} 次 · 成功率 {{ loading || error ? '—' : todayStatistics.rate }}</p>
        </div>
        <p class="schedule-overview-note"><Icon name="Info" :size="15" />今日按上海自然日统计；时间以浏览器本地时区显示，计划按所设时区执行。</p>
      </aside>
    </div>
  </div>

  <Modal v-if="form" :title="editing?'编辑计划任务':'新建计划任务'" wide @close="form=undefined">
    <form class="schedule-editor" @submit.prevent="save">
      <div class="schedule-editor-section"><Icon name="CalendarClock" :size="16" /><h3>计划定义</h3></div>
      <div class="form-grid">
        <label class="field"><span>任务名称</span><input v-model="form.name" required></label>
        <label class="field"><span>执行资源</span><UiSelect v-model="form.resourceId" required @change="resetTaskInput"><option value="">选择可使用资源</option><option v-for="item in resources" :key="item.id" :value="item.id">{{ item.name }}{{ item.type==='HTTP_REQUEST' ? ' · HTTP 请求' : '' }}</option></UiSelect></label>
        <div v-if="isHttpTask && httpContractVersion" class="field span-2">
          <span>绑定 HTTP 请求版本 v{{ httpContractVersion }}</span>
          <div v-if="Number(selectedResource?.publishedVersion || 0) > httpContractVersion" class="button-row">
            <button type="button" class="button small" :disabled="saving || httpContractLoading" @click="updateHttpScheduleVersion">更新到最新发布版本 v{{ selectedResource?.publishedVersion }}</button>
          </div>
        </div>
        <label class="field"><span>计划类型</span><UiSelect v-model="planMode"><option value="ONCE">指定时间执行一次</option><option value="DAILY">每天</option><option value="WEEKLY">每周</option><option value="MONTHLY">每月</option><option value="HOURS">每 N 小时</option><option value="INTERVAL">自定义间隔（秒）</option><option value="CRON">高级 Cron 表达式</option></UiSelect></label>
        <label class="field"><span>时区</span><input v-model="form.timeZone" placeholder="Asia/Shanghai" required></label>
        <label v-if="planMode==='ONCE'" class="field span-2"><span>执行时间</span><input v-model="form.at" type="datetime-local" required></label>
        <label v-if="planMode==='INTERVAL'" class="field span-2"><span>执行间隔（秒）</span><input v-model.number="form.intervalSeconds" type="number" min="1" required></label>
        <label v-if="planMode==='CRON'" class="field span-2"><span>Cron（秒 分 时 日 月 周）</span><input v-model="form.cron" required placeholder="0 0 9 * * *"><small>例：0 0 9 * * *，每日 09:00；服务端校验实际表达式。</small></label>
        <label v-if="['DAILY','WEEKLY','MONTHLY'].includes(planMode)" class="field"><span>执行时间</span><input v-model="planTime" type="time" required></label>
        <label v-if="planMode==='WEEKLY'" class="field"><span>每周</span><UiSelect v-model.number="weekDay"><option v-for="(day,index) in ['星期一','星期二','星期三','星期四','星期五','星期六','星期日']" :key="day" :value="index+1">{{ day }}</option></UiSelect></label>
        <label v-if="planMode==='MONTHLY'" class="field"><span>每月日期</span><input v-model.number="monthDay" type="number" min="1" max="31" required><small>当月没有该日期时跳过该月。</small></label>
        <label v-if="planMode==='HOURS'" class="field"><span>每 N 小时</span><input v-model.number="everyHours" type="number" min="1" step="1" required></label>
        <p v-if="planMode!=='ONCE'" class="hint span-2 schedule-plan-preview">计划预览：{{ planPreview }}（{{ form.timeZone }}）</p>
      </div>
      <div class="schedule-editor-section"><Icon name="Braces" :size="16" /><h3>任务输入</h3></div>
      <div class="form-grid">
        <SchemaInputForm v-if="hasTaskSchema && !isHttpTask" :key="form.resourceId" v-model="taskInput" class="span-2" :schema="taskSchema" @valid="inputValid=$event" />
        <template v-else-if="isHttpTask"><p v-if="httpContractLoading" class="hint span-2" role="status">正在读取所选发布版本的输入契约…</p><p v-else-if="httpContractError" class="text-danger span-2" role="alert">无法读取能力契约：{{ httpContractError }}</p><JsonEditor v-model="form.parameters" class="span-2" label="固定调用参数（JSON）" :rows="8" @valid="inputValid=$event" /><p class="hint span-2">仅 Schema 中 type=string 的参数可使用计划触发时间，例如：{"runAt":{"$source":"scheduledAt"}}。</p></template><label v-else class="field span-2"><span>任务内容</span><textarea v-model="form.parameters.input" rows="4" placeholder="传给智能体或流程的任务内容"></textarea></label>
      </div>
      <details class="schedule-editor-advanced">
        <summary><Icon name="Settings2" :size="16" />执行策略与高级参数<Icon name="ChevronDown" :size="16" /></summary>
        <div class="form-grid">
          <label class="field"><span>错过触发策略</span><UiSelect v-model="form.misfirePolicy"><option value="SKIP">跳过已错过触发</option><option value="COALESCE">补触发一次</option></UiSelect></label>
          <label class="field"><span>重叠策略</span><UiSelect v-model="form.overlapPolicy"><option value="SKIP">前一次未结束则跳过</option><option value="QUEUE">有界排队</option></UiSelect></label>
          <label v-if="form.overlapPolicy==='QUEUE'" class="field span-2"><span>最大排队数</span><input v-model.number="form.maxQueued" type="number" min="1" max="1000"></label>
          <JsonEditor v-if="!hasTaskSchema && !isHttpTask" v-model="form.parameters" class="span-2" label="完整运行参数" :rows="5" />
        </div>
      </details>
      <label class="check-chip schedule-enabled"><input v-model="form.enabled" type="checkbox">保存后启用</label>
      <div class="editor-actions"><button class="button" type="button" @click="form=undefined">取消</button><button class="button primary" :disabled="saving || hasTaskSchema && !inputValid || isHttpTask && (!inputValid || !httpContractReady || !httpParametersValid)">{{ saving?'保存中…':'保存计划' }}</button></div>
    </form>
  </Modal>

  <Modal v-if="recordSchedule" :title="`${recordSchedule.name} · 触发记录`" wide @close="closeTriggers">
    <div class="button-row mb"><button class="button small" @click="showTriggers(recordSchedule)"><Icon name="RefreshCw" :size="14" />刷新记录</button></div>
    <PageState :loading="triggersLoading" :error="triggersError" @retry="loadTriggers">
      <EmptyState v-if="!triggers.length" title="暂无触发记录" description="等待计划执行，或点击立即触发。" />
      <article v-for="item in triggers" :key="item.id" class="trigger-card">
        <div>
          <StatusBadge :status="item.status"/>
          <strong>{{ formatDate(item.startedAt || item.triggeredAt || item.createdAt) }}</strong>
          <button v-if="item.runId" class="text-button"
                  @click="router.push({path:'/workbench',query:{run:item.runId}})">查看运行
            <Icon :size="14" name="ArrowUpRight"/>
          </button>
        </div>
        <p v-if="item.finishedAt" class="trigger-finished">完成 · {{ formatDate(item.finishedAt) }}</p>
        <p v-if="triggerSucceeded(item) && item.summary" class="trigger-summary">执行结果 · {{ item.summary }}</p>
        <div v-if="triggerHttpResult(item)" class="trigger-http-result"><span v-if="triggerHttpResult(item).method">{{ triggerHttpResult(item).method }}</span><span v-if="triggerHttpResult(item).statusCode != null">HTTP {{ triggerHttpResult(item).statusCode }}</span><span v-if="triggerHttpResult(item).elapsedMs != null">{{ triggerHttpResult(item).elapsedMs }} ms</span><pre v-if="triggerHttpResult(item).result != null">{{ pretty(triggerHttpResult(item).result) }}</pre><small v-if="triggerHttpResult(item).traceId">traceId · {{ triggerHttpResult(item).traceId }}</small></div>
        <p v-if="triggerProblem(item)" :class="triggerProblemIsError(item)?'text-danger':'trigger-reason'">
          {{ triggerProblem(item) }}</p>
        <details><summary>触发详情</summary><pre>{{ pretty(item) }}</pre></details>
      </article>
      <Pagination :page="triggerPage" :page-size="triggerPageSize" :total="triggerTotal" :loading="triggersLoading" @update:page="changeTriggerPage" @update:page-size="changeTriggerPageSize" />
    </PageState>
  </Modal>
</template>

<style scoped>
.schedule-workspace { --schedule-line:var(--border); min-width:0; }
.schedule-heading { display:flex; align-items:end; justify-content:space-between; gap:20px; padding:2px 0 22px; border-bottom:1px solid var(--schedule-line); }
.schedule-eyebrow { display:block; margin-bottom:8px; color:var(--accent-ink); font-size:11px; font-weight:700; letter-spacing:1px; }
.schedule-heading h1 { margin:0; color:var(--text); }
.schedule-heading p { margin:6px 0 0; color:var(--text-secondary); font-size:13px; }
.schedule-create { flex:none; }
.schedule-layout { display:grid; grid-template-columns:minmax(0,1fr) 244px; gap:32px; padding-top:24px; }
.schedule-main { min-width:0; }
.schedule-toolbar { display:flex; align-items:center; justify-content:space-between; gap:16px; margin-bottom:16px; }
.schedule-toolbar-title { display:flex; align-items:baseline; gap:11px; min-width:0; }
.schedule-toolbar-title h2,.schedule-overview-head h2 { margin:0; color:var(--text); font-size:17px; font-weight:650; }
.schedule-count { color:var(--muted); font-size:12px; white-space:nowrap; }
.schedule-filters { display:flex; align-items:center; gap:8px; min-width:0; }
.schedule-search { min-width:0; width:min(240px,30vw); }
.schedule-search input { min-width:0; width:100%; }
.schedule-refresh { flex:none; }
.schedule-list { display:grid; gap:10px; }
.schedule-item { min-width:0; padding:17px 19px 12px; border:1px solid var(--schedule-line); border-left:3px solid var(--accent); border-radius:8px; background:var(--surface); box-shadow:var(--shadow-soft); }
.schedule-item.is-paused { border-left-color:var(--border); }
.schedule-item-top,.schedule-item-foot { display:flex; align-items:center; justify-content:space-between; gap:16px; }
.schedule-identity { display:flex; align-items:flex-start; gap:12px; min-width:0; }
.schedule-kind-icon { display:grid; place-items:center; width:36px; height:36px; flex:none; border-radius:7px; color:var(--accent-ink); background:var(--accent-soft); }
.is-paused .schedule-kind-icon { color:var(--muted); background:var(--soft); }
.schedule-name-group { min-width:0; }
.schedule-name-line { display:flex; align-items:center; flex-wrap:wrap; gap:8px; }
.schedule-name-line h3 { min-width:0; margin:0; overflow-wrap:anywhere; color:var(--text); font-size:15px; font-weight:650; line-height:1.4; }
.schedule-name-group p { margin:4px 0 0; overflow-wrap:anywhere; color:var(--text-secondary); font-size:12px; }
.schedule-status { display:inline-flex; align-items:center; gap:6px; padding:3px 7px; border-radius:5px; font-size:11px; font-weight:600; white-space:nowrap; }
.schedule-status.is-enabled { color:var(--success); background:var(--success-soft); }
.schedule-status.is-disabled { color:var(--muted); background:var(--soft); }

.schedule-system-label {
  display: inline-flex;
  align-items: center;
  min-height: 22px;
  padding: 2px 7px;
  border: 1px solid var(--border);
  border-radius: 5px;
  color: var(--text-secondary);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}
.schedule-status-dot { width:6px; height:6px; border-radius:50%; background:currentColor; }
.schedule-primary-actions,.schedule-secondary-actions { display:flex; align-items:center; flex-wrap:wrap; gap:8px; }
.schedule-primary-actions { justify-content:flex-end; flex:none; }
.schedule-run { color:var(--primary); border-color:color-mix(in srgb,var(--primary) 28%,var(--border)); background:var(--primary-soft); }
.schedule-item-body { display:grid; grid-template-columns:minmax(160px,1.3fr) repeat(2,minmax(128px,1fr)); gap:13px; margin:17px 0 13px 48px; }
.schedule-item-body>div { min-width:0; }
.schedule-data-label { display:block; margin-bottom:5px; color:var(--muted); font-size:11px; }
.schedule-item-body strong { display:block; overflow-wrap:anywhere; color:var(--text); font-size:13px; font-weight:600; font-variant-numeric:tabular-nums; line-height:1.45; }
.schedule-cadence-meta { display:block; margin-top:3px; overflow-wrap:anywhere; color:var(--muted); font-size:11px; }
.schedule-item-foot { min-height:31px; padding-top:10px; margin-left:48px; border-top:1px solid var(--schedule-line); }

.trigger-summary, .trigger-finished, .trigger-reason {
  margin: 8px 0;
  overflow-wrap: anywhere;
  color: var(--text-secondary);
  font-size: 12px;
}
.trigger-http-result { display:flex; align-items:center; flex-wrap:wrap; gap:8px 14px; padding:10px 12px; margin:9px 0; border-left:2px solid var(--accent); background:var(--soft); color:var(--text-secondary); font-size:12px; }
.trigger-http-result pre { width:100%; max-height:240px; margin:0; overflow:auto; white-space:pre-wrap; overflow-wrap:anywhere; color:var(--text); }
.trigger-http-result small { overflow-wrap:anywhere; color:var(--muted); }
.schedule-secondary-actions .text-button { padding:6px 3px; font-size:12px; }
.schedule-overview { align-self:start; min-width:0; padding:3px 0 0 25px; border-left:1px solid var(--schedule-line); }
.schedule-overview-head { display:flex; align-items:center; gap:8px; color:var(--accent-ink); }
.schedule-overview-head h2 { font-size:15px; }
.schedule-overview-scope { margin:7px 0 23px; color:var(--muted); font-size:11px; }
.schedule-overview-total { padding:0 0 19px; border-bottom:1px solid var(--schedule-line); }
.schedule-overview-total span,.schedule-overview-split span { display:block; color:var(--text-secondary); font-size:12px; }
.schedule-overview-total strong { display:block; margin-top:5px; color:var(--text); font-size:31px; font-weight:650; font-variant-numeric:tabular-nums; }
.schedule-overview-split { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; padding:17px 0; border-bottom:1px solid var(--schedule-line); }
.schedule-overview-split strong { display:block; margin-top:6px; color:var(--text); font-size:20px; font-weight:650; font-variant-numeric:tabular-nums; }
.schedule-overview-today { padding:19px 0 17px; border-bottom:1px solid var(--schedule-line); }
.schedule-overview-today h3 { margin:0; color:var(--text-secondary); font-size:12px; font-weight:600; }
.schedule-overview-today>strong { display:block; margin-top:7px; color:var(--accent-ink); font-size:27px; font-weight:650; font-variant-numeric:tabular-nums; }
.schedule-overview-today p { margin:4px 0 0; color:var(--text-secondary); font-size:11px; line-height:1.6; }
.schedule-overview-note { display:flex; align-items:flex-start; gap:8px; margin:17px 0 0; color:var(--muted); font-size:11px; line-height:1.6; }
.schedule-overview-note svg { flex:none; margin-top:1px; }
.schedule-editor-section { display:flex; align-items:center; gap:8px; margin:6px 0 14px; color:var(--accent-ink); }
.schedule-editor-section h3 { margin:0; color:var(--text); font-size:14px; font-weight:650; }
.schedule-editor-section:not(:first-child) { padding-top:18px; border-top:1px solid var(--border); }
.schedule-plan-preview { margin:0 0 10px; overflow-wrap:anywhere; }
.schedule-editor-advanced { margin:16px 0; border:1px solid var(--border); border-radius:8px; background:var(--surface); }
.schedule-editor-advanced summary { display:flex; align-items:center; gap:8px; min-height:44px; padding:10px 13px; color:var(--text-secondary); cursor:pointer; font-size:13px; font-weight:600; list-style:none; }
.schedule-editor-advanced summary::-webkit-details-marker { display:none; }
.schedule-editor-advanced summary svg:last-child { margin-left:auto; transition:transform .2s; }
.schedule-editor-advanced[open] summary svg:last-child { transform:rotate(180deg); }
.schedule-editor-advanced>.form-grid { padding:10px 13px 15px; border-top:1px solid var(--border); }
.schedule-enabled { display:inline-flex; margin:0 0 8px; }
@media(max-width:1100px) { .schedule-layout { grid-template-columns:minmax(0,1fr); gap:22px; }.schedule-overview { display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); align-items:start; gap:0 20px; grid-row:1; padding:0 0 18px; border-left:0; border-bottom:1px solid var(--border); }.schedule-overview-head,.schedule-overview-scope,.schedule-overview-note { grid-column:1/-1; }.schedule-overview-scope { margin-bottom:12px; }.schedule-overview-total,.schedule-overview-split,.schedule-overview-today { padding:9px 0; border:0; }.schedule-overview-note { margin-top:8px; } }
@media(max-width:700px) { .schedule-heading { align-items:flex-start; flex-wrap:wrap; }.schedule-heading p { line-height:1.5; }.schedule-layout { padding-top:18px; }.schedule-toolbar { align-items:stretch; flex-direction:column; }.schedule-filters { width:100%; }.schedule-search { width:auto; flex:1; }.schedule-overview { grid-template-columns:repeat(2,minmax(0,1fr)); column-gap:12px; }.schedule-overview-today { grid-column:1/-1; }.schedule-item { padding:14px 14px 10px; }.schedule-item-top { align-items:flex-start; flex-direction:column; }.schedule-primary-actions { justify-content:flex-start; padding-left:48px; }.schedule-item-body { grid-template-columns:repeat(2,minmax(0,1fr)); margin-left:0; }.schedule-cadence { grid-column:1/-1; }.schedule-item-foot { margin-left:0; }.schedule-secondary-actions .text-button { min-height:34px; } }
@media(max-width:420px) { .schedule-heading { gap:12px; }.schedule-create { width:100%; justify-content:center; }.schedule-overview-total strong { font-size:26px; }.schedule-item-body { gap:12px 8px; }.schedule-primary-actions { padding-left:0; }.schedule-primary-actions .button { flex:1; justify-content:center; }.schedule-primary-actions { width:100%; } }
@media(prefers-reduced-motion:reduce) { .schedule-editor-advanced summary svg:last-child { transition:none; } }
</style>
