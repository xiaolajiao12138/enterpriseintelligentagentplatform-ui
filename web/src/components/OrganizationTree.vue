<script lang="ts" setup>
import type {VNode} from 'vue'
import {defineComponent, h, onBeforeUnmount, onMounted, reactive, ref} from 'vue'
import {apiPage} from '../lib/api'
import type {Organization} from '../lib/types'

const props = withDefaults(defineProps<{
  modelValue?: string;
  values?: string[];
  multiple?: boolean;
  disabled?: boolean;
  max?: number
}>(), {modelValue: '', values: () => [], multiple: false, disabled: false, max: 100})
const emit = defineEmits<{
  'update:modelValue': [id: string];
  'update:values': [ids: string[]];
  selected: [organizations: Organization[]];
  loaded: [organizations: Organization[]]
}>()

interface Branch {
  ids: string[];
  page: number;
  totalPages: number;
  loading: boolean;
  error: string
}

const branches = reactive<Record<string, Branch>>({}), organizations = ref<Record<string, Organization>>({}),
    expanded = reactive(new Set<string>())
let generation = 0

async function loadBranch(parentId = '', more = false) {
  if (!branches[parentId]) branches[parentId] = {ids: [], page: 0, totalPages: 0, loading: false, error: ''}
  const branch = branches[parentId]
  if (branch.loading) return
  const current = generation, page = more ? branch.page + 1 : 1
  branch.loading = true;
  branch.error = ''
  try {
    const result = await apiPage<Organization>('/identity/organizations', {
      parentId: parentId || undefined,
      page,
      pageSize: 13
    })
    if (current !== generation) return
    organizations.value = {...organizations.value, ...Object.fromEntries(result.items.map(item => [item.id, item]))}
    branch.ids = more ? [...new Set([...branch.ids, ...result.items.map(item => item.id)])] : result.items.map(item => item.id)
    branch.page = result.page;
    branch.totalPages = result.totalPages
    emit('loaded', result.items)
  } catch (cause) {
    if (current === generation) branch.error = (cause as Error).message
  } finally {
    if (current === generation) branch.loading = false
  }
}

function toggleExpanded(organization: Organization) {
  if (props.disabled) return
  if (expanded.has(organization.id)) expanded.delete(organization.id)
  else {
    expanded.add(organization.id);
    if (!branches[organization.id]) void loadBranch(organization.id)
  }
}

function choose(organization: Organization) {
  if (props.disabled) return
  if (!props.multiple) {
    emit('update:modelValue', organization.id);
    emit('selected', [organization]);
    return
  }
  const selected = props.values.includes(organization.id)
  if (!selected && props.values.length >= props.max) return
  const ids = selected ? props.values.filter(id => id !== organization.id) : [...props.values, organization.id]
  emit('update:values', ids)
  emit('selected', ids.map(id => organizations.value[id]).filter((item): item is Organization => !!item))
}

async function reload() {
  generation++;
  expanded.clear();
  organizations.value = {}
  for (const key of Object.keys(branches)) delete branches[key]
  await loadBranch()
}

defineExpose({reload, getOrganization: (id: string) => organizations.value[id]})

// 原生嵌套列表保留真实父子关系；展开与选择是两个独立控件。
const BranchList = defineComponent({
  name: 'OrganizationBranchList',
  props: {parentId: {type: String, default: ''}},
  setup(branchProps): () => VNode | null {
    return () => {
      const branch = branches[branchProps.parentId]
      if (!branch) return null
      const items = branch.ids.map(id => {
        const organization = organizations.value[id]!
        const selected = props.multiple ? props.values.includes(id) : props.modelValue === id
        const path = organization.path.map(item => item.name).join(' / ')
        return h('li', {key: id, class: 'organization-tree-item'}, [
          h('div', {class: ['organization-tree-row', {active: selected}]}, [
            organization.hasChildren
                ? h('button', {
                  type: 'button',
                  class: 'organization-tree-expand',
                  disabled: props.disabled,
                  'aria-expanded': expanded.has(id),
                  'aria-label': `${expanded.has(id) ? '收起' : '展开'}${organization.name}`,
                  onClick: () => toggleExpanded(organization)
                }, [h('span', {'aria-hidden': 'true'}, expanded.has(id) ? '▾' : '▸')])
                : h('span', {class: 'organization-tree-spacer', 'aria-hidden': 'true'}),
            props.multiple
                ? h('label', {class: 'organization-tree-choice', title: path}, [h('input', {
                  type: 'checkbox',
                  checked: selected,
                  disabled: props.disabled || (!selected && props.values.length >= props.max),
                  onChange: () => choose(organization)
                }), h('span', organization.name)])
                : h('button', {
                  type: 'button',
                  class: 'organization-tree-choice',
                  disabled: props.disabled,
                  'aria-pressed': selected,
                  title: path,
                  onClick: () => choose(organization)
                }, organization.name),
          ]),
          expanded.has(id) ? h(BranchList, {parentId: id}) : null,
        ])
      })
      if (branch.loading) items.push(h('li', {
        key: 'loading',
        class: 'organization-tree-state',
        role: 'status'
      }, '正在加载组织…'))
      else if (branch.error) items.push(h('li', {
        key: 'error',
        class: 'organization-tree-state'
      }, [h('p', {class: 'text-danger', role: 'alert'}, branch.error), h('button', {
        type: 'button',
        class: 'button small',
        disabled: props.disabled,
        onClick: () => void loadBranch(branchProps.parentId, branch.page > 0)
      }, '重试')]))
      else if (!branch.ids.length) items.push(h('li', {
        key: 'empty',
        class: 'organization-tree-state'
      }, branchProps.parentId ? '暂无下级组织' : '暂无组织'))
      else if (branch.page < branch.totalPages) items.push(h('li', {
        key: 'more',
        class: 'organization-tree-state'
      }, [h('button', {
        type: 'button',
        class: 'text-button',
        disabled: props.disabled,
        onClick: () => void loadBranch(branchProps.parentId, true)
      }, '加载更多组织')]))
      return h('ul', {
        class: 'organization-tree-list',
        'aria-label': branchProps.parentId ? '下级组织' : '组织目录',
        'aria-busy': branch.loading
      }, items)
    }
  },
})
onMounted(() => {
  void loadBranch()
})
onBeforeUnmount(() => {
  generation++
})
</script>

<template>
  <div class="organization-tree">
    <BranchList/>
  </div>
</template>

<style scoped>
.organization-tree {
  min-width: 0
}

.organization-tree :deep(.organization-tree-list) {
  list-style: none;
  margin: 0;
  padding: 0
}

.organization-tree :deep(.organization-tree-list .organization-tree-list) {
  margin-left: 17px;
  padding-left: 6px;
  border-left: 1px solid var(--border)
}

.organization-tree :deep(.organization-tree-row) {
  display: flex;
  align-items: center;
  gap: 2px;
  min-height: 38px;
  border-radius: 5px
}

.organization-tree :deep(.organization-tree-row.active) {
  background: var(--primary-soft);
  color: var(--primary-ink)
}

.organization-tree :deep(.organization-tree-expand), .organization-tree :deep(.organization-tree-spacer) {
  display: grid;
  place-items: center;
  flex: none;
  width: 28px;
  min-height: 36px;
  border: 0;
  background: transparent;
  color: inherit;
  font: inherit
}

.organization-tree :deep(.organization-tree-choice) {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 1;
  min-width: 0;
  min-height: 38px;
  margin: 0;
  padding: 6px 8px 6px 2px;
  border: 0;
  background: transparent;
  color: inherit;
  text-align: left;
  font: inherit;
  font-size: 12px;
  overflow-wrap: anywhere;
  cursor: pointer
}

.organization-tree :deep(.organization-tree-choice input) {
  flex: none
}

.organization-tree :deep(button:focus-visible), .organization-tree :deep(input:focus-visible) {
  outline: 2px solid var(--primary);
  outline-offset: 1px
}

.organization-tree :deep(button:disabled), .organization-tree :deep(label:has(input:disabled)) {
  opacity: .55;
  cursor: not-allowed
}

.organization-tree :deep(.organization-tree-state) {
  padding: 8px 10px;
  color: var(--muted);
  font-size: 12px;
  overflow-wrap: anywhere
}

.organization-tree :deep(.organization-tree-state p) {
  margin: 0 0 8px
}
</style>
