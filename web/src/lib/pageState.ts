import { watch } from 'vue'
import { state } from './state'

/** 按账号和路由缓存短期页面查询状态，不保存接口返回的业务对象。 */
const pageStates = new Map<string, unknown>()
let activeUserId = String(state.actor?.userId || '')

watch(() => state.actor?.userId, userId => {
  const nextUserId = String(userId || '')
  if (nextUserId !== activeUserId) pageStates.clear()
  activeUserId = nextUserId
}, { flush: 'sync' })

function cacheKey(userId: string, path: string) {
  return `${userId}\u0000${path}`
}

/** 读取当前账号和路由的轻量页面状态；未缓存时返回空对象。 */
export function readPageState<T extends object>(userId: string, path: string): Partial<T> {
  if (!userId) return {}
  const cached = pageStates.get(cacheKey(userId, path)) as Record<string, unknown> | undefined
  return Object.fromEntries(Object.entries(cached || {}).map(([key, value]) => [key, Array.isArray(value) ? [...value] : value])) as Partial<T>
}

/** 保存调用方筛选出的白名单状态，并与其他账号及路由隔离。 */
export function writePageState<T extends object>(userId: string, path: string, value: T): void {
  if (!userId || userId !== String(state.actor?.userId || '')) return
  const safeState: Record<string, string | number | boolean | null | string[]> = {}
  for (const [key, entry] of Object.entries(value)) {
    if (entry === null || ['string', 'number', 'boolean'].includes(typeof entry)) safeState[key] = entry as string | number | boolean | null
    else if (Array.isArray(entry) && entry.every(item => typeof item === 'string')) safeState[key] = [...entry]
  }
  pageStates.set(cacheKey(userId, path), safeState)
}
