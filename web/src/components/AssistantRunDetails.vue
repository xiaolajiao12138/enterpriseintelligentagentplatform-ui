<script setup lang="ts">
// 助手正文由父组件保留 Markdown 渲染；思考、工具与统计只消费真实运行事件。
import {computed, onBeforeUnmount, ref, watch} from 'vue'
import Icon from './Icon.vue'
import {copy} from '../lib/api'
import {
  formatDuration,
  formatTokens,
  isRunRunning,
  isRunTerminal,
  localTime,
  reasoningBlocks,
  runTiming,
  runUsage,
  safePreview,
  traceCalls,
  traceStateLabel
} from '../lib/runTrace'
import type {Json, RunEvent} from '../lib/types'

const props = withDefaults(defineProps<{ run?: Json; events?: RunEvent[]; content: string; loaded?: boolean; loading?: boolean; error?: string; canLoad?: boolean }>(), { events: () => [], loaded: true, loading: false, error: '', canLoad: false })
const emit = defineEmits<{ load: []; retry: []; trace: []; speak: [] }>()
const expanded = ref(true), now = ref(Date.now())
const running = computed(() => isRunRunning(props.run))
const showAnswerFooter = computed(() => !props.run?.status || isRunTerminal(props.run))
const reasoning = computed(() => reasoningBlocks(props.events))
const tools = computed(() => traceCalls(props.events, 'tool', props.run))
const usage = computed(() => runUsage(props.events, !props.loaded || running.value))
const timing = computed(() => runTiming(props.run, props.events, now.value))
const hasObservation = computed(() => reasoning.value.length > 0 || tools.value.length > 0)
const canOpenObservation = computed(() => !props.loaded && props.canLoad && props.run?.lastSequence !== 0)
let ticker: ReturnType<typeof setInterval> | undefined
// 只有正在执行的消息启动计时；终态和卸载均停止，不让失败/取消消息继续增长。
watch(running, value => { clearInterval(ticker); if (value) { now.value = Date.now(); ticker = setInterval(() => { now.value = Date.now() }, 1000) } }, { immediate: true })
onBeforeUnmount(() => clearInterval(ticker))

/** 历史观测仅在用户展开时加载，同一运行由父级请求缓存去重。 */
function toggleObservation() {
  if (canOpenObservation.value && !props.loading) {
    expanded.value = true
    if (props.error) emit('retry'); else emit('load')
    return
  }
  expanded.value = !expanded.value
}

/** 统计错误允许显式重试，不将加载失败表现为零 Token。 */
function requestStats() { if (props.error) emit('retry'); else emit('load') }
</script>

<template>
  <div class="assistant-run-details">
    <div v-if="hasObservation || canOpenObservation" class="observation">
      <button :aria-expanded="expanded && (hasObservation || loading || !!error)" :disabled="loading"
              class="observation-toggle" type="button"
              @click="toggleObservation">
        <Icon :name="reasoning.length ? 'Brain' : 'Activity'" :size="15" />
        <span>{{ running ? '思考与执行过程' : '思考与工具' }}</span>
        <small v-if="tools.length">{{ tools.length }} 次工具调用</small>
        <Icon v-if="loading" name="LoaderCircle" :size="13" class="spin" />
        <Icon v-else name="ChevronDown" :size="14" :class="{ rotated:expanded }" />
      </button>
      <div v-if="expanded" class="observation-content">
        <div v-if="loading" class="observation-hint"><Icon name="LoaderCircle" class="spin" :size="14" />正在读取真实运行事件…</div>
        <div v-if="error" class="observation-error" role="alert">{{ error }}<button type="button" @click="emit('retry')">重试</button></div>
        <details v-for="block in reasoning" :key="block.key" class="reasoning-block" open>
          <summary><Icon name="Brain" :size="14" />深度思考<span v-if="!block.agentId || block.agentId !== run?.resourceId" class="agent-label">Agent {{ block.agentId || '未记录' }}</span><small>{{ block.completed ? '已返回' : running ? '返回中' : '结束标记未记录' }}</small></summary>
          <div class="reasoning-text">{{ block.text }}</div>
        </details>
        <details v-for="tool in tools" :key="tool.key" class="tool-call" :class="tool.state">
          <summary><Icon :name="tool.state === 'running' ? 'LoaderCircle' : tool.state === 'failed' ? 'CircleAlert' : 'Wrench'" :size="14" :class="{ spin:tool.state === 'running' }" /><span class="tool-name">{{ tool.name }}</span><span class="tool-state">{{ traceStateLabel(tool.state) }}</span><small title="原生工具执行阶段耗时，包含同批工具排队和等待">阶段用时 {{ formatDuration(tool.durationMs) }}</small><Icon name="ChevronDown" :size="13" /></summary>
          <div class="tool-preview"><div class="tool-identifiers">Agent：{{ tool.agentId || '未记录' }} · Call：{{ tool.callId || '未记录' }}</div><h5>调用参数</h5><pre>{{ safePreview(tool.arguments) }}</pre><h5>返回结果<span v-if="tool.truncated">（服务端已截断）</span></h5><pre>{{ tool.result === undefined ? (tool.state === 'running' ? '等待工具返回…' : '未记录') : safePreview(tool.result) }}</pre></div>
        </details>
      </div>
    </div>
    <slot />
    <footer v-if="showAnswerFooter" class="answer-footer">
      <button v-if="content" type="button" title="复制回答正文" @click="copy(content)"><Icon name="Copy" :size="13" /><span>复制</span></button>
      <span v-if="loaded || events.length" :title="usage.input.partial || usage.output.partial ? '合计所有 Agent 已返回的模型调用用量；未返回部分不补零。' : '合计所有 Agent 的模型调用用量。'">输入 {{ formatTokens(usage.input.value) }}<small v-if="usage.input.value !== undefined && usage.input.partial">（仅已知）</small></span>
      <span v-if="loaded || events.length">输出 {{ formatTokens(usage.output.value) }}<small v-if="usage.output.value !== undefined && usage.output.partial">（仅已知）</small></span>
      <button v-if="!loaded && canLoad" type="button" :disabled="loading" @click="requestStats"><Icon :name="loading ? 'LoaderCircle' : 'ChartNoAxesCombined'" :size="13" :class="{ spin:loading }" />{{ loading ? '加载统计…' : error ? '重试统计' : '加载统计' }}</button>
      <span v-else-if="!loaded">用量未记录</span>
      <time :datetime="timing.startedAt" :title="`开始时间 · ${Intl.DateTimeFormat().resolvedOptions().timeZone}`">{{ localTime(timing.startedAt) }}</time>
      <span>用时 {{ formatDuration(timing.durationMs) }}</span>
      <button v-if="run?.id" type="button" @click="emit('trace')"><Icon name="Activity" :size="13" />轨迹</button>
      <!-- 暂停展示回答朗读入口。
      <button v-if="content" type="button" title="朗读回答" @click="emit('speak')"><Icon name="Volume2" :size="13" /><span class="speak-label">朗读</span></button>
      -->
    </footer>
  </div>
</template>

<style scoped>
.assistant-run-details{min-width:0;width:100%}.observation{margin:0 0 16px;border:1px solid var(--border);border-radius:10px;background:var(--soft);overflow:hidden}.observation-toggle{display:flex;align-items:center;gap:8px;width:100%;padding:10px 12px;background:transparent;color:var(--text);text-align:left;font-size:12px}.observation-toggle>small{font-size:10px;color:var(--text-muted,var(--muted));margin-left:auto}.observation-toggle>svg:last-child{margin-left:auto;transition:transform .15s}.observation-toggle>small~svg:last-child{margin-left:0}.observation-toggle .rotated{transform:rotate(180deg)}.observation-content{padding:0 12px 10px;border-top:1px solid var(--border)}.observation-hint{display:flex;gap:6px;align-items:center;font-size:11px;line-height:1.8;color:var(--text-muted,var(--muted));margin:10px 0}.observation-error{font-size:12px;color:#d26464;margin:10px 0;line-height:1.7;overflow-wrap:anywhere}.observation-error button{padding:3px 8px;margin-left:8px;border:1px solid var(--border);border-radius:5px;background:var(--surface);color:var(--primary)}.reasoning-block{margin:9px 0 13px}.reasoning-block summary{display:flex;align-items:center;gap:6px;cursor:pointer;font-size:11px;color:var(--text-muted,var(--muted));flex-wrap:wrap}.reasoning-block small{margin-left:auto;font-size:10px}.reasoning-text{font-size:12px;white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.9;color:var(--text-muted,var(--muted));border-left:2px solid var(--border);padding:7px 0 2px 12px;margin:8px 0}.agent-label{font-size:9px;overflow-wrap:anywhere}.tool-call{margin:7px 0;border:1px solid var(--border);border-radius:7px;background:var(--surface)}.tool-call summary{display:flex;align-items:center;gap:7px;list-style:none;padding:9px 10px;font-size:11px;cursor:pointer;color:var(--text)}.tool-call summary::-webkit-details-marker{display:none}.tool-name{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;min-width:0;flex:1}.tool-state{font-size:10px;color:var(--text-muted,var(--muted))}.tool-call summary>small{font-size:10px;color:var(--text-muted,var(--muted))}.tool-call.failed .tool-state,.tool-call.failed summary>svg:first-child{color:#db6868}.tool-call.success .tool-state{color:#42a984}.tool-call.running .tool-state{color:var(--primary)}.tool-preview{padding:0 11px 10px;border-top:1px solid var(--border)}.tool-identifiers{font-size:10px;color:var(--text-muted,var(--muted));margin:9px 0;overflow-wrap:anywhere}.tool-preview h5{margin:10px 0 5px;font-size:10px;color:var(--text-muted,var(--muted));font-weight:500}.tool-preview pre{white-space:pre-wrap;overflow-wrap:anywhere;max-height:260px;overflow:auto;background:var(--soft);color:var(--text);font-size:11px;line-height:1.7;padding:9px;border-radius:5px;margin:0}.answer-footer{display:flex;gap:8px 13px;align-items:center;flex-wrap:wrap;margin-top:13px;color:var(--text-muted,var(--muted));font-size:10px;line-height:1.7}.answer-footer>span,.answer-footer time{display:inline-flex;gap:2px;align-items:center}.answer-footer small{font-size:9px}.answer-footer button{display:inline-flex;gap:4px;align-items:center;background:transparent;color:inherit;padding:2px 0;font-size:10px}.answer-footer button:hover{color:var(--primary)}.answer-footer button:disabled{cursor:wait;opacity:.65}.answer-footer time{font-variant-numeric:tabular-nums}
@media(max-width:600px){.answer-footer{gap:5px 10px;font-size:9px}.answer-footer button{font-size:9px}.answer-footer time{flex-basis:100%;order:2}.speak-label{display:none}.observation-toggle{padding:9px 10px}.observation-content{padding:0 10px 8px}.tool-call summary{gap:5px}.tool-state{font-size:9px}}
</style>
