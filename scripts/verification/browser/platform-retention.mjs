/** 真实浏览器定向验收管理员保留策略、原数据保留归档结果、元数据及普通用户入口。 */
import { createRequire } from 'node:module'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const output = path.join(root, 'evidence/acceptance/browser/retention')
await fs.mkdir(output, { recursive: true })
const origin = `http://127.0.0.1:${process.env.NEWPLATFORM_WEB_PORT || '15173'}`
const context = await chromium.launchPersistentContext(path.join(root, 'web/node_modules/.cache/acceptance-retention-browser'), { executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, chromiumSandbox: true, viewport: { width: 1440, height: 1000 }, locale: 'zh-CN' })
const page = context.pages()[0] || await context.newPage(); page.setDefaultTimeout(30000)
const results = [], pageErrors = [], failedRequests = [], requests = []
const fields = [['sessionDays', '会话保留天数'], ['fileDays', '文件保留天数'], ['knowledgeDays', '知识保留天数'], ['usageDays', '用量保留天数'], ['auditDays', '审计保留天数']]
const zero = Object.fromEntries(fields.map(([key]) => [key, 0]))
let initialPolicy, savedPolicy, restoredPolicy, archiveResult, archiveMetadata, ordinaryPolicyStatus, ordinaryArchivesStatus, cleanupRestored = false
page.on('pageerror', error => pageErrors.push(error.message))
page.on('request', request => { if (request.url().includes('/api/operations/retention')) requests.push({ path: new URL(request.url()).pathname, method: request.method() }) })
page.on('response', response => { if (response.status() >= 400 && response.url().includes('/api/') && !response.url().endsWith('/auth/me')) failedRequests.push({ path: new URL(response.url()).pathname, status: response.status() }) })
const assert = (condition, message) => { if (!condition) throw Error(message) }
const api = async (route, method = 'GET', data) => {
  const response = await context.request.fetch(`${origin}/api${route}`, { method, data })
  if (!response.ok()) throw Error(`${method} ${route} HTTP ${response.status()}`)
  return response.json()
}
const record = async (title, action) => {
  try { await action(); results.push({ title, status: 'PASS' }); console.log(`PASS ${title}`) }
  catch (error) { results.push({ title, status: 'FAIL', message: error.message }); console.log(`FAIL ${title}: ${error.message}`); await page.screenshot({ path: path.join(output, `failure-${results.length}.png`), fullPage: false }).catch(() => {}) }
}
const openPanel = async () => { await page.goto(`${origin}/operations`, { waitUntil: 'networkidle' }); await page.getByRole('button', { name: '保留与归档', exact: true }).click(); await page.getByLabel('会话保留天数').waitFor() }
const fillPolicy = async policy => { for (const [key, label] of fields) await page.getByLabel(label).fill(String(policy[key])) }
const savePolicy = async () => {
  const response = page.waitForResponse(response => response.url().endsWith('/api/operations/retention') && response.request().method() === 'PUT')
  await page.getByRole('button', { name: '保存保留策略', exact: true }).click()
  const received = await response; assert(received.ok(), `策略保存HTTP ${received.status()}`); await page.getByText('保留策略已保存', { exact: true }).waitFor()
  return received.json()
}
try {
  await api('/auth/login', 'POST', { userId: 'admin' })
  await record('管理员读取真实五类保留策略', async () => {
    initialPolicy = await api('/operations/retention'); await openPanel()
    for (const [key, label] of fields) assert(await page.getByLabel(label).inputValue() === String(initialPolicy[key]), `策略字段不一致 ${key}`)
    await page.getByText('0 表示永久保留；正天数到期后生成归档副本。原文、在线历史、用量和审计均保留，不删除数据，也不释放空间。', { exact: true }).waitFor()
  })
  await record('浏览器限制负数、小数及超上限输入', async () => {
    const input = page.getByLabel('会话保留天数')
    for (const value of ['-1', '1.5', '36501']) { await input.fill(value); assert(!(await input.evaluate(input => input.checkValidity())), `非法值未被表单约束 ${value}`) }
    await input.fill('0'); assert(await input.evaluate(input => input.checkValidity()), '显式0未被允许')
  })
  await record('五类策略真实保存并刷新回显', async () => {
    const policy = { sessionDays: 11, fileDays: 12, knowledgeDays: 13, usageDays: 14, auditDays: 15 }
    await fillPolicy(policy); savedPolicy = await savePolicy(); assert(JSON.stringify(savedPolicy) === JSON.stringify(policy), '服务端未保存完整策略')
    await openPanel(); for (const [key, label] of fields) assert(await page.getByLabel(label).inputValue() === String(policy[key]), `刷新丢失策略 ${key}`)
    await page.screenshot({ path: path.join(output, '01-policy-persisted.png'), fullPage: false })
  })
  await record('显式恢复五类0天永久保留', async () => {
    await fillPolicy(zero); restoredPolicy = await savePolicy(); assert(JSON.stringify(restoredPolicy) === JSON.stringify(zero), '显式0未保存')
    assert(JSON.stringify(await api('/operations/retention')) === JSON.stringify(zero), '服务端读取未恢复0')
  })
  await record('真实归档扫描显示终态计数与原数据保留', async () => {
    const response = page.waitForResponse(response => response.url().endsWith('/api/operations/retention/archive') && response.request().method() === 'POST')
    await page.getByRole('button', { name: '立即归档', exact: true }).click(); const received = await response
    assert(received.ok(), `归档扫描HTTP ${received.status()}`); archiveResult = await received.json()
    const status = page.locator('.retention-panel [role=status]'); await status.waitFor()
    assert((await status.innerText()).includes(archiveResult.status), '未展示实际归档状态')
    for (const [key, label] of [['scanned', '扫描'], ['archived', '新归档'], ['existing', '已有副本'], ['protectedRecords', '受保护'], ['notDue', '未到期'], ['failed', '失败']]) assert((await status.innerText()).includes(`${label} ${archiveResult[key]}`), `计数不符 ${key}`)
    assert(archiveResult.originalDataRetained === true, '服务端未确认原数据保留'); assert((await status.innerText()).includes('原数据保留：是'), '界面未展示原数据保留')
  })
  await record('归档列表读取真实元数据且无正文下载入口', async () => {
    archiveMetadata = await api('/operations/retention/archives')
    await page.getByRole('button', { name: '立即归档', exact: true }).waitFor({ state: 'visible' })
    await page.waitForFunction(() => !document.querySelector('.retention-panel')?.textContent.includes('正在归档…'))
    if (archiveMetadata.length) { assert(await page.locator('.retention-panel tbody tr').count() === archiveMetadata.length, '归档元数据行数不符'); await page.locator('.retention-panel .table-wrap').scrollIntoViewIfNeeded() }
    else { await page.getByText('暂无归档记录', { exact: true }).waitFor(); await page.getByText('暂无归档记录', { exact: true }).scrollIntoViewIfNeeded() }
    assert(await page.locator('.retention-panel a').count() === 0, '归档列表含正文链接')
    assert(archiveMetadata.every(item => !('content' in item) && !('body' in item)), '归档列表返回正文')
    await page.screenshot({ path: path.join(output, '02-archive-result-metadata.png'), fullPage: false })
  })
  await record('普通用户隐藏策略入口且服务端拒绝策略与归档目录', async () => {
    await api('/auth/login', 'POST', { userId: 'alice' }); const before = requests.length
    await page.goto(`${origin}/operations`, { waitUntil: 'networkidle' }); await page.getByRole('heading', { name: '运行与治理', exact: true }).waitFor()
    assert(await page.getByRole('button', { name: '保留与归档', exact: true }).count() === 0, '普通用户仍显示管理策略')
    assert(requests.length === before, '普通用户页面主动读取管理员策略')
    ordinaryPolicyStatus = (await context.request.get(`${origin}/api/operations/retention`)).status()
    ordinaryArchivesStatus = (await context.request.get(`${origin}/api/operations/retention/archives`)).status()
    assert(ordinaryPolicyStatus === 403 && ordinaryArchivesStatus === 403, '普通用户可访问管理策略或归档目录')
    await page.screenshot({ path: path.join(output, '03-ordinary-user.png'), fullPage: false })
  })
  await record('无浏览器运行时异常或意外HTTP失败', async () => { assert(pageErrors.length === 0 && failedRequests.length === 0, JSON.stringify({ pageErrors, failedRequests })) })
} catch (error) { results.push({ title: '定向浏览器运行', status: 'FAIL', message: error.message }) }
finally {
  // 本验收明确要求恢复0；即使中间断言失败也恢复默认永久保留，不删除验收数据。
  try { await api('/auth/login', 'POST', { userId: 'admin' }); if (initialPolicy) { await api('/operations/retention', 'PUT', zero); cleanupRestored = true } }
  catch (error) { results.push({ title: '恢复永久保留策略', status: 'FAIL', message: error.message }) }
  await fs.writeFile(path.join(output, 'results.json'), JSON.stringify({ timestamp: new Date().toISOString(), initialPolicy, savedPolicy, restoredPolicy, archiveResult, archiveMetadata, ordinaryPolicyStatus, ordinaryArchivesStatus, cleanupRestored, results, pageErrors, failedRequests, requests }, null, 2))
  await context.close()
}
console.log(JSON.stringify({ marker: 'RETENTION_BROWSER_VERIFICATION_FINISHED', passed: results.filter(item => item.status === 'PASS').length, failed: results.filter(item => item.status === 'FAIL').length, archiveMetadataCount: archiveMetadata?.length, cleanupRestored }, null, 2))
if (results.some(item => item.status === 'FAIL')) process.exitCode = 1
