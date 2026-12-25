#!/usr/bin/env node
/** 定向验证资源SFC语法和真实导入/向导纯函数；不构建全工程、不连接服务或持久化数据库。 */
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'
import vm from 'node:vm'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const require = createRequire(path.join(root, 'web/package.json'))
const vue = require('@vue/compiler-sfc'), runtime = require('vue'), ts = require('typescript')
const results = []
function check(name, task) { task(); results.push({ name, status: 'PASS' }); console.log('PASS', name) }
function component(file) { const source = fs.readFileSync(path.join(root, file), 'utf8'); const parsed = vue.parse(source, { filename: file }); assert.equal(parsed.errors.length, 0, `${file}: parse errors`); return parsed.descriptor }
function exported(file) { const code = ts.transpileModule(component(file).script.content, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText; const exports = {}; vm.runInNewContext(code, { exports, URL }); return exports }
/** 执行组件真实setup及Vue watcher，以记录API和焦点桩隔离浏览器、后端与持久化。 */
function setup(file, props = {}, options = {}) {
  let script = component(file).scriptSetup.content
  const ast = ts.createSourceFile(file + '.ts', script, ts.ScriptTarget.Latest, true)
  for (const node of [...ast.statements].reverse()) if (ts.isImportDeclaration(node)) script = script.slice(0, node.getFullStart()) + script.slice(node.end)
  const route = runtime.reactive({ params: { type: 'AGENT' }, query: {} }), emitted = [], focused = [], calls = [], notices = []
  const context = vm.createContext({ ...runtime, JSON, Map, Set, Object, String, Array, Promise, AbortController,
    defineProps: () => props, defineEmits: () => ((event, value) => emitted.push({ event, value })),
    onMounted() {}, useRoute: () => route, useRouter: () => ({ push() {} }),
    useLoad: () => ({ data: runtime.ref([]), loading: runtime.ref(true), error: runtime.ref(''), reload: async () => {} }),
    visibleResources: async () => [], api: async (...args) => { calls.push(args); return options.api ? options.api(...args) : [] }, report: error => { if (options.report) options.report(error); else throw error }, toast: (...args) => notices.push(args),
    state: { actor: { userId: 'reader', orgIds: ['group'] } }, can: (resource, action) => !!resource?.actions?.includes(action),
    document: { getElementById: id => ({ scrollIntoView: () => focused.push({ id, action: 'scroll' }), focus: () => focused.push({ id, action: 'focus' }) }) },
    resourceTypes: [], typeLabel: value => value, changedDraftFields, formatDate: value => value, pretty: value => JSON.stringify(value)
  })
  vm.runInContext(ts.transpileModule(script, { compilerOptions: { module: ts.ModuleKind.None, target: ts.ScriptTarget.ES2022 } }).outputText, context)
  return { run: code => vm.runInContext(code, context), route, emitted, focused, calls, notices }
}
const { previewMcpServers } = exported('web/src/components/McpImport.vue')
const { modelConnection } = exported('web/src/components/ModelWizard.vue')
const { changedDraftFields } = exported('web/src/views/ResourcesView.vue')
const preview = servers => previewMcpServers(JSON.stringify({ mcpServers: servers }))
for (const file of ['web/src/components/ResourceEditor.vue', 'web/src/components/ModelWizard.vue', 'web/src/components/McpImport.vue', 'web/src/views/ResourcesView.vue']) check(`sfc-compile-${path.basename(file)}`, () => {
  const descriptor = component(file)
  const compiled = vue.compileScript(descriptor, { id: path.basename(file), inlineTemplate: true })
  const result = ts.transpileModule(compiled.content, { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 }, reportDiagnostics: true })
  assert.equal((result.diagnostics || []).filter(item => item.category === ts.DiagnosticCategory.Error).length, 0)
})
check('mcp-http-sse-normalization', () => { const entries = preview({ a: { type: 'http', url: 'https://example.test/mcp', headers: { Accept: 'application/json' } }, b: { type: 'sse', url: 'https://example.test/sse' } }); assert.equal(entries[0].issues.length, 0); assert.equal(entries[0].config.transport, 'STREAMABLE_HTTP'); assert.equal(entries[1].config.transport, 'SSE') })
check('mcp-stdio-fixed-version-and-secret-references', () => { const entry = preview({ a: { transport: 'stdio', scriptVersionId: 'published-version', arguments: ['--readonly'], environmentRefs: { API_TOKEN: 'FILE:fixture' } } })[0]; assert.equal(entry.issues.length, 0); assert.equal(entry.config.scriptVersionId, 'published-version') })
check('mcp-command-env-unknown-blocked-and-not-dropped', () => { for (const field of ['command', 'args', 'env', 'cwd', 'unknownProperty']) { const entry = preview({ a: { url: 'https://example.test/mcp', [field]: 'synthetic' } })[0]; assert(entry.issues.some(issue => issue.includes(field))); assert.equal(Object.keys(entry.config).length, 0) } })
check('mcp-plaintext-credentials-blocked-without-value-in-preview', () => { for (const key of ['Authorization', 'X-API-Key', 'access_token', 'client_secret']) { const entry = preview({ a: { url: 'https://example.test/mcp', headers: { [key]: 'synthetic-secret-probe' } } })[0]; assert(entry.issues.length); assert(!JSON.stringify(entry).includes('synthetic-secret-probe')) } })
check('mcp-url-credentials-blocked', () => { for (const url of ['https://user:synthetic@example.test/mcp', 'https://example.test/mcp?access_token=synthetic']) assert(preview({ a: { url } })[0].issues.length) })
check('mcp-missing-version-and-unconsumed-fields-blocked', () => { assert(preview({ a: { type: 'stdio' } })[0].issues.length); assert(preview({ a: { type: 'stdio', scriptVersionId: 'fixed', credentialRef: 'FILE:synthetic' } })[0].issues.length); assert(preview({ a: { type: 'http', url: 'https://example.test/mcp', environmentRefs: {} } })[0].issues.length) })
check('mcp-invalid-root-shapes-and-timeout-rejected', () => { for (const value of ['{}', '[]', '{"mcpServers":[]}']) assert.throws(() => previewMcpServers(value)); for (const timeout of [0, 601, '30']) assert(preview({ a: { url: 'https://example.test/mcp', timeout } })[0].issues.length) })
check('mcp-partial-preview-keeps-valid-entry', () => { const result = preview({ ok: { url: 'https://example.test/mcp' }, blocked: { command: 'synthetic' } }); assert.equal(result[0].issues.length, 0); assert(result[1].issues.length) })
check('model-openai-compatible-presets', () => { for (const profile of ['OPENAI', 'DEEPSEEK', 'DASHSCOPE_COMPATIBLE', 'CUSTOM']) assert.equal(modelConnection(profile).protocol, 'OPENAI_COMPATIBLE') })
check('model-dashscope-adapters-match-runtime-fields', () => { const rerank = modelConnection('DASHSCOPE_RERANK'), asr = modelConnection('DASHSCOPE_ASR'), tts = modelConnection('DASHSCOPE_TTS'); assert.equal(rerank.rerankProtocol, 'DASHSCOPE'); assert.equal(rerank.capabilities.join(), 'RERANK'); assert.equal(asr.asrProtocol, 'DASHSCOPE_CHAT_AUDIO'); assert(asr.baseUrl.endsWith('/compatible-mode/v1')); assert.equal(tts.ttsProtocol, 'DASHSCOPE'); assert(tts.baseUrl.endsWith('/api/v1')) })
check('draft-comparison-ignores-object-order-and-runtime-metadata', () => { assert.equal(changedDraftFields({ config: { a: 1, b: 2 }, status: 'DRAFT' }, { config: { b: 2, a: 1 }, status: 'PUBLISHED' }).length, 0) })
check('draft-comparison-tracks-all-requested-metadata', () => { for (const key of ['category', 'tags', 'emoji', 'versionNotes', 'ownerOrgId', 'config', 'bindings', 'explicitBindings']) assert(changedDraftFields({ [key]: 'new' }, { [key]: 'old' }).includes(key)) })
const editor = setup('web/src/components/ResourceEditor.vue', { resource: { id: 'agent', type: 'AGENT', name: '编辑资源', ownerOrgId: 'group', config: { modelId: 'old-model' }, bindings: ['old-model', 'extra'], explicitBindings: ['extra'], recordVersion: 2 } })
check('editor-submits-only-explicit-bindings-and-preserves-lock', () => { editor.run("form.config.modelId = 'new-model'; submit()"); const payload = editor.emitted[0].value; assert.equal(payload.config.modelId, 'new-model'); assert.equal(payload.explicitBindings.join(), 'extra'); assert(!Object.hasOwn(payload, 'bindings')); assert.equal(payload.recordVersion, 2) })
check('editor-keeps-explicit-choice-overlapping-automatic-binding', () => { editor.run("form.explicitBindings = ['old-model']; submit()"); assert.equal(editor.emitted[1].value.explicitBindings.join(), 'old-model') })
check('resource-editor-key-remounts-form-for-new-route-target', () => { assert(component('web/src/views/ResourcesView.vue').template.content.includes(':key="editing?.id || \'new-resource\'"')) })
const catalog = setup('web/src/views/ResourcesView.vue')
catalog.run("resources.value = [{id:'view-a',type:'AGENT',name:'查看A',actions:['VIEW']},{id:'edit-b',type:'AGENT',name:'编辑B',actions:['EDIT']},{id:'use-c',type:'AGENT',name:'使用C',actions:['USE']},{id:'assign-d',type:'AGENT',name:'分配D',actions:['ASSIGN']},{id:'flow',type:'WORKFLOW',name:'流程',actions:['EDIT']}]")
catalog.route.query.resource = 'view-a'
await runtime.nextTick()
check('resource-link-waits-for-authorized-directory', () => { assert.equal(catalog.run('editor.value'), false) })
catalog.run('loading.value = false')
await runtime.nextTick()
check('resource-link-opens-exact-view-target-readonly', () => { assert(catalog.run("editor.value && editing.value.id === 'view-a' && readonly.value")) })
catalog.route.query.resource = 'edit-b'
await runtime.nextTick()
check('resource-link-reacts-to-query-change-with-edit-permission', () => { assert(catalog.run("editor.value && editing.value.id === 'edit-b' && !readonly.value")) })
catalog.run("query.value='does-not-match'; category.value='hidden'; onlyMine.value=true; onlyFavorites.value=true")
catalog.route.query.resource = 'use-c'
// VM中的异步watcher跨执行上下文恢复，额外让出一次事件循环以观察真实nextTick后的DOM行为。
await runtime.nextTick(); await new Promise(resolve => setImmediate(resolve))
check('use-resource-link-clears-filters-focuses-card-without-editor', () => { assert(catalog.run("!editor.value && focusedResourceId.value === 'use-c' && !query.value && category.value === 'ALL' && !onlyMine.value && !onlyFavorites.value && !!routeResourceNotice.value")); assert(catalog.focused.some(item => item.id === 'catalog-resource-use-c' && item.action === 'focus')) })
catalog.route.query.resource = 'assign-d'
await runtime.nextTick(); await new Promise(resolve => setImmediate(resolve))
check('other-authorized-actions-only-focus-card', () => { assert(catalog.run("!editor.value && focusedResourceId.value === 'assign-d'")) })
catalog.run("modelWizard.value=true; mcpImport.value=true; versionResource.value=resources.value[0]; packageKind.value='skill'; debug.value=resources.value[0]")
catalog.route.query.resource = 'unknown'
await runtime.nextTick()
check('unknown-or-unavailable-resource-reports-error-without-fallback', () => { assert(catalog.run("!!routeResourceError.value && !editing.value && !editor.value && !focusedResourceId.value && !modelWizard.value && !mcpImport.value && !versionResource.value && !packageKind.value && !debug.value")) })
for (const query of ['', ['view-a', 'edit-b'], null]) {
  catalog.route.query.resource = query
  await runtime.nextTick()
  check(`invalid-resource-query-${JSON.stringify(query)}-is-explicit-error`, () => { assert(catalog.run('!!routeResourceError.value && !editor.value && !focusedResourceId.value')) })
}
catalog.route.query.resource = 'flow'
await runtime.nextTick()
check('resource-type-mismatch-is-explicit-error', () => { assert(catalog.run('!!routeResourceError.value && !editor.value')) })
catalog.route.params.type = 'WORKFLOW'
await runtime.nextTick()
check('resource-link-reacts-to-directory-type-change', () => { assert(catalog.run("editor.value && editing.value.id === 'flow' && !readonly.value && !routeResourceError.value")) })
catalog.route.query.resource = undefined
await runtime.nextTick()
check('removing-resource-query-closes-prior-target', () => { assert(catalog.run('!editor.value && !editing.value && !focusedResourceId.value && !routeResourceError.value')) })
// 首次发现时弹窗仍持有无tools的旧对象，真实setup必须先读取发现接口写入的新草稿再保存。
const mcpTools = [{ name: 'fixture_echo', inputSchema: { type: 'object' } }]
let mcpDraft = { id: 'mcp-new', type: 'MCP', name: '最新名称', config: { transport: 'STREAMABLE_HTTP', readOnly: true, timeoutSeconds: 9, allowedTools: [] }, recordVersion: 1 }
const mcp = setup('web/src/views/ResourcesView.vue', {}, { api: async (url, method, body) => {
  if (url === '/mcp-connections/mcp-new/discover') { mcpDraft = { ...mcpDraft, recordVersion: 2, config: { ...mcpDraft.config, tools: mcpTools, headers: { 'X-Updated': 'preserved' } } }; return { tools: mcpTools } }
  if (url === '/resources/mcp-new' && !method) return structuredClone(mcpDraft)
  if (url === '/resources/mcp-new' && method === 'PUT') { assert.equal(body.recordVersion, mcpDraft.recordVersion); mcpDraft = { ...mcpDraft, config: body.config, recordVersion: 3 }; return mcpDraft }
  throw new Error('unexpected MCP verification request')
} })
mcp.run("openDebug({id:'mcp-new',type:'MCP',name:'旧名称',config:{transport:'STREAMABLE_HTTP',allowedTools:[]},recordVersion:1})")
await mcp.run('runDebug()')
check('mcp-first-discovery-keeps-old-popup-object-before-save', () => { assert.equal(mcp.run('debug.value.config.tools'), undefined); assert.equal(mcp.run('discoveredTools.value[0].name'), 'fixture_echo') })
await mcp.run('saveDiscoveredTools()')
check('mcp-save-preserves-discovery-and-latest-config-with-version', () => { assert.equal(mcp.calls[1][0], '/resources/mcp-new'); assert.equal(mcp.calls[1][1], undefined); const payload = mcp.calls[2][2]; assert.equal(payload.recordVersion, 2); assert.equal(JSON.stringify(payload.config.tools), JSON.stringify(mcpTools)); assert.equal(payload.config.allowedTools.join(), 'fixture_echo'); assert.equal(payload.config.headers['X-Updated'], 'preserved'); assert.equal(payload.config.timeoutSeconds, 9); assert.equal(Object.keys(payload).sort().join(), 'config,recordVersion'); assert.equal(mcp.run('debug.value.recordVersion'), 3) })
const conflicts = [], conflict = Object.assign(new Error('资源已更新'), { code: 'VERSION_CONFLICT', status: 409 })
const mcpConflict = setup('web/src/views/ResourcesView.vue', {}, { api: async (_url, method) => { if (method === 'PUT') throw conflict; return { ...mcpDraft, recordVersion: 7 } }, report: error => conflicts.push(error) })
mcpConflict.run("openDebug({id:'mcp-new',type:'MCP',config:{},recordVersion:1}); debugResult.value={tools:[{name:'fixture_echo'}]}")
await mcpConflict.run('saveDiscoveredTools()')
check('mcp-save-reports-conflict-without-retry-or-success', () => { assert.equal(mcpConflict.calls.length, 2); assert.equal(mcpConflict.calls[1][2].recordVersion, 7); assert.equal(conflicts[0], conflict); assert.equal(mcpConflict.notices.length, 0); assert.equal(mcpConflict.run('debug.value.recordVersion'), 1) })
const out = path.join(root, 'evidence/gaps/resources-ui.json')
fs.mkdirSync(path.dirname(out), { recursive: true })
const sourceFiles = ['web/src/components/ResourceEditor.vue', 'web/src/components/ModelWizard.vue', 'web/src/components/McpImport.vue', 'web/src/views/ResourcesView.vue', 'server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceService.java', 'server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityService.java']
fs.writeFileSync(out, JSON.stringify({ verifiedAt: new Date().toISOString(), scope: 'SFC syntax, exported pure functions and real setup/watchers with isolated API/DOM stubs; no full TypeScript/build/API/browser claim', sourceHashes: Object.fromEntries(sourceFiles.map(file => [file, crypto.createHash('sha256').update(fs.readFileSync(path.join(root, file))).digest('hex')])), results }, null, 2))
console.log(`RESOURCES_UI_PASS ${results.length}`)
