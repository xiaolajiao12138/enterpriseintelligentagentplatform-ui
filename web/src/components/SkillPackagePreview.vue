<script setup lang="ts">
import {computed, onBeforeUnmount, onMounted, ref} from 'vue'
import Icon from './Icon.vue'
import Modal from './Modal.vue'
import PageState from './PageState.vue'
import EmptyState from './EmptyState.vue'
import {api, download, report} from '../lib/api'
import type {Resource} from '../lib/types'

interface SkillFile {
  path: string;
  size: number
}

interface SkillPackage {
  versionId: string;
  skillPath: string;
  files: SkillFile[]
}

interface SkillFilePreview extends SkillFile {
  previewable: boolean;
  content?: string;
  reason?: string
}

interface SkillTreeEntry {
  path: string;
  name: string;
  folder: boolean;
  depth: number
}

const props = defineProps<{ resource: Resource }>()
defineEmits<{ close: [] }>()
const manifest = ref<SkillPackage>(), preview = ref<SkillFilePreview>(), selectedPath = ref('')
const loading = ref(false), error = ref(''), fileLoading = ref(false), fileError = ref(''), downloading = ref(false)
const collapsedFolders = ref(new Set<string>())
let packageRequest = 0, fileRequest = 0
const endpoint = `/skills/${encodeURIComponent(props.resource.id)}`
const fileSize = (size: number) => size < 1024 ? `${size} B` : size < 1024 * 1024 ? `${(size / 1024).toFixed(1)} KiB` : `${(size / 1024 / 1024).toFixed(1)} MiB`
const sourceContent = computed(() => (preview.value?.content || '').replace(/\r\n?/g, '\n'))
const lineNumbers = computed(() => Array.from({length: sourceContent.value.split('\n').length}, (_, index) => index + 1).join('\n'))
/** 沿用文件与成果的父子目录展开方式，文件夹排在同级文件之前。 */
const fileTree = computed(() => {
  const children = new Map<string, SkillTreeEntry[]>(), folders = new Set<string>()
  for (const file of manifest.value?.files || []) {
    const parts = file.path.split('/')
    for (let depth = 0; depth < parts.length; depth++) {
      const path = parts.slice(0, depth + 1).join('/'), parent = parts.slice(0, depth).join('/'),
          folder = depth < parts.length - 1
      if (folder && folders.has(path)) continue
      if (folder) folders.add(path)
      children.set(parent, [...(children.get(parent) || []), {path, name: parts[depth]!, folder, depth}])
    }
  }
  const result: SkillTreeEntry[] = []

  function visit(parent: string) {
    const entries = (children.get(parent) || []).sort((a, b) => Number(b.folder) - Number(a.folder) || a.name.localeCompare(b.name, 'zh-CN', {numeric: true}))
    for (const entry of entries) {
      result.push(entry)
      if (entry.folder && !collapsedFolders.value.has(entry.path)) visit(entry.path)
    }
  }

  visit('')
  return result
})

function toggleFolder(path: string) {
  if (collapsedFolders.value.has(path)) collapsedFolders.value.delete(path); else collapsedFolders.value.add(path)
}

async function loadPackage() {
  if (!props.resource.config?.skillVersionId) return
  const request = ++packageRequest
  ++fileRequest;
  manifest.value = undefined;
  preview.value = undefined;
  selectedPath.value = '';
  loading.value = true;
  error.value = ''
  try {
    const result = await api<SkillPackage>(`${endpoint}/files`)
    if (request !== packageRequest) return
    manifest.value = result
    const path = result.skillPath || result.files[0]?.path
    if (path) void loadFile(path)
  } catch (cause) {
    if (request === packageRequest) {
      error.value = (cause as Error).message;
      report(cause)
    }
  } finally {
    if (request === packageRequest) loading.value = false
  }
}

/** 文件切换只接收最后一次请求，始终读取已打开的包版本。 */
async function loadFile(path: string) {
  if (!manifest.value) return
  const request = ++fileRequest
  selectedPath.value = path;
  preview.value = undefined;
  fileLoading.value = true;
  fileError.value = ''
  const params = new URLSearchParams({path, versionId: manifest.value.versionId})
  try {
    const result = await api<SkillFilePreview>(`${endpoint}/file?${params}`)
    if (request === fileRequest) preview.value = result
  } catch (cause) {
    if (request === fileRequest) {
      fileError.value = (cause as Error).message;
      report(cause)
    }
  } finally {
    if (request === fileRequest) fileLoading.value = false
  }
}

async function downloadPackage() {
  if (!manifest.value || downloading.value) return
  downloading.value = true
  try {
    await download(`${endpoint}/package?${new URLSearchParams({versionId: manifest.value.versionId})}`, `${props.resource.name}.zip`)
  } catch (cause) {
    report(cause)
  } finally {
    downloading.value = false
  }
}

onMounted(loadPackage)
onBeforeUnmount(() => {
  ++packageRequest;
  ++fileRequest
})
</script>

<template>
  <Modal :title="`${resource.name} · Skill 文件`" wide @close="$emit('close')">
    <PageState :loading="loading" :error="error" @retry="loadPackage">
      <EmptyState v-if="!manifest?.files.length" title="尚未导入 Skill 包"
                  description="导入包含 SKILL.md 的 ZIP 包后，可在这里预览文件和下载完整压缩包。" icon="PackageOpen"/>
      <template v-else>
        <div class="preview-toolbar">
          <span class="text-muted">{{ manifest.files.length }} 个文件</span>
          <button type="button" class="button small" :disabled="downloading" @click="downloadPackage">
            <Icon :name="downloading ? 'LoaderCircle' : 'Download'" :class="{ spin: downloading }" :size="16"/>
            {{ downloading ? '下载中…' : '下载压缩包' }}
          </button>
        </div>
        <div class="skill-package-layout">
          <nav class="skill-file-list" aria-label="Skill 包文件">
            <button v-for="node in fileTree" :key="`${node.folder ? 'folder' : 'file'}:${node.path}`" type="button"
                    :class="{ selected: !node.folder && selectedPath === node.path }"
                    :style="{ paddingLeft: `${8 + node.depth * 16}px` }"
                    :aria-current="!node.folder && selectedPath === node.path ? 'true' : undefined"
                    :aria-expanded="node.folder ? !collapsedFolders.has(node.path) : undefined"
                    :aria-label="node.folder ? `${collapsedFolders.has(node.path) ? '展开' : '收起'} ${node.name}` : undefined"
                    :title="node.path" @click="node.folder ? toggleFolder(node.path) : loadFile(node.path)">
              <Icon v-if="node.folder" name="ChevronRight" class="skill-directory-toggle"
                    :class="{ expanded: !collapsedFolders.has(node.path) }" :size="13"/>
              <span v-else class="skill-directory-spacer"></span>
              <Icon :name="node.folder ? 'FolderOpen' : 'FileText'"
                    :class="node.folder ? 'skill-folder-icon' : 'skill-file-icon'" :size="16"/>
              <span class="skill-entry-name">{{ node.name }}</span>
            </button>
          </nav>
          <section class="skill-file-preview" aria-label="文件内容" :aria-busy="fileLoading">
            <header><strong>{{ selectedPath }}</strong><span v-if="preview">{{
                fileSize(preview.size)
              }}</span><span>只读</span></header>
            <PageState :loading="fileLoading" :error="fileError" @retry="loadFile(selectedPath)">
              <template v-if="preview?.previewable">
                <div v-if="preview.content" class="skill-source" role="region" tabindex="0"
                     :aria-label="`${selectedPath} 文件原文`">
                  <div class="skill-source-inner">
                    <pre class="skill-line-numbers" aria-hidden="true">{{ lineNumbers }}</pre>
                    <pre class="skill-source-code"><code>{{ sourceContent }}</code></pre>
                  </div>
                </div>
                <p v-else class="skill-preview-note">此文件为空。</p>
              </template>
              <p v-else-if="preview" class="skill-preview-note">{{
                  preview.reason || '此文件不支持文本预览，请下载压缩包查看。'
                }}</p>
            </PageState>
          </section>
        </div>
      </template>
    </PageState>
  </Modal>
</template>

<style scoped>
.preview-toolbar {
  flex-wrap: wrap;
  font-size: 13px;
}

.skill-package-layout {
  display: grid;
  grid-template-columns:220px minmax(0, 1fr);
  height: 60vh;
  min-height: 320px;
  border: 1px solid var(--border);
  border-radius: 6px;
  overflow: hidden;
}

.skill-file-list {
  min-width: 0;
  padding: 8px;
  background: var(--surface);
  border-right: 1px solid var(--border);
  overflow: auto;
}

.skill-file-list button {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  padding: 6px 8px;
  min-height: 32px;
  text-align: left;
  border-radius: 4px;
  background: transparent;
  color: var(--text-secondary);
}

.skill-file-list button:hover {
  background: var(--soft);
}

.skill-file-list button.selected {
  background: var(--primary-soft);
  color: var(--primary-ink);
}

.skill-file-list svg, .skill-directory-spacer {
  flex-shrink: 0;
}

.skill-entry-name {
  min-width: 0;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  font-size: 12px;
}

.skill-directory-spacer {
  width: 13px;
}

.skill-directory-toggle {
  color: var(--muted);
}

.skill-directory-toggle.expanded {
  transform: rotate(90deg);
}

.skill-folder-icon {
  color: var(--accent-ink);
}

.skill-file-icon {
  color: var(--primary-ink);
}

.skill-file-preview {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  background: var(--surface);
}

.skill-file-preview header {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  flex-shrink: 0;
  gap: 8px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border);
  font-size: 12px;
}

.skill-file-preview header strong {
  min-width: 0;
  flex: 1;
  overflow-wrap: anywhere;
  font-weight: 500;
}

.skill-file-preview header span {
  color: var(--muted);
}

.skill-source {
  flex: 1;
  min-height: 0;
  overflow: auto;
  font: 13px/24px ui-monospace, SFMono-Regular, Consolas, monospace;
  tab-size: 4;
}

.skill-source-inner {
  display: flex;
  align-items: stretch;
  width: max-content;
  min-width: 100%;
  min-height: 100%;
}

.skill-source pre {
  margin: 0;
  font: inherit;
  white-space: pre;
}

.skill-line-numbers {
  position: sticky;
  left: 0;
  z-index: 1;
  min-width: 4ch;
  padding: 14px 10px;
  border-right: 1px solid var(--border);
  background: var(--soft);
  color: var(--muted);
  text-align: right;
  user-select: none;
}

.skill-source-code {
  flex: 1;
  padding: 14px 16px;
}

.skill-preview-note {
  padding: 24px 16px;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.8;
}

@media (max-width: 700px) {
  .skill-package-layout {
    grid-template-columns:minmax(0, 1fr);
    height: auto;
    min-height: 0;
  }

  .skill-file-list {
    max-height: 180px;
    border-right: 0;
    border-bottom: 1px solid var(--border);
  }

  .skill-file-list button {
    min-height: 44px;
  }

  .skill-file-preview {
    height: 40vh;
    min-height: 220px;
  }
}
</style>
