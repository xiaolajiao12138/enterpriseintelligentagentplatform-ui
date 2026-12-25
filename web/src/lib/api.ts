import { createSseParser } from './sse.mjs'
import { state, toast } from './state'
import type { Json, Resource, RunEvent } from './types'
import type { PageResult } from './types'

/** 标准 API 错误同时保留 HTTP 状态、业务码和可追踪标识。 */
export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string, public traceId?: string) {
    super(message); this.name = 'ApiError'
  }
}
async function failure(response: Response, isCurrent: () => boolean = () => true): Promise<never> {
  let body: any = {}
  try { body = await response.json() } catch { /* 非 JSON 网关错误保留 HTTP 状态。 */ }
  // 身份相关请求可使旧响应失效，避免迟到401清除后来登录的账号。
  if (response.status === 401 && isCurrent()) state.actor = null
  throw new ApiError(response.status, body.code || `HTTP_${response.status}`, body.message || `请求失败（${response.status}）`, body.traceId)
}
/** 调用同源 JSON/文件管理 API，不在前端伪造权限与完成状态。 */
export async function api<T = any>(path: string, method = 'GET', data?: unknown, options: { isCurrent?: () => boolean } = {}): Promise<T> {
  const isForm = data instanceof FormData
  const response = await fetch(`/api${path}`, { method, credentials: 'same-origin', headers: data === undefined || isForm ? {} : { 'Content-Type': 'application/json' }, body: data === undefined ? undefined : isForm ? data : JSON.stringify(data) })
  if (!response.ok) return failure(response, options.isCurrent)
  if (response.status === 204 || response.headers.get('content-length') === '0') return undefined as T
  const text = await response.text()
  return (text ? JSON.parse(text) : undefined) as T
}

/** 验证下载响应后交给浏览器保存，沿用 JSON API 的身份与错误语义。 */
export async function download(path: string, fileName: string): Promise<void> {
  const response = await fetch(`/api${path}`, {credentials: 'same-origin'})
  if (!response.ok) return failure(response)
  const url = URL.createObjectURL(await response.blob())
  const link = document.createElement('a')
  link.href = url;
  link.download = fileName
  document.body.appendChild(link)
  try {
    link.click()
  } finally {
    link.remove()
    // 等浏览器接管下载后再释放临时地址。
    setTimeout(() => URL.revokeObjectURL(url), 60_000)
  }
}
/** 页面列表显式请求服务端分页；筛选保留false和0，省略未设置值。 */
export async function apiPage<T = any>(path: string, filters: Record<string, string | number | boolean | null | undefined> = {}): Promise<PageResult<T>> {
  const [pathname, existing = ''] = path.split('?')
  const params = new URLSearchParams(existing)
  for (const [key, value] of Object.entries(filters)) if (value !== undefined && value !== null) params.set(key, String(value))
  if (!params.has('page')) params.set('page', '1')
  if (!params.has('pageSize')) params.set('pageSize', '20')
  return api<PageResult<T>>(`${pathname}?${params}`)
}
/** 生成请求和重连使用同一 SSE 消费器；取消订阅只中断观察连接。 */
export async function stream(path: string, method: string, data: unknown, onEvent: (event: RunEvent) => void, signal?: AbortSignal) {
  return streamJson(path, method, data, (parsed, frame) => onEvent({ ...parsed, type: parsed.type || frame.event, eventId: parsed.eventId || frame.id } as RunEvent), signal)
}
export async function streamJson(path: string, method: string, data: unknown, onEvent: (event: Json, frame: { event: string; id: string }) => void, signal?: AbortSignal) {
  const isForm = data instanceof FormData
  const response = await fetch(`/api${path}`, { method, credentials: 'same-origin', signal, headers: { Accept: 'text/event-stream', ...(data !== undefined && !isForm ? { 'Content-Type': 'application/json' } : {}) }, body: data === undefined ? undefined : isForm ? data : JSON.stringify(data) })
  if (!response.ok) return failure(response)
  if (!response.headers.get('content-type')?.includes('text/event-stream')) throw new Error('服务未返回 SSE 流，请检查接口配置')
  if (!response.body) throw new Error('浏览器不支持流式响应')
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  const parser = createSseParser((frame: { event: string; id: string; data: string }) => {
    if (frame.data === '[DONE]') return
    let parsed: any
    try { parsed = JSON.parse(frame.data) } catch { throw new Error('SSE 事件 JSON 无效') }
    onEvent(parsed, frame)
  })
  try {
    while (true) { const { done, value } = await reader.read(); if (done) break; parser.push(decoder.decode(value, { stream: true })) }
    parser.push(decoder.decode()); parser.finish()
  } finally { reader.releaseLock() }
}
/** 文件上传由服务端生成 ID；浏览器不推断目录或下载路径。 */
export async function upload(file: File) {
  const form = new FormData(); form.append('file', file)
  return api('/files', 'POST', form)
}
export function report(error: unknown) {
  if ((error as Error)?.name === 'AbortError') return
  const message = error instanceof Error ? error.message : String(error)
  toast(error instanceof ApiError ? `${message} · ${error.code}${error.traceId ? ` · ${error.traceId}` : ''}` : message, 'error')
}
/** 生成浏览器临时标识；内网 HTTP 下使用仍可用的安全随机数生成 UUID v4。 */
export function clientUuid(): string {
  if (typeof globalThis.crypto.randomUUID === 'function') return globalThis.crypto.randomUUID()
  const bytes = globalThis.crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = Array.from(bytes, value => value.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`
}

/** 将用户点击复制的文本写入剪贴板；内网 HTTP 使用同步复制，失败时由调用方展示错误。 */
export async function writeClipboard(value: string): Promise<void> {
  if (navigator.clipboard?.writeText) { await navigator.clipboard.writeText(value); return }
  const previousFocus = document.activeElement
  const field = document.createElement('textarea')
  field.value = value; field.readOnly = true
  field.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0'
  document.body.appendChild(field)
  try {
    field.select()
    if (!document.execCommand('copy')) throw new Error('复制失败，请手动选择并复制')
  } finally {
    // 一次性 Key 复制后立即移除临时节点和文本，不写入浏览器持久存储。
    field.value = ''; field.remove()
    if (previousFocus instanceof HTMLElement) previousFocus.focus({ preventScroll: true })
  }
}

/** 复制展示数据，不将浏览器剪贴板状态混同为服务端操作结果。 */
export async function copy(value: string) { try { await writeClipboard(value); toast('已复制') } catch (error) { report(error) } }

/** 仅回显明确引用的 ID；空引用不请求目录，权限并集及配置投影由后端沿用原 ACL。 */
export async function resourcesByIds(ids: readonly (string | undefined)[], actions = 'USE,VIEW,EDIT,PUBLISH,ASSIGN'): Promise<Resource[]> {
  const selected = [...new Set(ids.filter((id): id is string => typeof id === 'string' && !!id.trim()))]
  if (!selected.length) return []
  const params = new URLSearchParams({ actions, ids: selected.join(',') })
  return api<Resource[]>(`/resources?${params}`)
}

/** 收集编辑器现有绑定和配置引用；字段与后端自动依赖约定一致，不扫描候选目录。 */
export function resourceReferenceIds(resource: Json): string[] {
  const ids: string[] = [...(resource.explicitBindings || []), ...(resource.bindings || [])]
  const config = resource.config || {}
  const keys: Record<string, string[]> = {
      AGENT: ['modelId'],
      KNOWLEDGE: ['embeddingModelId', 'rerankModelId', 'visionModelId', 'ocrModelId', 'policyResourceId'],
    GRAPH: ['modelId', 'extractionModelId', 'knowledgeId'], TOOL: config.kind === 'SCRIPT' ? ['scriptId'] : [],
  }
  for (const key of keys[resource.type] || []) ids.push(config[key])
  if (resource.type === 'WORKFLOW') for (const node of config.nodes || []) {
    for (const key of ['resourceId', 'agentId', 'modelId', 'skillId', 'toolId', 'knowledgeId', 'graphId']) ids.push(node.config?.[key])
  }
  return [...new Set(ids.filter(id => typeof id === 'string' && !!id.trim()))]
}
