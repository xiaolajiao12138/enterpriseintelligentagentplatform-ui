<script setup lang="ts">
// 管理员维护五类保留天数并观察只读归档，不提供归档正文或原数据删除入口。
import { onMounted, ref } from 'vue'
import Icon from './Icon.vue'
import EmptyState from './EmptyState.vue'
import PageState from './PageState.vue'
import Pagination from './Pagination.vue'
import { api, apiPage, report } from '../lib/api'
import { toast } from '../lib/state'
import { formatDate, shortId } from '../lib/types'
import type { Json } from '../lib/types'
import type { PageResult } from '../lib/types'

/** 五类策略与服务端完整替换契约一致，0明确表示永久保留。 */
interface Policy { sessionDays: number; fileDays: number; knowledgeDays: number; usageDays: number; auditDays: number }
const fields = [
  { key: 'sessionDays', label: '会话保留天数' }, { key: 'fileDays', label: '文件保留天数' },
  { key: 'knowledgeDays', label: '知识保留天数' }, { key: 'usageDays', label: '用量保留天数' },
  { key: 'auditDays', label: '审计保留天数' },
] as const
const domainNames: Record<string, string> = { session: '会话', file: '文件', knowledge: '知识', usage: '用量', audit: '审计' }
const policy = ref<Policy>(), archives = ref<Json[]>([]), archiveResult = ref<Json>()
const loading = ref(true), error = ref(''), saving = ref(false), archiving = ref(false)
const page = ref(1), pageSize = ref(20), total = ref(0)
let generation = 0

/** 同时读取真实策略和归档元数据，加载失败保留明确重试入口。 */
async function load() {
  await loadArchives(true)
}
/** 归档翻页只刷新列表；只有用户重新读取策略时才覆盖尚未保存的策略草稿。 */
async function loadArchives(refreshPolicy = false) {
  const current = ++generation
  loading.value = true; error.value = ''
  try {
    const [nextPolicy, result] = await Promise.all([
      refreshPolicy ? api<Policy>('/operations/retention') : Promise.resolve(undefined),
      apiPage<Json>('/operations/retention/archives', { page: page.value, pageSize: pageSize.value }),
    ])
    if (current !== generation) return
    if (nextPolicy) policy.value = nextPolicy
    applyArchivePage(result)
  } catch (cause) {
    if (current === generation) error.value = cause instanceof Error ? cause.message : String(cause)
  } finally { if (current === generation) loading.value = false }
}
onMounted(load)

/** 仅接收当前请求页；并发返回的旧页不会覆盖新选择。 */
function applyArchivePage(result: PageResult<Json>) {
  archives.value = result.items
  total.value = result.total
  page.value = result.page
  pageSize.value = result.pageSize
  if (!result.items.length && result.page > Math.max(1, result.totalPages)) {
    page.value = Math.max(1, result.totalPages)
    void loadArchives()
  }
}

/** 切换页码或页大小后从服务端读取对应区间。 */
function changePage(value: number) { page.value = value; void loadArchives() }
function changePageSize(value: number) { pageSize.value = value; page.value = 1; void loadArchives() }

/** 完整提交五类天数，保留显式0；范围由表单约束并由服务端最终校验。 */
async function savePolicy() {
  if (!policy.value) return
  saving.value = true
  try { policy.value = await api<Policy>('/operations/retention', 'PUT', { ...policy.value }); toast('保留策略已保存') }
  catch (cause) { report(cause) }
  finally { saving.value = false }
}

/** 观察服务端真实扫描终态及计数，随后刷新元数据，不将归档副本解释为清理成功。 */
async function archive() {
  archiving.value = true; archiveResult.value = undefined
  try {
    archiveResult.value = await api<Json>('/operations/retention/archive', 'POST')
    await loadArchives()
    toast('归档扫描已结束，请查看实际计数', Number(archiveResult.value.failed) > 0 ? 'error' : 'success')
  } catch (cause) { report(cause) }
  finally { archiving.value = false }
}
</script>

<template>
  <section class="retention-panel panel-content">
    <div class="notice-box mb"><Icon name="Archive" /><p>0 表示永久保留；正天数到期后生成归档副本。原文、在线历史、用量和审计均保留，不删除数据，也不释放空间。</p></div>
    <PageState :loading="loading" :error="error" @retry="loadArchives(!policy)">
      <form v-if="policy" @submit.prevent="savePolicy">
        <div class="form-grid">
          <label v-for="field in fields" :key="field.key" class="field"><span>{{ field.label }}</span><input v-model.number="policy[field.key]" type="number" min="0" max="36500" step="1" required><small class="text-muted">0 永久保留，支持 0–36500 整天</small></label>
        </div>
        <div class="editor-actions"><button type="button" class="button" :disabled="saving || archiving" @click="load"><Icon name="RefreshCw" :size="15" />重新读取</button><button class="button primary" :disabled="saving || archiving">{{ saving ? '正在保存…' : '保存保留策略' }}</button></div>
      </form>
      <div class="panel-title"><h3>归档管理</h3><button class="button small" :disabled="archiving || saving" @click="archive"><Icon name="Archive" :size="15" />{{ archiving ? '正在归档…' : '立即归档' }}</button></div>
      <div v-if="archiveResult" class="notice-box mb" role="status"><Icon name="Info" /><div><strong>服务端结果：{{ archiveResult.status }}</strong><p>扫描 {{ archiveResult.scanned }}，新归档 {{ archiveResult.archived }}，已有副本 {{ archiveResult.existing }}，受保护 {{ archiveResult.protectedRecords }}，未到期 {{ archiveResult.notDue }}，失败 {{ archiveResult.failed }}；原数据保留：{{ archiveResult.originalDataRetained ? '是' : '服务端未确认' }}</p><small>{{ formatDate(archiveResult.startedAt) }} — {{ formatDate(archiveResult.finishedAt) }}</small></div></div>
      <p class="hint mb">仅展示归档元数据；管理员身份不会授予他人的会话或文件正文访问权。</p>
      <EmptyState v-if="!archives.length" title="暂无归档记录" description="保存正天数策略后，到期记录生成只读副本；0天策略不会自动归档。" icon="Archive" />
      <div v-else class="table-wrap"><table><thead><tr><th>类别 / 来源</th><th>源记录</th><th>版本</th><th>所有者 / 资源</th><th>时间锚点</th><th>归档时间</th><th>摘要</th><th>状态</th></tr></thead><tbody><tr v-for="item in archives" :key="item.id"><td>{{ domainNames[item.domain] || item.domain }}<small class="table-sub">{{ item.sourceKind }}</small></td><td><code :title="item.sourceId">{{ shortId(item.sourceId) }}</code></td><td>{{ item.sourceVersion }}</td><td>{{ item.ownerId || '—' }}<small class="table-sub">{{ shortId(item.resourceId) }}</small></td><td>{{ formatDate(item.anchorAt) }}</td><td>{{ formatDate(item.archivedAt) }}</td><td><code :title="item.sha256">{{ shortId(item.sha256) }}</code></td><td><span class="badge">{{ item.status }}</span><small v-if="item.errorCode" class="table-sub">{{ item.errorCode }}</small></td></tr></tbody></table></div>
      <Pagination :page="page" :page-size="pageSize" :total="total" :loading="loading" @update:page="changePage" @update:page-size="changePageSize" />
    </PageState>
  </section>
</template>
