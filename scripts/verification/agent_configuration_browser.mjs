// 智能体配置改造的真实 Chrome 验收，只创建并清理本轮合成资源，不调用生产模型。
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'

const root = path.resolve(import.meta.dirname, '../..'), output = path.join(root, 'evidence/agent-configuration/browser')
fs.mkdirSync(output, { recursive: true }); process.env.TMPDIR = path.join(root, 'runtime/tmp')
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const base = 'http://10.2.26.80:15173', tag = Date.now().toString(36), prefix = `配置界面验收-${tag}`
const report = { command: 'node scripts/verification/agent_configuration_browser.mjs', cwd: root, checks: [], errors: [], status: 'RUNNING' }
const created = [], files = new Set()
// 每次写入登记合成资源，脚本异常中断后仍可按精确ID恢复清理。
function manifest() { fs.writeFileSync(path.join(output, 'fixtures.json'), JSON.stringify({ prefix, resourceIds: created, fileIds: [...files] }, null, 2) + '\n') }
manifest()
const browser = await chromium.launch({ executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } }), page = await context.newPage()
page.setDefaultTimeout(20000); page.on('pageerror', error => report.errors.push(error.message))
// 不打开用户原会话，异常导航也不能读取该会话正文。
await context.route('**/api/sessions/c2a7d1ed-0538-4aee-bbe5-8b067f2779ba/**', route => route.abort())
function check(name, value) { assert.ok(value, name); report.checks.push(name); console.log('PASS ' + name) }
async function api(route, method = 'GET', data) {
  const response = await context.request.fetch(base + '/api' + route, { method, data, timeout: 60000 })
  assert.equal(response.status(), 200, `${method} ${route}`)
  const text = await response.text(); return text ? JSON.parse(text) : undefined
}
async function create(type, suffix, config = {}) {
  const resource = await api('/resources', 'POST', { type, name: `${prefix}-${suffix}`, ownerOrgId: 'group', config, explicitBindings: [] })
  created.push(resource.id); manifest(); return resource
}
const card = resource => page.locator(`#catalog-resource-${resource.id}`)
async function waitSaved(method) {
  return page.waitForResponse(response => response.url().includes('/api/resources') && response.request().method() === method)
}

try {
  await page.goto(base + '/agents', { waitUntil: 'domcontentloaded' })
  await page.getByLabel(/^选择模拟身份/).selectOption('admin')
  await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await page.getByRole('heading', { name: '智能体', exact: true }).waitFor()
  check('Agent catalog has its own route and navigation', new URL(page.url()).pathname === '/agents' && await page.locator('nav a[href="/agents"]').count() === 1)
  check('Model providers and workflows have separate navigation entries', await page.locator('nav a[href="/models"]').count() === 1 && await page.locator('nav a[href="/workflows"]').count() === 1)
  const model = await create('MODEL', '模型', { baseUrl: 'http://127.0.0.1:9/v1', model: 'browser-configuration-fixture', provider: '界面验收', protocol: 'OPENAI_COMPATIBLE', capabilities: ['CHAT'] })
  await api(`/resources/${model.id}/publish`, 'POST', {})
  const capabilities = []
  for (const type of ['KNOWLEDGE', 'SKILL', 'TOOL', 'SCRIPT', 'MCP']) capabilities.push(await create(type, type, type === 'TOOL' ? { kind: 'HTTP', readOnly: true } : {}))

  await page.getByRole('button', { name: '新建智能体', exact: true }).first().click()
  let dialog = page.getByRole('dialog', { name: '新建智能体', exact: true })
  await dialog.getByLabel('智能体名称').fill(`${prefix}-子智能体`)
  await dialog.getByLabel('智能体角色').selectOption('SUB')
  await dialog.getByLabel(/^对话模型/).selectOption(model.id)
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=', 'base64')
  const uploadedResponse = page.waitForResponse(response => response.url().endsWith('/api/files') && response.request().method() === 'POST')
  await dialog.locator('input[type=file]').setInputFiles({ name: `${prefix}.png`, mimeType: 'image/png', buffer: png })
  const uploaded = await (await uploadedResponse).json(); files.add(uploaded.id); manifest()
  await dialog.getByRole('button', { name: '保存智能体草稿', exact: true }).waitFor()
  await page.waitForFunction(() => { const image = document.querySelector('.agent-editor-avatar img'); return image?.complete && image.naturalWidth > 0 })
  check('Uploaded avatar renders in the Agent editor', true)
  const subResponse = waitSaved('POST')
  await dialog.getByRole('button', { name: '保存智能体草稿', exact: true }).click()
  const sub = await (await subResponse).json(); created.push(sub.id); manifest()
  await card(sub).waitFor()
  check('Sub Agent role and avatar persist in dedicated catalog', sub.agentRole === 'SUB' && sub.config.avatarFileId === uploaded.id && await card(sub).getByText('子 Agent', { exact: true }).count() === 1)
  await page.waitForFunction(id => { const image = document.querySelector(`#catalog-resource-${id} img`); return image?.complete && image.naturalWidth > 0 }, sub.id)
  const subPublished = page.waitForResponse(response => response.url().endsWith(`/resources/${sub.id}/publish`))
  await card(sub).getByRole('button', { name: '发布', exact: true }).click(); await subPublished

  await page.getByRole('button', { name: '新建智能体', exact: true }).first().click()
  dialog = page.getByRole('dialog', { name: '新建智能体', exact: true })
  await dialog.getByLabel('智能体名称').fill(`${prefix}-主智能体`)
  await dialog.getByLabel(/^对话模型/).selectOption(model.id)
  await dialog.getByRole('button', { name: '能力绑定', exact: true }).click()
  check('Agent editor groups all five capability types', await dialog.locator('.agent-binding-group').count() === 5)
  for (const item of capabilities) await dialog.locator('label.binding-option').filter({ hasText: item.name }).locator('input').check()
  await page.screenshot({ path: path.join(output, 'agent-capabilities.png') })
  await dialog.getByRole('button', { name: '子智能体', exact: true }).click()
  await dialog.locator('label.binding-option').filter({ hasText: sub.name }).locator('input').check()
  check('Main Agent can select the independent Sub Agent', await dialog.locator('label.binding-option').filter({ hasText: sub.name }).locator('input').isChecked())
  await page.screenshot({ path: path.join(output, 'agent-children.png') })
  const mainResponse = waitSaved('POST')
  await dialog.getByRole('button', { name: '保存智能体草稿', exact: true }).click()
  let main = await (await mainResponse).json(); created.push(main.id); manifest()
  await card(main).waitFor()
  check('All capability bindings and Sub Agent are saved together', [...capabilities.map(item => item.id), sub.id].every(id => main.explicitBindings.includes(id)))

  main = await api(`/resources/${main.id}`, 'PUT', { config: { ...main.config, timeoutSeconds: 31 }, category: '合成分类', tags: ['验收'], recordVersion: main.recordVersion })
  await page.goto(`${base}/resources/AGENT?resource=${main.id}&source=verification#config`, { waitUntil: 'networkidle' })
  dialog = page.getByRole('dialog', { name: `配置 · ${main.name}`, exact: true })
  await dialog.waitFor()
  check('Legacy Agent deep link retains exact resource query and hash', new URL(page.url()).pathname === '/agents' && new URL(page.url()).searchParams.get('source') === 'verification' && new URL(page.url()).hash === '#config')
  await dialog.getByLabel('智能体说明', { exact: true }).fill('修改说明并保留所有依赖、版本及未展示参数')
  const updatedResponse = waitSaved('PUT')
  await dialog.getByRole('button', { name: '保存智能体草稿', exact: true }).click()
  const updated = await (await updatedResponse).json()
  check('Agent edit retains hidden config, metadata and explicit bindings', updated.config.timeoutSeconds === 31 && updated.category === '合成分类' && updated.tags.includes('验收') && updated.explicitBindings.length === 6 && updated.recordVersion > main.recordVersion)

  await page.goto(`${base}/resources/TOOL?resource=${capabilities[2].id}`, { waitUntil: 'networkidle' })
  dialog = page.getByRole('dialog', { name: `配置 · ${capabilities[2].name}`, exact: true })
  await dialog.getByRole('button', { name: '绑定依赖', exact: true }).click()
  check('Capability form no longer offers Agent reverse binding', await dialog.locator('.binding-option').filter({ hasText: sub.name }).count() === 0 && await dialog.locator('.binding-option').filter({ hasText: main.name }).count() === 0)
  await dialog.getByRole('button', { name: '取消', exact: true }).click()

  await page.goto(base + '/models', { waitUntil: 'networkidle' })
  check('Model page exposes provider filters and existing model', await page.getByRole('heading', { name: '模型供应商', exact: true }).isVisible() && await page.getByLabel('模型厂商', { exact: true }).isVisible() && await card(model).count() === 1)
  await page.getByRole('button', { name: '添加模型', exact: true }).first().click()
  check('Model page opens its dedicated provider wizard', await page.getByRole('dialog', { name: '添加模型 · 分步配置', exact: true }).isVisible())
  await page.getByRole('dialog').getByRole('button', { name: '取消', exact: true }).click()
  await page.screenshot({ path: path.join(output, 'model-providers.png') })

  await page.goto(base + '/workflows', { waitUntil: 'networkidle' })
  check('Workflow route starts with a directory rather than a canvas', await page.getByRole('heading', { name: '工作流', exact: true }).isVisible() && await page.locator('.workflow-shell').count() === 0)
  await page.getByRole('button', { name: '新建工作流', exact: true }).first().click()
  dialog = page.getByRole('dialog', { name: '新建工作流', exact: true })
  await dialog.getByLabel('资源名称').fill(`${prefix}-工作流`)
  await dialog.getByLabel(/^维护组织/).selectOption('group')
  const workflowResponse = waitSaved('POST')
  await dialog.getByRole('button', { name: '保存草稿', exact: true }).click()
  const workflow = await (await workflowResponse).json(); created.push(workflow.id); manifest()
  await page.waitForURL(`**/workflows/${workflow.id}/canvas`)
  await page.locator('.workflow-shell').waitFor()
  check('New workflow opens exactly its returned resource ID canvas', await page.locator('.canvas-toolbar').getByText(workflow.name, { exact: true }).isVisible())
  const other = await create('WORKFLOW', '另一工作流', { nodes: [{ id: 'start', type: 'START', name: '开始', config: {}, position: { x: 100, y: 100 } }, { id: 'end', type: 'END', name: '结束', config: {}, position: { x: 400, y: 100 } }], edges: [{ id: 'start-end', source: 'start', target: 'end' }], inputSchema: {} })
  await page.goto(`${base}/workflows/${other.id}/canvas`, { waitUntil: 'networkidle' })
  check('Direct canvas reload loads the requested workflow', await page.locator('.canvas-toolbar').getByText(other.name, { exact: true }).isVisible() && await page.locator('.workflow-node').count() === 2)
  await page.getByRole('button', { name: /^大模型/ }).first().click()
  check('Canvas node editing remains available', await page.locator('.workflow-node').count() === 3)
  await page.getByRole('button', { name: '撤销画布修改', exact: true }).click()
  check('Undo restores the workflow', await page.locator('.workflow-node').count() === 2)
  await page.getByRole('button', { name: '恢复画布修改', exact: true }).click()
  check('Redo restores the edit', await page.locator('.workflow-node').count() === 3)
  await page.getByRole('button', { name: '撤销画布修改', exact: true }).click()
  const [publication] = await Promise.all([page.waitForResponse(response => response.url().endsWith(`/resources/${other.id}/publish`)), page.getByRole('button', { name: '发布版本', exact: true }).click()])
  check('Workflow still publishes from its selected canvas', publication.status() === 200)
  await page.screenshot({ path: path.join(output, 'workflow-canvas.png') })
  await page.goto(base + '/workflows/nonexistent-verification-id/canvas', { waitUntil: 'networkidle' })
  check('Unknown workflow never falls back to the first workflow', await page.getByRole('heading', { name: '工作流不可用', exact: true }).isVisible() && await page.locator('.workflow-shell').count() === 0)

  await page.goto(`${base}/agents/${sub.id}/chat`, { waitUntil: 'networkidle' })
  await page.waitForFunction(() => Array.from(document.images).some(image => image.src.includes('/api/agents/') && image.complete && image.naturalWidth > 0))
  check('Dedicated Agent chat renders the published avatar', true)
  await page.screenshot({ path: path.join(output, 'agent-chat-avatar.png') })
  await page.goto(`${base}/agents?resource=${sub.id}`, { waitUntil: 'networkidle' })
  dialog = page.getByRole('dialog', { name: `配置 · ${sub.name}`, exact: true })
  await dialog.getByRole('button', { name: '移除头像', exact: true }).click()
  const removedAvatarResponse = waitSaved('PUT')
  await dialog.getByRole('button', { name: '保存智能体草稿', exact: true }).click()
  const removed = await (await removedAvatarResponse).json()
  check('Removing draft avatar clears the reference', removed.config.avatarFileId === '' && removed.avatarUrl === '')
  const versionAvatar = await context.request.get(`${base}/api/agents/${sub.id}/avatar?publishedVersion=1`)
  check('Avatar removal preserves the published snapshot', versionAvatar.status() === 200)

  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto(`${base}/agents?resource=${main.id}`, { waitUntil: 'networkidle' })
  await page.getByRole('dialog').waitFor()
  check('Agent form fits a mobile viewport', await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1))
  await page.screenshot({ path: path.join(output, 'agent-mobile.png') })
  check('No browser runtime exceptions', report.errors.length === 0)
  report.status = 'PASS'
  console.log(`AGENT_CONFIGURATION_BROWSER_PASSED checks=${report.checks.length}`)
} catch (error) {
  report.status = 'FAIL'; report.failure = error.message; process.exitCode = 1
  await page.screenshot({ path: path.join(output, 'failure.png') }).catch(() => {})
  console.error(error.message)
} finally {
  // 对话框/未保存确认只影响测试页；清理严格使用本轮返回的资源ID。
  for (const id of created.reverse()) await api(`/resources/${id}`, 'DELETE').catch(() => { report.errors.push('Cleanup resource failed: ' + id); process.exitCode = 1 })
  for (const id of files) await api(`/files/${id}`, 'DELETE').catch(() => { report.errors.push('Cleanup file failed: ' + id); process.exitCode = 1 })
  await context.request.post(base + '/api/auth/logout').catch(() => {})
  fs.writeFileSync(path.join(output, 'result.json'), JSON.stringify(report, null, 2) + '\n')
  await browser.close()
}
