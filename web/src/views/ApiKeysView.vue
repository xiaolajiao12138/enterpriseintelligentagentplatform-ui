<script setup lang="ts">
// API Key 明文只保留在创建或轮换后的当前页面内存中，页面关闭即不可回看。
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import EmptyState from '../components/EmptyState.vue'
import PageState from '../components/PageState.vue'
import Pagination from '../components/Pagination.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import OrganizationPicker from '../components/OrganizationPicker.vue'
import {api, apiPage, report, writeClipboard} from '../lib/api'
import {lookupOrganizations} from '../lib/organizations'
import {toast} from '../lib/state'
import type {Json, Organization} from '../lib/types'
import {formatDate, listData} from '../lib/types'

interface ApiKey extends Json {
  id: string;
  name: string;
  ownerOrgId: string;
  description?: string;
  expiresAt?: string;
  enabled: boolean;
  apiScopes?: string[];
  bundleIds: string[];
  recordVersion: number;
  secretPrefix: string;
  status: string;
  createdAt?: string;
  updatedAt?: string
}

const keys = ref<ApiKey[]>([]), organizationNames = ref<Record<string, string>>({}),
    bundles = ref<Json[]>([])
const loading = ref(false), error = ref(''), saving = ref(false), query = ref(''), statusFilter = ref('ALL'),
    form = ref<Json>(), formError = ref(''), secret = ref(''), secretTitle = ref(''), secretCopied = ref(false)
const page=ref(1),pageSize=ref(20),total=ref(0)
let generation=0,metadataGeneration=0,searchTimer:ReturnType<typeof setTimeout>|undefined
// 主列表按服务端筛选分页；生成号使快速筛选与翻页的迟到响应失效。
async function loadKeys() { const current = ++generation; loading.value = true; error.value = ''; try {
    const result = await apiPage<ApiKey>('/api-keys', { page: page.value, pageSize: pageSize.value, q: query.value, status: statusFilter.value });
    if (current !== generation)
        return;
  const organizations = await lookupOrganizations(result.items.map(item => item.ownerOrgId));
  if (current !== generation)
    return;
  rememberOrganizations(organizations);
    keys.value = result.items;
    total.value = result.total;
    page.value = result.page;
    pageSize.value = result.pageSize;
    if (!result.items.length && result.page > Math.max(1, result.totalPages)) {
        page.value = Math.max(1, result.totalPages);
        if (result.total > 0)
            await loadKeys();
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
// 文本搜索防抖，任何筛选变化都返回第一页并立即作废旧请求。
function resetKeys(delay = 0) { page.value = 1; ++generation; clearTimeout(searchTimer); if (delay)
    searchTimer = setTimeout(() => void loadKeys(), delay);
else
    void loadKeys(); }
// 按新页码请求服务端列表，不对本地数组截取。
function changePage(value: number) { page.value = value; void loadKeys(); }
// 调整每页数量时返回第一页，并重新请求服务端。
function changePageSize(value: number) { pageSize.value = value; resetKeys(); }
watch(query,()=>resetKeys(250),{flush:'sync'})
watch(statusFilter,()=>resetKeys(),{flush:'sync'})
onBeforeUnmount(()=>{++generation;++metadataGeneration;clearTimeout(searchTimer)})
const bundleNames=(ids:string[])=>ids.map(id=>bundles.value.find(item=>item.id===id)?.name||id)
const bundleResourceCount = (bundle: Json) => Array.isArray(bundle.resourceIds) ? bundle.resourceIds.length : 0
const bundleHasUnavailableMembers = (bundle: Json) => Array.isArray(bundle.unavailableResourceIds) && bundle.unavailableResourceIds.length > 0
// 保留并展示已失效的绑定，避免编辑时无法从 Key 的部分更新请求中移除。
const unavailableBundleIds=computed(()=>((form.value?.bundleIds||[]) as string[]).filter(id=>!bundles.value.some(bundle=>bundle.id===id)))
function removeUnavailableBundle(id:string){if(form.value)form.value.bundleIds=(form.value.bundleIds as string[]).filter(item=>item!==id)}
function localDateTime(value?:string){if(!value)return '';const date=new Date(value);date.setMinutes(date.getMinutes()-date.getTimezoneOffset());return date.toISOString().slice(0,16)}

// 资源包只作为表单候选；组织名仅回显当前页的所属组织。
async function load() { clearTimeout(searchTimer); const current = ++metadataGeneration; const listRequest = loadKeys(); try {
  const values = await api<any>('/resource-bundles').then(value => listData(value));
    if (current === metadataGeneration)
      bundles.value = values;
}
catch (cause) {
    if (current === metadataGeneration)
        report(cause);
} await listRequest; }
onMounted(load)

function rememberOrganizations(items: Organization[]) {
  organizationNames.value = {...organizationNames.value, ...Object.fromEntries(items.map(item => [item.id, item.name]))}
}

function edit(item?: ApiKey) {
  formError.value = '';
  form.value = item ? {...JSON.parse(JSON.stringify(item)), expiresAt: localDateTime(item.expiresAt)} : {
    name: '',
    ownerOrgId: '',
    description: '',
    expiresAt: '',
    bundleIds: [],
    enabled: true
  }
}

function selectedBundle(id: string) {
  return ((form.value?.bundleIds || []) as string[]).includes(id)
}

function closeEditor() {
  if (!saving.value) {
    form.value = undefined;
    formError.value = ''
  }
}

async function save() {
  if (!form.value) return;
  saving.value = true;
  formError.value = '';
  try {
    const value = form.value;
    const payload = {
      name: value.name,
      ownerOrgId: value.ownerOrgId,
      description: value.description || '',
      expiresAt: value.expiresAt ? new Date(value.expiresAt).toISOString() : null,
      bundleIds: value.bundleIds || [],
      enabled: value.enabled, ...(value.id ? {recordVersion: value.recordVersion} : {})
    };
    const result = await api<ApiKey & {
      secret?: string
    }>(value.id ? `/api-keys/${value.id}` : '/api-keys', value.id ? 'PUT' : 'POST', payload);
    if (value.id) toast('API Key 已更新'); else if (result?.secret) showSecret(result.secret, '新 API Key 已创建'); else throw new Error('创建接口未返回一次性 secret');
    form.value = undefined;
    await load()
  } catch (cause) {
    formError.value = (cause as Error).message;
    report(cause)
  } finally {
    saving.value = false
  }
}
function showSecret(value:string,title:string){secret.value=value;secretTitle.value=title;secretCopied.value=false}
async function rotate(item:ApiKey){saving.value=true;try{const result=await api<{secret:string}>(`/api-keys/${item.id}/rotate`,'POST',{});if(!result?.secret)throw new Error('轮换接口未返回一次性 secret');showSecret(result.secret,`「${item.name}」的新 secret`);await load()}catch(cause){report(cause)}finally{saving.value=false}}
async function setEnabled(item:ApiKey,enabled:boolean){saving.value=true;try{await api(`/api-keys/${item.id}`,'PUT',{enabled,recordVersion:item.recordVersion});toast(enabled?'API Key 已启用':'API Key 已停用');await load()}catch(cause){report(cause)}finally{saving.value=false}}

async function revoke(item: ApiKey) {
  saving.value = true;
  try {
    await api(`/api-keys/${item.id}/revoke`, 'POST');
    toast('API Key 已吊销');
    await load()
  } catch (cause) {
    report(cause)
  } finally {
    saving.value = false
  }
}

async function deleteKey(item: ApiKey) {
  saving.value = true;
  try {
    await api(`/api-keys/${item.id}`, 'DELETE');
    toast('API Key 已删除');
    await load()
  } catch (cause) {
    report(cause)
  } finally {
    saving.value = false
  }
}
async function copySecret(){if(!secret.value)return;try{await writeClipboard(secret.value);secretCopied.value=true;toast('Secret 已复制')}catch(cause){report(cause)}}
function closeSecret(){secret.value='';secretTitle.value='';secretCopied.value=false}
</script>
<template>
  <div class="credential-heading">
    <div><span class="eyebrow">PLATFORM API ACCESS</span>
      <h1>API Key 管理</h1>
      <p>按组织签发独立服务身份，业务接口全部开放，调用时按资源权限实时校验</p></div>
    <button class="button primary" @click="edit()">
      <Icon name="Plus"/>
      创建 API Key
    </button>
  </div>
  <div class="notice-box key-intro"><span class="key-security-symbol"><Icon name="LockKeyhole" :size="22" /></span><div><strong>一次签发 · 受控保存</strong><p>Secret 仅在创建或轮换响应中展示一次，不保存到浏览器持久存储，也不会写入页面日志。请立即复制到调用方的安全配置中；关闭后无法查看原文。</p></div></div>
  <section class="panel credential-register"><div class="credential-register-title"><div><span class="eyebrow">CREDENTIAL REGISTER</span><h2>服务凭证</h2></div><span class="count-badge">{{ total }} 个匹配 Key</span></div><div class="toolbar key-filters"><div class="search-input"><Icon name="Search" :size="16" /><input v-model="query" aria-label="搜索 API Key" placeholder="搜索名称、组织或展示前缀"></div><UiSelect v-model="statusFilter" class="compact-select" aria-label="API Key 状态"><option value="ALL">全部状态</option><option v-for="status in ['ACTIVE','DISABLED','EXPIRED','REVOKED']" :key="status" :value="status">{{ status }}</option></UiSelect><button class="button small" @click="load"><Icon name="RefreshCw" :size="14" />刷新</button></div>
    <PageState :error="error" :loading="loading" @retry="load">
      <EmptyState v-if="!keys.length" description="创建独立的服务身份，并为其绑定可用资源包。"
                  icon="KeyRound" title="没有匹配的 API Key"/>
      <div v-else class="credential-list">
        <article v-for="item in keys" :key="item.id" class="credential-card">
          <header><span class="credential-symbol"><Icon :size="20" name="KeyRound"/></span>
            <div class="credential-name"><h3>{{ item.name }}</h3>
              <p>{{ item.description || '无说明' }}</p></div>
            <span :class="item.status==='ACTIVE'?'status-published':item.status==='REVOKED'?'status-disabled':'status-draft'"
                  class="badge">{{
                item.status
              }}</span></header>
          <div class="credential-body">
            <div class="credential-identity"><span class="credential-label">凭证标识</span><code>{{
                item.secretPrefix
              }}…</code><small>{{ item.id }}</small>
              <p>{{ organizationNames[item.ownerOrgId] || item.ownerOrgId }}</p></div>
            <div class="credential-access"><span class="credential-label">接口能力</span>
              <div class="access-summary">
                <Icon :size="14" name="Globe2"/>
                <strong>全部业务接口</strong></div>
              <small>请求会按资源存在性、发布状态和资源包绑定实时校验</small>
            </div>
            <div><span class="credential-label">资源包绑定</span>
              <div class="credential-tags"><span v-for="name in bundleNames(item.bundleIds)" :key="name" class="badge">{{
                  name
                }}</span><span v-if="!item.bundleIds?.length" class="text-muted">无</span></div>
            </div>
          </div>
          <footer><span class="credential-expiry"><Icon :size="14" name="CalendarClock"/>{{
              item.expiresAt ? `有效至 ${formatDate(item.expiresAt)}` : '永不过期'
            }}</span>
            <div class="key-actions">
              <button class="text-button" @click="edit(item)">
                <Icon :size="13" name="Pencil"/>
                编辑
              </button>
              <button :disabled="saving||item.status==='REVOKED'" class="text-button" @click="rotate(item)">
                <Icon :size="13" name="RefreshCw"/>
                轮换
              </button>
              <button :disabled="saving||item.status==='REVOKED'" class="text-button"
                      @click="setEnabled(item,!item.enabled)">{{ item.enabled ? '停用' : '启用' }}
              </button>
              <ConfirmAction v-if="item.status!=='REVOKED'" :disabled="saving" label="吊销"
                             message="吊销后该 Key 的服务身份立即失效，但仍会保留在列表和审计中，不能通过启用恢复。"
                             @confirm="revoke(item)"/>
              <ConfirmAction :disabled="saving" label="删除"
                             message="删除后该 API Key 立即失效，并从管理列表隐藏；底层仍保留审计和历史关系，不能恢复。"
                             @confirm="deleteKey(item)"/>
            </div>
          </footer>
        </article>
      </div>
      <Pagination :loading="loading" :page="page" :page-size="pageSize" :total="total" @update:page="changePage"
                  @update:page-size="changePageSize"/>
    </PageState>
  </section>
  <details class="panel integration-panel">
    <summary>
      <Icon name="Braces"/>
      <span><strong>接入说明</strong><small>业务接口均可调用，资源权限由服务端实时判断</small></span>
      <Icon :size="16" name="ChevronDown"/>
    </summary>
    <div class="panel-content">
      <div class="access-rule">
        <Icon :size="18" name="ShieldCheck"/>
        <div><strong>业务接口全开放 · 资源级校验</strong>
          <p>API Key 不再配置接口范围。请求携带资源 ID 时，服务端会检查资源是否存在、已发布、未停用，并且仍属于该 Key
            的有效资源包；组织/人员目录和内部能力目录等平台治理接口仍要求真人会话；不满足条件会返回明确的权限或资源错误。</p>
        </div>
      </div>
      <p>将一次性 secret 放入调用方的密钥管理配置中，通过 Bearer 头调用开放 API；示例只使用占位符。</p>
      <pre class="result-block">curl "$PLATFORM_API_BASE/api/resources?action=USE" \
  -H "Authorization: Bearer &lt;API_KEY_SECRET&gt;"</pre>
    </div>
  </details>
  <Modal v-if="form" v-slot="{ close }" :busy="saving" :draft="form" :title="form.id?'编辑 API Key':'创建 API Key'" wide
         @close="closeEditor">
    <form class="key-editor-form" @submit.prevent="save"><!-- 保存期间冻结表单，不接收尚未包含在本次请求中的后续修改。 -->
      <fieldset :disabled="saving">
        <div class="editor-intro"><span class="editor-intro-icon"><Icon :size="21" name="KeyRound"/></span>
          <div><span class="eyebrow">SERVICE IDENTITY</span>
            <p>{{ form.id ? '更新服务身份和资源访问范围' : '为业务系统签发独立服务身份' }}</p></div>
          <code v-if="form.id" class="editor-id">{{ form.id }}</code></div>
        <section class="key-editor-section">
          <div class="section-heading"><span class="section-index">01</span>
            <div><h3>基础信息</h3>
              <p>用于识别调用方和归属组织</p></div>
          </div>
          <div class="form-grid"><label class="field"><span>名称</span><input v-model="form.name" maxlength="160"
                                                                              placeholder="例如：项目管理系统" required></label>
            <div class="field"><span>所属组织</span>
              <OrganizationPicker v-model="form.ownerOrgId" :disabled="saving" label="所属组织" required
                                  @selected="rememberOrganizations"/>
            </div>
            <label class="field span-2"><span>说明 <small class="field-optional">可选</small></span><textarea
                v-model="form.description" maxlength="1000" placeholder="说明这个 Key 由哪个系统使用，以及用途是什么"
                rows="2"></textarea></label></div>
        </section>
        <section class="key-editor-section">
          <div class="section-heading"><span class="section-index">02</span>
            <div><h3>接口能力</h3>
              <p>业务接口统一开放，按资源进行实时校验</p></div>
          </div>
          <div class="key-access-banner"><span class="key-access-icon"><Icon :size="20" name="Globe2"/></span>
            <div><strong>全部业务接口开放</strong>
              <p>无需选择接口范围。每次请求仍会检查资源是否存在、已发布、未停用，以及是否属于此 Key
                绑定的有效资源包；身份目录等平台治理接口要求真人会话。</p></div>
            <span class="badge status-published">已启用</span></div>
        </section>
        <fieldset class="key-editor-section key-bundle-section">
          <legend class="section-heading"><span class="section-index">03</span><span><strong>资源包</strong><small>只有绑定包中的有效资源可以被此 Key 使用</small></span>
          </legend>
          <div v-if="!bundles.length" class="empty-bundle-state">
            <Icon :size="18" name="PackageOpen"/>
            <span>当前没有可管理的资源包，请先创建资源包。</span></div>
          <div v-else class="bundle-choice-grid"><label v-for="bundle in bundles" :key="bundle.id"
                                                        :class="{selected:selectedBundle(bundle.id)}"
                                                        class="bundle-choice"><input v-model="form.bundleIds"
                                                                                     :aria-label="`绑定资源包 ${bundle.name}`"
                                                                                     :value="bundle.id" type="checkbox"><span
              class="bundle-choice-mark"><Icon :name="selectedBundle(bundle.id) ? 'Check' : 'PackageOpen'" :size="17"/></span><span
              class="bundle-choice-copy"><strong>{{ bundle.name }}</strong><small>{{
              bundle.description || '未填写说明'
            }}</small><em>{{ bundleResourceCount(bundle) }} 个资源<span v-if="bundleHasUnavailableMembers(bundle)"> · 含已清理成员</span></em></span></label>
          </div>
          <div v-if="unavailableBundleIds.length" class="unavailable-bundles">
            <Icon :size="17" name="CircleAlert"/>
            <div><strong>发现已失效的绑定</strong>
              <p>这些资源包已不存在或当前不可见。移除后保存，服务端才会更新 Key 的绑定关系。</p><label
                  v-for="id in unavailableBundleIds" :key="id" class="unavailable-choice"><input
                  :aria-label="`移除已不存在的资源包 ${id}`" checked type="checkbox"
                  @change="removeUnavailableBundle(id)"><code>{{ id }}</code><span>移除</span></label></div>
          </div>
        </fieldset>
        <section class="key-editor-section">
          <div class="section-heading"><span class="section-index">04</span>
            <div><h3>生命周期</h3>
              <p>停用会立即阻止新请求，轮换用于遗失 secret 的场景</p></div>
          </div>
          <div class="lifecycle-grid"><label :class="{selected:form.enabled}" class="toggle-card"><input
              v-model="form.enabled" type="checkbox"><span class="toggle-indicator"><Icon
              :name="form.enabled ? 'Check' : 'Pause'" :size="16"/></span><span><strong>{{
              form.enabled ? '已启用' : '已停用'
            }}</strong><small>{{
              form.enabled ? '服务系统可以继续调用' : '所有调用会被拒绝'
            }}</small></span></label><label class="field"><span>有效期 <small
              class="field-optional">留空表示永不过期</small></span><input v-model="form.expiresAt"
                                                                           type="datetime-local"></label></div>
        </section>
        <p v-if="formError" class="notice-box text-danger editor-error" role="alert">
          <Icon name="CircleAlert"/>
          <span>{{ formError }}</span></p>
        <div class="editor-actions">
          <button class="button" type="button" @click="close">取消</button>
          <button :disabled="saving" class="button primary">
            <Icon v-if="saving" class="spin" name="LoaderCircle"/>
            {{ saving ? '正在保存…' : form.id ? '保存变更' : '创建并显示一次性 secret' }}
          </button>
        </div>
      </fieldset>
    </form>
  </Modal>
  <Modal v-if="secret" :title="secretTitle" @close="closeSecret"><div class="notice-box"><Icon name="CircleAlert" /><p>请将此 secret 保存到受控的部署密钥配置中。关闭窗口后页面不会保留它，也不能再次查看。</p></div><label class="field secret-field"><span>一次性 secret</span><textarea :value="secret" rows="3" readonly autocomplete="off" spellcheck="false"></textarea></label><div class="editor-actions"><button class="button" @click="closeSecret">关闭并清除</button><button class="button primary" @click="copySecret"><Icon name="Copy" />{{ secretCopied?'已复制，可再次复制':'复制 secret' }}</button></div></Modal>
</template>
<style scoped>
/* Key 页面展示脱敏身份元数据，secret 只存在于一次性结果对话框。 */
.key-intro{margin-bottom:17px}
.key-filters{flex-wrap:wrap}
.key-filters .search-input{flex:1;min-width:220px}
.key-actions{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.integration-panel{margin-top:18px}
.integration-panel .panel-content>p{color:var(--muted);font-size:12px;margin-bottom:14px}
.secret-field textarea{font-family:monospace;overflow-wrap:anywhere}
.result-block{overflow:auto}

@media (max-width: 700px) {
.key-actions{min-width:135px}
.key-filters .search-input{width:100%}
}


.credential-heading{display:flex;justify-content:space-between;align-items:center;gap:18px;margin-bottom:18px}
.credential-heading .eyebrow,.credential-register-title .eyebrow{font-size:10px;letter-spacing:1.6px;color:var(--accent-ink)}
.credential-heading p{font-size:13px;color:var(--muted);margin-top:8px;line-height:1.7}
.key-intro{padding:12px 16px;align-items:center;background:var(--accent-soft);border-color:var(--border);gap:12px}
.key-intro strong{display:block;color:var(--text);margin-bottom:4px}
.key-intro p{line-height:1.8}
.key-security-symbol{display:grid;place-items:center;width:34px;height:34px;flex:none;background:var(--surface);color:var(--accent-ink);border:1px solid var(--border);border-radius:9px}
.credential-register{overflow:hidden}
.credential-register-title{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:16px 18px 0}
.credential-register-title h2{font-size:16px;margin-top:3px}
.key-filters{min-height:0;padding:12px 18px;gap:8px;border-bottom:1px solid var(--border)}
.credential-list{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(100%,380px),1fr));gap:16px;padding:18px}

.credential-card {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--border);
  border-radius: 10px;
  min-width: 0;
  overflow: hidden
}
.credential-card header{display:flex;align-items:center;gap:11px;padding:14px 16px}
.credential-symbol{display:grid;place-items:center;width:36px;height:36px;flex:none;border-radius:9px;background:var(--primary-soft);color:var(--primary-ink)}
.credential-symbol svg{width:20px;height:20px}
.credential-name{min-width:0;flex:1}
.credential-name h3{font-size:15px;line-height:1.5;overflow-wrap:anywhere}
.credential-name p{font-size:12px;line-height:1.5;color:var(--muted);margin-top:3px;overflow-wrap:anywhere}
.credential-body{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px;padding:0 16px 14px}
.credential-identity{grid-column:1/-1;padding:10px 12px;background:var(--soft);border-radius:6px;overflow-wrap:anywhere}
.credential-label{display:block;font-size:11px;line-height:1.5;color:var(--muted);margin-bottom:4px}
.credential-identity code{font-size:12px;color:var(--text);font-weight:600}
.credential-identity small{display:block;font-size:11px;color:var(--muted);margin:3px 0}
.credential-identity p{font-size:12px;color:var(--text-secondary)}
.credential-tags{display:flex;flex-wrap:wrap;gap:4px;font-size:12px;overflow-wrap:anywhere}

.credential-access {
  min-width: 0
}

.credential-access > small {
  display: block;
  margin-top: 6px;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.55
}

.access-summary {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--primary-ink);
  font-size: 12px
}

.access-summary strong {
  font-weight: 650
}
.credential-card .badge{font-size:11px;line-height:16px;padding:3px 7px;border-radius:4px;max-width:100%;overflow-wrap:anywhere}
.credential-tags .badge{white-space:normal}
.credential-card header>.badge{flex-shrink:0}

.credential-card footer {
  margin-top: auto;
  padding: 10px 16px;
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 4px 10px;
  align-items: center;
  border-top: 1px solid var(--border);
  background: var(--soft)
}
.credential-expiry{display:flex;align-items:center;gap:6px;font-size:11px;color:var(--muted);overflow-wrap:anywhere}
.key-actions .text-button{min-height:32px}
.key-actions :deep(.button){min-height:32px;font-size:12px;padding:5px 9px}
.integration-panel{overflow:hidden}
.integration-panel summary{display:flex;align-items:center;gap:12px;padding:18px 22px;color:var(--text-secondary);cursor:pointer;list-style:none}
.integration-panel summary>span{flex:1;min-width:0}
.integration-panel summary strong,.integration-panel summary small{display:block}
.integration-panel summary strong{font-size:14px}
.integration-panel summary small{font-size:11px;color:var(--muted);margin-top:4px}
.integration-panel summary::-webkit-details-marker{display:none}
.integration-panel[open] summary{border-bottom:1px solid var(--border)}

.access-rule {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 14px 15px;
  margin-bottom: 14px;
  border: 1px solid var(--border);
  border-radius: 9px;
  background: var(--primary-soft);
  color: var(--primary-ink)
}

.access-rule > div {
  min-width: 0
}

.access-rule strong {
  display: block;
  font-size: 13px;
  color: var(--text)
}

.access-rule p {
  margin: 5px 0 0;
  color: var(--text-secondary);
  font-size: 12px;
  line-height: 1.7
}

.key-editor-form {
  display: grid;
  gap: 20px
}

.editor-intro {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 2px 0 4px;
  border-bottom: 1px solid var(--border);
  min-width: 0
}

.editor-intro-icon {
  display: grid;
  place-items: center;
  width: 40px;
  height: 40px;
  flex: none;
  border-radius: 11px;
  background: var(--primary-soft);
  color: var(--primary-ink)
}

.editor-intro .eyebrow {
  display: block;
  font-size: 10px;
  letter-spacing: 1.5px;
  color: var(--accent-ink)
}

.editor-intro p {
  margin-top: 4px;
  color: var(--muted);
  font-size: 12px
}

.editor-id {
  margin-left: auto;
  max-width: 220px;
  color: var(--muted);
  font-size: 10px;
  overflow-wrap: anywhere;
  text-align: right
}

.key-editor-section {
  border: 0;
  border-top: 1px solid var(--border);
  padding: 18px 0 0;
  margin: 0;
  min-width: 0
}

.section-heading {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  margin-bottom: 14px;
  min-width: 0
}

.section-heading h3 {
  font-size: 14px;
  line-height: 1.4
}

.section-heading p, .section-heading small {
  display: block;
  margin-top: 4px;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.6;
  font-weight: 400
}

.section-index {
  display: grid;
  place-items: center;
  width: 25px;
  height: 25px;
  flex: none;
  border-radius: 7px;
  background: var(--soft);
  color: var(--accent-ink);
  font-size: 10px;
  font-weight: 700;
  letter-spacing: .4px
}

.field-optional {
  margin-left: 4px;
  color: var(--muted);
  font-size: 10px;
  font-weight: 400
}

.key-access-banner {
  display: flex;
  align-items: flex-start;
  gap: 11px;
  padding: 14px 15px;
  border: 1px solid color-mix(in srgb, var(--primary) 32%, var(--border));
  border-radius: 10px;
  background: linear-gradient(135deg, var(--primary-soft), var(--surface));
  min-width: 0
}

.key-access-icon {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  flex: none;
  border-radius: 9px;
  background: var(--surface);
  color: var(--primary-ink);
  border: 1px solid var(--border)
}

.key-access-banner > div {
  flex: 1;
  min-width: 0
}

.key-access-banner strong {
  display: block;
  font-size: 13px
}

.key-access-banner p {
  margin-top: 5px;
  color: var(--text-secondary);
  font-size: 12px;
  line-height: 1.7
}

.key-access-banner .badge {
  flex: none
}

.key-bundle-section legend {
  width: 100%;
  padding: 0
}

.bundle-choice-grid {
  display: grid;
  grid-template-columns:repeat(2, minmax(0, 1fr));
  gap: 10px
}

.bundle-choice {
  position: relative;
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 13px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface);
  cursor: pointer;
  transition: border-color .16s ease, background .16s ease, box-shadow .16s ease
}

.bundle-choice:hover {
  border-color: var(--primary);
  box-shadow: 0 4px 14px color-mix(in srgb, var(--primary) 10%, transparent)
}

.bundle-choice:focus-within, .toggle-card:focus-within {
  outline: 2px solid color-mix(in srgb, var(--primary) 70%, transparent);
  outline-offset: 2px
}

.bundle-choice.selected {
  border-color: var(--primary);
  background: var(--primary-soft);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--primary) 22%, transparent)
}

.bundle-choice input {
  position: absolute;
  opacity: 0;
  pointer-events: none
}

.bundle-choice-mark {
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  flex: none;
  border-radius: 8px;
  background: var(--soft);
  color: var(--muted)
}

.bundle-choice.selected .bundle-choice-mark {
  background: var(--primary);
  color: var(--surface)
}

.bundle-choice-copy {
  display: grid;
  gap: 4px;
  min-width: 0
}

.bundle-choice-copy strong {
  font-size: 12px;
  overflow-wrap: anywhere
}

.bundle-choice-copy small, .bundle-choice-copy em {
  font-size: 11px;
  color: var(--muted);
  font-style: normal;
  line-height: 1.45;
  overflow-wrap: anywhere
}

.bundle-choice-copy em {
  color: var(--accent-ink)
}

.empty-bundle-state {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 13px;
  border: 1px dashed var(--border);
  border-radius: 9px;
  color: var(--muted);
  font-size: 12px
}

.unavailable-bundles {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  margin-top: 12px;
  padding: 12px 13px;
  border: 1px solid color-mix(in srgb, var(--danger) 32%, var(--border));
  border-radius: 9px;
  background: color-mix(in srgb, var(--danger) 6%, var(--surface));
  color: var(--danger)
}

.unavailable-bundles > div {
  min-width: 0
}

.unavailable-bundles strong {
  display: block;
  font-size: 12px
}

.unavailable-bundles p {
  margin-top: 4px;
  color: var(--text-secondary);
  font-size: 11px;
  line-height: 1.6
}

.unavailable-choice {
  display: flex;
  align-items: center;
  gap: 7px;
  margin-top: 8px;
  color: var(--text);
  font-size: 11px
}

.unavailable-choice code {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
  color: var(--muted)
}

.unavailable-choice span {
  color: var(--danger);
  font-weight: 600
}

.lifecycle-grid {
  display: grid;
  grid-template-columns:minmax(220px, 1fr) minmax(220px, 1fr);
  gap: 12px;
  align-items: end
}

.toggle-card {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 62px;
  padding: 12px;
  border: 1px solid var(--border);
  border-radius: 10px;
  cursor: pointer;
  background: var(--surface)
}

.toggle-card.selected {
  border-color: var(--primary);
  background: var(--primary-soft)
}

.toggle-card input {
  position: absolute;
  opacity: 0;
  pointer-events: none
}

.toggle-indicator {
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border-radius: 50%;
  background: var(--soft);
  color: var(--muted)
}

.toggle-card.selected .toggle-indicator {
  background: var(--primary);
  color: var(--surface)
}

.toggle-card strong, .toggle-card small {
  display: block
}

.toggle-card strong {
  font-size: 12px
}

.toggle-card small {
  margin-top: 3px;
  color: var(--muted);
  font-size: 11px
}

.editor-error {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin: 0;
  padding: 11px 13px;
  font-size: 12px;
  line-height: 1.6
}

@media(max-width:600px){.credential-heading{align-items:flex-start;flex-direction:column}
.key-security-symbol{display:none}
.key-intro{padding:16px}
.credential-register-title{padding:18px 16px 0}
.credential-list{padding:12px;gap:12px}
.credential-card header{align-items:flex-start}
.credential-card header .badge{margin-left:0}
.key-filters .search-input{min-width:0}

  .bundle-choice-grid, .lifecycle-grid {
    grid-template-columns:minmax(0, 1fr)
  }

  .editor-intro {
    align-items: flex-start
  }

  .editor-id {
    max-width: 140px
  }
}



@media(pointer:coarse){.key-actions .text-button,.key-actions :deep(.button){min-height:40px}}

@media (prefers-reduced-motion: reduce) {
  .bundle-choice {
    transition: none
  }
}
</style>
