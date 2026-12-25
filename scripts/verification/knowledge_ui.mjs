// 知识库截图改版的真实浏览器验收：使用本轮临时资源、受控Embedding HTTP和独立Qdrant，不改既有资料。
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import http from 'node:http'
import assert from 'node:assert/strict'
const root = path.resolve(import.meta.dirname, '../..'), output = path.join(root, 'evidence/knowledge-ui')
fs.mkdirSync(output, { recursive: true }); process.env.TMPDIR = path.join(root, 'runtime/tmp')
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const base = 'http://10.2.26.80:15173', tag = Date.now().toString(36), name = `知识库界面验收-${tag}`
const report = { command: 'node scripts/verification/knowledge_ui.mjs', cwd: root, startedAt: new Date().toISOString(), checks: [], errors: [], status: 'RUNNING', boundary: 'Real browser/backend/PG9.2/Qdrant; controlled local HTTP embedding provider; only temporary verification data' }
let rejectEmbeddings = false, model, knowledge, currentDocument
const fileIds = new Set(), grantIds = new Set(), permissionContexts = []
// 提供商仅返回合成向量；失败开关用于验证任务错误展示与真实重试，不调用外部模型。
const provider = http.createServer(async (request, response) => {
  let raw = ''; for await (const chunk of request) raw += chunk
  if (rejectEmbeddings) { response.writeHead(503, { 'Content-Type': 'application/json' }); response.end(JSON.stringify({ error: { message: 'UI verification provider temporarily unavailable', type: 'verification_failure' } })); return }
  const body = JSON.parse(raw || '{}'), inputs = Array.isArray(body.input) ? body.input : [body.input]
  response.writeHead(200, { 'Content-Type': 'application/json' })
  response.end(JSON.stringify({ object: 'list', model: body.model, data: inputs.map((_, index) => ({ object: 'embedding', index, embedding: [0.1, 0.2, 0.3] })), usage: { prompt_tokens: 8, total_tokens: 8 } }))
})
await new Promise(resolve => provider.listen(0, '127.0.0.1', resolve))
const browser = await chromium.launch({ executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } }), page = await context.newPage()
page.setDefaultTimeout(20000)
page.on('pageerror', error => report.errors.push(error.message))
function check(name, value) { assert.ok(value, name); report.checks.push(name); console.log('PASS ' + name) }
// 不输出响应正文、连接配置或认证凭证；失败仅保留路径与HTTP状态。
async function api(url, method = 'GET', data, expected = 200) {
  const response = await context.request.fetch(base + '/api' + url, { method, data, timeout: 60000 })
  assert.equal(response.status(), expected, `${method} ${url} status`)
  const text = await response.text(); return text ? JSON.parse(text) : undefined
}
async function documents() { return api(`/knowledge-spaces/${knowledge.id}/documents`) }
async function waitDocument(status, version = 1) {
  await expectPoll(async () => { const values = await documents(); currentDocument = values[0]; if (currentDocument?.fileId) fileIds.add(currentDocument.fileId); return currentDocument?.status === status && currentDocument?.sourceVersion === version }, 45000, `document ${status} v${version}`)
}
async function expectPoll(predicate, timeout, label) {
  const deadline = Date.now() + timeout
  while (Date.now() < deadline) { if (await predicate()) return; await new Promise(resolve => setTimeout(resolve, 300)) }
  throw new Error(`Timeout: ${label}`)
}
async function showTab(name) { await page.getByRole('tab', { name: new RegExp('^' + name) }).click() }

try {
  await page.goto(base + '/knowledge', { waitUntil: 'domcontentloaded' })
  await page.getByLabel(/^选择模拟身份/).selectOption('admin')
  await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await page.locator('.knowledge-catalog-toolbar').waitFor()
  check('Knowledge opens as a searchable card catalog', await page.getByRole('textbox', { name: '搜索知识库', exact: true }).isVisible())
  await page.getByRole('textbox', { name: '搜索知识库', exact: true }).fill('no-match-' + tag)
  await page.getByText('没有匹配的知识库', { exact: true }).waitFor()
  check('Catalog search displays its empty state', await page.locator('.knowledge-card').count() === 0)
  await page.getByRole('textbox', { name: '搜索知识库', exact: true }).fill('')
  model = await api('/resources', 'POST', { type: 'MODEL', name: `界面验收嵌入模型-${tag}`, ownerOrgId: 'group', config: { provider: 'UI验收', protocol: 'OPENAI_COMPATIBLE', baseUrl: `http://127.0.0.1:${provider.address().port}/v1`, model: 'ui-embedding-fixture', capabilities: ['EMBEDDING'] } })
  model = await api(`/resources/${model.id}/publish`, 'POST', {})
  await page.getByRole('button', { name: '新建知识库', exact: true }).click()
  const create = page.getByRole('dialog', { name: '新建知识库', exact: true })
  check('Unset embedding model displays its placeholder', await create.getByLabel('嵌入模型', { exact: true }).evaluate(element => element.selectedIndex === 0))
  await create.getByLabel('知识库名称').fill(name)
  await create.getByLabel('嵌入模型', { exact: true }).selectOption(model.id)
  await create.getByLabel('知识库描述').fill('仅用于知识库界面与处理任务回归，验收后自动清理。')
  check('Create form exposes its main business fields', await create.getByLabel('分块策略').inputValue() === 'GENERAL')
  check('Advanced configuration starts collapsed', await create.locator('.knowledge-advanced').evaluate(element => !element.open))
  await page.screenshot({ path: path.join(output, 'create.png') })
  await create.getByText('高级设置', { exact: true }).click()
  await create.getByLabel('Qdrant 服务地址').fill('http://127.0.0.1:16333')
  check('Advanced configuration still exposes indexing parameters', await create.getByLabel('切片长度', { exact: true }).inputValue() === '1000')
  const createdResponse = page.waitForResponse(response => response.url().endsWith('/api/resources') && response.request().method() === 'POST')
  await create.getByRole('button', { name: '创建知识库', exact: true }).click()
  knowledge = await (await createdResponse).json()
  await page.waitForURL(`**/knowledge/${knowledge.id}`)
  await page.getByRole('tab', { name: /^处理任务/ }).waitFor()
  check('Created card opens a dedicated knowledge route', new URL(page.url()).pathname === `/knowledge/${knowledge.id}`)
  check('Processing tasks remain a first-class tab', await page.getByRole('tab', { name: /^处理任务/ }).isVisible())
  await page.getByRole('button', { name: '发布', exact: true }).click()
  await expectPoll(async () => (await api(`/resources/${knowledge.id}`)).publishedVersion === 1, 10000, 'knowledge publication')
  await page.locator('.knowledge-upload-menu > summary').click()
  const content = '知识库界面验收材料。处理任务应当显示真实的解析、切片、索引状态，文件管理应保留原文与版本操作。'
  await page.locator('input[type=file][multiple]:not([webkitdirectory])').setInputFiles({ name: '界面验收资料.txt', mimeType: 'text/plain', buffer: Buffer.from(content) })
  await waitDocument('INDEXED')
  await page.getByRole('button', { name: '刷新文档', exact: true }).click()
  await page.getByRole('button', { name: '界面验收资料.txt', exact: true }).waitFor()
  check('Upload produces a real indexed document', currentDocument.chunkCount > 0)
  check('Download and version update remain available', await page.locator('.knowledge-document-actions').getByRole('link', { name: '原文', exact: true }).count() === 1 && await page.locator('.knowledge-update-version').count() === 1)
  await page.screenshot({ path: path.join(output, 'documents.png') })
  await page.getByRole('textbox', { name: '搜索文件', exact: true }).fill('no-file-' + tag)
  await page.getByText('没有匹配的文件', { exact: true }).waitFor()
  check('Document search filters actual rows', await page.locator('.knowledge-file-table tbody tr').count() === 0)
  await page.getByRole('textbox', { name: '搜索文件', exact: true }).fill('')
  await page.getByRole('button', { name: '切片', exact: true }).click()
  const chunkDialog = page.getByRole('dialog', { name: /文档切片/ })
  await chunkDialog.getByText(content, { exact: true }).waitFor()
  check('Chunk preview still loads real text', await chunkDialog.locator('article').count() > 0)
  await chunkDialog.getByRole('button', { name: '关闭', exact: true }).click()
  await showTab('检索测试')
  await page.getByLabel('检索问题').fill('处理任务')
  await page.getByRole('button', { name: '检索', exact: true }).click()
  await page.locator('.knowledge-search-panel .search-result').first().waitFor()
  check('Retrieval test returns actual vector search results', await page.locator('.knowledge-search-panel .search-result').count() > 0)
  await showTab('处理任务')
  check('Task details retain stage, attempts and timestamp columns', (await page.locator('.knowledge-jobs-panel th').allTextContents()).join('|').includes('阶段|状态|尝试次数|更新于'))
  await page.screenshot({ path: path.join(output, 'tasks.png') })
  await showTab('文件管理')
  rejectEmbeddings = true
  await page.locator('.knowledge-update-version input').setInputFiles({ name: '界面验收资料第二版.txt', mimeType: 'text/plain', buffer: Buffer.from(content + '\n这是第二版资料。') })
  await waitDocument('FAILED', 2)
  await showTab('处理任务')
  await page.getByRole('button', { name: '刷新进度', exact: true }).click()
  await page.locator('.knowledge-jobs-panel .text-danger').first().waitFor()
  check('Failed task exposes actual error and retry action', await page.locator('.knowledge-jobs-panel').getByRole('button', { name: '重试', exact: true }).count() > 0)
  await page.screenshot({ path: path.join(output, 'tasks-failed.png') })
  rejectEmbeddings = false
  await page.locator('.knowledge-jobs-panel').getByRole('button', { name: '重试', exact: true }).first().click()
  await waitDocument('INDEXED', 2)
  await page.getByRole('button', { name: '刷新进度', exact: true }).click()
  check('Task retry recovers the same document version', currentDocument.status === 'INDEXED' && currentDocument.sourceVersion === 2)
  // 仅向本轮资源加入扩展配置，验证新表单不会丢失未展示字段、显式依赖和并发版本。
  const beforeConfig = await api(`/resources/${knowledge.id}`)
  const retainedConfig = { ...beforeConfig.config, parserOptions: { verificationMarker: tag, keep: true } }
  await api(`/resources/${knowledge.id}`, 'PUT', { config: retainedConfig, explicitBindings: [model.id], recordVersion: beforeConfig.recordVersion })
  await page.goto(`${base}/knowledge/${knowledge.id}?tab=jobs`, { waitUntil: 'networkidle' })
  check('Direct task URL survives page reload', await page.getByRole('tab', { name: /^处理任务/ }).getAttribute('aria-selected') === 'true')
  await page.getByRole('button', { name: '配置', exact: true }).click()
  const config = page.getByRole('dialog', { name: '配置知识库', exact: true })
  check('Config form retains embedding model and description', await config.getByLabel('嵌入模型', { exact: true }).inputValue() === model.id && (await config.getByLabel('知识库描述').inputValue()).includes('仅用于'))
  await config.getByLabel('知识库描述').fill('仅用于知识库界面与处理任务回归，配置已编辑，验收后自动清理。')
  const savedResponse = page.waitForResponse(response => response.url().endsWith(`/api/resources/${knowledge.id}`) && response.request().method() === 'PUT')
  await config.getByRole('button', { name: '保存配置', exact: true }).click()
  const saveResult = await savedResponse, saved = await saveResult.json()
  check('Config update includes its original concurrency version', saveResult.request().postDataJSON().recordVersion === saved.recordVersion - 1)
  assert.deepEqual(saved.config, retainedConfig)
  assert.deepEqual(saved.explicitBindings, [model.id])
  check('Editing preserves full config and explicit dependencies', saved.description.includes('配置已编辑'))
  check('Editing retains absent optional model fields', !Object.hasOwn(saved.config, 'rerankModelId'))
  await page.getByRole('tab', { name: /^处理任务/ }).waitFor()
  await page.getByRole('link', { name: '知识库', exact: true }).click()
  await page.getByRole('textbox', { name: '搜索知识库', exact: true }).fill(name)
  await page.locator('.knowledge-card').first().waitFor()
  await expectPoll(async () => (await page.locator('.knowledge-card-main').innerText()).includes('1 文件'), 15000, 'card file count')
  check('Catalog card displays its real file count and model', (await page.locator('.knowledge-card').innerText()).includes(model.name))
  await page.screenshot({ path: path.join(output, 'catalog.png') })
  await page.setViewportSize({ width: 390, height: 844 })
  check('Mobile catalog has no horizontal page overflow', await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  await page.screenshot({ path: path.join(output, 'mobile-catalog.png') })
  await page.locator('.knowledge-card-main').click()
  await page.getByRole('button', { name: '界面验收资料第二版.txt', exact: true }).waitFor()
  report.mobileDetailLayout = await page.evaluate(() => ({ width: innerWidth, scrollWidth: document.documentElement.scrollWidth, overflowers: [...document.querySelectorAll('body *')].map(element => ({ element: element.tagName, class: typeof element.className === 'string' ? element.className : '', left: element.getBoundingClientRect().left, right: element.getBoundingClientRect().right, width: element.getBoundingClientRect().width, positionedIn: element.offsetParent?.className })).filter(element => element.right > innerWidth + 1).slice(0, 40) }))
  check('Mobile detail preserves navigation and tabs', await page.getByRole('tab', { name: /^处理任务/ }).isVisible() && await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
  await page.screenshot({ path: path.join(output, 'mobile-detail.png') })
  check('Mobile files table scrolls within its own panel', await page.locator('.knowledge-files-panel .table-wrap').evaluate(element => { element.scrollLeft = element.scrollWidth; return element.scrollLeft > 0 && document.documentElement.scrollWidth <= innerWidth }))
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto(base + '/resources/KNOWLEDGE?resource=' + knowledge.id, { waitUntil: 'networkidle' })
  await page.locator('.knowledge-editor').waitFor()
  check('Resource management shares the knowledge editor', await page.locator('.knowledge-editor').count() === 1)
  // 保留真实PUT执行，只延迟本轮响应；用户离开后不应被旧页面的保存回调带回知识库。
  await page.goto(base + '/knowledge/' + knowledge.id, { waitUntil: 'networkidle' })
  await page.getByRole('button', { name: '配置', exact: true }).click()
  const delayedConfig = page.getByRole('dialog', { name: '配置知识库', exact: true })
  await delayedConfig.getByLabel('知识库描述').fill('仅用于知识库界面与处理任务回归，迟到保存验证，验收后自动清理。')
  let releaseSave, saveReached
  const responseRelease = new Promise(resolve => { releaseSave = resolve })
  const serverSaved = new Promise(resolve => { saveReached = resolve })
  const savePath = base + '/api/resources/' + knowledge.id
  await page.route(savePath, async route => {
    if (route.request().method() !== 'PUT') return route.continue()
    const response = await route.fetch(); saveReached(); await responseRelease
    await route.fulfill({ response })
  })
  const delayedResponse = page.waitForResponse(response => response.url() === savePath && response.request().method() === 'PUT')
  await delayedConfig.getByRole('button', { name: '保存配置', exact: true }).click()
  await serverSaved
  await delayedConfig.getByRole('button', { name: '关闭', exact: true }).click()
  await page.locator('a[href="/graphs"]').click()
  await page.waitForURL('**/graphs')
  releaseSave(); await delayedResponse
  await page.waitForLoadState('networkidle')
  check('Late save response preserves the user current route', new URL(page.url()).pathname === '/graphs')
  await page.unroute(savePath)
  // 独立登录态验证本轮授权，既有用户配置和既有资源均不改动。
  for (const [userId, actions] of [['alice', ['USE']], ['bob', ['VIEW']]]) {
    const grant = await api('/resource-grants', 'POST', { resourceId: knowledge.id, subjectType: 'USER', subjectId: userId, actions, orgScope: 'SELF' })
    grantIds.add(grant.id)
    const limitedContext = await browser.newContext({ viewport: { width: 1440, height: 1000 } })
    permissionContexts.push(limitedContext)
    const login = await limitedContext.request.post(base + '/api/auth/login', { data: { userId } })
    assert.equal(login.status(), 200)
    const limitedPage = await limitedContext.newPage(), contentRequests = []
    limitedPage.on('pageerror', error => report.errors.push(error.message))
    limitedPage.on('request', request => { const url = new URL(request.url()); if (url.pathname === `/api/knowledge-spaces/${knowledge.id}/documents` || (url.pathname === '/api/jobs' && url.searchParams.get('resourceId') === knowledge.id)) contentRequests.push(url.pathname) })
    await limitedPage.goto(base + '/knowledge/' + knowledge.id, { waitUntil: 'networkidle' })
    if (userId === 'alice') {
      check('USE-only identity opens retrieval without files or tasks', await limitedPage.locator('.knowledge-search-panel').isVisible() && await limitedPage.getByRole('tab', { name: /^文件管理|^处理任务/ }).count() === 0)
      check('USE-only identity never requests independent document or task data', contentRequests.length === 0 && await limitedPage.getByRole('button', { name: '配置', exact: true }).count() === 0)
    } else {
      await limitedPage.getByRole('button', { name: '界面验收资料第二版.txt', exact: true }).waitFor()
      check('VIEW-only identity retains files and processing tasks without writes', await limitedPage.getByRole('tab', { name: /^处理任务/ }).isVisible() && await limitedPage.locator('.knowledge-upload-menu,.knowledge-update-version').count() === 0)
      await limitedPage.getByRole('button', { name: '配置', exact: true }).click()
      const readonly = limitedPage.getByRole('dialog', { name: '查看知识库', exact: true })
      check('VIEW-only config remains read-only with current model fallback', await readonly.getByLabel('嵌入模型', { exact: true }).isDisabled() && await readonly.getByLabel('嵌入模型', { exact: true }).inputValue() === model.id && await readonly.getByRole('button', { name: '保存配置', exact: true }).count() === 0)
    }
    await limitedContext.request.post(base + '/api/auth/logout')
    await limitedContext.close()
  }
  check('Browser reports no runtime errors', report.errors.length === 0)
  report.status = 'PASS'
  console.log(`KNOWLEDGE_UI_BROWSER_PASSED checks=${report.checks.length}`)
} catch (error) {
  report.status = 'FAIL'; report.failure = error.message; process.exitCode = 1
  await page.screenshot({ path: path.join(output, 'failure.png') }).catch(() => {})
  console.error(error.message)
} finally {
  // 先等待本轮索引清理结束，再移除本轮资源和个人文件；既有资源及审计不动。
  const cleanup = []
  try {
    for (const id of grantIds) await api(`/resource-grants/${id}`, 'DELETE')
    if (grantIds.size) cleanup.push('temporary resource grants removed')
    if (knowledge) {
      const docs = await documents()
      for (const doc of docs) { fileIds.add(doc.fileId); await api(`/knowledge-spaces/${knowledge.id}/documents/${doc.id}`, 'DELETE') }
      await expectPoll(async () => !(await api(`/jobs?resourceId=${knowledge.id}`)).some(job => ['QUEUED', 'RUNNING'].includes(job.status)), 30000, 'cleanup jobs')
      await api(`/resources/${knowledge.id}`, 'DELETE'); cleanup.push('temporary knowledge and its indexes removed')
    }
    if (model) { await api(`/resources/${model.id}`, 'DELETE'); cleanup.push('temporary embedding model removed') }
    for (const id of fileIds) { const response = await context.request.delete(base + '/api/files/' + id); cleanup.push(`temporary file cleanup HTTP ${response.status()}`) }
    await context.request.post(base + '/api/auth/logout')
  } catch (error) { cleanup.push('cleanup failed: ' + error.message); report.status = 'FAIL'; process.exitCode = 1 }
  report.cleanup = cleanup
  report.finishedAt = new Date().toISOString()
  fs.writeFileSync(path.join(output, 'browser-result.json'), JSON.stringify(report, null, 2) + '\n')
  for (const limitedContext of permissionContexts) await limitedContext.close().catch(() => {})
  await browser.close(); await new Promise(resolve => provider.close(resolve))
}
