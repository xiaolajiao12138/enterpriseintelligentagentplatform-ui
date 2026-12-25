import { reactive } from 'vue'
import './preferences.css'

/** 展示偏好仅保存在本浏览器；不改变服务端功能、权限或跨设备设置。 */
export type Preferences = { theme: 'system' | 'light' | 'dark'; density: 'comfortable' | 'compact'; primaryColor: string; secondaryColor: string; focus: boolean }
const defaults: Preferences = { theme: 'system', density: 'comfortable', primaryColor: '#2563eb', secondaryColor: '#0f9d92', focus: false }
const key = 'energy:preferences'
/** 从旧浏览器记录迁移可识别字段，损坏的本地JSON不阻断平台启动。 */
export function readPreferences(): Preferences {
  let stored: Record<string, unknown> = {}
  try { stored = JSON.parse(localStorage.getItem(key) || '{}') || {} } catch { /* 本地数据损坏时使用展示默认值。 */ }
  return { theme: ['system', 'light', 'dark'].includes(String(stored.theme)) ? stored.theme as Preferences['theme'] : defaults.theme,
    density: stored.density === 'compact' ? 'compact' : 'comfortable', primaryColor: color(stored.primaryColor, defaults.primaryColor),
    secondaryColor: color(stored.secondaryColor, defaults.secondaryColor), focus: stored.focus === true }
}
export const browserPreferences = reactive<Preferences>(readPreferences())
let initialized = false
/** App启动时调用一次；跟随系统主题变化，保存后的专注模式在路由切换后继续生效。 */
export function initializePreferences() {
  if (initialized) return
  initialized = true
  const media = window.matchMedia('(prefers-color-scheme: dark)')
  media.addEventListener('change', () => { if (browserPreferences.theme === 'system') applyPreferences(browserPreferences) })
  window.addEventListener('storage', event => { if (event.key === key) { Object.assign(browserPreferences, readPreferences()); applyPreferences(browserPreferences) } })
  applyPreferences(browserPreferences)
}
/** 将主题、主辅色、密度和专注视图应用到根元素，调用方可显式预览。 */
export function applyPreferences(value: Preferences) {
  const root = document.documentElement
  root.dataset.theme = value.theme === 'system' ? window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light' : value.theme
  root.dataset.themePreference = value.theme
  root.dataset.density = value.density
  root.dataset.focus = String(value.focus)
  root.style.setProperty('--preference-primary', color(value.primaryColor, defaults.primaryColor))
  root.style.setProperty('--preference-secondary', color(value.secondaryColor, defaults.secondaryColor))
}
/** 先更新当前视图再尝试持久化；存储失败继续抛给页面报告，退出专注不受存储可用性影响。 */
export function saveBrowserPreferences(value: Preferences) {
  const normalized = { ...value, primaryColor: color(value.primaryColor, defaults.primaryColor), secondaryColor: color(value.secondaryColor, defaults.secondaryColor) }
  Object.assign(browserPreferences, normalized); applyPreferences(normalized)
  localStorage.setItem(key, JSON.stringify(normalized))
}
function color(value: unknown, fallback: string) { return typeof value === 'string' && /^#[0-9a-f]{6}$/i.test(value) ? value : fallback }
