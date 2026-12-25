<script setup lang="ts">
import { defineComponent, h } from 'vue'
import CreationFileReference from './CreationFileReference.vue'
import { createA2uiAction, readBinding, updateBinding } from '../lib/resourceCreation/a2ui'
import type { A2uiBinding, A2uiSurfaceState } from '../lib/resourceCreation/a2ui'
const props = defineProps<{ surface: A2uiSurfaceState; disabled?: boolean }>()
const emit = defineEmits<{ action: [message: ReturnType<typeof createA2uiAction>]; error: [error: Error] }>()
const Renderer = defineComponent({
  props: { node: { type: String, required: true } },
  setup(nodeProps) {
    function value(binding?: A2uiBinding) { return binding ? readBinding(props.surface, binding) : '' }
    function write(binding: A2uiBinding | undefined, entry: unknown) { if (!binding?.path || props.disabled || props.surface.readOnly) return; try { updateBinding(props.surface, binding.path, entry) } catch (cause) { emit('error', cause as Error) } }
    return (): any => {
      const component = props.surface.components[nodeProps.node], disabled = props.disabled || props.surface.readOnly
      if ('Column' in component || 'Row' in component) {
        const layout = 'Column' in component ? component.Column : component.Row
        return h('div', { class: 'Column' in component ? 'a2ui-column' : 'button-row' }, layout.children.explicitList.map(node => h(Renderer, { node, key: node })))
      }
      if ('Text' in component) return h('p', { class: `a2ui-${component.Text.usageHint || 'body'}` }, String(value(component.Text.text) ?? ''))
      if ('TextField' in component) {
        const field = component.TextField
        return h('label', { class: 'a2ui-field' }, [String(value(field.label)), h(field.textFieldType === 'longText' ? 'textarea' : 'input', { value: value(field.text), disabled, rows: field.textFieldType === 'longText' ? 9 : undefined, type: field.textFieldType === 'number' ? 'number' : field.textFieldType === 'date' ? 'date' : field.textFieldType === 'obscured' ? 'password' : 'text', onInput: (event: Event) => write(field.text, (event.target as HTMLInputElement).value) })])
      }
      if ('CheckBox' in component) { const field = component.CheckBox; return h('label', [h('input', { type: 'checkbox', checked: value(field.value) === true, disabled, onChange: (event: Event) => write(field.value, (event.target as HTMLInputElement).checked) }), String(value(field.label))]) }
      if ('DateTimeInput' in component) { const field = component.DateTimeInput; return h('label', ['绝对时间（保留明确时区或偏移，例 2026-11-04T09:00:00+08:00）', h('input', { value: value(field.value), disabled, onInput: (event: Event) => write(field.value, (event.target as HTMLInputElement).value) })]) }
      if ('MultipleChoice' in component) { const field = component.MultipleChoice; const selected = value(field.selections); const values = Array.isArray(selected) ? selected : selected && typeof selected === 'object' ? Object.values(selected) : []; return h('select', { multiple: field.maxAllowedSelections !== 1, disabled, value: field.maxAllowedSelections === 1 ? values[0] || '' : values, onChange: (event: Event) => write(field.selections, [...(event.target as HTMLSelectElement).selectedOptions].map(option => option.value)) }, field.options.map(option => h('option', { value: option.value }, String(value(option.label))))) }
      if ('FileReference' in component) { const field = component.FileReference; const selected = value(field.fileIds); return h(CreationFileReference, { label: String(value(field.label)), purpose: field.purpose, disabled, modelValue: Array.isArray(selected) ? selected : selected && typeof selected === 'object' ? Object.values(selected) as string[] : [], 'onUpdate:modelValue': (files: string[]) => write(field.fileIds, files) }) }
      if ('Button' in component) return h('button', { type: 'button', class: component.Button.primary ? 'button primary' : 'button', disabled: disabled || (props.surface.dirty && component.Button.action.name === 'confirm_create'), onClick: () => { try { emit('action', createA2uiAction(props.surface, nodeProps.node)) } catch (cause) { emit('error', cause as Error) } } }, [h(Renderer, { node: component.Button.child })])
      throw new Error('A2UI_COMPONENT_UNSUPPORTED')
    }
  },
})
</script>
<template><section v-if="surface.active && surface.root" class="a2ui-surface"><p v-if="surface.dirty" class="notice-box warning">配置已修改，须先更新预览；当前不能确认旧修订。</p><Renderer :node="surface.root" /></section></template>
<style scoped>
.a2ui-surface { border:1px solid var(--line);border-radius:12px;padding:16px;margin:12px 0;overflow-wrap:anywhere }
.a2ui-surface :deep(.a2ui-column) { display:flex;flex-direction:column;gap:12px }
.a2ui-surface :deep(label) { display:flex;gap:8px;align-items:flex-start;flex-wrap:wrap }
.a2ui-surface :deep(.a2ui-field) { flex-direction:column }
.a2ui-surface :deep(textarea) { width:100%;font-family:monospace;resize:vertical }
.a2ui-surface :deep(input:not([type=checkbox])),.a2ui-surface :deep(select) { max-width:100% }
.a2ui-surface :deep(button p) { margin:0 }
</style>
