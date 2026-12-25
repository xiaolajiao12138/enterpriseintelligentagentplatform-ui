<script lang="ts" setup>
import {computed, onBeforeUnmount, onMounted, ref, watch} from 'vue'
import EmptyState from './EmptyState.vue'
import OrganizationPicker from './OrganizationPicker.vue'
import Pagination from './Pagination.vue'
import PageState from './PageState.vue'
import Icon from './Icon.vue'
import {api, apiPage} from '../lib/api'
import type {PageResult, Person} from '../lib/types'

const props = withDefaults(defineProps<{
  modelValue: string;
  initialPerson?: Person;
  orgId?: string;
  disabled?: boolean
}>(), {disabled: false})
const emit = defineEmits<{ 'update:modelValue': [id: string]; selected: [person: Person | undefined] }>()
const organizationId = ref('')
// 页面已提供组织筛选时复用外部值，其余选人入口使用组件内的筛选。
const effectiveOrgId = computed(() => props.orgId ?? organizationId.value)
const source = ref<'local' | 'userhub'>('local'), search = ref(''),
    searchBy = ref<'displayName' | 'userName' | 'workNo' | 'userId'>('displayName')
const page = ref(1), pageSize = ref(8),
    result = ref<PageResult<Person>>({items: [], total: 0, page: 1, pageSize: 8, totalPages: 0})
const selected = ref<Person>(), loading = ref(false), error = ref(''), selectionError = ref(''), searched = ref(false)
let request = 0

watch(() => props.initialPerson, person => {
  if (person && person.id === props.modelValue) selected.value = person
}, {immediate: true})
watch(() => props.modelValue, async id => {
  if (!id) {
    selected.value = undefined;
    selectionError.value = '';
    emit('selected', undefined);
    return
  }
  if (selected.value?.id === id) return
  if (props.initialPerson?.id === id) {
    selected.value = props.initialPerson;
    return
  }
  selectionError.value = ''
  try {
    const people = await api<Person[]>(`/identity/users/lookup?${new URLSearchParams({ids: id})}`)
    if (props.modelValue !== id) return
    selected.value = people.find(person => person.id === id)
    emit('selected', selected.value)
  } catch (cause) {
    if (props.modelValue === id) {
      selected.value = undefined;
      selectionError.value = (cause as Error).message
    }
  }
}, {immediate: true})

async function load() {
  const current = ++request
  loading.value = false;
  error.value = ''
  if (source.value === 'userhub' && !search.value.trim()) {
    page.value = 1;
    result.value = {items: [], total: 0, page: 1, pageSize: pageSize.value, totalPages: 0};
    searched.value = false;
    return
  }
  loading.value = true
  try {
    const filters = source.value === 'userhub'
        ? {
          source: 'userhub',
          q: search.value.trim(),
          searchBy: searchBy.value,
          page: page.value,
          pageSize: pageSize.value
        }
        : {q: search.value.trim(), page: page.value, pageSize: pageSize.value}
    const next = await apiPage<Person>('/identity/users', {...filters, orgId: effectiveOrgId.value || undefined})
    if (current === request) {
      result.value = next;
      searched.value = true
    }
  } catch (cause) {
    if (current === request) error.value = (cause as Error).message
  } finally {
    if (current === request) loading.value = false
  }
}

watch(effectiveOrgId, () => {
  clear()
  page.value = 1
  result.value = {items: [], total: 0, page: 1, pageSize: pageSize.value, totalPages: 0}
  searched.value = false
  void load()
})

function setSource(value: 'local' | 'userhub') {
  if (props.disabled || source.value === value) return
  request++;
  loading.value = false
  source.value = value;
  page.value = 1;
  result.value.items = [];
  searched.value = false
  if (value === 'local') void load()
}

function choose(person: Person) {
  if (props.disabled || !person.enabled) return
  selected.value = person;
  emit('update:modelValue', person.id);
  emit('selected', person)
}

function clear() {
  selected.value = undefined;
  emit('update:modelValue', '');
  emit('selected', undefined)
}

onMounted(() => {
  void load()
})
onBeforeUnmount(() => {
  request++
})
</script>

<template>
  <div :aria-busy="loading" class="person-picker">
    <div class="person-picker-toolbar">
      <div v-if="orgId === undefined" class="person-picker-scope">
        <OrganizationPicker v-model="organizationId" :disabled="disabled" compact label="筛选组织"
                            placeholder="全部可选组织"/>
        <button v-if="organizationId" :disabled="disabled" aria-label="清除组织" class="icon-button person-picker-clear-organization"
                title="清除组织" type="button" @click="organizationId = ''">
          <Icon :size="15" name="X"/>
        </button>
      </div>
      <div aria-label="人员来源" class="person-picker-tabs" role="group">
        <button :aria-pressed="source === 'local'" :class="{ active: source === 'local' }" :disabled="disabled"
                type="button" @click="setSource('local')">本地已同步
        </button>
        <button :aria-pressed="source === 'userhub'" :class="{ active: source === 'userhub' }" :disabled="disabled"
                type="button" @click="setSource('userhub')">用户中心
        </button>
      </div>
    </div>
    <p v-if="orgId === undefined && organizationId" class="hint person-picker-scope-hint">包含所选组织及全部下级组织</p>
    <div v-if="selected" class="person-picker-selected">
      <Icon :size="16" aria-hidden="true" name="CircleCheck"/>
      <span><span class="person-picker-selected-label">已选</span><strong>{{ selected.name }}</strong><small
          :title="selected.id">{{ selected.userName || selected.workNo || selected.id }}</small></span>
      <button :disabled="disabled" class="text-button" type="button" @click="clear">清除</button>
    </div>
    <p v-if="selectionError" class="text-danger" role="alert">读取已选人员失败：{{ selectionError }}</p>
    <div class="person-picker-search">
      <label v-if="source === 'userhub'" class="person-picker-search-field"><span class="sr-only">查询字段</span><select
          v-model="searchBy" :disabled="disabled">
        <option value="displayName">姓名</option>
        <option value="userName">用户账号</option>
        <option value="workNo">工号</option>
        <option value="userId">用户 ID</option>
      </select></label>
      <label class="search-input">
        <Icon :size="16" aria-hidden="true" name="Search"/>
        <input v-model="search" :disabled="disabled" aria-label="搜索人员"
                                         :placeholder="source === 'userhub' ? '输入查询内容后搜索用户中心' : '搜索已同步人员'"
                                         @keydown.enter.prevent.stop="page = 1; load()"></label>
      <button :disabled="disabled || loading || (source === 'userhub' && !search.trim())"
              class="button primary small person-picker-search-button"
              type="button" @click="page = 1; load()">搜索
      </button>
    </div>
    <p v-if="source === 'userhub' && !searched && !loading && !error" class="hint">输入姓名、账号、工号或真实用户 ID
      后搜索；不会自动查询全员。</p>
    <div v-else class="person-picker-list">
      <PageState :error="error" :loading="loading" @retry="load">
      <EmptyState v-if="!result.items.length" title="没有匹配的人员"/>
      <div v-else class="person-picker-results">
        <button v-for="person in result.items" :key="person.id" :aria-pressed="selected?.id === person.id" :disabled="disabled || !person.enabled"
                :title="`${person.name} · ${person.userName || person.workNo || person.id} · 用户 ID：${person.id}`"
                class="person-picker-option" type="button"
                @click="choose(person)"><span aria-hidden="true" class="person-picker-avatar">{{
            person.name.slice(0, 1)
          }}</span>
          <span class="person-picker-person"><strong>{{
              person.name
            }}</strong><small>{{ person.userName || person.workNo || person.id }}</small></span>
          <Icon v-if="selected?.id === person.id" :size="17" aria-hidden="true" class="person-picker-check"
                name="Check"/>
          <span v-else :class="{'is-disabled': !person.enabled}"
                class="person-picker-status">{{ person.enabled ? '有效' : '已停用' }}</span>
        </button>
      </div>
      </PageState>
    </div>
    <Pagination v-if="searched" :loading="loading" :page="page" :page-size="pageSize" :page-sizes="[8,20,50]"
                :total="result.total" @update:page="page = $event; load()"
                @update:page-size="pageSize = $event; page = 1; load()"/>
  </div>
</template>

<style scoped>
.person-picker {
  display: grid;
  gap: 12px;
  min-width: 0
}

.person-picker-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0
}

.person-picker-scope {
  flex: 1;
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0
}

.person-picker-scope > .organization-picker {
  flex: 1;
  min-width: 0
}

.person-picker-clear-organization {
  flex: none;
  width: 28px;
  height: 32px
}

.person-picker-tabs {
  display: flex;
  flex: none;
  gap: 2px;
  padding: 3px;
  background: var(--soft);
  border: 1px solid var(--border);
  border-radius: 8px
}

.person-picker-tabs button {
  min-height: 32px;
  padding: 6px 11px;
  border: 1px solid transparent;
  border-radius: 5px;
  background: transparent;
  color: var(--muted);
  font: inherit;
  font-size: 12px;
  white-space: nowrap;
  cursor: pointer
}

.person-picker-tabs button.active {
  background: var(--surface);
  border-color: var(--border);
  color: var(--text);
  font-weight: 550
}

.person-picker-tabs button:disabled {
  opacity: .55;
  cursor: not-allowed
}

.person-picker-scope-hint {
  margin: -6px 0 0;
  font-size: 12px
}

.person-picker-search {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0
}

.person-picker-search-field {
  flex: none;
  width: 94px;
  margin: 0;
  min-width: 0
}

.person-picker-search-field .sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap
}

.person-picker-search-field select {
  width: 100%;
  min-height: 40px;
  padding: 8px;
  font-size: 12px
}

.person-picker-search .search-input {
  flex: 1;
  gap: 8px;
  min-width: 0;
  min-height: 40px;
  padding: 0 11px
}

.person-picker-search .search-input input {
  min-width: 0;
  width: 100%;
  padding: 0;
  border: 0;
  border-radius: 0;
  background: transparent;
  box-shadow: none
}

.person-picker-search .search-input > svg {
  flex: none
}

.person-picker-search-button {
  flex: none;
  min-height: 40px;
  padding: 8px 15px
}

.person-picker-list {
  min-width: 0;
  min-height: 180px;
  border: 1px solid var(--border);
  border-radius: 8px;
  overflow: hidden
}

.person-picker-list :deep(.loading-state), .person-picker-list :deep(.error-state) {
  min-height: 180px;
  padding: 20px
}

.person-picker-results {
  display: grid;
  max-height: 300px;
  overflow: auto
}

.person-picker-option {
  display: grid;
  grid-template-columns: 32px minmax(0, 1fr) auto;
  align-items: center;
  gap: 11px;
  min-width: 0;
  min-height: 60px;
  padding: 10px 12px;
  border: 0;
  border-bottom: 1px solid var(--border);
  border-radius: 0;
  background: transparent;
  color: var(--text);
  text-align: left;
  font: inherit;
  cursor: pointer;
  transition: background .15s
}

.person-picker-option:last-child {
  border-bottom: 0
}

.person-picker-option:hover:not(:disabled) {
  background: var(--soft)
}

.person-picker-option:disabled {
  opacity: .55;
  cursor: not-allowed
}

.person-picker-option[aria-pressed=true] {
  background: var(--primary-soft);
  box-shadow: inset 2px 0 var(--primary)
}

.person-picker-option:focus-visible {
  outline-offset: -3px
}

.person-picker-avatar {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border-radius: 8px;
  background: var(--soft);
  color: var(--text-secondary);
  font-size: 13px;
  font-weight: 550
}

.person-picker-person {
  display: grid;
  gap: 3px;
  min-width: 0
}

.person-picker-person strong, .person-picker-person small, .person-picker-selected strong, .person-picker-selected small {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis
}

.person-picker-person strong, .person-picker-selected strong {
  font-size: 13px;
  font-weight: 550;
  line-height: 19px
}

.person-picker-person small, .person-picker-selected small, .person-picker-selected-label {
  color: var(--muted);
  font-size: 12px;
  line-height: 17px
}

.person-picker-status {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--success);
  font-size: 12px;
  white-space: nowrap
}

.person-picker-status::before {
  content: '';
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor
}

.person-picker-status.is-disabled {
  color: var(--muted)
}

.person-picker-check {
  color: var(--primary)
}

.person-picker-selected {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 9px 11px;
  border-radius: 7px;
  background: var(--primary-soft);
  color: var(--primary)
}

.person-picker-selected > svg, .person-picker-selected > button {
  flex: none
}

.person-picker-selected > span {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 1;
  min-width: 0
}

.person-picker > :deep(.pagination) {
  padding: 10px 0 0;
  gap: 8px
}

.person-picker > :deep(.pagination .pagination-range), .person-picker > :deep(.pagination .pagination-size > span:first-child) {
  display: none
}

.person-picker > :deep(.pagination .pagination-controls) {
  width: auto;
  gap: 10px;
  flex-wrap: nowrap
}

.person-picker > :deep(.pagination .pagination-size > .ui-select) {
  width: 80px
}

.person-picker > :deep(.pagination .ui-select-trigger) {
  gap: 4px;
  min-height: 32px;
  padding: 5px 7px
}

.person-picker > :deep(.pagination .ui-select-trigger > svg) {
  width: 14px;
  height: 14px
}

.person-picker > :deep(.pagination .pagination-pages) {
  flex-wrap: nowrap;
  gap: 2px
}

.person-picker > :deep(.pagination .pagination-page), .person-picker > :deep(.pagination .pagination-arrow) {
  width: 26px;
  min-width: 26px;
  height: 30px
}

.person-picker > :deep(.pagination .pagination-ellipsis) {
  width: 16px;
  height: 30px
}

@media (max-width: 520px) {
  .person-picker-toolbar {
    flex-direction: column;
    align-items: stretch;
    gap: 8px
  }

  .person-picker-tabs button {
    flex: 1
  }

  .person-picker-search-field {
    width: 82px
  }

  .person-picker-search-button {
    padding-inline: 12px
  }

  .person-picker-selected small {
    display: none
  }

  .person-picker > :deep(.pagination .pagination-controls) {
    justify-content: space-between;
    width: 100%;
    gap: 8px;
    flex-wrap: wrap
  }

  .person-picker > :deep(.pagination .pagination-size > .ui-select) {
    width: 76px
  }

  .person-picker > :deep(.pagination .pagination-pages) {
    gap: 1px
  }

  .person-picker > :deep(.pagination .pagination-page), .person-picker > :deep(.pagination .pagination-arrow) {
    width: 24px;
    min-width: 24px
  }

  .person-picker > :deep(.pagination .pagination-ellipsis) {
    width: 12px
  }
}

@media (prefers-reduced-motion: reduce) {
  .person-picker-option {
    transition: none
  }
}
</style>
