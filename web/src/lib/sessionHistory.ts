import type { Json } from './types'

/** 历史列表的单个日期分组，不承载会话正文或服务器权限。 */
export interface SessionHistoryGroup { key: string; label: string; sessions: Json[] }

/** 按本地自然日分组会话；置顶单独展示，排序不会改动父组件提供的数组。 */
export function groupSessions(sessions: readonly Json[], now = new Date()): SessionHistoryGroup[] {
  const pinned: Json[] = []
  const groups = new Map<string, Json[]>()
  const today = Date.UTC(now.getFullYear(), now.getMonth(), now.getDate())
  const dayMs = 24 * 60 * 60 * 1000
  const validDate = (session: Json) => {
    const date = new Date(session.lastActivityAt || session.createdAt || '')
    return Number.isNaN(date.getTime()) ? undefined : date
  }
  for (const session of sessions) {
    if (session.pinned) { pinned.push(session); continue }
    const date = validDate(session)
    let key: string, label: string
    if (!date) { key = 'older'; label = '更早' }
    else {
      const localDay = Date.UTC(date.getFullYear(), date.getMonth(), date.getDate())
      const age = Math.floor((today - localDay) / dayMs)
      if (age <= 0) { key = 'today'; label = '今天' }
      else if (age === 1) { key = 'yesterday'; label = '昨天' }
      else if (age < 7) { key = 'week'; label = '7天内' }
      else if (age < 30) { key = 'month'; label = '30天内' }
      else { key = `${date.getFullYear()}-${date.getMonth()}`; label = `${date.getFullYear()}年${date.getMonth() + 1}月` }
    }
    if (!groups.has(key)) groups.set(key, [])
    groups.get(key)!.push(session)
  }
  const sort = (items: Json[]) => [...items].sort((a, b) => (validDate(b)?.getTime() ?? 0) - (validDate(a)?.getTime() ?? 0))
  const result: SessionHistoryGroup[] = []
  if (pinned.length) result.push({ key: 'pinned', label: '置顶', sessions: sort(pinned) })
  const order = ['today', 'yesterday', 'week', 'month']
  for (const key of order) if (groups.has(key)) result.push({ key, label: key === 'today' ? '今天' : key === 'yesterday' ? '昨天' : key === 'week' ? '7天内' : '30天内', sessions: sort(groups.get(key)!) })
  const months = [...groups.keys()].filter(key => /^\d{4}-\d{1,2}$/.test(key)).sort((a, b) => { const [ay, am] = a.split('-').map(Number), [by, bm] = b.split('-').map(Number); return by! - ay! || bm! - am! })
  for (const key of months) { const [year, month] = key.split('-').map(Number); result.push({ key, label: `${year}年${month! + 1}月`, sessions: sort(groups.get(key)!) }) }
  if (groups.has('older')) result.push({ key: 'older', label: '更早', sessions: sort(groups.get('older')!) })
  return result
}
