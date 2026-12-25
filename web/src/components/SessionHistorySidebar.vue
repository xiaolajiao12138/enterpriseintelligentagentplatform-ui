<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import Icon from './Icon.vue'
import Modal from './Modal.vue'
import { api, copy, report } from '../lib/api'
import { toast } from '../lib/state'
import { groupSessions } from '../lib/sessionHistory'
import type { Json } from '../lib/types'

// 展示按活动时间分组的会话目录，并集中管理会话元数据操作。
const props = withDefaults(defineProps<{ sessions: Json[]; currentSessionId?: string; loading?: boolean; open?: boolean; hasMore: boolean; total: number; query: string; scopeKey: string; error?: string }>(), { loading: false, open: true, error: '' })
const emit = defineEmits<{ select: [session: Json]; new: []; close: []; changed: []; deleted: [ids: string[]]; 'update:query': [query: string]; loadMore: []; retry: [] }>()
const menuId = ref(''), menuPosition = ref({ left: 0, top: 0 }), renameTarget = ref<Json>(), renameTitle = ref(''), shareTarget = ref<Json>(), shareData = ref<Json>(), shareUrl = ref(''), confirmDelete = ref(false), saving = ref(false)
const selectedIds = ref<string[]>([]), multiSelect = ref(false), toastError = ref('')
const sharing = ref(false)
let shareGeneration = 0
let menuTrigger: HTMLElement | undefined
const sessionList = ref<HTMLElement>()
let resizeObserver: ResizeObserver | undefined, loadRequested = false, unmounted = false
// 仅分组已加载的目录元信息，不读取会话正文。
const groups = computed(() => groupSessions(props.sessions))
const selectedCount = computed(() => selectedIds.value.length)
function requestMoreIfNeeded() {
  const list = sessionList.value
  if (unmounted || loadRequested || !props.open || props.loading || props.error || !props.hasMore || saving.value || !list || !list.clientHeight) return
  if (list.scrollHeight - list.scrollTop - list.clientHeight <= 96) { loadRequested = true; emit('loadMore') }
}
function toggleMenu(event: MouseEvent, item: Json) {
  if (menuId.value === item.id) { closeMenu(); return }
  menuTrigger = event.currentTarget as HTMLElement
  positionMenu(menuTrigger)
  menuId.value = String(item.id)
}
function positionMenu(button: HTMLElement) {
  const rect = button.getBoundingClientRect()
  menuPosition.value = { left: Math.max(8, Math.min(rect.right - 196, window.innerWidth - 204)), top: Math.min(rect.bottom + 4, window.innerHeight - 250) }
}
function closeMenu() { menuId.value = ''; menuTrigger = undefined }
function outside(event: MouseEvent) { if (!(event.target as HTMLElement).closest('.session-menu, .session-menu-trigger')) closeMenu() }
function keydown(event: KeyboardEvent) { if (event.key === 'Escape') { closeMenu(); confirmDelete.value = false } }
function onViewportChange(event: Event) {
  if (event.type === 'resize') void nextTick(requestMoreIfNeeded)
  // 搜索框失焦会产生文字滚动和轻微页面滚动；菜单跟随锚点，列表滚动或缩放才收起。
  if (event.type === 'scroll' && event.target instanceof HTMLInputElement) return
  if (event.type === 'resize' || (event.target instanceof HTMLElement && event.target.classList.contains('session-list'))) { closeMenu(); return }
  if (menuId.value && menuTrigger?.isConnected) positionMenu(menuTrigger)
}
onMounted(() => {
  document.addEventListener('pointerdown', outside); document.addEventListener('keydown', keydown); window.addEventListener('resize', onViewportChange); window.addEventListener('scroll', onViewportChange, true)
  if (typeof ResizeObserver !== 'undefined' && sessionList.value) { resizeObserver = new ResizeObserver(requestMoreIfNeeded); resizeObserver.observe(sessionList.value) }
  void nextTick(requestMoreIfNeeded)
})
onBeforeUnmount(() => { unmounted = true; resizeObserver?.disconnect(); closeShare(); document.removeEventListener('pointerdown', outside); document.removeEventListener('keydown', keydown); window.removeEventListener('resize', onViewportChange); window.removeEventListener('scroll', onViewportChange, true) })
// 收起列表只关闭浮层，保留正在执行的删除及其父页面同步。
watch(() => props.open, open => { if (!open) { closeMenu(); closeShare(); renameTarget.value = undefined; confirmDelete.value = false } })
// 多选针对已加载会话，追加保留选择；切换搜索或入口后重置。
watch(() => [props.query,props.scopeKey], () => { selectedIds.value = []; multiSelect.value = false; confirmDelete.value = false; closeMenu(); if (sessionList.value) sessionList.value.scrollTop = 0 })
watch(() => props.sessions, async items => {
  const top = sessionList.value?.scrollTop || 0, query = props.query, scope = props.scopeKey
  const ids = new Set(items.map(item => String(item.id)))
  selectedIds.value = selectedIds.value.filter(id => ids.has(id))
  if (menuId.value && !ids.has(menuId.value)) closeMenu()
  await nextTick()
  if (!unmounted && sessionList.value && props.query === query && props.scopeKey === scope) sessionList.value.scrollTop = top
})
// 完成一批或面板展开后检查剩余空间，短列表也能继续补满；失败必须由用户重试。
watch(() => [props.loading,props.hasMore,props.error,props.open,saving.value,props.sessions], async () => {
  if (!props.loading) loadRequested = false
  await nextTick()
  requestMoreIfNeeded()
})
function openRename(item: Json) { renameTarget.value = item; renameTitle.value = String(item.title || ''); closeMenu() }
async function saveRename() {
  if (!renameTarget.value || !renameTitle.value.trim()) return
  saving.value = true
  try { await api(`/sessions/${encodeURIComponent(renameTarget.value.id)}`, 'PUT', { title: renameTitle.value.trim() }); toast('会话已重命名'); renameTarget.value = undefined; emit('changed') }
  catch (error) { report(error) } finally { saving.value = false }
}
async function togglePinned(item: Json) {
  closeMenu(); saving.value = true
  try { await api(`/sessions/${encodeURIComponent(item.id)}`, 'PUT', { pinned: !item.pinned }); toast(item.pinned ? '已取消置顶' : '会话已置顶'); emit('changed') }
  catch (error) { report(error) } finally { saving.value = false }
}
/** 分享目标切换后废弃旧响应，防止其他会话的链接串入当前弹窗。 */
function closeShare() { shareGeneration++; shareTarget.value = undefined; shareData.value = undefined; shareUrl.value = ''; toastError.value = ''; sharing.value = false }
function startShare(item: Json) { closeShare(); shareTarget.value = item; closeMenu() }
async function createShare() {
  if (!shareTarget.value) return
  const generation = shareGeneration, sessionId = shareTarget.value.id
  sharing.value = true; toastError.value = ''
  try {
    const result = await api<Json>('/session-shares', 'POST', { sessionId })
    if (generation !== shareGeneration || shareTarget.value?.id !== sessionId) return
    shareData.value = result; shareUrl.value = new URL(String(result.url), window.location.origin).toString()
  }
  catch (error) { if (generation === shareGeneration) { report(error); toastError.value = (error as Error).message } }
  finally { if (generation === shareGeneration) sharing.value = false }
}
async function revokeShare() {
  if (!shareData.value?.id) return
  const generation = shareGeneration, shareId = shareData.value.id
  sharing.value = true
  try {
    const result = await api<Json>(`/session-shares/${encodeURIComponent(shareId)}`, 'DELETE')
    if (!result?.revoked) throw new Error('服务端未确认撤销共享链接')
    if (generation !== shareGeneration || shareData.value?.id !== shareId) return
    toast('共享链接已撤销'); shareData.value = undefined; shareUrl.value = ''
  }
  catch (error) { if (generation === shareGeneration) report(error) } finally { if (generation === shareGeneration) sharing.value = false }
}
async function copyShare() { if (shareUrl.value) await copy(shareUrl.value) }
function openShare() { if (shareData.value?.url) window.open(String(shareData.value.url), '_blank', 'noopener,noreferrer') }
async function removeSelected() {
  // 逐项使用已有删除语义，失败项继续留在选择中，不把部分成功显示为全部成功。
  if (!selectedIds.value.length) return
  saving.value = true
  const ids = [...selectedIds.value], failed: string[] = [], succeeded: string[] = []
  for (const id of ids) {
    try { await api(`/sessions/${encodeURIComponent(id)}`, 'DELETE'); succeeded.push(id) }
    catch (error) { failed.push(id); report(error) }
  }
  if (succeeded.length) emit('deleted', succeeded)
  selectedIds.value = failed
  if (failed.length) multiSelect.value = true
  saving.value = false; confirmDelete.value = false
  if (failed.length) toast(`${succeeded.length} 个已删除，${failed.length} 个失败并保留，可重试`, 'error')
  else { toast(`已删除 ${succeeded.length} 个会话`); multiSelect.value = false }
}
function toggleSelected(id: string) { selectedIds.value = selectedIds.value.includes(id) ? selectedIds.value.filter(value => value !== id) : [...selectedIds.value, id] }
function toggleMultiSelect() { multiSelect.value = !multiSelect.value; selectedIds.value = []; closeMenu() }
</script>

<template>
  <aside class="session-sidebar session-history-panel" aria-label="会话历史">
    <header class="sidebar-head"><div class="sidebar-title"><Icon name="History" :size="17" /><h2>聊天历史</h2></div><button class="icon-button" aria-label="收起聊天历史" title="收起" @click="emit('close')"><Icon name="PanelLeftClose" /></button></header>
    <button class="button new-chat" @click="emit('new')"><Icon name="Plus" :size="16" />新建会话<Icon name="SquarePen" :size="15" /></button>
    <label class="history-search"><Icon name="Search" :size="15" /><input :value="query" :disabled="saving" placeholder="搜索全部会话" aria-label="搜索历史会话" @input="emit('update:query', ($event.target as HTMLInputElement).value)"></label>
    <div class="history-tools"><span>已加载 {{ sessions.length }} / {{ total }}</span><button class="icon-button" :disabled="loading || saving" :aria-label="multiSelect ? '退出多选' : '多选已加载会话'" :title="multiSelect ? '退出多选' : '多选已加载会话'" @click="toggleMultiSelect"><Icon :name="multiSelect ? 'Check' : 'ListChecks'" :size="16" /></button></div>
    <div ref="sessionList" class="session-list" :aria-busy="loading" @scroll.passive="requestMoreIfNeeded">
      <p v-if="!sessions.length && loading" class="history-empty">正在加载会话…</p>
      <p v-else-if="!sessions.length && error" class="history-empty" role="alert">{{ error }}<button class="text-button" @click="emit('retry')">重新加载</button></p>
      <p v-else-if="!sessions.length" class="history-empty">{{ query ? '没有匹配的会话' : '暂无聊天历史' }}</p>
      <section v-for="group in groups" :key="group.key" class="history-group"><h3>{{ group.label }}</h3>
        <div v-for="item in group.sessions" :key="item.id" class="history-row" :class="{ active: item.id === currentSessionId, selected: selectedIds.includes(item.id) }">
          <label v-if="multiSelect" class="history-checkbox"><input type="checkbox" :aria-label="`选择会话：${item.title || '未命名会话'}`" :checked="selectedIds.includes(item.id)" @change="toggleSelected(String(item.id))"></label>
          <button class="history-session" :title="item.title || '新建会话'" @click="multiSelect ? toggleSelected(String(item.id)) : emit('select', item)"><Icon v-if="item.pinned" name="Pin" :size="13" /><span>{{ item.title || '新建会话' }}</span></button>
          <button v-if="!multiSelect" class="icon-button session-menu-trigger" :aria-label="`会话操作：${item.title || '未命名会话'}`" title="更多操作" @click.stop="toggleMenu($event, item)"><Icon name="Ellipsis" :size="17" /></button>
        </div>
      </section>
      <div v-if="sessions.length" class="history-load-status" role="status"><p v-if="error" role="alert">{{ error }}<button class="text-button" :disabled="loading || saving" @click="emit('retry')">重新加载</button></p><p v-else-if="loading"><Icon name="LoaderCircle" :size="14" class="spin" />正在加载会话…</p><p v-else-if="!hasMore">已加载全部会话</p><p v-else>下滑加载更多</p></div>
    </div>
    <div v-if="multiSelect" class="bulk-actions"><span>已加载会话中选 {{ selectedCount }} 项</span><button class="button danger" :disabled="!selectedCount || saving || loading" @click="confirmDelete = true"><Icon name="Trash2" :size="14" />删除</button></div>
  </aside>
  <Teleport to="body"><div v-if="menuId" class="session-menu" :style="{ left: `${menuPosition.left}px`, top: `${menuPosition.top}px` }" role="menu"><button role="menuitem" @click="openRename(sessions.find(item => String(item.id) === menuId)!)"><Icon name="Pencil" :size="14" />重命名</button><button role="menuitem" @click="togglePinned(sessions.find(item => String(item.id) === menuId)!)"><Icon :name="sessions.find(item => String(item.id) === menuId)?.pinned ? 'PinOff' : 'Pin'" :size="14" />{{ sessions.find(item => String(item.id) === menuId)?.pinned ? '取消置顶' : '置顶' }}</button><button role="menuitem" @click="startShare(sessions.find(item => String(item.id) === menuId)!)"><Icon name="Share2" :size="14" />分享</button><button role="menuitem" @click="toggleMultiSelect"><Icon name="ListChecks" :size="14" />多选</button><button role="menuitem" class="danger-text" @click="selectedIds = [menuId]; closeMenu(); confirmDelete = true"><Icon name="Trash2" :size="14" />删除</button></div></Teleport>
  <Modal v-if="renameTarget" title="重命名会话" @close="renameTarget = undefined"><form @submit.prevent="saveRename"><label class="field"><span>会话名称</span><input v-model="renameTitle" maxlength="160" required autofocus></label><div class="editor-actions"><button type="button" class="button" @click="renameTarget = undefined">取消</button><button class="button primary" :disabled="saving || !renameTitle.trim()">保存</button></div></form></Modal>
  <Modal v-if="confirmDelete" title="删除会话" @close="confirmDelete = false"><div class="confirm-copy"><Icon name="CircleAlert" :size="22" /><p>确认删除所选的 {{ selectedIds.length }} 个会话？删除成功的会话无法恢复。</p></div><template #footer><button class="button" :disabled="saving" @click="confirmDelete = false">取消</button><button class="button danger-solid" :disabled="saving" @click="removeSelected">{{ saving ? '删除中…' : '确认删除' }}</button></template></Modal>
  <Modal v-if="shareTarget" title="分享会话" @close="closeShare"><p class="share-note">共享内容是点击分享时的对话快照。后续新增消息不会共享；查看链接需要登录平台。</p><div v-if="!shareData" class="editor-actions"><button class="button" @click="closeShare">取消</button><button class="button primary" :disabled="sharing" @click="createShare">{{ sharing ? '创建中…' : '创建只读链接' }}</button></div><div v-else class="share-result"><label class="field"><span>共享链接</span><input :value="shareUrl" aria-label="分享链接" readonly></label><div class="button-row"><button class="button small" @click="copyShare"><Icon name="Copy" :size="14" />复制链接</button><button class="button small" @click="openShare"><Icon name="Eye" :size="14" />打开只读页</button><button class="button small danger" :disabled="sharing" @click="revokeShare">撤销链接</button></div></div><p v-if="toastError" class="text-danger">{{ toastError }}</p></Modal>
</template>

<style scoped>
.session-sidebar {
  display:flex;
  flex-direction:column;
  width:240px;
  height:100%;
  min-height:0;
  flex:0 0 240px;
  padding:18px 12px 12px;
  background:var(--soft);
  border-right:1px solid var(--border);
  color:var(--text);
  box-sizing:border-box;
}
.sidebar-head,.sidebar-title,.history-tools,.history-row,.history-session,.bulk-actions { display:flex;align-items:center }
.sidebar-head { justify-content:space-between;gap:8px;padding:0 4px 16px;flex-shrink:0 }
.sidebar-title { gap:9px;color:var(--text-secondary) }
.sidebar-title h2 { font-size:14px;font-weight:600;margin:0;color:var(--text) }
.sidebar-head>.icon-button { width:32px;height:32px;color:var(--text-secondary) }
.new-chat { width:100%;min-height:42px;justify-content:flex-start;gap:9px;padding:10px 12px;margin-bottom:14px;background:var(--surface);border:1px solid var(--border);border-radius:var(--radius-md);color:var(--text);box-shadow:var(--shadow-soft);flex-shrink:0 }
.new-chat>svg:last-child { margin-left:auto;color:var(--text-secondary) }
.new-chat:hover:not(:disabled) { background:var(--primary-soft);border-color:color-mix(in srgb,var(--primary) 28%,var(--border));color:var(--primary-ink) }
.history-search { min-height:38px;display:flex;align-items:center;gap:8px;padding:0 10px;border:1px solid var(--border);border-radius:var(--radius-md);background:var(--surface);color:var(--text-secondary);flex-shrink:0 }
.history-search:focus-within { border-color:var(--primary);box-shadow:0 0 0 2px color-mix(in srgb,var(--primary) 12%,transparent) }
.history-search input { min-width:0;width:100%;flex:1;border:0;padding:8px 0;outline:0;background:transparent;color:var(--text);font-size:13px;box-shadow:none!important }
.history-search input::placeholder { color:var(--text-secondary) }
.history-tools { justify-content:space-between;gap:8px;color:var(--text-secondary);font-size:12px;padding:10px 4px 6px;flex-shrink:0 }
.history-tools>.icon-button { width:30px;height:30px;color:var(--text-secondary) }
.session-list { overflow:auto;overscroll-behavior:contain;min-height:0;flex:1;scrollbar-width:thin;scrollbar-gutter:stable;padding:0 2px 4px }
.history-group { margin-bottom:12px }
.history-group h3 { font-size:12px;font-weight:500;color:var(--text-secondary);margin:12px 8px 6px }
.history-row { position:relative;gap:2px;min-height:40px;border-radius:var(--radius-md);margin:2px 0;border:1px solid transparent }
.history-row:hover { background:var(--surface) }
.history-row.active,.history-row.selected { background:var(--primary-soft);border-color:color-mix(in srgb,var(--primary) 14%,transparent);color:var(--primary-ink) }
.history-row.active .history-session { font-weight:600 }
.history-session { gap:7px;flex:1;min-width:0;min-height:38px;border:0;background:transparent;text-align:left;color:inherit;padding:8px;font-size:13px;line-height:1.5;cursor:pointer;border-radius:inherit }
.history-session span { overflow:hidden;text-overflow:ellipsis;white-space:nowrap }
.history-session :deep(svg) { flex:none;color:var(--primary-ink) }
.history-row>.icon-button { flex:none;width:30px;height:30px;margin-right:3px;color:var(--text-secondary);opacity:0 }
.history-row:hover>.icon-button,.history-row:focus-within>.icon-button { opacity:1 }
.history-row>.icon-button:hover { background:var(--primary-soft);color:var(--primary-ink) }
.history-checkbox { display:flex;align-items:center;padding-left:8px }
.history-empty { padding:24px 8px;color:var(--text-secondary);font-size:13px;line-height:1.8;text-align:center;overflow-wrap:anywhere }
.history-empty .text-button { display:block;margin:8px auto 0;color:var(--primary-ink) }
.history-load-status { padding:12px 8px 8px;color:var(--text-secondary);font-size:12px;text-align:center;overflow-wrap:anywhere }
.history-load-status p { display:flex;align-items:center;justify-content:center;flex-wrap:wrap;gap:7px;line-height:1.6 }
.history-load-status .text-button { color:var(--primary-ink);min-height:32px }
.bulk-actions { justify-content:space-between;gap:8px;border-top:1px solid var(--border);padding:12px 2px 0;font-size:12px;flex-shrink:0 }
.bulk-actions>span { color:var(--text-secondary) }
.bulk-actions>.button { flex-shrink:0 }
.session-menu { position:fixed;z-index:1100;width:192px;padding:5px;background:var(--surface);border:1px solid var(--border);border-radius:var(--radius-md);box-shadow:var(--shadow) }
.session-menu button { display:flex;width:100%;min-height:36px;align-items:center;gap:9px;padding:8px 10px;border:0;background:transparent;color:var(--text);font-size:13px;text-align:left;cursor:pointer;border-radius:6px }
.session-menu button:hover { background:var(--soft) }
.session-menu .danger-text,.text-danger { color:var(--danger,var(--text)) }
.share-note { line-height:1.7;color:var(--text-secondary);font-size:13px }
.share-result { display:grid;gap:10px }
.share-result input { width:100%;box-sizing:border-box }
/* 多根组件自己维护抽屉定位，父页仍提供遮罩和关闭入口。 */
@media(max-width:900px) {
  .session-sidebar { position:absolute;inset:0 auto 0 0;z-index:41;width:min(280px,85vw);height:100%;box-shadow:var(--shadow) }
}
@media(hover:none) {
  .history-row>.icon-button { opacity:1;width:36px;height:36px }
}
@media(max-height:540px) {
  .session-sidebar { padding-top:10px }
  .sidebar-head { padding-bottom:8px }
  .new-chat { margin-bottom:8px }
}
</style>
