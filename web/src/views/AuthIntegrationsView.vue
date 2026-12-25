<script setup lang="ts">
import {computed, onMounted, ref, watch} from 'vue'
import {useRouter} from 'vue-router'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import PageState from '../components/PageState.vue'
import EmptyState from '../components/EmptyState.vue'
import Pagination from '../components/Pagination.vue'
import UiSelect from '../components/UiSelect.vue'
import {api, apiPage, report} from '../lib/api'
import {state, toast} from '../lib/state'

interface Connector {
  id: string;
  version?: number;
  code?: string;
  name: string;
  enabled: boolean;
  verifyUrl: string
  timeoutSeconds: number;
  organizationBindingMode: string;
  rootOrgId: string;
  rootOrgName?: string
}

interface BusinessSystem {
  id: string;
  name: string;
  configured: boolean
}

interface RootOrganization {
  id: string;
  name: string
}
interface Entry {
  id: string; version?: number; connectorId: string; enabled: boolean; credentialLocation: string; credentialName: string
  defaultTarget: string; targetAllowlist: string[]
}
interface EventRow { id: string; createdAt: string; updatedAt?: string; connectorId?: string; entryCode?: string; userId?: string; outcome?: string; errorCode?: string; durationMs?: number; requestId?: string; traceId?: string; userDisplayName?: string; connectorName?: string; actorId?: string; entityType?: string; entityId?: string; before?: Record<string, unknown>; after?: Record<string, unknown> }
type Tab = 'connectors' | 'entries' | 'login-events' | 'config-events'
const router = useRouter()
const tabs: { id: Tab; label: string; icon: string }[] = [{
  id: 'connectors',
  label: '认证连接器',
  icon: 'Plug'
}, {id: 'entries', label: '认证入口', icon: 'Link'}, {
  id: 'login-events',
  label: '登录记录',
  icon: 'History'
}, {id: 'config-events', label: '配置变更', icon: 'Settings2'}]
const tab=ref<Tab>('connectors'), items=ref<(Connector|Entry|EventRow)[]>([]), page=ref(1), pageSize=ref(20), total=ref(0)
const loading = ref(false), loadError = ref(''), filter = ref(''), outcome = ref(''),
    businessSystems = ref<BusinessSystem[]>([])
const connector=ref<Connector>(), entry=ref<Entry>(), detail=ref<EventRow>(), saving=ref(false), saveError=ref('')
const togglingConnectorId = ref('')
const allowlistText = ref(''), metadataError = ref(''), metadataLoading = ref(false)
const availableBusinesses = computed(() => businessSystems.value.filter(item => !item.configured || item.id === connector.value?.id))
const rootPicker = ref(false), rootSearch = ref(''), rootQuery = ref(''), rootPage = ref(1), rootPageSize = ref(13)
const rootItems = ref<RootOrganization[]>([]), rootTotal = ref(0), rootLoading = ref(false), rootError = ref('')
let rootGeneration = 0

async function loadRoots() {
  if (!rootPicker.value) return
  const request = ++rootGeneration;
  rootLoading.value = true;
  rootError.value = ''
  try {
    const result = await apiPage<RootOrganization>('/admin/auth/root-organizations', {
      page: rootPage.value,
      pageSize: rootPageSize.value,
      q: rootQuery.value || undefined
    });
    if (request !== rootGeneration) return;
    rootItems.value = result.items;
    rootTotal.value = result.total
  } catch (cause) {
    if (request === rootGeneration) rootError.value = (cause as Error).message
  } finally {
    if (request === rootGeneration) rootLoading.value = false
  }
}

function openRootPicker() {
  rootSearch.value = '';
  rootQuery.value = '';
  rootPage.value = 1;
  rootItems.value = [];
  rootTotal.value = 0;
  rootPicker.value = true;
  void loadRoots()
}

function closeRootPicker() {
  rootPicker.value = false;
  rootGeneration++;
  rootLoading.value = false
}

function searchRoots() {
  rootQuery.value = rootSearch.value.trim();
  if (rootPage.value !== 1) rootPage.value = 1; else void loadRoots()
}

function chooseRoot(item: RootOrganization) {
  if (!connector.value) return;
  connector.value.rootOrgId = item.id;
  connector.value.rootOrgName = item.name;
  closeRootPicker()
}

watch([rootPage, rootPageSize], () => void loadRoots(), {flush: 'sync'})
watch(() => connector.value?.id, id => {
  if (connector.value && !connector.value.version) connector.value.name = businessSystems.value.find(item => item.id === id)?.name || ''
})
let generation=0
async function load(){
  if(!state.actor?.platformAdmin)return
  const selected=++generation;loading.value=true;loadError.value=''
  try{
    const result=await apiPage<Connector|Entry|EventRow>(`/admin/auth/${tab.value}`,{page:page.value,pageSize:pageSize.value,q:tab.value==='connectors'?filter.value.trim()||undefined:undefined,connectorId:['entries','login-events'].includes(tab.value)?filter.value.trim()||undefined:undefined,outcome:tab.value==='login-events'?outcome.value||undefined:undefined})
    if(selected!==generation)return;items.value=result.items;total.value=result.total
  }catch(cause){if(selected===generation)loadError.value=(cause as Error).message}finally{if(selected===generation)loading.value=false}
}
async function metadata(){
  metadataError.value = '';
  metadataLoading.value = true
  try {
    const meta = await api<{ businessSystems: BusinessSystem[] }>('/admin/auth/metadata');
    businessSystems.value = meta.businessSystems
  } catch (cause) {
    metadataError.value = (cause as Error).message
  } finally {
    metadataLoading.value = false
  }
}
onMounted(()=>{if(state.actor?.platformAdmin){void load();void metadata()}})
watch([page,pageSize],()=>void load())
function selectTab(value:Tab){generation++;tab.value=value;filter.value='';outcome.value='';if(page.value!==1)page.value=1;else void load()}
function search(){if(page.value!==1)page.value=1;else void load()}

function editConnector(item?: Connector) {
  saveError.value = '';
  closeRootPicker();
  connector.value = item ? JSON.parse(JSON.stringify(item)) : {
    id: '',
    name: '',
    enabled: true,
    verifyUrl: '',
    timeoutSeconds: 10,
    organizationBindingMode: 'NEW_ROOT',
    rootOrgId: ''
  }
}

async function toggleConnector(item: Connector) {
  if (togglingConnectorId.value) return
  togglingConnectorId.value = item.id
  try {
    const updated = await api<Connector>(`/admin/auth/connectors/${encodeURIComponent(item.id)}`, 'PUT', {
      name: item.name,
      enabled: !item.enabled,
      verifyUrl: item.verifyUrl,
      timeoutSeconds: item.timeoutSeconds,
      organizationBindingMode: item.organizationBindingMode,
      rootOrgId: item.rootOrgId,
      version: item.version
    })
    const index = items.value.findIndex(row => row.id === item.id)
    if (index >= 0) items.value[index] = {...updated, rootOrgName: updated.rootOrgName || item.rootOrgName}
    toast(updated.enabled ? '认证连接器已启用' : '认证连接器已停用')
  } catch (cause) {
    report(cause)
  } finally {
    togglingConnectorId.value = ''
  }
}
function editEntry(item?:Entry){saveError.value='';const next:Entry=item?JSON.parse(JSON.stringify(item)):{id:'',connectorId:'',enabled:false,credentialLocation:'QUERY',credentialName:'ticket',defaultTarget:'/workbench',targetAllowlist:['/workbench']};entry.value=next;allowlistText.value=next.targetAllowlist.join('\n')}
async function saveConnector(){
  if (!connector.value) return
  saving.value=true;saveError.value=''
  try {
    await api(`/admin/auth/connectors/${encodeURIComponent(connector.value.id)}`, 'PUT', connector.value);
    connector.value = undefined;
    toast('认证连接器已保存');
    await Promise.all([load(), metadata()])
  } catch (cause) {
    saveError.value = (cause as Error).message;
    report(cause)
  } finally {
    saving.value = false
  }
}
async function saveEntry(){
  if(!entry.value)return
  saving.value=true;saveError.value=''
  try{await api(`/admin/auth/entries/${encodeURIComponent(entry.value.id)}`,'PUT',{...entry.value,targetAllowlist:allowlistText.value.split('\n').map(value=>value.trim()).filter(Boolean)});entry.value=undefined;toast('认证入口已保存');await load()}catch(cause){saveError.value=(cause as Error).message;report(cause)}finally{saving.value=false}
}
const formatTime=(value:string)=>new Date(value).toLocaleString('zh-CN',{hour12:false})
const detailLabels:Record<string,string>={id:'记录编号',createdAt:'发生时间',updatedAt:'更新时间',connectorId:'连接器标识',connectorName:'来源系统',entryCode:'登录入口',userId:'平台用户',userDisplayName:'用户姓名',sessionId:'会话关联编号',outcome:'登录结果',errorCode:'失败原因',durationMs:'耗时（毫秒）',requestId:'请求编号',traceId:'追踪编号',actorId:'操作人',entityType:'配置类别',entityId:'配置标识',version:'版本',statusCd:'记录状态'}
const resultLabel=(value?:string)=>({SUCCESS:'登录成功',FAILED:'登录失败',REUSED:'沿用会话'}[value||'']||value||'—')
const credentialLocationLabel = (value: string) => ({
  QUERY: '查询参数',
  HEADER: '请求头',
  COOKIE: 'Cookie',
  FORM: '表单正文',
  JSON: 'JSON 正文'
}[value] || value)
const entryLink = (item: Entry) => `${location.origin}${router.options.history.base}/auth/ticket/${item.id}`
</script>

<template>
  <EmptyState v-if="!state.actor?.platformAdmin" title="需要平台管理员权限" description="认证接入配置和登录记录仅供平台管理员管理。" icon="ShieldCheck" />
  <div v-else class="auth-integrations">
    <header class="page-heading compact">
      <div><h1>认证接入管理</h1>
      </div>
      <button v-if="tab==='connectors'||tab==='entries'"
              :disabled="metadataLoading||!!metadataError||(tab==='connectors'&&!availableBusinesses.length)"
              class="button primary" @click="tab==='connectors'?editConnector():editEntry()">
        <Icon :size="16" name="Plus"/>
        {{ tab === 'connectors' ? '新建连接器' : '新建入口' }}
      </button>
    </header>
    <div v-if="metadataError" class="notice-box" role="alert"><Icon name="CircleAlert" /><p>配置选项加载失败：{{ metadataError }}</p><button class="button small" @click="metadata">重试</button></div>
    <nav aria-label="认证管理分类" class="auth-tabs" role="group">
      <button v-for="item in tabs" :key="item.id" :aria-pressed="tab===item.id" :class="{active:tab===item.id}"
              type="button" @click="selectTab(item.id)">
        <Icon :name="item.icon" :size="16"/>
        {{ item.label }}
      </button>
    </nav>
    <form :class="{'auth-toolbar--refresh':tab==='config-events'}" class="auth-toolbar" @submit.prevent="search">
      <label v-if="tab!=='config-events'" class="field"><span>{{
          tab === 'connectors' ? '名称或业务标识' : '连接器标识'
        }}</span><input v-model="filter" :placeholder="tab==='connectors'?'搜索认证连接器':'例如 investment'"></label>
      <label v-if="tab==='login-events'" class="field"><span>登录结果</span>
        <UiSelect v-model="outcome">
          <option value="">全部结果</option>
          <option value="SUCCESS">登录成功</option>
          <option value="FAILED">登录失败</option>
          <option value="REUSED">沿用会话</option>
        </UiSelect>
      </label>
      <button :disabled="loading" class="button" type="submit">
        <Icon :name="tab==='config-events'?'RefreshCw':'Search'" :size="16"/>
        {{ tab === 'config-events' ? '刷新记录' : '查询' }}
      </button>
    </form>
    <PageState :loading="loading" :error="loadError" @retry="load">
      <EmptyState v-if="!items.length"
                  :description="tab==='connectors'||tab==='entries'?'调整查询条件，或新建业务系统接入配置。':'当前条件下没有记录。'"
                  :title="tab==='connectors'?'暂无认证连接器':tab==='entries'?'暂无认证入口':tab==='login-events'?'暂无登录记录':'暂无配置变更'"
                  icon="Link"/>
      <div v-else class="auth-list">
        <template v-if="tab==='connectors'">
          <div aria-hidden="true" class="auth-list-head"><span>业务系统</span><span>校验配置</span><span>组织归属</span><span>状态</span><span>操作</span>
          </div>
          <article v-for="item in (items as Connector[])" :key="item.id" class="auth-row">
            <div class="auth-cell auth-primary"><strong>{{ item.name }}</strong><code>{{ item.id }}</code></div>
            <div class="auth-cell auth-secondary"><span class="auth-value">{{
                `${item.timeoutSeconds} 秒超时`
              }}</span><span :title="item.verifyUrl"
                                                     class="auth-meta auth-truncate">{{ item.verifyUrl }}</span></div>
            <div class="auth-cell auth-tertiary"><span class="auth-value">{{
                item.organizationBindingMode === 'EXISTING_ORG' ? '绑定已有组织' : '独立系统组织'
              }}</span><span class="auth-meta">{{ item.rootOrgName || '组织名称暂不可用' }}</span></div>
            <button :aria-label="item.enabled ? `停用连接器 ${item.name}` : `启用连接器 ${item.name}`"
                    :aria-pressed="item.enabled" :class="{enabled:item.enabled}"
                    :disabled="togglingConnectorId===item.id"
                    class="auth-status-toggle auth-row-status" title="切换连接器状态" type="button"
                    @click="toggleConnector(item)">
              <Icon :class="{spin:togglingConnectorId===item.id}"
                    :name="togglingConnectorId===item.id?'LoaderCircle':item.enabled?'Power':'PowerOff'" :size="15"/>
              <span>{{ togglingConnectorId === item.id ? '保存中' : item.enabled ? '已启用' : '已停用' }}</span>
            </button>
            <button :aria-label="`编辑连接器 ${item.name}`" class="icon-button auth-row-action" title="编辑连接器"
                    type="button" @click="editConnector(item)">
              <Icon :size="16" name="Pencil"/>
            </button>
          </article>
        </template>
        <template v-else-if="tab==='entries'">
          <div aria-hidden="true" class="auth-list-head"><span>认证入口</span><span>票据读取</span><span>站内目标</span><span>状态</span><span>操作</span>
          </div>
          <article v-for="item in (items as Entry[])" :key="item.id" class="auth-row">
            <div class="auth-cell auth-primary"><strong>{{ item.id }}</strong><span
                class="auth-meta">连接器 · {{ item.connectorId }}</span></div>
            <div class="auth-cell auth-secondary"><span
                class="auth-value">{{ credentialLocationLabel(item.credentialLocation) }}</span><span class="auth-meta">票据字段 · {{
                item.credentialName
              }}</span></div>
            <div class="auth-cell auth-tertiary"><span class="auth-value">默认进入 · {{
                item.defaultTarget
              }}</span><code :title="entryLink(item)" class="auth-truncate">{{ entryLink(item) }}</code></div>
            <span :class="item.enabled?'status-published':'status-disabled'" class="badge auth-row-status">{{
                item.enabled ? '已启用' : '已停用'
              }}</span>
            <button :aria-label="`编辑入口 ${item.id}`" class="icon-button auth-row-action" title="编辑入口"
                    type="button" @click="editEntry(item)">
              <Icon :size="16" name="Pencil"/>
            </button>
          </article>
        </template>
        <template v-else>
          <div aria-hidden="true" class="auth-list-head auth-list-head--event"><span>{{
              tab === 'login-events' ? '登录结果' : '变更对象'
            }}</span><span>{{
              tab === 'login-events' ? '来源系统' : '操作人'
            }}</span><span>发生时间</span><span>操作</span></div>
          <article v-for="item in (items as EventRow[])" :key="item.id" class="auth-row auth-row--event">
            <div class="auth-cell auth-primary"><strong
                :class="{'text-danger':tab==='login-events'&&item.outcome==='FAILED'}">{{
                tab === 'login-events' ? resultLabel(item.outcome) : `${item.entityType === 'CONNECTOR' ? '连接器' : '入口'} ${item.entityId}`
              }}</strong><span v-if="item.errorCode" class="auth-meta text-danger">{{ item.errorCode }}</span><code
                v-else>{{ item.id }}</code></div>
            <div class="auth-cell auth-secondary"><span class="auth-value">{{
                tab === 'login-events' ? item.connectorName || item.connectorId || '未知系统' : item.actorId || '未知操作人'
              }}</span><span v-if="tab==='login-events'" class="auth-meta">入口 · {{
                item.entryCode || '未记录'
              }}</span></div>
            <div class="auth-cell auth-tertiary"><span class="auth-value">{{ formatTime(item.createdAt) }}</span><span
                v-if="tab==='login-events'" class="auth-meta">{{ item.userDisplayName || item.userId || '未建立用户' }}<template
                v-if="item.durationMs!==undefined"> · {{ item.durationMs }} ms</template></span></div>
            <button aria-label="查看认证记录详情" class="icon-button auth-row-action" title="查看详情" type="button"
                    @click="detail=item">
              <Icon :size="16" name="Eye"/>
            </button>
          </article>
        </template>
      </div>
    </PageState>
    <Pagination v-if="!loading&&!loadError" v-model:page="page" v-model:page-size="pageSize" :loading="loading"
                :total="total"/>
  </div>
  <Modal v-if="connector" :title="connector.version?'编辑认证连接器':'新建认证连接器'" :busy="saving" :draft="connector" wide @close="connector=undefined" v-slot="{close}">
    <form class="auth-form" @submit.prevent="saveConnector"><fieldset :disabled="saving">
      <section class="auth-form-section"><h3>业务系统</h3>
        <div class="form-grid">
          <label class="field"><span>业务系统</span>
            <UiSelect v-model="connector.id" :disabled="!!connector.version" required>
              <option disabled value="">请选择已登记业务</option>
              <option v-for="business in availableBusinesses" :key="business.id" :value="business.id">{{
                  business.name
                }}（{{ business.id }}）
              </option>
            </UiSelect>
          </label>
          <label class="field"><span>系统名称</span><input v-model="connector.name" maxlength="160" placeholder="投资管理系统"
                                                           required></label>
        </div>
      </section>
      <section class="auth-form-section"><h3>服务端校验</h3>
        <div class="form-grid">
          <label class="field span-2"><span>票据校验接口</span><input v-model="connector.verifyUrl" placeholder="https://business.example.com/internal/sso/agent/verify-ticket" required
                                                                      type="url"></label>
          <label class="field"><span>请求超时（秒）</span><input v-model.number="connector.timeoutSeconds" max="30"
                                                               min="1" required type="number"></label>
        </div>
      </section>
      <section class="auth-form-section"><h3>组织归属</h3>
        <div class="form-grid">
          <label class="field"><span>组织接入方式</span>
            <UiSelect v-model="connector.organizationBindingMode">
              <option value="NEW_ROOT">新建系统顶级组织</option>
              <option value="EXISTING_ORG">绑定已有顶级组织</option>
            </UiSelect>
          </label>
          <div v-if="connector.organizationBindingMode==='EXISTING_ORG'" class="field span-2"><span>平台顶级组织</span>
            <button :aria-expanded="rootPicker" :disabled="saving" aria-haspopup="dialog"
                    class="button auth-root-trigger" type="button" @click="openRootPicker">
              {{ connector.rootOrgName || connector.rootOrgId || '选择顶级组织' }}
            </button>
            <input :disabled="saving" :value="connector.rootOrgId" aria-label="平台顶级组织"
                   class="auth-root-validation" required tabindex="-1" @invalid.prevent="openRootPicker">
          </div>
        </div>
        <p class="hint">已有组织保留名称和父级；新建顶级组织使用系统名称。完成首次认证后，根绑定固定。</p></section>
      <p v-if="saveError" class="text-danger" role="alert">{{ saveError }}</p>
      <div class="editor-actions">
        <button class="button" type="button" @click="close">取消</button>
        <button :disabled="saving" class="button primary" type="submit">
          {{ saving ? '正在保存…' : '保存连接器' }}
        </button>
      </div>
    </fieldset></form>
  </Modal>
  <Modal v-if="rootPicker&&connector" title="选择顶级组织" @close="closeRootPicker">
    <div class="auth-root-picker">
      <form class="auth-root-toolbar" @submit.prevent="searchRoots">
        <label class="field auth-root-search-field">
          <span>组织名称或标识</span>
          <span class="auth-root-search-input">
            <Icon :size="15" aria-hidden="true" name="Search"/>
            <input v-model="rootSearch" autocomplete="off" placeholder="搜索顶级组织" type="search">
          </span>
        </label>
        <button :disabled="rootLoading" class="button primary auth-root-search-button" type="submit">
          <Icon :size="15" name="Search"/>
          {{ rootLoading ? '查询中…' : '查询' }}
        </button>
      </form>
      <div class="auth-root-results-heading">
        <div><strong>可选顶级组织</strong><span>选择后将作为外部组织树的归属根节点</span></div>
        <span class="auth-root-count">{{ rootTotal }} 个</span>
      </div>
      <PageState :error="rootError" :loading="rootLoading" @retry="loadRoots">
        <EmptyState v-if="!rootItems.length" description="调整搜索条件后重试。" icon="Building2"
                    title="暂无可选顶级组织"/>
        <ul v-else class="auth-root-list">
          <li v-for="item in rootItems" :key="item.id">
            <button :aria-label="`选择${item.name}`" :aria-pressed="connector.rootOrgId===item.id"
                    class="auth-root-option"
                    type="button" @click="chooseRoot(item)">
              <span class="auth-root-option-icon"><Icon :size="17" aria-hidden="true" name="Building2"/></span>
              <span class="auth-root-option-copy"><strong>{{ item.name }}</strong><small>{{ item.id }}</small></span>
              <span v-if="connector.rootOrgId===item.id" class="auth-root-option-state"><Icon :size="15"
                                                                                              aria-hidden="true"
                                                                                              name="Check"/><span>当前选择</span></span>
              <span v-else aria-hidden="true" class="auth-root-option-state auth-root-option-state--empty"></span>
            </button>
          </li>
        </ul>
      </PageState>
      <Pagination v-model:page="rootPage" v-model:page-size="rootPageSize" :loading="rootLoading"
                  :page-sizes="[13,20,50]"
                  :total="rootTotal"/>
    </div>
    <template #footer>
      <button class="button" type="button" @click="closeRootPicker">取消</button>
    </template>
  </Modal>
  <Modal v-if="entry" :title="entry.version?'编辑认证入口':'新建认证入口'" :busy="saving" :draft="{entry,allowlistText}" wide @close="entry=undefined" v-slot="{close}">
    <form class="auth-form" @submit.prevent="saveEntry">
      <fieldset :disabled="saving">
        <section class="auth-form-section"><h3>入口与连接</h3>
          <div class="form-grid">
            <label class="field"><span>认证入口标识</span><input v-model="entry.id" :disabled="!!entry.version"
                                                                 maxlength="80" pattern="[a-z][a-z0-9-]{0,79}"
                                                                 placeholder="investment"
                                                                 required></label>
            <label class="field"><span>业务系统</span>
              <UiSelect v-model="entry.connectorId" :disabled="!!entry.version" required>
                <option disabled value="">请选择已配置业务</option>
                <option v-for="business in businessSystems.filter(item=>item.configured)" :key="business.id"
                        :value="business.id">{{ business.name }}（{{ business.id }}）
                </option>
              </UiSelect>
            </label>
            <label class="auth-check span-2"><input v-model="entry.enabled" type="checkbox">启用认证入口</label>
          </div>
        </section>
        <section class="auth-form-section"><h3>浏览器票据</h3>
          <div class="form-grid">
            <label class="field"><span>浏览器票据位置</span>
              <UiSelect v-model="entry.credentialLocation">
                <option value="QUERY">查询参数</option>
                <option value="HEADER">请求头</option>
                <option value="COOKIE">Cookie</option>
                <option value="FORM">表单（POST）</option>
                <option value="JSON">JSON（POST）</option>
              </UiSelect>
            </label>
            <label class="field"><span>票据字段名</span><input v-model="entry.credentialName" maxlength="80"
                                                               required></label>
          </div>
          <p v-if="entry.credentialLocation==='HEADER'||entry.credentialLocation==='COOKIE'" class="hint">
            普通链接无法自行附加请求头；Cookie 也只会发送给适用域名。需由同源网关或已约定的浏览器请求配合。</p></section>
        <section class="auth-form-section"><h3>站内目标</h3>
          <div class="form-grid">
            <label class="field span-2"><span>默认进入页面</span><input v-model="entry.defaultTarget" placeholder="/workbench"
                                                                        required></label>
            <label class="field span-2"><span>允许进入的站内页面（每行一个）</span><textarea v-model="allowlistText"
                                                                                           placeholder="/workbench&#10;/agents/*" required
                                                                                           rows="4"></textarea><small>支持完整路径和以
              /* 结尾的路径前缀。</small></label>
          </div>
        </section>
        <p v-if="saveError" class="text-danger" role="alert">{{ saveError }}</p>
        <div class="editor-actions">
          <button class="button" type="button" @click="close">取消</button>
          <button :disabled="saving" class="button primary" type="submit">{{
              saving ? '正在保存…' : '保存入口'
            }}
          </button>
        </div>
      </fieldset>
    </form>
  </Modal>
  <Modal v-if="detail" title="认证记录详情" wide @close="detail=undefined"><dl class="auth-details"><template v-for="(value,key) in detail" :key="key"><template v-if="value!==null&&key!=='before'&&key!=='after'"><dt>{{ detailLabels[String(key)]||key }}</dt><dd>{{ key==='outcome'?resultLabel(String(value)):key==='createdAt'||key==='updatedAt'?formatTime(String(value)):value }}</dd></template></template></dl><template v-if="tab==='config-events'"><h3>变更前</h3><pre>{{ JSON.stringify(detail.before,null,2) }}</pre><h3>变更后</h3><pre>{{ JSON.stringify(detail.after,null,2) }}</pre></template></Modal>
</template>

<style scoped>
.auth-root-trigger {
  justify-content: space-between;
  overflow-wrap: anywhere
}

.auth-root-validation {
  position: absolute;
  opacity: 0;
  pointer-events: none;
  width: 1px;
  height: 1px
}

.auth-root-list {
  list-style: none;
  margin: 0;
  padding: 0;
  overflow: hidden;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface)
}

.auth-root-picker {
  min-width: 0
}

.auth-root-toolbar {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  padding: 14px;
  margin: -2px 0 18px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--soft)
}

.auth-root-search-field {
  flex: 1;
  min-width: 0;
  gap: 7px;
  margin: 0
}

.auth-root-search-input {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 40px;
  padding: 0 11px;
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  color: var(--muted);
  transition: border-color .15s, box-shadow .15s
}

.auth-root-search-input:focus-within {
  border-color: var(--primary);
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--primary) 12%, transparent)
}

.auth-root-search-input input {
  width: 100%;
  min-width: 0;
  min-height: 38px;
  padding: 8px 0;
  border: 0 !important;
  background: transparent;
  box-shadow: none !important
}

.auth-root-search-input input:focus {
  border: 0 !important;
  box-shadow: none !important
}

.auth-root-search-button {
  min-height: 40px
}

.auth-root-results-heading {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px
}

.auth-root-results-heading > div {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0
}

.auth-root-results-heading strong {
  color: var(--text);
  font-size: 13px;
  font-weight: 600
}

.auth-root-results-heading > div > span {
  color: var(--muted);
  font-size: 11px;
  line-height: 1.5
}

.auth-root-count {
  flex-shrink: 0;
  padding: 3px 8px;
  border: 1px solid color-mix(in srgb, var(--primary) 22%, var(--border));
  border-radius: 999px;
  background: var(--primary-soft);
  color: var(--primary-ink);
  font-size: 11px;
  white-space: nowrap
}

.auth-root-list li + li {
  border-top: 1px solid var(--border)
}

.auth-root-option {
  display: grid;
  grid-template-columns: 34px minmax(0, 1fr) auto;
  align-items: center;
  gap: 11px;
  width: 100%;
  min-height: 68px;
  padding: 12px 14px;
  text-align: left;
  background: transparent;
  color: var(--text);
  transition: background .15s, color .15s
}

.auth-root-option:hover {
  background: var(--soft)
}

.auth-root-option-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  border-radius: 8px;
  background: var(--primary-soft);
  color: var(--primary)
}

.auth-root-option-copy {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0
}

.auth-root-option-copy strong {
  overflow-wrap: anywhere;
  color: var(--text);
  font-size: 13px;
  font-weight: 550;
  line-height: 1.45
}

.auth-root-option-copy small {
  overflow-wrap: anywhere;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.4
}

.auth-root-option-state {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 5px;
  min-width: 68px;
  color: var(--primary);
  font-size: 11px;
  line-height: 1.4;
  white-space: nowrap
}

.auth-root-option-state--empty {
  visibility: hidden
}

.auth-root-option[aria-pressed="true"] {
  background: var(--primary-soft)
}

.auth-root-option[aria-pressed="true"] .auth-root-option-icon {
  background: var(--primary);
  color: var(--surface)
}

.auth-root-option:focus-visible {
  outline: 2px solid var(--primary);
  outline-offset: -2px
}

.auth-root-picker :deep(.pagination) {
  padding: 14px 0 0;
  margin-top: 12px;
  border-top: 1px solid var(--border)
}

.auth-integrations {
  width: 100%;
  max-width: none;
  min-width: 0
}

.auth-tabs {
  display: flex;
  gap: 24px;
  overflow-x: auto;
  border-bottom: 1px solid var(--border);
  margin-bottom: 20px;
  scrollbar-width: thin
}

.auth-tabs button {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-height: 46px;
  padding: 11px 2px;
  background: transparent;
  color: var(--muted);
  white-space: nowrap;
  font-size: 13px;
  border-bottom: 2px solid transparent
}

.auth-tabs button:hover {
  color: var(--text)
}

.auth-tabs button.active {
  color: var(--primary-ink);
  border-bottom-color: var(--primary);
  font-weight: 600
}

.auth-tabs button:focus-visible {
  outline: 2px solid var(--primary);
  outline-offset: -3px
}

.auth-toolbar {
  display: flex;
  align-items: flex-end;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 18px
}

.auth-toolbar--refresh {
  justify-content: flex-end
}

.auth-toolbar .field {
  flex: 0 1 320px;
  min-width: 200px;
  margin: 0
}

.auth-toolbar .button {
  min-height: 40px
}

.auth-toolbar input {
  min-height: 40px
}

.auth-toolbar :deep(.ui-select-trigger) {
  min-height: 40px
}

.auth-list {
  overflow: hidden;
  border: 1px solid var(--border);
  border-radius: 8px;
  background: var(--surface)
}

.auth-list-head, .auth-row {
  display: grid;
  grid-template-columns:minmax(0, 1.35fr) minmax(0, 1.2fr) minmax(0, 1.4fr) 112px 40px;
  column-gap: 20px;
  align-items: center
}

.auth-list-head {
  min-height: 40px;
  padding: 9px 18px;
  border-bottom: 1px solid var(--border);
  background: var(--soft);
  color: var(--muted);
  font-size: 12px
}

.auth-row {
  min-height: 88px;
  padding: 15px 18px;
  border-bottom: 1px solid var(--border)
}

.auth-row:last-child {
  border-bottom: 0
}

.auth-row:hover {
  background: var(--soft)
}

.auth-cell {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
  overflow-wrap: anywhere
}

.auth-cell strong {
  color: var(--text);
  font-size: 14px;
  font-weight: 600;
  line-height: 1.45
}

.auth-cell code, .auth-meta {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5
}

.auth-value {
  color: var(--text-secondary);
  font-size: 13px;
  line-height: 1.5
}

.auth-truncate {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap
}

.auth-row-status {
  justify-self: start
}

.auth-status-toggle {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-width: 96px;
  min-height: 34px;
  padding: 6px 10px;
  border: 1px solid var(--border);
  border-radius: 999px;
  background: var(--surface);
  color: var(--muted);
  font-size: 12px;
  line-height: 20px;
  white-space: nowrap;
  transition: background .15s, border-color .15s, color .15s, box-shadow .15s
}

.auth-status-toggle:hover:not(:disabled) {
  border-color: color-mix(in srgb, var(--primary) 35%, var(--border));
  background: var(--primary-soft);
  color: var(--primary)
}

.auth-status-toggle.enabled {
  border-color: color-mix(in srgb, var(--success) 32%, var(--border));
  background: var(--success-soft);
  color: var(--success)
}

.auth-status-toggle:focus-visible {
  outline: 2px solid var(--primary);
  outline-offset: 2px
}

.auth-row-action {
  width: 36px;
  height: 36px;
  border: 1px solid var(--border);
  background: var(--surface)
}

.auth-list-head--event, .auth-row--event {
  grid-template-columns:minmax(0, 1fr) minmax(0, 1.2fr) minmax(0, 1.4fr) 40px
}

.auth-form fieldset {
  padding: 0;
  border: 0;
  min-width: 0
}

.auth-form-section {
  padding-bottom: 24px;
  margin-bottom: 24px;
  border-bottom: 1px solid var(--border)
}

.auth-form-section:last-of-type {
  padding-bottom: 0;
  margin-bottom: 0;
  border-bottom: 0
}

.auth-form-section h3 {
  margin: 0 0 17px;
  color: var(--text);
  font-size: 15px;
  font-weight: 600
}

.auth-form .form-grid {
  gap: 17px 18px
}

.auth-form .field {
  margin: 0
}

.auth-form .field input, .auth-form .field textarea {
  min-height: 40px
}

.auth-form :deep(.ui-select-trigger) {
  min-height: 40px
}

.auth-check {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 44px;
  color: var(--text-secondary);
  font-size: 13px
}

.auth-check input {
  width: 18px;
  height: 18px
}

.auth-form details {
  padding: 0;
  margin-top: 16px;
  border-top: 1px solid var(--border)
}

.auth-form summary {
  min-height: 40px;
  padding: 11px 0;
  margin: 0;
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550
}

.auth-form .hint {
  margin: 10px 0 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.7
}

.auth-form details .hint {
  margin: 2px 0 12px
}

.auth-details {
  display: grid;
  grid-template-columns:150px minmax(0, 1fr);
  gap: 0 18px;
  font-size: 13px
}

.auth-details dt, .auth-details dd {
  padding: 10px 0;
  border-bottom: 1px solid var(--border)
}

.auth-details dt {
  color: var(--muted)
}

.auth-details dd {
  margin: 0;
  color: var(--text);
  overflow-wrap: anywhere
}

pre {
  overflow: auto;
  max-height: 400px;
  padding: 16px;
  border-radius: 6px;
  background: var(--soft);
  font-size: 12px
}

@media (max-width: 1100px) {
  .auth-list-head {
    display: none
  }

  .auth-row {
    grid-template-columns:minmax(0, 1fr) auto;
    grid-template-areas:'primary status' 'secondary action' 'tertiary tertiary';
    row-gap: 8px
  }

  .auth-primary {
    grid-area: primary
  }

  .auth-secondary {
    grid-area: secondary
  }

  .auth-tertiary {
    grid-area: tertiary
  }

  .auth-row-status {
    grid-area: status
  }

  .auth-status-toggle {
    min-width: 92px
  }

  .auth-row-action {
    grid-area: action;
    justify-self: end
  }

  .auth-row--event {
    grid-template-areas:'primary action' 'secondary secondary' 'tertiary tertiary'
  }
}

@media (max-width: 600px) {
  .auth-root-toolbar {
    flex-direction: column;
    align-items: stretch;
    gap: 10px;
    padding: 12px;
    margin-bottom: 16px
  }

  .auth-root-search-button {
    width: 100%
  }

  .auth-root-results-heading {
    align-items: flex-start;
    flex-direction: column;
    gap: 7px
  }

  .auth-root-option {
    grid-template-columns: 30px minmax(0, 1fr) auto;
    gap: 10px;
    min-height: 64px;
    padding: 11px 12px
  }

  .auth-root-option-icon {
    width: 30px;
    height: 30px
  }

  .auth-tabs {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 2px;
    overflow: visible;
    margin-bottom: 18px;
    padding: 3px;
    border: 1px solid var(--border);
    border-radius: 6px;
    background: var(--surface)
  }

  .auth-tabs button {
    justify-content: center;
    min-height: 40px;
    padding: 8px 4px;
    border: 0;
    border-radius: 4px
  }

  .auth-tabs button.active {
    border: 0;
    background: var(--primary-soft)
  }

  .auth-toolbar .field {
    flex: 1 1 100%;
    min-width: 0
  }

  .auth-toolbar .button {
    min-height: 40px
  }

  .auth-row {
    grid-template-columns: minmax(0, 1fr) auto auto;
    grid-template-areas: 'primary status action' 'secondary secondary secondary' 'tertiary tertiary tertiary';
    padding: 15px;
    column-gap: 10px
  }

  .auth-row--event {
    grid-template-areas: 'primary primary action' 'secondary secondary secondary' 'tertiary tertiary tertiary'
  }

  .auth-row-action {
    width: 40px;
    height: 40px
  }

  .auth-status-toggle {
    min-height: 40px
  }

  .auth-truncate {
    white-space: normal;
    overflow-wrap: anywhere
  }

  .auth-form .form-grid {
    grid-template-columns:minmax(0, 1fr)
  }

  .auth-form .span-2 {
    grid-column: 1
  }

  .auth-details {
    grid-template-columns:minmax(0, 1fr)
  }

  .auth-details dt {
    padding-bottom: 0;
    border-bottom: 0
  }

  .auth-details dd {
    padding-top: 4px
  }
}
</style>
