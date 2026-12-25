<script setup lang="ts">
// 三条时间轴与事件详情使用同一事件集合，不推演缺失的历史执行阶段。
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import Icon from './Icon.vue'
import StatusBadge from './StatusBadge.vue'
import { eventLane, eventTitle, formatDuration, formatTokens, isRunRunning, localTime, projectTraceEvents, runTiming, runUsage, safePreview, timestampMs, traceCalls, traceState, traceStateLabel } from '../lib/runTrace'
import type { TraceLane } from '../lib/runTrace'
import type { Json, RunEvent } from '../lib/types'

const props = withDefaults(defineProps<{ run?: Json; events: RunEvent[]; loading?: boolean; error?: string; loaded?: boolean }>(), { loading: false, error: '', loaded: false })
const emit = defineEmits<{ retry: [] }>()
const query = ref(''), filter = ref<TraceLane | 'all'>('all'), selectedKey = ref(''), now = ref(Date.now())
const lanes: { key: TraceLane; label: string; icon: string }[] = [{ key: 'input', label: '输入', icon: 'MessageSquareText' }, { key: 'model', label: '模型', icon: 'Cpu' }, { key: 'tool', label: '工具', icon: 'Wrench' }]
const eventKey = (event: RunEvent) => event.eventId || `${event.runId}:${event.sequence}`
const isMergedTextEvent = (event: RunEvent) => ['message.merged', 'reasoning.merged'].includes(event.type)
const textEventTitles: Record<string, string> = { 'reasoning.delta': '实际思考增量', 'reasoning.merged': '模型思考正文', 'message.delta': '实际回答增量', 'message.merged': '模型回答正文' }
const projectedEvents = computed(() => projectTraceEvents(props.events))
const visibleEvents = computed(() => {
  const search = query.value.trim().toLowerCase()
  // 搜索覆盖合并思考与回答全文，仍沿用凭证脱敏；详情的预览上限不应截断搜索范围。
  return projectedEvents.value.filter(event => event.type !== 'heartbeat' && (filter.value === 'all' || eventLane(event) === filter.value)
    && (!search || `${eventTitle(event.type)} ${event.type} ${safePreview(event.payload, Number.MAX_SAFE_INTEGER)}`.toLowerCase().includes(search)))
})
const selected = computed(() => visibleEvents.value.find(event => eventKey(event) === selectedKey.value) || visibleEvents.value[0])
const usage = computed(() => runUsage(props.events, !props.loaded || isRunRunning(props.run)))
const timing = computed(() => runTiming(props.run, props.events, now.value))
const range = computed(() => {
  const times = [timestampMs(props.run?.startedAt), ...projectedEvents.value.map(event => timestampMs(event.timestamp)), ...projectedEvents.value.map(event => timestampMs(event.payload?.lastTimestamp))].filter((value): value is number => value !== undefined)
  if (!times.length) return undefined
  const start = Math.min(...times), end = Math.max(...times, ...(isRunRunning(props.run) ? [now.value] : []))
  return { start, end, span: Math.max(1, end - start) }
})
const segments = computed(() => {
  const output: { key: string; lane: TraceLane; title: string; state: string; event: RunEvent; start: number; end: number; ongoing: boolean }[] = []
  for (const kind of ['model', 'tool'] as const) {
    for (const call of traceCalls(props.events, kind, props.run)) {
      const first = call.events[0]!, start = timestampMs(call.startedAt) ?? timestampMs(first.timestamp)
      if (start === undefined) continue
      const ongoing = call.state === 'running' && isRunRunning(props.run)
      // 缺失结束时间只显示一个时间点；明确仍运行时才延伸到当前时刻。
      const end = timestampMs(call.finishedAt) ?? (call.durationMs !== undefined ? start + call.durationMs : ongoing ? now.value : start)
      output.push({ key: `${kind}:${call.key}`, lane: kind, title: call.name, state: call.state, event: first, start, end, ongoing })
    }
  }
  for (const event of projectedEvents.value) {
    const lane = eventLane(event)
    // 有模型调用区间时，增量保留在事件列表，避免把每个 token 画成重叠块。
    if (event.type === 'heartbeat' || lane !== 'input') continue
    const start = timestampMs(event.timestamp)
    if (start !== undefined) output.push({ key: eventKey(event), lane, title: eventTitle(event.type), state: traceState(event), event, start, end: start, ongoing: false })
  }
  const modelEvents = projectedEvents.value.filter(event => eventLane(event) === 'model')
  for (const event of modelEvents.filter(event => !output.some(item => item.lane === 'model') || isMergedTextEvent(event))) {
      const start = timestampMs(event.timestamp)
      if (start === undefined) continue
      const end = timestampMs(event.payload?.lastTimestamp) ?? start
      output.push({ key: eventKey(event), lane: 'model', title: eventTitle(event.type), state: traceState(event), event, start, end, ongoing: false })
  }
  return output
})
let ticker: ReturnType<typeof setInterval> | undefined
watch(() => isRunRunning(props.run), value => { clearInterval(ticker); if (value) { now.value = Date.now(); ticker = setInterval(() => { now.value = Date.now() }, 1000) } }, { immediate: true })
watch(() => props.run?.id, () => { selectedKey.value = ''; query.value = ''; filter.value = 'all' })
onBeforeUnmount(() => clearInterval(ticker))

/** 时间轴以真实时间戳等比定位，最小可点宽度仅用于显示瞬时事件。 */
function segmentStyle(segment: { start: number; end: number }) {
  if (!range.value) return {}
  return { left: `${Math.max(0, Math.min(100, (segment.start - range.value.start) / range.value.span * 100))}%`, width: `${Math.max(0, Math.min(100, (segment.end - segment.start) / range.value.span * 100))}%` }
}

/** 点击时间轴同时定位事件列表与右侧详情，筛选不隐藏用户主动选择的事件。 */
function selectSegment(event: RunEvent) { query.value = ''; filter.value = 'all'; selectedKey.value = eventKey(event) }

/** 相对时间以当前轨迹最早真实时间戳为起点，不伪造缺失时间。 */
function relativeTime(event: RunEvent): string {
  const time = timestampMs(event.timestamp)
  return time === undefined || !range.value ? '—' : `+${formatDuration(Math.max(0, time - range.value.start))}`
}
</script>

<template>
  <section class="run-trace-view" aria-label="运行轨迹">
    <header class="trace-header">
      <div><strong><Icon name="Activity" :size="17" />运行轨迹</strong><span v-if="run?.id" class="run-identifier" :title="run.id">{{ run.id }}</span></div>
      <div class="trace-summary"><StatusBadge v-if="run?.status" :status="run.status" /><span>用时 {{ formatDuration(timing.durationMs) }}</span><button v-if="run?.id" type="button" :disabled="loading" @click="emit('retry')"><Icon name="RefreshCw" :size="14" :class="{ spin:loading }" />{{ loading ? '读取中' : '刷新' }}</button></div>
    </header>
    <div v-if="error" class="trace-notice trace-error" role="alert"><Icon name="CircleAlert" :size="16" /><span>{{ error }}</span><button type="button" @click="emit('retry')">重试</button></div>
    <div v-if="loading" class="trace-notice"><Icon name="LoaderCircle" :size="15" class="spin" />{{ events.length ? '正在读取运行事件…' : '正在加载真实运行轨迹…' }}</div>
    <template v-if="run">
      <div class="trace-overview">
        <div class="lane-chart" aria-label="输入、模型、工具时间轴">
          <div class="axis"><span></span><div><span v-for="tick in [0,1,2,3,4]" :key="tick">{{ range ? formatDuration(range.span * tick / 4) : '—' }}</span></div></div>
          <div v-for="lane in lanes" :key="lane.key" class="lane-row" :class="lane.key"><span class="lane-label"><Icon :name="lane.icon" :size="13" />{{ lane.label }}</span><div class="lane-track"><span class="lane-grid"></span><button v-for="segment in segments.filter(item => item.lane === lane.key)" :key="segment.key" type="button" class="lane-segment" :class="[segment.state, { selected:selected && eventKey(segment.event) === eventKey(selected), ongoing:segment.ongoing }]" :style="segmentStyle(segment)" :title="`${segment.title} · ${localTime(segment.event.timestamp)}`" :aria-label="`${lane.label}：${segment.title}`" @click="selectSegment(segment.event)"></button><small v-if="!segments.some(item => item.lane === lane.key)">{{ events.some(event => eventLane(event) === lane.key) ? '时间未记录' : '暂无事件' }}</small></div></div>
        </div>
        <div class="trace-metrics"><span><small>模型输入</small><strong>{{ formatTokens(usage.input.value) }}<em v-if="usage.input.value !== undefined && usage.input.partial">仅已知部分</em></strong></span><span><small>模型输出</small><strong>{{ formatTokens(usage.output.value) }}<em v-if="usage.output.value !== undefined && usage.output.partial">仅已知部分</em></strong></span><span><small>开始时间</small><strong>{{ localTime(timing.startedAt) }}</strong></span></div>
      </div>
      <div class="trace-content">
        <section class="trace-events" aria-label="事件列表">
          <div class="trace-filters"><label class="trace-search"><Icon name="Search" :size="14" /><input v-model="query" placeholder="搜索事件、工具或标识" aria-label="搜索轨迹事件"></label><div class="filter-tabs"><button type="button" :class="{ active:filter === 'all' }" @click="filter = 'all'">全部</button><button v-for="lane in lanes" :key="lane.key" type="button" :class="{ active:filter === lane.key }" @click="filter = lane.key">{{ lane.label }}</button><small>{{ visibleEvents.length }} 个事件</small></div></div>
          <div class="event-list"><button v-for="event in visibleEvents" :key="eventKey(event)" type="button" class="trace-event" :class="[eventLane(event), { active:selected && eventKey(event) === eventKey(selected) }]" :aria-pressed="!!selected && eventKey(event) === eventKey(selected)" @click="selectedKey = eventKey(event)"><span class="event-icon"><Icon :name="eventLane(event) === 'tool' ? 'Wrench' : eventLane(event) === 'model' ? 'Cpu' : 'MessageSquareText'" :size="14" /></span><span class="event-description"><strong>{{ eventTitle(event.type) }}<span v-if="traceState(event) === 'failed'" class="failure-dot">失败</span></strong><small v-if="isMergedTextEvent(event)">{{ event.payload.deltaCount }} 次增量</small><small v-else>{{ event.payload?.displayName || event.payload?.modelName || event.payload?.name || event.type }}</small></span><span class="event-time"><small>{{ relativeTime(event) }}</small><small>#{{ event.sequence ?? '—' }}</small></span><Icon name="ChevronRight" :size="13" /></button><div v-if="!visibleEvents.length && !loading" class="trace-empty"><Icon :name="events.length ? 'Search' : 'ScrollText'" :size="25" /><strong>{{ events.length ? '没有匹配的事件' : '暂无运行事件' }}</strong><p>{{ events.length ? '调整关键词或筛选条件后查看。' : '此运行尚未记录事件，或旧记录未保存轨迹。' }}</p></div></div>
        </section>
        <aside class="trace-detail" aria-label="选中事件详情">
          <template v-if="selected"><header><span :class="['detail-type', eventLane(selected)]">{{ lanes.find(lane => lane.key === eventLane(selected))?.label }}</span><strong>{{ eventTitle(selected.type) }}</strong><span :class="['event-state', traceState(selected)]">{{ traceStateLabel(traceState(selected)) }}</span></header><dl><div><dt>事件类型</dt><dd>{{ selected.type }}</dd></div><div><dt>时间</dt><dd>{{ localTime(selected.timestamp) }}</dd></div><div v-if="isMergedTextEvent(selected)"><dt>首末时间</dt><dd>{{ localTime(selected.payload.firstTimestamp) }} · {{ localTime(selected.payload.lastTimestamp) }}</dd></div><div v-if="isMergedTextEvent(selected)"><dt>增量数量</dt><dd>{{ selected.payload.deltaCount }}</dd></div><div><dt>事件 ID</dt><dd>{{ selected.eventId || '未记录' }}</dd></div><div><dt>Agent ID</dt><dd>{{ selected.payload?.agentId || '未记录' }}</dd></div><div><dt>Call ID</dt><dd>{{ selected.payload?.callId || '未记录' }}</dd></div><div v-if="selected.payload?.modelName || selected.payload?.modelId"><dt>模型</dt><dd>{{ selected.payload.modelName || selected.payload.modelId }}</dd></div><div v-if="selected.payload?.durationMs !== undefined" :title="selected.type.startsWith('tool.') ? '原生工具执行阶段耗时，包含同批工具排队和等待' : undefined"><dt>{{ selected.type.startsWith('tool.') ? '阶段用时' : '调用耗时' }}</dt><dd>{{ formatDuration(selected.payload.durationMs) }}</dd></div><div v-if="selected.type.startsWith('model.') && !selected.type.endsWith('.started')"><dt>Token 用量</dt><dd>{{ selected.payload?.usageKnown === true ? `输入 ${formatTokens(selected.payload.inputTokens)} · 输出 ${formatTokens(selected.payload.outputTokens)}` : '供应商未返回' }}</dd></div></dl><section v-if="Object.hasOwn(selected.payload || {}, 'arguments')" class="detail-section"><h4>调用参数</h4><pre>{{ safePreview(selected.payload.arguments) }}</pre></section><section v-if="Object.hasOwn(selected.payload || {}, 'result')" class="detail-section"><h4>返回结果<small v-if="selected.payload.truncated">服务端已截断</small></h4><pre>{{ safePreview(selected.payload.result) }}</pre></section><section v-if="textEventTitles[selected.type]" class="detail-section"><h4>{{ textEventTitles[selected.type] }}</h4><pre>{{ safePreview(selected.payload.delta ?? selected.payload.text ?? selected.payload.content, isMergedTextEvent(selected) ? Number.MAX_SAFE_INTEGER : 12000) }}</pre></section><details class="event-data"><summary>事件数据</summary><pre>{{ safePreview(selected.payload) }}</pre><p>凭证和系统提示词字段已隐藏；大字段仅展示预览。</p></details></template>
          <div v-else class="trace-empty"><Icon name="MousePointer2" :size="25" /><strong>选择事件查看详情</strong><p>点击时间轴或左侧事件。</p></div>
        </aside>
      </div>
    </template>
    <div v-else-if="!loading" class="trace-empty no-run"><Icon name="Activity" :size="32" /><strong>开始对话后查看运行轨迹</strong><p>历史回答底部的「轨迹」也可打开对应运行。</p></div>
  </section>
</template>

<style scoped>
.run-trace-view{display:flex;flex-direction:column;flex:1;min-width:0;min-height:0;color:var(--text);background:var(--surface)}.trace-header{display:flex;align-items:center;justify-content:space-between;padding:18px 24px 12px;gap:12px}.trace-header>div:first-child{min-width:0}.trace-header strong{display:flex;align-items:center;gap:7px;font-size:13px}.run-identifier{display:block;font:10px monospace;color:var(--text-muted,var(--muted));overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin:6px 0 0}.trace-summary{display:flex;align-items:center;gap:11px;font-size:11px;flex-wrap:wrap;color:var(--text-muted,var(--muted));justify-content:flex-end}.trace-summary button,.trace-notice button{display:flex;align-items:center;gap:5px;background:transparent;color:var(--primary);font-size:11px;padding:3px 0}.trace-notice{display:flex;align-items:center;gap:7px;padding:10px 24px;font-size:11px;color:var(--text-muted,var(--muted));line-height:1.7}.trace-notice span{flex:1;overflow-wrap:anywhere}.trace-error{color:#d76969;background:color-mix(in srgb,#dd7373 7%,var(--surface));border-block:1px solid color-mix(in srgb,#dd7373 20%,var(--border))}.trace-overview{padding:8px 24px 18px;border-bottom:1px solid var(--border)}.lane-chart{padding:10px 12px 9px;border:1px solid var(--border);border-radius:9px;background:var(--soft)}.axis,.lane-row{display:grid;grid-template-columns:65px minmax(0,1fr);gap:10px}.axis{margin:0 0 9px}.axis>div{display:flex;justify-content:space-between;color:var(--text-muted,var(--muted));font-size:9px;font-variant-numeric:tabular-nums}.lane-row{align-items:center;height:29px}.lane-label{display:flex;align-items:center;gap:6px;font-size:11px}.lane-row.input{--lane-color:#a17be0}.lane-row.model{--lane-color:#57a1df}.lane-row.tool{--lane-color:#46b692}.lane-label{color:var(--lane-color)}.lane-track{position:relative;height:19px;border-radius:4px;background:color-mix(in srgb,var(--lane-color) 8%,var(--surface));margin-right:5px}.lane-grid{position:absolute;inset:0;background:repeating-linear-gradient(90deg,transparent 0,transparent calc(25% - 1px),var(--border) calc(25% - 1px),var(--border) 25%);opacity:.45}.lane-track>small{position:absolute;inset:0;text-align:center;line-height:19px;font-size:9px;color:var(--text-muted,var(--muted))}.lane-segment{position:absolute;top:4px;min-width:5px;max-width:100%;height:11px;border-radius:3px;background:var(--lane-color);opacity:.8;z-index:1;box-shadow:0 0 0 1px color-mix(in srgb,var(--lane-color) 18%,transparent)}.lane-segment:hover,.lane-segment.selected{opacity:1;outline:2px solid color-mix(in srgb,var(--lane-color) 45%,transparent);outline-offset:2px;z-index:2}.lane-segment.failed{background:#db7373}.lane-segment.ongoing{background:repeating-linear-gradient(110deg,var(--lane-color),var(--lane-color) 6px,color-mix(in srgb,var(--lane-color) 65%,var(--surface)) 6px,color-mix(in srgb,var(--lane-color) 65%,var(--surface)) 12px)}.trace-metrics{display:flex;align-items:flex-start;gap:25px;margin-top:13px;flex-wrap:wrap}.trace-metrics>span{display:flex;gap:8px;align-items:center}.trace-metrics small{font-size:10px;color:var(--text-muted,var(--muted))}.trace-metrics strong{font-size:11px;font-weight:500}.trace-metrics em{display:block;font-size:9px;color:var(--text-muted,var(--muted));font-style:normal}.trace-content{display:grid;grid-template-columns:minmax(240px,42%) minmax(0,1fr);min-height:0;flex:1;overflow:hidden}.trace-events{display:flex;flex-direction:column;min-height:0;border-right:1px solid var(--border)}.trace-filters{padding:13px 16px 10px;border-bottom:1px solid var(--border)}.trace-search{display:flex;align-items:center;gap:7px;padding:0 9px;border:1px solid var(--border);border-radius:6px;color:var(--text-muted,var(--muted));background:var(--surface)}.trace-search input{font-size:11px;padding:8px 0;border:0;outline:0;background:transparent;color:var(--text);width:100%;min-width:0;box-shadow:none}.filter-tabs{display:flex;gap:3px;align-items:center;margin-top:9px}.filter-tabs button{background:transparent;color:var(--text-muted,var(--muted));padding:4px 8px;border-radius:5px;font-size:10px}.filter-tabs button.active{background:var(--soft);color:var(--primary)}.filter-tabs>small{margin-left:auto;font-size:9px;color:var(--text-muted,var(--muted));white-space:nowrap}.event-list{overflow:auto;flex:1;min-height:0;padding:5px 7px}.trace-event{width:100%;display:flex;align-items:center;gap:9px;background:transparent;text-align:left;padding:11px 9px;border-radius:6px;color:var(--text);border:1px solid transparent}.trace-event.active{background:var(--soft);border-color:var(--border)}.trace-event:hover{background:var(--soft)}.event-icon{display:grid;place-items:center;width:27px;height:27px;border-radius:6px;background:color-mix(in srgb,var(--primary) 9%,var(--surface));color:var(--primary);flex-shrink:0}.trace-event.input .event-icon{color:#a17be0;background:color-mix(in srgb,#a17be0 10%,var(--surface))}.trace-event.tool .event-icon{color:#46b692;background:color-mix(in srgb,#46b692 10%,var(--surface))}.event-description{min-width:0;flex:1}.event-description strong{display:flex;align-items:center;gap:7px;font-size:11px;font-weight:500}.event-description>small{display:block;font-size:9px;color:var(--text-muted,var(--muted));margin-top:4px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.failure-dot{font-size:9px;color:#db7373}.event-time{display:flex;flex-direction:column;gap:5px;text-align:right;font-variant-numeric:tabular-nums;white-space:nowrap}.event-time small{font-size:9px;color:var(--text-muted,var(--muted))}.trace-event>svg{color:var(--text-muted,var(--muted));flex-shrink:0}.trace-detail{min-height:0;overflow:auto;padding:19px 22px;background:var(--surface)}.trace-detail>header{display:flex;align-items:center;gap:8px;flex-wrap:wrap}.trace-detail>header strong{font-size:13px}.detail-type{font-size:10px;padding:3px 6px;border-radius:4px;background:var(--soft);color:var(--primary)}.detail-type.tool{color:#46b692}.detail-type.input{color:#a17be0}.event-state{margin-left:auto;font-size:10px;color:var(--text-muted,var(--muted))}.event-state.failed{color:#db7373}.event-state.success{color:#46b692}.event-state.running{color:var(--primary)}.trace-detail dl{font-size:11px;margin:17px 0}.trace-detail dl>div{display:grid;grid-template-columns:72px minmax(0,1fr);gap:10px;padding:6px 0;line-height:1.6}.trace-detail dt{color:var(--text-muted,var(--muted))}.trace-detail dd{margin:0;overflow-wrap:anywhere;font-variant-numeric:tabular-nums}.detail-section h4{display:flex;gap:7px;font-size:11px;font-weight:500;margin:18px 0 8px}.detail-section h4 small{font-size:9px;color:var(--text-muted,var(--muted))}.detail-section pre,.event-data pre{background:var(--soft);border:1px solid var(--border);color:var(--text);white-space:pre-wrap;overflow-wrap:anywhere;padding:11px;border-radius:7px;font-size:11px;line-height:1.8;max-height:380px;overflow:auto;margin:0}.event-data{margin-top:20px}.event-data summary{font-size:11px;color:var(--text-muted,var(--muted));cursor:pointer;margin-bottom:9px}.event-data p{font-size:9px;line-height:1.7;color:var(--text-muted,var(--muted));margin-top:7px}.trace-empty{display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;padding:40px 20px;gap:12px;color:var(--text-muted,var(--muted));min-height:180px}.trace-empty>strong{font-size:12px;font-weight:500}.trace-empty>p{font-size:11px;line-height:1.8;margin:0}.no-run{flex:1}
@media(max-width:900px){.trace-content{grid-template-columns:minmax(205px,40%) minmax(0,1fr)}.trace-header{padding:15px 16px 10px}.trace-overview{padding:8px 16px 14px}.trace-detail{padding:16px}.trace-filters{padding:11px}.trace-metrics{gap:9px 18px}.trace-metrics>span{gap:5px}.trace-notice{padding:9px 16px}}
@media(max-width:650px){.run-trace-view{overflow:auto;display:block}.trace-header{align-items:flex-start;gap:6px}.run-identifier{max-width:160px;font-size:9px}.trace-summary{gap:6px;font-size:9px}.trace-summary button{font-size:9px}.trace-overview{padding:6px 12px 13px}.lane-chart{padding:9px}.axis,.lane-row{grid-template-columns:47px minmax(0,1fr);gap:6px}.lane-label{font-size:10px;gap:4px}.axis>div{font-size:8px}.trace-metrics{gap:7px 14px}.trace-metrics strong,.trace-metrics small{font-size:9px}.trace-content{display:flex;flex-direction:column;overflow:visible}.trace-events{border-right:0;min-height:240px;border-bottom:1px solid var(--border)}.event-list{max-height:290px;overflow:auto;flex:auto}.trace-detail{overflow:visible;min-height:260px}.trace-filters{padding:11px 13px}.trace-event{padding:9px}.trace-notice{padding:9px 13px}.no-run{min-height:300px}.trace-empty{padding:28px 15px}}
</style>
