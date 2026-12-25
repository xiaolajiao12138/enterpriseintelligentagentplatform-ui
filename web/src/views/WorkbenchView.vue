<script setup lang="ts">
// 默认模型聊天与专属应用聊天共享 SSE 观察器，离开页面只关闭观察，不取消后端运行。
import {computed, nextTick, onBeforeUnmount, ref, watch} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import Icon from '../components/Icon.vue'
import Modal from '../components/Modal.vue'
import VoicePanel from '../components/VoicePanel.vue'
import StatusBadge from '../components/StatusBadge.vue'
import EmptyState from '../components/EmptyState.vue'
import Pagination from '../components/Pagination.vue'
import SessionHistorySidebar from '../components/SessionHistorySidebar.vue'
import InteractionResponseForm from '../components/InteractionResponseForm.vue'
import SchemaInputForm from '../components/SchemaInputForm.vue'
import ChatModelPicker from '../components/ChatModelPicker.vue'
import AgentAvatar from '../components/AgentAvatar.vue'
import MarkdownContent from '../components/MarkdownContent.vue'
import ArtifactFiles from '../components/ArtifactFiles.vue'
import AssistantRunDetails from '../components/AssistantRunDetails.vue'
import RunTraceView from '../components/RunTraceView.vue'
import CreationPanel from '../components/CreationPanel.vue'
import {CreationAgent, creationInput, creationPlatformEvent} from '../lib/resourceCreation/agent'
import type {BaseEvent} from '@ag-ui/core'
import {pendingInteractions} from '../lib/interactions.mjs'
import {chatLocation, isChatModel} from '../lib/chatNavigation.mjs'
import {
  conversationArtifacts,
  conversationMessages as projectMessages,
  observedSessionRun,
  runArtifacts
} from '../lib/chatHistory.mjs'
import {api, ApiError, apiPage, clientUuid, report, stream, upload} from '../lib/api'
import {state, toast} from '../lib/state'
import type {Json, Resource, RunEvent} from '../lib/types'
import {formatDate, pretty, shortId} from '../lib/types'
import {applyRunEvent, eventTitle, primaryRunText, safePreview} from '../lib/runTrace'

const route = useRoute(), router = useRouter()
const resources = ref<Resource[]>([]), sessions = ref<Json[]>([]), runs = ref<Json[]>([])
// 历史目录按每批 20 条追加，目录请求与当前会话、正文和 SSE 相互独立。
const sessionPage = ref(0), sessionPageSize = 20, sessionTotal = ref(0), sessionQuery = ref(''), sessionsLoading = ref(false), sessionsError = ref(''), sessionsHasMore = ref(false)
const runPage = ref(1), runPageSize = ref(6), runTotal = ref(0), runsLoading = ref(false), runsError = ref(''), currentSessionRun = ref<Json>()
const quickApplications = ref<Resource[]>([]), quickTotal = ref(0), quickLoading = ref(false), quickError = ref('')
let sessionListGeneration = 0, runListGeneration = 0, quickGeneration = 0
let sessionRefreshPending = false, sessionRetryAppend = false
const session = ref<Json>(), selectedResource = ref(''), debugResource = ref<Resource>(), input = ref(''), attachments = ref<Json[]>([])
const historyMessages = ref<Json[]>([]), events = ref<RunEvent[]>([]), activeRun = ref<Json>(), lastSequence = ref(0)
const creationEvents = ref<Record<string, BaseEvent[]>>({})
const pendingStart = ref<Json>(), requestUncertain = ref(false)
const creationType = computed(() => ['AGENT','TOOL','KNOWLEDGE','SKILL','SCHEDULE'].includes(String(route.query.create)) ? String(route.query.create) : undefined)
const pendingUserMessageId = ref(''), focusedRunId = ref('')
const connected = ref(false), submitting = ref(false), uploading = ref(false), stopping = ref(false), loadingHistory = ref(false), loading = ref(false)
// 桌面默认展示历史列表，小屏通过抽屉按需展开，切换会话不重置用户的展开状态。
const historyOpen = ref(window.matchMedia('(min-width: 901px)').matches), detailsModal = ref(false), detailsOpen = ref(false), voiceOpen = ref(false)
const selectedEvent = ref<RunEvent>(), scrollElement = ref<HTMLElement>(), selectedInteractionId = ref(''), acceptedInteractionIds = ref<string[]>([])
const responding = ref(false), error = ref(''), schemaValid = ref(false), formGeneration = ref(0), resourceUnavailable = ref(false), applicationTab = ref('frequent')
// 历史轨迹按运行缓存，观察连接与历史查询使用独立控制器，关闭页面不会取消后台运行。
interface TraceEntry { run: Json; events: RunEvent[]; loaded: boolean; loading: boolean; error: string }
const conversationTab = ref<'chat' | 'trace'>('chat'), traceRunId = ref(''), voiceText = ref('')
const traceCache = ref<Record<string, TraceEntry>>({})
// 当前会话实际观察到的成果独立保留，下一轮开始后也不降级为历史轨迹重放。
const liveArtifactEvents = ref<Record<string, RunEvent[]>>({})
let traceRequest: { runId: string; controller: AbortController; promise: Promise<void> } | undefined
let traceGeneration = 0
let controller: AbortController | undefined, reconnectTimer: ReturnType<typeof setTimeout> | undefined
let disposed = false, selectionGeneration = 0, basicsLoaded = false, appliedRouteKey = ''
const seen = new Set<string>()
const scalar = (value: unknown) => typeof value === 'string' ? value : ''
const agentMode = computed(() => route.meta.chatMode === 'agent' || !!route.params.id)
const agentId = computed(() => scalar(route.params.id))
const debugging = computed(() => route.query.debug === 'true')
const models = computed<Resource[]>(() => resources.value.filter(isChatModel))
// 只校验当前精确入口，不把资源候选页是否包含该应用当作使用权限。
const usableApplication = (item?: Resource) => !!item && ['AGENT','WORKFLOW'].includes(item.type) && item.status === 'PUBLISHED' && item.publishedVersion > 0 && item.actions?.includes('USE')
const selected = computed(() => debugResource.value?.id === selectedResource.value ? debugResource.value : resources.value.find(item => item.id === selectedResource.value))
// Schema 来自发布快照公开入口；只有显式受权草稿调试才读取配置。
const inputSchema = computed<Json>(() => !agentMode.value || resourceUnavailable.value ? {} : debugging.value ? debugResource.value?.config?.inputSchema || {} : selected.value?.invocation?.inputSchema || {})
const hasInputSchema = computed(() => !!Object.keys(inputSchema.value).length)
const inputReady = computed(() => hasInputSchema.value ? schemaValid.value : !!input.value.trim())
const resourceReady = computed(() => !resourceUnavailable.value && (agentMode.value
  ? !!selected.value && ['AGENT','WORKFLOW'].includes(selected.value.type) && selected.value.id === agentId.value && (debugging.value || usableApplication(selected.value))
  : isChatModel(selected.value)))
const assistantName = computed(() => agentMode.value ? selected.value?.name || '应用助手' : selected.value?.name || '智能助手')
const emptyConversation = computed(() => !historyMessages.value.length && !activeRun.value && !loadingHistory.value)
const greeting = computed(() => { const hour = new Date().getHours(); return hour < 6 ? '夜深了' : hour < 12 ? '上午好' : hour < 18 ? '下午好' : '晚上好' })
const today = new Date().toLocaleDateString('zh-CN', { year:'numeric', month:'long', day:'numeric', weekday:'long' })
const historyScope = computed(() => agentMode.value ? agentId.value : 'MODEL')
const terminal = (status?: string) => ['COMPLETED','SUCCEEDED','FAILED','CANCELLED','INTERRUPTED'].includes(status || '')
const running = computed(() => !!activeRun.value && !terminal(activeRun.value.status))
const historyRunStatus = computed(() => activeRun.value?.status || currentSessionRun.value?.status)
const runText = computed(() => primaryRunText(activeRun.value, events.value, selectedResource.value))
const conversationMessages = computed<Json[]>(() => projectMessages(historyMessages.value,activeRun.value,runText.value))
const waitingInteractions = computed<Json[]>(() => pendingInteractions(events.value,acceptedInteractionIds.value))
const currentInteraction = computed(() => waitingInteractions.value.find(item => item.interactionId === selectedInteractionId.value) || waitingInteractions.value[0])
// 详情汇总当前会话全部轮次，正文仍使用每轮投影；只消费已加载数据，不预载轨迹。
const artifacts = computed(() => conversationArtifacts(conversationMessages.value,Object.values(traceCache.value).flatMap(entry => entry.events),Object.values(liveArtifactEvents.value).flat()))
const latestAssistant = computed(() => runText.value || [...historyMessages.value].reverse().find(item => item.role?.toLowerCase() === 'assistant')?.content || '')
const steps = computed(() => events.value.filter(item => !['message.delta','heartbeat'].includes(item.type)))
const displayedTraceId = computed(() => traceRunId.value || focusedRunId.value || activeRun.value?.id || [...historyMessages.value].reverse().find(item => item.runId)?.runId || currentSessionRun.value?.id || '')
const displayedTraceRun = computed(() => runForId(displayedTraceId.value))
const displayedTraceEvents = computed(() => eventsForId(displayedTraceId.value))
const displayedTraceEntry = computed(() => traceCache.value[displayedTraceId.value])
const routeKey = () => JSON.stringify([route.path,route.query.session,route.query.run,route.query.resource,route.query.model,route.query.debug,route.query.create])
const isCurrent = (generation: number) => !disposed && generation === selectionGeneration

function resetObserver() {
  controller?.abort(); controller = undefined; clearTimeout(reconnectTimer); reconnectTimer = undefined
  connected.value = false; events.value = []; activeRun.value = undefined; lastSequence.value = 0
  seen.clear(); acceptedInteractionIds.value = []; selectedInteractionId.value = ''
}
function clearConversation() {
  creationEvents.value = {}; pendingStart.value = undefined; requestUncertain.value = false
  abortTraceRequest(); traceCache.value = {}; liveArtifactEvents.value = {}; traceRunId.value = ''; conversationTab.value = 'chat'; voiceText.value = ''
  resetObserver(); session.value = undefined; currentSessionRun.value = undefined; historyMessages.value = []; attachments.value = []; input.value = ''
  pendingUserMessageId.value = ''; focusedRunId.value = ''
  submitting.value = false; uploading.value = false; stopping.value = false; responding.value = false; loadingHistory.value = false
  // 同一应用新建会话也要重建表单，required 和默认值由新表单的 valid 事件确认。
  formGeneration.value++; schemaValid.value = false; resourceUnavailable.value = false
  error.value = ''; detailsOpen.value = false; detailsModal.value = false; selectedEvent.value = undefined; voiceOpen.value = false
}
// 自身更新会话 query 不应重新挂载观察器；外部导航仍通过 watch 进入新选择代次。
async function replaceLocation(location: { path: string; query: Record<string,string> }) {
  if (location.path === route.path) appliedRouteKey = JSON.stringify([location.path,location.query.session,location.query.run,location.query.resource,location.query.model,location.query.debug,location.query.create])
  await router.replace(location)
}
async function resourceById(id: string, generation: number) {
  const known = resources.value.find(item => item.id === id)
  if (known) return known
  const resource = await api<Resource>(`/resources/${encodeURIComponent(id)}`)
  if (!isCurrent(generation)) return undefined
  resources.value = [...resources.value,resource]
  return resource
}
async function loadBasics(generation: number) {
  // 初始只获取一个可用默认模型；模型菜单、应用摘要与历史各自按需查询。
  const result = agentMode.value ? undefined : await apiPage<Resource>('/resources', { action:'USE',type:'MODEL',status:'PUBLISHED',capability:'CHAT,VISION',page:1,pageSize:1 })
  if (!isCurrent(generation)) return
  resources.value = result?.items || []; basicsLoaded = true
}

/** 追加只读下一批；元数据刷新重取已加载范围，全部成功后原位更新目录。 */
async function loadSessionPage(append = false): Promise<void> {
  if (disposed) return
  if (sessionsLoading.value) { if (!append) sessionRefreshPending = true; return }
  if (append && (!historyOpen.value || !sessionsHasMore.value || sessionsError.value)) return
  const generation = ++sessionListGeneration, query = sessionQuery.value.trim(), kind = agentMode.value ? undefined : 'MODEL', resourceId = agentMode.value ? agentId.value : undefined
  const items = new Map<string, Json>((append ? sessions.value : []).map(item => [String(item.id),item]))
  let lastPage = append ? sessionPage.value + 1 : Math.max(1,sessionPage.value)
  let loadedPage = 0, total = 0, totalPages = 0, lastBatchCount = 0
  sessionRetryAppend = append
  sessionsLoading.value = true; sessionsError.value = ''
  try {
    for (let page = append ? lastPage : 1; page <= lastPage; page++) {
      const result = await apiPage<Json>('/sessions', { page,pageSize:sessionPageSize,q:query || undefined,kind,resourceId })
      if (disposed || generation !== sessionListGeneration) return
      for (const item of result.items) items.set(String(item.id),item)
      loadedPage = result.page; total = result.total; totalPages = result.totalPages; lastBatchCount = result.items.length
      lastPage = Math.min(lastPage,Math.max(1,totalPages))
      if (!lastBatchCount) break
    }
    sessions.value = [...items.values()]; sessionTotal.value = total; sessionPage.value = loadedPage
    sessionsHasMore.value = lastBatchCount > 0 && loadedPage < totalPages && loadedPage * sessionPageSize < total
  } catch (cause) {
    // 包括追加和刷新失败在内，保留已加载项与成功页游标，重试仍请求同一范围。
    if (!disposed && generation === sessionListGeneration) { sessionsError.value = (cause as Error).message; report(cause) }
  } finally {
    if (!disposed && generation === sessionListGeneration) {
      sessionsLoading.value = false
      if (sessionRefreshPending) { sessionRefreshPending = false; void loadSessionPage() }
    }
  }
}

/** 搜索和入口切换废弃旧代次，从首批重新加载；不修改当前会话或观察器。 */
function resetSessionList() {
  sessionListGeneration++; sessionRefreshPending = false; sessionRetryAppend = false
  sessions.value = []; sessionPage.value = 0; sessionTotal.value = 0; sessionsHasMore.value = false; sessionsError.value = ''; sessionsLoading.value = false
  void loadSessionPage()
}
function changeSessionQuery(value: string) { if (sessionQuery.value === value) return; sessionQuery.value = value; resetSessionList() }
function loadMoreSessions() { void loadSessionPage(true) }
function retrySessions() { if (sessionsLoading.value) return; sessionsError.value = ''; void loadSessionPage(sessionRetryAppend) }

/** 右侧运行列表也由数据库分页；默认工作台使用 MODEL，专属页使用精确资源。 */
async function loadRunPage(): Promise<void> {
  const generation = ++runListGeneration
  runsLoading.value = true; runsError.value = ''
  try {
    const result = await apiPage<Json>('/runs', { page:runPage.value,pageSize:runPageSize.value,kind:agentMode.value ? undefined : 'MODEL',resourceId:agentMode.value ? agentId.value : undefined })
    if (disposed || generation !== runListGeneration) return
    const lastPage = Math.max(1,result.totalPages)
    if (result.page > lastPage) { runPage.value = lastPage; await loadRunPage(); return }
    runs.value = result.items; runTotal.value = result.total; runPage.value = result.page; runPageSize.value = result.pageSize
  } catch (cause) {
    if (!disposed && generation === runListGeneration) { runs.value = []; runsError.value = (cause as Error).message; report(cause) }
  } finally { if (!disposed && generation === runListGeneration) runsLoading.value = false }
}

/** 两处运行入口共享同一页，分页只更新目录，不触发路由恢复。 */
function changeRunPage(value: number) { runPage.value = value; void loadRunPage() }
function changeRunPageSize(value: number) { runPageSize.value = value; runPage.value = 1; void loadRunPage() }

/** 欢迎区只查询四项摘要；最近使用来自有界运行页，不伪称全历史使用频次。 */
async function loadQuickApplications(): Promise<void> {
  const generation = ++quickGeneration, tab = applicationTab.value
  quickApplications.value = []; quickTotal.value = 0; quickError.value = ''; quickLoading.value = !agentMode.value
  if (agentMode.value) return
  try {
    let ids: string[] | undefined
    if (tab === 'frequent') {
      const pages = await Promise.all(['AGENT','WORKFLOW'].map(kind => apiPage<Json>('/runs', { page:1,pageSize:4,kind })))
      if (disposed || generation !== quickGeneration) return
      ids = []
      const recent = pages.flatMap(page => page.items).sort((a,b) => String(b.acceptedAt || b.createdAt || '').localeCompare(String(a.acceptedAt || a.createdAt || '')) || String(b.id).localeCompare(String(a.id)))
      for (const run of recent) { if (run.resourceId && !ids.includes(run.resourceId)) ids.push(run.resourceId); if (ids.length === 4) break }
      if (!ids.length) return
    }
    const result = await apiPage<Resource>('/resources', { action:'USE',status:'PUBLISHED',page:1,pageSize:4,type:tab === 'frequent' ? undefined : tab === 'agents' ? 'AGENT' : 'WORKFLOW',ids:ids?.join(',') })
    if (disposed || generation !== quickGeneration) return
    quickApplications.value = ids ? ids.map(id => result.items.find(item => item.id === id)).filter((item): item is Resource => !!item) : result.items
    quickTotal.value = result.total
  } catch (cause) { if (!disposed && generation === quickGeneration) { quickError.value = (cause as Error).message; report(cause) } }
  finally { if (!disposed && generation === quickGeneration) quickLoading.value = false }
}
async function enterRoute(force = false) {
  const key = routeKey()
  if (!force && key === appliedRouteKey) return
  appliedRouteKey = key
  const generation = ++selectionGeneration, previousModel = selectedResource.value
  clearConversation(); debugResource.value = undefined; loading.value = true
  try {
    const requestedSession = scalar(route.query.session), requestedRun = scalar(route.query.run)
    const requestedTrace = scalar(route.query.trace)
    // 离开运行只停止观察，恢复历史必须查询服务端，不能用旧缓存把仍运行的 R2 当作已完成的 R1。
    if (!basicsLoaded || force || requestedSession || requestedRun) await loadBasics(generation)
    if (!isCurrent(generation)) return
    let snapshot: Json | undefined, targetSession: Json | undefined, requestedSnapshot: Json | undefined
    if (requestedRun) requestedSnapshot = await api<Json>(`/runs/${encodeURIComponent(requestedRun)}`)
    snapshot = requestedSnapshot
    if (!isCurrent(generation)) return
    if (requestedSession || snapshot?.sessionId) {
      const id = requestedSession || snapshot!.sessionId
      // 精确读取页外会话及其最近运行，历史列表当前页不参与恢复判断。
      const [detail, recent] = await Promise.all([
        api<Json>(`/sessions/${encodeURIComponent(id)}`),
        apiPage<Json>('/runs', { sessionId:id,page:1,pageSize:1 }),
      ])
      if (!isCurrent(generation)) return
      targetSession = detail
      snapshot = recent?.items[0] || requestedSnapshot
      currentSessionRun.value = snapshot
      // 旧运行仅提供定位与轨迹摘要，不能占用正在执行新轮的停止/人工输入通道。
      if (requestedSnapshot && requestedSnapshot.sessionId === id) {
        focusedRunId.value = requestedSnapshot.id
        traceCache.value[requestedSnapshot.id] = { run:requestedSnapshot,events:[],loaded:false,loading:false,error:'' }
      }
    }
    // 历史入口优先于旧 resource query，模型的会话 agentId 不能被误判成专属 Agent。
    const targetId = snapshot?.resourceId || targetSession?.resourceId || targetSession?.agentId || scalar(route.query.resource) || (agentMode.value ? agentId.value : scalar(route.query.model))
    // 旧会话保留原入口 ID；资源不可达时不能自动选中另一个模型继续发送。
    selectedResource.value = targetId || ''
    let target: Resource | undefined
    try {
      target = targetId ? await resourceById(targetId,generation) : undefined
      if (!isCurrent(generation)) return
      if (debugging.value && target) {
        const detail = await api<Resource>(`/resources/${encodeURIComponent(target.id)}`)
        if (!isCurrent(generation)) return
        debugResource.value = detail
      }
    } catch (cause) {
      if (!isCurrent(generation)) return
      if (!targetSession) throw cause
      // 本人历史按会话权限读取，资源撤权、删除或元信息故障只禁用后续发送。
      target = undefined; resourceUnavailable.value = true
      error.value = `资源不可用，历史会话仍可查看，当前会话无法发送新任务。${(cause as Error).message}`
    }
    if (!isCurrent(generation)) return
    if (target && !['MODEL','AGENT','WORKFLOW'].includes(target.type)) throw new Error('该资源不支持聊天，请从资源中心选择模型、智能体或流程。')
    if (target) {
      const canonical = chatLocation(target,{ session:requestedSession,run:requestedSession ? undefined : requestedRun,debug:debugging.value })
      if (requestedTrace) canonical.query.trace = requestedTrace
      if (canonical.path !== route.path || route.query.resource) {
        const crossing = canonical.path !== route.path
        await replaceLocation(canonical)
        // 跨路径导航由新页面恢复，旧页面不再写入或发起观察。
        if (crossing || !isCurrent(generation)) return
      }
      selectedResource.value = target.id
    } else if (targetSession && targetId) {
      resourceUnavailable.value = true
      error.value ||= '资源不可用，历史会话仍可查看，当前会话无法发送新任务。'
    } else {
      // 尚未绑定入口且没有运行的本人空会话沿用默认模型，允许用户正常选择入口。
      selectedResource.value = agentMode.value ? agentId.value : models.value.find(item => item.id === previousModel)?.id || models.value[0]?.id || ''
    }
    if (!isCurrent(generation)) return
    if (targetSession) {
      loadingHistory.value = true
      const messages = await api<Json[]>(`/sessions/${encodeURIComponent(targetSession.id)}/messages`)
      if (!isCurrent(generation)) return
      session.value = targetSession
      historyMessages.value = messages
      const observed = observedSessionRun(messages)
      if (observed) snapshot = snapshot?.id === observed.id ? snapshot : await api<Json>(`/runs/${encodeURIComponent(observed.id)}`)
      else snapshot = undefined
    }
    if (!isCurrent(generation)) return
    if (snapshot && !terminal(snapshot.status)) { activeRun.value = snapshot; void observe(snapshot.id,generation) }
    if (targetSession) {
      // 只恢复属于当前会话的轨迹。对话页只补读所定位或最近的一轮。
      if (requestedTrace && (requestedTrace === focusedRunId.value || requestedTrace === currentSessionRun.value?.id
          || historyMessages.value.some(message => message.runId === requestedTrace))) {
        traceRunId.value = requestedTrace
        conversationTab.value = 'trace'
      }
      void loadTrace(displayedTraceId.value)
    }
    if (targetId && !resourceReady.value && !error.value) error.value = agentMode.value ? '此应用尚未发布、已停用或未授予使用权限。可查看已有会话，暂时无法发送新任务。' : '此模型不是可用的 CHAT/VISION 模型，或已停用。请选择可用模型后继续。'
  } catch (cause) { if (isCurrent(generation)) { error.value = (cause as Error).message; report(cause) } }
  finally { if (isCurrent(generation)) { loading.value = false; loadingHistory.value = false; if (focusedRunId.value) void scrollToRun(focusedRunId.value,generation); else void scrollToBottom(generation) } }
}
// 只有聊天入口改变才重置列表筛选；会话 query 和历史翻页不互相驱动。
watch(historyScope,() => { sessionQuery.value = ''; resetSessionList(); runPage.value = 1; void loadRunPage() },{ immediate:true })
watch([applicationTab,agentMode],() => void loadQuickApplications(),{ immediate:true })
watch(routeKey,() => void enterRoute(),{ immediate:true })
onBeforeUnmount(() => { disposed = true; selectionGeneration++; sessionListGeneration++; runListGeneration++; quickGeneration++; controller?.abort(); abortTraceRequest(); clearTimeout(reconnectTimer) })
function toggleDetails() { if (window.matchMedia('(max-width: 1050px)').matches) detailsModal.value = !detailsModal.value; else detailsOpen.value = !detailsOpen.value }
function newSession() {
  if (window.matchMedia('(max-width: 900px)').matches) historyOpen.value = false
  if (!basicsLoaded) { void enterRoute(true); return }
  ++selectionGeneration; clearConversation(); loading.value = false
  selectedResource.value = agentMode.value ? agentId.value : models.value.find(item => item.id === selectedResource.value)?.id || models.value[0]?.id || ''
  const target = selected.value
  void replaceLocation(target ? chatLocation(target,{ debug:agentMode.value && debugging.value }) : { path:agentMode.value ? route.path : '/workbench',query:debugging.value ? { debug:'true' } : {} })
}
function selectApplication(item: Resource) { void router.push(chatLocation(item)) }
function selectModel(id: string) {
  if (resourceUnavailable.value && session.value) return
  selectedResource.value = id; error.value = ''
  if (!session.value) { const model = models.value.find(item => item.id === id); if (model) void replaceLocation(chatLocation(model)) }
}
/** 模型选择器传回已授权公开元信息，选中页外模型无需重新全量加载目录。 */
function selectChatModel(model: Resource) {
  resources.value = [...resources.value.filter(item => item.id !== model.id),model]
  selectModel(model.id)
}
function selectSession(item: Json) { if (window.matchMedia('(max-width: 900px)').matches) historyOpen.value = false; void router.push({ path:route.path,query:{ session:item.id,...(debugging.value ? { debug:'true' } : {}) } }) }
function selectRun(item: Json) {
  if (item.sessionId === session.value?.id) {
    // 同会话定位不重建观察器，正在执行的轮次继续接收 SSE。
    focusedRunId.value = item.id; conversationTab.value = 'chat'; void scrollToRun(item.id)
    void replaceLocation({ path:route.path,query:{ session:session.value!.id,run:item.id,...(debugging.value ? { debug:'true' } : {}) } })
  } else void router.push({ path:route.path,query:{ run:item.id } })
}
/** 批量操作只移除后端已确认删除的会话，删除当前项时回到新对话。 */
function sessionsDeleted(ids: string[]) {
  sessions.value = sessions.value.filter(item => !ids.includes(item.id))
  if (session.value && ids.includes(session.value.id)) newSession()
  void refreshLists()
}
async function scrollToBottom(generation = selectionGeneration) { await nextTick(); if (isCurrent(generation) && scrollElement.value) scrollElement.value.scrollTop = scrollElement.value.scrollHeight }
/** 只滚动到原轮 DOM，不过滤消息或将旧回答移到末尾。 */
async function scrollToRun(id: string,generation = selectionGeneration) {
  await nextTick()
  if (!isCurrent(generation)) return
  const element = [...(scrollElement.value?.querySelectorAll<HTMLElement>('[data-run-id]') || [])].find(item => item.dataset.runId === id && item.classList.contains('assistant'))
  element?.scrollIntoView({ block:'center',behavior:'smooth' })
}
function consume(event: RunEvent) {
  const key = event.eventId || `${event.runId}:${event.sequence}`
  if (seen.has(key)) return
  seen.add(key); events.value.push(event); lastSequence.value = Math.max(lastSequence.value,event.sequence || 0)
  if (event.type === 'artifact.ready') (liveArtifactEvents.value[event.runId] ||= []).push(event)
  if (!activeRun.value) activeRun.value = { id:event.runId,sessionId:event.sessionId,resourceId:selectedResource.value,status:'RUNNING' }
  if (pendingUserMessageId.value) {
    const message = historyMessages.value.find(item => item.id === pendingUserMessageId.value)
    if (message) message.runId = event.runId
    pendingUserMessageId.value = ''
  }
  activeRun.value = applyRunEvent(activeRun.value,event)
  if (event.type === 'run.accepted') { pendingStart.value = undefined; requestUncertain.value = false; if (event.payload?.executionMode) activeRun.value.executionMode = event.payload.executionMode }
  if (activeRun.value.executionMode === 'ASSISTED_CREATION' && event.payload?.result) activeRun.value.result = event.payload.result
  if (event.type === 'run.failed') toast(event.payload?.message || event.payload?.error?.message || event.payload?.reason || '运行失败，请查看执行详情','error')
  if (terminal(activeRun.value.status)) { stopping.value = false; connected.value = false; void refreshLists() }
  if (!focusedRunId.value) void scrollToBottom()
}
function consumeCreation(event: BaseEvent, apply: (event: RunEvent) => void) {
  const projected = creationPlatformEvent(event), items = creationEvents.value[projected.runId] ||= []
  if (!items.some(item => (item as any).metadata?.sequence === projected.sequence)) items.push(event)
  apply(projected)
}
async function creationStream(path: string, method: string, body: unknown, signal: AbortSignal, apply: (event: RunEvent) => void, run?: Json, previous: BaseEvent[] = []) {
  const agent = new CreationAgent(session.value?.id || run?.sessionId || '', path, method, body, signal, previous)
  await agent.runAgent({ runId: (body as Json)?.runId || clientUuid(), tools: [], context: [] }, { onEvent: ({ event }) => consumeCreation(event, apply) })
}
async function recoverStart() {
  const request = pendingStart.value
  if (!request || submitting.value) return
  const generation = selectionGeneration; submitting.value = true
  try {
    const accepted = await api<Json>(`/sessions/${encodeURIComponent(request.sessionId)}/requests/${encodeURIComponent(request.key)}`)
    if (!isCurrent(generation)) return
    if (accepted.accepted) { activeRun.value = await api<Json>(`/runs/${encodeURIComponent(accepted.businessRunId)}`); pendingStart.value = undefined; requestUncertain.value = false; void observe(accepted.businessRunId, generation) }
    else {
      controller?.abort(); controller = new AbortController(); const current = controller
      if (request.mode === 'ASSISTED_CREATION') await creationStream(request.path, 'POST', request.body, current.signal, event => { if (isCurrent(generation)) consume(event) })
      else await stream(request.path, 'POST', request.body, event => { if (isCurrent(generation)) consume(event) }, current.signal)
    }
  } catch (cause) { if (isCurrent(generation)) report(cause) } finally { if (isCurrent(generation)) { submitting.value = false; if (activeRun.value && !terminal(activeRun.value.status)) void observe(activeRun.value.id, generation) } }
}
async function continued(runId: string) {
  const generation = selectionGeneration
  if (activeRun.value) { traceCache.value[activeRun.value.id] = { run: { ...activeRun.value }, events: [...events.value], loaded: true, loading: false, error: '' }; historyMessages.value = projectMessages(historyMessages.value, activeRun.value, runText.value) }
  const next = await api<Json>(`/runs/${encodeURIComponent(runId)}`)
  if (!isCurrent(generation) || next.sessionId !== session.value?.id || agentMode.value) return
  resetObserver(); activeRun.value = next; void observe(runId, generation)
}
async function refreshLists() {
  // 元数据操作和运行终态只刷新目录页，保留输入、历史正文、轨迹缓存与 SSE 连接。
  await Promise.all([loadSessionPage(),loadRunPage(),loadQuickApplications()])
}
async function observe(runId: string,generation = selectionGeneration) {
  if (!isCurrent(generation)) return
  controller?.abort(); clearTimeout(reconnectTimer); controller = new AbortController()
  const current = controller; connected.value = true
  try {
    const apply = (event: RunEvent) => { if (isCurrent(generation) && controller === current && activeRun.value?.id === runId) consume(event) }
    if (activeRun.value?.executionMode === 'ASSISTED_CREATION') await creationStream(`/ag-ui/runs/${encodeURIComponent(runId)}/events?after=${lastSequence.value}`, 'GET', undefined, current.signal, apply, activeRun.value, creationEvents.value[runId] || [])
    else await stream(`/runs/${encodeURIComponent(runId)}/events?after=${lastSequence.value}`,'GET',undefined,apply,current.signal)
  }
  catch (cause) { if (isCurrent(generation) && controller === current && (cause as Error).name !== 'AbortError') { connected.value = false; toast('观察连接中断，正在按游标重连…','info') } }
  finally { if (isCurrent(generation) && controller === current) { connected.value = false; if (activeRun.value?.id === runId && running.value && !current.signal.aborted) reconnectTimer = setTimeout(() => void observe(runId,generation),2500) } }
}
async function submit() {
  if (requestUncertain.value || loading.value || submitting.value || running.value || uploading.value || !inputReady.value || !resourceReady.value) return
  const generation = selectionGeneration, resourceId = selectedResource.value, structured = hasInputSchema.value
  const content = structured ? input.value : input.value.trim(), files = [...attachments.value], debug = debugging.value
  let targetSession = session.value
  submitting.value = true
  try {
    if (!targetSession) {
      const created = await api<Json>('/sessions','POST',{ title:content.slice(0,45),agentId:resourceId })
      if (!isCurrent(generation)) return
      targetSession = created; session.value = created
      // 固定当前入口与选择代次，迟到的建会话响应不能改投另一个应用。
      const location = chatLocation(selected.value!,{ session:created.id,debug }); if (creationType.value) location.query.create = creationType.value
      await replaceLocation(location)
    }
    if (!isCurrent(generation)) return
    if (activeRun.value) {
      // 下一轮开始前保存当前轮真实事件与运行元信息，历史正文仍只保存最终主 Agent 回答。
      traceCache.value[activeRun.value.id] = { run:{ ...activeRun.value },events:[...events.value],loaded:true,loading:false,error:'' }
      historyMessages.value = projectMessages(historyMessages.value,activeRun.value,runText.value)
    }
    conversationTab.value = 'chat'; traceRunId.value = ''; focusedRunId.value = ''
    resetObserver(); pendingUserMessageId.value = clientUuid(); historyMessages.value.push({ id:pendingUserMessageId.value,role:'user',content,attachments:files })
    if (!structured) input.value = ''
    attachments.value = []; controller = new AbortController()
    const current = controller; connected.value = true
    const key = clientUuid(), mode = agentMode.value ? 'STANDARD' : 'ASSISTED_CREATION'
    const path = mode === 'ASSISTED_CREATION' ? `/ag-ui/sessions/${encodeURIComponent(targetSession!.id)}/runs` : `/sessions/${encodeURIComponent(targetSession!.id)}/runs`
    const body = mode === 'ASSISTED_CREATION' ? creationInput(targetSession!.id, key, resourceId, content, files.map(item => item.id), creationType.value) : { resourceId, input: content, attachmentIds: files.map(item => item.id), clientRequestId: key, debug }
    pendingStart.value = { sessionId: targetSession!.id, key, mode, path, body }
    try {
      const apply = (event: RunEvent) => { if (isCurrent(generation) && controller === current) consume(event) }
      if (mode === 'ASSISTED_CREATION') await creationStream(path, 'POST', body, current.signal, apply)
      else await stream(path, 'POST', body, apply, current.signal)
    }
    finally { if (isCurrent(generation) && controller === current) { connected.value = false; if (running.value && !current.signal.aborted && activeRun.value?.id) void observe(activeRun.value.id,generation) } }
  } catch (cause) { if (isCurrent(generation)) { error.value = (cause as Error).message; requestUncertain.value = !!pendingStart.value && !(cause instanceof ApiError && cause.status < 500); if (!requestUncertain.value && !activeRun.value) { input.value = content; attachments.value = files; pendingStart.value = undefined } report(cause) } }
  finally { if (isCurrent(generation)) { submitting.value = false; void refreshLists() } }
}
async function stopRun() {
  if (!activeRun.value) return
  const generation = selectionGeneration, runId = activeRun.value.id; stopping.value = true
  try { await api(`/runs/${encodeURIComponent(runId)}/cancel`,'POST'); if (isCurrent(generation)) toast('停止请求已提交，等待真实终态','info') }
  catch (cause) { if (isCurrent(generation)) { stopping.value = false; report(cause) } }
}
async function addFiles(event: Event) {
  const field = event.target as HTMLInputElement, files = [...(field.files || [])], generation = selectionGeneration
  field.value = ''; uploading.value = true
  try { for (const file of files) { const uploaded = await upload(file); if (!isCurrent(generation)) return; attachments.value.push(uploaded) } }
  catch (cause) { if (isCurrent(generation)) report(cause) }
  finally { if (isCurrent(generation)) uploading.value = false }
}
async function respond(response: unknown) {
  const interactionId = currentInteraction.value?.interactionId
  if (!interactionId || !activeRun.value || responding.value) return
  const generation = selectionGeneration, runId = activeRun.value.id; responding.value = true
  try {
    await api(`/interactions/${encodeURIComponent(interactionId)}/responses`,'POST',{ response,clientRequestId:clientUuid() })
    if (!isCurrent(generation) || activeRun.value?.id !== runId) return
    acceptedInteractionIds.value = [...acceptedInteractionIds.value,interactionId]; toast('本项补充信息已提交')
    activeRun.value.status = waitingInteractions.value.length ? 'WAITING_INPUT' : 'RUNNING'
    if (!connected.value) void observe(runId,generation)
  } catch (cause) { if (isCurrent(generation)) report(cause) }
  finally { if (isCurrent(generation)) responding.value = false }
}
function useExample(text: string) { if (!hasInputSchema.value) input.value = text }
function messageText(message: Json) { return typeof message.content === 'string' ? message.content : pretty(message.content || message.text || message) }

/** 成果使用消息携带的授权引用及当前轮事件，不为恢复卡片预载完整轨迹。 */
function artifactsForRun(runId?: string): Json[] { return runArtifacts(historyMessages.value,runId,traceCache.value[runId || '']?.events || [],liveArtifactEvents.value[runId || ''] || []) }

/** 已加载的历史运行复用缓存和列表元信息，消息渲染不发起 N+1 请求。 */
function runForId(runId?: string): Json | undefined {
  if (!runId) return undefined
  return activeRun.value?.id === runId ? activeRun.value : traceCache.value[runId]?.run || historyMessages.value.find(message => message.runId === runId && message.run)?.run || (currentSessionRun.value?.id === runId ? currentSessionRun.value : undefined) || runs.value.find(run => run.id === runId) || { id:runId }
}
function eventsForId(runId?: string): RunEvent[] { return !runId ? [] : activeRun.value?.id === runId ? events.value : traceCache.value[runId]?.events || [] }
function traceLoaded(runId?: string): boolean { return !!runId && (activeRun.value?.id === runId || !!traceCache.value[runId]?.loaded) }

/** 只中断历史查询连接；运行取消仍由用户原有的停止按钮显式提交。 */
function abortTraceRequest() {
  traceGeneration++
  if (traceRequest) {
    traceRequest.controller.abort()
    const entry = traceCache.value[traceRequest.runId]
    if (entry) entry.loading = false
    traceRequest = undefined
  }
}

/** 一个运行只保留一个在途请求和一份缓存；切换会话或运行后迟到事件失效。 */
async function loadTrace(runId?: string, force = false): Promise<void> {
  if (!runId || disposed) return
  if (activeRun.value?.id === runId) {
    if (force && !connected.value) void observe(runId)
    return
  }
  if (traceRequest?.runId === runId) return traceRequest.promise
  if (!force && traceCache.value[runId]?.loaded) return
  abortTraceRequest()
  const generation = selectionGeneration, requestGeneration = traceGeneration, queryController = new AbortController()
  const entry: TraceEntry = { run:runForId(runId) || { id:runId },events:[],loaded:false,loading:true,error:'' }
  traceCache.value[runId] = entry
  // 使用响应式缓存对象接收增量，不能继续修改放入 ref 前的非响应式原对象。
  const currentEntry = traceCache.value[runId]!
  const current = () => isCurrent(generation) && requestGeneration === traceGeneration && !queryController.signal.aborted
  const promise = (async () => {
    try {
      // 快照请求也可被 AbortController 中断，和当前运行观察器互不干扰。
      const response = await fetch(`/api/runs/${encodeURIComponent(runId)}`, { credentials:'same-origin',signal:queryController.signal })
      if (!response.ok) {
        const body = await response.json().catch(() => ({}))
        throw new Error(body.message || `轨迹查询失败（${response.status}）`)
      }
      const snapshot = await response.json()
      if (!current()) return
      currentEntry.run = snapshot
      const received = new Set<string>()
      const apply = (event: RunEvent) => {
        if (!current() || event.runId !== runId) return
        const key = event.eventId || `${event.runId}:${event.sequence}`
        if (received.has(key)) return
        received.add(key); currentEntry.events.push(event); currentEntry.run = applyRunEvent(currentEntry.run,event)
      }
      if (snapshot.executionMode === 'ASSISTED_CREATION') await creationStream(`/ag-ui/runs/${encodeURIComponent(runId)}/events?after=0`, 'GET', undefined, queryController.signal, apply, snapshot)
      else await stream(`/runs/${encodeURIComponent(runId)}/events?after=0`, 'GET', undefined, apply, queryController.signal)
      if (current()) currentEntry.loaded = true
    } catch (cause) {
      if (current() && (cause as Error).name !== 'AbortError') currentEntry.error = (cause as Error).message || '轨迹读取失败，请重试。'
    } finally {
      if (current()) { currentEntry.loading = false; traceRequest = undefined }
    }
  })()
  traceRequest = { runId,controller:queryController,promise }
  return promise
}

function openChat() {
  conversationTab.value = 'chat'
  if (route.query.trace) void router.replace({query: {...route.query, trace: undefined}})
}

/** 将打开的轨迹记在地址栏中，刷新后按同一运行读取。 */
function openTrace(runId?: string) {
  traceRunId.value = runId || displayedTraceId.value
  conversationTab.value = 'trace'
  if (traceRunId.value && route.query.trace !== traceRunId.value) {
    void router.replace({query: {...route.query, trace: traceRunId.value}})
  }
  void loadTrace(traceRunId.value)
}

/** 朗读只取当前点击回答正文，不包含思考、工具或统计。 */
function speakAnswer(content: string) { voiceText.value = content; voiceOpen.value = true }
</script>

<template>
  <div class="workbench chat-workspace" :class="{ 'agent-workspace':agentMode, 'has-details':detailsOpen, 'is-empty':emptyConversation }" :data-chat-mode="agentMode ? 'agent' : 'default'">
    <button v-if="historyOpen" class="history-backdrop" aria-label="关闭会话历史遮罩" @click="historyOpen = false"></button>
    <div v-show="historyOpen" class="history-panel-host"><SessionHistorySidebar :open="historyOpen" :sessions="sessions" :current-session-id="session?.id" :loading="sessionsLoading" :has-more="sessionsHasMore" :total="sessionTotal" :query="sessionQuery" :scope-key="historyScope" :error="sessionsError" @update:query="changeSessionQuery" @load-more="loadMoreSessions" @retry="retrySessions" @select="selectSession" @new="newSession" @close="historyOpen = false" @changed="refreshLists" @deleted="sessionsDeleted" /></div>
    <section class="conversation">
      <header class="conversation-toolbar chat-toolbar">
        <div class="chat-identity">
          <button class="icon-button history-toggle" :title="historyOpen ? '收起会话历史' : '展开会话历史'" :aria-label="historyOpen ? '收起会话历史' : '展开会话历史'" :aria-expanded="historyOpen" @click="historyOpen = !historyOpen"><Icon :name="historyOpen ? 'PanelLeftClose' : 'PanelLeftOpen'" /></button>
          <button v-if="agentMode" class="icon-button back-button" aria-label="返回默认聊天" title="返回默认聊天" @click="router.push('/workbench')"><Icon name="ArrowRight" /></button>
          <span class="chat-avatar" :class="{ small:!agentMode }"><AgentAvatar v-if="agentMode" :resource="selected" :size="22" /><Icon v-else name="MessageSquareText" :size="18" /></span>
          <div><strong>{{ agentMode ? selected?.name || '专属应用会话' : '默认聊天' }}</strong>
            <p v-if="agentMode">{{ selected?.description || '在专属会话中与应用协作' }}</p></div>
          <span v-if="debugging" class="badge">草稿调试</span>
        </div>
        <div class="button-row chat-toolbar-actions"><span v-if="running" class="connection-state" :class="{ offline:!connected }"><span></span>{{ connected ? '实时连接' : '恢复连接中' }}</span><button class="icon-button" title="开启新对话" aria-label="开启新对话" @click="newSession"><Icon name="SquarePen" /></button><button class="icon-button" title="执行详情" aria-label="执行详情" :aria-expanded="detailsOpen || detailsModal" @click="toggleDetails"><Icon name="PanelRight" /></button></div>
      </header>
      <nav aria-label="对话视图" class="conversation-tabs">
        <button :aria-pressed="conversationTab === 'chat'" :class="{ active:conversationTab === 'chat' }" type="button"
                @click="openChat">
          <Icon :size="15" name="MessageSquareText"/>
          对话
        </button>
        <button :aria-pressed="conversationTab === 'trace'" :class="{ active:conversationTab === 'trace' }"
                type="button" @click="openTrace()">
          <Icon :size="15" name="Activity"/>
          轨迹<span v-if="events.length && displayedTraceId === activeRun?.id">{{ events.length }}</span></button>
      </nav>
      <RunTraceView v-if="conversationTab === 'trace'" :run="displayedTraceRun" :events="displayedTraceEvents" :loading="!!displayedTraceEntry?.loading" :error="displayedTraceEntry?.error || ''" :loaded="traceLoaded(displayedTraceId)" @retry="loadTrace(displayedTraceId,true)" />
      <div v-show="conversationTab === 'chat'" class="chat-stage">
        <div ref="scrollElement" class="message-scroll chat-scroll">
          <div v-if="error" class="notice-box chat-error" role="alert"><Icon name="CircleAlert" /><div>{{ error }}<StatusBadge v-if="resourceUnavailable && historyRunStatus" :status="historyRunStatus" /><button class="text-button" @click="enterRoute(true)">重新加载</button></div></div>
          <div v-if="loading || loadingHistory" class="loading-state"><Icon name="LoaderCircle" class="spin" />{{ loadingHistory ? '加载会话记录…' : '加载聊天资源…' }}</div>
          <div v-if="emptyConversation && !loading" class="chat-welcome" :class="{ 'agent-welcome':agentMode }">
            <template v-if="agentMode">
              <span class="chat-avatar hero-avatar"><AgentAvatar :resource="selected" :size="32" /></span>
              <h1>{{ selected?.name || '应用助手' }}</h1>
              <p class="agent-intro">{{ selected?.description || '输入任务，或选择下方示例开始。' }}</p>
              <div v-if="!hasInputSchema" class="example-questions"><button v-for="question in ['介绍一下你能做什么','帮我制定一个执行计划','给我一个示例任务']" :key="question" type="button" @click="useExample(question)">{{ question }}<Icon name="ArrowUpRight" :size="14" /></button></div><p v-else class="schema-welcome"><Icon name="Braces" :size="16" />填写下方任务表单，开始这次协作</p>
            </template>
            <template v-else>
              <div class="default-greeting">
                <div><h1>{{ greeting }}，<span>{{ state.actor?.displayName || '欢迎回来' }}</span></h1>
                  <p>{{ today }}</p></div>
              </div>
              <p v-if="!models.length" class="notice-box warning"><Icon name="Info" />暂无可用的聊天或视觉模型。请联系管理员发布模型并分配 USE 权限，或进入已授权的智能体。</p>
            </template>
          </div>
          <div class="messages-content">
            <article v-for="(message,index) in conversationMessages" :key="message.id || index" :data-run-id="message.runId" class="chat-message" :data-focused="message.runId === focusedRunId" :class="message.role?.toLowerCase() === 'user' ? 'user' : 'assistant'">
              <span class="message-avatar"><AgentAvatar v-if="agentMode && message.role?.toLowerCase() !== 'user'"
                                                        :resource="selected" :size="17"/><Icon v-else
                                                                                               :name="message.role?.toLowerCase() === 'user' ? 'UserRound' : 'MessageSquareText'"
                                                                                               :size="17"/></span>
              <div class="message-body"><div class="message-author">{{ message.role?.toLowerCase() === 'user' ? state.actor?.displayName : assistantName }}<StatusBadge v-if="message.role?.toLowerCase() !== 'user' && runForId(message.runId)?.status" :status="runForId(message.runId)?.status" /></div>
                <template v-if="message.role?.toLowerCase() === 'user'">
                  <div v-if="message.attachments?.length || message.legacyFiles?.length"
                       aria-label="用户附件" class="attachment-list message-uploads">
                    <a v-for="file in message.attachments || []" :key="file.id"
                       :href="'/api/files/' + encodeURIComponent(file.id) + '/preview'" :title="file.name"
                       class="file-chip" rel="noopener noreferrer" target="_blank">
                      <Icon :size="14" name="File"/>
                      <span>{{ file.name }}</span>
                    </a>
                    <span v-for="file in message.legacyFiles || []" :key="file.id" :title="file.name" class="file-chip">
                      <Icon :size="14" name="File"/><span>{{ file.name }}</span><small>原件待迁移</small>
                    </span>
                  </div>
                  <div v-if="messageText(message)" class="message-content">{{ messageText(message) }}</div>
                </template>
                <AssistantRunDetails v-else :can-load="!!message.runId" :content="messageText(message)"
                                     :error="traceCache[message.runId]?.error || ''"
                                     :events="eventsForId(message.runId)"
                                     :loaded="traceLoaded(message.runId)"
                                     :loading="!!traceCache[message.runId]?.loading"
                                     :run="runForId(message.runId)" @load="loadTrace(message.runId)"
                                     @retry="loadTrace(message.runId,true)"
                                     @speak="speakAnswer(messageText(message))" @trace="openTrace(message.runId)">
                  <MarkdownContent v-if="messageText(message)" :content="messageText(message)"/>
                  <div v-else-if="message.runId === activeRun?.id && running" class="thinking-indicator">
                    <span></span><span></span><span></span><small>正在执行任务…</small></div>
                  <div v-else-if="!artifactsForRun(message.runId).length && !message.legacyFiles?.length"
                       class="text-muted">本次运行无文本输出，详情请查看执行事件。
                  </div>
                  <ArtifactFiles :files="artifactsForRun(message.runId)" :legacy-files="message.legacyFiles"/>
                </AssistantRunDetails>
              <CreationPanel v-if="message.role?.toLowerCase() !== 'user' && runForId(message.runId)?.executionMode === 'ASSISTED_CREATION'" :run="runForId(message.runId)!" :events="creationEvents[message.runId] || []" @continued="continued" />
              <div v-if="message.runId === activeRun?.id && activeRun?.executionMode !== 'ASSISTED_CREATION' && currentInteraction && running" class="interaction-card"><h4><Icon name="MessageCircleQuestion" />需要你的补充</h4><p>{{ currentInteraction.prompt || currentInteraction.message || currentInteraction.question }}</p><div v-if="waitingInteractions.length > 1" class="interaction-queue"><span>待补充 {{ waitingInteractions.length }} 项</span><button v-for="item in waitingInteractions" :key="item.interactionId" class="button small" :class="{ selected:currentInteraction.interactionId === item.interactionId }" :disabled="responding" @click="selectedInteractionId = item.interactionId">{{ item.nodeId || item.prompt || item.interactionId }}</button></div><InteractionResponseForm :key="currentInteraction.interactionId" :interaction="currentInteraction" :busy="responding" @submit="respond" /></div>
              </div>
            </article>

          </div>
        </div>
        <div v-if="emptyConversation && !loading && !agentMode" class="quick-applications">
          <div class="quick-heading">
            <div class="quick-tabs" aria-label="常用应用分类">
              <button :class="{ active:applicationTab === 'frequent' }" @click="applicationTab = 'frequent'">
                <Icon name="Star" :size="15"/>
                最近使用
              </button>
              <button :class="{ active:applicationTab === 'agents' }" @click="applicationTab = 'agents'">
                <Icon name="Bot" :size="15"/>
                智能体
              </button>
              <button :class="{ active:applicationTab === 'workflows' }" @click="applicationTab = 'workflows'">
                <Icon name="Workflow" :size="15"/>
                工作流
              </button>
            </div>
            <RouterLink class="text-button" :to="applicationTab === 'workflows' ? '/workflows' : '/agents'">全部应用
              <Icon name="ChevronRight" :size="14"/>
            </RouterLink>
          </div>
          <p v-if="quickLoading" class="quick-empty">正在加载应用…</p>
          <p v-else-if="quickError" class="quick-empty" role="alert">{{ quickError }}
            <button class="text-button" @click="loadQuickApplications">重试</button>
          </p>
          <div v-else-if="quickApplications.length" class="quick-grid">
            <button v-for="item in quickApplications" :key="item.id" class="quick-application"
                    @click="selectApplication(item)"><span class="mini-avatar"><AgentAvatar :resource="item"
                                                                                            :size="19"/></span><span><strong>{{
                item.name
              }}</strong><small>{{
                item.description || (item.type === 'WORKFLOW' ? '进入流程专属会话' : '进入智能体专属会话')
              }}</small></span>
              <Icon name="ArrowUpRight" :size="14"/>
            </button>
          </div>
          <p v-else class="quick-empty">{{
              applicationTab === 'frequent' ? '最近使用的应用会出现在这里，也可以直接开始模型对话。' : '暂无已发布且授权给你的应用。'
            }}</p>
          <p v-if="applicationTab !== 'frequent' && !quickLoading && !quickError" class="quick-summary">共 {{
              quickTotal
            }} 个应用，展示前 {{ quickApplications.length }} 个</p></div>
        <form class="composer-area chat-composer-area" @submit.prevent="submit">
          <div v-if="requestUncertain" class="notice-box warning" role="alert">受理结果不明。原键 {{ pendingStart?.key }}；先核对原请求，不能换键重建。<button class="button small" type="button" :disabled="submitting" @click="recoverStart">核对并用原键重取</button></div>
          <div class="composer chat-composer">
            <SchemaInputForm v-if="hasInputSchema" :key="`${selectedResource}:${debugging ? 'debug' : 'published'}:${formGeneration}`" v-model="input" :schema="inputSchema" :disabled="running || submitting || loading" @valid="schemaValid = $event" />
            <div v-if="attachments.length" class="attachment-list"><span v-for="(file,index) in attachments" :key="file.id" class="file-chip"><Icon name="File" :size="15" />{{ file.name }}<button class="icon-button" type="button" aria-label="移除附件" @click="attachments.splice(index,1)"><Icon name="X" :size="12" /></button></span></div>
            <textarea v-if="!hasInputSchema" v-model="input" :disabled="running || submitting || loading" rows="2"
                      :placeholder="agentMode ? `给${selected?.name || '应用助手'}发送任务…` : '输入问题或任务，可附上文件…'"
                      aria-label="任务输入" @keydown.enter.exact.prevent="submit"></textarea>
            <div class="composer-bottom"><div class="button-row"><label class="icon-button" title="上传附件" aria-label="上传附件"><Icon name="Paperclip" /><input class="visually-hidden" type="file" multiple :disabled="uploading || running || submitting || loading" @change="addFiles"></label><button class="icon-button" type="button" title="语音工作室" aria-label="语音工作室" @click="voiceText = ''; voiceOpen = true"><Icon name="Mic" /></button><small v-if="uploading" class="upload-label">上传中…</small></div><div class="composer-send"><ChatModelPicker v-if="!agentMode" :selected-resource="selected" :model-value="selectedResource" :disabled="running || submitting || loading || resourceUnavailable" @selected="selectChatModel" /><span v-else class="fixed-application"><span class="fixed-agent-avatar"><AgentAvatar :resource="selected" :size="15" /></span>{{ selected?.name }}</span><button v-if="running" class="button small danger" type="button" :disabled="stopping" @click="stopRun"><Icon name="Square" :size="14" />{{ stopping ? '正在停止' : '停止' }}</button><button v-else type="submit" class="send-button" :disabled="loading || submitting || uploading || !inputReady || !resourceReady" aria-label="发送任务"><Icon :name="submitting ? 'LoaderCircle' : 'ArrowUp'" :size="22" :class="{ spin:submitting }" /></button></div></div>
          </div><p class="composer-disclaimer">内容由 AI 生成，请核对重要信息。{{ hasInputSchema ? `按入口 Schema 填写 · ${debugging ? '草稿调试' : '发布版本 v'+(selected?.invocation?.publishedVersion || selected?.publishedVersion || 0)}` : 'Enter 发送，Shift + Enter 换行。' }}</p>
        </form>
      </div>
    </section>
    <aside v-if="detailsOpen" class="run-sidebar chat-run-sidebar">
      <div class="section-caption">执行与结果<button class="icon-button" aria-label="收起执行详情" @click="detailsOpen = false"><Icon name="X" :size="15" /></button></div><div v-if="activeRun" class="run-summary"><span class="text-muted">当前运行</span><strong>{{ shortId(activeRun.id) }}</strong><StatusBadge :status="activeRun.status" /><small>{{ events.length }} 个事件 · 游标 {{ lastSequence }}</small><button v-if="!connected" class="text-button" @click="observe(activeRun.id)"><Icon name="RefreshCw" :size="14" />重新连接观察</button></div><div class="section-caption">执行过程<span>{{ steps.length }}</span></div><div v-if="!steps.length" class="small-empty">运行后展示阶段与工具事件</div><button v-for="(event,index) in steps" :key="event.eventId || index" class="timeline-item" @click="selectedEvent = event"><span class="timeline-dot" :class="{ failed:event.type.includes('failed') }"></span><div><strong>{{ eventTitle(event.type) }}</strong><small>{{ event.payload?.name || event.payload?.toolName || event.payload?.stage || formatDate(event.timestamp) }}</small></div><Icon name="ChevronRight" :size="13" /></button><div class="section-caption">文件与成果<span>{{ artifacts.length }}</span></div><div v-if="!artifacts.length" class="small-empty">真实生成的文件将在此展示</div><a v-for="file in artifacts" :key="file.id || file.fileId" class="artifact-item" :href="`/api/files/${file.id || file.fileId}/download`"><Icon name="FileDown" /><span>{{ file.name || '下载成果文件' }}</span><Icon name="Download" :size="14" /></a><div class="section-caption">最近运行<button class="icon-button" aria-label="刷新运行" @click="refreshLists"><Icon name="RefreshCw" :size="13" /></button></div><p v-if="runsLoading" class="small-empty">正在加载运行…</p><p v-else-if="runsError" class="small-empty" role="alert">{{ runsError }}<button class="text-button" @click="loadRunPage">重试</button></p><p v-else-if="!runs.length" class="small-empty">暂无运行</p><button v-for="run in runsLoading || runsError ? [] : runs" :key="run.id" class="recent-run" @click="selectRun(run)"><span>{{ run.title || shortId(run.id) }}</span><StatusBadge :status="run.status" /></button><Pagination class="run-pagination" :page="runPage" :page-size="runPageSize" :total="runTotal" :loading="runsLoading" :page-sizes="[6,20,50]" @update:page="changeRunPage" @update:page-size="changeRunPageSize" />
    </aside>
  </div>
  <Modal v-if="detailsModal" title="执行过程与成果" @close="detailsModal = false"><div v-if="activeRun" class="button-row mb"><StatusBadge :status="activeRun.status" /><small>{{ shortId(activeRun.id) }} · 游标 {{ lastSequence }}</small><button v-if="!connected" class="text-button" @click="observe(activeRun.id)">重新连接观察</button></div><button v-for="event in steps" :key="event.eventId" class="run-record" @click="selectedEvent = event"><span>{{ eventTitle(event.type) }}</span><small>{{ formatDate(event.timestamp) }}</small></button><a v-for="file in artifacts" :key="file.id || file.fileId" class="artifact-item" :href="`/api/files/${file.id || file.fileId}/download`"><Icon name="FileDown" />{{ file.name || '下载成果' }}</a><EmptyState v-if="!steps.length" title="暂无执行事件" /><h3 class="mt">最近运行</h3><p v-if="runsLoading" class="small-empty">正在加载运行…</p><p v-else-if="runsError" class="small-empty" role="alert">{{ runsError }}<button class="text-button" @click="loadRunPage">重试</button></p><p v-else-if="!runs.length" class="small-empty">暂无运行</p><button v-for="run in runsLoading || runsError ? [] : runs" :key="run.id" class="run-record" @click="selectRun(run)"><span>{{ shortId(run.id) }}</span><StatusBadge :status="run.status" /></button><Pagination :page="runPage" :page-size="runPageSize" :total="runTotal" :loading="runsLoading" :page-sizes="[6,20,50]" @update:page="changeRunPage" @update:page-size="changeRunPageSize" /></Modal>
  <Modal v-if="voiceOpen" title="语音工作室" @close="voiceOpen = false"><VoicePanel :initial-text="voiceText || latestAssistant" @insert="input = $event; voiceOpen = false" /></Modal>
  <Modal v-if="selectedEvent" :title="selectedEvent.type" @close="selectedEvent = undefined"><pre class="result-block">{{ safePreview(selectedEvent) }}</pre></Modal>
</template>

<style scoped>
/* 工作区只消费全局主题变量，保留会话、轨迹及专属应用的原有结构。 */
.chat-workspace {
  position:relative;
  display:flex;
  height:calc(100dvh - var(--topbar-height) - var(--footer-height));
  min-height:0;
  overflow:hidden;
  background:var(--bg);
  color:var(--text);
}
.conversation { display:flex;flex:1;flex-direction:column;min-width:0;min-height:0;background:var(--surface);container-type:inline-size }

.chat-toolbar {
  height: 60px;
  min-height: 60px;
  padding: 14px clamp(16px, 2.4vw, 32px);
  gap: 12px;
  background: var(--surface);
  border-bottom: 1px solid var(--border)
}
.chat-toolbar .chat-identity { display:flex;align-items:center;gap:10px;min-width:0;flex:1 }
.chat-identity>div { min-width:0 }
.chat-identity strong { display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:15px;font-weight:600 }
.chat-identity p,.chat-identity small { display:block;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:12px;color:var(--text-secondary);margin-top:4px;max-width:570px }

.chat-avatar {
  display: grid;
  place-items: center;
  flex-shrink: 0;
  width: 42px;
  height: 42px;
  border-radius: 6px;
  color: var(--text-secondary);
  background: var(--soft);
  border: 0
}

.chat-avatar.small {
  width: 32px;
  height: 32px;
  border-radius: 6px
}
.chat-toolbar-actions { flex-shrink:0 }
.chat-toolbar-actions>.icon-button,.history-toggle,.back-button { width:40px;height:40px;border-radius:var(--radius-md);color:var(--text-secondary) }
.back-button { transform:rotate(180deg);border:1px solid var(--border) }
.chat-toolbar-actions>.icon-button:hover,.history-toggle:hover,.back-button:hover { color:var(--primary-ink);background:var(--primary-soft) }
.chat-toolbar .connection-state { font-size:12px;color:var(--accent);white-space:nowrap }
.connection-state>span { background:var(--accent) }
.conversation-tabs { display:flex;gap:24px;align-items:center;flex-shrink:0;padding:0 clamp(16px,2.4vw,32px);border-bottom:1px solid var(--border);background:var(--surface) }
.conversation-tabs button { display:flex;align-items:center;gap:7px;position:relative;min-height:44px;padding:10px 1px;background:transparent;color:var(--text-secondary);font-size:13px }
.conversation-tabs button.active { color:var(--primary-ink);font-weight:600 }
.conversation-tabs button.active:after { content:'';position:absolute;bottom:-1px;left:0;right:0;height:2px;background:var(--primary) }
.conversation-tabs button>span { font-size:12px;padding:1px 5px;border-radius:5px;background:var(--soft) }
.chat-stage { display:flex;flex-direction:column;min-height:0;flex:1;position:relative }
.chat-scroll { flex:1;min-height:0;overflow:auto;padding:clamp(20px,3vw,36px);scrollbar-gutter:stable }

.chat-welcome, .messages-content, .chat-composer-area {
  width: 100%;
  max-width: 800px;
  margin-inline: auto
}
.chat-welcome { padding:clamp(28px,6vh,76px) 0 24px;text-align:left }

.default-greeting {
  display: flex;
  align-items: center;
  gap: 16px;
  margin-bottom: 0
}
.default-greeting>div { min-width:0 }

.default-greeting h1 {
  font-size: 24px;
  line-height: 1.5;
  font-weight: 500;
  letter-spacing: 0;
  overflow-wrap: anywhere
}

.default-greeting h1 span {
  color: var(--text)
}
.default-greeting p { font-size:13px;color:var(--text-secondary);margin-top:6px }

.quick-applications {
  width: calc(100% - 64px);
  max-width: 800px;
  margin: 0 auto 24px;
  flex-shrink: 0
}

.quick-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 4px;
  border-bottom: 1px solid var(--border)
}

.quick-tabs {
  display: flex;
  align-items: center;
  gap: 20px;
  max-width: 100%;
  padding: 0;
  border: 0;
  background: transparent
}

.quick-tabs button {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  min-height: 40px;
  padding: 8px 0;
  border: 0;
  border-bottom: 2px solid transparent;
  border-radius: 0;
  color: var(--muted);
  background: transparent;
  font-size: 13px;
  white-space: nowrap
}

.quick-tabs button.active {
  color: var(--text);
  border-bottom-color: var(--text);
  font-weight: 600
}
.quick-heading>.text-button { min-height:40px;font-size:12px;color:var(--primary-ink) }

.quick-grid {
  display: grid;
  grid-template-columns:repeat(2, minmax(0, 1fr));
  column-gap: 24px
}

.quick-application {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
  min-height: 76px;
  padding: 14px 4px;
  border: 0;
  border-bottom: 1px solid var(--border);
  border-radius: 0;
  background: transparent;
  color: var(--text);
  text-align: left;
  transition: background-color .15s
}

.quick-application:hover {
  background: var(--soft)
}
.quick-application>span:nth-child(2) { flex:1;min-width:0;display:grid;gap:4px }
.quick-application strong { overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:14px;line-height:1.5 }
.quick-application small { overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:12px;line-height:1.5;color:var(--text-secondary) }
.quick-application>svg { color:var(--text-secondary);flex-shrink:0 }

.mini-avatar {
  display: grid;
  place-items: center;
  width: 34px;
  height: 34px;
  border-radius: 6px;
  color: var(--text-secondary);
  background: var(--soft);
  flex-shrink: 0
}

.quick-empty {
  border: 0;
  border-radius: 0;
  padding: 20px 0;
  color: var(--text-secondary);
  font-size: 13px;
  line-height: 1.8;
  overflow-wrap: anywhere
}
.quick-empty .text-button { margin-left:8px }
.quick-summary { font-size:12px;color:var(--text-secondary);margin:10px 2px 0 }
.chat-welcome>.notice-box { margin-top:18px }

.is-empty:not(.agent-workspace) .chat-scroll {
  flex: none;
  overflow: visible;
  padding-top: clamp(28px, 6vh, 64px);
  padding-bottom: 20px;
  scrollbar-gutter: auto
}

.is-empty:not(.agent-workspace) .chat-stage {
  justify-content: flex-start;
  overflow-y: auto;
  padding-bottom: 12px
}

.is-empty:not(.agent-workspace) .chat-welcome {
  padding: 0
}

.is-empty:not(.agent-workspace) .chat-composer-area {
  padding-top: 0
}
.chat-stage>.chat-composer-area { width:calc(100% - 64px) }
.chat-composer-area { padding:12px 0 0;background:transparent;flex-shrink:0 }
.chat-composer { background:var(--surface);border:1px solid var(--border);border-radius:var(--radius-lg);padding:14px 16px 10px;box-shadow:var(--shadow-soft) }

.chat-composer:focus-within {
  border-color: color-mix(in srgb, var(--primary) 55%, var(--border));
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--primary) 8%, transparent)
}
.chat-composer textarea { width:100%;font-size:15px;line-height:1.65;min-height:54px;max-height:180px;overflow-y:auto;background:transparent;resize:none;padding:0 2px;border:0;outline:none;color:var(--text) }

.chat-composer textarea::placeholder {
  color: var(--muted)
}

.chat-composer textarea:focus {
  box-shadow: none;
  outline: none
}
.chat-composer .composer-bottom { display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;margin-top:8px;gap:8px }
.chat-composer .composer-bottom>.button-row { flex-wrap:wrap;gap:4px }
.chat-composer .icon-button { width:40px;height:40px;border-radius:8px;color:var(--text-secondary) }
.chat-composer .icon-button:hover { color:var(--primary-ink);background:var(--primary-soft) }
.chat-composer label.icon-button { position:relative }
.chat-composer label.icon-button:focus-within { outline:3px solid color-mix(in srgb,var(--primary) 45%,transparent);outline-offset:2px }
.chat-composer label.icon-button:has(input:disabled) { opacity:.5;cursor:not-allowed }
.composer-send { display:flex;align-items:center;gap:10px;min-width:0;max-width:100%;margin-left:auto }
.chat-composer :deep(.chat-model-picker) { min-width:0 }

.chat-composer :deep(.chat-model-picker summary) {
  min-height: 40px;
  max-width: min(280px, 42vw);
  margin: 0;
  font-size: 12px;
  color: var(--text-secondary);
  background: var(--soft)
}
.chat-composer :deep(.chat-model-picker summary:focus-visible) { outline:3px solid color-mix(in srgb,var(--primary) 45%,transparent);outline-offset:2px }
.chat-composer :deep(.model-menu) { box-shadow:var(--shadow);border-radius:var(--radius-lg) }

/* 空会话的输入位于页面上方，菜单从输入框下展开，并以整个输入框对齐。 */
.is-empty:not(.agent-workspace) .chat-composer {
  position: relative
}

.is-empty:not(.agent-workspace) .chat-composer :deep(.chat-model-picker) {
  position: static
}

.is-empty:not(.agent-workspace) .chat-composer :deep(.model-menu) {
  top: calc(100% + 8px);
  bottom: auto;
  right: 0;
  width: 340px;
  max-width: 100%;
  max-height: min(360px, 45dvh)
}

.chat-composer .send-button {
  width: 40px;
  height: 40px;
  border-radius: 6px;
  background: var(--primary);
  color: var(--on-brand);
  flex-shrink: 0
}
.chat-composer .send-button:hover:not(:disabled) { background:var(--primary-hover) }
.chat-composer .send-button:disabled { opacity:.45 }
.chat-composer .button.danger { min-height:40px }
.fixed-agent-avatar { display:inline-flex;width:20px;height:20px;border-radius:5px;flex-shrink:0 }
.fixed-application { display:flex;align-items:center;gap:6px;font-size:12px;color:var(--text-secondary);max-width:220px;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap }
.composer-disclaimer { margin:9px 0 12px;padding:0;font-size:12px;color:var(--text-secondary);text-align:center;line-height:1.6 }
.upload-label { color:var(--text-secondary);font-size:12px }
.chat-composer .attachment-list { max-height:100px;overflow:auto }
.chat-composer .file-chip { max-width:100%;overflow-wrap:anywhere }
.agent-welcome { text-align:center;padding-top:clamp(32px,8vh,100px);padding-bottom:30px;max-width:720px }

.hero-avatar {
  width: 48px;
  height: 48px;
  border-radius: 8px;
  margin: 0 auto 20px;
  background: var(--soft);
  color: var(--text-secondary)
}

.agent-welcome h1 {
  font-size: 24px;
  line-height: 1.45;
  margin-bottom: 14px;
  overflow-wrap: anywhere
}
.agent-intro { max-width:620px;margin:0 auto;color:var(--text-secondary);font-size:14px;line-height:1.8;white-space:pre-line;overflow-wrap:anywhere }
.example-questions { display:flex;justify-content:center;flex-wrap:wrap;gap:10px;margin-top:28px }
.example-questions button { display:flex;align-items:center;gap:8px;min-height:44px;padding:9px 14px;border:1px solid var(--border);border-radius:var(--radius-md);background:var(--surface);color:var(--primary-ink);font-size:13px }
.example-questions button:hover { background:var(--primary-soft) }
.schema-welcome { display:flex;justify-content:center;gap:8px;color:var(--accent);font-size:13px;margin-top:25px }
.chat-composer :deep(.schema-input) { border-color:var(--border);background:var(--surface);max-height:min(36dvh,330px);border-radius:var(--radius-md);overflow:auto }
.chat-composer :deep(.schema-input select),.chat-composer :deep(.schema-input input),.chat-composer :deep(.schema-input textarea) { color:var(--text);background:var(--surface);border-color:var(--border) }
.chat-composer :deep(.schema-input .field>span),.chat-composer :deep(.schema-input small),.chat-composer :deep(.schema-input summary) { color:var(--text-secondary) }
.chat-message { max-width:920px;gap:14px;margin:8px auto 32px }

.message-avatar {
  background: var(--soft);
  color: var(--text-secondary);
  border-radius: 6px
}
.chat-message.user .message-avatar { background:var(--soft);color:var(--text-secondary) }
.messages-content .message-body { min-width:0;flex:1 }
.message-author { font-size:12px;font-weight:600;color:var(--text-secondary);gap:10px;flex-wrap:wrap }
.message-content { color:var(--text);font-size:14px;line-height:1.85 }
.chat-message.user .message-content { background:var(--soft);border-color:var(--border);color:var(--text);border-radius:0 12px 12px 12px }

.message-uploads {
  justify-content: flex-end;
  margin-bottom: 8px
}

.message-uploads .file-chip {
  max-width: min(100%, 280px);
  min-height: 30px;
  border-radius: 16px;
  background: var(--surface);
  color: var(--text-secondary);
  font-size: 12px
}

.message-uploads .file-chip > span {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap
}

.message-uploads .file-chip > :is(svg,small) {
  flex-shrink: 0
}
.messages-content:empty { display:none }
.chat-error { max-width:920px;margin:0 auto 15px;color:var(--text);overflow-wrap:anywhere }
.chat-error .text-button { display:block;margin-top:7px;color:var(--primary-ink) }
.history-panel-host { display:flex;min-height:0;flex:0 0 240px }
.history-backdrop { display:none }
.chat-run-sidebar { width:280px;min-height:0;background:var(--surface) }
.chat-run-sidebar :is(.section-caption,.small-empty,.timeline-item small,.run-summary small,.recent-run) { color:var(--text-secondary);font-size:12px }
.chat-run-sidebar .timeline-item strong { color:var(--text);font-size:12px }
.chat-run-sidebar .timeline-item:before { background:var(--border) }
.chat-run-sidebar .recent-run { border-color:var(--border) }
.chat-run-sidebar .artifact-item { color:var(--primary-ink);font-size:12px }
.run-pagination { padding:10px 0;gap:6px }
.run-pagination :deep(.pagination-summary) { font-size:12px }
.run-pagination :deep(.pagination-controls) { width:100%;justify-content:space-between;gap:7px }
.run-pagination :deep(.pagination-pages) { width:100%;justify-content:center;gap:1px;flex-wrap:wrap }
.run-pagination :deep(.pagination-page),.run-pagination :deep(.pagination-arrow) { width:25px;height:28px;font-size:12px }
.run-pagination :deep(.pagination-ellipsis) { width:14px }
@media(min-width:1700px) {
  .chat-welcome, .messages-content, .chat-composer-area, .quick-applications {
    max-width: 880px
  }
}
@media(max-width:1200px) {
  .chat-toolbar .connection-state { display:none }
}
@media(max-width:1050px) {
  .chat-run-sidebar { display:none }
  .chat-toolbar { padding-inline:20px }
  .chat-scroll { padding:20px 24px }

  .chat-stage > .chat-composer-area, .quick-applications {
    width: calc(100% - 48px)
  }
  .fixed-application { max-width:170px }
}
@media(max-width:900px) {
  .history-backdrop { display:block;position:absolute;inset:0;background:color-mix(in srgb,var(--brand-ink) 42%,transparent);z-index:40 }
  .history-panel-host { position:absolute;inset:0 auto 0 0;z-index:41;width:min(280px,85vw);height:100%;box-shadow:var(--shadow) }
}
@container (max-width:600px) {
  .chat-toolbar { gap:6px;padding-inline:14px }
  .chat-identity .chat-avatar { display:none }
  .chat-identity .badge { flex-shrink:0;font-size:11px }
  .chat-identity strong { font-size:13px }
  .chat-toolbar-actions { gap:2px }
  .quick-grid { grid-template-columns:1fr }
  .quick-tabs { gap:2px }
  .quick-tabs button { gap:5px;padding-inline:9px }

  .chat-stage > .chat-composer-area, .quick-applications {
    width: calc(100% - 28px)
  }
}
@media(max-width:767px) {
  .chat-toolbar {
    height: 60px;
    min-height: 60px
  }
  .chat-scroll { padding:20px 16px }
  .chat-welcome { padding:24px 0 20px }

  .default-greeting {
    gap: 14px;
    margin-bottom: 0
  }

  .default-greeting h1 {
    font-size: 22px;
    letter-spacing: 0
  }
  .default-greeting p { font-size:12px }
  .quick-application { min-height:68px;padding:11px 12px }
  .quick-application small { white-space:normal;overflow-wrap:anywhere }
  .chat-composer { padding:11px 12px 9px }
  .chat-composer textarea { font-size:16px;min-height:50px }
  .chat-composer .composer-bottom { gap:6px }
  .composer-send { gap:6px }
  .composer-disclaimer { font-size:12px;margin:8px 4px 10px }
  .fixed-application { max-width:130px }
  .agent-welcome { padding-top:32px }
  .agent-welcome h1 { font-size:21px }
  .agent-intro { font-size:13px }
  .example-questions { gap:8px;margin-top:22px }
  .example-questions button { font-size:12px }
  .chat-message { gap:10px }
}
@media(max-width:390px) {
  .chat-toolbar { padding-inline:10px }
  .chat-toolbar .chat-identity { gap:6px }
  .chat-toolbar-actions>.icon-button,.history-toggle,.back-button { width:36px;height:40px }
  .conversation-tabs { padding-inline:14px }

  .quick-tabs {
    gap: 14px
  }

  .quick-tabs button {
    padding-inline: 0
  }

  .quick-tabs button :deep(svg) {
    display: none
  }
  .fixed-application { max-width:100px }
}
@media(max-height:700px) {
  .is-empty:not(.agent-workspace) .chat-stage { justify-content:flex-start;padding-bottom:0 }
  .chat-welcome,.agent-welcome { padding-top:20px }

  .default-greeting {
    margin-bottom: 0
  }
}
@media(max-height:540px) {
  .chat-stage { overflow:auto }
  .chat-scroll { flex:1 0 80px }

  .is-empty:not(.agent-workspace) .chat-scroll {
    flex: none
  }
}
@media(prefers-reduced-motion:reduce) {
  .quick-application { transition:none }
  .chat-scroll { scroll-behavior:auto }
}
</style>
