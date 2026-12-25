import {reactive} from 'vue'
import {type Actor, can, type Resource} from './types'

/** 会话只保留展示身份，认证凭证由后端 HttpOnly Cookie 管理。 */
export const state = reactive({ actor: null as Actor | null, initialized: false, mobileMenu: false })
/** 平台功能资格独立于资源动作，不根据角色编码推断。 */
export const capable = (capability: string) => !!state.actor?.platformAdmin || !!state.actor?.capabilities?.includes(capability)

/** 知识库删除入口只展示给所有者和平台管理员。 */
export function canDeleteResource(resource: Resource) {
    if (!can(resource, 'EDIT')) return false
    if (resource.type !== 'KNOWLEDGE') return true
    const actor = state.actor
    return !!actor && (actor.platformAdmin || actor.userId === resource.ownerId)
}
export const notices = reactive<{ id: number; message: string; kind: 'success' | 'error' | 'info' }[]>([])
let sequence = 0
/** 展示真实 API 结果；错误包含服务端 traceId，便于诊断。 */
export function toast(message: string, kind: 'success' | 'error' | 'info' = 'success') {
  const id = ++sequence
  notices.push({ id, message, kind })
  setTimeout(() => { const index = notices.findIndex(item => item.id === id); if (index >= 0) notices.splice(index, 1) }, kind === 'error' ? 10000 : 4500)
}
