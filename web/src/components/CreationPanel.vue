<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { BaseEvent } from '@ag-ui/core'
import A2uiSurface from './A2uiSurface.vue'
import { api, clientUuid } from '../lib/api'
import type { Json } from '../lib/types'
import { applyA2uiMessage } from '../lib/resourceCreation/a2ui'
import type { A2uiSurfaceState } from '../lib/resourceCreation/a2ui'
const props = defineProps<{ run: Json; events: BaseEvent[] }>()
const emit = defineEmits<{ continued: [runId: string] }>()
const proposal = ref<Json>(), surfaces = ref(new Map<string, A2uiSurfaceState>()), busy = ref(false), error = ref(''), pending = ref<Json>(), pendingContinuation = ref<Json>()
let cursor = 0, runId = ''
const terminal = computed(() => ['COMPLETED', 'FAILED', 'INTERRUPTED', 'CANCELLED'].includes(props.run.status))
const current = computed(() => proposal.value?.activeBusinessRunId === props.run.id)
function messages(values: unknown[]) { for (const value of values) applyA2uiMessage(surfaces.value, value) }
watch(() => [props.run.id, props.events.length, props.run.status], () => {
  if (runId !== props.run.id) { runId = props.run.id; cursor = 0; surfaces.value = new Map(); proposal.value = props.run.result?.creation; pending.value = undefined; pendingContinuation.value = undefined }
  try {
    for (const raw of props.events.slice(cursor)) {
      const event = raw as unknown as Json
      if (event.type === 'STATE_SNAPSHOT') proposal.value = event.snapshot.creation
      if (event.type === 'CUSTOM' && event.name === 'platform.a2ui.v0_8') messages(event.value.messages)
      if (event.type === 'RUN_FINISHED' && event.result?.creation) proposal.value = event.result.creation
      if (event.type === 'RUN_ERROR' && event.metadata?.result?.creation) proposal.value = event.metadata.result.creation
    }
    cursor = props.events.length
    if (props.run.result?.creation && terminal.value) proposal.value = props.run.result.creation
  } catch (cause) { error.value = `协议渲染被拒绝：${(cause as Error).message}。请核对提案后重试支持的渲染。` }
  for (const surface of surfaces.value.values()) surface.readOnly = terminal.value || !current.value || !proposal.value?.allowedActions?.length
}, { immediate: true })
async function refresh() {
  const proposalId = proposal.value?.proposalId
  if (!proposalId) return
  if (terminal.value) {const run = await api<Json>(`/runs/${encodeURIComponent(props.run.id)}`); if(run.result?.creation) proposal.value = run.result.creation}
  const detail = await api<Json>(`/creation-proposals/${encodeURIComponent(proposalId)}`)
  if (detail.activeBusinessRunId !== props.run.id) { error.value = '此批次已被后续运行接续，只读展示原回执。'; return }
  proposal.value = detail
  if (pending.value && (pending.value.interactionId !== detail.interactionId || pending.value.proposalRevision !== detail.revision || pending.value.proposalHash !== detail.hash)) pending.value = undefined
  if (detail.messages && !terminal.value) messages(detail.messages)
}
async function send(message?: unknown) {
  if (!proposal.value || busy.value) return
  if (!pending.value) pending.value = { interactionId: proposal.value.interactionId, proposalRevision: proposal.value.revision, proposalHash: proposal.value.hash, clientRequestId: clientUuid(), message }
  busy.value = true; error.value = ''
  try { await api(`/creation-proposals/${encodeURIComponent(proposal.value.proposalId)}/actions`, 'POST', pending.value); pending.value = undefined; await refresh() }
  catch (cause) { error.value = `${(cause as Error).message}。结果不明时先核对当前提案，再用原键重取；不要换键重复确认。` }
  finally { busy.value = false }
}
async function continueRemaining() {
  if (!proposal.value || busy.value) return
  busy.value = true; error.value = ''
  try {
    if (!pendingContinuation.value) pendingContinuation.value = { action: 'continue_remaining', sourceBusinessRunId: props.run.id, proposalRevision: proposal.value.revision, proposalHash: proposal.value.hash, clientRequestId: clientUuid() }
    const accepted = await api<Json>(`/creation-proposals/${encodeURIComponent(proposal.value.proposalId)}/continuations`, 'POST', pendingContinuation.value)
    pendingContinuation.value = undefined; emit('continued', accepted.businessRunId)
  } catch (cause) { error.value = `${(cause as Error).message}。可用原续办键重取，不会自动确认保存。` } finally { busy.value = false }
}
const safePath = (path: unknown) => typeof path === 'string' && /^\/(agents\?|resources\/|knowledge\/|schedules\?)/.test(path) ? path : ''
</script>
<template>
  <section v-if="proposal || error" class="creation-panel">
    <p><strong>创建批次 {{ proposal?.phase }}</strong> · 修订 {{ proposal?.revision }} · {{ proposal?.notice }}</p>
    <A2uiSurface v-for="surface in surfaces.values()" :key="surface.id" :surface="surface" :disabled="busy || !!pending" @action="send" @error="error = $event.message" />
    <p v-if="error" role="alert" class="notice-box warning">{{ error }}</p>
    <div class="button-row"><button type="button" class="button small" :disabled="busy" @click="refresh().catch(cause => error = cause.message)">核对当前提案与回执</button><button v-if="pending" type="button" class="button small" :disabled="busy" @click="send()">原动作键重取</button><button v-if="terminal && proposal?.canContinue && current" type="button" class="button" :disabled="busy" @click="continueRemaining">{{ pendingContinuation ? '原续办键重取' : '重新预览剩余项（新运行，仍须独立确认）' }}</button></div>
    <ul v-if="proposal?.steps?.length"><li v-for="step in proposal.steps" :key="step.stepKey"><strong>{{ step.stepKey }} · {{ step.status }}</strong> · {{ step.targetId || '未保存' }}<span v-if="step.documentId"> · 文档 {{ step.documentId }} · 任务 {{ step.jobId }} · 提交时 {{ step.result.processingStatus }} · 当前 {{ step.currentProcessing?.documentStatus || '待核对' }} / {{ step.currentProcessing?.jobStatus || '待核对' }}<span v-if="step.currentProcessing?.notice"> · {{ step.currentProcessing.notice }}</span></span><span v-if="step.errorCode"> · {{ step.errorCode }}</span><p>{{ step.result.notice || step.result.message }}</p><RouterLink v-if="safePath(step.navigation?.path)" :to="safePath(step.navigation.path)">{{ step.navigation.label }}</RouterLink><span v-else>{{ step.navigation?.notice }}</span></li></ul>
    <p v-if="terminal">此运行已终结，旧卡片不能再次授权；已保存项保持真实草稿／未启用计划。部分成功、取消或中断仅续办未完成项。</p>
  </section>
</template>
<style scoped>.creation-panel { margin:12px 0;padding:12px;border:1px solid var(--line);border-radius:12px }.creation-panel li { margin:12px 0;overflow-wrap:anywhere }</style>
