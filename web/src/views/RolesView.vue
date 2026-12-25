<script setup lang="ts">
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import PageState from '../components/PageState.vue'
import EmptyState from '../components/EmptyState.vue'
import Pagination from '../components/Pagination.vue'
import PersonPicker from '../components/PersonPicker.vue'
import {api, report} from '../lib/api'
import {lookupOrganizations} from '../lib/organizations'
import {state, toast} from '../lib/state'
import {refreshAuthorization} from '../lib/navigation'
import type {Json, Person, PlatformRole, RoleAssignment} from '../lib/types'
import {actionLabels, capabilityLabels} from '../lib/types'

const roles = ref<PlatformRole[]>([]), bundles = ref<Json[]>([]), assignments = ref<RoleAssignment[]>([])
const personNames = ref<Record<string, string>>({}), organizationNames = ref<Record<string, string>>({})
const loading = ref(false), error = ref(''), saving = ref(false), formError = ref('')
const search = ref(''), status = ref('ALL'), page = ref(1), pageSize = ref(12)
const editing = ref<PlatformRole>(), form = ref<Omit<PlatformRole, 'id' | 'systemRole'>>()
const assignment = ref<{ roleId: string; subjectId: string }>(), assignmentPerson = ref<Person>()
const isAdmin = computed(() => !!state.actor?.platformAdmin)
const filtered = computed(() => roles.value.filter(role => (status.value === 'ALL' || role.enabled === (status.value === 'ENABLED')) && `${role.name} ${role.code} ${role.description}`.toLocaleLowerCase().includes(search.value.trim().toLocaleLowerCase())))
const visible = computed(() => filtered.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))
const affected = computed(() => assignments.value.filter(item => item.roleId === editing.value?.id))
const valid = computed(() => !!form.value?.name.trim() && !!form.value?.code.trim() && form.value.bundles.every(item => item.bundleId && item.actions.length) && new Set(form.value.bundles.map(item => item.bundleId)).size === form.value.bundles.length)
watch([search, status, pageSize], () => { page.value = 1 })
let loadGeneration = 0

async function load() {
  if (!isAdmin.value) return
  const current = ++loadGeneration
  loading.value = true; error.value = ''
  try {
    const values = await Promise.all([
      api<PlatformRole[]>('/roles'), api<Json[]>('/resource-bundles'), api<RoleAssignment[]>('/role-assignments'),
    ])
    if (current !== loadGeneration) return
    roles.value = values[0];
    bundles.value = values[1];
    assignments.value = values[2]
    if (editing.value && form.value) {
      const currentForm = form.value;
      await loadSubjectNames(affected.value, () => current === loadGeneration && form.value === currentForm)
    }
    page.value = Math.min(page.value, Math.max(1, Math.ceil(filtered.value.length / pageSize.value)))
  } catch (cause) {
    if (current === loadGeneration) {
      error.value = (cause as Error).message;
      report(cause)
    }
  } finally {
    if (current === loadGeneration) loading.value = false
  }
}
onMounted(load)
onBeforeUnmount(() => {
  ++loadGeneration
})
function edit(role?: PlatformRole) {
  if (role?.systemRole === 'PLATFORM_ADMIN') return
  editing.value = role; formError.value = ''
  form.value = role ? { code: role.code, name: role.name, description: role.description, enabled: role.enabled, recordVersion: role.recordVersion, capabilities: [...role.capabilities], bundles: role.bundles.map(item => ({ bundleId: item.bundleId, actions: [...item.actions] })) } : { code: '', name: '', description: '', enabled: true, recordVersion: 0, capabilities: [], bundles: [] }
  if (role) {
    const current = form.value, request = loadGeneration,
        isCurrent = () => form.value === current && request === loadGeneration;
    void loadSubjectNames(affected.value, isCurrent).catch(cause => {
      if (isCurrent()) report(cause)
    })
  }
}

async function loadPersonNames(ids: string[], isCurrent: () => boolean) {
  const unique = [...new Set(ids)]
  for (let offset = 0; offset < unique.length; offset += 100) {
    const people = await api<Person[]>(`/identity/users/lookup?${new URLSearchParams({ids: unique.slice(offset, offset + 100).join(',')})}`)
    if (!isCurrent()) return
    personNames.value = {...personNames.value, ...Object.fromEntries(people.map(person => [person.id, person.name]))}
  }
}

// 名称只回显当前编辑弹窗真正展示的分配对象，不预热全部角色记录。
async function loadSubjectNames(items: RoleAssignment[], isCurrent: () => boolean) {
  await Promise.all([loadPersonNames(items.filter(item => item.subjectType === 'USER').map(item => item.subjectId), isCurrent), (async () => {
    const organizations = await lookupOrganizations(items.filter(item => item.subjectType === 'ORG').map(item => item.subjectId))
    if (isCurrent()) organizationNames.value = {...organizationNames.value, ...Object.fromEntries(organizations.map(org => [org.id, org.name]))}
  })()])
}

function subjectName(item: RoleAssignment) {
  return item.subjectType === 'USER' ? personNames.value[item.subjectId] || item.subjectId : organizationNames.value[item.subjectId] || item.subjectId
}

function assignRole(role: PlatformRole) {
  assignment.value = {roleId: role.id, subjectId: ''};
  assignmentPerson.value = undefined
}

async function saveAssignment() {
  const current = assignment.value
  if (!current?.roleId || !current.subjectId || assignmentPerson.value?.enabled !== true || saving.value) return
  saving.value = true
  try {
    await api('/role-assignments', 'POST', {
      subjectType: 'USER',
      subjectId: current.subjectId,
      orgScope: 'SELF',
      roleId: current.roleId
    });
    assignment.value = undefined;
    toast('角色已分配');
    await load()
  } catch (cause) {
    report(cause)
  } finally {
    saving.value = false
  }
}
async function save() {
  if (!form.value || !valid.value || saving.value) return
  saving.value = true; formError.value = ''
  try {
    await api(editing.value ? `/roles/${editing.value.id}` : '/roles', editing.value ? 'PUT' : 'POST', { ...form.value, code: form.value.code.trim(), name: form.value.name.trim() })
    form.value = undefined; toast('角色已保存，现有分配按新定义生效')
    await refreshAuthorization(); await load()
  } catch (cause) { formError.value = (cause as Error).message; report(cause) }
  finally { saving.value = false }
}
</script>

<template>
  <div class="page-heading">
    <div><span class="eyebrow">PLATFORM ROLES</span>
      <h1>平台角色</h1>
      <p>把功能资格与资源包组合成职责明确的角色</p></div>
    <div v-if="isAdmin" class="button-row">
      <RouterLink class="button" to="/organization">
        <Icon :size="16" name="UsersRound"/>
        组织授权
      </RouterLink>
      <button class="button primary" @click="edit()">
        <Icon :size="16" name="Plus"/>
        新建角色
      </button>
    </div>
  </div>
  <EmptyState v-if="!isAdmin" title="仅平台管理员可维护角色" description="资源使用与维护权限由有效角色和资源包分配提供。" icon="ShieldCheck" />
  <template v-else>
    <div class="notice-box"><Icon name="ShieldCheck" /><p>角色由平台维护。IAM 负责姓名、组织与启停；资源创建者保留本人资产的维护权限。</p></div>
    <section class="panel role-panel">
      <div class="toolbar"><label class="search-input"><Icon name="Search" :size="16" /><input v-model="search" aria-label="搜索角色" placeholder="搜索名称、编码或说明"></label><UiSelect v-model="status" class="compact-select" aria-label="角色状态"><option value="ALL">全部状态</option><option value="ENABLED">已启用</option><option value="DISABLED">已停用</option></UiSelect><button class="icon-button" aria-label="刷新角色" @click="load"><Icon name="RefreshCw" /></button></div>
      <PageState :loading="loading" :error="error" @retry="load">
        <EmptyState v-if="!filtered.length" title="没有匹配的角色" icon="ShieldCheck" />
        <div v-else class="role-list">
          <article v-for="role in visible" :key="role.id" class="role-card">
            <div class="role-title"><span class="role-icon"><Icon :name="role.systemRole ? 'ShieldCheck' : 'UsersRound'"
                                                                  :size="21"/></span>
              <div><h2>{{ role.name }}</h2><small>{{ role.code }}</small></div>
              <span :class="role.enabled ? 'status-published' : 'status-disabled'" class="badge">{{
                  role.enabled ? '已启用' : '已停用'
                }}</span>
              <button v-if="role.enabled" class="button small" @click="assignRole(role)">
                <Icon :size="14" name="UserRoundPlus"/>
                分配人员
              </button>
              <button v-if="role.systemRole !== 'PLATFORM_ADMIN'" :aria-label="`编辑角色 ${role.name}`"
                      class="button small" @click="edit(role)">
                <Icon :size="14" name="Pencil"/>
                编辑
              </button>
            </div>
            <p class="role-description">{{ role.description || '暂无角色说明' }}</p>
            <div class="role-capabilities"><span v-if="role.systemRole === 'PLATFORM_ADMIN'" class="badge">系统预置 · 定义不可编辑</span><span
                v-for="capability in role.capabilities" :key="capability"
                class="badge">{{ capabilityLabels[capability] || capability }}</span><span
                v-if="role.systemRole === 'PLATFORM_ADMIN'"
                class="hint">具备全部平台治理和资源权限，无需功能资格或资源包绑定。</span><span
                v-else-if="!role.capabilities.length" class="hint">无额外平台功能资格</span></div>
            <div class="role-bindings"><div v-for="binding in role.bundles" :key="binding.bundleId" class="role-binding"><Icon name="PackageOpen" :size="16" /><strong>{{ binding.bundleName || bundles.find(item => item.id === binding.bundleId)?.name || binding.bundleId }}</strong><span>{{ binding.actions.map(action => actionLabels[action] || action).join('、') }}</span></div><p v-if="!role.bundles.length" class="hint">未绑定资源包</p></div>
            <footer><span>{{ assignments.filter(item => item.roleId === role.id).length }} 条分配记录</span><RouterLink :to="{ path: '/organization', query: { roleId: role.id } }">查看分配<Icon name="ArrowUpRight" :size="14" /></RouterLink></footer>
          </article>
        </div>
      </PageState>
      <Pagination v-model:page="page" v-model:page-size="pageSize" :total="filtered.length" :loading="loading" />
    </section>
  </template>
  <Modal v-if="form" :title="editing ? '编辑角色' : '新建角色'" wide :busy="saving" :draft="form" v-slot="{ close }" @close="form = undefined">
    <form class="role-form" @submit.prevent="save"><fieldset :disabled="saving">
      <div class="form-grid"><label class="field"><span>角色名称</span><input v-model="form.name" maxlength="160"
                                                                              placeholder="例如：项目分析使用者"
                                                                              required></label><label
          class="field"><span>稳定编码</span><input v-model="form.code" :disabled="!!editing"
                                                    maxlength="80" pattern="[A-Za-z][A-Za-z0-9_\x2d]{0,79}"
                                                    placeholder="PROJECT_ANALYST" required><small
          class="hint">创建后不可修改</small></label></div>
      <label class="field"><span>角色说明</span><textarea v-model="form.description" rows="2" placeholder="说明适用人员与工作职责"></textarea></label>
      <label class="check-chip"><input v-model="form.enabled" type="checkbox">启用角色</label>
      <p v-if="!form.enabled" class="hint">停用后保留分配记录，角色的功能资格、资源操作与菜单立即失效。</p>
      <div v-if="editing?.systemRole === 'PLATFORM_ADMIN'" class="notice-box"><Icon name="ShieldCheck" /><p>此角色具有服务端预置的管理员标记。名称和编码不决定管理员身份。</p></div>
      <section class="role-form-section"><h3>平台功能资格</h3><p class="hint">用于新增和分配操作；已有资源的维护仍取决于资源动作或创建者身份。</p><div class="checkbox-list"><label v-for="(label, code) in capabilityLabels" :key="code" class="check-chip"><input v-model="form.capabilities" type="checkbox" :value="code">{{ label }}</label></div><p class="hint">管理资源包需配套“资源包与分配”菜单；分配授权需配套“组织与授权”菜单。</p></section>
      <section class="role-form-section"><div class="role-section-heading"><h3>绑定资源包与允许操作</h3><button class="button small" type="button" @click="form.bundles.push({ bundleId: '', actions: ['USE'] })"><Icon name="Plus" :size="14" />添加资源包</button></div><p class="hint">每个包分别设置动作。菜单随有效包关系提供入口。</p>
        <article v-for="(binding, index) in form.bundles" :key="index" class="binding-editor">
          <div class="binding-selector"><label class="field"><span>资源包 {{ index + 1 }}</span><UiSelect v-model="binding.bundleId" required :aria-label="`资源包 ${index + 1}`"><option value="">选择资源包</option><option v-for="bundle in bundles" :key="bundle.id" :value="bundle.id" :disabled="form.bundles.some((item, i) => i !== index && item.bundleId === bundle.id)">{{ bundle.name }} · {{ bundle.resourceIds.length }} 个资源 / {{ bundle.menuIds?.length || 0 }} 个菜单</option><option v-if="binding.bundleId && !bundles.some(item => item.id === binding.bundleId)" :value="binding.bundleId">已失效资源包 · {{ binding.bundleId }}</option></UiSelect></label><button class="icon-button" type="button" :aria-label="`移除资源包 ${index + 1}`" @click="form.bundles.splice(index, 1)"><Icon name="X" :size="16" /></button></div>
          <fieldset class="binding-actions"><legend>允许操作</legend><label v-for="(label, action) in actionLabels" :key="action" class="check-chip"><input v-model="binding.actions" type="checkbox" :value="action">{{ label }}</label></fieldset>
        </article><p v-if="!form.bundles.length" class="hint">尚未绑定资源包；可仅提供平台功能资格。</p>
      </section>
      <details v-if="editing" class="role-impact"><summary>本次变更影响 {{ affected.length }} 条现有分配</summary><p v-if="!affected.length" class="hint">该角色尚无分配记录。</p><ul v-else><li v-for="item in affected" :key="item.id">{{ subjectName(item) }} · {{ item.subjectType === 'USER' ? '指定人员' : item.orgScope === 'SUBTREE' ? '组织及下级' : '仅本级组织' }}</li></ul><p class="hint">新增包或操作将应用于以上对象；保存前由服务端复核。</p></details>
      <p v-if="formError" class="notice-box text-danger" role="alert">{{ formError }}</p>
      <div class="editor-actions"><button type="button" class="button" @click="close">取消</button><button class="button primary" :disabled="saving || !valid">{{ saving ? '正在保存…' : '保存角色' }}</button></div>
    </fieldset></form>
  </Modal>
  <Modal v-if="assignment" :busy="saving" :draft="assignment" title="分配平台角色" @close="assignment=undefined">
    <form class="role-form" @submit.prevent="saveAssignment">
      <fieldset :disabled="saving"><label class="field"><span>平台角色</span>
        <UiSelect v-model="assignment.roleId" required>
          <option v-for="role in roles.filter(item => item.enabled)" :key="role.id" :value="role.id">{{
              role.name
            }}
          </option>
        </UiSelect>
      </label><label class="field"><span>授权人员</span>
        <PersonPicker v-model="assignment.subjectId" :disabled="saving" :initial-person="assignmentPerson"
                      @selected="assignmentPerson=$event"/>
      </label>
        <div class="editor-actions">
          <button class="button" type="button" @click="assignment=undefined">取消</button>
          <button :disabled="saving || !assignment.subjectId || assignmentPerson?.enabled !== true"
                  class="button primary">
            {{ saving ? '分配中…' : '确认分配' }}
          </button>
        </div>
      </fieldset>
    </form>
  </Modal>
</template>

<style scoped>
.role-panel{overflow:hidden}.role-panel .toolbar{flex-wrap:wrap}.role-panel .search-input{flex:1;min-width:180px}.role-list{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:16px;padding:20px}.role-card{border:1px solid var(--border);border-radius:12px;padding:20px;min-width:0}.role-title{display:flex;align-items:center;gap:10px;flex-wrap:wrap}.role-title>div{flex:1;min-width:100px}.role-title h2{font-size:16px;overflow-wrap:anywhere}.role-title small{color:var(--muted);font-size:11px}.role-icon{display:grid;place-items:center;width:40px;height:40px;border-radius:10px;background:var(--primary-soft);color:var(--primary-ink)}.role-description{font-size:12px;color:var(--muted);line-height:1.7;margin:14px 0;overflow-wrap:anywhere}.role-capabilities{display:flex;flex-wrap:wrap;gap:6px;min-height:26px}.role-bindings{border-top:1px solid var(--border);margin-top:15px;padding-top:12px}.role-binding{display:flex;align-items:center;gap:8px;flex-wrap:wrap;font-size:12px;margin:8px 0}.role-binding>svg{color:var(--muted);flex:none}.role-binding>span{width:100%;padding-left:24px;color:var(--muted);font-size:11px}.role-card footer{display:flex;justify-content:space-between;gap:10px;border-top:1px solid var(--border);margin-top:16px;padding-top:12px;font-size:11px;color:var(--muted)}.role-card footer a{display:flex;align-items:center;gap:4px;color:var(--primary-ink)}.role-form>fieldset{border:0;padding:0;min-width:0}.role-form-section{border-top:1px solid var(--border);margin-top:22px;padding-top:20px}.role-form-section h3{font-size:14px}.role-form-section .hint{margin:10px 0;line-height:1.7}.role-section-heading{display:flex;justify-content:space-between;align-items:center;gap:10px}.binding-editor{padding:16px;background:var(--soft);border:1px solid var(--border);border-radius:10px;margin-top:12px}.binding-selector{display:flex;align-items:center;gap:10px}.binding-selector>.field{flex:1;min-width:0}.binding-actions{border:0;padding:0;display:flex;flex-wrap:wrap;gap:8px}.binding-actions legend{font-size:12px;margin-bottom:8px;color:var(--muted)}.role-impact{background:var(--soft);padding:14px;margin-top:20px;border-radius:8px;font-size:12px;line-height:1.9}.role-impact summary{cursor:pointer;font-weight:600}.role-impact ul{padding-left:20px}
@media(max-width:1150px){.role-list{grid-template-columns:minmax(0,1fr)}}@media(max-width:600px){.role-list{padding:12px}.role-card{padding:15px}.page-heading .button-row{flex-wrap:wrap}.role-section-heading{align-items:flex-start;flex-wrap:wrap}.role-panel .search-input{min-width:0;flex-basis:100%}.binding-editor{padding:12px}}
</style>
