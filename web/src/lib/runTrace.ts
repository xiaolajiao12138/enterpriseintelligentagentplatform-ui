import type {Json, RunEvent} from './types'

/** 观测界面只整理真实事件；缺失的用量、标识和时间始终保留为未知。 */
export type TraceLane = 'input' | 'model' | 'tool'
export type TraceState = 'running' | 'success' | 'failed' | 'cancelled' | 'unknown'
export interface TraceCall {
  key: string; callId?: string; agentId?: string; name: string; state: TraceState
  events: RunEvent[]; startedAt?: string; finishedAt?: string; durationMs?: number
  arguments?: unknown; result?: unknown; truncated?: boolean; payload: Json
}
export interface ReasoningBlock { key: string; agentId?: string; text: string; completed: boolean }

const terminalStates = new Set(['COMPLETED', 'SUCCEEDED', 'FAILED', 'CANCELLED', 'INTERRUPTED'])
const runningStates = new Set(['QUEUED', 'RUNNING', 'WAITING', 'WAITING_INPUT', 'PROCESSING', 'STOPPING'])
const numberValue = (value: unknown): number | undefined => typeof value === 'number' && Number.isFinite(value) && value >= 0 ? value : undefined
const stringValue = (value: unknown): string | undefined => typeof value === 'string' && value ? value : undefined

/** 识别已记录的运行终态，用于冻结失败、取消与成功运行的耗时。 */
export function isRunTerminal(run?: Json): boolean { return terminalStates.has(run?.status || '') }

/** 只有明确记录为运行中的状态才启动界面计时器。 */
export function isRunRunning(run?: Json): boolean { return runningStates.has(run?.status || '') }

/** 日期无效时返回空值，不以当前时间替代旧数据缺失的时间戳。 */
export function timestampMs(value: unknown): number | undefined {
  if (typeof value !== 'string' || !value) return undefined
  const time = Date.parse(value)
  return Number.isFinite(time) ? time : undefined
}

/** 开始与结束时间以运行记录和生命周期事件为准，排队时间不计入执行耗时。 */
export function runTiming(run: Json | undefined, events: readonly RunEvent[], now = Date.now()) {
  const startedAt = stringValue(run?.startedAt) || events.find(event => event.type === 'run.started')?.timestamp
  const finishedAt = stringValue(run?.finishedAt) || [...events].reverse().find(event => ['run.completed', 'run.failed', 'run.cancelled', 'run.interrupted'].includes(event.type))?.timestamp
  const start = timestampMs(startedAt), finish = timestampMs(finishedAt)
  const end = finish ?? (isRunRunning(run) ? now : undefined)
  return { startedAt, finishedAt, durationMs: start !== undefined && end !== undefined ? Math.max(0, end - start) : undefined }
}

/** 服务端最终正文最权威；增量正文只拼接主入口 Agent，兼容未记录 agentId 的旧事件。 */
export function primaryRunText(run: Json | undefined, events: readonly RunEvent[], primaryId?: string): string {
  if (isRunTerminal(run) && typeof run?.result?.text === 'string') return run.result.text
  const root = run?.resourceId || primaryId
  const text = events.filter(event => event.type === 'message.delta' && (!event.payload?.agentId || event.payload.agentId === root))
    .map(event => event.payload?.delta ?? event.payload?.text ?? event.payload?.content ?? '').filter(value => typeof value === 'string').join('')
  return text || (typeof run?.result?.text === 'string' ? run.result.text : '') || (typeof run?.output === 'string' ? run.output : '')
}

/** 实时观察和历史回放使用同一生命周期投影，不生成虚构的完成时间或成功结果。 */
export function applyRunEvent(run: Json, event: RunEvent): Json {
  const statuses: Record<string, string> = { 'run.accepted': 'QUEUED', 'run.started': 'RUNNING', 'interaction.required': 'WAITING_INPUT', 'run.completed': 'COMPLETED', 'run.failed': 'FAILED', 'run.cancelled': 'CANCELLED', 'run.interrupted': 'INTERRUPTED' }
  const result = event.type === 'run.completed' && (event.payload?.result || typeof event.payload?.text === 'string')
    ? { result: event.payload.result || { text: event.payload.text } } : {}
  const nextStatus = statuses[event.type]
  // 历史快照已是终态时，回放早期 started/accepted 事件不能把界面倒退为运行中。
  const status = isRunTerminal(run) && nextStatus && !terminalStates.has(nextStatus) ? run.status : nextStatus || run.status
  return { ...run, ...result, id: event.runId || run.id, status,
    ...(event.type === 'run.accepted' ? { acceptedAt: event.timestamp } : {}),
    ...(event.type === 'run.started' ? { startedAt: event.timestamp } : {}),
    ...(['run.completed', 'run.failed', 'run.cancelled', 'run.interrupted'].includes(event.type) ? { finishedAt: event.timestamp } : {}) }
}

/** 工具完成事件仍须检查原生 ToolResultState；未知状态不能被展示为成功。 */
export function traceState(event: RunEvent): TraceState {
  const state = String(event.payload?.state || event.payload?.status || '').toUpperCase()
  // 原生执行器可用 failed 事件承载取消结果，明确终态优先于事件名称。
  if (['CANCELLED', 'INTERRUPTED'].includes(state) || /\.(cancelled|interrupted)$/.test(event.type)) return 'cancelled'
  if (event.type.endsWith('.failed') || ['FAILED', 'FAILURE', 'ERROR', 'ERROR_RESULT', 'DENIED', 'REJECTED'].includes(state)) return 'failed'
  if (['SUCCESS', 'SUCCEEDED', 'COMPLETED', 'OK'].includes(state)) return 'success'
  if (['RUNNING', 'PROCESSING', 'PENDING'].includes(state) || event.type.endsWith('.started')) return 'running'
  if (event.type === 'model.completed' || event.type === 'run.completed') return 'success'
  return 'unknown'
}

/** 相同 callId 的开始、参数与终态合并；旧事件无 callId 时独立保留，不猜测关联。 */
export function traceCalls(events: readonly RunEvent[], kind: 'model' | 'tool', run?: Json): TraceCall[] {
  const calls = new Map<string, TraceCall>()
  events.forEach((event, index) => {
    if (!event.type.startsWith(`${kind}.`)) return
    const payload = event.payload || {}, callId = stringValue(payload.callId)
    const key = callId || `unrecorded:${event.eventId || event.sequence || index}`
    let call = calls.get(key)
    if (!call) {
      call = { key, callId, agentId: stringValue(payload.agentId), name: payload.displayName || payload.modelName || payload.name || (kind === 'model' ? '模型调用' : '工具调用'), state: 'unknown', events: [], payload: {} }
      calls.set(key, call)
    }
    call.events.push(event); call.payload = { ...call.payload, ...payload }
    call.agentId ||= stringValue(payload.agentId)
    call.name = payload.displayName || payload.modelName || payload.name || call.name
    if (event.type.endsWith('.started')) { call.startedAt = stringValue(payload.startedAt) || event.timestamp; call.state = traceState(event) }
    if (event.type.endsWith('.completed') || event.type.endsWith('.failed')) {
      call.finishedAt = stringValue(payload.finishedAt) || event.timestamp
      call.startedAt ||= stringValue(payload.startedAt)
      call.durationMs = numberValue(payload.durationMs)
      call.state = traceState(event)
    }
    if (Object.hasOwn(payload, 'arguments')) call.arguments = payload.arguments
    if (Object.hasOwn(payload, 'result')) call.result = payload.result
    if (payload.truncated) call.truncated = true
  })
  return [...calls.values()].map(call => {
    if (call.state === 'running' && isRunTerminal(run)) call.state = 'unknown'
    return call
  })
}

/** 用量按 callId 去重并覆盖全部 Agent；未知用量与尚未返回字段不补零。 */
export function runUsage(events: readonly RunEvent[], incomplete = false) {
  const calls = traceCalls(events, 'model')
  const sum = (field: 'inputTokens' | 'outputTokens') => {
    const known = calls.filter(call => call.payload.usageKnown === true && numberValue(call.payload[field]) !== undefined)
    return { value: known.length ? known.reduce((total, call) => total + call.payload[field], 0) : undefined,
      partial: incomplete || known.length < calls.length, known: known.length, total: calls.length }
  }
  return { input: sum('inputTokens'), output: sum('outputTokens'), calls: calls.length }
}

/** 仅收集供应商实际返回的 reasoning.delta；completed 不补写思考内容。 */
export function reasoningBlocks(events: readonly RunEvent[]): ReasoningBlock[] {
  const blocks = new Map<string, ReasoningBlock>()
  for (const event of events) {
    if (!['reasoning.delta', 'reasoning.completed'].includes(event.type)) continue
    const p = event.payload || {}, key = `${p.agentId || ''}:${p.messageId || ''}:${p.blockId || ''}`
    const block = blocks.get(key) || { key, agentId: stringValue(p.agentId), text: '', completed: false }
    if (event.type === 'reasoning.delta' && typeof p.delta === 'string') block.text += p.delta
    if (event.type === 'reasoning.completed') block.completed = true
    blocks.set(key, block)
  }
  return [...blocks.values()].filter(block => !!block.text)
}

/** Token 统一使用 k 单位；数值来自供应商，显示精度不代表额外用量。 */
export function formatTokens(value: number | undefined): string {
  return numberValue(value) === undefined ? '未返回' : `${(value! / 1000).toLocaleString('en-US', { maximumFractionDigits: 2 })}k`
}

/** 秒数在运行时更新，旧数据缺失耗时显示破折号。 */
export function formatDuration(value: number | undefined): string {
  return numberValue(value) === undefined ? '—' : `${(value! / 1000).toLocaleString('zh-CN', { maximumFractionDigits: 2 })} s`
}

/** 所有日期按用户浏览器时区显示；非法旧时间戳不渲染 Invalid Date。 */
export function localTime(value?: string): string {
  return timestampMs(value) === undefined ? '—' : new Date(value!).toLocaleString('zh-CN', { hour12: false })
}

/** 事件类别对应输入、模型与工具三条时间轴，生命周期归入输入通道。 */
export function eventLane(event: RunEvent): TraceLane {
  if (event.type.startsWith('tool.')) return 'tool'
  if (/^(model|message|reasoning|agent)\./.test(event.type)) return 'model'
  return 'input'
}

/** 轨迹按运行、Agent、消息和内容块合并增量；AG-UI 回答无 blockId 时按消息合并，不修改原始事件。 */
export function projectTraceEvents(events: readonly RunEvent[]): RunEvent[] {
  const projected: RunEvent[] = []
  const merged = new Map<string, number>()
  for (const event of events) {
    const payload = event.payload || {}
    const agentId = stringValue(payload.agentId), messageId = stringValue(payload.messageId), blockId = stringValue(payload.blockId)
    const delta = payload.delta ?? payload.text ?? payload.content
    const mergedType = event.type === 'message.delta' ? 'message.merged' : event.type === 'reasoning.delta' ? 'reasoning.merged' : undefined
      // AG-UI TEXT_MESSAGE_CONTENT 只有 messageId；原生事件仍按显式 blockId 隔离。
      if (!mergedType || !agentId || !messageId || (event.type === 'reasoning.delta' && !blockId) || typeof delta !== 'string') {
      projected.push(event)
      continue
    }
    const key = JSON.stringify([event.runId, event.type, agentId, messageId, blockId])
    const index = merged.get(key)
    if (index === undefined) {
      merged.set(key, projected.length)
      projected.push({ ...event, type: mergedType, payload: { ...payload, delta, firstTimestamp: event.timestamp, lastTimestamp: event.timestamp, deltaCount: 1 } })
      continue
    }
    const first = projected[index]!
    projected[index] = { ...first, payload: { ...first.payload, delta: `${first.payload?.delta || ''}${delta}`, lastTimestamp: event.timestamp, deltaCount: (first.payload?.deltaCount || 0) + 1 } }
  }
  return projected
}

/** 事件标题保留原始 type 供详情核对。 */
export function eventTitle(type: string): string {
  const labels: Record<string, string> = { 'run.accepted': '接收输入', 'run.started': '开始执行', 'agent.started': '智能体启动', 'agent.completed': '智能体完成', 'model.started': '模型请求', 'model.completed': '模型返回', 'model.failed': '模型失败', 'message.delta': '回答增量', 'message.merged': '模型回答', 'reasoning.delta': '思考增量', 'reasoning.merged': '模型思考', 'reasoning.completed': '思考结束', 'tool.started': '调用工具', 'tool.arguments': '工具参数', 'tool.completed': '工具返回', 'tool.failed': '工具失败', 'interaction.required': '等待用户补充', 'interaction.completed': '补充已接收', 'artifact.ready': '成果就绪', 'run.completed': '运行完成', 'run.failed': '运行失败', 'run.cancelled': '运行已取消', 'run.interrupted': '运行已中断' }
  return labels[type] || type
}

/** 详情只展示业务观测数据；凭证与系统提示词字段始终从预览中遮盖。 */
export function safePreview(value: unknown, limit = 12000): string {
  // 规范化后精确匹配，覆盖 API-Key / api_key 等写法；不因 task/risk 包含 sk 而误遮盖。
  const privateKeys = new Set(['sk', 'authorization', 'proxyauthorization', 'cookie', 'setcookie', 'password', 'passwd', 'secret', 'clientsecret', 'token', 'accesstoken', 'refreshtoken', 'apikey', 'xapikey', 'credential', 'credentials', 'signature', 'headers', 'prompt', 'system', 'messages', 'systemprompt', 'systemmessage', 'systemmessages'])
  const isPrivateKey = (key: string) => privateKeys.has(key.toLowerCase().replace(/[^a-z0-9]/g, ''))
  // 普通回答与思考文本保留原文，仅遮盖明确的凭证片段，不把字符串整体省略。
  const redactText = (text: string) => text
    .replace(/\b(Bearer|Basic)[ \t]+[a-z0-9._~+\/=-]+/gi, '$1 [已隐藏]')
    .replace(/\bsk-[a-z0-9_-]+\b/gi, '[已隐藏]')
    .replace(/(\b(?:api[ _-]?key|access[ _-]?token|refresh[ _-]?token|password|passwd|secret|sk)["']?\s*[:=]\s*)(?!\[已隐藏\])(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;}\]]+)/gi, '$1[已隐藏]')
  const redact = (item: unknown, depth: number): unknown => {
    if (depth > 16) return '[内容层级过深，未展开]'
    if (Array.isArray(item)) return item.map(entry => redact(entry, depth + 1))
    if (item && typeof item === 'object') return Object.fromEntries(Object.entries(item).map(([key, entry]) => [key, isPrivateKey(key) ? '[已隐藏]' : redact(entry, depth + 1)]))
    if (typeof item === 'string') {
      // 工具可能把 JSON 再编码成字符串，递归处理其字段后仍保持字符串预览形式。
      if (/^[\s]*[\[{\"]/.test(item)) {
        try {
          const parsed: unknown = JSON.parse(item)
          if (typeof parsed === 'string') {
            const cleaned = redact(parsed, depth + 1)
            return cleaned === parsed ? item : JSON.stringify(cleaned)
          }
          if (parsed && typeof parsed === 'object') {
            const cleaned = redact(parsed, depth + 1)
            // 普通 JSON 形式的回答也保留原有格式，只有发生脱敏时才重新序列化。
            return JSON.stringify(cleaned) === JSON.stringify(parsed) ? item : JSON.stringify(cleaned, null, 2)
          }
        } catch { /* 普通文本或不完整 JSON 继续按明确凭证片段脱敏。 */ }
      }
      return redactText(item)
    }
    return item
  }
  const cleaned = redact(value, 0)
  const text = typeof cleaned === 'string' ? cleaned : JSON.stringify(cleaned, null, 2) ?? '未记录'
  return text.length > limit ? `${text.slice(0, limit)}\n…（仅预览前 ${limit} 字符）` : text
}

/** 工具状态文字与颜色共享同一判定，避免列表与详情对成功/失败描述不一致。 */
export function traceStateLabel(state: TraceState): string {
  return ({ running: '进行中', success: '成功', failed: '失败', cancelled: '已中断', unknown: '状态未记录' })[state]
}
