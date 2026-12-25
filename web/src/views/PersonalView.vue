<script setup lang="ts">
// 个人记忆显式保存与遗忘，展示偏好仅保存在本浏览器。
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import EmptyState from '../components/EmptyState.vue'
import PageState from '../components/PageState.vue'
import Pagination from '../components/Pagination.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import { api, apiPage, report } from '../lib/api'
import { state, toast } from '../lib/state'
import { roleLabel } from '../lib/roleLabels'
import { formatDate } from '../lib/types'
import { browserPreferences, saveBrowserPreferences } from '../lib/preferences'
import type { Preferences } from '../lib/preferences'
import type { Json } from '../lib/types'
const route=useRoute(),router=useRouter()
const tab=ref(String(route.query.tab||'memory')),memories=ref<Json[]>([]),notifications=ref<Json[]>([]),usage=ref<any>(),memoryForm=ref<Json>(),tags=ref(''),saving=ref(false),query=ref('')
const preferences=ref<Preferences>({...browserPreferences})
type PersonalList='memory'|'notifications'|'usage'
const pages=ref<Record<PersonalList,{page:number;pageSize:number;total:number}>>({memory:{page:1,pageSize:20,total:0},notifications:{page:1,pageSize:20,total:0},usage:{page:1,pageSize:20,total:0}})
const busy=ref<Record<string,boolean>>({}),errors=ref<Record<string,string>>({})
const loading=computed(()=>busy.value[tab.value]||false),error=computed(()=>errors.value[tab.value]||'')
const generations:Record<PersonalList,number>={memory:0,notifications:0,usage:0}
let searchTimer:ReturnType<typeof setTimeout>|undefined
// 三个主列表各自分页和隔离请求；用量仍保留全部适用额度，只分页usage明细。
async function loadList(kind: PersonalList) { const current = ++generations[kind], paging = pages.value[kind]; busy.value[kind] = true; errors.value[kind] = ''; try {
    if (kind === 'usage') {
        const result = await api<Json>(`/me/usage?${new URLSearchParams({ page: String(paging.page), pageSize: String(paging.pageSize) })}`);
        if (current !== generations[kind])
            return;
        usage.value = result;
        Object.assign(paging, result.usagePagination);
    }
    else {
        const result = await apiPage<Json>(kind === 'memory' ? '/memories' : '/notifications', { page: paging.page, pageSize: paging.pageSize, ...(kind === 'memory' ? { q: query.value } : {}) });
        if (current !== generations[kind])
            return;
        if (kind === 'memory')
            memories.value = result.items;
        else
            notifications.value = result.items;
        Object.assign(paging, { page: result.page, pageSize: result.pageSize, total: result.total });
    }
    if (paging.total === 0)
        paging.page = 1;
    else if (paging.page > Math.ceil(paging.total / paging.pageSize)) {
        paging.page = Math.ceil(paging.total / paging.pageSize);
        await loadList(kind);
    }
}
catch (cause) {
    if (current === generations[kind]) {
        errors.value[kind] = (cause as Error).message;
        report(cause);
    }
}
finally {
    if (current === generations[kind])
        busy.value[kind] = false;
} }
// 刷新页面所需数据，并保留原有业务与候选目录语义。
async function load() { clearTimeout(searchTimer); await Promise.all([loadList('memory'), loadList('notifications'), loadList('usage')]); }
// 按新页码请求服务端列表，不对本地数组截取。
function changePage(kind: PersonalList, value: number) { pages.value[kind].page = value; void loadList(kind); }
// 调整每页数量时返回第一页，并重新请求服务端。
function changePageSize(kind: PersonalList, value: number) { pages.value[kind].pageSize = value; pages.value[kind].page = 1; void loadList(kind); }
// 根据当前列表重试失败请求，保持其他标签的数据独立。
function retry() { if (tab.value in pages.value)
    void loadList(tab.value as PersonalList); }
// 搜索仅影响记忆页；切换标签会将目标列表回到第一页，偏好不触发业务请求。
watch(query,()=>{pages.value.memory.page=1;++generations.memory;clearTimeout(searchTimer);searchTimer=setTimeout(()=>void loadList('memory'),250)},{flush:'sync'})
watch(tab,value=>{if(value in pages.value){pages.value[value as PersonalList].page=1;if(value==='memory')clearTimeout(searchTimer);void loadList(value as PersonalList)}},{flush:'sync'})
onBeforeUnmount(()=>{for(const kind of Object.keys(generations) as PersonalList[])++generations[kind];clearTimeout(searchTimer)})
onMounted(load)
function edit(item?:Json){memoryForm.value=item?JSON.parse(JSON.stringify(item)):{content:'',tags:[]};tags.value=item?.tags?.join(', ')||''}
async function save(){saving.value=true;try{const item=memoryForm.value!;await api(item.id?`/memories/${item.id}`:'/memories',item.id?'PUT':'POST',{content:item.content,tags:tags.value.split(',').map(value=>value.trim()).filter(Boolean)});toast('个人记忆已保存');memoryForm.value=undefined;await load()}catch(cause){report(cause)}finally{saving.value=false}}
async function forget(item:Json){try{await api(`/memories/${item.id}`,'DELETE');toast('遗忘请求已完成，后续清理由服务端处理');await load()}catch(cause){report(cause)}}
// 偏好显式保存到本浏览器，不参与权限判断或功能开关。
function savePreferences(){try{saveBrowserPreferences(preferences.value);toast('本浏览器偏好已保存')}catch(cause){report(cause)}}
const usageRows=computed<Json[]>(()=>usage.value?.usage||[])
const quotaRows=computed<Json[]>(()=>usage.value?.quotas||[])
// 进度同时显示实际值；超限告警和未知Token保留不会被100%图形上限掩盖。
function progress(item:Json,used:string,max:string){const limit=Number(item[max]);return item[max]==null?0:limit===0?Number(item.consumed?.[used]||0)>0?100:0:Math.min(100,Number(item.consumed?.[used]||0)/limit*100)}
</script>
<template><div class="personal-heading"><div><span class="eyebrow">YOUR PERSONAL SPACE</span><h1>个人中心</h1></div><button class="button" @click="load"><Icon name="RefreshCw" />刷新</button></div><div class="personal-workspace"><aside class="personal-sidebar"><div class="profile-banner"><span class="profile-avatar">{{ state.actor?.displayName.slice(-2) }}</span><div><h2>{{ state.actor?.displayName }}</h2><p>{{ state.actor?.userId }}<span>·</span>{{ state.actor?.roles.map(role => roleLabel(role, state.actor?.roleNames)).join(' / ') }}</p><div class="button-row"><span v-for="org in state.actor?.orgIds" :key="org" class="badge">{{ org }}</span></div></div><div class="profile-note"><Icon name="ShieldCheck" /><span>身份和密码由 IAM 管理<br>个人资料不会自动共享给组织</span></div></div><nav class="personal-nav" aria-label="个人中心分区"><button :class="{active:tab==='memory'}" :aria-current="tab==='memory'?'page':undefined" @click="tab='memory'"><Icon name="Brain" :size="18" />个人长期记忆 <span>{{ pages.memory.total }}</span></button><button :class="{active:tab==='notifications'}" :aria-current="tab==='notifications'?'page':undefined" @click="tab='notifications'"><Icon name="Bell" :size="18" />站内通知 <span>{{ pages.notifications.total }}</span></button><button :class="{active:tab==='usage'}" :aria-current="tab==='usage'?'page':undefined" @click="tab='usage'"><Icon name="Gauge" :size="18" />个人用量</button><button :class="{active:tab==='preferences'}" :aria-current="tab==='preferences'?'page':undefined" @click="tab='preferences'"><Icon name="Settings2" :size="18" />工作偏好</button><button @click="router.push('/workbench')"><Icon name="History" :size="18" />会话历史<Icon name="ArrowUpRight" :size="14" /></button></nav></aside><section class="panel personal-content"><header class="personal-section-heading"><div><span class="eyebrow">{{ tab==='memory'?'MY MEMORY':tab==='notifications'?'INBOX':tab==='usage'?'MY USAGE':'PREFERENCES' }}</span><h2>{{ tab==='memory'?'个人长期记忆':tab==='notifications'?'站内通知':tab==='usage'?'个人用量':'工作偏好' }}</h2><p>{{ tab==='memory'?'由你选择保存，随时查看、更正与遗忘':tab==='notifications'?'在这里查看计划与运行的通知':tab==='usage'?'查看本人调用明细与适用额度':'为当前浏览器设置你的工作环境' }}</p></div><Icon :name="tab==='memory'?'Brain':tab==='notifications'?'Bell':tab==='usage'?'Gauge':'Settings2'" :size="24" /></header><div v-if="tab==='memory'" class="toolbar"><div class="search-input"><Icon name="Search" :size="16" /><input v-model="query" aria-label="搜索个人记忆或标签" placeholder="搜索记忆或标签"></div><div class="toolbar-spacer"></div><button class="button primary small" @click="edit()"><Icon name="Plus" :size="15" />显式保存记忆</button></div><PageState :loading="loading" :error="error" @retry="retry"><div v-if="tab==='memory'"><div class="notice-box inset"><Icon name="Brain" /><p>只保存你明确选择的个人长期记忆，可查看、更正或遗忘；组织知识在知识中心管理。</p></div><EmptyState v-if="!memories.length" :title="loading?'正在加载个人记忆':'还没有个人记忆'" description="保存长期有效的偏好、事实或经验，随时更正与遗忘。" icon="Brain" /><div v-else class="memory-grid"><article v-for="item in memories" :key="item.id" class="memory-card"><div><Icon name="Brain" :size="19" /><small>{{ formatDate(item.updatedAt || item.createdAt) }}</small></div><p>{{ item.content }}</p><div class="memory-tags"><span v-for="tag in item.tags" :key="tag">{{ tag }}</span></div><footer><button class="text-button" @click="edit(item)"><Icon name="Pencil" :size="14" />更正</button><ConfirmAction label="遗忘" message="遗忘这条记忆？服务端清空正文与结构化内容，保留必要审计墓碑。" @confirm="forget(item)" /></footer></article></div><Pagination :page="pages.memory.page" :page-size="pages.memory.pageSize" :total="pages.memory.total" :loading="busy.memory" @update:page="changePage('memory',$event)" @update:page-size="changePageSize('memory',$event)" /></div><div v-if="tab==='notifications'" class="panel-content"><EmptyState v-if="!notifications.length" title="目前没有站内通知" description="计划触发、运行完成与异常通知将在这里展示。" icon="Bell" /><article v-for="item in notifications" :key="item.id" class="notification-card"><span class="notification-icon"><Icon :name="item.type?.includes('FAILED')?'CircleAlert':'Bell'" /></span><div><h3>{{ item.title || item.type || '任务通知' }}</h3><p>{{ item.message || item.content }}</p><small>{{ formatDate(item.createdAt) }}</small><button v-if="item.runId" class="text-button" @click="router.push({path:'/workbench',query:{run:item.runId}})">查看运行<Icon name="ArrowUpRight" :size="14" /></button></div></article><Pagination :page="pages.notifications.page" :page-size="pages.notifications.pageSize" :total="pages.notifications.total" :loading="busy.notifications" @update:page="changePage('notifications',$event)" @update:page-size="changePageSize('notifications',$event)" /></div><div v-if="tab==='usage'" class="panel-content"><div class="notice-box"><Icon name="Gauge" /><p>仅展示本人适用的用户、组织和全局规则；管理员个人页遵守相同范围。组织及全局额度显示共享总消耗，不提供其他成员调用明细。账期统一 UTC。</p></div><h3 class="mb">适用额度与用量进度</h3><EmptyState v-if="!quotaRows.length" title="本人暂无已启用的适用额度规则" description="未配置规则不形成额外限制；实际准入由服务端判断。" /><div class="quota-progress-grid"><article v-for="item in quotaRows" :key="item.id" class="quota-progress-card"><header><strong>{{ item.subjectType==='USER'?'本人额度':item.subjectType==='ORG'?'组织共享额度':'全局共享额度' }}</strong><span class="badge">{{ item.enforcement==='WARN'?'仅告警':'硬限制' }}</span></header><p>{{ item.subjectId||'全平台' }}<template v-if="item.subjectType==='ORG'"> · {{ item.orgScope==='SUBTREE'?'包含下级组织':'仅本级' }}</template> · {{ item.period }}</p><p class="hint">{{ item.modelId||'全部模型' }} / {{ item.capability||'全部能力' }}</p><small>UTC 账期：{{ item.periodStart||'累计起点' }} 至 {{ item.periodEnd||'无截止' }}（结束不含）</small><div v-for="[used,max,label] in [['calls','maxCalls','调用'],['concurrent','maxConcurrent','并发'],['tokens','maxTokens','Token（含未知保留）']]" :key="used" class="quota-progress-row"><div><span>{{ label }}</span><strong>{{ item.consumed?.[used!]??0 }} / {{ item[max!]==null?'不限':item[max!] }}</strong></div><progress v-if="item[max!]!=null" :value="progress(item,used!,max!)" max="100" :aria-label="label" /></div><small v-if="item.consumed?.unknownCalls">{{ item.consumed.unknownCalls }} 次用量未知，保留 Token 等待核对。</small></article></div><h3 class="mb">本人调用明细</h3><EmptyState v-if="!usageRows.length" title="暂无本人用量记录" icon="ChartNoAxesCombined" /><div v-else class="table-wrap"><table><thead><tr><th>运行</th><th>模型</th><th>已知 / 保留 Token</th><th>状态</th><th>时间 UTC</th></tr></thead><tbody><tr v-for="item in usageRows" :key="item.id"><td>{{ item.runId }}</td><td>{{ item.modelId }}</td><td>{{ item.totalTokens>=0?item.totalTokens:'未知' }} / {{ item.reservedTokens||0 }}</td><td>{{ item.status }}</td><td>{{ item.startedAt }}</td></tr></tbody></table></div><Pagination :page="pages.usage.page" :page-size="pages.usage.pageSize" :total="pages.usage.total" :loading="busy.usage" @update:page="changePage('usage',$event)" @update:page-size="changePageSize('usage',$event)" /></div><div v-if="tab==='preferences'" class="panel-content preferences-form"><h3>本浏览器偏好</h3><p class="text-muted">设置仅保存在当前浏览器，不承诺跨设备同步，不改变企业权限或服务端功能。</p><label class="field"><span>界面主题</span><UiSelect v-model="preferences.theme"><option value="system">跟随系统</option><option value="light">浅色</option><option value="dark">深色</option></UiSelect></label><div class="form-grid"><label class="field"><span>主色</span><input v-model="preferences.primaryColor" type="color"></label><label class="field"><span>辅助色</span><input v-model="preferences.secondaryColor" type="color"></label></div><label class="field"><span>信息密度</span><UiSelect v-model="preferences.density"><option value="comfortable">舒适</option><option value="compact">紧凑</option></UiSelect></label><label class="check-chip"><input v-model="preferences.focus" type="checkbox">专注视图（收起侧栏与页脚，顶部可退出）</label><button class="button primary" @click="savePreferences"><Icon name="Save" />保存偏好</button></div></PageState></section></div><Modal v-if="memoryForm" :title="memoryForm.id?'更正个人记忆':'显式保存个人记忆'" @close="memoryForm=undefined"><form @submit.prevent="save"><label class="field"><span>记忆内容</span><textarea v-model="memoryForm.content" rows="7" required></textarea></label><label class="field"><span>标签（逗号分隔）</span><input v-model="tags" placeholder="工作偏好, 业务经验"></label><div class="editor-actions"><button class="button" type="button" @click="memoryForm=undefined">取消</button><button class="button primary" :disabled="saving">保存记忆</button></div></form></Modal></template>

<style scoped>
/* 共享额度卡只展示聚合数值，进度条保留原始计数及超限文本。 */
.quota-progress-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(270px,1fr));gap:15px;margin:20px 0 28px}.quota-progress-card{border:1px solid var(--border,#e2e8f0);border-radius:10px;padding:18px;background:var(--surface,#fff)}.quota-progress-card header,.quota-progress-row>div{display:flex;justify-content:space-between;gap:12px}.quota-progress-card p,.quota-progress-card small{font-size:11px;overflow-wrap:anywhere}.quota-progress-row{margin-top:16px}.quota-progress-row>div{font-size:11px;margin-bottom:5px}.quota-progress-row progress{width:100%;height:7px;accent-color:var(--preference-primary,#2563eb)}

.personal-heading{display:flex;justify-content:space-between;align-items:center;gap:20px;margin-bottom:24px}.personal-heading .eyebrow{font-size:10px;letter-spacing:1.6px;color:var(--accent-ink)}.personal-heading h1{margin-top:4px}.personal-workspace{display:grid;grid-template-columns:265px minmax(0,1fr);gap:24px;align-items:start}.personal-sidebar{min-width:0}.profile-banner{display:flex;flex-direction:column;align-items:flex-start;gap:18px;padding:26px 22px;margin:0;border:1px solid var(--border);border-radius:14px 14px 0 0;box-shadow:none}.profile-avatar{background:var(--accent-soft);color:var(--accent-ink);border:1px solid var(--border);border-radius:18px;width:68px;height:68px;font-size:22px;box-shadow:none;flex:none}.profile-banner>div{min-width:0;width:100%}.profile-banner h2{font-size:22px;overflow-wrap:anywhere}.profile-banner p{display:flex;flex-wrap:wrap;gap:7px;margin:7px 0 12px;font-size:12px;overflow-wrap:anywhere}.profile-banner .button-row{flex-wrap:wrap;gap:6px}.profile-note{display:flex;align-items:flex-start;gap:8px;line-height:1.8;border-top:1px solid var(--border);padding-top:16px;margin:0;font-size:11px}.profile-note>svg{color:var(--accent-ink);flex:none}.personal-nav{display:grid;gap:5px;padding:12px;background:var(--surface);border:1px solid var(--border);border-top:0;border-radius:0 0 14px 14px}.personal-nav button{display:flex;align-items:center;gap:11px;min-height:46px;padding:11px 12px;text-align:left;background:transparent;color:var(--text-secondary);font-size:13px;border-radius:8px}.personal-nav button span{margin-left:auto;font-size:11px;color:var(--muted);background:var(--soft);padding:2px 6px;border-radius:5px}.personal-nav button.active{background:var(--primary-soft);color:var(--primary-ink);font-weight:600}.personal-nav button:hover{background:var(--soft)}.personal-nav button.active:hover{background:var(--primary-soft)}.personal-nav button:last-child{border-top:1px solid var(--border);border-radius:0;margin-top:6px;padding-top:15px}.personal-nav button:last-child>svg:last-child{margin-left:auto}.personal-content{min-width:0;overflow:hidden}.personal-section-heading{padding:26px;display:flex;justify-content:space-between;align-items:center;gap:18px;border-bottom:1px solid var(--border)}.personal-section-heading .eyebrow{font-size:9px;letter-spacing:1.6px;color:var(--accent-ink)}.personal-section-heading h2{font-size:23px;margin-top:4px}.personal-section-heading p{font-size:12px;color:var(--muted);line-height:1.7;margin-top:6px}.personal-section-heading>svg{color:var(--accent-ink);flex:none}.personal-content .toolbar{flex-wrap:wrap}.personal-content .toolbar .search-input{flex:1;min-width:150px}.personal-content .memory-grid{grid-template-columns:repeat(2,minmax(0,1fr));gap:16px}.personal-content .memory-card{min-width:0;overflow-wrap:anywhere;border-top:3px solid var(--border);box-shadow:none}.personal-content .memory-card p{min-height:80px;line-height:1.8}.personal-content .memory-tags{flex-wrap:wrap}.personal-content .notification-card{border:0;border-bottom:1px solid var(--border);border-radius:0;background:transparent;padding:20px 0;overflow-wrap:anywhere}.notification-icon{background:var(--accent-soft);color:var(--accent-ink);flex:none}.personal-content .table-wrap{max-width:100%;overflow-x:auto}.personal-content table{min-width:640px}.preferences-form{max-width:680px;line-height:1.8}.preferences-form>p{margin:8px 0 24px;font-size:12px}.preferences-form .field{margin-bottom:20px}.quota-progress-grid{grid-template-columns:repeat(auto-fit,minmax(min(270px,100%),1fr))}.quota-progress-card header{flex-wrap:wrap}
@media(max-width:1100px){.personal-workspace{grid-template-columns:220px minmax(0,1fr);gap:18px}.profile-banner{padding:22px 18px}.personal-content .memory-grid{grid-template-columns:minmax(0,1fr)}}@media(max-width:760px){.personal-workspace{grid-template-columns:minmax(0,1fr);gap:18px}.profile-banner{flex-direction:row;flex-wrap:wrap;gap:14px;padding:20px}.profile-banner>div:not(.profile-note){flex:1;width:auto;min-width:170px}.profile-banner .profile-note{width:100%;display:flex;flex-basis:100%}.profile-avatar{width:56px;height:56px;font-size:18px}.profile-banner h2{font-size:20px}.personal-nav{grid-template-columns:repeat(2,minmax(0,1fr));gap:4px;padding:10px}.personal-nav button{min-height:44px;font-size:12px;padding:9px;gap:7px}.personal-nav button:last-child{grid-column:1/-1;margin-top:4px}.personal-section-heading{padding:20px}.personal-section-heading h2{font-size:21px}.personal-content .toolbar .search-input{min-width:0;flex-basis:100%}.personal-heading h1{font-size:24px}}

</style>
