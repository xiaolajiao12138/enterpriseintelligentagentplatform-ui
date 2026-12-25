<script setup lang="ts">
// 对话框统一保护未保存草稿；嵌套选择器只关闭自身，保存成功由父页面直接卸载。
import { computed, getCurrentInstance, nextTick, onBeforeUnmount, onMounted, provide, ref } from 'vue'
import { useRouter } from 'vue-router'
import Icon from './Icon.vue'
import { draftSnapshot, editorGuardKey, focusableControls, installEditorNavigation, ownsModalFocus, registerEditorDialog, registerModalLayer, topModalToken, type EditorState } from '../lib/editorGuard'
const props = withDefaults(defineProps<{ title: string; wide?: boolean; busy?: boolean; draft?: unknown }>(), { wide: false, busy: false })
const emit = defineEmits<{ close: [] }>()
const token = `modal-${getCurrentInstance()!.uid}`
const backdrop = ref<HTMLElement>(), panel = ref<HTMLElement>(), confirming = ref(false)
const states = new Set<EditorState>()
const revision = ref(0)
const initialDraft = draftSnapshot(props.draft)
const busy = computed(() => { void revision.value; return props.busy || [...states].some(state => state.busy()) })
const dirty = () => (props.draft !== undefined && draftSnapshot(props.draft) !== initialDraft) || [...states].some(state => state.dirty())
const trigger = document.activeElement instanceof HTMLElement ? document.activeElement : undefined
let resolveConfirmation: ((value: boolean) => void) | undefined
let pendingConfirmation: Promise<boolean> | undefined
let unregisterLayer: (() => void) | undefined
provide(editorGuardKey, state => { states.add(state); revision.value++; return () => { states.delete(state); revision.value++ } })
installEditorNavigation(useRouter())

// 多个关闭事件共用一次确认，避免双击或导航同时发生时重复弹窗。
function confirmDiscard(): Promise<boolean> {
  if (busy.value) return Promise.resolve(false)
  if (!dirty()) return Promise.resolve(true)
  if (!pendingConfirmation) {
    confirming.value = true
    pendingConfirmation = new Promise(resolve => { resolveConfirmation = resolve })
  }
  return pendingConfirmation
}
function settleConfirmation(discard: boolean) {
  if (discard && busy.value) return
  confirming.value = false
  resolveConfirmation?.(discard); resolveConfirmation = undefined; pendingConfirmation = undefined
}
/** 所有用户关闭入口统一经过保存中与未保存检查。 */
async function requestClose() { if (!busy.value && await confirmDiscard()) emit('close') }
const unregisterDialog = registerEditorDialog({ dirty, busy: () => busy.value, leave: confirmDiscard, close: () => emit('close') })

function focusInitial() {
  if (topModalToken() !== token || !panel.value) return
  const controls = focusableControls(panel.value)
  const preferred = controls.find(item => item.hasAttribute('autofocus')) || controls.find(item => item.matches('input,textarea,select,[role="combobox"]')) || controls[0]
  ;(preferred || panel.value).focus({ preventScroll: true })
}
function keepFocus(event: FocusEvent) {
  if (topModalToken() === token && !ownsModalFocus(event.target as Element, token)) focusInitial()
}
function onKeydown(event: KeyboardEvent) {
  if (topModalToken() !== token || event.defaultPrevented) return
  if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); void requestClose(); return }
  if (event.key !== 'Tab' || !panel.value) return
  const controls = focusableControls(panel.value)
  const first = controls[0], last = controls.at(-1), active = document.activeElement
  if (!first) { event.preventDefault(); panel.value.focus(); return }
  if (event.shiftKey && active === first) { event.preventDefault(); last?.focus() }
  else if (!event.shiftKey && active === last) { event.preventDefault(); first.focus() }
}
onMounted(() => {
  unregisterLayer = registerModalLayer(token, backdrop.value!)
  document.addEventListener('keydown', onKeydown)
  document.addEventListener('focusin', keepFocus)
  void nextTick(focusInitial)
})
onBeforeUnmount(() => {
  unregisterDialog(); unregisterLayer?.(); settleConfirmation(false)
  document.removeEventListener('keydown', onKeydown)
  document.removeEventListener('focusin', keepFocus)
  void nextTick(() => { if (trigger?.isConnected && !trigger.closest('[inert]')) trigger.focus({ preventScroll: true }) })
})
</script>
<template>
  <Teleport to="body"><div ref="backdrop" class="modal-backdrop" :data-modal-token="token" @mousedown.self="requestClose"><section ref="panel" class="modal" :class="{ wide }" role="dialog" aria-modal="true" :aria-label="title" :aria-busy="busy" tabindex="-1"><header class="modal-head"><h2>{{ title }}</h2><button class="icon-button" type="button" aria-label="关闭" :disabled="busy" @click="requestClose"><Icon name="X" /></button></header><div class="modal-body"><slot :close="requestClose" /></div><footer v-if="$slots.footer" class="modal-foot"><slot name="footer" :close="requestClose" /></footer></section></div></Teleport>
  <Modal v-if="confirming" title="保留未保存的更改？" @close="settleConfirmation(false)"><p>当前内容尚未保存。可以返回继续编辑，或放弃修改后离开。</p><div class="editor-actions"><button type="button" class="button primary" autofocus @click="settleConfirmation(false)">继续编辑</button><button type="button" class="button danger" :disabled="busy" @click="settleConfirmation(true)">放弃修改</button></div></Modal>
</template>
