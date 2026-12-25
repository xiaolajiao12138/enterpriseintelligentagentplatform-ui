import { ref } from 'vue'
import { api } from './api'
import { state } from './state'
import type { Actor } from './types'

/** 服务端固定菜单目录及当前身份获配的菜单 ID。 */
export interface NavigationMenu {
  id: string
  to: string
  label: string
  icon: string
  groupId: string
  groupLabel: string
}

export interface NavigationResponse {
  catalog: NavigationMenu[]
  menuIds: string[]
}

export const navigation = ref<NavigationResponse>()
export const navigationError = ref('')
let requestGeneration = 0

/** 只接受发起请求时仍处于当前登录身份的响应。 */
export async function loadNavigation(): Promise<void> {
  const generation = ++requestGeneration
  const userId = state.actor?.userId
  if (!userId) {
    navigation.value = undefined
    navigationError.value = ''
    return
  }
  navigationError.value = ''
  // 错误处理也必须在共享API产生注销副作用前识别旧身份、旧代次。
  const isCurrent = () => generation === requestGeneration && state.actor?.userId === userId
  try {
    const result = await api<NavigationResponse>('/navigation', 'GET', undefined, { isCurrent })
    if (!isCurrent()) return
    navigation.value = result
  } catch (cause) {
    if (!isCurrent()) return
    navigation.value = undefined
    navigationError.value = (cause as Error).message
  }
}

/** 身份切换时立即清除旧菜单并使在途响应失效。 */
export function resetNavigation(): void {
  requestGeneration++
  navigation.value = undefined
  navigationError.value = ''
}

/** 授权变化后同步当前身份资格和菜单，页面按钮随服务端结果更新。 */
export async function refreshAuthorization(): Promise<void> {
  const userId = state.actor?.userId
  if (!userId) return
  const isCurrent = () => state.actor?.userId === userId
  const actor = await api<Actor>('/auth/me', 'GET', undefined, { isCurrent })
  if (!isCurrent()) return
  state.actor = actor
  await loadNavigation()
}
