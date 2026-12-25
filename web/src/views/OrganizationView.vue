<script setup lang="ts">
// 身份资料只读；角色与直接资源包是相互独立的授权来源。
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import {useRoute} from 'vue-router'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import EmptyState from '../components/EmptyState.vue'
import PageState from '../components/PageState.vue'
import Pagination from '../components/Pagination.vue'
import PersonPicker from '../components/PersonPicker.vue'
import OrganizationTree from '../components/OrganizationTree.vue'
import OrganizationPicker from '../components/OrganizationPicker.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import {api, ApiError, apiPage, report, resourcesByIds} from '../lib/api'
import {lookupOrganizations} from '../lib/organizations'
import {capable, state, toast} from '../lib/state'
import {refreshAuthorization} from '../lib/navigation'
import {roleLabel} from '../lib/roleLabels'
import type {Json, Organization, Person, PlatformRole, RoleAssignment} from '../lib/types'
import {actionLabels, can, capabilityLabels, formatDate} from '../lib/types'

const route = useRoute(), isAdmin = computed(() => !!state.actor?.platformAdmin)
const organizationTree = ref<InstanceType<typeof OrganizationTree>>(),
    organizationCache = ref<Record<string, Organization>>({}), people = ref<Person[]>([]),
    personNames = ref<Record<string, string>>({})
const roles = ref<PlatformRole[]>([]), assignments = ref<RoleAssignment[]>([]), bundles = ref<Json[]>([])
const selectedOrg = ref(''), activeTab = ref(route.query.roleId ? 'roles' : 'people')
const loading = ref(false), error = ref(''), saving = ref(false), search = ref(''), memberStatus = ref('ALL')
const page = ref(1), pageSize = ref(20), total = ref(0), peopleLoading = ref(false), peopleError = ref('')
const roleFilter = ref(String(route.query.roleId || '')), recordSearch = ref(''), recordType = ref('ALL'), rolePage = ref(1), rolePageSize = ref(20)
const selectedBundle = ref(''), grants = ref<Json[]>([]), grantPage = ref(1), grantPageSize = ref(20), grantTotal = ref(0), grantsLoading = ref(false), grantsError = ref('')
const form = ref<Json>(), formError = ref(''), existingActions = ref<string[]>([]), allowedActions = ref<string[]>([]), lookupLoading = ref(false), lookupError = ref('')
const permissionUser = ref<Person>(), permissions = ref<Json>(), accessLoading = ref(false), accessError = ref(''), accessSearch = ref(''), accessPage = ref(1), accessPageSize = ref(12)
const peopleSource = ref<'local' | 'userhub'>('local'),
    searchBy = ref<'displayName' | 'userName' | 'workNo' | 'userId'>('displayName'), syncingOrganizations = ref(false),
    refreshingUserId = ref('')
const selectedPerson = ref<Person>()
let ready = false, peopleRequest = 0, grantRequest = 0, lookupRequest = 0, accessRequest = 0, metadataRequest = 0,
    organizationGeneration = 0
let searchTimer: ReturnType<typeof setTimeout> | undefined
const currentOrg = computed(() => organizationCache.value[selectedOrg.value])
const subjectName = (type: string, id: string, name?: string) => name || (type === 'ORG' ? organizationCache.value[id]?.name || id : personNames.value[id] || id)
const scopeLabel = (item: Json | RoleAssignment) => item.subjectType === 'USER' ? '指定人员' : item.orgScope === 'SUBTREE' ? '组织及下级' : '仅本级组织'
const filteredAssignments = computed(() => assignments.value.filter(item => (!roleFilter.value || item.roleId === roleFilter.value) && (recordType.value === 'ALL' || item.subjectType === recordType.value) && `${subjectName(item.subjectType, item.subjectId, item.subjectName)} ${item.subjectId}`.toLowerCase().includes(recordSearch.value.trim().toLowerCase())))
const roleRows = computed(() => filteredAssignments.value.slice((rolePage.value - 1) * rolePageSize.value, rolePage.value * rolePageSize.value))
const selectedRole = computed(() => roles.value.find(item => item.id === form.value?.roleId))
const assignmentSubjectIds = computed<string[]>(() => form.value?.subjectType === 'ORG' ? form.value.subjectIds || [] : form.value?.subjectId ? [form.value.subjectId] : [])
const hasAssignmentSubject = computed(() => assignmentSubjectIds.value.length > 0 && assignmentSubjectIds.value.length <= 100)
const directRoles = computed(() => assignments.value.filter(item => item.subjectType === form.value?.subjectType && assignmentSubjectIds.value.includes(item.subjectId)))
const additionalActions = computed<string[]>(() => (form.value?.actions || []).filter((action: string) => allowedActions.value.includes(action) && !existingActions.value.includes(action)))
const permissionRows = computed<Json[]>(() => (permissions.value?.resources || []).filter((item: Json) => `${item.name} ${item.id}`.toLowerCase().includes(accessSearch.value.trim().toLowerCase())))
const visiblePermissionRows = computed(() => permissionRows.value.slice((accessPage.value - 1) * accessPageSize.value, accessPage.value * accessPageSize.value))
const sourceLabels: Record<string, string> = { CREATOR: '资源创建者', PLATFORM_ROLE: '平台管理员', ROLE_BUNDLE: '角色资源包', DIRECT_BUNDLE: '直接资源包', API_KEY_BUNDLE: 'API Key 资源包', BOUND_DEPENDENCY: '入口随用' }

function cacheOrganizations(items: Organization[]) {
  organizationCache.value = {...organizationCache.value, ...Object.fromEntries(items.map(item => [item.id, item]))}
}

async function loadOrganizationNames(ids: string[], isCurrent: () => boolean = () => true) {
  const generation = organizationGeneration
  const missing = [...new Set(ids)].filter(id => id && !organizationCache.value[id])
  if (!missing.length) return
  try {
    const items = await lookupOrganizations(missing)
    if (generation === organizationGeneration && isCurrent()) cacheOrganizations(items)
  } catch (cause) {
    if (!(cause instanceof ApiError && cause.status === 403 && cause.code === 'PERMISSION_DENIED')) throw cause
  }
}

function selectOrganization(id: string) {
  selectedOrg.value = id;
  activeTab.value = 'people'
}

async function loadPeople() {
  const request = ++peopleRequest; peopleLoading.value = true; peopleError.value = ''
  try {
    if (peopleSource.value === 'userhub' && !selectedOrg.value && !search.value.trim()) {
      people.value = [];
      total.value = 0;
      peopleLoading.value = false;
      return
    }
    const result = await apiPage<Person>('/identity/users', {
      page: page.value, pageSize: pageSize.value, q: search.value.trim() || undefined,
      orgId: selectedOrg.value || undefined, ...(peopleSource.value === 'userhub' ? {
        source: 'userhub',
        searchBy: searchBy.value
      } : {status: memberStatus.value}),
    })
    if (request !== peopleRequest) return
    await loadOrganizationNames(result.items.flatMap(person => person.orgIds), () => request === peopleRequest)
    if (request !== peopleRequest) return
    people.value = result.items; total.value = result.total
    personNames.value = {...personNames.value, ...Object.fromEntries(result.items.map(person => [person.id, person.name]))}
    const last = Math.max(1, result.totalPages)
    if (page.value > last) { page.value = last; await loadPeople() }
  } catch (cause) { if (request === peopleRequest) { peopleError.value = (cause as Error).message; report(cause) } }
  finally { if (request === peopleRequest) peopleLoading.value = false }
}
function resetPeople(delay = 0) { page.value = 1; ++peopleRequest; clearTimeout(searchTimer); if (ready) { if (delay) searchTimer = setTimeout(() => void loadPeople(), delay); else void loadPeople() } }
watch(search, () => resetPeople(250), { flush: 'sync' })
watch([selectedOrg, memberStatus, pageSize], () => resetPeople(), { flush: 'sync' })
watch([roleFilter, recordSearch, recordType, rolePageSize], () => { rolePage.value = 1 })
watch([selectedBundle, grantPageSize], () => { grantPage.value = 1; ++grantRequest; if (ready) void loadGrants() })
watch(accessSearch, () => { accessPage.value = 1 })
watch(roleRows, rows => {
  const request = metadataRequest, isCurrent = () => request === metadataRequest
  void Promise.all([loadOrganizationNames(rows.filter(item => item.subjectType === 'ORG' && !item.subjectName).map(item => item.subjectId), isCurrent), loadPersonNames(rows.filter(item => item.subjectType === 'USER' && !item.subjectName).map(item => item.subjectId), isCurrent)]).catch(cause => {
    if (isCurrent()) report(cause)
  })
})
watch(visiblePermissionRows, rows => {
  const request = accessRequest, isCurrent = () => request === accessRequest
  const sources: Json[] = rows.flatMap(item => item.sources || [])
  void loadOrganizationNames(sources.filter(item => item.subjectType === 'ORG').map(item => item.subjectId), isCurrent).catch(cause => {
    if (isCurrent()) report(cause)
  })
})
async function load() {
  const request = ++metadataRequest; loading.value = true; error.value = ''
  try {
    const result = await Promise.all([capable('AUTHORIZATION_ASSIGN') ? api<Json[]>('/resource-bundles') : Promise.resolve([]), isAdmin.value ? api<PlatformRole[]>('/roles') : Promise.resolve([]), isAdmin.value ? api<RoleAssignment[]>('/role-assignments') : Promise.resolve([])])
    if (request !== metadataRequest) return
        ;
    [bundles.value, roles.value, assignments.value] = result
    if (!bundles.value.some(item => item.id === selectedBundle.value)) selectedBundle.value = bundles.value[0]?.id || ''
    ready = true; await Promise.all([loadPeople(), loadGrants()])
    await loadOrganizationNames(selectedOrg.value ? [selectedOrg.value] : [], () => request === metadataRequest)
    rolePage.value = Math.min(rolePage.value, Math.max(1, Math.ceil(filteredAssignments.value.length / rolePageSize.value)))
  } catch (cause) { if (request === metadataRequest) { error.value = (cause as Error).message; report(cause) } }
  finally { if (request === metadataRequest) loading.value = false }
}

async function loadPersonNames(ids: string[], isCurrent: () => boolean = () => true) {
  const missing = [...new Set(ids)].filter(id => id && !personNames.value[id])
  const chunks = Array.from({length: Math.ceil(missing.length / 100)}, (_, index) => missing.slice(index * 100, index * 100 + 100))
  for (const chunk of chunks) {
    const people = await api<Person[]>(`/identity/users/lookup?${new URLSearchParams({ids: chunk.join(',')})}`)
    if (!isCurrent()) return
    personNames.value = {...personNames.value, ...Object.fromEntries(people.map(person => [person.id, person.name]))}
  }
}
async function loadGrants() {
  const request = ++grantRequest; grantsError.value = ''; grants.value = []; grantTotal.value = 0
  if (!selectedBundle.value) { grantsLoading.value = false; return }
  grantsLoading.value = true
  try {
    const result = await apiPage<Json>('/resource-bundle-grants', { bundleId: selectedBundle.value, page: grantPage.value, pageSize: grantPageSize.value })
    if (request !== grantRequest) return
    const userIds = result.items.filter(item => item.subjectType === 'USER' && !item.subjectName).map(item => item.subjectId).filter((id): id is string => typeof id === 'string')
    const orgIds = result.items.filter(item => item.subjectType === 'ORG' && !item.subjectName).map(item => item.subjectId).filter((id): id is string => typeof id === 'string')
    await Promise.all([loadPersonNames(userIds, () => request === grantRequest), loadOrganizationNames(orgIds, () => request === grantRequest)])
    if (request !== grantRequest) return
    grants.value = result.items; grantTotal.value = result.total
    const last = Math.max(1, result.totalPages)
    if (grantPage.value > last) { grantPage.value = last; await loadGrants() }
  } catch (cause) { if (request === grantRequest) { grantsError.value = (cause as Error).message; report(cause) } }
  finally { if (request === grantRequest) grantsLoading.value = false }
}

function assign(kind: string, person?: Person) {
  selectedPerson.value = person;
  if (person) personNames.value = {...personNames.value, [person.id]: person.name};
  formError.value = '';
  form.value = {
    kind,
    roleId: '',
    bundleId: selectedBundle.value || bundles.value[0]?.id || '',
    subjectType: person ? 'USER' : 'ORG',
    subjectId: person?.id || '',
    subjectIds: !person && selectedOrg.value ? [selectedOrg.value] : [],
    orgScope: 'SELF',
    actions: []
  }
}

function changeSubjectType() {
  if (form.value) {
    form.value.subjectId = '';
    form.value.subjectIds = [];
    form.value.orgScope = 'SELF';
    selectedPerson.value = undefined
  }
}
async function lookup() {
  const request = ++lookupRequest; existingActions.value = []; allowedActions.value = []; lookupError.value = ''; lookupLoading.value = false
  if (!form.value || form.value.kind !== 'BUNDLE') return
  form.value.actions = []
  const bundle = bundles.value.find(item => item.id === form.value?.bundleId)
  if (!bundle || !hasAssignmentSubject.value) return
  const {subjectType, orgScope} = form.value, subjectIds = [...assignmentSubjectIds.value];
  lookupLoading.value = true
  try {
    const [records, members] = await Promise.all([api<Json[]>(`/resource-bundle-grants?${new URLSearchParams({ bundleId: bundle.id })}`), resourcesByIds(bundle.resourceIds)])
    if (request !== lookupRequest || !form.value) return
    allowedActions.value = !bundle.resourceIds.length ? (bundle.menuIds?.length ? ['USE'] : []) : members.length === bundle.resourceIds.length && members.every(item => can(item, 'ASSIGN')) ? Object.keys(actionLabels).filter(action => members.every(item => can(item, action))) : []
    // 只禁用所有已选对象共同拥有的动作，部分对象已有的动作仍可追加给其余对象。
    const actionsBySubject = subjectIds.map(id => new Set<string>(records.filter(item => item.subjectType === subjectType && item.subjectId === id && (subjectType === 'USER' || item.orgScope === orgScope)).flatMap(item => item.actions)))
    existingActions.value = Object.keys(actionLabels).filter(action => actionsBySubject.every(actions => actions.has(action)))
    form.value.actions = allowedActions.value.includes('USE') && !existingActions.value.includes('USE') ? ['USE'] : []
  } catch (cause) { if (request === lookupRequest) { lookupError.value = (cause as Error).message; report(cause) } }
  finally { if (request === lookupRequest) lookupLoading.value = false }
}

watch(() => [form.value?.kind, form.value?.bundleId, form.value?.subjectType, form.value?.subjectId, form.value?.subjectIds?.join(','), form.value?.orgScope], () => void lookup())
async function saveAssignment() {
  if (!form.value || saving.value) return
  const current = form.value, role = current.kind === 'ROLE'
  if (!hasAssignmentSubject.value || (current.subjectType === 'USER' && selectedPerson.value?.enabled !== true) || (role ? !current.roleId : !additionalActions.value.length || lookupLoading.value || lookupError.value)) return
  saving.value = true; formError.value = ''
  try {
    const body = {
      subjectType: current.subjectType, ...(current.subjectType === 'ORG' ? {subjectIds: [...assignmentSubjectIds.value]} : {subjectId: current.subjectId}),
      orgScope: current.subjectType === 'USER' ? 'SELF' : current.orgScope, ...(role ? {roleId: current.roleId} : {
        bundleId: current.bundleId,
        actions: [...additionalActions.value]
      })
    }
    await api(`${role ? '/role-assignments' : '/resource-bundle-grants'}${current.subjectType === 'ORG' ? '/batch' : ''}`, 'POST', body)
    if (!role) selectedBundle.value = current.bundleId
    form.value = undefined; toast(role ? '角色已分配' : '资源包已追加，其他授权来源继续生效')
    await refreshAuthorization(); await load()
  } catch (cause) { formError.value = (cause as Error).message; report(cause) }
  finally { saving.value = false }
}

async function syncOrganizations() {
  if (!isAdmin.value || syncingOrganizations.value) return
  syncingOrganizations.value = true
  try {
    const result = await api<{
      batchId: string;
      syncedAt: string;
      count: number
    }>('/identity/organizations/sync', 'POST');
    toast(`部门同步完成：${result.count} 个部门 · ${formatDate(result.syncedAt)}`);
    organizationGeneration++;
    organizationCache.value = {};
    await organizationTree.value?.reload();
    await load()
  } catch (cause) {
    report(cause)
  } finally {
    syncingOrganizations.value = false
  }
}

async function refreshPerson(person: Person) {
  if (!isAdmin.value || refreshingUserId.value) return
  refreshingUserId.value = person.id
  try {
    const updated = await api<Person>(`/identity/users/${encodeURIComponent(person.id)}/refresh`, 'POST')
    people.value = people.value.map(item => item.id === updated.id ? updated : item)
    personNames.value = {...personNames.value, [updated.id]: updated.name}
    toast(`已刷新 ${updated.name} 的资料`)
  } catch (cause) {
    report(cause)
  } finally {
    refreshingUserId.value = ''
  }
}

function switchPeopleSource(source: 'local' | 'userhub') {
  peopleSource.value = source;
  page.value = 1;
  resetPeople()
}
async function revoke(item: Json | RoleAssignment, kind: string) {
  if (saving.value) return
  saving.value = true
  try { await api(`${kind === 'ROLE' ? '/role-assignments' : '/resource-bundle-grants'}/${item.id}`, 'DELETE'); toast('已撤销此来源，其他有效来源继续生效'); await refreshAuthorization(); await load() }
  catch (cause) { report(cause) } finally { saving.value = false }
}
async function showAccess(person: Person) {
  permissionUser.value = person; permissions.value = undefined; accessError.value = ''; accessSearch.value = ''; accessPage.value = 1; accessLoading.value = true
  const request = ++accessRequest
  try { const result = await api(`/identity/users/${encodeURIComponent(person.id)}/access`); if (request === accessRequest) permissions.value = result }
  catch (cause) { if (request === accessRequest) { accessError.value = (cause as Error).message; report(cause) } }
  finally { if (request === accessRequest) accessLoading.value = false }
}
onMounted(load)
onBeforeUnmount(() => {
  ++peopleRequest;
  ++grantRequest;
  ++lookupRequest;
  ++accessRequest;
  ++metadataRequest;
  ++organizationGeneration;
  clearTimeout(searchTimer)
})
</script>

<template>
  <div class="page-heading"><div><span class="eyebrow">ORGANIZATION & ACCESS</span><h1>组织与授权</h1><p>查看 IAM 组织与人员，为工作职责配置角色或追加资源包</p></div><div class="button-row wrap"><RouterLink v-if="isAdmin" class="button" to="/roles"><Icon name="ShieldCheck" :size="16" />管理角色</RouterLink><RouterLink v-if="capable('BUNDLE_MANAGE')" class="button" to="/resource-bundles"><Icon name="PackageOpen" :size="16" />管理资源包</RouterLink></div></div>
  <div class="organization-workspace">
    <aside class="panel selector-panel">
      <div class="organization-directory"><span class="directory-symbol"><Icon :size="22" name="Building2"/></span>
        <div><h2>组织目录</h2>
          <p>部门资料来自用户中心同步</p></div>
        <button v-if="isAdmin" :disabled="syncingOrganizations" aria-label="同步部门" class="icon-button" title="同步部门"
                type="button" @click="syncOrganizations">
          <Icon :class="{ spin: syncingOrganizations }" :name="syncingOrganizations ? 'LoaderCircle' : 'RefreshCw'"
                :size="16"/>
        </button>
      </div>
      <button :aria-pressed="!selectedOrg" :class="{ active: !selectedOrg }" class="org-tree-node" type="button"
              @click="selectOrganization('')">全部组织
      </button>
      <OrganizationTree ref="organizationTree" :model-value="selectedOrg" @loaded="cacheOrganizations"
                        @update:model-value="selectOrganization"/>
      <p class="directory-note">平台角色和资源包授权由本平台管理。</p></aside>
    <section class="panel main-panel">
      <div class="panel-title organization-context">
        <div><h2>{{ currentOrg?.name || selectedOrg || '全部组织' }}</h2>
          <p>{{
              selectedOrg ? '人员查询范围为本级及全部下级组织。' : '选择组织可查询本级及全部下级人员。'
            }}组织授权默认仅本级。</p></div>
        <div v-if="selectedOrg" class="button-row wrap">
          <button v-if="isAdmin" class="button small" type="button" @click="assign('ROLE')">
            <Icon :size="15" name="ShieldPlus"/>
            分配组织角色
          </button>
          <button v-if="capable('AUTHORIZATION_ASSIGN')" class="button small primary" type="button"
                  @click="assign('BUNDLE')">
            <Icon :size="15" name="PackagePlus"/>
            追加组织资源包
          </button>
        </div>
      </div>
      <div class="tabs padded"><button :class="{ active: activeTab === 'people' }" @click="activeTab = 'people'">组织人员</button><button v-if="isAdmin" :class="{ active: activeTab === 'roles' }" @click="activeTab = 'roles'">角色分配记录</button><button v-if="capable('AUTHORIZATION_ASSIGN')" :class="{ active: activeTab === 'bundles' }" @click="activeTab = 'bundles'">直接资源包记录</button></div>
      <PageState :loading="loading" :error="error" @retry="load">
        <template v-if="activeTab === 'people'">
          <div class="toolbar wrap">
            <div class="tabs">
              <button :class="{ active: peopleSource === 'local' }" type="button" @click="switchPeopleSource('local')">
                已同步人员
              </button>
              <button :class="{ active: peopleSource === 'userhub' }" type="button"
                      @click="switchPeopleSource('userhub')">用户中心
              </button>
            </div>
            <label v-if="peopleSource === 'userhub'" class="field"><span>查询字段</span>
              <UiSelect v-model="searchBy" class="compact-select">
                <option value="displayName">姓名</option>
                <option value="userName">账号</option>
                <option value="workNo">工号</option>
                <option value="userId">用户 ID</option>
              </UiSelect>
            </label><label class="search-input">
            <Icon :size="16" name="Search"/>
            <input v-model="search" :placeholder="peopleSource === 'userhub' ? '输入内容后查询用户中心' : '搜索已同步人员'"
                   aria-label="搜索组织人员"></label>
            <UiSelect v-if="peopleSource === 'local'" v-model="memberStatus" aria-label="人员状态"
                      class="compact-select">
              <option value="ALL">全部状态</option>
              <option value="ENABLED">有效人员</option>
              <option value="DISABLED">已停用人员</option>
            </UiSelect>
            <button :disabled="peopleLoading || (peopleSource === 'userhub' && !selectedOrg && !search.trim())"
                    class="button small"
                    @click="page = 1; loadPeople()">{{ peopleSource === 'userhub' ? '查询用户中心' : '查询' }}
            </button>
          </div>
          <p v-if="peopleSource === 'local'" class="hint">已同步来源仅展示本地已同步人员，不代表用户中心全员。</p>
          <p v-if="peopleSource === 'userhub' && !selectedOrg && !search.trim()" class="hint">
            选择部门或输入查询条件后查询；不会自动拉取全员。</p>
          <PageState :error="peopleError" :loading="peopleLoading" @retry="loadPeople">
            <EmptyState v-if="!people.length" title="没有匹配的人员"/>
            <div v-else class="table-wrap">
              <table>
                <thead>
                <tr>
                  <th>人员</th>
                  <th>账号 / 工号</th>
                  <th>所属部门</th>
                  <th>有效平台角色</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
                </thead>
                <tbody>
                <tr v-for="person in people" :key="person.id">
                  <td><strong>{{ person.name }}</strong><small class="table-sub">{{ person.id }}</small></td>
                  <td>{{ person.userName || '—' }}<small class="table-sub">{{ person.workNo || '—' }}</small></td>
                  <td>{{ person.orgIds.map(id => subjectName('ORG', id)).join('、') || '—' }}</td>
                  <td>
                    <div class="role-badges"><span v-for="role in person.roles" :key="role"
                                                   class="badge">{{ roleLabel(role, person.roleNames) }}</span><span
                        v-if="!person.roles.length" class="hint">未分配</span></div>
                  </td>
                  <td><span :class="person.enabled ? 'status-published' : 'status-disabled'" class="badge">{{
                      person.enabled ? '有效' : '已停用'
                    }}</span></td>
                  <td>
                    <div class="person-actions">
                      <button v-if="isAdmin" :disabled="refreshingUserId === person.id" class="text-button"
                              @click="refreshPerson(person)">{{
                          refreshingUserId === person.id ? '刷新中…' : '刷新资料'
                        }}
                      </button>
                      <button v-if="isAdmin && person.enabled" class="text-button" @click="assign('ROLE', person)">
                        配置角色
                      </button>
                      <button v-if="capable('AUTHORIZATION_ASSIGN') && person.enabled" class="text-button"
                              @click="assign('BUNDLE', person)">追加资源包
                      </button>
                      <button v-if="capable('AUTHORIZATION_ASSIGN') && person.enabled" class="text-button"
                              @click="showAccess(person)">有效权限
                      </button>
                    </div>
                  </td>
                </tr>
                </tbody>
              </table>
            </div>
          </PageState>
          <Pagination :page="page" v-model:page-size="pageSize" :total="total" :loading="peopleLoading" @update:page="page = $event; loadPeople()" />
        </template>
        <template v-else-if="activeTab === 'roles' && isAdmin">
          <div class="toolbar wrap"><UiSelect v-model="roleFilter" aria-label="筛选角色" class="compact-select"><option value="">全部角色</option><option v-for="role in roles" :key="role.id" :value="role.id">{{ role.name }}</option></UiSelect><UiSelect v-model="recordType" aria-label="分配对象类型" class="compact-select"><option value="ALL">全部对象</option><option value="USER">人员</option><option value="ORG">组织</option></UiSelect><label class="search-input"><Icon name="Search" :size="16" /><input v-model="recordSearch" aria-label="搜索角色分配对象" placeholder="搜索分配对象"></label><button class="button small primary" @click="assign('ROLE')">添加角色分配</button></div>
          <div class="notice-box inset"><Icon name="GitMerge" /><p>这里管理角色来源。撤销某条角色分配后，其他角色、直接包与本人资源权限继续独立生效。</p></div>
          <EmptyState v-if="!roleRows.length" title="没有匹配的角色分配"/>
          <div v-else class="table-wrap">
            <table>
              <thead>
              <tr>
                <th>角色</th>
                <th>分配对象</th>
                <th>范围</th>
                <th>分配时间</th>
                <th>操作</th>
              </tr>
              </thead>
              <tbody>
              <tr v-for="item in roleRows" :key="item.id">
                <td><strong>{{ item.roleName }}</strong><small
                    v-if="roles.find(role => role.id === item.roleId)?.enabled === false"
                    class="table-sub">角色已停用</small></td>
                <td>{{ subjectName(item.subjectType, item.subjectId, item.subjectName) }}<small
                    class="table-sub">{{ item.subjectId }}</small></td>
                <td>{{ scopeLabel(item) }}</td>
                <td>{{ formatDate(item.createdAt) }}</td>
                <td>
                  <ConfirmAction :message="`撤销「${subjectName(item.subjectType, item.subjectId, item.subjectName)}」的「${item.roleName}」角色来源？`"
                                 label="撤销角色"
                                 @confirm="revoke(item, 'ROLE')"/>
                </td>
              </tr>
              </tbody>
            </table>
          </div>
          <Pagination v-model:page="rolePage" v-model:page-size="rolePageSize" :total="filteredAssignments.length"/>
        </template>
        <template v-else-if="activeTab === 'bundles' && capable('AUTHORIZATION_ASSIGN')">
          <div class="toolbar wrap"><label class="field bundle-filter"><span>选择资源包</span><UiSelect v-model="selectedBundle" aria-label="筛选直接资源包"><option value="">选择可管理资源包</option><option v-for="bundle in bundles" :key="bundle.id" :value="bundle.id">{{ bundle.name }}</option></UiSelect></label><button class="button primary small" :disabled="!selectedBundle" @click="assign('BUNDLE')">追加资源包</button></div>
          <div class="notice-box inset"><Icon name="PackageOpen" /><p>仅列出直接分配记录。角色包来源在角色分配中管理；人员的完整权限请从“有效权限”查看。</p></div>
          <PageState :error="grantsError" :loading="grantsLoading" @retry="loadGrants">
            <EmptyState v-if="!grants.length" title="暂无直接资源包分配"/>
            <div v-else class="table-wrap">
              <table>
                <thead>
                <tr>
                  <th>分配对象</th>
                  <th>范围</th>
                  <th>操作</th>
                  <th>分配时间</th>
                  <th>管理</th>
                </tr>
                </thead>
                <tbody>
                <tr v-for="item in grants" :key="item.id">
                  <td>{{ subjectName(item.subjectType, item.subjectId, item.subjectName) }}<small
                      class="table-sub">{{ item.subjectId }}</small></td>
                  <td>{{ scopeLabel(item) }}</td>
                  <td>
                    <div class="role-badges"><span v-for="action in item.actions" :key="action"
                                                   class="badge">{{ actionLabels[action] || action }}</span></div>
                  </td>
                  <td>{{ formatDate(item.createdAt) }}</td>
                  <td>
                    <ConfirmAction label="撤销此来源" message="仅撤销这条直接包分配？其他来源继续生效。"
                                   @confirm="revoke(item, 'BUNDLE')"/>
                  </td>
                </tr>
                </tbody>
              </table>
            </div>
          </PageState>
          <Pagination v-model:page-size="grantPageSize" :loading="grantsLoading" :page="grantPage" :total="grantTotal"
                      @update:page="grantPage = $event; loadGrants()"/>
        </template>
      </PageState>
    </section>
  </div>
  <Modal v-if="form" :title="form.kind === 'ROLE' ? '配置角色' : '追加资源包'" wide :busy="saving" :draft="form" v-slot="{ close }" @close="form = undefined">
    <form class="assignment-form" @submit.prevent="saveAssignment"><fieldset :disabled="saving">
      <div class="form-grid"><label class="field"><span>分配对象类型</span>
        <UiSelect v-model="form.subjectType" aria-label="分配对象类型" @change="changeSubjectType">
          <option value="USER">指定人员</option>
          <option value="ORG">组织</option>
        </UiSelect>
      </label>
        <div v-if="form.subjectType === 'ORG'" class="field"><span>选择组织</span>
          <OrganizationPicker v-model:values="form.subjectIds" :disabled="saving" multiple required
                              @selected="cacheOrganizations"/>
        </div>
        <div v-else class="field"><span>选择人员</span>
          <PersonPicker v-model="form.subjectId" :disabled="saving" :initial-person="selectedPerson"
                        @selected="selectedPerson = $event"/>
        </div>
      </div>
      <fieldset v-if="form.subjectType === 'ORG'" class="scope-options"><legend>组织范围</legend><label class="radio-card"><input v-model="form.orgScope" type="radio" value="SELF"><div><strong>仅本级组织</strong><small>默认，覆盖直属成员</small></div></label><label class="radio-card"><input v-model="form.orgScope" type="radio" value="SUBTREE"><div><strong>包含下级组织</strong><small>覆盖当前组织及全部下属组织</small></div></label></fieldset>
      <template v-if="form.kind === 'ROLE'">
        <div v-if="directRoles.length" class="existing-roles"><h3>已选对象的直接角色分配</h3>
          <div v-for="item in directRoles" :key="item.id">
            <span>{{ subjectName(item.subjectType, item.subjectId, item.subjectName) }} · {{
                item.roleName
              }} · {{ scopeLabel(item) }}</span>
            <ConfirmAction label="撤销角色" message="撤销这条角色分配？其他来源继续生效。"
                           @confirm="revoke(item, 'ROLE')"/>
          </div>
        </div>
        <label class="field"><span>追加角色</span><UiSelect v-model="form.roleId" required aria-label="选择平台角色"><option value="">选择已启用角色</option><option v-for="role in roles.filter(item => item.enabled)" :key="role.id" :value="role.id">{{ role.name }}</option></UiSelect></label>
        <div v-if="selectedRole" class="role-preview"><h3>{{ selectedRole.name }}</h3><p>{{ selectedRole.description || '暂无说明' }}</p><div class="role-badges"><span v-if="selectedRole.systemRole === 'PLATFORM_ADMIN'" class="badge">平台管理员</span><span v-for="capability in selectedRole.capabilities" :key="capability" class="badge">{{ capabilityLabels[capability] }}</span></div><p v-for="binding in selectedRole.bundles" :key="binding.bundleId"><strong>{{ binding.bundleName || binding.bundleId }}</strong> · {{ binding.actions.map(action => actionLabels[action]).join('、') }}</p></div>
      </template>
      <template v-else>
        <label class="field"><span>追加资源包</span><UiSelect v-model="form.bundleId" required aria-label="选择追加资源包"><option value="">选择资源包</option><option v-for="bundle in bundles" :key="bundle.id" :value="bundle.id">{{ bundle.name }}</option></UiSelect></label>
        <PageState :error="lookupError" :loading="lookupLoading" @retry="lookup">
          <fieldset class="scope-options">
            <legend>本次追加操作</legend>
            <p v-if="existingActions.length" class="hint">{{
                form.subjectType === 'ORG' ? '所有已选组织共同已有直接操作' : '当前人员已有直接操作'
              }}：{{ existingActions.map(action => actionLabels[action]).join('、') }}。撤销请到直接资源包记录。</p>
            <div class="checkbox-list"><label v-for="action in allowedActions" :key="action" class="check-chip"><input
                v-model="form.actions" :disabled="existingActions.includes(action)" :value="action" type="checkbox">{{
                actionLabels[action]
              }}{{ existingActions.includes(action) ? '（已有）' : '' }}</label></div>
            <p v-if="hasAssignmentSubject && !allowedActions.length" class="hint">
              当前包没有可追加操作，或成员不可见。请选择其他可管理资源包。</p></fieldset>
        </PageState>
        <div class="notice-box"><Icon name="Link" /><p>入口使用权限可随用已发布依赖。独立查看或维护依赖仍需相应资源操作；保存前服务端复核转授范围。</p></div>
      </template>
      <p v-if="formError" class="notice-box text-danger" role="alert">{{ formError }}</p>
      <div class="editor-actions">
        <button class="button" type="button" @click="close">取消</button>
        <button :disabled="saving || !hasAssignmentSubject || (form.kind === 'ROLE' ? !form.roleId : lookupLoading || !!lookupError || !additionalActions.length)" class="button primary"
                type="submit">
          {{ saving ? '正在保存…' : form.kind === 'ROLE' ? '确认分配角色' : '确认追加资源包' }}
        </button>
      </div>
    </fieldset></form>
  </Modal>
  <Modal v-if="permissionUser" :title="`${permissionUser.name}的有效权限`" wide @close="permissionUser = undefined; ++accessRequest">
    <PageState :loading="accessLoading" :error="accessError" @retry="showAccess(permissionUser)"><template v-if="permissions"><div class="notice-box"><Icon name="GitMerge" /><p>{{ permissions.limitedToManageableResources ? '仅显示你有权分配的资源范围。' : '显示该人员当前全部有效资源操作。' }}各来源独立生效；停用资源不提供使用操作。</p></div><label class="search-input"><Icon name="Search" :size="16" /><input v-model="accessSearch" aria-label="搜索有效资源" placeholder="搜索资源名称或标识"></label><EmptyState v-if="!permissionRows.length" title="暂无匹配的有效资源权限" /><article v-for="resource in permissionRows.slice((accessPage - 1) * accessPageSize, accessPage * accessPageSize)" :key="resource.id" class="permission-resource"><h3>{{ resource.name }}</h3><div class="role-badges"><span v-for="action in resource.actions" :key="action" class="badge status-published">{{ actionLabels[action] }}</span></div><div v-for="(source, index) in resource.sources" :key="`${source.type}-${source.id || index}-${source.bundleId || ''}`" class="permission-source"><Icon :name="source.type === 'CREATOR' ? 'UserRound' : 'GitMerge'" :size="16" /><div><strong v-if="source.type === 'ROLE_BUNDLE'">{{ source.roleName || source.roleId }} · {{ source.bundleName || source.bundleId }}</strong><strong v-else-if="source.type === 'DIRECT_BUNDLE'">直接资源包 · {{ source.bundleName || source.bundleId }}</strong><strong v-else>{{ source.label || sourceLabels[source.type] || source.type }}</strong><small>{{ sourceLabels[source.type] || source.type }}<template v-if="source.subjectId"> · {{ subjectName(source.subjectType, source.subjectId) }} · {{ scopeLabel(source) }}</template></small><span>{{ source.actions.map((action: string) => actionLabels[action] || action).join('、') }}</span></div></div></article><Pagination v-model:page="accessPage" v-model:page-size="accessPageSize" :total="permissionRows.length" /></template></PageState>
  </Modal>
</template>

<style scoped>
.organization-workspace{display:grid;grid-template-columns:240px minmax(0,1fr);gap:20px;align-items:start}.selector-panel{overflow:hidden}.organization-directory{display:flex;gap:12px;align-items:center;padding:22px 18px;border-bottom:1px solid var(--border);margin-bottom:10px}.directory-symbol{display:grid;place-items:center;flex:none;width:40px;height:40px;border-radius:11px;background:var(--primary-soft);color:var(--primary-ink)}.organization-directory h2{font-size:15px}.organization-directory p{font-size:11px;color:var(--muted);margin-top:5px}.org-tree-node{min-height:44px;text-align:left;white-space:normal;overflow-wrap:anywhere}.org-tree-node svg{flex:none}.org-tree-node.active{background:var(--primary-soft);color:var(--primary-ink);box-shadow:inset 3px 0 var(--primary)}.directory-note{padding:18px;font-size:11px;color:var(--muted);line-height:1.8}.main-panel{min-width:0;overflow:hidden}.organization-context{justify-content:space-between;align-items:center;gap:16px;flex-wrap:wrap;background:var(--soft)}.organization-context h2{font-size:21px}.organization-context p{font-size:12px;color:var(--muted);margin-top:6px}.main-panel .toolbar{flex-wrap:wrap}.main-panel .search-input{flex:1;min-width:150px}.main-panel .tabs{overflow-x:auto;max-width:100%}.main-panel .tabs button{flex:none;min-height:46px}.table-wrap{overflow-x:auto;max-width:100%}table{min-width:650px}.role-badges{display:flex;gap:5px;flex-wrap:wrap}.person-actions{display:flex;gap:9px;flex-wrap:wrap;min-width:155px}.bundle-filter{flex:1;min-width:180px;margin:0}.assignment-form>fieldset{border:0;padding:0;min-width:0}.scope-options{border:0;margin:14px 0;padding:0;min-width:0}.scope-options legend{font-size:12px;color:var(--muted);margin-bottom:10px}.existing-roles,.role-preview{background:var(--soft);border:1px solid var(--border);padding:15px;border-radius:10px;margin:18px 0;font-size:12px;line-height:1.8}.existing-roles h3,.role-preview h3{font-size:13px;margin-bottom:10px}.existing-roles>div{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:7px 0}.role-preview p{margin:8px 0}.permission-resource{border:1px solid var(--border);border-radius:10px;padding:17px;margin-top:14px}.permission-resource h3{font-size:15px;margin-bottom:10px}.permission-source{display:flex;align-items:flex-start;gap:10px;padding-top:13px;margin-top:13px;border-top:1px solid var(--border);font-size:12px}.permission-source>svg{color:var(--muted);margin-top:3px;flex:none}.permission-source>div{display:grid;gap:5px;overflow-wrap:anywhere}.permission-source small{color:var(--muted)}.permission-source span{font-size:11px;color:var(--text-secondary)}
@media(max-width:1100px){.organization-workspace{grid-template-columns:200px minmax(0,1fr);gap:14px}}@media(max-width:760px){.organization-workspace{grid-template-columns:minmax(0,1fr)}.selector-panel{max-height:260px;overflow:auto}.organization-directory{padding:15px;margin-bottom:4px}.directory-note{display:none}.organization-context h2{font-size:19px}.main-panel .toolbar .search-input{min-width:0;flex-basis:100%}.page-heading .button-row{flex-wrap:wrap}}
</style>
