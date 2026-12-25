<script setup lang="ts">
import { computed } from 'vue'
import Icon from './Icon.vue'
import UiSelect from './UiSelect.vue'

// 分页只通知调用方更新页码或页大小，不请求接口，也不自动回退空页。
const props = withDefaults(defineProps<{ page: number; pageSize: number; total: number; loading?: boolean; pageSizes?: number[] }>(), { loading: false, pageSizes: () => [12, 20, 50] })
const emit = defineEmits<{ 'update:page': [page: number]; 'update:pageSize': [pageSize: number] }>()
const pageCount = computed(() => Math.max(1, Math.ceil(props.total / Math.max(1, props.pageSize))))
const rangeStart = computed(() => props.total > 0 && (props.page - 1) * props.pageSize < props.total ? (props.page - 1) * props.pageSize + 1 : 0)
const rangeEnd = computed(() => rangeStart.value ? Math.min(props.page * props.pageSize, props.total) : 0)
const sizes = computed(() => [...new Set([...props.pageSizes, props.pageSize])].filter(size => size > 0).sort((a, b) => a - b))

// 当前页附近保留连续页码，首尾页始终可达，中间以省略号压缩。
const pages = computed(() => {
  const count = pageCount.value
  if (count <= 7) return Array.from({ length: count }, (_, index) => index + 1)
  const current = Math.min(count, Math.max(1, props.page))
  const start = Math.max(2, Math.min(current - 1, count - 4))
  const end = Math.min(count - 1, Math.max(current + 1, 5))
  const result: (number | string)[] = [1]
  if (start > 2) result.push('before')
  for (let index = start; index <= end; index++) result.push(index)
  if (end < count - 1) result.push('after')
  result.push(count)
  return result
})

// 页面边界用于导航按钮；业务是否允许当前页由调用方决定。
function goTo(page: number) {
  if (!props.loading && page >= 1 && page <= pageCount.value && page !== props.page) emit('update:page', page)
}

// 原生 option 的数字原值会由 UiSelect 保留，页大小只发送自身更新事件。
function changeSize(value: unknown) {
  const size = Number(value)
  if (!props.loading && size > 0 && size !== props.pageSize) emit('update:pageSize', size)
}
</script>

<template>
  <nav class="pagination" aria-label="分页导航" :aria-busy="loading">
    <p class="pagination-summary" aria-live="polite">共 <strong>{{ total }}</strong> 条<span class="pagination-range">，当前 {{ rangeStart }}–{{ rangeEnd }} 条</span></p>
    <div class="pagination-controls">
      <label class="pagination-size"><span>每页</span><UiSelect :model-value="pageSize" :disabled="loading" aria-label="每页条数" @update:model-value="changeSize"><option v-for="size in sizes" :key="size" :value="size">{{ size }} 条</option></UiSelect></label>
      <div class="pagination-pages">
        <button type="button" class="pagination-arrow previous" aria-label="上一页" :disabled="loading || page <= 1" @click="goTo(page - 1)"><Icon name="ChevronRight" :size="16" /></button>
        <template v-for="item in pages" :key="item">
          <button v-if="typeof item === 'number'" type="button" class="pagination-page" :class="{ current: item === page }" :aria-current="item === page ? 'page' : undefined" :aria-label="`第 ${item} 页`" :disabled="loading" @click="goTo(item)">{{ item }}</button>
          <span v-else class="pagination-ellipsis" aria-hidden="true">…</span>
        </template>
        <button type="button" class="pagination-arrow" aria-label="下一页" :disabled="loading || page >= pageCount" @click="goTo(page + 1)"><Icon name="ChevronRight" :size="16" /></button>
      </div>
    </div>
  </nav>
</template>

<style scoped>
.pagination{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:14px;padding:16px 21px;border-top:1px solid var(--border,#e7ecf3);color:var(--muted,#8491a5);font-size:12px}
.pagination-summary{margin:0;line-height:22px;white-space:nowrap;font-size:12px}
.pagination-summary strong{font-weight:550;color:var(--text,#24344c)}
.pagination-controls{display:flex;align-items:center;flex-wrap:wrap;justify-content:flex-end;gap:16px;min-width:0}
.pagination-size{display:flex;align-items:center;gap:8px;white-space:nowrap}
.pagination-size>.ui-select{width:92px;font-size:12px}
.pagination-size :deep(.ui-select-trigger){min-height:32px;padding:5px 9px;border-radius:7px}
.pagination-pages{display:flex;align-items:center;gap:4px}
.pagination-page,.pagination-arrow{display:inline-flex;align-items:center;justify-content:center;width:32px;height:32px;padding:0;border:1px solid transparent;border-radius:7px;background:transparent;color:var(--text,#52647e);font:inherit;line-height:20px;transition:background .15s,border-color .15s}
.pagination-page:hover:not(:disabled),.pagination-arrow:hover:not(:disabled){background:var(--soft,#f4f7fc);border-color:var(--border,#e7ecf3)}
.pagination-page.current{color:var(--primary,#2665cf);background:#edf4ff;border-color:#d3e2fa;font-weight:600}
.pagination-page:focus-visible,.pagination-arrow:focus-visible{outline:2px solid #7ba8ec;outline-offset:2px}
.pagination-arrow:disabled,.pagination-page:disabled{cursor:not-allowed;opacity:.4}
.pagination-arrow.previous>svg{transform:rotate(180deg)}
.pagination-ellipsis{display:inline-flex;align-items:center;justify-content:center;width:24px;height:32px;color:var(--muted,#8491a5)}
:global(:root[data-theme=dark] .pagination-page.current){color:#93bbff;background:#243c60;border-color:#35527b}
@media(max-width:700px){.pagination{padding:14px;gap:10px}.pagination-controls{justify-content:space-between;width:100%;gap:10px}.pagination-range{font-size:11px}.pagination-pages{gap:2px}.pagination-page,.pagination-arrow{width:29px;height:32px}.pagination-ellipsis{width:17px}}
@media(max-width:430px){.pagination-size{margin-right:auto}.pagination-pages{margin-left:auto;max-width:100%;flex-wrap:wrap}.pagination-controls{gap:12px}}
@media(prefers-reduced-motion:reduce){.pagination-page,.pagination-arrow{transition:none}}
</style>
