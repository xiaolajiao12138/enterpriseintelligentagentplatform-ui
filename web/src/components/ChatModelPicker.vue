<script setup lang="ts">
// 模型选择只展示公开目录信息，不读取模型连接配置或凭证。
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import Icon from './Icon.vue'
import Pagination from './Pagination.vue'
import { apiPage, report } from '../lib/api'
import { chatModelMetadata } from '../lib/chatNavigation.mjs'
import type { Resource } from '../lib/types'
const props = defineProps<{ selectedResource?: Resource; modelValue: string; disabled?: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [id: string]; selected: [model: Resource] }>()
const menu = ref<HTMLDetailsElement>(), query = ref('')
const models = ref<Resource[]>([]), page = ref(1), pageSize = ref(10), total = ref(0), loading = ref(false), error = ref('')
let generation = 0, disposed = false
// 当前选择来自精确资源元信息，即使不在候选页或搜索结果中仍保留名称与视觉标记。
const selected = computed(() => props.selectedResource?.id === props.modelValue ? props.selectedResource : models.value.find(item => item.id === props.modelValue))

/** 只在打开菜单时查询已发布且有 USE 的 CHAT/VISION 并集，后端负责搜索和总数。 */
async function loadModels(): Promise<void> {
  if (!menu.value?.open || props.disabled) return
  const current = ++generation
  loading.value = true; error.value = ''
  try {
    const result = await apiPage<Resource>('/resources', { action:'USE',type:'MODEL',status:'PUBLISHED',capability:'CHAT,VISION',page:page.value,pageSize:pageSize.value,q:query.value.trim() || undefined })
    if (disposed || current !== generation) return
    const lastPage = Math.max(1,result.totalPages)
    if (result.page > lastPage) { page.value = lastPage; await loadModels(); return }
    models.value = result.items; total.value = result.total; page.value = result.page; pageSize.value = result.pageSize
  } catch (cause) { if (!disposed && current === generation) { models.value = []; error.value = (cause as Error).message; report(cause) } }
  finally { if (!disposed && current === generation) loading.value = false }
}

/** 重开菜单恢复第一页，关闭后废弃在途响应，避免下一次打开时被旧搜索覆盖。 */
function menuToggled() {
  if (menu.value?.open) { query.value = ''; page.value = 1; void loadModels() }
  else { generation++; loading.value = false }
}
/** 筛选与页大小变化都从第一页重新请求，页内不再对全量模型数组切片。 */
function searchModels(event: Event) { query.value = (event.target as HTMLInputElement).value; page.value = 1; void loadModels() }
function changePage(value: number) { page.value = value; void loadModels() }
function changePageSize(value: number) { pageSize.value = value; page.value = 1; void loadModels() }
/** 将公开模型投影与 ID 一并交回，父页面据此保留页外选择并继续原聊天流程。 */
function choose(model: Resource) { if (props.disabled) return; emit('selected', model); emit('update:modelValue', model.id); if (menu.value) menu.value.open = false }
watch(() => props.disabled, disabled => { if (disabled && menu.value) { generation++; loading.value = false; menu.value.open = false } })
onBeforeUnmount(() => { disposed = true; generation++ })
</script>
<template>
  <details ref="menu" class="chat-model-picker" @toggle="menuToggled">
    <summary :aria-disabled="disabled" @click="disabled && $event.preventDefault()" aria-label="选择聊天模型"><Icon name="Cpu" :size="16" /><span>{{ selected?.name || '选择聊天模型' }}</span><span v-if="selected && chatModelMetadata(selected).capabilities.includes('VISION')" class="vision-label">视觉</span><Icon name="ChevronRight" :size="13" class="picker-chevron" /></summary>
    <div class="model-menu" role="group" aria-label="可用聊天模型">
      <div class="model-menu-title">选择模型 <small>共 {{ total }} 个可用</small></div>
      <div class="search-input"><Icon name="Search" :size="15" /><input :value="query" aria-label="搜索聊天模型" placeholder="搜索模型或厂商" @input="searchModels"></div>
      <div class="model-options" :aria-busy="loading"><p v-if="loading" class="small-empty">正在加载模型…</p><p v-else-if="error" class="small-empty" role="alert">{{ error }}<button type="button" class="text-button" @click="loadModels">重试</button></p><template v-else><button v-for="item in models" :key="item.id" type="button" class="model-option" :class="{ selected: item.id === modelValue }" :disabled="disabled" @click="choose(item)"><span class="model-option-icon"><Icon :name="chatModelMetadata(item).capabilities.includes('VISION') ? 'Eye' : 'Cpu'" :size="18" /></span><span><small>{{ chatModelMetadata(item).provider || '已授权模型' }}</small><strong>{{ item.name }}</strong><small>{{ chatModelMetadata(item).model }}<template v-if="chatModelMetadata(item).contextWindow"> · {{ Number(chatModelMetadata(item).contextWindow).toLocaleString() }} tokens</template></small></span><Icon v-if="item.id === modelValue" name="CircleCheck" :size="16" /><span v-else class="model-capability">{{ chatModelMetadata(item).capabilities.includes('VISION') ? '多模态' : '对话' }}</span></button><p v-if="!models.length" class="small-empty">{{ query ? '没有匹配的模型' : '暂无已授权的聊天或视觉模型' }}</p></template></div>
      <Pagination class="model-pagination" :page="page" :page-size="pageSize" :total="total" :loading="loading" :page-sizes="[10,20,50]" @update:page="changePage" @update:page-size="changePageSize" />
    </div>
  </details>
</template>
<style scoped>
.chat-model-picker{position:relative;min-width:0}.chat-model-picker summary{list-style:none;display:flex;align-items:center;gap:7px;border-radius:9px;padding:8px 10px;color:var(--primary);background:color-mix(in srgb,var(--primary) 8%,var(--surface));font-size:12px;cursor:pointer;max-width:280px}.chat-model-picker summary::-webkit-details-marker{display:none}.chat-model-picker summary>span:first-of-type{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.chat-model-picker summary[aria-disabled=true]{opacity:.6;cursor:not-allowed}.picker-chevron{transform:rotate(-90deg);flex-shrink:0}.chat-model-picker[open] .picker-chevron{transform:rotate(90deg)}.vision-label{font-size:10px;white-space:nowrap;opacity:.8}.model-menu{position:absolute;z-index:15;bottom:calc(100% + 12px);right:0;width:340px;max-width:calc(100vw - 48px);border:1px solid var(--border);border-radius:16px;background:var(--surface);box-shadow:0 12px 42px #15122c24;padding:14px;text-align:left}.model-menu-title{display:flex;justify-content:space-between;font-size:13px;font-weight:600;margin-bottom:12px;color:var(--text)}.model-menu-title small{font-size:11px;color:var(--muted);font-weight:400}.model-menu .search-input{width:100%;min-width:0;margin-bottom:8px;background:var(--soft)}.model-options{max-height:300px;overflow:auto}.model-option{display:flex;align-items:center;gap:10px;width:100%;padding:10px 8px;border:0;border-radius:9px;background:transparent;text-align:left;color:var(--text)}.model-option:hover,.model-option.selected{background:color-mix(in srgb,var(--primary) 9%,var(--surface))}.model-option.selected{color:var(--primary)}.model-option>span:nth-child(2){flex:1;min-width:0;display:grid;gap:4px}.model-option strong{font-size:12px;overflow-wrap:anywhere}.model-option small{font-size:10px;color:var(--muted)}.model-option-icon{display:grid;place-items:center;width:30px;height:34px;background:var(--soft);border-radius:8px;flex-shrink:0}.model-capability{font-size:10px;color:var(--muted);white-space:nowrap}@media(max-width:600px){.chat-model-picker summary{max-width:185px;padding:7px}.model-menu{max-width:calc(100vw - 32px)}.vision-label{display:none}}
/* 模型目录在弹层内分页，页码自动换行，避免窄屏横向溢出。 */
.model-pagination{padding:10px 0 0;gap:7px;margin-top:8px}.model-pagination :deep(.pagination-summary){font-size:10px}.model-pagination :deep(.pagination-controls){width:100%;justify-content:space-between;gap:6px}.model-pagination :deep(.pagination-pages){flex-wrap:wrap;gap:2px}.model-pagination :deep(.pagination-page),.model-pagination :deep(.pagination-arrow){width:25px;height:28px;font-size:11px}.model-pagination :deep(.pagination-ellipsis){width:13px}.model-menu{max-height:calc(100dvh - 160px);overflow:auto}
</style>
