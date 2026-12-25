<script setup lang="ts">
import {computed} from 'vue'
import Icon from './Icon.vue'
import type {Json} from '../lib/types'

const props = withDefaults(defineProps<{ files: Json[]; legacyFiles?: Json[] }>(), {legacyFiles: () => []})
const entries = computed(() => [
  ...props.files.map(file => ({file, available: true})),
  ...props.legacyFiles.map(file => ({file, available: false})),
])
const fileId = (file: Json) => encodeURIComponent(file.id || file.fileId)

function typeLabel(file: Json) {
  const extension = /\.([a-z0-9]+)$/i.exec(String(file.name || ''))?.[1]?.toLowerCase()
  if (extension === 'html' || extension === 'htm') return 'HTML 网页'
  return extension ? `${extension.toUpperCase()} 文件` : '文件'
}
</script>

<template>
  <div v-if="entries.length" aria-label="本轮文件与成果" class="answer-artifacts">
    <div v-for="{ file, available } in entries" :key="file.id || file.fileId" class="answer-artifact">
      <span class="artifact-icon"><Icon name="FileText" :size="20" /></span>
      <div class="artifact-title"><strong>{{
          file.name || '成果文件'
        }}</strong><small>{{ available ? typeLabel(file) : '原件待迁移' }}</small></div>
      <template v-if="available">
        <a :href="`/api/files/${fileId(file)}/preview`" rel="noopener noreferrer" target="_blank" title="预览成果">
          <Icon :size="15" name="Eye"/>
          预览</a>
        <a :href="`/api/files/${fileId(file)}/download`" class="artifact-download" title="下载成果">
          <Icon :size="15" name="Download"/>
          下载</a>
      </template>
    </div>
  </div>
</template>

<style scoped>
.answer-artifacts {
  display: grid;
  gap: 9px;
  margin: 14px 0
}

.answer-artifact {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 13px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--surface);
  min-width: 0
}

.artifact-icon {
  display: grid;
  place-items: center;
  color: var(--text-secondary);
  flex-shrink: 0
}

.artifact-title {
  display: grid;
  gap: 5px;
  flex: 1;
  min-width: 0
}

.artifact-title strong {
  font-size: 13px;
  overflow-wrap: anywhere
}

.artifact-title small {
  font-size: 11px;
  color: var(--text-muted, var(--muted))
}

.answer-artifact a {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-height: 32px;
  padding: 0 9px;
  border: 1px solid var(--border);
  border-radius: 6px;
  font-size: 12px;
  color: var(--primary);
  white-space: nowrap
}

.answer-artifact .artifact-download {
  border-color: var(--primary);
  background: var(--primary);
  color: #fff
}
@media(max-width:600px){.answer-artifact{gap:8px;padding:10px;flex-wrap:wrap}.artifact-title{flex-basis:65%}.answer-artifact a{margin-left:2px}}
</style>
