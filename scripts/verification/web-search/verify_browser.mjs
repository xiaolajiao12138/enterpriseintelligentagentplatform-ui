import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { createRequire } from 'node:module'
import { createHash } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { createServer } from '../../../web/node_modules/vite/dist/node/index.js'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = process.env.WEB_SEARCH_BROWSER_OUTPUT
  ? path.resolve(root, process.env.WEB_SEARCH_BROWSER_OUTPUT)
  : fileURLToPath(new URL('../../../evidence/web-search-20261028/browser/', import.meta.url))
await fs.mkdir(output, { recursive: true })
const sourceFiles = [
  'web/src/App.vue', 'web/src/main.ts', 'web/src/router.ts', 'web/src/style.css', 'web/src/enterprise-ui.css',
  'web/src/components/ResourceBinding.vue', 'web/src/components/ResourcePicker.vue', 'web/src/components/ResourceEditor.vue',
  'web/src/components/WebSearchEditor.vue', 'web/src/components/ToolParametersEditor.vue', 'web/src/components/AgentEditor.vue', 'web/src/views/ResourcesView.vue',
  'web/src/views/ResourceBundlesView.vue', 'web/src/components/UiSelect.vue', 'web/src/components/Modal.vue',
  'web/src/lib/api.ts', 'web/src/lib/state.ts', 'web/src/lib/types.ts', 'web/src/lib/webSearch.ts', 'web/src/lib/toolParameters.mjs', 'web/src/lib/editorGuard.ts',
]
async function hashSources() {
  return Object.fromEntries(await Promise.all(sourceFiles.map(async file => [file, createHash('sha256').update(await fs.readFile(path.join(root, file))).digest('hex')])))
}
const sourceHashesBefore = await hashSources()

const searchResource = (id, name = id, actions = ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN'], config = {}) => ({
  id, type: 'TOOL', toolKind: 'WEB_SEARCH', name, description: `fixture ${name}`, ownerOrgId: 'org-1',
  status: 'DRAFT', publishedVersion: 0, recordVersion: 1, actions, config: { kind: 'WEB_SEARCH', ...config }, bindings: [], explicitBindings: [],
})
const toolResource = (id, name = id, actions = ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN']) => ({
  id, type: 'TOOL', name, description: `fixture ${name}`, ownerOrgId: 'org-1', status: 'PUBLISHED', publishedVersion: 1,
  recordVersion: 1, actions, config: { kind: 'HTTP', method: 'GET', url: 'https://fixture.invalid/read', readOnly: true }, bindings: [], explicitBindings: [],
})
const webExisting = searchResource('web-existing', '既有联网搜索', ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN'], {
  url: 'https://old.fixture.invalid/search', method: 'POST', credentialRef: 'DB:fixture-search', credentialPrefix: 'Token ',
  timeoutSeconds: 19, readOnly: true, body: { provider: 'TAVILY', maxResults: 5, queryField: 'query', countField: 'count', credentialHeader: 'Authorization', parameters: {} },
  outputMapping: { results: '/results', title: '/title', url: '/url', snippet: '/content' },
})
const ordinaryExisting = toolResource('tool-existing', '既有查询工具')
const topLevelSearch = searchResource('web-top-level-kind', '顶层 WEB_SEARCH 优先', ['USE', 'VIEW', 'EDIT', 'ASSIGN'], { kind: 'HTTP' })
const topLevelTool = { ...toolResource('tool-top-level-kind', '顶层 HTTP 优先'), toolKind: 'HTTP', config: { kind: 'WEB_SEARCH', method: 'GET', url: 'https://fixture.invalid/conflict' } }
const draftSearch = searchResource('web-draft-no-use', '未发布联网搜索', ['VIEW', 'EDIT', 'ASSIGN'])
const webCandidates = Array.from({ length: 11 }, (_, index) => searchResource(`web-candidate-${String(index + 1).padStart(2, '0')}`, `联网候选 ${index + 1}`))
const directoryWebRows = [...webCandidates, ...Array.from({ length: 14 }, (_, index) => searchResource(`directory-web-${index + 12}`, `目录联网搜索 ${index + 12}`))]
const resources = new Map([webExisting, ordinaryExisting, topLevelSearch, topLevelTool, draftSearch, ...webCandidates].map(item => [item.id, item]))
const agent = {
  id: 'agent-fixture', type: 'AGENT', name: '浏览器验收 Agent', description: '', ownerOrgId: 'org-1', status: 'DRAFT',
  publishedVersion: 0, recordVersion: 1, actions: ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN'],
  config: { agentRole: 'MAIN', modelId: '', systemPrompt: 'fixture', maxSteps: 8, inputSchema: { type: 'object', properties: {} }, outputSchema: {}, promptVariables: {}, reasoningEffort: '' },
  explicitBindings: [webExisting.id, ordinaryExisting.id, topLevelSearch.id, topLevelTool.id, draftSearch.id, 'unknown-legacy-id'], bindings: [],
}
const readOnlySearch = { ...webExisting, id: 'web-readonly', name: '只读联网搜索', actions: ['USE', 'VIEW'], config: { ...webExisting.config } }
resources.set(readOnlySearch.id, readOnlySearch)

const requests = [], payloads = [], unexpectedApi = [], browserErrors = [], outsideRequests = []
let sequence = 0
function send(response, status = 200, headers = {}) {
  response.statusCode = status
  response.setHeader('Content-Type', 'application/json; charset=utf-8')
  for (const [key, value] of Object.entries(headers)) response.setHeader(key, value)
}
function pageResult(items, pageNumber, pageSize, total = items.length) {
  return { items, page: pageNumber, pageSize, total, totalPages: Math.max(1, Math.ceil(total / pageSize)) }
}
function allResourcesForType(type, toolKind) {
  if (type === 'TOOL' && toolKind === 'WEB_SEARCH') return webCandidates
  if (type === 'TOOL' && toolKind === '!WEB_SEARCH') return [toolResource('tool-candidate', '普通工具候选')]
  if (type === 'TOOL') return [ordinaryExisting, ...webCandidates]
  if (type === 'AGENT') return [{ ...agent, id: 'agent-candidate', name: '智能体候选', explicitBindings: [] }]
  if (type === 'WORKFLOW') return [{ id: 'workflow-candidate', type: 'WORKFLOW', name: '慢工作流候选', ownerOrgId: 'org-1', status: 'DRAFT', publishedVersion: 0, recordVersion: 1, actions: ['ASSIGN'], config: {}, bindings: [] }]
  if (type === 'MODEL') return [{ id: 'model-candidate', type: 'MODEL', name: '模型候选', ownerOrgId: 'org-1', status: 'DRAFT', publishedVersion: 0, recordVersion: 1, actions: ['ASSIGN'], config: {}, bindings: [] }]
  if (type) return [{ id: `${type.toLowerCase()}-candidate`, type, name: `${type} 候选`, ownerOrgId: 'org-1', status: 'DRAFT', publishedVersion: 0, actions: ['ASSIGN'], config: {}, bindings: [] }]
  return [webExisting, ordinaryExisting]
}

const html = `<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>联网搜索浏览器验收</title></head><body><div id="app"></div><script type="module">
import { state } from '/src/lib/state.ts'
state.actor = { userId: 'fixture-admin', displayName: '验收管理员', orgIds: ['org-1'], roles: ['ADMIN'] }
state.initialized = true
await import('/src/main.ts')
const { router } = await import('/src/router.ts')
window.fixtureRouter = router
window.webSearchFixtureReady = true
</script></body></html>`

const plugin = { name: 'web-search-browser-fixture', configureServer(server) {
  server.middlewares.use(async (request, response, next) => {
    const url = new URL(request.url || '/', 'http://127.0.0.1')
    if (url.pathname === '/__web_search_fixture' || request.headers.accept?.includes('text/html')) {
      response.setHeader('Content-Type', 'text/html; charset=utf-8'); response.end(html); return
    }
    if (!url.pathname.startsWith('/api/')) { next(); return }
    const method = request.method || 'GET', apiPath = url.pathname.slice(4)
    requests.push({ method, path: apiPath, query: Object.fromEntries(url.searchParams) })
    let body = {}
    if (method !== 'GET' && method !== 'DELETE') {
      const chunks = []
      for await (const chunk of request) chunks.push(chunk)
      const raw = Buffer.concat(chunks).toString()
      try { body = raw ? JSON.parse(raw) : {} } catch { body = { raw } }
      payloads.push({ method, path: apiPath, body })
    }
    send(response)
    if (apiPath === '/auth/me' && method === 'GET') { response.end(JSON.stringify({ userId: 'fixture-admin', displayName: '验收管理员', orgIds: ['org-1'], roles: ['ADMIN'] })); return }
    if (apiPath === '/identity/organizations' && method === 'GET') { response.end(JSON.stringify([{ id: 'org-1', name: '验收组织' }])); return }
    if (apiPath === '/identity/users' && method === 'GET') { response.end(JSON.stringify([])); return }
    if (apiPath === '/credentials' && method === 'GET') { response.end(JSON.stringify(['fixture-search'])); return }
    if (apiPath === '/java-tools' && method === 'GET') { response.end(JSON.stringify([])); return }
    if (apiPath === '/navigation' && method === 'GET') { response.end(JSON.stringify({ catalog: [{ id: 'menu-home', to: '/workbench', label: '工作台', icon: 'Home', groupId: 'main', groupLabel: '工作' }], menuIds: ['menu-home'] })); return }
    if (apiPath === '/resources/facets' && method === 'GET') { response.end(JSON.stringify({ categories: [], tags: [], providers: [], protocols: [] })); return }
    if (apiPath === '/resource-bundles' && method === 'GET') { response.end(JSON.stringify(pageResult([], Number(url.searchParams.get('page') || 1), Number(url.searchParams.get('pageSize') || 12)))); return }
    if (apiPath === '/resource-bundle-grants' && method === 'GET') { response.end(JSON.stringify(pageResult([], 1, 20))); return }
    if (apiPath.startsWith('/resource-bundles/') && method === 'GET') { response.end(JSON.stringify({ id: 'bundle-fixture', name: 'fixture', description: '', resourceIds: [], menuIds: [] })); return }
    if (apiPath === '/resources' && method === 'GET') {
      if (url.searchParams.has('ids')) {
        const ids = url.searchParams.get('ids').split(',')
        const selected = ids.map(id => resources.get(id)).filter(Boolean)
        const projected = url.searchParams.get('actions') === 'USE' ? selected.filter(item => item.actions.includes('USE')) : selected
        response.end(JSON.stringify(projected)); return
      }
      const type = url.searchParams.get('type') || '', toolKind = url.searchParams.get('toolKind') || ''
      if (type === 'TOOL' && toolKind === 'WEB_SEARCH') {
        const pageNumber = Number(url.searchParams.get('page') || 1), pageSize = Number(url.searchParams.get('pageSize') || 10)
        const rows = pageSize === 10 ? webCandidates : directoryWebRows
        const items = rows.slice((pageNumber - 1) * pageSize, pageNumber * pageSize)
        response.end(JSON.stringify(pageResult(items, pageNumber, pageSize, rows.length))); return
      }
      const items = allResourcesForType(type, toolKind)
      if (type === 'WORKFLOW') await new Promise(resolve => setTimeout(resolve, 420))
      const pageNumber = Number(url.searchParams.get('page') || 1), pageSize = Number(url.searchParams.get('pageSize') || 10)
      response.end(JSON.stringify(pageResult(items.slice((pageNumber - 1) * pageSize, pageNumber * pageSize), pageNumber, pageSize, items.length))); return
    }
    if (apiPath === '/resources/agent-fixture' && method === 'GET') { response.end(JSON.stringify(agent)); return }
    if (apiPath === '/resources/web-existing' && method === 'GET') { response.end(JSON.stringify(webExisting)); return }
    if (apiPath === '/resources/web-readonly' && method === 'GET') { response.end(JSON.stringify(readOnlySearch)); return }
    if (apiPath === '/resources' && method === 'POST') {
      const saved = { ...body, id: `saved-resource-${++sequence}`, recordVersion: 1, status: 'DRAFT', publishedVersion: 0, actions: ['VIEW', 'EDIT', 'ASSIGN'], bindings: [] }
      resources.set(saved.id, saved); response.end(JSON.stringify(saved)); return
    }
    if (apiPath === '/resources/agent-fixture' && method === 'PUT') {
      const saved = { ...agent, ...body, recordVersion: agent.recordVersion + 1 }
      Object.assign(agent, saved); response.end(JSON.stringify(saved)); return
    }
    if (apiPath === '/resources/web-existing' && method === 'PUT') {
      const saved = { ...webExisting, ...body, recordVersion: webExisting.recordVersion + 1 }
      Object.assign(webExisting, saved); response.end(JSON.stringify(saved)); return
    }
    if (apiPath === '/resource-bundles' && method === 'POST') { response.end(JSON.stringify({ ...body, id: 'saved-bundle', recordVersion: 1 })); return }
    if (apiPath === '/resources/web-readonly' && method === 'PUT') { response.end(JSON.stringify({ ...readOnlySearch, ...body })); return }
    unexpectedApi.push({ method, path: apiPath })
    response.statusCode = 404; response.end(JSON.stringify({ code: 'FIXTURE_NOT_FOUND', message: `No fixture for ${method} ${apiPath}` }))
  })
} }

const server = await createServer({ root: path.join(root, 'web'), cacheDir: path.join(output, 'vite-cache'), plugins: [plugin], server: { host: '127.0.0.1', port: 0, strictPort: false } })
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
let browser, checks = [], page, origin, completed = false, failure = '', browserConsole = [], findings = [], sourceHashesAfter, sourcesStable
const pass = name => { checks.push(name); console.log(`PASS ${name}`) }
const finding = (name, detail) => { findings.push({ name, detail }); console.log(`FAIL ${name}: ${detail}`) }
const wait = ms => new Promise(resolve => setTimeout(resolve, ms))

async function chooseOption(locator, label) {
  await locator.click()
  await page.getByRole('option', { name: label, exact: true }).click()
}
function visibleJsonField(container, label) {
  return container.locator('label.field').filter({ hasText: label }).locator('textarea:visible')
}
async function dialog(title) { return page.getByRole('dialog', { name: title, exact: true }) }
async function navigate(route) { await page.evaluate(route => window.fixtureRouter.push(route), route); await page.waitForTimeout(80) }
async function openResourcePicker(title) {
  await page.getByRole('button', { name: `选择${title}`, exact: true }).click()
  return dialog(`选择${title}`)
}

try {
  await server.listen()
  origin = `http://127.0.0.1:${server.httpServer.address().port}`
  browser = await chromium.launch({ headless: true, executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' })
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } })
  page = await context.newPage()
  page.setDefaultTimeout(12000)
  page.on('pageerror', error => browserErrors.push(error.stack || error.message))
  page.on('console', message => { if (message.type() === 'error') browserConsole.push(message.text()) })
  page.on('request', request => { if (!request.url().startsWith(origin)) outsideRequests.push(request.url()) })
  await page.route('**/*', route => route.request().url().startsWith(origin) ? route.continue() : route.abort())
  await page.goto(`${origin}/resources/WEB_SEARCH`)
  await page.waitForFunction(() => window.webSearchFixtureReady)

  await navigate('/resources/WEB_SEARCH')
  await page.locator('.catalog-page').waitFor()
  const directoryRequest = requests.find(item => item.method === 'GET' && item.path === '/resources' && item.query.toolKind === 'WEB_SEARCH')
  assert.ok(directoryRequest, 'web-search catalog uses the fixture API with toolKind')
  assert.equal(directoryRequest.query.type, 'TOOL')
  assert.ok(directoryRequest.query.page && directoryRequest.query.pageSize)
  assert.equal(await page.locator('.page-heading h1').innerText(), '联网搜索')
  await page.locator('.pagination:visible').getByRole('button', { name: '下一页', exact: true }).click()
  await page.getByRole('button', { name: '第 2 页', exact: true }).waitFor()
  await page.waitForFunction(() => document.querySelector('.pagination-page[aria-current="page"]')?.textContent === '2')
  assert.ok(requests.some(item => item.path === '/resources' && item.query.toolKind === 'WEB_SEARCH' && item.query.page === '2'))
  pass('resource-directory-entry-uses-server-page-type-tool-toolkind-and-next-page-request')

  const toolCatalogStart = requests.length
  await navigate('/resources/TOOL')
  await page.getByRole('heading', { name: '查询工具', exact: true, level: 2 }).waitFor()
  assert.ok(requests.slice(toolCatalogStart).some(item => item.path === '/resources' && item.query.type === 'TOOL' && item.query.toolKind === '!WEB_SEARCH'))
  assert.ok(requests.slice(toolCatalogStart).some(item => item.path === '/resources/facets' && item.query.type === 'TOOL' && item.query.toolKind === '!WEB_SEARCH'))
  pass('ordinary-tool-catalog-and-facets-exclude-web-search')
  await navigate('/resources/WEB_SEARCH')
  await page.getByRole('heading', { name: '联网搜索', exact: true, level: 1 }).waitFor()

  await page.getByRole('button', { name: /新建/ }).first().click()
  let editor = await dialog('新建联网搜索')
  await editor.waitFor()
  const saveButton = editor.getByRole('button', { name: '保存草稿', exact: true })
  const basicInvalid = '{"invalid":'
  await visibleJsonField(editor, '请求头 JSON').fill(basicInvalid)
  if (!await saveButton.isDisabled()) finding('invalid-basic-json-blocks-save', '保存按钮未因基本页无效 JSON 禁用')
  await editor.getByRole('button', { name: '高级参数', exact: true }).click()
  const advancedHeader = visibleJsonField(editor, '请求头 JSON')
  if (await advancedHeader.inputValue() !== basicInvalid) finding('invalid-basic-json-survives-advanced-tab', '切换高级页后请求头 JSON 原始无效文本丢失')
  if (!await saveButton.isDisabled()) finding('invalid-basic-json-remains-blocking-on-advanced-tab', '基本页无效 JSON 在高级页切换后未继续阻止保存')
  const advancedInvalid = '{"invalidAdvanced":'
  await visibleJsonField(editor, '静态请求参数 JSON').fill(advancedInvalid)
  if (!await saveButton.isDisabled()) finding('invalid-advanced-json-blocks-save', '高级页无效 JSON 未禁用保存按钮')
  await editor.getByRole('button', { name: '基本信息与配置', exact: true }).click()
  if (await visibleJsonField(editor, '静态请求参数 JSON').inputValue() !== advancedInvalid) finding('invalid-advanced-json-survives-basic-tab', '切换基本页后静态请求参数 JSON 原始无效文本丢失')
  if (!await saveButton.isDisabled()) finding('invalid-advanced-json-remains-blocking-on-basic-tab', '高级页无效 JSON 在基本页切换后未继续阻止保存')
  await visibleJsonField(editor, '请求头 JSON').fill('{}')
  await visibleJsonField(editor, '静态请求参数 JSON').fill('{}')
  pass('basic-and-advanced-invalid-json-tab-switch-preserves-invalid-text-and-save-guard')

  await editor.getByRole('button', { name: '绑定依赖', exact: true }).click()
  const fixedToolStart = requests.length
  const fixedToolPicker = await openResourcePicker('查询工具')
  await fixedToolPicker.getByRole('button', { name: /普通工具候选/ }).waitFor()
  assert.ok(requests.slice(fixedToolStart).some(item => item.path === '/resources' && item.query.type === 'TOOL' && item.query.toolKind === '!WEB_SEARCH'))
  assert.equal(await fixedToolPicker.locator('.binding-candidate').count(), 1)
  await fixedToolPicker.getByRole('button', { name: '取消', exact: true }).click()
  await fixedToolPicker.waitFor({ state: 'hidden' })
  await editor.getByRole('button', { name: '基本信息与配置', exact: true }).click()
  pass('fixed-query-tool-dependency-picker-excludes-web-search')

  const providerSelect = editor.getByRole('combobox', { name: '服务商' })
  const methodField = editor.locator('label.field').filter({ hasText: 'HTTP 方法' })
  const authHeaderField = editor.locator('label.field').filter({ hasText: '凭证请求头' })
  await chooseOption(providerSelect, '阿里云 IQS')
  assert.equal(await editor.getByLabel('完整接口地址').inputValue(), 'https://cloud-iqs.aliyuncs.com/search/unified')
  assert.equal(await methodField.locator('strong').innerText(), 'POST')
  assert.equal(await authHeaderField.locator('strong').innerText(), 'Authorization')
  if (await methodField.getByRole('combobox').count()) finding('preset-aliyun-method-is-fixed-post', 'ALIYUN 方法选择仍可编辑')
  if (await authHeaderField.locator('input').count()) finding('preset-aliyun-auth-header-is-fixed', 'ALIYUN 凭证请求头仍可编辑')
  await editor.getByLabel('API Key 凭证引用').fill('DB:fixture-search')
  await chooseOption(providerSelect, 'Tavily')
  assert.equal(await editor.getByLabel('完整接口地址').inputValue(), 'https://api.tavily.com/search')
  assert.equal(await editor.getByLabel('API Key 凭证引用').inputValue(), 'DB:fixture-search')
  assert.equal(await methodField.locator('strong').innerText(), 'POST')
  assert.equal(await authHeaderField.locator('strong').innerText(), 'Authorization')
  if (await methodField.getByRole('combobox').count()) finding('preset-tavily-method-is-fixed-post', 'TAVILY 方法选择仍可编辑')
  if (await authHeaderField.locator('input').count()) finding('preset-tavily-auth-header-is-fixed', 'TAVILY 凭证请求头仍可编辑')
  pass('provider-presets-set-aliyun-and-tavily-addresses-and-retain-credential-reference')

  await chooseOption(providerSelect, '自定义 HTTP 服务')
  if (!await methodField.getByRole('combobox').count()) finding('custom-provider-method-is-editable', '自定义 HTTP 方法选择器不可见')
  if (!await authHeaderField.locator('input').count()) finding('custom-provider-auth-header-is-editable', '自定义凭证请求头输入框不可见')
  await editor.getByLabel('完整接口地址').fill('https://custom.fixture.invalid/search')
  await chooseOption(editor.getByRole('combobox', { name: 'HTTP 方法' }), 'GET')
  await editor.getByLabel('凭证请求头').fill('Authorization')
  await editor.getByLabel('凭证前缀').fill('')
  await visibleJsonField(editor, '请求头 JSON').fill('{"X-Tenant":"fixture"}')
  await visibleJsonField(editor, '静态请求参数 JSON').fill('{"safe":true}')
  await visibleJsonField(editor, '输出字段映射 JSON').fill('{"results":"/items","title":"/name","url":"/href","snippet":"/summary"}')
  await editor.getByLabel('资源名称').fill('自定义联网搜索')
  await editor.getByRole('button', { name: '保存草稿', exact: true }).click()
  await editor.waitFor({ state: 'hidden' })
  const customSave = payloads.findLast(item => item.method === 'POST' && item.path === '/resources')
  assert.ok(customSave)
  const custom = customSave.body.config
  assert.equal(custom.method, 'GET'); assert.equal(custom.url, 'https://custom.fixture.invalid/search')
  assert.equal(custom.kind, 'WEB_SEARCH'); assert.equal(custom.readOnly, true); assert.equal(custom.credentialRef, 'DB:fixture-search')
  assert.equal(custom.credentialPrefix, ''); assert.equal(custom.timeoutSeconds, 30)
  assert.deepEqual(custom.headers, { 'X-Tenant': 'fixture' })
  assert.deepEqual(custom.body, { provider: 'CUSTOM', maxResults: 5, queryField: 'query', countField: 'count', credentialHeader: 'Authorization', parameters: { safe: true }, engineType: 'CNLiteBasic' })
  assert.deepEqual(custom.outputMapping, { results: '/items', title: '/name', url: '/href', snippet: '/summary' })
  assert.match(customSave.body.type, /TOOL/)
  assert.equal(customSave.body.id, undefined)
  pass('custom-get-search-saves-credential-header-empty-prefix-body-and-output-mapping-on-real-resource-payload')

  await page.getByRole('button', { name: /新建/ }).first().click()
  editor = await dialog('新建联网搜索')
  await chooseOption(editor.getByRole('combobox', { name: '服务商' }), '自定义 HTTP 服务')
  await editor.getByLabel('资源名称').fill('自定义 POST 联网搜索')
  await editor.getByLabel('完整接口地址').fill('https://custom.fixture.invalid/post-search')
  await editor.getByLabel('API Key 凭证引用').fill('DB:fixture-search')
  await editor.getByLabel('凭证前缀').fill('')
  await editor.getByRole('button', { name: '保存草稿', exact: true }).click()
  await editor.waitFor({ state: 'hidden' })
  const customPost = payloads.find(item => item.method === 'POST' && item.path === '/resources' && item.body.name === '自定义 POST 联网搜索')
  assert.equal(customPost.body.config.method, 'POST')
  assert.equal(customPost.body.config.credentialPrefix, '')
  pass('custom-post-search-saves-with-an-explicit-empty-credential-prefix')

  await navigate('/resources/WEB_SEARCH?resource=web-existing')
  const editEditor = await dialog('配置 · 既有联网搜索')
  await editEditor.waitFor()
  assert.equal(await editEditor.getByLabel('API Key 凭证引用').inputValue(), 'DB:fixture-search')
  await editEditor.getByLabel('完整接口地址').fill('https://edited.fixture.invalid/search')
  await editEditor.getByRole('button', { name: '保存草稿', exact: true }).click()
  await editEditor.waitFor({ state: 'hidden' })
  const editedSave = payloads.findLast(item => item.method === 'PUT' && item.path === '/resources/web-existing')
  assert.equal(editedSave.body.config.credentialRef, 'DB:fixture-search')
  assert.equal(editedSave.body.config.body.provider, 'TAVILY')
  assert.equal(editedSave.body.config.url, 'https://edited.fixture.invalid/search')
  pass('editing-existing-web-search-preserves-provider-body-and-credential-reference')

  await navigate('/resources/WEB_SEARCH?resource=web-readonly')
  const readOnlyEditor = await dialog('查看 · 只读联网搜索')
  await readOnlyEditor.waitFor()
  assert.equal(await readOnlyEditor.getByLabel('完整接口地址').inputValue(), readOnlySearch.config.url)
  assert.equal(await readOnlyEditor.getByLabel('API Key 凭证引用').inputValue(), 'DB:fixture-search')
  assert.equal(await readOnlyEditor.getByRole('button', { name: '保存草稿', exact: true }).count(), 0)
  assert.equal(await readOnlyEditor.getByLabel('完整接口地址').isDisabled(), true)
  await readOnlyEditor.getByRole('button', { name: '关闭', exact: true }).last().click()
  pass('existing-web-search-configuration-renders-readonly-with-original-config-and-credential-ref')

  await navigate('/agents?resource=agent-fixture')
  const agentEditor = await dialog('配置 · 浏览器验收 Agent')
  await agentEditor.waitFor()
  const projectionRequest = requests.findLast(item => item.method === 'GET' && item.path === '/resources' && item.query.ids && item.query.actions === 'USE')
  assert.ok(projectionRequest, 'agent existing binding metadata must request the USE projection')
  await agentEditor.getByRole('button', { name: '能力绑定', exact: true }).click()
  await agentEditor.getByText('顶层 WEB_SEARCH 优先', { exact: true }).waitFor()
  let searchGroup = agentEditor.locator('.resource-binding').filter({ hasText: '联网搜索' })
  let toolGroup = agentEditor.locator('.resource-binding').filter({ hasText: '工具' })
  assert.equal(await searchGroup.locator('.binding-item').count(), 2)
  assert.equal(await toolGroup.locator('.binding-item').count(), 2)
  assert.equal(await searchGroup.getByText('顶层 WEB_SEARCH 优先', { exact: true }).count(), 1)
  assert.equal(await searchGroup.getByText('顶层 HTTP 优先', { exact: true }).count(), 0)
  assert.equal(await toolGroup.getByText('顶层 HTTP 优先', { exact: true }).count(), 1)
  assert.equal(await toolGroup.getByText('顶层 WEB_SEARCH 优先', { exact: true }).count(), 0)
  await agentEditor.getByRole('button', { name: '高级配置', exact: true }).click()
  await agentEditor.locator('summary').filter({ hasText: '其他依赖' }).click()
  const unknownGroup = agentEditor.locator('.resource-binding').filter({ hasText: '未解析的历史依赖' })
  assert.equal(await unknownGroup.locator('.binding-item').count(), 2)
  await agentEditor.getByRole('button', { name: '能力绑定', exact: true }).click()
  await searchGroup.getByRole('button', { name: '选择联网搜索', exact: true }).click()
  let picker = await dialog('选择联网搜索')
  await picker.locator('.binding-candidate').first().waitFor()
  const agentSearchRequest = requests.findLast(item => item.path === '/resources' && item.query.toolKind === 'WEB_SEARCH' && item.query.type === 'TOOL')
  assert.ok(agentSearchRequest, 'agent web-search binding sends WEB_SEARCH tool filter')
  await picker.locator('.binding-candidate').first().click()
  await picker.getByRole('button', { name: '确认选择', exact: true }).click()
  await toolGroup.getByRole('button', { name: '选择工具', exact: true }).click()
  picker = await dialog('选择工具')
  await picker.locator('.binding-candidate').first().waitFor()
  const ordinaryRequest = requests.findLast(item => item.path === '/resources' && item.query.toolKind === '!WEB_SEARCH' && item.query.type === 'TOOL')
  assert.ok(ordinaryRequest, 'agent ordinary-tool binding excludes web-search tools')
  await picker.locator('.binding-candidate').first().click()
  await picker.getByRole('button', { name: '确认选择', exact: true }).click()
  await agentEditor.getByRole('button', { name: '仅保存草稿', exact: true }).click()
  await agentEditor.waitFor({ state: 'hidden' })
  const agentSave = payloads.findLast(item => item.method === 'PUT' && item.path === '/resources/agent-fixture')
  assert.ok(agentSave)
  assert.deepEqual(new Set(agentSave.body.explicitBindings), new Set([webExisting.id, ordinaryExisting.id, topLevelSearch.id, topLevelTool.id, draftSearch.id, 'unknown-legacy-id', webCandidates[0].id, 'tool-candidate']))
  pass('agent-uses-use-projection-and-authoritative-toolkind-groups-then-saves-cross-group-and-unknown-bindings')

  await navigate('/resource-bundles')
  await page.getByRole('button', { name: '新建资源包', exact: true }).click()
  const bundleEditor = await dialog('新建资源包')
  await bundleEditor.waitFor()
  await bundleEditor.getByRole('button', { name: '选择功能资源', exact: true }).click()
  picker = await dialog('选择功能资源')
  const categorySelect = picker.getByRole('combobox', { name: '资源类别' })
  await categorySelect.click()
  assert.equal(await page.getByRole('option', { name: '联网搜索', exact: true }).count(), 1)
  await page.getByRole('option', { name: '联网搜索', exact: true }).click()
  await picker.locator('.binding-candidate').nth(0).waitFor()
  const bundleSearchRequest = requests.findLast(item => item.path === '/resources' && item.query.toolKind === 'WEB_SEARCH' && item.query.type === 'TOOL')
  assert.ok(bundleSearchRequest, 'bundle category search must use the same server filter contract')
  assert.equal(bundleSearchRequest.query.page, '1')
  await picker.locator('.binding-candidate').first().click()
  await picker.locator('.pagination').getByRole('button', { name: '下一页', exact: true }).click()
  await picker.locator('.binding-candidate').first().waitFor()
  await picker.locator('.binding-candidate').first().click()
  await chooseOption(categorySelect, '智能体')
  const agentCategoryRequest = requests.findLast(item => item.path === '/resources' && item.query.type === 'AGENT')
  assert.equal(agentCategoryRequest.query.page, '1')
  await picker.locator('.binding-candidate').first().waitFor()
  await picker.locator('.binding-candidate').first().click()
  assert.equal(await picker.locator('.binding-footer-count').innerText(), '已选 3 项')
  await picker.getByRole('button', { name: '确认选择', exact: true }).click()
  assert.equal(await bundleEditor.locator('.editor-section').first().locator('.binding-item').count(), 3)
  pass('bundle-web-search-category-is-server-filtered-and-selection-accumulates-across-pages-and-categories-until-confirm')

  const beforeCancel = await bundleEditor.locator('.editor-section').first().locator('.binding-item').count()
  await bundleEditor.getByRole('button', { name: '选择功能资源', exact: true }).click()
  picker = await dialog('选择功能资源')
  await chooseOption(picker.getByRole('combobox', { name: '资源类别' }), '模型')
  await picker.locator('.binding-candidate').first().waitFor()
  await picker.locator('.binding-candidate').first().click()
  await picker.getByRole('button', { name: '取消', exact: true }).click()
  assert.equal(await bundleEditor.locator('.editor-section').first().locator('.binding-item').count(), beforeCancel)
  pass('cancelled-resource-picker-discards-unconfirmed-draft')

  await bundleEditor.getByRole('button', { name: '选择功能资源', exact: true }).click()
  picker = await dialog('选择功能资源')
  const filter = picker.getByRole('combobox', { name: '资源类别' })
  await chooseOption(filter, '工作流')
  await chooseOption(filter, '模型')
  await picker.locator('.binding-candidate').getByText('模型候选').waitFor()
  await wait(500)
  assert.equal(await picker.locator('.binding-candidate').count(), 1)
  assert.match(await picker.locator('.binding-candidate').innerText(), /模型候选/)
  const modelRequest = requests.findLast(item => item.path === '/resources' && item.query.type === 'MODEL')
  assert.equal(modelRequest.query.page, '1')
  assert.ok(requests.some(item => item.path === '/resources' && item.query.type === 'WORKFLOW'))
  pass('category-change-resets-page-and-stale-slow-response-cannot-overwrite-current-results')
  await picker.getByRole('button', { name: '取消', exact: true }).click()

  await bundleEditor.getByRole('button', { name: '选择菜单资源', exact: true }).click()
  const menuPicker = await dialog('选择菜单资源')
  assert.equal(await menuPicker.getByRole('combobox', { name: '资源类别' }).count(), 0)
  await menuPicker.getByRole('button', { name: '取消', exact: true }).click()
  pass('static-menu-picker-retains-original-selector-without-resource-category-filter')

  await page.setViewportSize({ width: 375, height: 812 })
  await page.screenshot({ path: path.join(output, 'resource-bundles-mobile.png'), fullPage: true })
  const width = await page.evaluate(() => ({ viewport: innerWidth, document: document.documentElement.scrollWidth, body: document.body.scrollWidth }))
  assert.ok(width.document <= width.viewport + 1 && width.body <= width.viewport + 1, JSON.stringify(width))
  pass('375px-resource-bundle-editor-has-no-horizontal-overflow-and-screenshot-saved')

  await bundleEditor.getByLabel('名称', { exact: true }).fill('fixture resource bundle')
  await bundleEditor.getByRole('button', { name: '保存资源包', exact: true }).click()
  await bundleEditor.waitFor({ state: 'hidden' })
  const bundleSave = payloads.findLast(item => item.method === 'POST' && item.path === '/resource-bundles')
  assert.ok(bundleSave)
  assert.deepEqual(new Set(bundleSave.body.resourceIds), new Set([webCandidates[0].id, webCandidates[10].id, 'agent-candidate']))
  pass('confirmed-resource-bundle-payload-contains-exact-confirmed-ids')

  assert.deepEqual(browserErrors, [])
  assert.deepEqual(unexpectedApi, [])
  assert.deepEqual(outsideRequests, [])
  pass('no-page-errors-unmatched-api-fixtures-or-nonlocal-network-requests')
  sourceHashesAfter = await hashSources()
  sourcesStable = JSON.stringify(sourceHashesBefore) === JSON.stringify(sourceHashesAfter)
  if (!sourcesStable) finding('source-stable-during-browser-run', '受验证前端源码在运行期间发生变化；本轮结果不对应单一源码状态')
  completed = true
  await fs.writeFile(path.join(output, 'browser-result.json'), JSON.stringify({
    passed: checks.length, failed: findings.length, findings, checks, requests, payloads,
    unexpectedApi, browserErrors, browserConsole, outsideRequests,
    fixtureBoundary: 'Only intercepted /api requests on a temporary 127.0.0.1 Vite server; API reads and writes return isolated in-memory fixtures. No live API, database, application server, or external network access.',
    sourceHashesBefore, sourceHashesAfter, sourcesStable,
    width,
  }, null, 2))
  console.log(`WEB_SEARCH_BROWSER_${findings.length ? 'FAILED' : 'PASSED'} checks=${checks.length} failures=${findings.length}`)
  if (findings.length) process.exitCode = 1
} catch (error) {
  failure = error instanceof Error ? `${error.name}: ${error.message}\n${error.stack || ''}` : String(error)
  throw error
} finally {
  if (browser) await browser.close()
  await server.close()
  if (!sourceHashesAfter) {
    sourceHashesAfter = await hashSources()
    sourcesStable = JSON.stringify(sourceHashesBefore) === JSON.stringify(sourceHashesAfter)
    if (!sourcesStable) finding('source-stable-during-browser-run', '受验证前端源码在运行期间发生变化；本轮结果不对应单一源码状态')
  }
  if (!completed) await fs.writeFile(path.join(output, 'browser-result.json'), JSON.stringify({ passed: checks.length, failed: 1 + findings.length, checks, findings, requests, payloads, unexpectedApi, browserErrors, browserConsole, outsideRequests, failure, sourceHashesBefore, sourceHashesAfter, sourcesStable, fixtureBoundary: 'Isolated in-memory fixture API only.' }, null, 2))
}
