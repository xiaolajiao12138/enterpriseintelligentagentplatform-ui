// 编辑草稿只在内存中比较；弹窗主动登记业务表单，不监听搜索框等 DOM 输入。
import { computed, inject, onBeforeUnmount, ref, type InjectionKey } from 'vue'
import type { RouteLocationNormalized, Router } from 'vue-router'

export interface EditorState { dirty: () => boolean; busy: () => boolean }
export const editorGuardKey: InjectionKey<(state: EditorState) => () => void> = Symbol('editor-guard')
interface GuardedDialog extends EditorState { leave: () => Promise<boolean>; close: () => void }
const dialogs: GuardedDialog[] = []
const guardedRouters = new WeakSet<Router>()
const navigationOwners = new WeakMap<Router, (to: RouteLocationNormalized, from: RouteLocationNormalized) => boolean>()

/** 固定对象键顺序，比较字段值而不把 JSON 格式化或键顺序视为业务修改。 */
export function draftSnapshot(value: unknown): string {
  return JSON.stringify(value, (_key, item) => item && typeof item === 'object' && !Array.isArray(item)
    ? Object.fromEntries(Object.keys(item).sort().map(key => [key, item[key]])) : item) ?? ''
}

/** 子编辑器登记表单及无效 JSON 状态，默认值异步填充后可只更新对应基线字段。 */
export function useEditorDraft(read: () => unknown, options: { readonly?: () => boolean; busy?: () => boolean; invalid?: () => boolean } = {}) {
  const baseline = ref(draftSnapshot(read()))
  const dirty = computed(() => !options.readonly?.() && (!!options.invalid?.() || draftSnapshot(read()) !== baseline.value))
  const unregister = inject(editorGuardKey, undefined)?.({ dirty: () => dirty.value, busy: () => !!options.busy?.() })
  onBeforeUnmount(() => unregister?.())
  return {
    dirty,
    reset: (saved = read()) => { baseline.value = draftSnapshot(saved) },
    // 仅将指定异步默认字段写入基线，不吞掉等待期间已编辑的其他字段。
    baselineField: (key: string, value: unknown) => { const previous = JSON.parse(baseline.value); previous[key] = value; baseline.value = draftSnapshot(previous) },
  }
}

/** 注册的弹窗统一阻止保存中导航；路由确认通过后再关闭，成功保存直接卸载即可。 */
export function registerEditorDialog(dialog: GuardedDialog) {
  dialogs.push(dialog)
  return () => { const index = dialogs.indexOf(dialog); if (index >= 0) dialogs.splice(index, 1) }
}

/** 已有画布 guard 先判断弹窗草稿，共用一次离开确认。 */
export const hasDirtyEditorDialogs = () => dialogs.some(dialog => dialog.dirty())

/** 页面统一确认全部草稿后传 confirmed，只有明确放弃时才关闭编辑弹窗。 */
export async function leaveEditorDialogs(confirmed = false): Promise<boolean> {
  if (dialogs.some(dialog => dialog.busy())) return false
  const pending = dialogs.filter(dialog => dialog.dirty()).reverse()
  if (!confirmed) for (const dialog of pending) if (!await dialog.leave()) return false
  for (const dialog of pending) dialog.close()
  return true
}

/** 将指定导航交给组件 guard，避免全局 guard 在 beforeRouteUpdate 前先丢弃局部草稿。 */
export function registerEditorNavigationOwner(router: Router, owns: (to: RouteLocationNormalized, from: RouteLocationNormalized) => boolean) {
  navigationOwners.set(router, owns)
  onBeforeUnmount(() => { if (navigationOwners.get(router) === owns) navigationOwners.delete(router) })
}

/** 只安装一次站内与刷新保护；没有编辑草稿的只读弹窗不会阻止导航。 */
export function installEditorNavigation(router: Router) {
  if (guardedRouters.has(router)) return
  guardedRouters.add(router)
  router.beforeEach((to, from) => navigationOwners.get(router)?.(to, from) ? true : leaveEditorDialogs())
  window.addEventListener('beforeunload', event => {
    if (dialogs.some(dialog => dialog.busy() || dialog.dirty())) { event.preventDefault(); event.returnValue = '' }
  })
}

/** 下拉浮层的 Tab 按触发器在原表单中的顺序前进，保持 Modal 的键盘闭环。 */
export function focusFromSelect(trigger: HTMLElement, backwards: boolean) {
  const scope = trigger.closest<HTMLElement>('[data-modal-token]') || document.body
  const controls = focusableControls(scope)
  const index = controls.indexOf(trigger)
  const next = index + (backwards ? -1 : 1)
  const target = scope === document.body ? controls[next] : controls[(next + controls.length) % controls.length]
  ;(target || trigger).focus({ preventScroll: true })
}

/** 与原生 disabled、隐藏面板和负 tabindex 一致，只返回实际可键盘到达的控件。 */
export function focusableControls(root: HTMLElement): HTMLElement[] {
  return [...root.querySelectorAll<HTMLElement>('button, input, textarea, select, a[href], [tabindex], [contenteditable="true"]')]
    .filter(item => item.tabIndex >= 0 && !item.matches(':disabled') && !item.closest('[inert], [hidden], [aria-hidden="true"]') && !!item.getClientRects().length)
}

// 各弹窗共享栈，只有顶层弹窗与它自己的 Teleport 浮层能接收键盘事件。
const modalStack: { token: string; element: HTMLElement }[] = []
const inertBefore = new Map<HTMLElement, boolean>()
let bodyObserver: MutationObserver | undefined
export const topModalToken = () => modalStack.at(-1)?.token
export const ownsModalFocus = (target: Element | null, token: string) => !!target?.closest(`[data-modal-token="${token}"], [data-modal-owner="${token}"]`)

function syncModalBackground() {
  for (const [element, inert] of inertBefore) element.inert = inert
  const top = modalStack.at(-1)
  if (!top) { inertBefore.clear(); return }
  for (const child of document.body.children) {
    if (!(child instanceof HTMLElement)) continue
    if (!inertBefore.has(child)) inertBefore.set(child, child.inert)
    if (child !== top.element && child.dataset.modalOwner !== top.token) child.inert = true
  }
}

/** 新弹窗加入后使背景及下层弹窗 inert，卸载时恢复元素原本的状态。 */
export function registerModalLayer(token: string, element: HTMLElement) {
  modalStack.push({ token, element })
  if (!bodyObserver) { bodyObserver = new MutationObserver(syncModalBackground); bodyObserver.observe(document.body, { childList: true }) }
  syncModalBackground()
  return () => {
    const index = modalStack.findIndex(item => item.token === token)
    if (index >= 0) modalStack.splice(index, 1)
    syncModalBackground()
    if (!modalStack.length) { bodyObserver?.disconnect(); bodyObserver = undefined }
  }
}
