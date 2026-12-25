<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import Icon from '../components/Icon.vue'
import MarkdownContent from '../components/MarkdownContent.vue'
import PageState from '../components/PageState.vue'
import { api, report } from '../lib/api'
import { formatDate } from '../lib/types'
import type { Json } from '../lib/types'

// 登录态下只读取服务端固定的共享快照，并以只读消息视图呈现。
const route = useRoute()
const data = ref<Json>(), loading = ref(false), error = ref('')
const shareId = computed(() => String(route.params.id || ''))
let requestVersion = 0
async function load() {
  const version = ++requestVersion
  data.value = undefined; error.value = ''; loading.value = true
  try { const result = await api<Json>(`/session-shares/${encodeURIComponent(shareId.value)}`); if (version === requestVersion) data.value = result }
  catch (cause) { if (version === requestVersion) { error.value = (cause as Error).message; report(cause) } }
  finally { if (version === requestVersion) loading.value = false }
}
watch(shareId, () => void load())
onMounted(() => void load())
</script>

<template>
  <main class="shared-chat-page">
    <header class="shared-heading"><div><p class="eyebrow">只读共享</p><h1>{{ data?.title || '共享对话' }}</h1><p v-if="data?.createdAt" class="shared-time">分享于 {{ formatDate(data.createdAt) }}</p></div><div class="shared-badge"><Icon name="LockKeyhole" :size="14" />只读</div></header>
    <div class="shared-notice"><Icon name="Info" :size="16" /><span>此页展示创建共享链接时的消息快照，仅可查看；之后新增的消息不会同步到链接。</span></div>
    <PageState :loading="loading" :error="error" @retry="load"><section class="shared-messages" aria-label="共享对话消息"><article v-for="(message,index) in data?.messages || []" :key="message.id || index" class="shared-message" :class="message.role?.toLowerCase() === 'user' ? 'from-user' : 'from-assistant'"><div class="message-role">{{ message.role?.toLowerCase() === 'user' ? '你' : '助手' }}<time v-if="message.createdAt">{{ formatDate(message.createdAt) }}</time></div><p v-if="message.role?.toLowerCase() === 'user'" class="user-content">{{ message.content }}</p><MarkdownContent v-else :content="String(message.content || '')" /></article><p v-if="!data?.messages?.length" class="shared-empty">共享快照中没有消息</p></section></PageState>
  </main>
</template>

<style scoped>
.shared-chat-page{max-width:920px;margin:0 auto;padding:32px 24px 56px;color:var(--text,#263446)}.shared-heading{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;padding-bottom:20px;border-bottom:1px solid var(--border,#d8dee8)}.eyebrow{margin:0 0 6px;color:var(--muted,#718096);font-size:12px}.shared-heading h1{font-size:22px;line-height:1.35;margin:0;overflow-wrap:anywhere}.shared-time{margin:7px 0 0;color:var(--muted,#718096);font-size:12px}.shared-badge{display:flex;align-items:center;gap:6px;padding:5px 8px;border:1px solid var(--border,#d8dee8);border-radius:5px;color:var(--muted,#718096);font-size:12px;white-space:nowrap}.shared-notice{display:flex;gap:9px;align-items:flex-start;margin:16px 0 26px;padding:11px 12px;border-left:3px solid var(--accent,#3974c6);background:var(--surface-subtle,#f3f6fa);color:var(--muted,#627188);font-size:13px;line-height:1.55}.shared-notice :deep(svg){flex:none;margin-top:1px}.shared-messages{display:grid;gap:20px}.shared-message{max-width:100%;padding:13px 15px;border:1px solid var(--border,#d8dee8);border-radius:6px;background:var(--surface,#fff)}.shared-message.from-user{margin-left:auto;max-width:min(78%,680px);background:var(--user-message,#edf4ff)}.message-role{display:flex;align-items:center;justify-content:space-between;gap:20px;margin-bottom:8px;color:var(--muted,#718096);font-size:11px}.message-role time{font-size:10px}.user-content{margin:0;white-space:pre-wrap;overflow-wrap:anywhere;line-height:1.65}.shared-empty{color:var(--muted,#718096);text-align:center;padding:35px}.shared-chat-page :deep(.markdown-content){width:auto}.shared-chat-page :deep(.loading-state),.shared-chat-page :deep(.error-state){margin-top:30px}:global(:root[data-theme="dark"]) .shared-chat-page{--text:#e6edf7;--border:#35445a;--muted:#9aaac0;--surface:#162233;--surface-subtle:#1d2c40;--user-message:#1e3555;--accent:#77aaff}
@media(max-width:640px){.shared-chat-page{padding:22px 14px 40px}.shared-heading h1{font-size:19px}.shared-message.from-user{max-width:92%}}
</style>
