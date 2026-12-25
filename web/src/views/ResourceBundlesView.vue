<script setup lang="ts">
// 资源包只保存已有资源标识；成员与授权的有效性由服务端按当前权限计算。
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import EmptyState from '../components/EmptyState.vue'
import PageState from '../components/PageState.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import Pagination from '../components/Pagination.vue'
import ResourceBinding from '../components/ResourceBinding.vue'
import PersonPicker from '../components/PersonPicker.vue'
import OrganizationPicker from '../components/OrganizationPicker.vue'
import {api, apiPage, report} from '../lib/api'
import {lookupOrganizations} from '../lib/organizations'
import {capable, state, toast} from '../lib/state'
import {readPageState, writePageState} from '../lib/pageState'
import {type NavigationResponse, refreshAuthorization} from '../lib/navigation'
import type {Json, Organization, Person, PlatformRole, Resource} from '../lib/types'
import {actionLabels, can, formatDate, typeLabel} from '../lib/types'

interface Bundle extends Json {
  id?: string;
  name: string;
  description: string;
  resourceIds: string[];
  menuIds?: string[];
  unavailableResourceIds?: string[];
  cleanedResources?: { id: string; name: string; type: string }[];
  recordVersion?: number;
  updatedAt?: string
}

const resourceStatusLabels: Record<string, string> = {
  PUBLISHED: '已发布',
  DRAFT: '草稿',
  DISABLED: '已停用',
  CLEANED: '已清理'
}
const router=useRouter(),route=useRoute(),pageOwner=state.actor?.userId||'',pagePath=route.path
const bundles = ref<Bundle[]>([]), resources = ref<Resource[]>([]), organizationNames = ref<Record<string, string>>({}),
    personNames = ref<Record<string, string>>({})
const roleNames=ref<Record<string,string>>({})
const menuCatalog=ref<NavigationResponse>({catalog:[],menuIds:[]}),menuError=ref('')
const grants=ref<Json[]>([]),selectedId=ref(''),selectedBundle=ref<Bundle>(),loading=ref(false),error=ref(''),saving=ref(false)
const bundlePage=ref(1),bundlePageSize=ref(12),bundleTotal=ref(0)
const bundleQuery=ref(''),bundleSearch=ref('')
// 只保留本人查询条件；返回后仍从服务端重新读取有权管理的包。
const remembered=readPageState<{query:string;page:number;pageSize:number}>(pageOwner,pagePath)
bundleQuery.value=remembered.query||'';bundleSearch.value=bundleQuery.value.trim()
bundlePage.value=remembered.page||1;bundlePageSize.value=remembered.pageSize||12
const grantPage=ref(1),grantPageSize=ref(20),grantTotal=ref(0),grantsLoading=ref(false),grantsError=ref('')
const detailLoading=ref(false),detailError=ref('')
const form=ref<Bundle>(),grantForm=ref<Json>()
const grantPerson = ref<Person>()
const grantOrgIds = ref<string[]>([])
let bundleLoadVersion=0,detailLoadVersion=0,grantLoadVersion=0,disposed=false
let searchTimer:ReturnType<typeof setTimeout>|undefined
watch([bundleQuery,bundlePage,bundlePageSize],()=>writePageState(pageOwner,pagePath,{query:bundleQuery.value,page:bundlePage.value,pageSize:bundlePageSize.value}))
// 输入变化立即废弃迟到列表，防抖后从第一页搜索，不在当前页做本地过滤。
watch(bundleQuery,()=>{clearTimeout(searchTimer);bundleLoadVersion++;loading.value=true;searchTimer=setTimeout(()=>{bundleSearch.value=bundleQuery.value.trim();bundlePage.value=1;selectedId.value='';selectedBundle.value=undefined;detailLoadVersion++;grantLoadVersion++;grants.value=[];grantTotal.value=0;void loadBundles()},250)})
// 固定菜单枚举只提供显示元数据，菜单管理资格仍由现有服务端规则决定。
const menuOptions=computed(()=>menuCatalog.value.catalog.map(item=>({id:item.id,name:item.label,description:item.groupLabel,icon:item.icon})))
const menuResources=computed<Resource[]>(()=>menuOptions.value.map(item=>({...item,type:'MENU',status:'PUBLISHED',publishedVersion:0,ownerOrgId:'',config:{},bindings:[],actions:[]})))
const bundleMenus=computed(()=>{const catalog=new Map(menuCatalog.value.catalog.map(item=>[item.id,item]));return (selectedBundle.value?.menuIds||[]).map(id=>({id,label:catalog.get(id)?.label||`未知或不可见菜单 · ${id}`}))})
const canGrant = computed(() => capable('AUTHORIZATION_ASSIGN') && !detailLoading.value && !detailError.value && grantActions.value.length > 0)
const selectedMembers=computed(()=>selectedBundle.value?.resourceIds||[])

// 只排除服务端确认已删除的成员，未加载或无权查看的有效资源仍参与权限校验。
function effectiveResourceIds(bundle?: Bundle) {
  const cleaned = new Set(bundle?.unavailableResourceIds || []);
  return (bundle?.resourceIds || []).filter(id => !cleaned.has(id))
}

const effectiveMembers = computed(() => effectiveResourceIds(selectedBundle.value))
const cleanedMemberCount = computed(() => selectedMembers.value.length - effectiveMembers.value.length)
const bundleResourceRows = computed(() => selectedMembers.value.map(id => {
  const cleaned = selectedBundle.value?.unavailableResourceIds?.includes(id) || false
  const historical = selectedBundle.value?.cleanedResources?.find(item => item.id === id)
  const item = resources.value.find(resource => resource.id === id)
  return {
    id,
    name: cleaned ? historical?.name || id : item?.name || `当前不可见资源 · ${id}`,
    type: cleaned ? typeLabel(historical?.type || '') : item ? typeLabel(item.type) : '资源不可见',
    status: cleaned ? 'CLEANED' : item?.status,
    available: !cleaned && !!item,
    cleaned
  }
}))
// 清理后只剩菜单时仅有 USE；有效功能资源继续取全成员权限交集。
const grantActions = computed(() => {
  const bundle = selectedBundle.value;
  if (!bundle) return [];
  const ids = effectiveResourceIds(bundle);
  const members = resources.value.filter(item => ids.includes(item.id));
  if (!ids.length && bundle.menuIds?.length) return ['USE'];
  return members.length === ids.length && members.length && members.every(item => can(item, 'ASSIGN')) ? Object.keys(actionLabels).filter(action => members.every(item => can(item, action))) : []
})
const grantGuidance = computed(() => {
  if (!effectiveMembers.value.length) return bundleMenus.value.length ? '纯菜单资源包使用 USE 授权，表示菜单访问。' : '此资源包暂无有效内容，请先添加资源或菜单。'
  if (effectiveMembers.value.some(id => !resources.value.some(item => item.id === id))) return '部分有效资源当前不可见或尚未加载，暂不能分配，请刷新或检查权限。'
  return grantActions.value.length ? '可分配操作取你对包内所有有效功能资源的权限交集。' : '你尚未具备包内全部有效功能资源的分配权限。'
})
const subjectLabel = (item: Json) => item.subjectType === 'ORG' ? organizationNames.value[item.subjectId] || item.subjectId : personNames.value[item.subjectId] || item.subjectId
function audienceRows(bundle?:Bundle){const rows=new Map<string,Json>();for(const source of bundle?.audiences||[]){const key=`${source.type}:${source.id}`;const row=rows.get(key)||{...source,actions:[]};if(!row.actions.includes(source.action))row.actions.push(source.action);rows.set(key,row)}return [...rows.values()]}
const audienceLabel=(item:Json)=>item.type==='API_KEY_BUNDLE'?`API Key · ${item.id}`:item.type==='ROLE_BUNDLE'?`角色 · ${roleNames.value[item.roleId]||item.roleId}`:'直接资源包分配'
async function loadMenuCatalog(){try{menuCatalog.value=await api<NavigationResponse>('/navigation');menuError.value=''}catch(cause){menuError.value=(cause as Error).message;report(cause)}}
// 分页候选和已选资源按 ID 合并；操作列表使用后端最新值，不把不同请求的权限相加。
function mergeResources(items:Resource[]){
  const cache=new Map(resources.value.map(item=>[item.id,item]))
  for(const item of items)cache.set(item.id,{...cache.get(item.id),...item})
  resources.value=[...cache.values()]
}
// 只回显当前包及编辑草稿中的精确 ID，不为选择器拉取全量目录；不可见旧 ID 仍留在绑定中。
async function loadMemberResources(ids:string[]){
  const requested=[...new Set(ids)]
  if(!requested.length)return
  const params=new URLSearchParams({ids:requested.join(','),actions:'ASSIGN,USE,VIEW,EDIT,PUBLISH'})
  const items=await api<Resource[]>(`/resources?${params}`)
  if(disposed)return
  resources.value=resources.value.filter(item=>!requested.includes(item.id))
  mergeResources(items)
}
// 列表换页保留独立详情缓存；当前页再次出现同 ID 时才用最新列表对象更新详情。
async function loadSelectedBundle(id=selectedId.value){
  const request=++detailLoadVersion
  detailError.value=''
  if(!id){selectedBundle.value=undefined;detailLoading.value=false;return}
  const item=bundles.value.find(bundle=>bundle.id===id)||(selectedBundle.value?.id===id?selectedBundle.value:undefined)
  if(!item){detailLoading.value=false;return}
  detailLoading.value=true
  try{
    selectedBundle.value=item
    await loadMemberResources(item.resourceIds)
    const isCurrent = () => !disposed && request === detailLoadVersion && id === selectedId.value
    if (!isCurrent()) return
    const audiences = audienceRows(item)
    await Promise.all([loadPersonNames(audiences.filter(row => row.subjectType === 'USER').map(row => row.subjectId), isCurrent), loadOrganizationNames(audiences.filter(row => row.subjectType === 'ORG').map(row => row.subjectId), isCurrent)])
  }catch(cause){
    if(request===detailLoadVersion&&id===selectedId.value){detailError.value=(cause as Error).message;report(cause)}
  }finally{if(request===detailLoadVersion)detailLoading.value=false}
}
// 服务端负责计数与分页；删除末页后按真实总数回退，避免留下空白尾页。
async function loadBundles(){
  const request=++bundleLoadVersion
  loading.value=true;error.value=''
  try{
    const result=await apiPage<Bundle>('/resource-bundles',{page:bundlePage.value,pageSize:bundlePageSize.value,q:bundleSearch.value})
    if(request!==bundleLoadVersion)return
    bundleTotal.value=result.total
    const lastPage=Math.max(1,Math.ceil(result.total/bundlePageSize.value))
    if(bundlePage.value>lastPage){bundlePage.value=lastPage;await loadBundles();return}
    bundles.value=result.items
    if(!selectedId.value)await selectBundle(bundles.value[0]?.id||'')
    else await loadSelectedBundle()
  }catch(cause){
    if(request===bundleLoadVersion){error.value=(cause as Error).message;report(cause)}
  }finally{if(request===bundleLoadVersion)loading.value=false}
}

// 名称仅按当前授权页、所选资源包与编辑弹窗引用的 ID 回显。
async function load() {
  await Promise.all([loadBundles(), loadMenuCatalog(), (async () => {
    try {
      if (state.actor?.platformAdmin) {
        const roles = await api<PlatformRole[]>('/roles');
        if (!disposed) roleNames.value = Object.fromEntries(roles.map(role => [role.id, role.name]))
      }
    } catch (cause) {
      if (!disposed) report(cause)
    }
  })()])
}

async function loadPersonNames(ids: string[], isCurrent: () => boolean = () => !disposed) {
  const unique = [...new Set(ids)];
  for (let offset = 0; offset < unique.length; offset += 100) {
    const people = await api<Person[]>(`/identity/users/lookup?${new URLSearchParams({ids: unique.slice(offset, offset + 100).join(',')})}`);
    if (!isCurrent()) return;
    personNames.value = {...personNames.value, ...Object.fromEntries(people.map(person => [person.id, person.name]))}
  }
}

function rememberOrganizations(items: Organization[]) {
  organizationNames.value = {...organizationNames.value, ...Object.fromEntries(items.map(item => [item.id, item.name]))}
}

async function loadOrganizationNames(ids: string[], isCurrent: () => boolean) {
  const items = await lookupOrganizations(ids);
  if (isCurrent()) rememberOrganizations(items)
}
onMounted(load)
onBeforeUnmount(()=>{writePageState(pageOwner,pagePath,{query:bundleQuery.value,page:bundleQuery.value.trim()===bundleSearch.value?bundlePage.value:1,pageSize:bundlePageSize.value});clearTimeout(searchTimer);disposed=true;bundleLoadVersion++;detailLoadVersion++;grantLoadVersion++})
// 页大小变化统一回到第一页；页码更新只加载对应的列表。
function changeBundlePage(page:number){bundlePage.value=page;void loadBundles()}
function changeBundlePageSize(size:number){bundlePageSize.value=size;bundlePage.value=1;void loadBundles()}
function changeGrantPage(page:number){grantPage.value=page;void loadGrants()}
function changeGrantPageSize(size:number){grantPageSize.value=size;grantPage.value=1;void loadGrants()}
// 仅接受当前选中包的最新响应，避免慢请求覆盖切换后的授权列表。
async function loadGrants(bundleId=selectedId.value){
  const requestVersion=++grantLoadVersion
  grantsError.value=''
  if(!bundleId){grants.value=[];grantTotal.value=0;grantsLoading.value=false;return}
  grantsLoading.value=true
  try{
    const result=await apiPage<Json>('/resource-bundle-grants',{bundleId,page:grantPage.value,pageSize:grantPageSize.value})
    if(requestVersion!==grantLoadVersion||selectedId.value!==bundleId)return
    grantTotal.value=result.total
    const lastPage=Math.max(1,Math.ceil(result.total/grantPageSize.value))
    if(grantPage.value>lastPage){grantPage.value=lastPage;await loadGrants(bundleId);return}
    grants.value=result.items
    const isCurrent = () => !disposed && requestVersion === grantLoadVersion && selectedId.value === bundleId
    await Promise.all([loadPersonNames(result.items.filter(item => item.subjectType === 'USER').map(item => item.subjectId), isCurrent), loadOrganizationNames(result.items.filter(item => item.subjectType === 'ORG').map(item => item.subjectId), isCurrent)])
  }catch(cause){
    if(requestVersion===grantLoadVersion&&selectedId.value===bundleId){grants.value=[];grantsError.value=(cause as Error).message;report(cause)}
  }finally{if(requestVersion===grantLoadVersion)grantsLoading.value=false}
}
// 切换包立即淘汰旧详情和授权请求；列表翻页本身不会更换已选包或授权页码。
async function selectBundle(id:string){
  detailLoadVersion++;grantLoadVersion++
  selectedId.value=id;selectedBundle.value=bundles.value.find(item=>item.id===id)
  grants.value=[];grantTotal.value=0;grantPage.value=1
  await Promise.all([loadSelectedBundle(id),loadGrants(id)])
}

function edit(item?: Bundle) {
  form.value = item ? {...JSON.parse(JSON.stringify(item)), menuIds: [...(item.menuIds || [])]} : {
    name: '',
    description: '',
    resourceIds: [],
    menuIds: []
  };
  if (item) {
    const current = form.value, isCurrent = () => !disposed && form.value === current, audiences = audienceRows(item);
    void Promise.all([loadMemberResources(item.resourceIds), loadPersonNames(audiences.filter(row => row.subjectType === 'USER').map(row => row.subjectId), isCurrent), loadOrganizationNames(audiences.filter(row => row.subjectType === 'ORG').map(row => row.subjectId), isCurrent)]).catch(cause => {
      if (isCurrent()) report(cause)
    })
  }
}
async function save(){if(!form.value)return;saving.value=true;try{const current=form.value;const payload={name:current.name.trim(),description:current.description||'',resourceIds:[...new Set(current.resourceIds)],menuIds:[...new Set(current.menuIds||[])],...(current.id?{recordVersion:current.recordVersion}:{})};const saved=await api<Bundle>(current.id?`/resource-bundles/${current.id}`:'/resource-bundles',current.id?'PUT':'POST',payload);toast('资源包已保存');form.value=undefined;detailLoadVersion++;grantLoadVersion++;selectedId.value=saved.id||'';selectedBundle.value=saved;grantPage.value=1;grants.value=[];await Promise.all([loadBundles(),loadGrants()]);await refreshAuthorization()}catch(cause){report(cause)}finally{saving.value=false}}

function assign() {
  if (!selectedBundle.value?.id) return;
  grantOrgIds.value = [];
  grantPerson.value = undefined;
  grantForm.value = {
    bundleId: selectedBundle.value.id,
    subjectType: 'ORG',
    subjectId: '',
    orgScope: 'SELF',
    actions: grantActions.value.includes('USE') ? ['USE'] : grantActions.value.slice(0, 1)
  }
}

async function refreshSelectedAudience() {
  const id = selectedId.value, request = detailLoadVersion;
  if (!id) return;
  const rows = await api<Bundle[]>(`/resource-bundles?q=${encodeURIComponent(id)}`);
  const isCurrent = () => !disposed && selectedId.value === id && request === detailLoadVersion;
  if (isCurrent()) {
    const current = rows.find(item => item.id === id);
    if (current) {
      selectedBundle.value = current;
      bundles.value = bundles.value.map(item => item.id === id ? current : item);
      const audiences = audienceRows(current);
      await Promise.all([loadPersonNames(audiences.filter(row => row.subjectType === 'USER').map(row => row.subjectId), isCurrent), loadOrganizationNames(audiences.filter(row => row.subjectType === 'ORG').map(row => row.subjectId), isCurrent)])
    }
  }
}

async function saveGrant() {
  const current = grantForm.value;
  if (!current || saving.value || !current.actions.length || (current.subjectType === 'ORG' ? !grantOrgIds.value.length : !current.subjectId || grantPerson.value?.enabled !== true)) return;
  saving.value = true;
  try {
    if (current.subjectType === 'ORG') await api<{
      items: Json[];
      count: number
    }>('/resource-bundle-grants/batch', 'POST', {
      bundleId: current.bundleId,
      subjectType: 'ORG',
      subjectIds: [...grantOrgIds.value],
      orgScope: current.orgScope,
      actions: [...current.actions]
    }); else await api('/resource-bundle-grants', 'POST', current);
    toast('资源包授权已创建');
    grantForm.value = undefined;
    grantOrgIds.value = [];
    await Promise.all([loadGrants(), refreshSelectedAudience()]);
    await refreshAuthorization()
  } catch (cause) {
    report(cause)
  } finally {
    saving.value = false
  }
}
async function revoke(item:Json){try{await api(`/resource-bundle-grants/${item.id}`,'DELETE');toast('该资源包授权来源已撤销');if(item.bundleId===selectedId.value)await Promise.all([loadGrants(item.bundleId),refreshSelectedAudience()]);await refreshAuthorization()}catch(cause){report(cause)}}
async function removeBundle(item:Bundle){try{await api(`/resource-bundles/${item.id}`,'DELETE');toast('资源包已删除');if(selectedId.value===item.id){detailLoadVersion++;grantLoadVersion++;selectedId.value='';selectedBundle.value=undefined;grants.value=[];grantTotal.value=0}await loadBundles();await refreshAuthorization()}catch(cause){report(cause)}}
</script>
<template>
  <div class="bundle-page-heading">
    <div><span class="eyebrow">RESOURCE ACCESS</span><h1>资源包与分配</h1><p>将常用能力组合成资源包，统一管理成员与组织的访问权限</p></div>
    <div class="button-row">
      <button v-if="capable('AUTHORIZATION_ASSIGN')" class="button" @click="router.push('/organization')"><Icon name="Building2" :size="16" />组织授权</button>
      <button v-if="capable('BUNDLE_MANAGE')" class="button" :class="{ primary: !selectedBundle }" @click="edit()"><Icon name="Plus" :size="16" />新建资源包</button>
    </div>
  </div>

  <div class="bundle-layout">
    <aside class="panel bundle-list" aria-label="资源包目录">
      <div class="bundle-directory-heading"><div><h2>资源包目录</h2><p>选择一个包，查看内容与分配</p></div><span class="count-badge">{{ bundleTotal }}</span></div>
      <label class="search-input bundle-search"><Icon name="Search" :size="16" /><input v-model="bundleQuery" aria-label="搜索资源包" placeholder="搜索名称、说明或标识"></label>
      <PageState :loading="loading" :error="error" @retry="loadBundles">
        <EmptyState v-if="!bundles.length" :title="bundleQuery ? '没有匹配的资源包' : '还没有资源包'" :description="bundleQuery ? '试试其他关键词，或清空搜索条件。' : '创建一个资源集合，再为成员或组织分配访问操作。'" icon="PackageOpen" />
        <div v-else class="bundle-options">
          <button v-for="item in bundles" :key="item.id" class="bundle-option" :aria-pressed="item.id===selectedId" :class="{active:item.id===selectedId}" @click="selectBundle(item.id||'')">
            <span class="bundle-option-icon"><Icon name="PackageOpen" :size="20" /></span>
            <span class="bundle-option-copy"><strong>{{ item.name }}</strong><small>{{
                item.description || '暂无资源包说明'
              }}</small><span class="bundle-option-counts"><span>{{
                effectiveResourceIds(item).length
              }} 个有效资源</span><span v-if="item.unavailableResourceIds?.length">{{
                item.unavailableResourceIds.length
              }} 个已清理</span><span>{{ item.menuIds?.length || 0 }} 个菜单</span></span></span>
            <Icon class="bundle-option-arrow" name="ChevronRight" :size="15" />
          </button>
        </div>
      </PageState>
      <Pagination :page="bundlePage" :page-size="bundlePageSize" :total="bundleTotal" :loading="loading" :page-sizes="[12,20,50]" @update:page="changeBundlePage" @update:page-size="changeBundlePageSize" />
    </aside>

    <section class="bundle-detail" aria-label="资源包详情">
      <PageState :loading="detailLoading" :error="detailError" @retry="loadSelectedBundle()">
        <template v-if="selectedBundle">
          <header class="panel detail-heading">
            <div class="bundle-identity"><span class="bundle-cover"><Icon name="PackageOpen" :size="26" /></span><div><span class="bundle-context">当前资源包</span><h2>{{ selectedBundle.name }}</h2><p>{{ selectedBundle.description||'暂无说明' }}</p></div></div>
            <div v-if="capable('BUNDLE_MANAGE')" class="button-row detail-actions"><button class="button small" @click="edit(selectedBundle)"><Icon name="Pencil" :size="14" />编辑</button><ConfirmAction label="删除" :message="`删除「${selectedBundle.name}」并使角色、直接分配与 Key 的该包来源失效？资源本身与其他授权来源不受影响。`" @confirm="removeBundle(selectedBundle)" /></div>
            <div class="bundle-meta"><span><Icon :size="15" name="Boxes"/><strong>{{ effectiveMembers.length }}</strong> 功能资源</span><span
                v-if="cleanedMemberCount"><Icon :size="15" name="History"/><strong>{{ cleanedMemberCount }}</strong> 已清理</span><span><Icon
                :size="15" name="Menu"/><strong>{{ bundleMenus.length }}</strong> 菜单入口</span><small>更新于
              {{ formatDate(selectedBundle.updatedAt) }}</small></div>
          </header>

          <section class="panel bundle-assignments" aria-labelledby="bundle-assignments-title">
            <div class="section-heading"><div><div class="section-title"><h3 id="bundle-assignments-title">直接分配记录</h3><span class="count-badge">{{ grantTotal }}</span></div><p>查看授权对象、覆盖范围与允许操作</p></div><button v-if="capable('AUTHORIZATION_ASSIGN')" class="button primary" :disabled="!canGrant" @click="assign"><Icon name="UserRoundPlus" :size="16" />分配资源包</button></div>
            <div class="bundle-grant-guidance">
              <Icon :size="16" name="ShieldCheck"/>
              <p>{{ grantGuidance }}<span v-if="canGrant"> 菜单随有效分配向成员显示，不附带功能资源的其他操作。</span></p>
            </div>
            <PageState :loading="grantsLoading" :error="grantsError" @retry="loadGrants()">
              <EmptyState v-if="!grants.length" title="暂无直接分配记录" description="将资源包分配给组织或指定人员，即可在此管理对应的授权来源。" icon="UsersRound" />
              <div v-else class="bundle-grants-table">
                <table>
                  <thead><tr><th scope="col">分配对象</th><th scope="col">覆盖范围</th><th scope="col">允许操作</th><th scope="col">授权时间</th><th scope="col"><span class="visually-hidden">管理分配</span></th></tr></thead>
                  <tbody><tr v-for="item in grants" :key="item.id">
                    <td class="grant-subject-cell"><div class="grant-subject"><span class="subject-avatar"><Icon :name="item.subjectType==='ORG'?'Building2':'UserRound'" :size="18" /></span><div><strong>{{ subjectLabel(item) }}</strong><small>{{ item.subjectType==='ORG'?'组织':'人员' }} · {{ item.subjectId }}</small></div></div></td>
                    <td class="grant-scope-cell" data-label="覆盖范围">{{ item.subjectType==='USER'?'指定人员':item.orgScope==='SUBTREE'?'组织及下级':'仅本级组织' }}</td>
                    <td class="grant-permissions-cell" data-label="允许操作">
                      <div class="grant-permissions"><span v-for="action in item.actions" :key="action"
                                                           :title="action" class="permission-badge">{{
                          action === 'USE' && !effectiveMembers.length ? '菜单访问' : actionLabels[action] || action
                        }}</span></div>
                    </td>
                    <td class="grant-date-cell" data-label="授权时间"><time :datetime="item.createdAt">{{ formatDate(item.createdAt) }}</time></td>
                    <td class="grant-revoke-cell"><ConfirmAction v-if="capable('AUTHORIZATION_ASSIGN')" label="撤销" :message="`撤销对「${subjectLabel(item)}」的此条资源包授权？其他授权来源继续生效。`" @confirm="revoke(item)" /></td>
                  </tr></tbody>
                </table>
              </div>
            </PageState>
            <Pagination :page="grantPage" :page-size="grantPageSize" :total="grantTotal" :loading="grantsLoading" :page-sizes="[20,50,100]" @update:page="changeGrantPage" @update:page-size="changeGrantPageSize" />
          </section>

          <section class="panel bundle-audiences" aria-label="当前授权受众">
            <div class="section-heading"><div><h3>当前授权受众</h3><p>成员变化将影响这些角色来源、直接分配与 API Key；停用人员未撤销的分配仍需复核。</p></div><span class="count-badge">{{ audienceRows(selectedBundle).length }}</span></div>
            <p v-if="!audienceRows(selectedBundle).length" class="hint audience-empty">暂无当前授权受众；停用角色及失效 Key 不计入。</p>
            <div v-for="item in audienceRows(selectedBundle)" :key="`${item.type}:${item.id}`" class="audience-row"><Icon :name="item.type === 'API_KEY_BUNDLE' ? 'KeyRound' : item.type === 'ROLE_BUNDLE' ? 'ShieldCheck' : 'UserRoundPlus'" :size="17" /><div><strong>{{ audienceLabel(item) }}</strong><small>{{ subjectLabel(item) }} · {{ item.subjectType === 'USER' ? '指定人员' : item.orgScope === 'SUBTREE' ? '组织及下级' : '仅本级组织' }}</small><span>{{ item.actions.map((action: string) => actionLabels[action]).join('、') }}</span></div></div>
          </section>

          <section class="panel bundle-contents" aria-labelledby="bundle-contents-title">
            <div class="section-heading">
              <div><h3 id="bundle-contents-title">包内资源</h3>
                <p>有效能力与菜单入口随包分配，已清理成员保留历史记录</p></div>
              <span class="section-count">共 {{ effectiveMembers.length + bundleMenus.length }} 项有效内容</span></div>
            <div class="bundle-inventory">
              <section class="bundle-section">
                <div class="inventory-heading">
                  <Icon :size="16" name="Boxes"/>
                  <h4>功能资源</h4><span>{{ effectiveMembers.length }} 有效<span
                    v-if="cleanedMemberCount"> · {{ cleanedMemberCount }} 已清理</span></span></div>
                <EmptyState v-if="!selectedMembers.length" title="没有功能资源" description="编辑资源包添加功能资源，也可单独分配菜单。" />
                <div v-else class="bundle-resource-list">
                  <div v-for="resource in bundleResourceRows" :key="resource.id" :class="{cleaned:resource.cleaned}"
                       class="bundle-resource"><span class="resource-kind">{{ resource.type }}</span>
                    <div class="resource-copy"><strong>{{ resource.name }}</strong><small>{{ resource.id }}</small>
                    </div>
                    <span :class="{unavailable:!resource.available&&!resource.cleaned,cleaned:resource.cleaned}"
                          class="resource-status">{{
                        resourceStatusLabels[resource.status || ''] || resource.status || '当前不可见'
                      }}</span></div>
                  <p v-if="cleanedMemberCount" class="hint resource-warning">
                    <Icon :size="14" name="Info"/>
                    已清理成员仅保留历史记录，不再参与授权和分配。
                  </p>
                  <p v-if="bundleResourceRows.some(item=>!item.available&&!item.cleaned)" class="hint resource-warning">
                    <Icon :size="14" name="CircleAlert"/>
                    部分有效成员当前不可见或未加载，请刷新或检查权限。
                  </p>
                </div>
              </section>
              <section class="bundle-section"><div class="inventory-heading"><Icon name="Menu" :size="16" /><h4>菜单入口</h4><span>{{ bundleMenus.length }}</span></div>
                <EmptyState v-if="!bundleMenus.length" title="没有菜单入口" description="编辑资源包，为成员添加所需菜单的访问权限。" />
                <div v-else class="bundle-resource-list"><div v-for="item in bundleMenus" :key="item.id" class="bundle-resource menu-resource"><span class="menu-mark"><Icon name="LayoutGrid" :size="17" /></span><div class="resource-copy"><strong>{{ item.label }}</strong><small>{{ item.id }}</small></div><span class="menu-access">访问</span></div></div>
              </section>
            </div>
            <details class="bundle-policy"><summary><Icon name="Info" :size="16" />资源变更会同步影响现有分配与 API Key<Icon class="policy-chevron" name="ChevronDown" :size="15" /></summary><p>编辑成员会影响全部有效角色分配、直接分配及绑定此包的 API Key。移除成员后，该包不再提供该资源权限；直接授权和其他资源包仍独立生效。多人编辑导致保存冲突时，请刷新页面后再修改。</p></details>
          </section>
        </template>
        <div v-else class="panel bundle-detail-empty"><EmptyState title="选择或创建资源包" description="从左侧选择资源包，查看包内内容并管理分配。资源包引用已有资源，不会复制资源。" icon="PackageOpen" /></div>
      </PageState>
    </section>
  </div>

  <Modal v-if="form" :title="form.id?'编辑资源包':'新建资源包'" wide :busy="saving" :draft="form" v-slot="{ close }" @close="form=undefined">
    <form class="bundle-editor-form" @submit.prevent="save"><!-- 保存期间冻结表单，不接收尚未包含在本次请求中的后续修改。 --><fieldset :disabled="saving">
      <div class="form-grid"><label class="field"><span>名称</span><input v-model="form.name" maxlength="160" placeholder="例如：项目研究协作包" required></label><label class="field"><span>说明</span><input v-model="form.description" maxlength="500" placeholder="说明包内资源的用途"></label></div>
      <section class="editor-section">
        <ResourceBinding v-model="form.resourceIds" :disabled="saving" :resources="resources" actions="ASSIGN"
                         icon="Box"
                         title="功能资源" type-filter @resolved="mergeResources"/>
        <p v-if="form.cleanedResources?.length" class="hint">
          已清理：{{ form.cleanedResources.map(item => item.name).join('、') }}。保留的历史引用不参与分配。</p></section>
      <section class="editor-section"><div v-if="menuError" class="notice-box"><Icon name="CircleAlert" /><p>菜单目录加载失败：{{ menuError }}</p><button type="button" class="button small" @click="loadMenuCatalog">重试</button></div><ResourceBinding :disabled="saving" :model-value="form.menuIds||[]" title="菜单资源" icon="Menu" :options="menuOptions" :resources="menuResources" @update:model-value="form.menuIds=$event" /></section>
      <div v-if="form.id" class="notice-box"><Icon name="CircleAlert" /><p>保存成员变更将影响以下当前授权受众；服务端会复核新增资源与依赖能否向这些范围转授。</p></div>
      <div v-if="form.id" class="editor-audiences"><p v-if="!audienceRows(form).length" class="hint">暂无当前授权受众</p><div v-for="item in audienceRows(form)" :key="`${item.type}:${item.id}`" class="audience-row"><Icon :name="item.type === 'API_KEY_BUNDLE' ? 'KeyRound' : 'ShieldCheck'" :size="16" /><div><strong>{{ audienceLabel(item) }}</strong><small>{{ subjectLabel(item) }} · {{ item.subjectType === 'USER' ? '指定人员' : item.orgScope === 'SUBTREE' ? '组织及下级' : '仅本级组织' }} · {{ item.actions.map((action: string) => actionLabels[action]).join('、') }}</small></div></div></div>
      <div class="editor-actions"><button type="button" class="button" @click="close">取消</button><button class="button primary" :disabled="saving||!form.name.trim()">{{ saving?'正在保存…':'保存资源包' }}</button></div>
    </fieldset></form>
  </Modal>
  <Modal v-if="grantForm" :busy="saving" :draft="{...grantForm,subjectIds:grantOrgIds}" title="分配资源包"
         @close="grantForm=undefined">
    <template #default><form id="bundle-grant-form" class="bundle-grant-form" @submit.prevent="saveGrant"><!-- 保存期间冻结表单，不接收尚未包含在本次请求中的后续修改。 --><fieldset :disabled="saving">
      <div class="grant-bundle-summary"><span class="bundle-option-icon"><Icon :size="22" name="PackageOpen"/></span>
        <div><small>即将分配</small><strong>{{ selectedBundle?.name }}</strong>
          <p>{{ effectiveMembers.length }} 个功能资源<span v-if="cleanedMemberCount"> · {{
              cleanedMemberCount
            }} 个已清理</span> · {{ bundleMenus.length }} 个菜单入口</p></div>
      </div>
      <fieldset class="grant-form-section"><legend>分配给谁</legend><div class="grant-subject-options">
        <label :class="{selected:grantForm.subjectType==='ORG'}" class="grant-choice"><input
            v-model="grantForm.subjectType" name="bundle-subject-type" type="radio" value="ORG"
            @change="grantForm.subjectId='';grantOrgIds=[];grantForm.orgScope='SELF'">
          <Icon :size="19" name="Building2"/>
          <span><strong>组织</strong><small>按组织统一分配</small></span></label>
        <label :class="{selected:grantForm.subjectType==='USER'}" class="grant-choice"><input
            v-model="grantForm.subjectType" name="bundle-subject-type" type="radio" value="USER"
            @change="grantForm.subjectId='';grantOrgIds=[];grantPerson=undefined;grantForm.orgScope='SELF'">
          <Icon :size="19" name="UserRound"/>
          <span><strong>指定人员</strong><small>单独授予成员</small></span></label>
      </div></fieldset>
      <div v-if="grantForm.subjectType==='ORG'" class="field grant-target-field"><span>选择组织</span>
        <OrganizationPicker v-model:values="grantOrgIds" :disabled="saving" label="授权组织" multiple required
                            @selected="rememberOrganizations"/>
      </div>
      <div v-else class="field grant-target-field"><span>选择人员</span>
        <PersonPicker v-model="grantForm.subjectId" :disabled="saving" :initial-person="grantPerson"
                      @selected="grantPerson=$event"/>
      </div>
      <fieldset v-if="grantForm.subjectType==='ORG'" class="grant-form-section"><legend>组织覆盖范围</legend><div class="grant-scope-options">
        <label class="grant-scope-choice" :class="{selected:grantForm.orgScope==='SELF'}"><input v-model="grantForm.orgScope" type="radio" name="bundle-org-scope" value="SELF"><span><strong>仅本级组织</strong><small>覆盖直接属于该组织的成员</small></span><span class="scope-default">默认</span></label>
        <label class="grant-scope-choice" :class="{selected:grantForm.orgScope==='SUBTREE'}"><input v-model="grantForm.orgScope" type="radio" name="bundle-org-scope" value="SUBTREE"><span><strong>包含下级组织</strong><small>覆盖该组织及所有下属组织</small></span></label>
      </div></fieldset>
      <fieldset class="grant-form-section">
        <legend>允许操作</legend>
        <p class="grant-section-hint">{{
            effectiveMembers.length ? '仅展示你对包内所有有效功能资源均可分配的操作。' : '纯菜单包通过「菜单访问」授予菜单入口。'
          }}</p>
        <div class="grant-action-options">
          <label v-for="action in grantActions" :key="action" :class="{selected:grantForm.actions.includes(action)}"
                 class="grant-action-choice"><input v-model="grantForm.actions" :value="action"
                                                    type="checkbox"><span>{{
              action === 'USE' && !effectiveMembers.length ? '菜单访问' : actionLabels[action] || action
            }}</span><small>{{ action }}</small></label>
      </div><p v-if="!grantActions.length" class="grant-unavailable"><Icon name="Info" :size="15" />当前没有可分配的操作，请核对包内资源的授权。</p></fieldset>
      <div class="grant-submit-note"><Icon name="ShieldCheck" :size="16" /><p>此次分配仅新增该资源包的授权来源，其他授权继续独立生效。包内菜单不附带功能资源的其他操作。</p></div>
    </fieldset></form></template>
    <template #footer="{ close }">
      <button :disabled="saving" class="button grant-footer-button" type="button" @click="close">取消</button>
      <button :disabled="saving||!grantForm.actions.length||(grantForm.subjectType==='ORG'?!grantOrgIds.length:!grantForm.subjectId||grantPerson?.enabled!==true)" class="button primary grant-footer-button" form="bundle-grant-form"
              type="submit">
        {{ saving ? '正在分配…' : '确认分配' }}
      </button>
    </template>
  </Modal>
</template>
<style scoped>
.audience-row{display:flex;align-items:flex-start;gap:10px;padding:14px 20px;border-top:1px solid var(--border);font-size:12px}.audience-row>svg{flex:none;color:var(--muted);margin-top:3px}.audience-row>div{display:grid;gap:5px;min-width:0;overflow-wrap:anywhere}.audience-row small,.audience-row span{font-size:11px;color:var(--muted)}.audience-empty{padding:0 20px 18px}.editor-audiences{max-height:240px;overflow:auto;border:1px solid var(--border);border-radius:8px}.editor-audiences>.hint{padding:14px}.editor-audiences .audience-row:first-child{border-top:0}
/* 目录负责选择，详情优先呈现分配；权限、分页和保存仍使用原有状态。 */
.bundle-page-heading{display:flex;justify-content:space-between;align-items:center;gap:20px;margin-bottom:24px}
.bundle-page-heading .eyebrow{font-size:10px;letter-spacing:1.6px;color:var(--accent-ink)}
.bundle-page-heading p{font-size:13px;color:var(--muted);margin-top:7px}
.bundle-page-heading .button-row{flex-wrap:wrap;flex-shrink:0}
.bundle-layout{display:grid;grid-template-columns:272px minmax(0,1fr);gap:20px;align-items:start}
.bundle-list,.bundle-detail{min-width:0}
.bundle-list{overflow:hidden}
.bundle-directory-heading{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:20px 18px 0}
.bundle-directory-heading h2{font-size:15px}
.bundle-directory-heading p{font-size:12px;color:var(--muted);margin-top:4px}
.count-badge{flex-shrink:0;font-variant-numeric:tabular-nums}
.bundle-search{margin:16px 14px;width:calc(100% - 28px);min-width:0}
.bundle-search input{min-width:0;width:100%}
.bundle-options{display:grid;gap:8px;padding:0 10px 14px}
.bundle-option{display:flex;align-items:flex-start;gap:11px;width:100%;min-width:0;padding:15px 12px;border:1px solid transparent;border-radius:10px;background:transparent;color:var(--text);text-align:left;transition:background .18s,border-color .18s}
.bundle-option:hover{background:var(--soft);border-color:var(--border)}
.bundle-option.active{background:var(--primary-soft);border-color:color-mix(in srgb,var(--primary) 24%,var(--border))}
.bundle-option-icon{display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;width:36px;height:36px;border:1px solid var(--border);border-radius:10px;background:var(--soft);color:var(--muted)}
.bundle-option.active .bundle-option-icon{color:var(--primary-ink);background:var(--surface);border-color:color-mix(in srgb,var(--primary) 20%,var(--border))}
.bundle-option-copy{display:block;flex:1;min-width:0}
.bundle-option-copy strong{display:block;font-size:14px;line-height:1.65;font-weight:600;overflow-wrap:anywhere}
.bundle-option.active .bundle-option-copy strong{color:var(--primary-ink)}
.bundle-option-copy small{display:block;margin-top:5px;font-size:12px;line-height:1.7;color:var(--muted);overflow-wrap:anywhere}
.bundle-option-counts{display:flex;flex-wrap:wrap;gap:6px 12px;margin-top:10px;font-size:11px;color:var(--muted)}
.bundle-option-arrow{margin-top:10px;color:var(--muted)}
.bundle-option.active .bundle-option-arrow{color:var(--primary-ink)}
.bundle-list :deep(.pagination){padding:14px 16px;gap:12px;background:var(--soft)}
.bundle-list :deep(.pagination-controls){width:100%;justify-content:space-between;gap:10px}
.bundle-list :deep(.empty-state){padding:30px 18px}
.bundle-detail{display:grid;gap:18px}
.detail-heading{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:20px;padding:22px 24px}
.bundle-identity{display:flex;align-items:flex-start;gap:14px;min-width:0}
.bundle-cover{display:flex;align-items:center;justify-content:center;flex-shrink:0;width:52px;height:52px;border:1px solid color-mix(in srgb,var(--accent) 18%,var(--border));border-radius:14px;background:var(--accent-soft);color:var(--accent-ink)}
.bundle-identity>div{min-width:0;overflow-wrap:anywhere}
.bundle-context{display:block;font-size:11px;color:var(--muted);line-height:1.5}
.detail-heading h2{font-size:22px;line-height:1.5;font-weight:650;margin-top:3px}
.detail-heading p{font-size:13px;line-height:1.75;color:var(--text-secondary);margin-top:6px}
.detail-actions{align-self:start;padding-top:5px}
.bundle-meta{grid-column:1/-1;display:flex;align-items:center;flex-wrap:wrap;gap:10px 18px;border-top:1px solid var(--border);padding-top:15px;color:var(--muted);font-size:12px}
.bundle-meta>span{display:inline-flex;align-items:center;gap:6px}
.bundle-meta svg{color:var(--accent-ink)}
.bundle-meta strong{font-size:13px;font-weight:600;font-variant-numeric:tabular-nums}
.bundle-meta small{margin-left:auto;font-size:11px;overflow-wrap:anywhere}
.section-heading{display:flex;justify-content:space-between;align-items:center;gap:16px;padding:20px 22px 16px}
.section-heading>div{min-width:0}
.section-heading h3{font-size:16px;font-weight:600}
.section-heading p{margin-top:4px;font-size:12px;color:var(--muted)}
.section-title{display:flex;align-items:center;gap:9px}
.section-count{color:var(--muted);font-size:12px;white-space:nowrap}
.bundle-grant-guidance{display:flex;align-items:flex-start;gap:8px;margin:0 22px 18px;color:var(--muted)}
.bundle-grant-guidance>svg{color:var(--accent-ink);margin-top:2px}
.bundle-grant-guidance p{font-size:12px;line-height:1.75}
.bundle-grants-table{margin:0 22px 0;border:1px solid var(--border);border-radius:10px;overflow:hidden}
.bundle-grants-table table{width:100%;table-layout:fixed;white-space:normal}
.bundle-grants-table th{font-size:11px;padding:12px;text-align:left;white-space:normal}
.bundle-grants-table td{font-size:12px;line-height:1.7;padding:16px 12px;overflow-wrap:anywhere;vertical-align:middle}
.bundle-grants-table th:nth-child(1){width:29%}
.bundle-grants-table th:nth-child(2){width:17%}
.bundle-grants-table th:nth-child(3){width:21%}
.bundle-grants-table th:nth-child(4){width:23%}
.bundle-grants-table th:last-child{width:72px}
.bundle-grants-table tbody tr:last-child td{border-bottom:0}
.grant-subject{display:flex;align-items:center;gap:10px;min-width:0}
.subject-avatar{display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;width:32px;height:32px;border-radius:9px;background:var(--accent-soft);color:var(--accent-ink)}
.grant-subject>div{min-width:0}
.grant-subject strong{display:block;font-size:13px;line-height:1.65;font-weight:550}
.grant-subject small{display:block;font-size:11px;color:var(--muted);margin-top:4px}
.grant-permissions{display:flex;flex-wrap:wrap;gap:6px}
.permission-badge{display:inline-flex;padding:3px 8px;border-radius:5px;background:var(--primary-soft);color:var(--primary-ink);font-size:11px;line-height:1.6}
.grant-date-cell{color:var(--muted)}
.grant-revoke-cell{text-align:right}
.bundle-assignments :deep(.pagination){margin-top:14px;padding:15px 22px;border-top:0}
.bundle-assignments :deep(.empty-state){padding:30px 22px}
.bundle-inventory{display:grid;grid-template-columns:minmax(0,1.2fr) minmax(0,1fr);gap:24px;margin:0 22px 20px}
.bundle-section{min-width:0;border:1px solid var(--border);border-radius:10px;overflow:hidden;align-self:start}
.inventory-heading{display:flex;align-items:center;gap:8px;padding:13px 14px;background:var(--soft);border-bottom:1px solid var(--border);color:var(--muted)}
.inventory-heading h4{font-size:13px;font-weight:550;color:var(--text-secondary)}
.inventory-heading>span{margin-left:auto;font-size:12px;font-variant-numeric:tabular-nums}
.bundle-resource-list{padding:0 14px}
.bundle-resource{display:grid;grid-template-columns:auto minmax(0,1fr) auto;align-items:center;gap:10px;padding:14px 0;border-bottom:1px solid var(--border);min-width:0}
.bundle-resource:last-child{border-bottom:0}
.resource-kind{display:inline-flex;align-items:center;justify-content:center;max-width:70px;padding:4px 6px;border-radius:5px;background:var(--accent-soft);color:var(--accent-ink);font-size:11px;line-height:1.6;overflow-wrap:anywhere}
.resource-copy{min-width:0;overflow-wrap:anywhere}
.resource-copy strong{display:block;font-size:13px;font-weight:550;line-height:1.7}
.resource-copy small{display:block;font-size:11px;line-height:1.6;color:var(--muted);margin-top:3px}
.resource-status{font-size:10px;color:var(--muted);white-space:nowrap}
.resource-status.unavailable{color:var(--warning)}

.bundle-resource.cleaned .resource-copy strong, .resource-status.cleaned {
  color: var(--muted)
}

.bundle-resource.cleaned .resource-kind {
  background: var(--soft);
  color: var(--muted)
}
.menu-mark{display:inline-flex;align-items:center;justify-content:center;width:28px;height:30px;border-radius:7px;background:var(--soft);color:var(--muted)}
.menu-access{font-size:11px;color:var(--muted)}
.resource-warning{display:flex;align-items:flex-start;gap:7px;line-height:1.75;padding:12px 0;color:var(--warning)}
.resource-warning svg{margin-top:3px}
.bundle-section :deep(.empty-state){padding:24px 14px}
.bundle-section :deep(.empty-symbol){width:36px;height:36px;border-radius:10px;margin-bottom:10px}
.bundle-section :deep(.empty-state h3){font-size:13px}
.bundle-section :deep(.empty-state p){font-size:12px}
.bundle-policy{padding:0 22px;border-top:1px solid var(--border)}
.bundle-policy summary{display:flex;align-items:center;gap:8px;min-height:48px;margin:0;color:var(--muted);font-size:12px;line-height:1.7;list-style:none}
.bundle-policy summary::-webkit-details-marker{display:none}
.bundle-policy .policy-chevron{margin-left:auto}
.bundle-policy[open] .policy-chevron{transform:rotate(180deg)}
.bundle-policy>p{font-size:12px;color:var(--muted);line-height:1.8;padding:0 0 16px 24px}
.bundle-detail-empty{min-height:360px;display:grid;align-items:center}
.editor-section{margin-top:20px}
.editor-actions{display:flex;justify-content:flex-end;gap:10px;margin-top:24px;padding-top:18px;border-top:1px solid var(--border)}
.bundle-editor-form .notice-box{margin-top:18px}
.grant-bundle-summary{display:flex;align-items:center;gap:13px;padding:15px 16px;border:1px solid var(--border);border-radius:10px;background:var(--soft);margin-bottom:24px}
.grant-bundle-summary>.bundle-option-icon{background:var(--surface);color:var(--accent-ink);width:42px;height:42px}
.grant-bundle-summary>div{min-width:0;overflow-wrap:anywhere}
.grant-bundle-summary small{display:block;font-size:11px;color:var(--muted)}
.grant-bundle-summary strong{display:block;font-size:15px;line-height:1.7;font-weight:600;margin-top:2px}
.grant-bundle-summary p{font-size:12px;color:var(--muted);margin-top:3px}
.grant-form-section{margin-top:22px}
.grant-form-section legend{font-size:13px;font-weight:600;color:var(--text-secondary);margin-bottom:10px}
.grant-subject-options{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}
.grant-choice,.grant-scope-choice{display:flex;align-items:center;gap:10px;padding:13px 12px;border:1px solid var(--border);border-radius:9px;cursor:pointer;background:var(--surface);min-width:0;transition:border-color .18s,background .18s}
.grant-choice.selected,.grant-scope-choice.selected,.grant-action-choice.selected{border-color:color-mix(in srgb,var(--primary) 35%,var(--border));background:var(--primary-soft)}
.grant-choice:hover,.grant-scope-choice:hover,.grant-action-choice:hover{border-color:var(--primary)}
.grant-choice>svg{color:var(--muted)}
.grant-choice.selected>svg{color:var(--primary-ink)}
.grant-choice>span,.grant-scope-choice>span{min-width:0;overflow-wrap:anywhere}
.grant-choice strong,.grant-scope-choice strong{display:block;font-size:13px;font-weight:550;line-height:1.65}
.grant-choice small,.grant-scope-choice small{display:block;font-size:11px;color:var(--muted);margin-top:3px;line-height:1.6}
.grant-target-field{margin-top:18px}
.grant-scope-options{display:grid;gap:9px}
.grant-scope-choice{padding:12px 14px}
.grant-scope-choice .scope-default{font-size:10px;color:var(--muted);background:var(--soft);border-radius:5px;padding:2px 6px;margin-left:auto;flex-shrink:0}
.grant-section-hint{font-size:12px;color:var(--muted);line-height:1.7;margin-bottom:10px}
.grant-action-options{display:flex;flex-wrap:wrap;gap:9px}
.grant-action-choice{display:inline-flex;align-items:center;gap:8px;min-height:40px;padding:9px 11px;border:1px solid var(--border);border-radius:8px;font-size:12px;cursor:pointer;transition:border-color .18s,background .18s}
.grant-action-choice small{font-size:10px;color:var(--muted)}
.grant-unavailable,.grant-submit-note{display:flex;align-items:flex-start;gap:8px;color:var(--muted);font-size:12px;line-height:1.8}
.grant-unavailable svg,.grant-submit-note svg{margin-top:3px;color:var(--accent-ink)}
.grant-submit-note{margin-top:20px}
.grant-submit-note p{font-size:12px}
.grant-footer-button{min-height:40px}
@media(min-width:1101px) and (max-width:1300px){.bundle-layout{grid-template-columns:248px minmax(0,1fr);gap:16px}.detail-heading{grid-template-columns:minmax(0,1fr)}.detail-actions{padding-top:0}.bundle-inventory{grid-template-columns:minmax(0,1fr)}.bundle-grants-table th,.bundle-grants-table td{padding-inline:8px}.grant-subject{gap:6px}.subject-avatar{display:none}}
@media(max-width:1100px){.bundle-layout{grid-template-columns:minmax(0,1fr)}.bundle-options{grid-template-columns:repeat(2,minmax(0,1fr));padding:0 14px 14px}.bundle-list :deep(.pagination-controls){width:auto}.bundle-list :deep(.pagination){gap:12px}.bundle-option{padding:14px}.bundle-page-heading{flex-wrap:wrap}.bundle-list .bundle-directory-heading{padding-top:16px}.bundle-option-copy small{font-size:12px}}
@media(max-width:700px){
  .bundle-page-heading{align-items:flex-start;flex-direction:column;gap:16px;margin-bottom:20px}.bundle-page-heading p{max-width:34em}.bundle-page-heading .button-row{width:100%}.bundle-page-heading .button{flex:1;min-height:42px}
  .bundle-layout{gap:16px}.bundle-detail{gap:16px}.bundle-options{grid-template-columns:minmax(0,1fr);gap:6px;max-height:304px;overflow-y:auto;scrollbar-width:thin}.bundle-option{padding:12px}.bundle-option-copy small{margin-top:3px}.bundle-option-counts{margin-top:7px}.bundle-search{margin-block:14px}.bundle-directory-heading p{font-size:12px}.bundle-list :deep(.pagination-controls){width:100%}
  .detail-heading{padding:18px;gap:16px;grid-template-columns:minmax(0,1fr)}.bundle-cover{width:44px;height:44px;border-radius:12px}.bundle-identity{gap:12px}.detail-heading h2{font-size:20px}.detail-actions{padding-top:0;justify-content:flex-end}.detail-actions :deep(.button){min-height:38px}.bundle-meta{gap:10px 16px}.bundle-meta small{margin-left:0;width:100%}
  .section-heading{padding:18px;gap:12px;flex-wrap:wrap}.section-heading h3{font-size:15px}.section-heading>.button{min-height:42px}.bundle-grant-guidance{margin:0 18px 16px}.bundle-grants-table{margin:0 18px;border:0;overflow:visible}.bundle-grants-table table,.bundle-grants-table tbody{display:block}.bundle-grants-table thead{position:absolute;width:1px;height:1px;overflow:hidden;clip-path:inset(50%)}
  .bundle-grants-table tbody tr{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:14px;padding:16px;margin-top:10px;border:1px solid var(--border);border-radius:10px;background:var(--surface)}.bundle-grants-table td{display:block;min-width:0;border:0;padding:0;font-size:12px}.grant-subject-cell,.grant-scope-cell,.grant-permissions-cell{grid-column:1/-1}.grant-subject{align-items:flex-start}.grant-subject strong{font-size:14px}.grant-scope-cell::before,.grant-permissions-cell::before,.grant-date-cell::before{content:attr(data-label);display:block;font-size:11px;line-height:1.5;color:var(--muted);margin-bottom:5px}.grant-scope-cell{display:flex!important;align-items:baseline;gap:16px}.grant-scope-cell::before{margin:0}.grant-permissions-cell{display:flex!important;align-items:baseline;gap:16px}.grant-permissions-cell::before{flex-shrink:0;margin:0}.grant-permissions{gap:6px}.grant-date-cell{align-self:center;font-size:11px!important}.grant-revoke-cell{align-self:end}.grant-revoke-cell :deep(.button){min-width:48px;min-height:38px}.bundle-assignments :deep(.pagination){padding:16px 18px}
  .bundle-inventory{grid-template-columns:minmax(0,1fr);gap:16px;margin:0 18px 18px}.bundle-policy{padding:0 18px}.bundle-policy summary{padding-block:12px;font-size:11px;gap:7px}.bundle-policy>p{padding-left:0}.bundle-resource{gap:9px}.grant-subject-options{gap:10px}.grant-choice{padding:12px 10px;gap:8px;flex-wrap:wrap}.grant-choice>span{flex:1;min-width:80px}.grant-choice>svg{display:none}.grant-action-choice{min-height:44px}.bundle-grant-form :deep(.ui-select-trigger){min-height:44px}.grant-footer-button{min-height:44px}.bundle-editor-form .field>input{font-size:16px}
}
@media(prefers-reduced-motion:reduce){.bundle-option,.grant-choice,.grant-scope-choice,.grant-action-choice{transition:none}}
</style>
