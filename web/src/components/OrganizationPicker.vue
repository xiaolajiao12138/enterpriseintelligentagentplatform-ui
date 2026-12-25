<script lang="ts" setup>
import {computed, onBeforeUnmount, ref, watch} from 'vue'
import Modal from './Modal.vue'
import OrganizationTree from './OrganizationTree.vue'
import Pagination from './Pagination.vue'
import PageState from './PageState.vue'
import EmptyState from './EmptyState.vue'
import Icon from './Icon.vue'
import {apiPage} from '../lib/api'
import {lookupOrganizations} from '../lib/organizations'
import type {Organization, PageResult} from '../lib/types'

const props = withDefaults(defineProps<{
  modelValue?: string;
  multiple?: boolean;
  values?: string[];
  disabled?: boolean;
  required?: boolean;
  placeholder?: string;
  label?: string;
  compact?: boolean
}>(), {
  modelValue: '',
  multiple: false,
  values: () => [],
  disabled: false,
  required: false,
  placeholder: '请选择组织',
  label: '选择组织',
  compact: false
})
const emit = defineEmits<{
  'update:modelValue': [id: string];
  'update:values': [ids: string[]];
  selected: [organizations: Organization[]]
}>()
const open = ref(false), draftIds = ref<string[]>([]), organizations = ref<Record<string, Organization>>({}),
    selectionError = ref(''), selectionLoading = ref(false)
const search = ref(''), query = ref(''), page = ref(1), pageSize = ref(13), loading = ref(false), error = ref(''),
    draftError = ref('')
const result = ref<PageResult<Organization>>({items: [], total: 0, page: 1, pageSize: 13, totalPages: 0})
const selectedIds = computed(() => [...new Set(props.multiple ? props.values : props.modelValue ? [props.modelValue] : [])])
const selectionLabel = computed(() => selectedIds.value.length ? selectedIds.value.map(id => organizations.value[id]?.name || id).join('、') : props.placeholder)
const searching = computed(() => !!search.value.trim())
let selectionRequest = 0, searchRequest = 0

function cache(items: Organization[]) {
  organizations.value = {...organizations.value, ...Object.fromEntries(items.map(item => [item.id, item]))}
}

function organizationPath(organization: Organization) {
  return organization.path.map(item => item.name).join(' / ') || organization.name
}

async function resolveSelection() {
  const request = ++selectionRequest, ids = selectedIds.value.filter(id => !organizations.value[id])
  selectionError.value = '';
  selectionLoading.value = !!ids.length
  if (!ids.length) return
  try {
    const items = await lookupOrganizations(ids);
    if (request === selectionRequest) cache(items)
  } catch (cause) {
    if (request === selectionRequest) selectionError.value = (cause as Error).message
  } finally {
    if (request === selectionRequest) selectionLoading.value = false
  }
}

watch(() => selectedIds.value.join(','), () => void resolveSelection(), {immediate: true})

function openPicker() {
  if (props.disabled) return
  draftIds.value = [...selectedIds.value];
  search.value = '';
  query.value = '';
  page.value = 1;
  error.value = '';
  draftError.value = ''
  pageSize.value = 13
  result.value = {items: [], total: 0, page: 1, pageSize: 13, totalPages: 0}
  open.value = true
}

function closePicker() {
  open.value = false;
  searchRequest++;
  loading.value = false
}

function setDraft(ids: string[]) {
  draftIds.value = ids;
  draftError.value = ''
}

function choose(organization: Organization) {
  cache([organization])
  if (!props.multiple) {
    setDraft([organization.id]);
    return
  }
  if (draftIds.value.includes(organization.id)) setDraft(draftIds.value.filter(id => id !== organization.id))
  else if (draftIds.value.length < 100) setDraft([...draftIds.value, organization.id])
}

async function loadSearch() {
  if (!open.value || !query.value || query.value !== search.value.trim()) return
  const request = ++searchRequest, currentQuery = query.value
  loading.value = true;
  error.value = ''
  try {
    const next = await apiPage<Organization>('/identity/organizations', {
      q: currentQuery,
      page: page.value,
      pageSize: pageSize.value
    })
    if (!open.value || request !== searchRequest) return
    result.value = next;
    cache(next.items)
  } catch (cause) {
    if (open.value && request === searchRequest) error.value = (cause as Error).message
  } finally {
    if (request === searchRequest) loading.value = false
  }
}

function submitSearch() {
  query.value = search.value.trim();
  page.value = 1;
  void loadSearch()
}

watch(search, () => {
  searchRequest++;
  loading.value = false;
  error.value = '';
  if (!search.value.trim()) query.value = ''
}, {flush: 'sync'})

function confirm() {
  if (props.disabled) return
  if (props.required && !draftIds.value.length) {
    draftError.value = '请选择组织';
    return
  }
  if (draftIds.value.length > 100) {
    draftError.value = '一次最多选择 100 个组织';
    return
  }
  const ids = [...draftIds.value]
  if (props.multiple) emit('update:values', ids)
  else emit('update:modelValue', ids[0] || '')
  emit('selected', ids.map(id => organizations.value[id]).filter((item): item is Organization => !!item))
  closePicker()
}

onBeforeUnmount(() => {
  selectionRequest++;
  searchRequest++
})
</script>

<template>
  <div class="organization-picker">
    <button :aria-expanded="open" :aria-label="label" :disabled="disabled" aria-haspopup="dialog"
            :class="{'organization-picker-trigger-compact': compact}" :title="compact ? selectionLabel : undefined"
            class="button organization-picker-trigger" type="button" @click="openPicker">
      <template v-if="compact">
        <Icon :size="16" aria-hidden="true" name="Building2"/>
        <span class="organization-picker-summary">{{ selectionLabel }}</span>
        <Icon :size="14" aria-hidden="true" name="ChevronDown"/>
      </template>
      <template v-else>{{ label }}<span v-if="selectedIds.length">（{{ selectedIds.length }}）</span></template>
    </button>
    <input v-if="required" :aria-label="label" :disabled="disabled" :value="selectedIds.join(',')"
           class="organization-picker-validation" required tabindex="-1" @invalid.prevent="openPicker">
    <p v-if="!compact" class="organization-picker-summary">{{ selectionLabel }}</p>
    <p v-if="selectionLoading" class="hint" role="status">正在读取已选组织…</p>
    <div v-if="selectionError" class="text-danger" role="alert">读取已选组织失败：{{ selectionError }}
      <button :disabled="disabled" class="text-button" type="button" @click="resolveSelection">重试</button>
    </div>
    <Modal v-if="open" :title="label" wide @close="closePicker">
      <div class="organization-picker-dialog">
        <p class="hint">{{
            multiple ? '可选择多个组织，最多 100 个；选择父组织只选择其本身。' : '选择一个组织；展开箭头可逐级查看下级。'
          }}</p>
        <div class="organization-picker-search"><label class="search-input"><input v-model="search" aria-label="搜索组织"
                                                                                   autofocus
                                                                                   placeholder="搜索组织名称，按路径区分同名组织"
                                                                                   @keydown.enter.prevent.stop="submitSearch"></label>
          <button :disabled="loading || !search.trim()" class="button small" type="button" @click="submitSearch">搜索
          </button>
          <button v-if="search" class="text-button" type="button" @click="search = ''">返回目录</button>
        </div>
        <div class="organization-picker-directory">
          <OrganizationTree v-show="!searching" :disabled="disabled" :model-value="draftIds[0] || ''" :multiple="multiple"
                            :values="draftIds" @loaded="cache"
                            @update:model-value="setDraft($event ? [$event] : [])" @update:values="setDraft"/>
          <template v-if="searching">
            <p v-if="query !== search.trim()" class="hint">输入完成后点击搜索或按 Enter。</p>
            <template v-else>
              <PageState :error="error" :loading="loading" @retry="loadSearch">
                <EmptyState v-if="!result.items.length" title="没有匹配的组织"/>
                <ul v-else class="organization-picker-results">
                  <li v-for="organization in result.items" :key="organization.id"><label v-if="multiple"
                                                                                         :class="{ selected: draftIds.includes(organization.id) }"
                                                                                         class="organization-picker-option"><input
                      :checked="draftIds.includes(organization.id)" :disabled="disabled || (!draftIds.includes(organization.id) && draftIds.length >= 100)"
                      type="checkbox"
                      @change="choose(organization)"><span><strong>{{
                      organization.name
                    }}</strong><small>{{ organizationPath(organization) }}</small></span></label>
                    <button v-else :aria-pressed="draftIds.includes(organization.id)" :disabled="disabled" class="organization-picker-option"
                            type="button" @click="choose(organization)">
                      <span><strong>{{ organization.name }}</strong><small>{{ organizationPath(organization) }}</small></span>
                    </button>
                  </li>
                </ul>
              </PageState>
              <Pagination :loading="loading" :page="page" :page-size="result.pageSize" :page-sizes="[13,20,50]"
                          :total="result.total" @update:page="page = $event; loadSearch()"
                          @update:page-size="pageSize = $event; page = 1; loadSearch()"/>
            </template>
          </template>
        </div>
        <div class="organization-picker-selection"><strong>已选 {{ draftIds.length }}{{ multiple ? ' / 100' : '' }}
          个组织</strong>
          <p v-if="!draftIds.length" class="hint">尚未选择组织</p>
          <ul v-else>
            <li v-for="id in draftIds" :key="id"><span
                :title="organizations[id] ? organizationPath(organizations[id]!) : id">{{
                organizations[id]?.name || id
              }}</span>
              <button :aria-label="`移除${organizations[id]?.name || id}`" :disabled="disabled" class="text-button"
                      type="button"
                      @click="setDraft(draftIds.filter(item => item !== id))">移除
              </button>
            </li>
          </ul>
        </div>
        <p v-if="draftError" class="text-danger" role="alert">{{ draftError }}</p>
      </div>
      <template #footer>
        <div class="editor-actions">
          <button class="button" type="button" @click="closePicker">取消</button>
          <button :disabled="disabled || draftIds.length > 100 || (required && !draftIds.length)" class="button primary"
                  type="button" @click="confirm">确认选择
          </button>
        </div>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.organization-picker {
  position: relative;
  display: grid;
  gap: 7px;
  min-width: 0
}

.organization-picker-trigger {
  justify-self: start
}

.organization-picker-trigger-compact {
  justify-self: stretch;
  width: 100%;
  min-height: 40px;
  padding: 9px 11px;
  gap: 8px;
  text-align: left
}

.organization-picker-trigger-compact > svg {
  flex: none;
  color: var(--muted)
}

.organization-picker-trigger-compact > .organization-picker-summary {
  flex: 1;
  min-width: 0;
  color: var(--text);
  font-size: 13px;
  line-height: 20px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis
}

.organization-picker-summary {
  margin: 0;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.6;
  overflow-wrap: anywhere
}

.organization-picker-validation {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  border: 0;
  opacity: 0;
  pointer-events: none
}

.organization-picker-dialog {
  display: grid;
  gap: 14px;
  min-width: 0
}

.organization-picker-search {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap
}

.organization-picker-search .search-input {
  flex: 1;
  min-width: 180px
}

.organization-picker-directory {
  max-height: 340px;
  min-height: 120px;
  overflow: auto;
  border: 1px solid var(--border);
  border-radius: 7px;
  padding: 8px
}

.organization-picker-results {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: 5px
}

.organization-picker-option {
  display: flex;
  align-items: center;
  gap: 9px;
  width: 100%;
  padding: 10px;
  border: 1px solid var(--border);
  border-radius: 5px;
  background: var(--surface);
  color: var(--text);
  text-align: left;
  font: inherit;
  cursor: pointer
}

.organization-picker-option.selected, .organization-picker-option[aria-pressed=true] {
  border-color: var(--primary);
  background: var(--primary-soft)
}

.organization-picker-option > span {
  display: grid;
  gap: 4px;
  min-width: 0;
  overflow-wrap: anywhere
}

.organization-picker-option strong {
  font-size: 13px
}

.organization-picker-option small {
  font-size: 11px;
  color: var(--muted)
}

.organization-picker-option input {
  flex: none
}

.organization-picker-option:disabled, .organization-picker-option:has(input:disabled) {
  opacity: .55;
  cursor: not-allowed
}

.organization-picker-selection {
  font-size: 12px
}

.organization-picker-selection > strong {
  font-weight: 550
}

.organization-picker-selection ul {
  list-style: none;
  padding: 0;
  margin: 8px 0 0;
  display: flex;
  flex-wrap: wrap;
  gap: 7px;
  max-height: 160px;
  overflow: auto
}

.organization-picker-selection li {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  border: 1px solid var(--border);
  border-radius: 5px;
  min-width: 0;
  max-width: 100%
}

.organization-picker-selection li > span {
  overflow-wrap: anywhere
}

.organization-picker :deep(.pagination) {
  padding: 12px 4px;
  gap: 8px
}
</style>
