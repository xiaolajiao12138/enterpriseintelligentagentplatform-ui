<script setup lang="ts">
// 以目录树、面包屑与当前目录列表浏览个人文件；路径只用于既有虚拟目录元数据。
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import Icon from '../components/Icon.vue'
import Pagination from '../components/Pagination.vue'
import PageState from '../components/PageState.vue'
import EmptyState from '../components/EmptyState.vue'
import Modal from '../components/Modal.vue'
import ConfirmAction from '../components/ConfirmAction.vue'
import { api, apiPage, report } from '../lib/api'
import { readPageState, writePageState } from '../lib/pageState'
import { uploadKnowledgeSelection } from '../lib/knowledgeUploads'
import type { KnowledgeUploadItem } from '../lib/knowledgeUploads'
import { formatDate } from '../lib/types'
import type { Json } from '../lib/types'
import { state, toast } from '../lib/state'
const pageStateUserId = String(state.actor?.userId || ''), pageStatePath = '/files'
const files = ref<Json[]>([]), folders = ref<Json[]>([]), loading = ref(false), error = ref('')
const page = ref(1), pageSize = ref(20), total = ref(0), searchText = ref('')
let requestGeneration = 0, searchTimer: ReturnType<typeof setTimeout> | undefined
const query = ref(''), directory = ref(''), uploading = ref(false), preview = ref<Json>(), uploadItems = ref<KnowledgeUploadItem[]>([])
// HTML可运行页内交互，但不与平台共享源；其他格式保留既有预览限制。
const previewSandbox = computed(() => /^text\/html(?:;|$)/i.test(preview.value?.mimeType || '') ? 'allow-scripts' : 'allow-same-origin')
const editing = ref<Json>(), displayName = ref(''), targetDirectory = ref(''), folderEditor = ref(false), editingFolder = ref<Json>()
const folderName = ref(''), folderParent = ref(''), expandedFolders = ref(new Set<string>())
const savingFile = ref(false), savingFolder = ref(false)
// 编辑器代次区分连续打开的表单，防止旧保存回包关闭或改写新表单。
let fileEditorGeneration = 0, folderEditorGeneration = 0
// 收起仅影响目录列表可见性，当前位置与文件选择保持不变。
const directoryOpen = ref(true)
const savedPageState = readPageState<{
  query: string; searchText: string; page: number; pageSize: number; view: string
  directory: string; expandedFolders: string[]; directoryOpen: boolean
}>(pageStateUserId, pageStatePath)
query.value = typeof savedPageState.query === 'string' ? savedPageState.query.trim() : ''
searchText.value = query.value
page.value = Number.isInteger(savedPageState.page) && savedPageState.page! > 0 ? savedPageState.page! : 1
pageSize.value = Number.isInteger(savedPageState.pageSize) && savedPageState.pageSize! > 0 ? savedPageState.pageSize! : 20
directory.value = typeof savedPageState.directory === 'string' ? savedPageState.directory : ''
expandedFolders.value = new Set(Array.isArray(savedPageState.expandedFolders) ? savedPageState.expandedFolders.filter(path => typeof path === 'string') : [])
directoryOpen.value = savedPageState.directoryOpen !== false
function savePageState() {
  writePageState(pageStateUserId, pageStatePath, {
    query: query.value.trim(), searchText: query.value.trim(), page: query.value.trim() !== searchText.value ? 1 : page.value, pageSize: pageSize.value,
    view: 'list', directory: directory.value, expandedFolders: [...expandedFolders.value], directoryOpen: directoryOpen.value,
  })
}
/** 根目录使用空路径，子目录通过最后一个分隔符确定直属父级。 */
const parentPath = (path: string) => path.includes('/') ? path.slice(0, path.lastIndexOf('/')) : ''
const matches = (text: string) => text.toLocaleLowerCase().includes(query.value.trim().toLocaleLowerCase())
const sortedFolders = computed(() => [...folders.value].sort((a, b) => a.name.localeCompare(b.name, 'zh-CN', { numeric: true })))
const currentFolder = computed(() => folders.value.find(folder => folder.path === directory.value))
const childFolders = computed(() => sortedFolders.value.filter(folder => parentPath(folder.path) === directory.value))
const visibleFolders = computed(() => childFolders.value.filter(folder => matches(folder.name)))
// 主区文件已按直属目录与关键词在服务端筛选，目录树仍使用完整获权导航数据。
const filtered = computed(() => files.value)
const breadcrumbs = computed(() => directory.value ? directory.value.split('/').map((name, index, parts) => ({ name, path: parts.slice(0, index + 1).join('/') })) : [])
const folderTargets = computed(() => sortedFolders.value.filter(folder => !editingFolder.value || (folder.path !== editingFolder.value.path && !folder.path.startsWith(`${editingFolder.value.path}/`))))
/** 按父子关系展开目录，收起后不把后代平铺到侧栏。 */
const folderTree = computed(() => {
  const children = new Map<string, Json[]>()
  for (const folder of sortedFolders.value) {
    const parent = parentPath(folder.path)
    children.set(parent, [...(children.get(parent) || []), folder])
  }
  const result: { folder: Json; depth: number; hasChildren: boolean }[] = []
  function visit(parent: string, depth: number) {
    for (const folder of children.get(parent) || []) {
      result.push({ folder, depth, hasChildren: children.has(folder.path) })
      if (expandedFolders.value.has(folder.path)) visit(folder.path, depth + 1)
    }
  }
  visit('', 0)
  return result
})
const bytes = (size: number) => size > 1048576 ? `${(size / 1048576).toFixed(1)} MB` : `${Math.ceil(size / 1024)} KB`
const referenceNames: Record<string, string> = { KNOWLEDGE_SOURCE: '知识原件', RUN_ATTACHMENT: '运行附件', ARTIFACT: '成果引用' }
const referenceLabels = (file: Json) => (file.referenceKinds || []).map((kind: string) => referenceNames[kind] || kind).join(' · ') || '个人上传'
const pageBytes = computed(() => files.value.reduce((sum, file) => sum + (Number(file.size) || 0), 0))
function fileFormat(file: Json) {
  const mime = String(file.mimeType || '').toLowerCase()
  const extension = String(file.name || '').split('.').at(-1)?.toUpperCase() || ''
  if (mime.includes('pdf')) return { label: 'PDF', icon: 'FileText' }
  if (mime.startsWith('image/')) return { label: extension || '图片', icon: 'File' }
  if (mime.startsWith('audio/')) return { label: extension || '音频', icon: 'AudioLines' }
  if (mime.startsWith('video/')) return { label: extension || '视频', icon: 'File' }
  if (mime.includes('spreadsheet') || mime.includes('excel')) return { label: extension || '表格', icon: 'FileText' }
  if (mime.includes('json') || mime.includes('javascript') || mime.includes('xml')) return { label: extension || '代码', icon: 'FileCode2' }
  return { label: extension && extension !== String(file.name || '').toUpperCase() ? extension : '文件', icon: 'FileText' }
}
// 刷新仅读取当前账号目录与入口，不枚举本地磁盘或其他用户文件。
async function reload() {
  const request = ++requestGeneration, path = directory.value
  loading.value = true; error.value = ''
  try {
    // 显式空directoryPath表示根目录，不省略为全目录搜索。
    const [result, tree] = await Promise.all([apiPage<Json>(`/files?directoryPath=${encodeURIComponent(path)}`, { page: page.value, pageSize: pageSize.value, q: searchText.value }), api<Json[]>('/file-folders')])
    if (request !== requestGeneration || directory.value !== path) return
    folders.value = tree; total.value = result.total
    if (path && !tree.some(folder => folder.path === path)) { navigate(''); return }
    if (page.value > Math.max(1, result.totalPages)) { page.value = Math.max(1, result.totalPages); return }
    files.value = result.items
  } catch (cause) { if (request === requestGeneration) { error.value = (cause as Error).message; report(cause) } }
  finally { if (request === requestGeneration) loading.value = false }
}
onMounted(reload)
watch(query, value => { clearTimeout(searchTimer); ++requestGeneration; searchTimer = setTimeout(() => { const text = value.trim(); if (searchText.value === text) { if (page.value === 1) void reload(); else page.value = 1 } else searchText.value = text }, 250) })
watch([directory, searchText, pageSize], () => { if (page.value === 1) void reload(); else page.value = 1 })
watch(page, reload)
watch([query, page, pageSize, directory, expandedFolders, directoryOpen], savePageState)
onUnmounted(() => { savePageState(); clearTimeout(searchTimer); ++requestGeneration })
/** 进入目录时展开其祖先并清除上一目录搜索，右侧始终只展示直属内容。 */
function navigate(path: string) {
  clearTimeout(searchTimer); directory.value = path; query.value = ''; searchText.value = ''
  const expanded = new Set(expandedFolders.value)
  path.split('/').forEach((_, index, parts) => expanded.add(parts.slice(0, index + 1).join('/')))
  expandedFolders.value = expanded
}
/** 折叠只影响侧栏展示，不改变正在浏览的目录。 */
function toggleFolder(path: string) {
  const expanded = new Set(expandedFolders.value)
  if (expanded.has(path)) expanded.delete(path); else expanded.add(path)
  expandedFolders.value = expanded
}
// 用户显式选择文件夹时浏览器提供相对路径；逐项传输失败继续并保留具体失败信息。
async function addFiles(event: Event) {
  const input = event.target as HTMLInputElement, parent = directory.value
  uploading.value = true
  try { const result = await uploadKnowledgeSelection([...(input.files || [])], parent, uploadItems.value); toast(`上传成功 ${result.succeeded} 个，失败 ${result.failed} 个`); await reload() } catch (cause) { report(cause) } finally { uploading.value = false; input.value = '' }
}
function editFile(file: Json) { ++fileEditorGeneration; savingFile.value = false; editing.value = file; displayName.value = file.name; targetDirectory.value = file.directoryPath || '' }
function closeFileEditor() { ++fileEditorGeneration; editing.value = undefined }
async function saveFile() {
  const file = editing.value
  if (!file || savingFile.value) return
  const generation = fileEditorGeneration, name = displayName.value, directoryPath = targetDirectory.value
  savingFile.value = true
  try {
    await api(`/files/${file.id}`, 'PUT', { name, directoryPath })
    if (generation === fileEditorGeneration && editing.value?.id === file.id) editing.value = undefined
    toast('文件名称与目录已更新')
    await reload()
  } catch (cause) { report(cause) }
  finally { if (generation === fileEditorGeneration) savingFile.value = false }
}
// 删除结果明确区分隐藏个人入口和撤回共享业务引用，避免误认知识索引已删除。
async function removeFile(file: Json) { try { const result = await api(`/files/${file.id}`, 'DELETE'); if (preview.value?.id === file.id) preview.value = undefined; toast(result.retainedForReferences ? '已移除个人入口；有知识、运行或成果引用的原件仍按原有权限保留' : '已逻辑删除个人文件，原预览和下载链接已失效'); await reload() } catch (cause) { report(cause) } }
/** 新文件夹默认建立在当前目录；重命名和移动仍复用原有目录接口。 */
function editFolder(folder?: Json) { ++folderEditorGeneration; savingFolder.value = false; editingFolder.value = folder; folderName.value = folder?.name || ''; folderParent.value = folder ? parentPath(folder.path) : directory.value; folderEditor.value = true }
function closeFolderEditor() { ++folderEditorGeneration; folderEditor.value = false; editingFolder.value = undefined }
async function saveFolder() {
  if (savingFolder.value) return
  const generation = folderEditorGeneration, folder = editingFolder.value, currentDirectory = directory.value
  const name = folderName.value, parent = folderParent.value
  const selected = folder?.path === currentDirectory
  const path = [parent, name].filter(Boolean).join('/')
  savingFolder.value = true
  try {
    const saved = await api<Json>(folder ? `/file-folders/${folder.id}` : '/file-folders', folder ? 'PUT' : 'POST', { path })
    if (generation === folderEditorGeneration && selected && directory.value === currentDirectory) navigate(saved.path)
    if (generation === folderEditorGeneration && editingFolder.value?.id === folder?.id) folderEditor.value = false
    toast('文件夹已保存'); await reload()
  } catch (cause) { report(cause) } finally { if (generation === folderEditorGeneration) savingFolder.value = false }
}
/** 移除当前目录后返回其父级，移除子目录时保留当前位置。 */
async function removeFolder(folder: Json) { try { await api(`/file-folders/${folder.id}`, 'DELETE'); if (directory.value === folder.path || directory.value.startsWith(`${folder.path}/`)) navigate(parentPath(folder.path)); toast('目录及其中的个人入口已移除；有业务引用的原件仍保留'); await reload() } catch (cause) { report(cause) } }
</script>
<template>
  <div class="page-heading files-heading"><div><span class="eyebrow">WORKSPACE FILES</span><h1>文件与成果</h1><p>按文件夹整理个人材料与运行成果</p></div><div class="button-row wrap files-primary-actions"><button class="button" @click="editFolder()"><Icon name="Plus" />新建文件夹</button><label class="button"><Icon name="FolderOpen" />上传文件夹<input class="visually-hidden" type="file" webkitdirectory multiple :disabled="uploading" @change="addFiles"></label><label class="button primary"><Icon :name="uploading ? 'LoaderCircle' : 'Upload'" :class="{ spin: uploading }" />{{ uploading ? '上传中…' : '上传文件' }}<input class="visually-hidden" type="file" multiple :disabled="uploading" @change="addFiles"></label></div></div>
  <div v-if="uploadItems.length" class="panel panel-content"><p class="hint">文件上传进度</p><div v-for="(item,index) in uploadItems" :key="index" class="personal-upload-item"><span>{{ item.path }} · {{ item.status }} · {{ item.progress }}%</span><progress :value="item.progress" max="100" /><small v-if="item.error" class="text-danger">{{ item.error }}</small></div></div>
  <div class="panel file-explorer" :class="{ 'directories-hidden': !directoryOpen }">
    <aside v-if="directoryOpen" class="explorer-sidebar">
      <div class="explorer-sidebar-title"><Icon name="Files" :size="17" /><strong>我的文件</strong><span>{{ folders.length }} 个目录</span></div>
      <nav class="folder-navigation" aria-label="文件夹目录">
        <button class="root-directory" :class="{ active: !directory }" :aria-current="!directory ? 'page' : undefined" @click="navigate('')"><Icon name="FolderOpen" :size="18" /><span>根目录</span></button>
        <div v-for="node in folderTree" :key="node.folder.id" class="directory-node" :class="{ active: directory === node.folder.path }" :style="{ paddingLeft: `${12 + node.depth * 16}px` }">
          <button v-if="node.hasChildren" class="directory-toggle" :aria-label="`${expandedFolders.has(node.folder.path) ? '收起' : '展开'}${node.folder.name}`" :aria-expanded="expandedFolders.has(node.folder.path)" @click="toggleFolder(node.folder.path)"><Icon name="ChevronRight" :size="13" :class="{ expanded: expandedFolders.has(node.folder.path) }" /></button><span v-else class="directory-toggle-spacer"></span>
          <button class="directory-link" :aria-current="directory === node.folder.path ? 'page' : undefined" :title="node.folder.path" @click="navigate(node.folder.path)"><Icon name="FolderOpen" :size="16" /><span>{{ node.folder.name }}</span></button>
        </div>
      </nav>
    </aside>
    <section class="explorer-main" aria-label="当前目录内容">
      <div class="explorer-location">
        <button class="icon-button" :aria-label="directoryOpen ? '收起文件目录' : '展开文件目录'" :title="directoryOpen ? '收起文件目录' : '展开文件目录'" :aria-expanded="directoryOpen" @click="directoryOpen = !directoryOpen"><Icon :name="directoryOpen ? 'PanelLeftClose' : 'PanelLeftOpen'" :size="17" /></button>
        <button class="icon-button" aria-label="返回上一级" :disabled="!directory" @click="navigate(parentPath(directory))"><Icon name="ArrowUp" :size="17" /></button>
        <nav class="directory-breadcrumbs" aria-label="当前位置"><ol><li><button :aria-current="!directory ? 'page' : undefined" @click="navigate('')"><Icon name="FolderOpen" :size="15" />根目录</button></li><li v-for="part in breadcrumbs" :key="part.path"><Icon name="ChevronRight" :size="13" /><button :aria-current="part.path === directory ? 'page' : undefined" :title="part.path" @click="navigate(part.path)">{{ part.name }}</button></li></ol></nav>
        <button class="icon-button" aria-label="刷新文件" :disabled="loading" @click="reload"><Icon name="RefreshCw" :size="17" :class="{ spin: loading }" /></button>
      </div>
      <div class="explorer-toolbar">
        <div class="search-input"><Icon name="Search" :size="16" /><input v-model="query" type="search" aria-label="搜索当前目录" placeholder="搜索当前目录的文件或文件夹"></div>
        <div v-if="currentFolder" class="button-row directory-actions"><button class="text-button" @click="editFolder(currentFolder)"><Icon name="Pencil" :size="14" />重命名 / 移动当前目录</button><ConfirmAction label="移除当前目录" message="移除此文件夹及所有子目录中的个人入口？有业务引用的原件仍保留，本操作不会撤回共享引用。" @confirm="removeFolder(currentFolder!)" /></div>
      </div>
      <PageState :loading="loading" :error="error" @retry="reload">
        <div v-if="!filtered.length && !visibleFolders.length" class="explorer-empty"><EmptyState :title="query.trim() ? '未找到匹配项目' : '此文件夹为空'" :description="query.trim() ? '请尝试其他名称或文件类型，搜索仅限当前目录。' : '在这里新建文件夹或上传文件。'" icon="FolderOpen"><button v-if="!query.trim()" class="button" @click="editFolder()"><Icon name="Plus" />新建文件夹</button></EmptyState></div>
        <div v-else class="explorer-contents">
          <div class="explorer-list" role="table" aria-label="当前目录项目">
            <div class="explorer-list-head" role="row"><span role="columnheader">名称</span><span role="columnheader">类型</span><span role="columnheader">大小</span><span role="columnheader">修改时间</span><span role="columnheader">操作</span></div>
            <div v-for="folder in visibleFolders" :key="`folder:${folder.id}`" class="explorer-entry folder-entry" role="row">
              <div class="entry-name" role="cell"><button class="folder-entry-main" :title="folder.path" @click="navigate(folder.path)"><span class="entry-icon folder-icon"><Icon name="FolderOpen" :size="22" /></span><span class="entry-copy"><strong>{{ folder.name }}</strong></span><Icon name="ChevronRight" :size="17" /></button></div>
              <span class="entry-type" role="cell" data-label="类型">文件夹</span><span class="entry-size" role="cell" data-label="大小">—</span><span class="entry-date" role="cell" data-label="修改时间">—</span>
              <div class="entry-actions folder-entry-actions" role="cell"><button class="text-button" @click="editFolder(folder)"><Icon name="Pencil" :size="14" />重命名 / 移动</button><ConfirmAction label="移除" :message="`移除文件夹「${folder.name}」及所有子目录中的个人入口？有业务引用的原件仍保留。`" @confirm="removeFolder(folder)" /></div>
            </div>
            <div v-for="file in filtered" :key="`file:${file.id}`" class="explorer-entry file-entry" role="row">
              <div class="entry-name" role="cell"><button class="file-entry-main" :title="file.name" @click="preview = file"><span class="entry-icon file-icon"><Icon :name="fileFormat(file).icon" :size="21" /></span><span class="entry-copy"><strong>{{ file.name }}</strong><small>{{ referenceLabels(file) }} · {{ file.category === 'ARTIFACT' ? '运行成果' : '上传原件' }}</small></span></button></div>
              <span class="entry-type format-label" role="cell" data-label="类型" :title="file.mimeType || '未知格式'">{{ fileFormat(file).label }}</span><span class="entry-size" role="cell" data-label="大小">{{ bytes(file.size || 0) }}</span><span class="entry-date" role="cell" data-label="修改时间">{{ file.updatedAt ? formatDate(file.updatedAt) : '—' }}</span>
              <div class="entry-actions file-entry-actions" role="cell"><button class="text-button" @click="preview = file"><Icon name="Eye" :size="15" />预览</button><a class="text-button" :href="`/api/files/${file.id}/download`"><Icon name="Download" :size="15" />下载</a><button class="text-button" @click="editFile(file)"><Icon name="Pencil" :size="15" />重命名 / 移动</button><ConfirmAction label="移除个人入口" :message="`移除「${file.name}」的个人入口？有业务引用时保留原件及原授权下载；无引用时原链接失效。`" @confirm="removeFile(file)">移除</ConfirmAction></div>
            </div>
          </div>
        </div>
      </PageState>
      <Pagination v-model:page="page" v-model:page-size="pageSize" :total="total" :loading="loading" />
      <footer class="explorer-status" aria-live="polite"><span>{{ childFolders.length }} 个直属文件夹 · {{ total }} 个文件<template v-if="query.trim()">匹配结果</template></span><span>本页 {{ filtered.length }} 个文件 · 合计 {{ bytes(pageBytes) }}</span></footer>
    </section>
  </div>
  <Modal v-if="editing" v-slot="{ close }" title="重命名 / 移动文件" :busy="savingFile" :draft="{ displayName, targetDirectory }" @close="closeFileEditor"><form @submit.prevent="saveFile"><fieldset :disabled="savingFile"><label class="field"><span>文件名称</span><input v-model="displayName" required maxlength="240"></label><label class="field"><span>目标文件夹</span><UiSelect v-model="targetDirectory"><option value="">根目录</option><option v-for="folder in sortedFolders" :key="folder.id" :value="folder.path">根目录 / {{ folder.path }}</option></UiSelect></label><div class="editor-actions"><button class="button" type="button" @click="close">取消</button><button class="button primary" :disabled="savingFile">{{ savingFile ? '保存中…' : '保存' }}</button></div></fieldset></form></Modal>
  <Modal v-if="folderEditor" v-slot="{ close }" :title="editingFolder ? '重命名 / 移动文件夹' : '新建文件夹'" :busy="savingFolder" :draft="{ folderName, folderParent }" @close="closeFolderEditor"><form @submit.prevent="saveFolder"><fieldset :disabled="savingFolder"><label class="field"><span>文件夹名称</span><input v-model="folderName" required placeholder="例如：项目资料"></label><label class="field"><span>所在位置</span><UiSelect v-model="folderParent"><option value="">根目录</option><option v-for="folder in folderTargets" :key="folder.id" :value="folder.path">根目录 / {{ folder.path }}</option></UiSelect></label><div class="editor-actions"><button class="button" type="button" @click="close">取消</button><button class="button primary" :disabled="savingFolder">{{ savingFolder ? '保存中…' : '保存' }}</button></div></fieldset></form></Modal>
  <Modal v-if="preview" :title="preview.name" wide @close="preview = undefined"><div class="preview-toolbar"><span class="text-muted">{{ preview.mimeType }}</span><a class="button small" :href="`/api/files/${preview.id}/download`"><Icon name="Download" :size="15" />下载文件</a><a class="text-button" :href="`/api/files/${preview.id}/preview`" target="_blank" rel="noopener">在新窗口打开</a></div><img v-if="preview.mimeType?.startsWith('image/')" class="image-preview" :src="`/api/files/${preview.id}/preview`" :alt="preview.name"><audio v-else-if="preview.mimeType?.startsWith('audio/')" :src="`/api/files/${preview.id}/preview`" controls /><video v-else-if="preview.mimeType?.startsWith('video/')" class="image-preview" :src="`/api/files/${preview.id}/preview`" controls /><iframe v-else class="file-preview" :src="`/api/files/${preview.id}/preview`" :title="preview.name" :sandbox="previewSandbox"></iframe></Modal>
</template>
<style scoped>
/* 文件夹定位与文件清单各自收缩，长名称始终留在主内容宽度内。 */
.files-heading { margin-bottom: 18px; }
.files-primary-actions { gap: 8px; }
.files-primary-actions .button { min-height: 42px; }
.files-primary-actions label:focus-within { outline: 2px solid var(--primary); outline-offset: 3px; }
.file-explorer { display: grid; grid-template-columns: 230px minmax(0, 1fr); min-height: 520px; overflow: hidden; border-radius: 8px; }
.file-explorer.directories-hidden { grid-template-columns: minmax(0, 1fr); }
.explorer-sidebar { min-width: 0; background: var(--soft); border-right: 1px solid var(--border); }
.explorer-sidebar-title { display: flex; align-items: center; gap: 8px; padding: 20px 16px 13px; color: var(--text-secondary); font-size: 13px; }
.explorer-sidebar-title > svg { color: var(--primary-ink); }
.explorer-sidebar-title span { margin-left: auto; color: var(--muted); font-size: 11px; white-space: nowrap; }
.folder-navigation { padding: 0 8px 16px; overflow: auto; max-height: 620px; }
.root-directory, .directory-link { display: flex; align-items: center; gap: 8px; min-width: 0; background: transparent; color: var(--text-secondary); text-align: left; font-size: 13px; }
.root-directory { width: 100%; min-height: 42px; padding: 8px 12px; margin-bottom: 4px; border-radius: 6px; }
.root-directory > svg, .directory-link > svg { flex: none; color: var(--accent-ink); }
.root-directory.active, .directory-node.active { background: var(--primary-soft); }
.root-directory.active, .directory-node.active .directory-link { color: var(--primary-ink); font-weight: 600; }
.directory-node { display: flex; align-items: center; min-height: 42px; padding-right: 5px; border-radius: 6px; }
.root-directory:hover, .directory-node:hover { background: color-mix(in srgb, var(--primary) 8%, var(--surface)); }
.directory-toggle, .directory-toggle-spacer { width: 36px; height: 44px; flex: none; }
.directory-toggle { display: grid; place-items: center; padding: 0; background: transparent; color: var(--muted); }
.directory-toggle svg { transition: transform .15s; }
.directory-toggle svg.expanded { transform: rotate(90deg); }
.directory-link { flex: 1; min-height: 44px; padding: 6px 2px; }
.directory-link > span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.explorer-main { min-width: 0; display: flex; flex-direction: column; }
.explorer-location { display: flex; align-items: center; gap: 7px; min-width: 0; padding: 12px 17px; border-bottom: 1px solid var(--border); }
.explorer-location > .icon-button { flex: none; min-width: 42px; min-height: 42px; }
.directory-breadcrumbs { flex: 1; min-width: 0; overflow-x: auto; }
.directory-breadcrumbs ol { display: flex; align-items: center; width: max-content; margin: 0; padding: 0; list-style: none; }
.directory-breadcrumbs li { display: flex; align-items: center; gap: 4px; color: var(--muted); }
.directory-breadcrumbs button { display: flex; align-items: center; gap: 6px; min-height: 40px; padding: 7px 8px; border-radius: 5px; background: transparent; color: var(--muted); white-space: nowrap; font-size: 13px; }
.directory-breadcrumbs button:hover { background: var(--soft); color: var(--primary-ink); }
.directory-breadcrumbs button[aria-current=page] { color: var(--text); font-weight: 600; }
.explorer-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; padding: 14px 20px; border-bottom: 1px solid var(--border); }
.explorer-toolbar .search-input { flex: 1 1 260px; min-width: 0; max-width: 390px; min-height: 42px; }
.directory-actions { gap: 8px; flex-wrap: wrap; }
.directory-actions .text-button { display: inline-flex; align-items: center; gap: 5px; min-height: 42px; padding: 5px 2px; font-size: 12px; }
.directory-actions :deep(.button) { min-height: 42px; }
.explorer-contents { min-width: 0; container: file-entries / inline-size; }
.explorer-list { min-width: 0; }
.explorer-list-head, .explorer-entry { display: grid; grid-template-columns: minmax(170px, 1fr) 68px 60px 145px 300px; align-items: center; gap: 10px; min-width: 0; padding-inline: 20px; }
.explorer-list-head { min-height: 40px; border-bottom: 1px solid var(--border); background: var(--soft); color: var(--muted); font-size: 11px; font-weight: 600; }
.explorer-entry { min-height: 64px; padding-block: 8px; border-bottom: 1px solid var(--border); color: var(--text-secondary); font-size: 12px; }
.explorer-entry:hover { background: var(--soft); }
.entry-name, .entry-type, .entry-size, .entry-date { min-width: 0; overflow-wrap: anywhere; }
.entry-size, .entry-date { color: var(--muted); font-variant-numeric: tabular-nums; }
.entry-actions { display: flex; align-items: center; gap: 4px 8px; flex-wrap: wrap; min-width: 0; }
.entry-actions .text-button { display: inline-flex; align-items: center; gap: 5px; min-height: 40px; padding: 4px 0; font-size: 12px; }
.entry-actions :deep(.button) { min-height: 40px; }
.folder-entry-main, .file-entry-main { display: flex; align-items: center; gap: 10px; min-width: 0; width: 100%; background: transparent; color: var(--text); text-align: left; }
.folder-entry-main, .file-entry-main { min-height: 44px; padding: 0; }
.folder-entry-main > svg:last-child { flex: none; margin-left: auto; color: var(--muted); }
.entry-copy { display: block; min-width: 0; }
.entry-copy strong { display: block; overflow-wrap: anywhere; font-size: 13px; font-weight: 600; line-height: 1.45; }
.entry-copy small { display: block; margin-top: 3px; color: var(--muted); font-size: 11px; line-height: 1.45; overflow-wrap: anywhere; }
.folder-entry-main:hover strong, .file-entry-main:hover strong { color: var(--primary-ink); }
.entry-icon { display: grid; place-items: center; flex: none; width: 38px; height: 42px; border-radius: 6px; }
.folder-icon { background: var(--accent-soft); color: var(--accent-ink); }
.file-icon { background: var(--primary-soft); color: var(--primary-ink); }
.format-label { color: var(--text-secondary); font-weight: 600; }
.explorer-status { display: flex; justify-content: space-between; gap: 8px 18px; flex-wrap: wrap; margin-top: auto; padding: 13px 20px; border-top: 1px solid var(--border); color: var(--muted); font-size: 12px; font-variant-numeric: tabular-nums; }
.explorer-empty :deep(.empty-state) { padding-block: 64px; }
.explorer-empty :deep(.button) { margin-top: 14px; }
.personal-upload-item { display: grid; gap: 4px; margin-bottom: 10px; overflow-wrap: anywhere; }
.personal-upload-item progress { width: 100%; height: 8px; }
@container file-entries (max-width: 830px) {
  .explorer-list-head { position: absolute; width: 1px; height: 1px; min-height: 0; padding: 0; overflow: hidden; clip: rect(0, 0, 0, 0); white-space: nowrap; border: 0; }
  .explorer-entry { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 4px 12px; padding: 10px 16px; }
  .entry-name, .entry-date, .entry-actions { grid-column: 1 / -1; }
  .entry-type::before, .entry-size::before, .entry-date::before { content: attr(data-label) ' '; color: var(--muted); font-weight: 400; }
  .entry-actions { padding-left: 48px; }
}
@media (max-width: 1100px) { .file-explorer { grid-template-columns: 190px minmax(0, 1fr); } }
@media (max-width: 760px) {
  .file-explorer { grid-template-columns: minmax(0, 1fr); }
  .explorer-sidebar { border-right: 0; border-bottom: 1px solid var(--border); }
  .explorer-sidebar-title { padding: 13px 14px 8px; }
  .folder-navigation { max-height: 185px; padding-bottom: 10px; }
  .explorer-location { padding: 8px 10px; gap: 3px; }
  .explorer-toolbar { padding: 12px; }
  .explorer-toolbar .search-input { max-width: none; }
  .explorer-entry { padding-inline: 12px; }
  .explorer-status { padding: 12px; }
}
@media (max-width: 480px) {
  .files-primary-actions { width: 100%; }
  .files-primary-actions .button { justify-content: center; flex: 1 1 auto; min-height: 44px; }
  .entry-actions { gap: 4px 12px; }
  .directory-breadcrumbs button { font-size: 12px; padding-inline: 5px; }
}
</style>
