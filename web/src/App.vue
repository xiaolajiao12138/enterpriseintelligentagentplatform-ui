<script setup lang="ts">
// 平台壳层统一导航、登录状态与操作结果通知。
import {computed, onMounted, onUnmounted, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import Icon from './components/Icon.vue'
import LoginView from './views/LoginView.vue'
import {api, report} from './lib/api'
import {notices, state} from './lib/state'
import {browserPreferences, saveBrowserPreferences} from './lib/preferences'
import {
  loadNavigation,
  navigation as navigationState,
  navigationError,
  refreshAuthorization,
  resetNavigation
} from './lib/navigation'
import {roleLabel} from './lib/roleLabels'

const route = useRoute(), router = useRouter()
const signingOut = ref(false)
const maintenanceLogin = computed(() => route.name === 'maintenance-login')
const maintenanceUserSelected = computed(() => maintenanceLogin.value && route.query.userName !== undefined)
watch(() => maintenanceLogin.value && !maintenanceUserSelected.value && !!state.actor, active => {
  if (active) void router.replace('/workbench')
})
// 桌面导航可收起以扩大工作区；小屏继续复用原有抽屉导航。
const navigationCollapsed = ref(false)
// 导航元数据和身份菜单权限均来自服务端，不复制固定菜单目录。
const navigationGroups = computed(() => {
  const result = navigationState.value
  if (!result) return []
  const allowed = new Set(result.menuIds)
  const groups = new Map<string, { label: string; items: typeof result.catalog }>()
  for (const item of result.catalog) {
    if (!allowed.has(item.id)) continue
    const group = groups.get(item.groupId) || { label: item.groupLabel, items: [] }
    group.items.push(item)
    groups.set(item.groupId, group)
  }
  return [...groups.values()]
})
// 专属会话归属智能体入口，避免与默认聊天同时高亮。
function activeNavigation(to: string) {
  if (to === '/agents') return route.path === to || route.path.startsWith('/agents/')
  if (to === '/resources') return route.path.startsWith(to)
  return route.path === to || route.path.startsWith(`${to}/`)
}
const initials = computed(() => state.actor?.displayName?.slice(-2) || '用户')
watch(() => state.actor?.userId, (userId) => {
  resetNavigation()
  if (userId) void loadNavigation()
})
async function refreshNavigation() { try { await refreshAuthorization() } catch (cause) { report(cause) } }
function refreshNavigationOnReturn() { if (document.visibilityState === 'visible') void refreshNavigation() }
onMounted(async () => {
  window.addEventListener('focus', refreshNavigationOnReturn)
  document.addEventListener('visibilitychange', refreshNavigationOnReturn)
  try { state.actor = await api('/auth/me') } catch (error: any) { if (error.status !== 401) report(error) } finally { state.initialized = true }
})
onUnmounted(() => {
  window.removeEventListener('focus', refreshNavigationOnReturn)
  document.removeEventListener('visibilitychange', refreshNavigationOnReturn)
})
async function logout() { signingOut.value = true; try { await api('/auth/logout', 'POST'); state.actor = null; resetNavigation(); router.push('/workbench') } catch (error) { report(error) } finally { signingOut.value = false } }
// 专注视图始终保留退出入口；浏览器禁用本地存储时显示真实保存错误。
function exitFocus() { try { saveBrowserPreferences({ ...browserPreferences, focus: false }) } catch (error) { report(error) } }
</script>
<template>
  <div class="toasts" aria-live="polite"><div v-for="notice in notices" :key="notice.id" class="toast" :class="notice.kind"><Icon :name="notice.kind === 'error' ? 'CircleAlert' : 'CircleCheck'" /><span>{{ notice.message }}</span><button class="icon-button" aria-label="关闭提示" @click="notices.splice(notices.indexOf(notice), 1)"><Icon name="X" :size="14" /></button></div></div>
  <div v-if="!state.initialized" class="initial-loading"><span class="brand-mark"><Icon name="Building2"
                                                                                        :size="22"/></span>
    <p>正在加载工作空间…</p></div>
  <RouterView v-else-if="maintenanceLogin && (maintenanceUserSelected || !state.actor)"/>
  <LoginView v-else-if="!state.actor" />
  <div v-else-if="!maintenanceLogin" :class="{ 'navigation-collapsed': navigationCollapsed }" class="app-shell">
    <a class="skip-link" href="#main-content">跳转到主要内容</a>
    <div v-if="state.mobileMenu" class="sidebar-scrim" aria-hidden="true" @click="state.mobileMenu = false"></div>
    <aside class="sidebar" :class="{ open: state.mobileMenu }">
      <RouterLink to="/workbench" class="brand"><span class="brand-mark"><Icon name="Building2" :size="20"/></span>
        <div><strong>深能智能平台</strong><small>深圳能源集团</small></div>
      </RouterLink>
      <button class="icon-button mobile-navigation-close" type="button" aria-label="关闭导航" @click="state.mobileMenu = false"><Icon name="X" /></button>
      <div class="workspace-label">
        <Icon name="Building2" :size="14"/>
        企业工作空间
      </div>
      <nav id="platform-navigation" aria-label="主导航">
        <section v-for="(group,index) in navigationGroups" :key="index" class="nav-group"><span class="nav-label">{{ group.label }}</span><RouterLink v-for="item in group.items" :key="item.id" :to="item.to" class="nav-item" :class="{ active: activeNavigation(item.to) }" :aria-current="activeNavigation(item.to) ? 'page' : undefined" @click="state.mobileMenu = false"><Icon :name="item.icon" /><span>{{ item.label }}</span><Icon v-if="activeNavigation(item.to)" name="ChevronRight" :size="14" /></RouterLink></section>
        <div v-if="navigationError" class="nav-error"><span>菜单加载失败</span><button class="button small" @click="refreshNavigation">重试</button></div>
        <div v-else-if="navigationState && !navigationState.menuIds.length" class="nav-empty">当前账号尚未分配菜单</div>
      </nav>
      <div class="sidebar-bottom"><div class="identity-avatar">{{ initials }}</div><div class="identity-info"><strong>{{ state.actor.displayName }}</strong><small>{{ state.actor.platformAdmin ? '平台管理员' : state.actor.roles.map(role => roleLabel(role, state.actor?.roleNames)).join('、') || '尚未分配角色' }}</small></div><button class="icon-button" aria-label="退出登录" :disabled="signingOut" @click="logout"><Icon name="LogOut" :size="17" /></button></div>
    </aside>
    <main class="main-layout">
      <header class="topbar"><div class="breadcrumb"><button v-if="!browserPreferences.focus" class="icon-button desktop-navigation-toggle" :aria-label="navigationCollapsed ? '展开平台导航' : '收起平台导航'" :title="navigationCollapsed ? '展开平台导航' : '收起平台导航'" :aria-expanded="!navigationCollapsed" aria-controls="platform-navigation" @click="navigationCollapsed = !navigationCollapsed"><Icon :name="navigationCollapsed ? 'PanelLeftOpen' : 'PanelLeftClose'" /></button><button v-if="!browserPreferences.focus" class="icon-button mobile-toggle" :aria-label="state.mobileMenu ? '关闭导航' : '展开导航'" :aria-expanded="state.mobileMenu" aria-controls="platform-navigation" @click="state.mobileMenu = !state.mobileMenu"><Icon name="Menu" /></button><span>企业工作空间</span><Icon name="ChevronRight" :size="13" /><strong>{{ route.meta.title }}</strong></div><div class="topbar-right"><button v-if="browserPreferences.focus" class="button small" @click="exitFocus"><Icon name="PanelLeftOpen" :size="15" />退出专注视图</button><RouterLink to="/personal?tab=notifications" class="icon-button" title="站内通知" aria-label="站内通知"><Icon name="Bell" /></RouterLink><span class="top-avatar">{{ initials }}</span></div></header>
      <div id="main-content" tabindex="-1" class="page-container" :class="{ 'workbench-container': !!route.meta.chatMode, 'canvas-container': !!route.meta.workflowCanvas }"><RouterView v-slot="{ Component }"><component :is="Component" :key="route.path" /></RouterView></div>
      <footer class="app-footer">深圳能源集团 · 企业智能工作平台</footer>
    </main>
  </div>
</template>
<style scoped>
.nav-error,.nav-empty{display:flex;align-items:center;justify-content:space-between;gap:8px;margin:8px 12px;padding:9px 10px;color:var(--muted);font-size:11px}
.nav-error{color:var(--danger)}
.mobile-navigation-close{display:none}
@media(min-width:801px){.navigation-collapsed>.sidebar{display:none}.navigation-collapsed>.main-layout{margin-left:0;width:100%}}
@media(max-width:800px){.desktop-navigation-toggle{display:none}.sidebar{position:fixed}.mobile-navigation-close{display:inline-flex;position:absolute;top:16px;right:12px;z-index:1}}
</style>
