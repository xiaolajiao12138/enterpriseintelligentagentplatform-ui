<script lang="ts">
import { defineComponent, getCurrentInstance, h, nextTick, onBeforeUnmount, onMounted, onUpdated, ref, Teleport, type PropType, type VNode } from 'vue'
import Icon from './Icon.vue'
import { focusFromSelect } from '../lib/editorGuard'

type SelectOption = { value: unknown; label: string; disabled: boolean; hidden: boolean; index: number; group: string; groupId: number; selected: boolean }
const unselected = Symbol('unselected')
const has = (object: object, key: string) => Object.prototype.hasOwnProperty.call(object, key)
const enabledAttribute = (value: unknown) => value === '' || !!value
const sameValue = (left: unknown, right: unknown) => Object.is(left, right) || (left != null && right != null && typeof left !== 'object' && typeof right !== 'object' && String(left) === String(right))

// 提取 option 的可读文字，兼容模板生成的 Text、Fragment 与条件节点。
function optionText(children: unknown): string {
  if (typeof children === 'string' || typeof children === 'number') return String(children)
  if (Array.isArray(children)) return children.map(child => optionText(child)).join('')
  if (children && typeof children === 'object' && 'children' in children) return optionText((children as VNode).children)
  return ''
}

// 原生 option 插槽保持不变；可见菜单读取同一轮 render 的 VNode，避免 slot 失去响应式依赖。
function readOptions(nodes: VNode[], result: SelectOption[] = [], group = '', groupId = -1, groupDisabled = false, groupHidden = false): SelectOption[] {
  for (const node of nodes) {
    const attributes = node.props || {}
    if (node.type === 'option') {
      const text = optionText(node.children).replace(/\s+/g, ' ').trim()
      result.push({ value: has(attributes, 'value') ? attributes.value : text, label: attributes.label != null ? String(attributes.label) : text, disabled: groupDisabled || enabledAttribute(attributes.disabled), hidden: groupHidden || enabledAttribute(attributes.hidden), index: result.length, group, groupId, selected: enabledAttribute(attributes.selected) })
    } else if (Array.isArray(node.children)) {
      const isGroup = node.type === 'optgroup'
      readOptions(node.children as VNode[], result, isGroup ? String(attributes.label ?? '') : group, isGroup ? result.length : groupId, groupDisabled || (isGroup && enabledAttribute(attributes.disabled)), groupHidden || (isGroup && enabledAttribute(attributes.hidden)))
    }
  }
  return result
}

// 搜索下拉复用原生 select 的值、required、fieldset 和表单提交语义。
export default defineComponent({
  name: 'UiSelect',
  inheritAttrs: false,
  props: {
    modelValue: { type: null as unknown as PropType<string | number | boolean | object | null>, default: undefined },
    value: { type: null as unknown as PropType<string | number | boolean | object | null>, default: undefined },
    modelModifiers: { type: Object as PropType<{ number?: boolean }>, default: () => ({}) },
    disabled: Boolean,
    required: Boolean,
    placeholder: { type: String, default: '请选择' },
    searchPlaceholder: { type: String, default: '搜索选项…' },
    emptyText: { type: String, default: '没有匹配的选项' },
  },
  emits: ['update:modelValue', 'change', 'input', 'focus', 'blur'],
  setup(props, { attrs, slots, emit, expose }) {
    const instance = getCurrentInstance()!
    const baseId = `ui-select-${instance.uid}`
    const root = ref<HTMLElement>()
    const trigger = ref<HTMLButtonElement>()
    const nativeSelect = ref<HTMLSelectElement>()
    const menu = ref<HTMLElement>()
    const searchInput = ref<HTMLInputElement>()
    const open = ref(false)
    const modalOwner = ref<string>()
    const search = ref('')
    const activeIndex = ref(-1)
    const localValue = ref<unknown>(unselected)
    const labelText = ref('')
    const position = ref({ left: '0px', top: '0px', width: '200px', maxHeight: '320px', visibility: 'hidden' })
    let options: SelectOption[] = []
    let visible: SelectOption[] = []
    let selected: SelectOption | undefined
    let frame = 0
    let mounted = false

    const isDisabled = () => props.disabled || !!trigger.value?.matches(':disabled') || !!nativeSelect.value?.matches(':disabled')
    const chosenValue = () => {
      const supplied = instance.vnode.props || {}
      if (has(supplied, 'modelValue') || has(supplied, 'model-value')) return props.modelValue
      if (has(supplied, 'value')) return props.value
      return localValue.value !== unselected ? localValue.value : (options.find(option => option.selected) || options.find(option => !option.disabled))?.value
    }

    // 隐藏控件仍参与原生校验；菜单选择后和表单提交时都以相同的 option 索引同步。
    const syncNative = () => {
      if (nativeSelect.value) nativeSelect.value.selectedIndex = selected?.index ?? -1
      const labels = trigger.value?.labels
      const label = labels?.[0] || root.value?.closest('label')
      if (label) {
        const copy = label.cloneNode(true) as HTMLElement
        copy.querySelectorAll('.ui-select, small, input, textarea, select, button').forEach(element => element.remove())
        const text = copy.textContent?.replace(/\s+/g, ' ').trim() || ''
        if (labelText.value !== text) labelText.value = text
      }
    }

    const close = (restoreFocus = false) => {
      open.value = false
      search.value = ''
      if (restoreFocus && !isDisabled()) trigger.value?.focus({ preventScroll: true })
    }

    // 浮层按视口剩余空间向上或向下展开，避免 Modal 滚动容器裁切。
    const placeMenu = () => {
      if (!open.value || !trigger.value || !menu.value) return
      if (isDisabled()) { close(); return }
      const anchor = trigger.value.getBoundingClientRect()
      const viewport = window.visualViewport
      const leftEdge = (viewport?.offsetLeft || 0) + 8
      const topEdge = (viewport?.offsetTop || 0) + 8
      const width = viewport?.width || document.documentElement.clientWidth
      const height = viewport?.height || window.innerHeight
      const bottomEdge = topEdge + height - 16
      if (anchor.bottom < topEdge || anchor.top > bottomEdge) { close(); return }
      const below = bottomEdge - anchor.bottom - 6
      const above = anchor.top - topEdge - 6
      const upwards = below < 240 && above > below
      const maxHeight = Math.max(64, Math.min(340, upwards ? above : below))
      const panelHeight = Math.min(menu.value.scrollHeight, maxHeight)
      const panelWidth = Math.min(Math.max(anchor.width, 180), width - 16)
      const nextPosition = {
        left: `${Math.max(leftEdge, Math.min(anchor.left, leftEdge + width - 16 - panelWidth))}px`,
        top: `${upwards ? Math.max(topEdge, anchor.top - panelHeight - 6) : Math.max(topEdge, anchor.bottom + 6)}px`,
        width: `${panelWidth}px`, maxHeight: `${maxHeight}px`, visibility: 'visible',
      }
      if (Object.entries(nextPosition).some(([key, value]) => position.value[key as keyof typeof nextPosition] !== value)) position.value = nextPosition
    }

    const revealActive = () => nextTick(() => menu.value?.querySelector<HTMLElement>(`[data-option-index="${activeIndex.value}"]`)?.scrollIntoView({ block: 'nearest' }))
    const openMenu = async (last = false) => {
      if (isDisabled()) return
      // Teleport 浮层标明所属弹窗，焦点保护只放行同一弹窗的搜索菜单。
      modalOwner.value = trigger.value?.closest<HTMLElement>('[data-modal-token]')?.dataset.modalToken
      search.value = ''
      open.value = true
      const candidates = options.filter(option => !option.disabled && !option.hidden)
      activeIndex.value = (!last && selected && !selected.disabled && !selected.hidden ? selected : last ? candidates[candidates.length - 1] : candidates[0])?.index ?? -1
      await nextTick()
      placeMenu()
      // 定位会把 visibility 从 hidden 改为 visible，待 DOM 更新后搜索框才能接收焦点。
      await nextTick()
      if (!open.value || isDisabled()) return
      searchInput.value?.focus({ preventScroll: true })
      revealActive()
    }

    // emit change 的 target 保持为真实 HTMLSelectElement，兼容既有 target.value 处理器。
    const nativeChange = (event: Event) => {
      const option = options[nativeSelect.value?.selectedIndex ?? -1]
      if (!option || isDisabled()) return
      let value = option.value
      if (props.modelModifiers.number && typeof value === 'string') {
        const number = parseFloat(value)
        if (!Number.isNaN(number)) value = number
      }
      localValue.value = option.value
      emit('update:modelValue', value)
      emit('change', event)
    }

    const choose = (option: SelectOption) => {
      if (option.disabled || option.hidden || isDisabled() || !nativeSelect.value) return
      if (nativeSelect.value.selectedIndex !== option.index) {
        nativeSelect.value.selectedIndex = option.index
        nativeSelect.value.dispatchEvent(new Event('input', { bubbles: true }))
        nativeSelect.value.dispatchEvent(new Event('change', { bubbles: true }))
      }
      close(true)
    }

    const onKeydown = (event: KeyboardEvent) => {
      if (isDisabled()) { close(); return }
      if (event.key === 'Escape' && open.value) { event.preventDefault(); event.stopPropagation(); close(true); return }
      if (event.key === 'Tab' && open.value) { event.preventDefault(); close(); if (trigger.value) focusFromSelect(trigger.value, event.shiftKey); return }
      if (!open.value && ['ArrowDown', 'ArrowUp', 'Enter', ' '].includes(event.key)) {
        event.preventDefault(); void openMenu(event.key === 'ArrowUp'); return
      }
      if (!open.value) return
      const candidates = visible.filter(option => !option.disabled)
      if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key) && (event.key.startsWith('Arrow') || event.target !== searchInput.value)) {
        event.preventDefault()
        const current = candidates.findIndex(option => option.index === activeIndex.value)
        const index = event.key === 'Home' ? 0 : event.key === 'End' ? candidates.length - 1 : event.key === 'ArrowDown' ? (current + 1) % candidates.length : (current <= 0 ? candidates.length : current) - 1
        activeIndex.value = candidates[index]?.index ?? -1
        revealActive()
      } else if (event.key === 'Enter') {
        event.preventDefault()
        const option = candidates.find(item => item.index === activeIndex.value)
        if (option) choose(option)
      }
    }

    const searchOptions = (event: Event) => {
      search.value = (event.target as HTMLInputElement).value
      const term = search.value.trim().toLocaleLowerCase()
      activeIndex.value = options.find(option => !option.disabled && !option.hidden && `${option.label} ${option.group}`.toLocaleLowerCase().includes(term))?.index ?? -1
      nextTick(placeMenu)
    }

    const outside = (event: Event) => {
      const target = event.target as Node | null
      if (open.value && target && !root.value?.contains(target) && !menu.value?.contains(target)) close()
    }
    const onViewportChange = (event?: Event) => {
      // input 的长文本横向滚动和菜单内部滚动不改变锚点，更不能移走搜索焦点。
      if (!open.value || (event?.target instanceof Node && menu.value?.contains(event.target))) return
      if (frame) cancelAnimationFrame(frame)
      frame = requestAnimationFrame(() => { frame = 0; placeMenu() })
    }
    const invalid = (event: Event) => { event.preventDefault(); trigger.value?.focus({ preventScroll: true }) }

    onMounted(() => {
      mounted = true
      syncNative()
      document.addEventListener('pointerdown', outside, true)
      document.addEventListener('focusin', outside)
      window.addEventListener('scroll', onViewportChange, true)
      window.addEventListener('resize', onViewportChange)
      window.visualViewport?.addEventListener('resize', onViewportChange)
      window.visualViewport?.addEventListener('scroll', onViewportChange)
    })
    onUpdated(() => { syncNative(); if (open.value) onViewportChange() })
    onBeforeUnmount(() => {
      document.removeEventListener('pointerdown', outside, true)
      document.removeEventListener('focusin', outside)
      window.removeEventListener('scroll', onViewportChange, true)
      window.removeEventListener('resize', onViewportChange)
      window.visualViewport?.removeEventListener('resize', onViewportChange)
      window.visualViewport?.removeEventListener('scroll', onViewportChange)
      if (frame) cancelAnimationFrame(frame)
    })
    // 父组件可像原生控件一样聚焦，并读取真实的表单校验结果。
    expose({ focus: () => trigger.value?.focus(), checkValidity: () => nativeSelect.value?.checkValidity(), reportValidity: () => nativeSelect.value?.reportValidity() })

    return () => {
      const children = slots.default?.() || []
      options = readOptions(children)
      selected = options.find(option => sameValue(option.value, chosenValue()))
      const term = search.value.trim().toLocaleLowerCase()
      visible = options.filter(option => !option.hidden && `${option.label} ${option.group}`.toLocaleLowerCase().includes(term))
      const accessibleName = String(attrs['aria-label'] || labelText.value || props.placeholder)
      const id = String(attrs.id || baseId)
      const disabled = props.disabled || (mounted && isDisabled())
      const nativeAttrs = Object.fromEntries(Object.entries(attrs).filter(([key]) => !['class', 'style', 'id', 'role', 'tabindex'].includes(key) && !key.startsWith('aria-')))
      const menuRows: VNode[] = []
      let previousGroup = -2
      for (const option of visible) {
        if (option.group && option.groupId !== previousGroup) menuRows.push(h('div', { class: 'ui-select-group', role: 'presentation', key: `group-${option.groupId}` }, option.group))
        previousGroup = option.groupId
        menuRows.push(h('div', {
          id: `${baseId}-option-${option.index}`, key: option.index, role: 'option', 'aria-selected': selected?.index === option.index, 'aria-disabled': option.disabled || disabled,
          class: ['ui-select-option', { selected: selected?.index === option.index, active: activeIndex.value === option.index, disabled: option.disabled || disabled }],
          'data-option-index': option.index,
          onPointermove: () => { if (!option.disabled) activeIndex.value = option.index },
          onMousedown: (event: MouseEvent) => event.preventDefault(),
          onClick: () => choose(option),
        }, [h('span', { class: 'ui-select-option-label' }, option.label), selected?.index === option.index ? h(Icon, { name: 'Check', size: 16 }) : null]))
      }
      return h('span', { ref: root, class: ['ui-select', attrs.class, { 'is-open': open.value }], style: attrs.style as any }, [
        h('select', { ...nativeAttrs, ref: nativeSelect, id: `${id}-native`, class: 'ui-select-native', disabled: props.disabled, required: props.required, tabindex: -1, 'aria-hidden': 'true', onChange: nativeChange, onInput: (event: Event) => emit('input', event), onInvalid: invalid, onFocus: () => trigger.value?.focus() }, children),
        h('button', {
          ref: trigger, id, type: 'button', class: ['ui-select-trigger', { 'is-placeholder': !selected || selected.value === '' }], disabled: props.disabled,
          role: 'combobox', 'aria-haspopup': 'listbox', 'aria-expanded': open.value, 'aria-controls': `${baseId}-listbox`, 'aria-label': accessibleName,
          'aria-labelledby': attrs['aria-labelledby'], 'aria-describedby': attrs['aria-describedby'], 'aria-invalid': attrs['aria-invalid'], 'aria-required': props.required,
          'aria-activedescendant': open.value && activeIndex.value >= 0 ? `${baseId}-option-${activeIndex.value}` : undefined,
          tabindex: attrs.tabindex == null ? undefined : Number(attrs.tabindex), title: attrs.title,
          onClick: () => open.value ? close(true) : void openMenu(), onKeydown,
          onFocus: (event: FocusEvent) => emit('focus', event), onBlur: (event: FocusEvent) => emit('blur', event),
        }, [h('span', { class: 'ui-select-value' }, selected?.label || props.placeholder), h(Icon, { name: 'ChevronDown', size: 16 })]),
        open.value ? h(Teleport, { to: 'body' }, h('div', { ref: menu, class: 'ui-select-menu', 'data-modal-owner': modalOwner.value, style: position.value, onKeydown }, [
          h('div', { class: 'ui-select-search' }, [h(Icon, { name: 'Search', size: 16 }), h('input', {
            ref: searchInput, type: 'search', value: search.value, placeholder: props.searchPlaceholder, 'aria-label': `搜索${accessibleName}`,
            role: 'searchbox', autocomplete: 'off', 'aria-controls': `${baseId}-listbox`, 'aria-activedescendant': activeIndex.value >= 0 ? `${baseId}-option-${activeIndex.value}` : undefined,
            onInput: searchOptions,
          })]),
          h('div', { id: `${baseId}-listbox`, class: 'ui-select-options', role: 'listbox', 'aria-label': accessibleName }, menuRows.length ? menuRows : [h('div', { class: 'ui-select-empty', role: 'status' }, props.emptyText)]),
        ])) : null,
      ])
    }
  },
})
</script>

<style scoped>
.ui-select{position:relative;display:inline-flex;vertical-align:middle;min-width:0;width:100%;max-width:100%;padding:0;font-size:13px;text-align:left}
/* 紧凑变体在组件内声明，避免 scoped 基础宽度覆盖工具栏和标题栏的横向布局。 */
.ui-select.compact-select{width:auto;min-width:120px;max-width:300px}
.ui-select-native{position:absolute!important;inset:0 auto auto 0;width:1px!important;height:1px!important;margin:0;padding:0!important;opacity:0;pointer-events:none;overflow:hidden;border:0!important}
.ui-select-trigger{display:flex;align-items:center;justify-content:space-between;gap:12px;width:100%;min-width:0;min-height:38px;padding:9px 11px;border:1px solid var(--border,#dce4f0);border-radius:9px;background:var(--surface,#fff);color:var(--text,#24344c);font:inherit;line-height:20px;text-align:left;transition:border-color .16s,box-shadow .16s,background .16s}
.ui-select-trigger:hover:not(:disabled){border-color:#a6bfdf;box-shadow:0 2px 7px #1d426908}
.ui-select-trigger:focus-visible,.is-open .ui-select-trigger{outline:none;border-color:#78a1e4;box-shadow:0 0 0 3px #3474da15}
.ui-select-trigger>svg{flex-shrink:0;color:var(--muted,#8896ab);transition:transform .16s}
.is-open .ui-select-trigger>svg{transform:rotate(180deg)}
.ui-select-value{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.is-placeholder{color:var(--muted,#8896ab)}
.ui-select-trigger:disabled{cursor:not-allowed;opacity:.55;background:var(--soft,#f6f8fb)}
.ui-select-menu{position:fixed;z-index:1200;display:flex;flex-direction:column;min-width:0;box-sizing:border-box;padding:5px;border:1px solid var(--border,#dce4f0);border-radius:12px;background:var(--surface,#fff);color:var(--text,#24344c);box-shadow:0 12px 36px #132b4b25,0 2px 8px #132b4b0a;font-family:inherit;font-size:13px;overflow:hidden}
.ui-select-search{display:flex;align-items:center;flex-shrink:0;gap:8px;min-width:0;padding:4px 9px;margin:2px 2px 6px;border:1px solid var(--border,#e6ebf3);border-radius:7px;color:var(--muted,#8491a5);background:var(--soft,#f7f9fc)}
.ui-select-search input{width:100%;min-width:0;min-height:30px;border:0!important;padding:3px 0!important;outline:none;box-shadow:none!important;background:transparent;color:var(--text,#24344c);font:inherit;line-height:22px}
.ui-select-search input::placeholder{color:var(--muted,#8491a5)}
.ui-select-options{flex:1;min-height:0;overflow:auto;overscroll-behavior:contain;scrollbar-width:thin;padding:1px}
.ui-select-option{display:flex;align-items:center;justify-content:space-between;gap:10px;min-height:36px;margin:2px 0;padding:8px 10px;border-radius:7px;cursor:pointer;line-height:20px}
.ui-select-option-label{min-width:0;overflow-wrap:anywhere;white-space:normal}
.ui-select-option.active:not(.disabled){background:var(--soft,#f4f7fc)}
.ui-select-option.selected{color:var(--primary,#2665cf);background:#edf4ff;font-weight:550}
.ui-select-option.selected.active{background:#e3eeff}
.ui-select-option.disabled{opacity:.45;cursor:not-allowed}
.ui-select-group{padding:9px 10px 3px;color:var(--muted,#8491a5);font-size:11px;font-weight:600;line-height:18px}
.ui-select-empty{padding:24px 12px;text-align:center;color:var(--muted,#8491a5);line-height:20px}
:global(:root[data-theme=dark] .ui-select-option.selected){color:#93bbff;background:#243c60}
:global(:root[data-theme=dark] .ui-select-option.selected.active){background:#2b4772}
:global(:root[data-theme=dark] .ui-select-menu){box-shadow:0 12px 36px #0006,0 2px 8px #0003}
@media(max-width:600px){.ui-select-trigger{min-height:40px}.ui-select-menu{border-radius:10px}.ui-select-option{min-height:40px}}
@media(prefers-reduced-motion:reduce){.ui-select-trigger,.ui-select-trigger>svg{transition:none}}
</style>
