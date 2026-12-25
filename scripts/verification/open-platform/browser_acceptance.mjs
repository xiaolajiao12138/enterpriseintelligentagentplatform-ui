#!/usr/bin/env node
/** 开放平台真实浏览器验收；--ready 不访问服务，只有主代理冻结并重启后才允许 --run。 */
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import http from 'node:http'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const args = new Set(process.argv.slice(2))
const only = process.argv.find(item => item.startsWith('--only='))?.slice(7) || 'all'
const reuseDefaultPath = process.argv.find(item => item.startsWith('--reuse-default='))?.slice(16)
const reuseBundlesPath = process.argv.find(item => item.startsWith('--reuse-bundles='))?.slice(16)
const reuseGrantsPath = process.argv.find(item => item.startsWith('--reuse-grants='))?.slice(15)
if (!['all', 'chat', 'admin', 'keys'].includes(only)) throw new Error('Unsupported --only selection')
if (!args.has('--run')) {
  console.log('OPEN_BROWSER_READY: syntax loaded; no browser, request or business write executed.')
  process.exit(0)
}
if (!args.has('--service-ready')) throw new Error('--run requires main-agent --service-ready authorization')
if (only === 'keys' && (!reuseBundlesPath || !reuseGrantsPath)) throw new Error('Key-only execution requires passed bundle and grant evidence')
const base = 'http://127.0.0.1:15173', backend = 'http://127.0.0.1:18080'
const protectedSession = 'c2a7d1ed-0538-4aee-bbe5-8b067f2779ba'
const prefix = `open-browser-${new Date().toISOString().replace(/[-:.TZ]/g, '')}-${crypto.randomBytes(3).toString('hex')}`
const output = path.join(root, 'evidence/open-platform/browser', prefix)
fs.mkdirSync(path.join(output, 'tmp'), { recursive: true })
fs.mkdirSync(path.join(output, 'downloads'), { recursive: true })
process.env.TMPDIR = path.join(output, 'tmp')
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const report = { command: `node scripts/verification/open-platform/browser_acceptance.mjs ${process.argv.slice(2).join(' ')}`, cwd: root, prefix, only, startedAt: new Date().toISOString(), assertions: 0, checks: [], requests: [], errors: [], screenshots: [], created: {}, fixture: { requests: [] } }
report.observerCoverage = { pageApiResponses: true, mainDocumentResponses: true, fixtureContextApiResponses: true, nodeKeyResponses: true }
let browser, context, page, fixture, currentCase = 'setup', secret = '', rotatedSecret = '', exitCode = 1
let model, agent, skill, bundle, secondBundle, key, keyRun, keyRequestId
let nextProviderDelayMs = 0
const ownResources = new Set(), ownSessions = new Set(), ownBundles = new Set(), deletedResources = new Set(), expectedHttp = new Set()
const wait = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds))

/** 断言证据仅记录固定名称，不记录参与比较的正文、Cookie 或 Key。 */
function check(condition, label) {
  if (!condition) throw new Error(label)
  report.assertions++
}
/** 只在允许产物目录落盘元数据；不序列化原始响应或浏览器 storage。 */
function persist() { fs.writeFileSync(path.join(output, 'result.json'), JSON.stringify(report, null, 2) + '\n') }
/** 源码和运行 JAR 读取摘要，不解包、不重建也不读取应用配置中的凭证。 */
function frozenFiles() {
  const files = []
  function walk(directory) { for (const item of fs.readdirSync(directory, { withFileTypes: true })) { const filename = path.join(directory, item.name); if (item.isDirectory()) walk(filename); else if (item.isFile()) files.push(filename) } }
  walk(path.join(root, 'web/src')); walk(path.join(root, 'server/src/main'))
  files.push(path.join(root, 'runtime/app/newplatform-server-1.0.0.jar'))
  return Object.fromEntries(files.sort().map(filename => [path.relative(root, filename), crypto.createHash('sha256').update(fs.readFileSync(filename)).digest('hex')]))
}
/** 请求只保留方法、路由、状态；参数与认证不进入证据。 */
async function observe() {
  page.on('pageerror', error => report.errors.push({ case: currentCase, kind: 'pageerror', name: error.name }))
  page.on('response', response => {
    const url = new URL(response.url())
    const document = response.request().isNavigationRequest()
    if (url.origin !== base || !(url.pathname.startsWith('/api/') || document)) return
    const item = { case: currentCase, method: response.request().method(), path: url.pathname, status: response.status(), ...(document ? { document: true } : {}) }
    item.expected = expectedHttp.has(`${item.method} ${item.path} ${item.status}`) || url.pathname === '/api/auth/me' && item.status === 401 && currentCase === 'setup'
    report.requests.push(item)
    if (item.status >= 400 && !item.expected) report.errors.push({ ...item, kind: 'http' })
  })
  page.on('requestfailed', request => {
    const url = new URL(request.url()), error = request.failure()?.errorText || ''
    if (url.origin === base && !error.includes('ERR_ABORTED')) report.errors.push({ case: currentCase, kind: 'requestfailed', path: url.pathname })
  })
  page.on('dialog', dialog => dialog.accept())
  await page.route('**/api/**', route => {
    if (route.request().url().includes(protectedSession)) { report.errors.push({ kind: 'protected-session-blocked', case: currentCase }); return route.abort() }
    return route.continue()
  })
}
/** 屏蔽所有会话内容和秘密展示；保留页面结构、状态及合成资源名。 */
async function screenshot(name) {
  const filename = `${String(report.screenshots.length + 1).padStart(2, '0')}-${name}.png`
  if (!name.includes('FAIL')) { await wait(160); await page.locator('.loading-state').first().waitFor({ state: 'hidden' }) }
  const sessionId = new URL(page.url()).searchParams.get('session')
  const privateContent = ownSessions.has(sessionId) ? '' : ',.message-content'
  await page.screenshot({ path: path.join(output, filename), fullPage: false, mask: [page.locator('.chat-history-row .run-record,.session-sidebar,.secret-field textarea,.credential-field input,.run-record .prompt' + privateContent)] })
  const relative = path.relative(root, path.join(output, filename)); report.screenshots.push(relative); return relative
}
/** 按真实页面操作划分验收项，失败保留事实和截图，随后交由主代理决定修复。 */
async function step(name, task) {
  currentCase = name
  const start = report.assertions, errors = report.errors.length
  try {
    await task()
    check(report.errors.length === errors, `${name}: no unexpected browser or HTTP errors`)
    report.checks.push({ name, status: 'PASS', assertions: report.assertions - start, screenshot: await screenshot(name) })
    console.log(`PASS ${name}`)
  } catch (error) {
    let shot
    try { shot = await screenshot(`${name}-FAIL`) } catch { /* 浏览器关闭时不覆盖原始失败。 */ }
    const failure = { name, status: 'FAIL', assertions: report.assertions - start, reason: String(error.message).split('\n')[0].slice(0, 220), location: String(error.stack || '').split('\n').find(line => line.includes('browser_acceptance.mjs:'))?.trim(), screenshot: shot }
    report.checks.push(failure); console.log(`FAIL ${name}: ${failure.reason}`)
    throw new Error(`Case failed: ${name}`)
  } finally { persist() }
}
/** 真实 Cookie 只由 Playwright 的非持久 browser context 管理，不导出。 */
async function api(method, route, body, statuses = [200]) {
  if (route.includes(protectedSession)) throw new Error('Protected session refused')
  const response = await context.request.fetch(base + '/api' + route, { method, ...(body === undefined ? {} : { data: body }) })
  const item = { case: currentCase, transport: 'browser-context-api', method, path: '/api' + route.split('?')[0], status: response.status(), expected: statuses.includes(response.status()) }
  report.requests.push(item)
  if (item.status >= 400 && !item.expected) report.errors.push({ ...item, kind: 'http' })
  check(statuses.includes(response.status()), `fixture API ${method} ${route}: HTTP ${response.status()}`)
  return await response.json()
}
/** Node 内存调用独立 Key，不将请求/响应正文、Bearer 或 Cookie 写入文件。 */
async function keyApi(method, route, body, value = secret, statuses = [200], requestId = crypto.randomUUID()) {
  const response = await fetch(backend + '/api' + route, { method, headers: { Authorization: `Bearer ${value}`, 'X-Request-Id': requestId, 'X-Trace-Id': requestId, ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) }, body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(45000) })
  const text = await response.text(); let result
  try { result = JSON.parse(text) } catch { result = null }
  // 对账只使用服务器响应ID，同时验证客户端传入的追踪头不会成为可信身份。
  const actualRequestId = response.headers.get('x-request-id'), traceId = response.headers.get('x-trace-id')
  report.requests.push({ case: currentCase, transport: 'node-key-memory', method, path: '/api' + route, status: response.status, expected: statuses.includes(response.status), requestId: actualRequestId, traceId })
  check(statuses.includes(response.status), `Key API ${method} ${route}: HTTP ${response.status}`)
  check(Boolean(actualRequestId) && actualRequestId !== requestId && Boolean(traceId) && traceId !== requestId, 'Key request and trace IDs originate on the server')
  return { body: result, sse: text, status: response.status, requestId: actualRequestId, traceId }
}
/** 路由访问仅使用真实浏览器导航，等待当前页面的 loading 结束。 */
async function go(route) {
  await page.goto(base + route, { waitUntil: 'domcontentloaded' })
  await page.locator('.app-shell').waitFor()
  await page.locator('.loading-state').first().waitFor({ state: 'hidden' })
}
/** 独占合成资源使用唯一前缀，不改已有目录、模型配置或用户设置。 */
async function createResource(type, name, config = {}, publish = true) {
  const created = await api('POST', '/resources', { type, name: `${prefix}-${name}`, description: '本轮开放平台浏览器隔离验收', ownerOrgId: 'group', config, bindings: [] })
  ownResources.add(created.id); report.created[name] = { id: created.id, name: created.name, type }
  return publish ? api('POST', `/resources/${created.id}/publish`, {}) : created
}
/** 随机 loopback OpenAI SSE 提供商只保存协议布尔值与用量，不保存消息。 */
async function startFixture() {
  fixture = http.createServer(async (request, response) => {
    try {
      let bytes = ''; for await (const chunk of request) bytes += chunk
      const body = JSON.parse(bytes); bytes = ''
      const delayMs = nextProviderDelayMs; nextProviderDelayMs = 0
      const fact = { pathMatches: request.url === '/v1/chat/completions', modelMatches: body.model === prefix, streamEnabled: body.stream === true, usageSent: false, delayedTerminal: delayMs > 0 }
      report.fixture.requests.push(fact)
      response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' })
      const header = { id: prefix, object: 'chat.completion.chunk', created: Math.floor(Date.now() / 1000), model: prefix }
      response.write(`data: ${JSON.stringify({ ...header, choices: [{ index: 0, delta: { role: 'assistant', content: 'ok' }, finish_reason: null }] })}\n\n`)
      await wait(delayMs || 80)
      response.end(`data: ${JSON.stringify({ ...header, choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 20, completion_tokens: 5, total_tokens: 25 } })}\n\ndata: [DONE]\n\n`)
      fact.usageSent = true
    } catch { report.fixture.errors = (report.fixture.errors || 0) + 1; response.writeHead(500).end() }
  })
  await new Promise(resolve => fixture.listen(0, '127.0.0.1', resolve))
  report.fixture.port = fixture.address().port
}
/** 等待后端真实 Run 终态；报告仅保留 ID、状态和错误码。 */
async function waitRun(sessionId, keyMode = false, expectedId = '') {
  for (let attempt = 0; attempt < 80; attempt++) {
    const rows = keyMode ? (await keyApi('GET', '/runs')).body : await api('GET', '/runs')
    const value = rows.filter(item => item.sessionId === sessionId && (!expectedId || item.id === expectedId)).sort((a, b) => String(b.acceptedAt || b.createdAt || '').localeCompare(String(a.acceptedAt || a.createdAt || '')))[0]
    if (value && ['COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'].includes(value.status)) {
      check(value.status === 'COMPLETED', `owned run terminal is ${value.status}, errorCode=${value.errorCode || ''}`)
      const summary = { id: value.id, sessionId, resourceId: value.resourceId, status: value.status, ...(value.apiKeyId ? { apiKeyId: value.apiKeyId, requestId: value.requestId } : {}) }
      report.created.runs ||= []; report.created.runs.push(summary); return value
    }
    await wait(250)
  }
  throw new Error('Owned run did not reach terminal before timeout')
}
/** 聊天消息始终由输入框及发送按钮提交；结果正文只在内存中核对。 */
async function sendChat(resourceId, label) {
  await page.getByLabel('任务输入', { exact: true }).fill(`${prefix}-${label}`)
  await page.getByRole('button', { name: '发送任务', exact: true }).click()
  await page.waitForURL(url => Boolean(url.searchParams.get('session')))
  const sessionId = new URL(page.url()).searchParams.get('session')
  check(sessionId !== protectedSession, 'new browser session does not target protected session')
  ownSessions.add(sessionId)
  const run = await waitRun(sessionId)
  check(run.resourceId === resourceId, 'browser submission uses chosen resource')
  await page.locator('.chat-message.assistant .message-content').last().waitFor()
  return sessionId
}
/** 小屏验证以 document 的真实布局宽度为准，不用模拟 DOM。 */
async function mobile(name) {
  await wait(200); await page.locator('.loading-state').first().waitFor({ state: 'hidden' })
  if (new URL(page.url()).searchParams.has('session') && name.includes('chat')) await page.locator('.chat-message.assistant .message-content').last().waitFor()
  await page.setViewportSize({ width: 390, height: 844 }); await wait(120)
  const dimensions = await page.evaluate(() => ({ width: innerWidth, scroll: document.documentElement.scrollWidth, body: document.body.scrollWidth }))
  check(dimensions.scroll <= dimensions.width + 1 && dimensions.body <= dimensions.width + 1, `${name}: mobile page has no horizontal overflow`)
  report.checks.push({ name: `${name}-mobile-width`, status: 'PASS', dimensions, screenshot: await screenshot(`${name}-mobile`) })
  await page.setViewportSize({ width: 1600, height: 1100 })
}
/** 双路由验证默认直接模型与固定应用身份，并恢复同一真实持久会话。 */
async function chatCases() {
  let modelSession, agentSession
  if (reuseDefaultPath) {
    await step('default-final-empty-mobile', async () => {
      await go('/workbench')
      await page.getByLabel('选择聊天模型', { exact: true }).click()
      await page.locator('button.model-option').filter({ hasText: model.name }).click()
      await page.locator('.default-greeting h1').waitFor()
      await screenshot('default-final-empty')
      await mobile('default-chat')
    })
  }
  if (!reuseDefaultPath) {
  await step('default-model-chat', async () => {
    await go('/workbench')
    await page.locator('.chat-workspace[data-chat-mode="default"]').waitFor()
    check(await page.locator('.fixed-application').count() === 0, 'default mode has no fixed application')
    await page.getByLabel('选择聊天模型', { exact: true }).click()
    await page.locator('button.model-option').filter({ hasText: model.name }).click()
    check((await page.getByLabel('选择聊天模型', { exact: true }).innerText()).includes(model.name), 'default picker displays selected model')
    await screenshot('default-empty-model-selection')
    modelSession = await sendChat(model.id, 'default-send')
    check(new URL(page.url()).pathname === '/workbench', 'direct model run stays in default route')
    check(await page.locator('.chat-run-sidebar').count() === 0, 'execution details initially collapsed')
  })
  await step('default-refresh-and-history', async () => {
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.locator('.chat-workspace[data-chat-mode="default"]').waitFor()
    await page.locator('.chat-message.assistant .message-content').last().waitFor()
    check(new URL(page.url()).searchParams.get('session') === modelSession, 'default refresh preserves owned session')
    await page.getByRole('button', { name: '开启新对话', exact: true }).click()
    await page.getByRole('button', { name: '会话历史', exact: true }).click()
    const history = page.getByRole('dialog')
    await history.locator('.chat-history-row .run-record').filter({ hasText: prefix }).click()
    await page.waitForURL(url => url.searchParams.get('session') === modelSession)
    check(new URL(page.url()).pathname === '/workbench', 'model history restores default route')
    await mobile('default-chat')
  })
  }
  await step('agent-entry-fixed-chat', async () => {
    await go('/workbench')
    await page.getByRole('button', { name: '开启新对话', exact: true }).click()
    await page.locator('.quick-tabs button').filter({ hasText: /^智能体$/ }).click()
    const quick = page.locator('button.quick-application').filter({ hasText: agent.name })
    if (await quick.count()) await quick.click()
    else {
      // 常用入口只显示前四项；从真实资源目录定位本轮资源，不点击他人的应用。
      await page.getByRole('link', { name: '智能体', exact: true }).click()
      await page.getByLabel('搜索资源', { exact: true }).fill(agent.name)
      await page.locator('.resource-card').filter({ hasText: agent.name }).getByRole('button', { name: '运行', exact: true }).click()
    }
    await page.waitForURL(url => url.pathname === `/agents/${agent.id}/chat`)
    await page.locator('.chat-workspace[data-chat-mode="agent"]').waitFor()
    await page.locator('.chat-identity strong').filter({ hasText: agent.name }).waitFor()
    check((await page.locator('.chat-identity strong').innerText()).includes(agent.name), 'dedicated page shows fixed agent identity')
    check(await page.locator('.chat-model-picker').count() === 0, 'dedicated page has no model picker')
    check(await page.locator('.fixed-application').count() === 1, 'dedicated page displays application input context')
    await screenshot('agent-empty-fixed-identity')
    agentSession = await sendChat(agent.id, 'agent-send')
    check(new URL(page.url()).pathname === `/agents/${agent.id}/chat`, 'agent submission remains dedicated route')
  })
  await step('agent-refresh-history-new-session', async () => {
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.locator('.chat-message.assistant .message-content').last().waitFor()
    check(new URL(page.url()).searchParams.get('session') === agentSession, 'agent refresh preserves session')
    check((await page.locator('.chat-identity strong').innerText()).includes(agent.name), 'agent refresh preserves identity')
    await page.getByRole('button', { name: '开启新对话', exact: true }).click()
    await page.waitForURL(url => url.pathname === `/agents/${agent.id}/chat` && !url.searchParams.has('session'))
    check(new URL(page.url()).pathname === `/agents/${agent.id}/chat`, 'new dedicated session preserves agent route')
    check((await page.locator('.chat-identity strong').innerText()).includes(agent.name), 'new dedicated session preserves agent identity')
    await page.getByRole('button', { name: '会话历史', exact: true }).click()
    await page.getByRole('dialog').locator('.chat-history-row .run-record').filter({ hasText: prefix }).click()
    await page.waitForURL(url => url.searchParams.get('session') === agentSession)
    check(new URL(page.url()).pathname === `/agents/${agent.id}/chat`, 'agent history restores dedicated route')
    await mobile('agent-chat')
  })
  await step('legacy-resource-and-session-links', async () => {
    await go(`/workbench?resource=${agent.id}`)
    await page.waitForURL(url => url.pathname === `/agents/${agent.id}/chat`)
    await page.locator('.chat-identity strong').filter({ hasText: agent.name }).waitFor()
    check((await page.locator('.chat-identity strong').innerText()).includes(agent.name), 'legacy agent resource link migrates identity')
    await go(`/workbench?session=${agentSession}`)
    await page.waitForURL(url => url.pathname === `/agents/${agent.id}/chat` && url.searchParams.get('session') === agentSession)
    await page.locator('.chat-message.assistant .message-content').last().waitFor()
    await page.getByRole('button', { name: '返回默认聊天', exact: true }).click()
    await page.waitForURL(url => url.pathname === '/workbench')
    await go(`/workbench?resource=${model.id}`)
    await page.locator('.chat-workspace[data-chat-mode="default"]').waitFor()
    await page.getByLabel('选择聊天模型', { exact: true }).filter({ hasText: model.name }).waitFor()
    check((await page.getByLabel('选择聊天模型', { exact: true }).innerText()).includes(model.name), 'legacy model resource remains default mode')
  })
  await step('schema-new-session-resets-fields', async () => {
    const structured = await createResource('AGENT', 'schema-agent', { modelId: model.id, maxSteps: 2, inputSchema: { type: 'object', properties: { task: { type: 'string', title: '验证任务', minLength: 1 } }, required: ['task'] } })
    await go(`/agents/${structured.id}/chat`)
    const field = () => page.locator('.schema-input').getByLabel(/^验证任务/)
    await field().fill(`${prefix}-schema-input`)
    await page.getByRole('button', { name: '发送任务', exact: true }).click()
    await page.waitForURL(url => Boolean(url.searchParams.get('session')))
    const sessionId = new URL(page.url()).searchParams.get('session'); ownSessions.add(sessionId)
    await waitRun(sessionId)
    await page.getByRole('button', { name: '开启新对话', exact: true }).click()
    await page.waitForURL(url => url.pathname === `/agents/${structured.id}/chat` && !url.searchParams.has('session'))
    await field().waitFor()
    check(await field().inputValue() === '', 'same Schema agent new session clears old field value')
    check(await page.getByRole('button', { name: '发送任务', exact: true }).isDisabled(), 'cleared required Schema field disables submit')
    check((await page.locator('.chat-identity strong').innerText()).includes(structured.name), 'Schema reset preserves fixed agent identity')
  })
  await step('running-second-run-history-resumes-latest', async () => {
    await go(`/agents/${agent.id}/chat?session=${agentSession}`)
    await page.locator('.chat-message.assistant .message-content').last().waitFor()
    const previous = (await api('GET', '/runs')).find(item => item.sessionId === agentSession)
    nextProviderDelayMs = 12000
    await page.getByLabel('任务输入', { exact: true }).fill(`${prefix}-second-delayed-run`)
    await page.getByRole('button', { name: '发送任务', exact: true }).click()
    let second
    for (let attempt = 0; attempt < 40; attempt++) {
      second = (await api('GET', '/runs')).find(item => item.sessionId === agentSession && item.id !== previous.id)
      if (second?.status === 'RUNNING') break
      await wait(100)
    }
    check(second?.status === 'RUNNING', 'R2 is actually running after completed R1')
    const resumed = page.waitForRequest(request => new URL(request.url()).pathname === `/api/runs/${second.id}/events` && request.method() === 'GET')
    await page.getByRole('button', { name: '开启新对话', exact: true }).click()
    await page.waitForURL(url => !url.searchParams.has('session'))
    await page.getByRole('button', { name: '会话历史', exact: true }).click()
    await dialog().locator('.chat-history-row .run-record').filter({ hasText: prefix }).click()
    await resumed
    check(new URL(page.url()).searchParams.get('session') === agentSession, 'history reopens the same owned session during R2')
    await waitRun(agentSession, false, second.id)
    await page.getByRole('button', { name: '发送任务', exact: true }).waitFor()
    check((await api('GET', '/sessions/' + agentSession + '/messages')).filter(item => item.role === 'assistant').length === 2, 'both actual runs persist separate assistant messages')
    check(report.fixture.requests.some(item => item.delayedTerminal && item.usageSent), 'R2 provider delay exercised and stream completed')
  })
  await step('deleted-owned-agent-history-readable', async () => {
    const historical = await createResource('AGENT', 'deleted-history-agent', { modelId: model.id, maxSteps: 2 })
    await go(`/agents/${historical.id}/chat`)
    const sessionId = await sendChat(historical.id, 'deleted-history-send')
    await api('DELETE', `/resources/${historical.id}`)
    deletedResources.add(historical.id)
    expectedHttp.add(`GET /api/resources/${historical.id} 404`)
    expectedHttp.add(`GET /api/resources/${historical.id} 403`)
    await go(`/workbench?session=${sessionId}`)
    await page.locator('.chat-message.user .message-content').last().waitFor()
    await page.locator('.chat-message.assistant .message-content').last().waitFor()
    check(new URL(page.url()).searchParams.get('session') === sessionId, 'deleted agent does not block own session recovery')
    check(await page.getByRole('button', { name: '发送任务', exact: true }).isDisabled(), 'deleted resource history disables new execution')
    check((await page.getByRole('alert').innerText()).length > 0, 'unavailable resource history has explicit explanatory prompt')
    report.created.deletedHistory = { resourceId: historical.id, sessionId, restored: true }
  })
}
/** 模态对话框统一从真实 label 控件读写，不依赖 Vue 内部状态。 */
const dialog = () => page.getByRole('dialog')
/** 隐式label中的select名称包含选项文字，按实际label标题定位，避免错误使用exact可访问名。 */
const selectField = name => dialog().locator('label.field').filter({ has: page.locator('span').filter({ hasText: new RegExp('^' + name + '$') }) }).locator('select')
async function chooseBundleMember(resource, selected = true) { await dialog().locator('.resource-choice').filter({ hasText: resource.name }).locator('input[type=checkbox]').setChecked(selected) }
async function waitDialogClosed() { await dialog().waitFor({ state: 'hidden' }) }
/** 确认框可在请求完成前关闭；所有被测写操作统一等待真实响应再校验列表。 */
async function mutate(button, method, expectedPath) {
  const pending = page.waitForResponse(response => {
    const route = new URL(response.url()).pathname
    return response.request().method() === method && (typeof expectedPath === 'string' ? route === '/api' + expectedPath : expectedPath.test(route))
  })
  await button.click()
  const response = await pending
  check(response.status() === 200, `browser mutation ${method} ${new URL(response.url()).pathname} returns HTTP 200`)
}

/** 主代理明确授权：fixture关闭后逻辑清理本轮独占包和资源；未在页面删除的Key保留吊销墓碑与审计。 */
async function cleanupOwnedFixtures() {
  report.cleanup = []
  if (!context) return
  try {
    const rows = await api('GET', '/api-keys')
    for (const item of rows.filter(item => item.name === `${prefix}-key`)) {
        if (item.status !== 'REVOKED') await api('POST', `/api-keys/${item.id}/revoke`)
      report.cleanup.push({ type: 'API_KEY', id: item.id, action: 'REVOKED_TOMBSTONE_RETAINED' })
    }
    for (const [kind, ids, route] of [['RESOURCE_BUNDLE', ownBundles, '/resource-bundles/'], ['RESOURCE', ownResources, '/resources/']]) {
      for (const id of ids) {
        if (kind === 'RESOURCE' && deletedResources.has(id)) { report.cleanup.push({ type: kind, id, action: 'ALREADY_LOGICALLY_DELETED' }); continue }
        await api('DELETE', route + id, undefined, [200, 404])
        report.cleanup.push({ type: kind, id, action: 'LOGICALLY_DELETED_OR_ALREADY_DELETED' })
      }
    }
    report.cleanupComplete = true
  } catch (error) {
    report.cleanupComplete = false
    report.cleanupFailure = { reason: String(error.message).split('\n')[0].slice(0, 180) }
    exitCode = 1
  }
}
/** 资源包、Key 管理与审计均经真实页面点击，API只装配独占fixture或核对结果。 */
async function adminCases() {
  if (reuseBundlesPath) {
    bundle = await api('POST', '/resource-bundles', { name: `${prefix}-bundle`, description: '复用此前已通过的多选创建/编辑证据，仅装配后续独占fixture', resourceIds: [model.id, agent.id, skill.id] })
    ownBundles.add(bundle.id); report.created.bundle = { id: bundle.id, name: bundle.name }
    await go('/resource-bundles'); await page.locator('.bundle-option').filter({ hasText: bundle.name }).click()
  } else {
  await step('bundle-multi-type-create', async () => {
    await go('/resource-bundles')
    await page.getByRole('button', { name: '新建资源包', exact: true }).click()
    await dialog().getByLabel('名称', { exact: true }).fill(`${prefix}-bundle`)
    await dialog().getByLabel('说明', { exact: true }).fill('Agent / Skill / Model 多选验收')
    await dialog().getByPlaceholder('搜索名称或资源 ID').fill(prefix)
    for (const item of [model, agent, skill]) await chooseBundleMember(item)
    check((await dialog().locator('.selected-list').innerText()).includes('3'), 'three resource types selected')
    await mutate(dialog().getByRole('button', { name: '保存资源包', exact: true }), 'POST', '/resource-bundles'); await waitDialogClosed()
    bundle = (await api('GET', '/resource-bundles')).find(item => item.name === `${prefix}-bundle`)
    ownBundles.add(bundle.id)
    check(bundle && [model.id, agent.id, skill.id].every(id => bundle.resourceIds.includes(id)), 'saved bundle has exact multi-type membership')
    report.created.bundle = { id: bundle.id, name: bundle.name }
    await page.locator('.bundle-option').filter({ hasText: bundle.name }).click()
    check(await page.locator('.bundle-resource').count() === 3, 'saved bundle shows three named members')
  })
  await step('bundle-edit-members', async () => {
    await page.getByRole('button', { name: '编辑', exact: true }).click()
    await chooseBundleMember(skill, false)
    await mutate(dialog().getByRole('button', { name: '保存资源包', exact: true }), 'PUT', `/resource-bundles/${bundle.id}`); await waitDialogClosed()
    bundle = (await api('GET', '/resource-bundles')).find(item => item.id === bundle.id)
    check(bundle.resourceIds.length === 2 && !bundle.resourceIds.includes(skill.id), 'editing removes selected Skill member')
    await page.getByRole('button', { name: '编辑', exact: true }).click(); await chooseBundleMember(skill)
    await mutate(dialog().getByRole('button', { name: '保存资源包', exact: true }), 'PUT', `/resource-bundles/${bundle.id}`); await waitDialogClosed()
    bundle = (await api('GET', '/resource-bundles')).find(item => item.id === bundle.id)
    check(bundle.resourceIds.length === 3 && bundle.resourceIds.includes(skill.id), 'editing re-adds named Skill member')
  })
  }
  if (only !== 'keys') {
  await step('bundle-user-org-scope-revoke', async () => {
    for (const [type, subject, scope] of [['ORG', 'group', 'SELF'], ['ORG', 'group', 'SUBTREE'], ['USER', 'carol', 'SELF']]) {
      await page.getByRole('button', { name: '分配资源包', exact: true }).click()
      check(await selectField('分配对象').inputValue() === 'ORG', 'grant dialog defaults to organization')
      check(await selectField('组织范围').inputValue() === 'SELF', 'organization grant defaults SELF')
      await selectField('分配对象').selectOption(type)
      await selectField(type === 'ORG' ? '组织' : '人员').selectOption(subject)
      if (type === 'ORG') await selectField('组织范围').selectOption(scope)
      await mutate(dialog().getByRole('button', { name: '确认分配', exact: true }), 'POST', '/resource-bundle-grants'); await waitDialogClosed()
      const grants = await api('GET', `/resource-bundle-grants?bundleId=${bundle.id}`)
      check(grants.some(item => item.subjectType === type && item.subjectId === subject && item.orgScope === scope), `${type} ${scope} grant persists`)
    }
    await page.waitForFunction(() => document.querySelectorAll('.bundle-detail tbody tr').length === 3)
    check(await page.locator('.bundle-detail tbody tr').count() === 3, 'all three grant records displayed')
    await screenshot('bundle-three-grants')
    const first = page.locator('.bundle-detail tbody tr').first()
    await first.getByRole('button', { name: '撤销', exact: true }).click()
    await mutate(dialog().getByRole('button', { name: '确认撤销', exact: true }), 'DELETE', /^\/api\/resource-bundle-grants\/[^/]+$/); await waitDialogClosed()
    await page.waitForFunction(() => document.querySelectorAll('.bundle-detail tbody tr').length === 2)
    check((await api('GET', `/resource-bundle-grants?bundleId=${bundle.id}`)).length === 2, 'revoke removes only selected bundle source')
    await mobile('resource-bundles')
  })
  await step('bundle-late-grants-selection-and-revoke', async () => {
    const second = await api('POST', '/resource-bundles', { name: `${prefix}-second-bundle`, description: '本轮迟到响应隔离', resourceIds: [model.id] })
    ownBundles.add(second.id)
    secondBundle = second
    const secondGrant = await api('POST', '/resource-bundle-grants', { bundleId: second.id, subjectType: 'USER', subjectId: 'admin', orgScope: 'SELF', actions: ['USE'] })
    report.created.secondBundle = { id: second.id, name: second.name, grantId: secondGrant.id }
    const before = await api('GET', `/resource-bundle-grants?bundleId=${bundle.id}`)
    await go('/resource-bundles')
    await page.locator('.bundle-option').filter({ hasText: second.name }).click()
    await page.locator('.bundle-detail tbody tr').filter({ hasText: /USER\s*·\s*admin/ }).waitFor()
    let delayed = false
    const predicate = url => url.pathname === '/api/resource-bundle-grants' && url.searchParams.get('bundleId') === bundle.id
    const handler = async route => { delayed = true; await wait(1200); await route.continue() }
    await page.route(predicate, handler)
    const late = page.waitForResponse(response => predicate(new URL(response.url())))
    const pending = page.waitForRequest(request => predicate(new URL(request.url())))
    await page.locator('.bundle-option').filter({ hasText: bundle.name }).click()
    await pending
    await page.locator('.bundle-option').filter({ hasText: second.name }).click()
    await page.locator('.bundle-detail tbody tr').filter({ hasText: /USER\s*·\s*admin/ }).waitFor()
    await late; await wait(120)
    check(delayed, 'only actual A grants request delayed without response substitution')
    check(await page.locator('.bundle-detail tbody tr').count() === 1 && (await page.locator('.bundle-detail tbody').innerText()).includes('USER · admin'), 'late A grants response cannot replace selected B records')
    await page.locator('.bundle-detail tbody tr').getByRole('button', { name: '撤销', exact: true }).click()
    await mutate(dialog().getByRole('button', { name: '确认撤销', exact: true }), 'DELETE', `/resource-bundle-grants/${secondGrant.id}`); await waitDialogClosed()
    check((await api('GET', `/resource-bundle-grants?bundleId=${second.id}`)).length === 0, 'selected B grant is revoked')
    const after = await api('GET', `/resource-bundle-grants?bundleId=${bundle.id}`)
    check(JSON.stringify(before.map(item => item.id).sort()) === JSON.stringify(after.map(item => item.id).sort()), 'A grants remain unchanged by B revoke')
    await page.unroute(predicate, handler)
    await page.locator('.bundle-option').filter({ hasText: bundle.name }).click()
  })
  } else {
    // 包创建、编辑和迟到响应已有同源码证据；仅装配本轮Key失效绑定所需的第二个独占包。
    secondBundle = await api('POST', '/resource-bundles', { name: `${prefix}-second-bundle`, description: 'Key-only失效绑定fixture', resourceIds: [model.id] })
    ownBundles.add(secondBundle.id)
    report.created.secondBundle = { id: secondBundle.id, name: secondBundle.name }
  }
  await step('key-create-once-secret-and-example', async () => {
    await go('/api-keys')
    check(await page.getByRole('heading', { name: 'API Key 管理', exact: true }).isVisible(), 'Key management direct navigation renders the real application page')
    await page.getByRole('button', { name: '创建 API Key', exact: true }).click()
    await dialog().getByLabel('名称', { exact: true }).fill(`${prefix}-key`)
    await selectField('所属组织').selectOption('group')
    const scopes = await api('GET', '/api-keys/scopes')
      check(Array.isArray(scopes) && scopes.length === 0, 'API Key scope catalog is empty after interface-scope removal')
      check((await dialog().getByText('全部接口开放', {exact: true}).count()) === 1, 'API Key editor states that all interfaces are open')
    await dialog().getByLabel(bundle.name, { exact: true }).check()
    await mutate(dialog().getByRole('button', { name: '创建并显示一次性 secret', exact: true }), 'POST', '/api-keys')
    await dialog().locator('.secret-field textarea').waitFor(); secret = await dialog().locator('.secret-field textarea').inputValue()
    check(secret.length >= 24, 'create exposes nonempty one-time secret')
    await screenshot('key-created-secret-masked')
    await dialog().getByRole('button', { name: '关闭并清除', exact: true }).click(); await waitDialogClosed()
    const rows = await api('GET', '/api-keys'); key = rows.find(item => item.name === `${prefix}-key`)
      check(key?.ownerOrgId === 'group' && key.bundleIds.includes(bundle.id), 'Key name organization and bundle persisted without interface scopes')
    check(!JSON.stringify(rows).includes(secret), 'Key list does not return secret')
    report.created.key = { id: key.id, name: key.name }
    const example = await page.locator('.integration-panel .result-block').innerText()
    check(example.includes('<API_KEY_SECRET>') && !example.includes(secret) && !example.includes('X-Request-Id'), 'integration example contains secret placeholder and no reused request ID')
    await page.reload({ waitUntil: 'domcontentloaded' }); await page.getByPlaceholder('搜索名称、组织或展示前缀').fill(prefix)
    await page.locator('.loading-state').first().waitFor({ state: 'hidden' })
    check(await page.getByRole('heading', { name: 'API Key 管理', exact: true }).isVisible(), 'Key management refresh remains an application page')
    check(await page.locator('.secret-field').count() === 0, 'closed secret does not reappear after refresh')
    const stored = await page.evaluate(() => JSON.stringify({ local: { ...localStorage }, session: { ...sessionStorage } }))
    check(!stored.includes(secret), 'one-time secret absent from browser storage')
  })
  await step('key-remove-deleted-bundle', async () => {
      const row = () => page.locator('.credential-card').filter({hasText: key.name})
    await row().getByRole('button', { name: '编辑', exact: true }).click()
    await dialog().getByLabel(secondBundle.name, { exact: true }).check()
    await mutate(dialog().getByRole('button', { name: '保存变更', exact: true }), 'PUT', `/api-keys/${key.id}`); await waitDialogClosed()
    check((await api('GET', '/api-keys')).find(item => item.id === key.id).bundleIds.includes(secondBundle.id), 'Key binds second owned bundle before removal')
    await go('/resource-bundles')
    await page.locator('.bundle-option').filter({ hasText: secondBundle.name }).click()
    await page.locator('.detail-heading').getByRole('button', { name: '删除', exact: true }).click()
    await mutate(dialog().getByRole('button', { name: '确认删除', exact: true }), 'DELETE', `/resource-bundles/${secondBundle.id}`); await waitDialogClosed()
    check(!(await api('GET', '/resource-bundles')).some(item => item.id === secondBundle.id), 'second owned bundle deleted through page')
    await go('/api-keys'); await page.getByPlaceholder('搜索名称、组织或展示前缀').fill(prefix)
    await mutate(row().getByRole('button', { name: '停用', exact: true }), 'PUT', `/api-keys/${key.id}`)
    await row().getByText('DISABLED', { exact: true }).waitFor()
    await keyApi('GET', '/resources', undefined, secret, [401, 403])
    await mutate(row().getByRole('button', { name: '启用', exact: true }), 'PUT', `/api-keys/${key.id}`)
    await row().getByText('ACTIVE', { exact: true }).waitFor()
    check((await api('GET', '/api-keys')).find(item => item.id === key.id).enabled === true, 'partial enabled updates still work with unavailable bound bundle')
    await row().getByRole('button', { name: '编辑', exact: true }).click()
    const missing = dialog().getByLabel(`移除已不存在的资源包 ${secondBundle.id}`, { exact: true })
    await missing.waitFor()
    await screenshot('key-deleted-bundle-removable')
    // 原生change立即卸载此checkbox；点击后等待消失，避免uncheck对已卸载节点再查checked状态。
    await missing.click()
    await missing.waitFor({ state: 'hidden' })
    await mutate(dialog().getByRole('button', { name: '保存变更', exact: true }), 'PUT', `/api-keys/${key.id}`); await waitDialogClosed()
    const updated = (await api('GET', '/api-keys')).find(item => item.id === key.id)
    check(!updated.bundleIds.includes(secondBundle.id) && updated.bundleIds.includes(bundle.id), 'Key saves after removing unavailable bundle and retains valid bundle')
    check(await page.locator('.secret-field').count() === 0, 'removing deleted bundle does not reveal secret')
  })
  await step('key-edit-toggle-and-stream-call', async () => {
      const row = () => page.locator('.credential-card').filter({hasText: key.name})
    await row().getByRole('button', { name: '编辑', exact: true }).click()
    await dialog().getByLabel('说明', { exact: true }).fill('本轮编辑验证')
    await mutate(dialog().getByRole('button', { name: '保存变更', exact: true }), 'PUT', `/api-keys/${key.id}`); await waitDialogClosed()
    await row().getByText('本轮编辑验证', { exact: true }).waitFor()
    check((await row().innerText()).includes('本轮编辑验证'), 'Key edited description displayed')
    check(await page.locator('.secret-field').count() === 0, 'Key edit never reveals old secret')
    await mutate(row().getByRole('button', { name: '停用', exact: true }), 'PUT', `/api-keys/${key.id}`)
    await row().getByText('DISABLED', { exact: true }).waitFor()
    await keyApi('GET', '/resources', undefined, secret, [401, 403])
    await mutate(row().getByRole('button', { name: '启用', exact: true }), 'PUT', `/api-keys/${key.id}`)
    await row().getByText('ACTIVE', { exact: true }).waitFor()
    const session = (await keyApi('POST', '/sessions', { title: `${prefix}-key-session`, agentId: model.id })).body
    ownSessions.add(session.id)
    const started = await keyApi('POST', `/sessions/${session.id}/runs`, { resourceId: model.id, input: `${prefix}-key-use`, attachmentIds: [], clientRequestId: crypto.randomUUID() })
    keyRequestId = started.requestId
    check(started.sse.includes('run.completed') || started.sse.includes('run.finished'), 'Key run returns terminal SSE event')
    keyRun = await waitRun(session.id, true)
    check(keyRun.apiKeyId === key.id && keyRun.requestId === keyRequestId, 'Key run retains API identity and server response request ID')
  })
  await step('key-audit-interface-model-tokens', async () => {
    await go('/api-key-audits')
    // 路由组件为异步加载，壳层出现或loading不存在均不代表审计页已经挂载。
    await page.getByRole('heading', { name: 'Key 调用审计', exact: true }).waitFor({ state: 'visible' })
    await page.locator('.loading-state').first().waitFor({ state: 'hidden' })
    check(await page.getByRole('heading', { name: 'Key 调用审计', exact: true }).isVisible(), 'Key audit direct navigation renders the real application page')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.getByRole('heading', { name: 'Key 调用审计', exact: true }).waitFor({ state: 'visible' })
    await page.locator('.loading-state').first().waitFor({ state: 'hidden' })
    check(await page.getByRole('heading', { name: 'Key 调用审计', exact: true }).isVisible(), 'Key audit refresh remains an application page')
    await page.getByLabel('按 API Key 筛选', { exact: true }).selectOption(key.id)
    await page.getByPlaceholder('接口路径（精确匹配）').fill(`/api/sessions/${keyRun.sessionId}/runs`)
    await page.getByLabel('HTTP 方法', { exact: true }).selectOption('POST')
    await page.getByLabel('调用结果', { exact: true }).selectOption('SUCCESS')
    await page.getByPlaceholder('Request ID', { exact: true }).fill(keyRequestId)
    await page.getByRole('button', { name: '应用筛选', exact: true }).click()
    await page.locator('.model-summary tbody tr').filter({ hasText: model.name }).waitFor()
    const audit = await api('GET', `/api-key-audits?keyId=${key.id}&requestId=${keyRequestId}`)
    const item = audit.items.find(item => item.requestId === keyRequestId && item.path === `/api/sessions/${keyRun.sessionId}/runs`)
    check(item?.runs.some(run => run.id === keyRun.id), 'audit links original interface request to Run')
    const usage = item?.modelUsage.find(usage => usage.modelId === model.id)
    check(usage?.status === 'SETTLED' && usage.inputTokens === 20 && usage.outputTokens === 5 && usage.totalTokens === 25, 'audit shows exact provider input output and total tokens')
    check(audit.summary.totalTokens === 25 && audit.summary.tokenTotalsKnown === true, 'filtered audit token aggregate known and exact')
    const modelRow = page.locator('.model-summary tbody tr').filter({ hasText: model.name })
    check((await modelRow.locator('td').nth(3).innerText()).trim() === '20' && (await modelRow.locator('td').nth(4).innerText()).trim() === '5' && (await modelRow.locator('td').nth(5).innerText()).trim() === '25', 'visible model summary shows provider 20 input 5 output 25 total tokens')
    report.created.audit = { requestId: keyRequestId, runId: keyRun.id, inputTokens: usage.inputTokens, outputTokens: usage.outputTokens, totalTokens: usage.totalTokens, status: usage.status }
    const detailRow = page.locator('.audit-list tbody tr').filter({ hasText: keyRequestId }).first()
    await detailRow.getByRole('button', { name: '展开调用详情', exact: true }).click()
    check((await page.locator('.audit-list').innerText()).includes(model.name), 'expanded request detail displays model name')
    check((await page.locator('.audit-list .detail-row').innerText()).includes('Input 20 / Output 5 / Total 25'), 'visible expanded audit shows linked provider tokens')
    await mobile('key-audits')
  })
    await step('key-rotate-revoke-and-delete', async () => {
    await go('/api-keys'); await page.getByPlaceholder('搜索名称、组织或展示前缀').fill(prefix)
        const row = () => page.locator('.credential-card').filter({hasText: key.name})
    await mutate(row().getByRole('button', { name: '轮换', exact: true }), 'POST', `/api-keys/${key.id}/rotate`)
    await dialog().locator('.secret-field textarea').waitFor(); rotatedSecret = await dialog().locator('.secret-field textarea').inputValue()
    check(rotatedSecret.length >= 24 && rotatedSecret !== secret, 'rotation produces fresh one-time secret')
    await screenshot('key-rotated-secret-masked')
    await dialog().getByRole('button', { name: '关闭并清除', exact: true }).click(); await waitDialogClosed()
    await keyApi('GET', '/resources', undefined, secret, [401, 403])
    await keyApi('GET', '/resources', undefined, rotatedSecret)
    await row().getByRole('button', { name: '吊销', exact: true }).click()
        await mutate(dialog().getByRole('button', {
            name: '确认吊销',
            exact: true
        }), 'POST', `/api-keys/${key.id}/revoke`);
        await waitDialogClosed()
    await row().getByText('REVOKED', { exact: true }).waitFor()
    await keyApi('GET', '/resources', undefined, rotatedSecret, [401, 403])
    check(await row().getByRole('button', { name: '启用', exact: true }).isDisabled(), 'revoked key cannot be enabled from page')
        await row().getByRole('button', {name: '删除', exact: true}).click()
        await mutate(dialog().getByRole('button', {name: '确认删除', exact: true}), 'DELETE', `/api-keys/${key.id}`);
        await waitDialogClosed()
        await page.locator('.credential-card').filter({hasText: key.name}).waitFor({state: 'detached'})
        check(!(await api('GET', '/api-keys')).some(item => item.id === key.id), 'deleted API Key leaves the management list')
    await mobile('api-keys')
    secret = ''; rotatedSecret = ''
  })
}

try {
  report.frozenSources = frozenFiles(); report.runtimeJarSha256 = report.frozenSources['runtime/app/newplatform-server-1.0.0.jar']
  // 开发代理配置由主代理单独修复；单列摘要，不把此前未采集的配置伪装为冻结一致。
  report.frontendServerConfigSha256 = crypto.createHash('sha256').update(fs.readFileSync(path.join(root, 'web/vite.config.ts'))).digest('hex')
  if (reuseBundlesPath) {
    const resolved = path.resolve(root, reuseBundlesPath)
    check(resolved.startsWith(path.join(root, 'evidence/open-platform/browser/')), 'reused bundle evidence stays in authorized browser output')
    const previous = JSON.parse(fs.readFileSync(resolved, 'utf8'))
    check(JSON.stringify(previous.frozenSources) === JSON.stringify(report.frozenSources), 'reused bundle evidence matches frozen production source and runtime JAR')
    const names = ['bundle-multi-type-create', 'bundle-edit-members']
    check(names.every(name => previous.checks.some(item => item.name === name && item.status === 'PASS')), 'reused evidence explicitly passed bundle creation and editing')
    report.reusedBundlesEvidence = { path: reuseBundlesPath, checks: names, assertions: previous.checks.filter(item => names.includes(item.name)).reduce((sum, item) => sum + item.assertions, 0) }
  }
  if (reuseGrantsPath) {
    const resolved = path.resolve(root, reuseGrantsPath)
    check(resolved.startsWith(path.join(root, 'evidence/open-platform/browser/')), 'reused grant evidence stays in authorized browser output')
    const previous = JSON.parse(fs.readFileSync(resolved, 'utf8'))
    check(JSON.stringify(previous.frozenSources) === JSON.stringify(report.frozenSources), 'reused grant evidence matches frozen production source and runtime JAR')
    const names = ['bundle-user-org-scope-revoke', 'bundle-late-grants-selection-and-revoke', 'resource-bundles-mobile-width']
    check(names.every(name => previous.checks.some(item => item.name === name && item.status === 'PASS')), 'reused evidence explicitly passed grant scope revoke and late response cases')
    report.reusedGrantsEvidence = { path: reuseGrantsPath, checks: names, assertions: previous.checks.filter(item => names.includes(item.name)).reduce((sum, item) => sum + (item.assertions || 1), 0), frontendProxyConfigPreviouslyUnrecorded: !previous.frontendServerConfigSha256 }
  }
  if (reuseDefaultPath) {
    const resolved = path.resolve(root, reuseDefaultPath)
    check(resolved.startsWith(path.join(root, 'evidence/open-platform/browser/')), 'reused evidence stays in authorized browser output')
    const previous = JSON.parse(fs.readFileSync(resolved, 'utf8'))
    check(JSON.stringify(previous.frozenSources) === JSON.stringify(report.frozenSources), 'reused default evidence matches frozen production source and runtime JAR')
    const names = ['default-model-chat', 'default-refresh-and-history', 'default-chat-mobile-width']
    check(names.every(name => previous.checks.some(item => item.name === name && item.status === 'PASS')), 'reused evidence explicitly passed all default chat cases')
    report.reusedDefaultEvidence = { path: reuseDefaultPath, checks: names, assertions: previous.checks.filter(item => names.includes(item.name)).reduce((sum, item) => sum + (item.assertions || 1), 0) }
  }
  await startFixture()
  browser = await chromium.launch({ executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, downloadsPath: path.join(output, 'downloads'), env: { ...process.env, TMPDIR: path.join(output, 'tmp') } })
  context = await browser.newContext({ viewport: { width: 1600, height: 1100 }, acceptDownloads: true })
  page = await context.newPage(); page.setDefaultTimeout(15000); page.setDefaultNavigationTimeout(25000); await observe()
  await page.goto(base + '/workbench', { waitUntil: 'domcontentloaded' })
  await page.getByLabel(/^选择模拟身份/).selectOption('admin')
  await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await page.locator('.app-shell').waitFor()
  check((await api('GET', '/auth/me')).userId === 'admin', 'browser authenticates admin through real login')
  model = await createResource('MODEL', 'model', { baseUrl: `http://127.0.0.1:${report.fixture.port}/v1`, model: prefix, capabilities: ['CHAT'], maxTokens: 64, timeoutSeconds: 20 })
  agent = await createResource('AGENT', 'agent', { modelId: model.id, maxSteps: 2 })
  skill = await createResource('SKILL', 'skill', {}, false)
  if (only === 'all' || only === 'chat') await chatCases()
  if (only !== 'chat') await adminCases()
  currentCase = 'completion'
  check(JSON.stringify(frozenFiles()) === JSON.stringify(report.frozenSources), 'frozen production sources and runtime JAR unchanged')
  check(crypto.createHash('sha256').update(fs.readFileSync(path.join(root, 'web/vite.config.ts'))).digest('hex') === report.frontendServerConfigSha256, 'frontend proxy configuration unchanged during this run')
  check(report.fixture.requests.length > 0 && report.fixture.requests.every(item => item.pathMatches && item.modelMatches && item.streamEnabled && item.usageSent), 'all provider calls use owned streaming model and return actual fixture usage')
  check(!report.fixture.errors, 'fixture server has no protocol exceptions')
  check(report.errors.length === 0, 'no unexpected page HTTP or protected-session errors')
  exitCode = 0
} catch (error) {
  report.failure = { case: currentCase, reason: String(error.message).split('\n')[0].slice(0, 220), location: String(error.stack || '').split('\n').find(line => line.includes('browser_acceptance.mjs:'))?.trim() }
} finally {
  secret = ''; rotatedSecret = ''
  if (fixture) await new Promise(resolve => fixture.close(resolve))
  report.fixture.closed = true
  currentCase = 'authorized-fixture-cleanup'
  await cleanupOwnedFixtures()
  await context?.close(); await browser?.close()
  report.exitCode = exitCode; report.endedAt = new Date().toISOString()
  report.passed = report.checks.filter(item => item.status === 'PASS').length; report.failed = report.checks.filter(item => item.status === 'FAIL').length
  report.ownedResourceIds = [...ownResources]; report.ownedSessionIds = [...ownSessions]; report.ownedBundleIds = [...ownBundles]; report.browserClosed = true
  persist()
  console.log(`OPEN_BROWSER_${exitCode === 0 ? 'PASSED' : 'FAILED'} assertions=${report.assertions} cases=${report.passed} failed=${report.failed} report=${path.relative(root, path.join(output, 'result.json'))}`)
}
process.exit(exitCode)
