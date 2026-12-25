#!/usr/bin/env node
/** 跨模块真实页面验收；显式服务就绪后才允许写入独占的 gap-browser 合成数据。 */
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'
import crypto from 'node:crypto'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const output = path.join(root, 'evidence/gaps/browser')
const args = new Set(process.argv.slice(2))
const base = 'http://127.0.0.1:15173'
const protectedSession = 'c2a7d1ed-0538-4aee-bbe5-8b067f2779ba'
const prefix = `gap-browser-${new Date().toISOString().replace(/[-:.TZ]/g, '')}-${crypto.randomBytes(3).toString('hex')}`
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const domains = ['resources', 'model', 'mcp', 'workbench', 'workflow', 'schedule', 'files', 'knowledge', 'graph', 'operations', 'personal', 'isolation']
const selectedDomains = (process.argv.find(value => value.startsWith('--domains='))?.slice(10) || domains.join(',')).split(',')
assert(selectedDomains.every(value => domains.includes(value)), 'unknown browser domain')
const report = { command: `node ${process.argv.slice(1).map(value => /\s/.test(value) ? JSON.stringify(value) : value).join(' ')}`, cwd: root, prefix, startedAt: new Date().toISOString(), checks: [], created: {}, requests: [], httpErrors: [], pageErrors: [], requestFailures: [], uploads: [], sources: {}, dependencies: [], protectedSession }
let context, page, carolContext, currentCase = 'bootstrap'
const ownResources = new Set(), ownFiles = new Set(), ownSessions = new Set()
const log = text => { console.log(text); if (args.has('--run')) fs.appendFileSync(path.join(output, 'browser.log'), `${new Date().toISOString()} ${text}\n`) }
const safe = value => String(value).replace(/(Bearer\s+|(?:token|secret|authorization|cookie|password)[=:]\s*)[^\s,;]+/gi, '$1[REDACTED]').split('\n')[0].slice(0, 600)
const pause = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds))
const check = (condition, message) => assert(condition, message)

/** 不保存认证头、请求正文、SSE原文、HAR或trace；仅记录状态与路由。 */
function observe(target, actor) {
  target.on('pageerror', error => report.pageErrors.push({ actor, case: currentCase, name: error.name, message: safe(error.message), at: new Date().toISOString() }))
  target.on('dialog', async dialog => { report.requests.push({ actor, case: currentCase, browserDialog: dialog.type(), accepted: true }); await dialog.accept() })
  target.on('request', request => {
    const url = new URL(request.url())
    if (url.origin !== base || url.pathname !== '/api/files' || request.method() !== 'POST') return
    // 只保留本轮合成上传的multipart文件名和目录元数据，不保存文件正文。
    const header = request.postDataBuffer()?.toString('utf8').split('\r\n\r\n')[0] || ''
    const filename = /filename="([^"]+)"/.exec(header)?.[1]
    if (filename?.includes(prefix)) report.uploads.push({ actor, case: currentCase, filename, relativePath: url.searchParams.get('relativePath') || '', at: new Date().toISOString() })
  })
  target.on('response', async response => {
    const url = new URL(response.url())
    if (url.origin !== base || !url.pathname.startsWith('/api/')) return
    const item = { actor, case: currentCase, method: response.request().method(), path: url.pathname + url.search, status: response.status(), at: new Date().toISOString() }
    report.requests.push(item)
    if (item.status >= 400 && !(item.status === 401 && url.pathname === '/api/auth/me')) {
      report.httpErrors.push(item)
      try { const body = await response.json(); for (const key of ['code', 'message', 'traceId']) if (typeof body[key] === 'string') item[key] = safe(body[key]) } catch { /* 非JSON错误仍保留真实HTTP状态。 */ }
    }
  })
  target.on('requestfailed', request => {
    const url = new URL(request.url())
    if (url.origin === base) report.requestFailures.push({ actor, case: currentCase, method: request.method(), path: url.pathname, error: safe(request.failure()?.errorText || ''), expectedNavigationAbort: request.failure()?.errorText?.includes('ERR_ABORTED') || false })
  })
  // 保护用户原会话：即便选择器出错，也不允许发出该会话的读取或写入请求。
  target.route('**/api/**', async route => {
    if (route.request().url().includes(protectedSession)) { report.pageErrors.push({ actor, case: currentCase, name: 'ProtectedSessionAccess', message: 'blocked protected session request' }); return route.abort() }
    await route.continue()
  })
}

/** 截图遮盖历史会话、模型正文和与本轮无关的个人内容。 */
async function screenshot(name, target = page) {
  const filename = path.join(output, `${prefix}-${name}.png`)
  await target.screenshot({ path: filename, fullPage: false, mask: [target.locator('.session-sidebar,.message-content,.recent-run,.memory-card,.notification-card,.run-record .prompt,.credential-field input')] })
  return path.relative(root, filename)
}

/** 每项独立保留PASS/FAIL，不把未运行或失败项改写为通过。 */
async function step(domain, name, task) {
  if (!selectedDomains.includes(domain)) { report.checks.push({ domain, name, status: 'NOT_RUN', reason: 'excluded by --domains' }); return false }
  currentCase = `${domain}:${name}`
  const startedAt = new Date().toISOString(), beforeHttp = report.httpErrors.length, beforePage = report.pageErrors.length
  try {
    await task()
    const newErrors = report.httpErrors.slice(beforeHttp).filter(item => item.case === currentCase && !item.expected)
    check(!newErrors.length, `unexpected HTTP errors: ${newErrors.map(item => `${item.method} ${item.path} ${item.status}`).join(', ')}`)
    check(report.pageErrors.length === beforePage, 'pageerror during case')
    const shot = await screenshot(`${String(report.checks.length + 1).padStart(2, '0')}-${domain}-${name}`)
    report.checks.push({ domain, name, status: 'PASS', startedAt, endedAt: new Date().toISOString(), screenshot: shot })
    log(`PASS ${currentCase}`); return true
  } catch (error) {
    let shot
    try { shot = await screenshot(`${String(report.checks.length + 1).padStart(2, '0')}-${domain}-${name}-FAIL`) } catch { /* 页面已关闭时仍保存失败事实。 */ }
    let diagnostic
    try { diagnostic = await page.evaluate(() => ({ route: location.pathname + location.search, dialogs: [...document.querySelectorAll('[role=dialog]')].map(element => element.getAttribute('aria-label')), invalidControls: [...document.querySelectorAll('input:invalid,select:invalid,textarea:invalid')].map(element => ({ tag: element.tagName, type: element.getAttribute('type'), label: element.closest('label')?.querySelector('span')?.textContent?.slice(0, 100), validity: Object.keys(ValidityState.prototype).filter(key => element.validity[key] === true) })) })) } catch { /* 诊断失败不覆盖原始异常。 */ }
    report.checks.push({ domain, name, status: 'FAIL', startedAt, endedAt: new Date().toISOString(), error: safe(error.message), location: String(error.stack || '').split('\n').find(line => line.includes('browser_acceptance.mjs:'))?.trim(), diagnostic, screenshot: shot })
    log(`FAIL ${currentCase} ${safe(error.message)}`)
    try { await page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).first().click({ timeout: 500 }) } catch { /* 下个独立项直接导航恢复。 */ }
    return false
  } finally { persist() }
}

/** 报告来源摘要、真实执行时间、状态和退出码，便于与应用交付状态对应。 */
function persist() {
  fs.writeFileSync(path.join(output, 'browser-result.json'), JSON.stringify(report, null, 2) + '\n')
  fs.writeFileSync(path.join(output, `browser-result-${prefix}.json`), JSON.stringify(report, null, 2) + '\n')
}

/** 辅助API只负责本次合成fixture的装配与结果核实；被验功能由真实页面操作。 */
async function api(method, route, data, target = page, statuses = [200]) {
  const result = await target.evaluate(async ({ method, route, data }) => {
    const response = await fetch('/api' + route, { method, credentials: 'same-origin', headers: data === undefined ? {} : { 'Content-Type': 'application/json' }, body: data === undefined ? undefined : JSON.stringify(data) })
    const text = await response.text(); let body
    try { body = text ? JSON.parse(text) : null } catch { body = null }
    return { status: response.status, body }
  }, { method, route, data })
  check(statuses.includes(result.status), `fixture ${method} ${route}: HTTP ${result.status}, code=${result.body?.code || ''}`)
  return result.body
}
async function createResource(kind, suffix, config = {}, target = page, extra = {}) {
  const item = await api('POST', '/resources', { type: kind, name: `${prefix}-${suffix}`, description: '本次独立浏览器合成验收', ownerOrgId: 'group', config, bindings: [], ...extra }, target)
  ownResources.add(item.id); report.created[suffix] = { id: item.id, name: item.name, type: kind }; persist(); return item
}
async function published(kind, suffix, config) { const item = await createResource(kind, suffix, config); return api('POST', `/resources/${item.id}/publish`, {}) }
async function go(route, target = page) { await target.goto(base + route, { waitUntil: 'domcontentloaded' }); await target.locator('.app-shell').waitFor(); await pause(150); await target.locator('.loading-state').waitFor({ state: 'hidden' }) }
async function login(target, user) {
  await target.goto(base + '/workbench', { waitUntil: 'domcontentloaded' })
  await target.getByRole('button', { name: '进入工作空间', exact: true }).waitFor()
  await target.getByLabel(/^选择模拟身份/).selectOption(user)
  await target.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await target.locator('.app-shell').waitFor()
  check((await api('GET', '/auth/me', undefined, target)).userId === user, `login ${user}`)
}
async function waitText(locator, text) { await locator.filter({ hasText: text }).first().waitFor() }
async function saveResourceDialog(dialog) {
  await dialog.getByLabel(/^维护组织/).selectOption('group')
  const response = page.waitForResponse(response => response.url() === base + '/api/resources' && response.request().method() === 'POST')
  await dialog.getByRole('button', { name: '保存草稿', exact: true }).click()
  const result = await response; check(result.ok(), 'resource save HTTP'); const item = await result.json(); ownResources.add(item.id); await dialog.waitFor({ state: 'hidden' }); return item
}

const schema = { type: 'object', required: ['topic', 'count'], additionalProperties: false, properties: { topic: { type: 'string', title: '验收主题', minLength: 1 }, count: { type: 'integer', title: '验收期数', minimum: 1 }, enabled: { type: 'boolean', title: '验收开关', default: false } } }
const fixtureConfig = { inputSchema: schema, contextVariables: { region: '合成区域' }, maxParallel: 2, nodes: [{ id: 'start', name: '开始', type: 'START', config: {}, inputMap: {}, position: { x: 100, y: 120 } }, { id: 'end', name: '结束', type: 'END', config: {}, inputMap: { topic: '${input.topic}', count: '${input.count}', region: '${context.region}' }, position: { x: 600, y: 120 } }], edges: [{ id: 'start-end', source: 'start', target: 'end' }] }
let fixture, canvas, knowledge, graph, metadataResource, carolResource, browserRunId, browserSessionId, uploadedFileId

/** 每个域都使用独占数据，避免重用并修改其他验收脚本的资源。 */
async function execute() {
  const healthResponse = await context.request.get(base + '/api/health'), health = await healthResponse.json()
  check(healthResponse.ok() && health.application === 'newplatform' && health.schema === 'newplatform', 'isolated newplatform health prerequisite')
  report.backendHealth = { status: health.status, application: health.application, schema: health.schema, identityMode: health.identityMode }
  await login(page, 'admin')
  await step('resources', 'metadata-filter-and-author', async () => {
    await go('/resources'); await page.getByRole('button', { name: '新建资源', exact: true }).click()
    const dialog = page.getByRole('dialog'); await dialog.getByLabel(/^资源类型/).selectOption('GRAPH')
    await dialog.getByLabel(/^资源名称/).fill(`${prefix}-metadata`)
    await dialog.getByLabel(/^分类/).fill(prefix)
    await dialog.getByLabel(/^Emoji 图标/).fill('🧪')
    await dialog.getByLabel(/^标签（逗号分隔，最多5个）/).fill(`${prefix},browser`)
    await dialog.getByLabel(/^本次版本说明/).fill('浏览器元数据合成验收')
    metadataResource = await saveResourceDialog(dialog); report.created.metadata = { id: metadataResource.id, name: metadataResource.name }
    await page.getByLabel(/^搜索资源/).fill(prefix)
    await page.getByLabel(/^资源分类/).selectOption(prefix); await page.getByLabel(/^资源标签/).selectOption(prefix)
    await page.getByRole('button', { name: '本人创建', exact: true }).click()
    const card = page.locator(`#catalog-resource-${metadataResource.id}`); await card.waitFor()
    check((await card.innerText()).includes('🧪') && (await card.innerText()).includes('作者：'), 'emoji and author visible')
    check(metadataResource.category === prefix && metadataResource.tags.includes(prefix) && metadataResource.ownerId === 'admin' && metadataResource.authorName, 'server saved typed metadata')
  })
  await step('model', 'four-step-wizard-and-filters', async () => {
    await go('/resources'); await page.getByRole('button', { name: '添加模型向导', exact: true }).click()
    const dialog = page.getByRole('dialog'); await dialog.getByLabel(/^模型厂商/).selectOption('DEEPSEEK')
    await dialog.getByRole('button', { name: '下一步', exact: true }).click()
    check(await dialog.getByLabel(/^API 基础地址/).inputValue() === 'https://api.deepseek.com/v1', 'provider preset')
    await dialog.getByLabel(/^API 基础地址/).fill('http://127.0.0.1:9/v1')
    await dialog.getByRole('button', { name: '下一步', exact: true }).click()
    await dialog.getByLabel(/^资源名称/).fill(`${prefix}-model`)
    await dialog.getByLabel(/^维护组织/).selectOption('group')
    await dialog.getByLabel(/^服务端模型标识/).fill('gap-browser-not-invoked')
    await dialog.getByLabel(/^VISION/).check()
    await dialog.getByLabel(/^上下文窗口（Token）/).fill('16384')
    await dialog.getByRole('button', { name: '下一步', exact: true }).click()
    await waitText(dialog.locator('dd'), 'CHAT、VISION')
    const response = page.waitForResponse(response => response.url() === base + '/api/resources' && response.request().method() === 'POST')
    await dialog.getByRole('button', { name: '创建模型草稿', exact: true }).click()
    const savedResponse = await response; check(savedResponse.ok(), 'model draft saved'); const saved = await savedResponse.json(); ownResources.add(saved.id); report.created.model = { id: saved.id, name: saved.name }
    await dialog.waitFor({ state: 'hidden' }); check(saved.status === 'DRAFT' && !saved.publishedVersion, 'wizard draft only')
    await createResource('MODEL', 'model-other-provider', { provider: '浏览器其他厂商', protocol: 'OPENAI_COMPATIBLE', baseUrl: 'http://127.0.0.1:9/v1', model: 'gap-browser-not-invoked', capabilities: ['CHAT'], contextWindow: 4096 })
    await page.getByLabel(/^刷新资源/).click()
    await page.locator('.resource-tabs').getByRole('button', { name: '模型服务', exact: true }).click()
    await page.getByLabel(/^搜索资源/).fill(prefix)
    await page.getByLabel(/^模型厂商/).selectOption('DeepSeek'); await page.locator(`#catalog-resource-${saved.id}`).waitFor(); check(await page.locator('.resource-card').count() === 1, 'provider filter excludes contrasting fixture')
    await page.getByLabel(/^模型能力/).selectOption('VISION')
    await page.getByLabel(/^模型协议/).selectOption('OPENAI_COMPATIBLE')
    await page.locator(`#catalog-resource-${saved.id}`).waitFor()
    await page.getByLabel(/^模型能力/).selectOption('TTS'); check(await page.locator('.resource-card').count() === 0, 'capability filter removes incompatible model')
    await page.getByLabel(/^模型能力/).selectOption('VISION')
  })
  await step('mcp', 'json-preview-blocked-entry-and-draft-import', async () => {
    await go('/resources'); await page.getByRole('button', { name: '导入 MCP JSON', exact: true }).click()
    const dialog = page.getByRole('dialog'), name = `${prefix}-mcp`
    await dialog.getByLabel(/^mcpServers JSON/).fill(JSON.stringify({ mcpServers: { [name]: { type: 'http', url: 'http://127.0.0.1:9/mcp' }, [`${prefix}-blocked`]: { command: 'synthetic-never-executed' } } }, null, 2))
    await dialog.getByRole('button', { name: '校验并预览', exact: true }).click()
    await waitText(dialog.locator('.text-danger'), 'command 不能作为本机命令导入')
    check(await dialog.locator('article input[type=checkbox]:disabled').count() === 1, 'invalid entry not selectable')
    await dialog.getByRole('button', { name: '创建 1 个草稿', exact: true }).click()
    await waitText(dialog.locator('p'), '草稿已创建')
    const created = (await api('GET', '/resources?action=EDIT&type=MCP')).find(item => item.name === name)
    check(created?.status === 'DRAFT' && !created.publishedVersion, 'MCP draft only'); ownResources.add(created.id); report.created.mcp = { id: created.id, name }
    check(!(await api('GET', '/resources?action=EDIT&type=MCP')).some(item => item.name === `${prefix}-blocked`), 'blocked MCP not created')
    // 导入后资源目录可能重新加载并收起对话框；仅在它仍显示时执行关闭。
    if (await dialog.isVisible()) await dialog.getByRole('button', { name: '关闭', exact: true }).last().click()
  })

  // 此fixture不调用模型，所有输入与输出均为本轮合成结构化数据。
  currentCase = 'fixture:workflow'
  try { fixture = await published('WORKFLOW', 'runnable', fixtureConfig) }
  catch (error) { report.checks.push({ domain: 'fixture', name: 'runnable-workflow', status: 'FAIL', error: safe(error.message) }); log(`FAIL fixture:runnable-workflow ${safe(error.message)}`) }
  try { canvas = await createResource('WORKFLOW', 'canvas', { nodes: [], edges: [], inputSchema: {} }) }
  catch (error) { report.checks.push({ domain: 'fixture', name: 'editable-canvas', status: 'FAIL', error: safe(error.message) }); log(`FAIL fixture:editable-canvas ${safe(error.message)}`) }
  await step('workbench', 'schema-validation-and-browser-run', async () => {
    await go('/workbench'); await page.getByLabel(/^选择智能体或流程/).selectOption(fixture.id)
    await page.locator('.schema-input').waitFor(); check(await page.getByLabel(/^发送任务/).isDisabled(), 'missing required input blocks send')
    await page.getByLabel(/^验收主题/).fill(prefix); await page.getByLabel(/^验收期数/).fill('2')
    check(!await page.getByLabel(/^验收开关/).isChecked(), 'false schema default retained')
    await page.getByLabel(/^任务输入方式/).selectOption('json')
    await page.getByLabel(/^结构化任务 JSON/).fill(JSON.stringify({ topic: prefix, count: 2, extra: true }))
    check(await page.getByLabel(/^发送任务/).isDisabled(), 'additionalProperties false enforced in form')
    await page.getByLabel(/^结构化任务 JSON/).fill(JSON.stringify({ topic: prefix, count: 2, enabled: false }))
    await page.getByLabel(/^任务输入方式/).selectOption('fields')
    check(await page.getByLabel(/^验收期数/).inputValue() === '2', 'form/JSON preserves integer')
    await page.getByLabel(/^发送任务/).click()
    await page.waitForURL(url => !!url.searchParams.get('session'))
    browserSessionId = new URL(page.url()).searchParams.get('session'); check(browserSessionId !== protectedSession, 'new isolated session'); ownSessions.add(browserSessionId)
    let run
    for (let attempt = 0; attempt < 80; attempt++) { const runs = await api('GET', '/runs'); run = runs.find(item => item.sessionId === browserSessionId && item.resourceId === fixture.id); if (run && ['COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'].includes(run.status)) break; await pause(250) }
    check(run?.status === 'COMPLETED', `browser workflow terminal ${run?.status || 'missing'}`); browserRunId = run.id
    const stored = await api('GET', `/runs/${run.id}`); check(stored.result?.topic === prefix && stored.result?.count === 2 && stored.result?.region === '合成区域', 'browser input/context executed')
    report.created.browserRun = { id: browserRunId, sessionId: browserSessionId, resourceId: fixture.id, status: stored.status }
  })
  await step('workbench', 'frequent-card-and-catalog-jump', async () => {
    await go('/workbench'); await page.getByLabel(/^选择智能体或流程/).selectOption(fixture.id)
    const [resources, runs] = await Promise.all([api('GET', '/resources?action=USE'), api('GET', '/runs')]), counts = new Map()
    for (const run of runs) counts.set(run.resourceId, (counts.get(run.resourceId) || 0) + 1)
    const eligible = resources.filter(item => ['AGENT', 'WORKFLOW'].includes(item.type) && item.publishedVersion > 0 && item.status === 'PUBLISHED' && counts.get(item.id))
    const expectedCounts = eligible.map(item => counts.get(item.id)).sort((a, b) => b - a).slice(0, 6)
    check(expectedCounts.length > 0, 'real personal runs provide frequent applications'); await page.locator('.frequent-grid button').first().waitFor()
    const cards = page.locator('.frequent-grid button'); check(await cards.count() === expectedCounts.length, 'frequent list contains actual first six applications')
    const actual = [], usedIds = new Set()
    // 同次数的字典序不是业务契约；只核对真实计数、降序和前六边界，避免跨运行时locale误报。
    for (let index = 0; index < expectedCounts.length; index++) {
      const name = await cards.nth(index).locator('strong').innerText(), candidates = eligible.filter(item => item.name === name && !usedIds.has(item.id) && counts.get(item.id) === expectedCounts[index])
      check(candidates.length > 0, 'frequent card is authorized and no higher-count application omitted'); usedIds.add(candidates[0].id)
      check(await cards.nth(index).locator('small').innerText() === `已运行 ${expectedCounts[index]} 次`, 'frequent shows actual personal count in descending order'); actual.push({ ids: candidates.map(item => item.id), count: expectedCounts[index] })
    }
    await cards.first().click(); check(actual[0].ids.includes(await page.getByLabel(/^选择智能体或流程/).inputValue()), 'frequent selects exact authorized resource without starting it')
    report.created.frequentCheck = { checkedCards: expectedCounts.length, counts: expectedCounts, ownFixtureRunCount: counts.get(fixture.id), existingResourcesOnlySelected: true, runsStarted: 0 }
    await page.getByLabel(/^检索全部已授权能力/).fill(metadataResource?.name || report.created.model?.name || prefix)
    const target = metadataResource || report.created.model; check(target, 'catalog target fixture dependency')
    await page.locator('.catalog-grid button').filter({ hasText: target.name }).click()
    await page.waitForURL(url => url.pathname.startsWith('/resources/') && url.searchParams.get('resource') === target.id)
    await page.getByRole('dialog').waitFor(); check(await page.getByRole('dialog').getByLabel(/^资源名称/).inputValue() === target.name, 'search jumps to exact authorized resource editor')
  })
  await step('resources', 'deep-link-exact-target-switch-and-invalid-type', async () => {
    const first = await createResource('GRAPH', 'route-first', {}), second = await createResource('GRAPH', 'route-second', {})
    for (const target of [first, second]) {
      await go(`/resources/GRAPH?resource=${target.id}`); const dialog = page.getByRole('dialog'); await dialog.waitFor()
      check(await dialog.getByLabel(/^资源名称/).inputValue() === target.name, 'deep-link editor targets exact resource ID')
      await dialog.getByRole('button', { name: '取消', exact: true }).click()
      const card = page.locator(`#catalog-resource-${target.id}`); await card.waitFor(); check((await card.getAttribute('class')).includes('route-resource-focus'), 'requested card receives route focus')
    }
    await go(`/resources/GRAPH?resource=${fixture.id}`)
    await waitText(page.locator('[role=alert]'), '指定资源与当前目录类型不匹配')
    check(await page.getByRole('dialog').count() === 0, 'wrong-type ID does not open another resource')
    await go(`/resources/GRAPH?resource=${prefix}-missing`)
    await waitText(page.locator('[role=alert]'), '指定资源不存在或当前身份无权访问')
    check(await page.getByRole('dialog').count() === 0, 'missing ID does not fall back to first resource')
  })
  await step('workbench', 'delayed-session-does-not-repopulate-new-entry', async () => {
    const alternate = await published('WORKFLOW', 'runnable-alternate', fixtureConfig)
    await go('/workbench'); await page.getByLabel(/^选择智能体或流程/).selectOption(fixture.id)
    await page.getByLabel(/^验收主题/).fill(`${prefix}-old-entry`); await page.getByLabel(/^验收期数/).fill('1')
    let release, arrived
    const gate = new Promise(resolve => { release = resolve }), requested = new Promise(resolve => { arrived = resolve })
    const delaySession = async route => { if (route.request().method() !== 'POST') return route.fallback(); arrived(); await gate; return route.continue() }
    const runsBefore = report.requests.filter(item => item.method === 'POST' && /\/sessions\/[^/]+\/runs$/.test(item.path || '')).length
    await page.route('**/api/sessions', delaySession)
    try {
      await page.getByLabel(/^发送任务/).click(); await Promise.race([requested, pause(12000).then(() => { throw new Error('session creation request not observed') })])
      await page.locator('.session-sidebar').getByRole('button', { name: '开启新对话', exact: true }).click()
      check(await page.getByLabel(/^选择智能体或流程/).inputValue() === '', 'new conversation immediately clears old selection')
      const canSelectWhilePending = await page.getByLabel(/^选择智能体或流程/).isEnabled()
      if (canSelectWhilePending) { await page.getByLabel(/^选择智能体或流程/).selectOption(alternate.id); await page.getByLabel(/^验收主题/).fill(`${prefix}-new-entry`); await page.getByLabel(/^验收期数/).fill('3') }
      const sessionResponse = page.waitForResponse(response => response.url() === base + '/api/sessions' && response.request().method() === 'POST')
      release(); const response = await sessionResponse; check(response.ok(), 'delayed session really created'); const created = await response.json(); ownSessions.add(created.id); report.created.delayedSession = { id: created.id, noRunExpected: true }
      await pause(750)
      check(!new URL(page.url()).searchParams.get('session'), 'stale response cannot bind old session to new entry')
      if (!canSelectWhilePending) { check(await page.getByLabel(/^选择智能体或流程/).inputValue() === '', 'late response keeps new conversation blank'); await page.getByLabel(/^选择智能体或流程/).selectOption(alternate.id); await page.getByLabel(/^验收主题/).fill(`${prefix}-new-entry`); await page.getByLabel(/^验收期数/).fill('3') }
      check(await page.getByLabel(/^选择智能体或流程/).inputValue() === alternate.id && await page.getByLabel(/^验收主题/).inputValue() === `${prefix}-new-entry`, 'new entry resource and input preserved')
      check(report.requests.filter(item => item.method === 'POST' && /\/sessions\/[^/]+\/runs$/.test(item.path || '')).length === runsBefore, 'stale session completion sends no run')
    } finally { release(); await page.unroute('**/api/sessions', delaySession) }
  })
  await step('workflow', 'add-link-undo-redo-and-edge-style', async () => {
    await go('/workflows'); await page.locator('.page-heading select').selectOption(canvas.id)
    await page.locator('.node-palette').getByRole('button', { name: '开始', exact: true }).click()
    await page.locator('.node-palette').getByRole('button', { name: '结束', exact: true }).click()
    check(await page.locator('.workflow-node').count() === 2, 'palette adds real nodes')
    await page.getByLabel(/^撤销画布修改/).click(); check(await page.locator('.workflow-node').count() === 1, 'undo removes last node')
    await page.getByLabel(/^恢复画布修改/).click(); check(await page.locator('.workflow-node').count() === 2, 'redo restores node')
    await page.getByLabel(/^从开始开始连线/).click(); await page.getByLabel(/^连接到结束/).click()
    check(await page.locator('.workflow-edge').count() === 1, 'ports connect nodes')
    // 水平SVG路径的几何包围盒高度为0，使用真实屏幕路径中点完成鼠标点击。
    const edgePoint = await page.locator('.workflow-edge path').first().evaluate(element => { const point = element.getPointAtLength(element.getTotalLength() / 2), svgPoint = element.ownerSVGElement.createSVGPoint(); svgPoint.x = point.x; svgPoint.y = point.y; const screen = svgPoint.matrixTransform(element.getScreenCTM()); return { x: screen.x, y: screen.y } })
    await page.mouse.click(edgePoint.x, edgePoint.y)
    await page.getByLabel(/^连线形状/).selectOption('elbow'); await page.getByLabel(/^连线颜色/).fill('#112233'); await page.getByLabel(/^虚线/).check()
    await page.locator('.canvas-toolbar').getByRole('button', { name: '保存', exact: true }).click(); await waitText(page.locator('.toast'), '流程草稿已保存')
    const stored = await api('GET', `/resources/${canvas.id}`)
    check(stored.config.nodes.length === 2 && stored.config.edges[0].style.type === 'elbow' && stored.config.edges[0].style.dashed, 'palette and edge style persisted')
  })
  await step('workflow', 'clear-cancel-confirm-and-undo', async () => {
    const clearFlow = await createResource('WORKFLOW', 'clear-canvas', fixtureConfig)
    await go('/workflows'); await page.locator('.page-heading select').selectOption(clearFlow.id)
    const clearButton = page.locator('.canvas-toolbar .button.danger').first(); await clearButton.click()
    await page.getByRole('dialog', { name: '确认清空画布' }).getByRole('button', { name: '取消', exact: true }).click(); check(await page.locator('.workflow-node').count() === 2, 'clear cancel keeps canvas')
    await clearButton.click(); await page.getByRole('dialog', { name: '确认清空画布' }).getByRole('button', { name: '确认清空画布', exact: true }).click(); check(await page.locator('.workflow-node').count() === 0, 'clear confirm empties nodes')
    await page.getByLabel(/^撤销画布修改/).click(); check(await page.locator('.workflow-node').count() === 2 && await page.locator('.workflow-edge').count() === 1, 'clear reversible')
  })
  await step('workflow', 'basic-info-context-parallel-save-and-reload', async () => {
    const settingsFlow = await createResource('WORKFLOW', 'settings-canvas', fixtureConfig)
    await go('/workflows'); await page.locator('.page-heading select').selectOption(settingsFlow.id)
    await page.getByRole('button', { name: '流程设置', exact: true }).click(); const dialog = page.getByRole('dialog')
    await dialog.getByLabel(/^流程名称/).fill(`${prefix}-canvas-updated`); await dialog.getByLabel(/^描述/).fill('浏览器基本信息保存验收')
    await dialog.getByLabel(/^最大并行节点数/).fill('3'); await dialog.getByLabel(/^全局上下文变量/).fill(JSON.stringify({ region: prefix, count: 3 }))
    await dialog.getByRole('button', { name: '返回画布', exact: true }).click()
    await page.locator('.canvas-toolbar').getByRole('button', { name: '保存', exact: true }).click(); await waitText(page.locator('.toast'), '流程草稿已保存')
    const stored = await api('GET', `/resources/${settingsFlow.id}`)
    check(stored.name === `${prefix}-canvas-updated` && stored.config.maxParallel === 3 && stored.config.contextVariables.region === prefix && stored.config.nodes.length === 2, 'basic info context and concurrency persisted')
    await page.reload(); await page.locator('.page-heading select').selectOption(settingsFlow.id); check(await page.locator('.workflow-node').count() === 2, 'saved canvas reload')
  })
  await step('workflow', 'advanced-dag-no-position-with-condition-renders', async () => {
    await go('/workflows'); await page.locator('.page-heading select').selectOption(canvas.id)
    await page.getByRole('button', { name: '流程定义 / 输入', exact: true }).click(); const dialog = page.getByRole('dialog')
    const draft = { nodes: [{ id: 's', name: '开始', type: 'START', config: {}, inputMap: {} }, { id: 'e', name: '结束', type: 'END', config: {}, inputMap: {} }], edges: [{ id: 'edge-with-condition', source: 's', target: 'e', condition: 'true' }], inputSchema: {}, contextVariables: {}, maxParallel: 2 }
    await dialog.getByLabel(/^完整 DAG 定义/).fill(JSON.stringify(draft, null, 2)); await dialog.getByRole('button', { name: '应用到画布', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
    check(await page.locator('.workflow-node').count() === 2 && await page.locator('.workflow-edge').count() === 1, 'advanced DAG renders without positions')
    await waitText(page.locator('.workflow-edge text'), 'true')
    await page.locator('.canvas-toolbar').getByRole('button', { name: '保存', exact: true }).click(); await waitText(page.locator('.toast'), '流程草稿已保存')
    check((await api('GET', `/resources/${canvas.id}`)).config.edges[0].condition === 'true', 'condition preserved through advanced save')
  })

  for (const [mode, value, expected] of [['DAILY', '09:05', '0 5 9 * * *'], ['WEEKLY', '10:15', '0 15 10 * * 2'], ['MONTHLY', '11:25', '0 25 11 17 * *'], ['HOURS', '6', 21600]]) {
    await step('schedule', `${mode.toLowerCase()}-save-and-reopen-disabled`, async () => {
      await go('/schedules'); await page.getByRole('button', { name: '新建计划', exact: true }).click(); let dialog = page.getByRole('dialog')
      const name = `${prefix}-schedule-${mode}`; await dialog.getByLabel(/^任务名称/).fill(name); await dialog.getByLabel(/^执行资源/).selectOption(fixture.id)
      await dialog.getByLabel(/^计划类型/).selectOption(mode); if (mode === 'HOURS') await dialog.getByLabel(/^每 N 小时/).fill(value); else await dialog.getByLabel(/^执行时间/).fill(value)
      if (mode === 'WEEKLY') await dialog.getByLabel(/^每周/).selectOption('2')
      if (mode === 'MONTHLY') await dialog.getByLabel(/^每月日期/).fill('17')
      await dialog.getByLabel(/^验收主题/).fill(prefix); await dialog.getByLabel(/^验收期数/).fill('1'); await dialog.getByLabel(/^保存后启用/).uncheck()
      await dialog.getByRole('button', { name: '保存计划', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
      const stored = (await api('GET', '/schedules')).find(item => item.name === name); check(stored && stored.enabled === false && (mode === 'HOURS' ? stored.intervalSeconds === expected : stored.cron === expected), 'disabled schedule stores exact conversion'); report.created[`schedule-${mode}`] = { id: stored.id, enabled: stored.enabled }
      const row = page.locator('tr').filter({ hasText: name }); await row.getByRole('button', { name: '编辑', exact: true }).click(); dialog = page.getByRole('dialog')
      check(await dialog.getByLabel(/^计划类型/).inputValue() === mode, 'saved schedule restores wizard mode'); check(!await dialog.getByLabel(/^保存后启用/).isChecked(), 'disabled remains disabled')
      if (mode === 'HOURS') check(await dialog.getByLabel(/^每 N 小时/).inputValue() === value, 'hours echo'); else check(await dialog.getByLabel(/^执行时间/).inputValue() === value, 'time echo')
      await dialog.getByRole('button', { name: '取消', exact: true }).click()
      check((await api('GET', `/schedules/${stored.id}/triggers`)).length === 0, 'no actual trigger fired')
    })
  }

  await step('files', 'folder-upload-rename-move-delete', async () => {
    await go('/files'); await page.getByRole('button', { name: '新建目录', exact: true }).click(); let dialog = page.getByRole('dialog')
    await dialog.getByLabel(/^完整相对目录/).fill(`${prefix}/source`); await dialog.getByRole('button', { name: '保存', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
    const file = path.join(output, 'fixtures', `${prefix}.txt`); fs.mkdirSync(path.dirname(file), { recursive: true }); fs.writeFileSync(file, 'Synthetic browser file. Alpha company owns Beta project.\n')
    await page.locator('input[type=file]:not([webkitdirectory])').setInputFiles(file)
    await waitText(page.locator('.toast'), '上传成功 1 个，失败 0 个'); const stored = (await api('GET', '/files')).find(item => item.name === `${prefix}.txt`); check(stored, 'uploaded personal file exists'); uploadedFileId = stored.id; ownFiles.add(stored.id)
    const row = page.locator('tr').filter({ hasText: `${prefix}.txt` }); await row.getByRole('button', { name: '重命名 / 移动', exact: true }).click(); dialog = page.getByRole('dialog')
    await dialog.getByLabel(/^显示名称/).fill(`${prefix}-renamed.txt`); await dialog.getByLabel(/^目标目录/).selectOption(''); await dialog.getByRole('button', { name: '保存', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
    await page.getByLabel(/^当前目录/).selectOption(''); const moved = page.locator('tr').filter({ hasText: `${prefix}-renamed.txt` }); await moved.waitFor()
    const metadata = (await api('GET', '/files')).find(item => item.id === stored.id); check(metadata.name === `${prefix}-renamed.txt` && metadata.directoryPath === '', 'same file ID renamed and moved')
    await moved.getByRole('button', { name: '移除个人入口', exact: true }).click(); await page.getByRole('dialog').getByRole('button', { name: '确认移除个人入口', exact: true }).click()
    await moved.waitFor({ state: 'hidden' }); check(!(await api('GET', '/files')).some(item => item.id === stored.id), 'file removed from personal list')
    await page.getByLabel(/^当前目录/).selectOption(`${prefix}/source`); await page.getByRole('button', { name: '重命名 / 移动目录', exact: true }).click(); dialog = page.getByRole('dialog')
    await dialog.getByLabel(/^完整相对目录/).fill(`${prefix}/moved`); await dialog.getByRole('button', { name: '保存', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
    check((await api('GET', '/file-folders')).some(item => item.path === `${prefix}/moved`), 'folder renamed')
    await page.getByRole('button', { name: '移除目录', exact: true }).click(); await page.getByRole('dialog').getByRole('button', { name: '确认移除目录', exact: true }).click()
    await waitText(page.locator('.toast'), '目录及其中的个人入口已移除')
    check(!(await api('GET', '/file-folders')).some(item => item.path === `${prefix}/moved`), 'own folder deleted')
    report.created.files = { id: stored.id, removed: true }
  })
  await step('knowledge', 'directory-upload-statistics-and-warning', async () => {
    knowledge = await published('KNOWLEDGE', 'knowledge', { keywordFallback: true, chunkSize: 256, chunkOverlap: 40 })
    await go('/knowledge'); await page.locator('.space-option').filter({ hasText: knowledge.name }).click()
    const folder = path.join(output, 'fixtures', `${prefix}-directory`); fs.mkdirSync(path.join(folder, 'nested'), { recursive: true }); fs.writeFileSync(path.join(folder, `${prefix}-alpha.txt`), 'Alpha company owns Beta project. Synthetic browser knowledge.\n'); fs.writeFileSync(path.join(folder, 'nested', `${prefix}-beta.txt`), 'Beta project uses synthetic energy.\n')
    await page.locator('input[webkitdirectory]').setInputFiles(folder)
    await waitText(page.locator('.toast'), '已提交 2 个文档，失败 0 个')
    const multipart = report.uploads.filter(item => item.case === currentCase && item.relativePath.startsWith(`${prefix}-directory/`))
    check(multipart.length === 2 && multipart.every(item => !/[\\/]/.test(item.filename) && item.relativePath.endsWith('/' + item.filename)), 'real directory multipart filename is basename while relativePath retains hierarchy')
    const documents = await api('GET', `/knowledge-spaces/${knowledge.id}/documents`); check(documents.length === 2, 'directory choice submitted two actual documents')
    let stats
    for (let attempt = 0; attempt < 100; attempt++) { stats = await api('GET', `/knowledge-spaces/${knowledge.id}/statistics`); if (stats.failedDocumentCount === 2) break; await pause(500) }
    check(stats.documentCount === 2 && stats.failedDocumentCount === 2 && stats.vectorCoverage === 0, 'unconfigured embedding is truthful failure with statistics')
    await page.locator('.space-option').filter({ hasText: knowledge.name }).click(); await waitText(page.locator('.stats-strip'), '向量覆盖率')
    await page.getByRole('button', { name: '检索调试', exact: true }).click(); await page.getByLabel(/^检索问题/).fill('Alpha'); await page.getByRole('button', { name: '检索', exact: true }).click()
    await waitText(page.locator('.notice-box'), '实际检索模式：KEYWORD'); check((await page.locator('.notice-box').allTextContents()).some(text => text.includes('INDEX_') || text.includes('未就绪') || text.includes('失败')), 'real search warning displayed')
    report.created.knowledgeDocuments = documents.map(item => ({ id: item.id, name: item.name }))
  })
  await step('graph', 'create-edit-relation-and-filter', async () => {
    graph = await createResource('GRAPH', 'graph', {})
    await go('/graphs'); await page.locator('.page-heading select').selectOption(graph.id); await page.getByRole('button', { name: '实体与关系', exact: true }).click()
    for (const [suffix, type] of [['Alpha', 'Organization'], ['Beta', 'Project']]) {
      await page.getByRole('button', { name: '添加实体', exact: true }).click(); const dialog = page.getByRole('dialog'); await dialog.getByLabel(/^实体名称/).fill(`${prefix}-${suffix}`); await dialog.getByLabel(/^实体类型/).fill(type); await dialog.getByRole('button', { name: '保存实体', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
    }
    await page.getByRole('button', { name: '添加关系', exact: true }).click(); let dialog = page.getByRole('dialog')
    await dialog.getByLabel(/^关系名称/).fill(`${prefix}-owns`); await dialog.getByLabel(/^关系类型/).fill('OWNERSHIP'); await dialog.getByLabel(/^起点实体/).selectOption({ label: `${prefix}-Alpha` }); await dialog.getByLabel(/^终点实体/).selectOption({ label: `${prefix}-Beta` }); await dialog.getByRole('button', { name: '保存关系', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
    const relationRow = page.locator('tr').filter({ hasText: `${prefix}-owns` }); await relationRow.getByRole('button', { name: '编辑', exact: true }).click(); dialog = page.getByRole('dialog')
    await dialog.getByLabel(/^关系名称/).fill(`${prefix}-operates`); await dialog.getByLabel(/^关系类型/).fill('OPERATION'); await dialog.getByRole('button', { name: '保存关系', exact: true }).click(); await dialog.waitFor({ state: 'hidden' })
    await page.getByLabel(/^关系名称/).fill('operates'); await page.getByLabel(/^关系类型/).fill('OPERATION'); await page.getByRole('button', { name: '筛选', exact: true }).click(); await waitText(page.locator('tbody tr'), `${prefix}-operates`)
    await page.getByLabel(/^关系类型/).fill('NO_MATCH'); await page.getByRole('button', { name: '筛选', exact: true }).click(); await pause(250); check(await page.locator('tr').filter({ hasText: `${prefix}-operates` }).count() === 0, 'relation type filter applies')
    await page.getByLabel(/^关系名称/).fill(''); await page.getByLabel(/^关系类型/).fill(''); await page.getByLabel(/^实体名称/).fill('Alpha'); await page.getByLabel(/^实体类型/).fill('Organization'); await page.getByRole('button', { name: '筛选', exact: true }).click(); await pause(250)
    check(await page.locator('tbody').first().locator('tr').count() === 1, 'entity name/type filter')
    const data = await api('GET', `/graphs/${graph.id}/data`); check(data.entities.length === 2 && data.relations[0].name === `${prefix}-operates` && data.relations[0].version === 2, 'relation edit persisted with version')
    await waitText(page.locator('.stats-strip'), '抽取覆盖率')
  })
  await step('operations', 'time-filter-trace-and-metadata', async () => {
    check(browserRunId, 'browser run prerequisite'); await go('/operations')
    await page.getByLabel(/^筛选资源/).fill(fixture.id); await page.getByLabel(/^筛选用户/).selectOption('admin')
    const today = new Date().toISOString().slice(0, 10), tomorrow = new Date(Date.now() + 86400000).toISOString().slice(0, 10)
    await page.getByLabel(/^UTC 起/).fill(today); await page.getByLabel(/^UTC 止（不含）/).fill(tomorrow)
    await page.getByRole('button', { name: '应用筛选', exact: true }).click(); await page.getByRole('button', { name: '运行追踪', exact: true }).click()
    const row = page.locator('tr').filter({ hasText: browserRunId.slice(0, 8) }); await row.getByRole('button', { name: '元数据', exact: true }).click()
    const dialog = page.getByRole('dialog'); const metadata = JSON.parse(await dialog.locator('pre').innerText()); check(metadata.id === browserRunId && !['input', 'result', 'events', 'messages', 'systemPrompt'].some(key => Object.hasOwn(metadata, key)), 'metadata only trace')
    await dialog.getByRole('button', { name: '关闭', exact: true }).click()
    check(report.requests.some(item => item.path?.startsWith('/api/operations/traces?') && item.path.includes('from=') && item.path.includes('to=') && item.path.includes(`resourceId=${fixture.id}`)), 'page sends UTC filter contract')
  })
  await step('operations', 'audit-csv-download-and-chain', async () => {
    await go('/operations'); await page.getByLabel(/^筛选资源/).fill(fixture.id); await page.getByRole('button', { name: '应用筛选', exact: true }).click(); await page.getByRole('button', { name: '审计记录', exact: true }).click()
    const downloading = page.waitForEvent('download'); await page.getByRole('button', { name: '导出当前筛选 CSV', exact: true }).click(); const download = await downloading
    const filename = path.join(output, 'downloads', `${prefix}-audits.csv`); await download.saveAs(filename); check(!await download.failure(), 'browser accepted CSV download'); const csv = fs.readFileSync(filename, 'utf8'); check(csv.length > 20 && csv.includes('timestamp') && !/systemPrompt|authorization|cookie|password/i.test(csv), 'metadata CSV schema and no secret columns')
    report.created.csv = { path: path.relative(root, filename), bytes: fs.statSync(filename).size, suggestedFilename: download.suggestedFilename() }
    await page.getByRole('button', { name: '校验内部审计链', exact: true }).click(); await waitText(page.locator('.notice-box'), '状态 ')
    const integrity = await api('GET', '/operations/audit-integrity'); check(['VERIFIED', 'CONSISTENT', 'VALID', 'OK'].includes(integrity.status) && !integrity.problems?.length, `audit integrity ${integrity.status}`)
  })
  await step('operations', 'mcp-page', async () => {
    await go('/operations'); await page.getByRole('button', { name: 'MCP 调用日志', exact: true }).click(); await waitText(page.locator('.notice-box'), 'MCP 实际能力调用元数据')
    check(report.requests.some(item => item.case === currentCase && item.path?.startsWith('/api/operations/mcp-calls') && item.status === 200), 'real MCP metadata endpoint loaded')
  })
  await step('personal', 'quota-scope-page', async () => {
    await go('/personal'); await page.getByRole('button', { name: '个人用量', exact: true }).click(); await waitText(page.locator('h3'), '适用额度与用量进度')
    const usage = await api('GET', '/me/usage'); check(Array.isArray(usage.usage) && Array.isArray(usage.quotas), 'actual personal usage contract')
    check(await page.locator('.quota-progress-card').count() === usage.quotas.length, 'all applicable quota cards or truthful empty state')
    report.created.personalQuota = { ruleCount: usage.quotas.length, progressCount: await page.locator('.quota-progress-card progress').count(), emptyState: usage.quotas.length === 0 }
  })
  await step('personal', 'system-theme-colors-focus-and-storage-recovery', async () => {
    await go('/personal'); await page.getByRole('button', { name: '工作偏好', exact: true }).click(); await page.getByLabel(/^界面主题/).selectOption('system'); await page.getByLabel(/^主色/).fill('#123456'); await page.getByLabel(/^辅助色/).fill('#654321'); await page.getByLabel(/^专注视图（收起侧栏与页脚，顶部可退出）/).check(); await page.getByRole('button', { name: '保存偏好', exact: true }).click()
    await page.emulateMedia({ colorScheme: 'dark' }); await pause(100)
    check(await page.locator('html').getAttribute('data-theme') === 'dark' && await page.locator('html').getAttribute('data-focus') === 'true', 'system dark and focus applied')
    check(await page.evaluate(() => document.documentElement.style.getPropertyValue('--preference-primary')) === '#123456', 'primary color applied')
    check(await page.evaluate(() => document.documentElement.style.getPropertyValue('--preference-secondary')) === '#654321', 'secondary color applied')
    await page.getByRole('button', { name: '退出专注视图', exact: true }).click(); check(await page.locator('html').getAttribute('data-focus') === 'false', 'persistent focus exit')
    await page.reload(); await page.getByRole('button', { name: '工作偏好', exact: true }).click(); check(await page.getByLabel(/^主色/).inputValue() === '#123456' && !await page.getByLabel(/^专注视图（收起侧栏与页脚，顶部可退出）/).isChecked(), 'preferences restored from own profile')
    await page.evaluate(() => localStorage.setItem('energy:preferences', '{broken-json')); await page.reload(); await page.getByRole('button', { name: '工作偏好', exact: true }).click(); check(await page.getByLabel(/^界面主题/).inputValue() === 'system' && await page.getByLabel(/^主色/).inputValue() === '#2563eb', 'damaged preference JSON recovers defaults')
    await page.emulateMedia({ colorScheme: 'light' }); await pause(100); check(await page.locator('html').getAttribute('data-theme') === 'light', 'system theme follows media changes')
  })
  await step('personal', 'focus-exit-survives-localstorage-failure', async () => {
    await go('/personal'); await page.getByRole('button', { name: '工作偏好', exact: true }).click(); await page.getByLabel(/^专注视图（收起侧栏与页脚，顶部可退出）/).check(); await page.getByRole('button', { name: '保存偏好', exact: true }).click()
    check(await page.locator('html').getAttribute('data-focus') === 'true', 'focus enabled before storage fault')
    await page.evaluate(() => { window.__browserOriginalSetItem = Storage.prototype.setItem; Storage.prototype.setItem = function () { throw new DOMException('Synthetic browser storage unavailable', 'QuotaExceededError') } })
    try { await page.getByRole('button', { name: '退出专注视图', exact: true }).click(); check(await page.locator('html').getAttribute('data-focus') === 'false', 'exit focus works despite setItem failure'); check(await page.locator('.sidebar').isVisible(), 'navigation returns after storage failure') }
    finally { await page.evaluate(() => { Storage.prototype.setItem = window.__browserOriginalSetItem; delete window.__browserOriginalSetItem }) }
  })
  await step('isolation', 'carol-resource-file-session-and-operations', async () => {
    carolContext = await context.browser().newContext({ acceptDownloads: true, viewport: { width: 1440, height: 1000 } }); const carol = await carolContext.newPage(); observe(carol, 'carol'); await login(carol, 'carol')
    carolResource = await createResource('GRAPH', 'carol-view-only', {})
    await api('POST', '/resource-grants', { resourceId: carolResource.id, subjectType: 'USER', subjectId: 'carol', actions: ['VIEW'], orgScope: 'SELF' })
    await go('/resources', carol); await carol.getByLabel(/^搜索资源/).fill(prefix); await carol.getByRole('button', { name: '本人创建', exact: true }).click()
    check(await carol.locator('.resource-card').count() === 0, 'mine excludes granted resource owned by admin')
    await carol.getByRole('button', { name: '本人创建', exact: true }).click(); await carol.locator(`#catalog-resource-${carolResource.id}`).waitFor()
    check(await carol.locator(`#catalog-resource-${fixture.id}`).count() === 0 && (!metadataResource || await carol.locator(`#catalog-resource-${metadataResource.id}`).count() === 0), 'ungranted admin resource absent')
    await go(`/resources/WORKFLOW?resource=${fixture.id}`, carol); await waitText(carol.locator('[role=alert]'), '指定资源不存在或当前身份无权访问'); check(await carol.getByRole('dialog').count() === 0, 'ungranted deep link never opens resource editor')
    await go('/files', carol); await carol.getByPlaceholder('搜索当前目录文件名或类型').fill(prefix); check(await carol.locator('tbody tr').count() === 0, 'admin files absent in carol UI')
    await go('/workbench', carol); await carol.getByPlaceholder('搜索历史会话').fill(prefix); check(await carol.locator('.session-list .session-item').count() === 0, 'admin synthetic session absent')
    await go('/operations', carol); check(await carol.getByLabel(/^筛选用户/).count() === 0, 'non-admin lacks cross-user selector'); await carol.getByRole('button', { name: '审计记录', exact: true }).click(); check(await carol.getByRole('button', { name: '校验内部审计链', exact: true }).count() === 0, 'admin audit-chain control hidden')
    const ownTraces = await api('GET', '/operations/traces', undefined, carol); check(ownTraces.every(item => item.userId === 'carol'), 'carol trace response restricted to self')
    const csvDownload = carol.waitForEvent('download'); await carol.getByRole('button', { name: '导出当前筛选 CSV', exact: true }).click(); const download = await csvDownload; const filename = path.join(output, 'downloads', `${prefix}-carol-audits.csv`); await download.saveAs(filename); check(!await download.failure(), 'carol authorized CSV download')
    const csv = fs.readFileSync(filename, 'utf8'); check(!browserRunId || !csv.includes(browserRunId), 'carol CSV excludes admin run metadata')
    await screenshot('carol-isolation', carol)
  })
}

if (!args.has('--run')) {
  console.log('BROWSER_ACCEPTANCE_READY: script loaded; no browser, network request or functional write executed.')
  console.log('Run only after main agent confirms new service ready: node scripts/verification/gaps/browser_acceptance.mjs --run --service-ready')
  process.exit(0)
}
check(args.has('--service-ready'), '--run requires explicit --service-ready from main agent')
fs.mkdirSync(path.join(output, 'downloads'), { recursive: true }); fs.mkdirSync(path.join(output, 'tmp'), { recursive: true })
process.env.TMPDIR = path.join(output, 'tmp')
for (const file of [...domains.filter(value => value !== 'model' && value !== 'mcp' && value !== 'isolation').map(value => `web/src/views/${({ resources: 'Resources', workbench: 'Workbench', workflow: 'Workflow', schedule: 'Schedules', files: 'Files', knowledge: 'Knowledge', graph: 'Graphs', operations: 'Operations', personal: 'Personal' })[value]}View.vue`), 'web/src/App.vue', 'web/src/components/ModelWizard.vue', 'web/src/components/McpImport.vue', 'web/src/components/ResourceEditor.vue', 'web/src/components/SchemaInputForm.vue', 'web/src/lib/schemaInput.mjs', 'web/src/lib/knowledgeUploads.ts', 'web/src/lib/preferences.ts', 'web/src/lib/api.ts']) report.sources[file] = crypto.createHash('sha256').update(fs.readFileSync(path.join(root, file))).digest('hex')
let exitCode = 1
try {
  log(`START ${prefix}`)
  context = await chromium.launchPersistentContext(path.join(output, 'profile'), { executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, acceptDownloads: true, downloadsPath: path.join(output, 'downloads'), viewport: { width: 1600, height: 1100 }, env: { ...process.env, TMPDIR: path.join(output, 'tmp') } })
  await context.clearCookies()
  page = context.pages()[0] || await context.newPage(); page.setDefaultTimeout(12000); page.setDefaultNavigationTimeout(25000); observe(page, 'admin')
  await execute()
  report.endedAt = new Date().toISOString(); report.passed = report.checks.filter(item => item.status === 'PASS').length; report.failed = report.checks.filter(item => item.status === 'FAIL').length; report.notRun = report.checks.filter(item => item.status === 'NOT_RUN').length
  const unownedErrors = report.pageErrors.filter(item => !report.checks.some(check => `${check.domain}:${check.name}` === item.case && check.status === 'FAIL'))
  exitCode = report.failed === 0 && report.notRun === 0 && !unownedErrors.length && !report.httpErrors.some(item => !item.expected) ? 0 : 1
} catch (error) { report.fatal = { case: currentCase, error: safe(error.message) }; log(`BROWSER_FATAL ${currentCase} ${safe(error.message)}`) }
finally {
  report.exitCode = exitCode; report.endedAt ||= new Date().toISOString(); persist()
  await carolContext?.close(); await context?.close()
  log(`BROWSER_ACCEPTANCE_${exitCode === 0 ? 'PASSED' : 'FAILED'} passed=${report.passed || 0} failed=${report.failed || 0} notRun=${report.notRun || 0} exit=${exitCode}`)
}
process.exit(exitCode)
