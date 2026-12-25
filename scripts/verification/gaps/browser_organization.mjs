#!/usr/bin/env node
/** G13定向浏览器验收：只读对照既有身份列表，验证人员状态筛选和四角色说明。 */
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const output = path.join(root, 'evidence/gaps/browser'), args = new Set(process.argv.slice(2))
if (!args.has('--run')) { console.log('BROWSER_ORGANIZATION_READY: no browser, request or business write executed.'); process.exit(0) }
assert(args.has('--service-ready'), '--run requires --service-ready')
const runId = new Date().toISOString().replace(/[-:.TZ]/g, ''), base = 'http://127.0.0.1:15173'
const temp = path.join(output, `organization-tmp-${runId}`), profile = path.join(output, `organization-profile-${runId}`)
fs.mkdirSync(temp, { recursive: true }); process.env.TMPDIR = temp
const sourcePath = 'web/src/views/OrganizationView.vue', sourceHash = () => crypto.createHash('sha256').update(fs.readFileSync(path.join(root, sourcePath))).digest('hex')
const report = { command: 'node scripts/verification/gaps/browser_organization.mjs --run --service-ready', cwd: root, requirement: 'G13', runId, startedAt: new Date().toISOString(), source: { path: sourcePath, sha256: sourceHash() }, checks: [], requests: [], errors: [], blockedWrites: [] }
const roles = { ADMIN: '平台管理：治理与资产管理，不自动获得他人会话正文', BUILDER: '资源建设：维护获授权的资源，不自动获得分配权限', ALLOCATOR: '资源分配：仅能转授本人持有的资源操作', USER: '企业成员：使用已授权资源；使用不等于配置查看或编辑' }
const require = createRequire(import.meta.url), { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
let context, page, exitCode = 1

/** 仅读取接口返回的身份元数据，失败保留真实HTTP状态，不保存认证头或完整响应。 */
async function read(route) {
  const result = await page.evaluate(async route => { const response = await fetch('/api' + route, { credentials: 'same-origin' }); return { status: response.status, body: await response.json() } }, route)
  assert.equal(result.status, 200, `GET ${route}`); return result.body
}

/** 身份快照只包含筛选相关字段，用于确认本任务前后未改变用户映射。 */
function snapshot(people) {
  return crypto.createHash('sha256').update(JSON.stringify(people.map(person => ({ id: person.id, name: person.name, enabled: person.enabled, roles: [...person.roles].sort(), orgIds: [...person.orgIds].sort() })).sort((a, b) => a.id.localeCompare(b.id)))).digest('hex')
}

/** 每种筛选保留实际行标识、状态与可读截图；空集合以真实空态验证。 */
async function checkFilter(mode, people) {
  const expected = people.filter(person => mode === 'ALL' || person.enabled === (mode === 'ENABLED'))
  await page.getByLabel('人员状态筛选', { exact: true }).selectOption(mode)
  await page.waitForFunction(count => document.querySelectorAll('.main-panel tbody tr').length === count, expected.length)
  const actual = await page.locator('.main-panel tbody tr').evaluateAll(rows => rows.map(row => ({ id: row.querySelector('td:first-child small.table-sub')?.textContent?.trim(), status: row.querySelector('td:nth-child(4) .badge')?.textContent?.trim() })))
  assert.deepEqual(actual.map(person => person.id).sort(), expected.map(person => person.id).sort(), `${mode} exact identity set`)
  for (const person of expected) assert.equal(actual.find(row => row.id === person.id)?.status, person.enabled ? '有效' : '已停用', `${mode} row status`)
  assert.equal((await page.locator('.main-panel .count-badge').innerText()).trim(), `${expected.length} 位成员`, `${mode} count`)
  if (!expected.length) await page.getByText('当前组织暂无成员', { exact: true }).waitFor()
  const screenshot = `organization-${runId}-${mode.toLowerCase()}.png`
  await page.screenshot({ path: path.join(output, screenshot), fullPage: false })
  report.checks.push({ name: `member-status-${mode.toLowerCase()}`, status: 'PASS', expectedCount: expected.length, actualCount: actual.length, identityIds: actual.map(person => person.id), emptyState: !actual.length, screenshot: `evidence/gaps/browser/${screenshot}` })
  console.log(`PASS organization:${mode} count=${actual.length}`)
}

try {
  context = await chromium.launchPersistentContext(profile, { executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, viewport: { width: 1600, height: 1100 }, env: { ...process.env, TMPDIR: temp } })
  page = context.pages()[0] || await context.newPage(); page.setDefaultTimeout(12000)
  page.on('pageerror', error => report.errors.push({ name: error.name, message: error.message.split('\n')[0] }))
  page.on('response', response => {
    const url = new URL(response.url()); if (url.origin !== base || !url.pathname.startsWith('/api/')) return
    const item = { method: response.request().method(), path: url.pathname + url.search, status: response.status() }; report.requests.push(item)
    if (item.status >= 400 && !(item.path === '/api/auth/me' && item.status === 401)) report.errors.push({ name: 'HTTP', ...item })
  })
  page.on('requestfailed', request => report.errors.push({ name: 'RequestFailed', path: new URL(request.url()).pathname, message: request.failure()?.errorText }))
  await page.route('**/api/**', route => {
    const request = route.request(), url = new URL(request.url())
    if (url.href.includes('c2a7d1ed-0538-4aee-bbe5-8b067f2779ba')) { report.errors.push({ name: 'ProtectedSessionAccess' }); return route.abort() }
    // 登录只建立当前独立浏览器Cookie；所有业务写请求均阻止，避免误点身份维护或授权按钮。
    if (!['GET', 'HEAD'].includes(request.method()) && !(request.method() === 'POST' && url.pathname === '/api/auth/login')) { report.blockedWrites.push({ method: request.method(), path: url.pathname }); return route.abort() }
    return route.continue()
  })
  await page.goto(base + '/organization', { waitUntil: 'domcontentloaded' })
  await page.getByLabel(/^选择模拟身份/).selectOption('admin')
  await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await page.locator('.app-shell').waitFor(); await page.getByLabel('人员状态筛选', { exact: true }).waitFor()
  assert.equal((await read('/auth/me')).userId, 'admin')
  const people = await read('/identity/users'), organizations = await read('/identity/organizations')
  assert(Array.isArray(people) && people.every(person => typeof person.enabled === 'boolean'), 'existing identity list has explicit enabled state')
  const before = snapshot(people), organizationsBefore = crypto.createHash('sha256').update(JSON.stringify(organizations)).digest('hex')
  await page.getByRole('button', { name: '全部组织', exact: true }).click()
  const details = page.locator('details').filter({ has: page.locator('summary', { hasText: '平台角色说明与身份边界' }) })
  await details.locator('summary').click()
  assert.equal(await details.locator('p strong').count(), 4, 'exactly four platform roles explained')
  for (const [role, description] of Object.entries(roles)) assert.equal((await details.locator('p').filter({ has: page.locator('strong', { hasText: new RegExp(`^${role}$`) }) }).innerText()).replace(/\s+/g, ''), `${role}：${description}`.replace(/\s+/g, ''), `${role} boundary explanation`)
  assert((await details.innerText()).includes('真实身份、密码和成员状态由 IAM 管理；角色与具体资源操作权限分别生效。'), 'IAM and resource authorization boundaries')
  report.checks.push({ name: 'four-role-descriptions-and-iam-boundary', status: 'PASS', roles: Object.keys(roles) })
  for (const mode of ['ALL', 'ENABLED', 'DISABLED']) await checkFilter(mode, people)
  const usersAfter = await read('/identity/users'), organizationsAfter = await read('/identity/organizations')
  assert.equal(snapshot(usersAfter), before, 'identity mappings unchanged')
  assert.equal(crypto.createHash('sha256').update(JSON.stringify(organizationsAfter)).digest('hex'), organizationsBefore, 'organizations unchanged')
  assert.equal(sourceHash(), report.source.sha256, 'frozen source unchanged during verification')
  assert.equal(report.errors.length, 0, 'no unexpected HTTP/page/request errors'); assert.equal(report.blockedWrites.length, 0, 'no business writes attempted')
  report.identitySnapshotUnchanged = true; report.organizationSnapshotUnchanged = true; report.businessWriteRequests = 0; report.actor = 'admin'; exitCode = 0
} catch (error) {
  report.failure = { message: error.message.split('\n')[0], location: error.stack?.split('\n').find(line => line.includes('browser_organization.mjs:'))?.trim() }
  try { await page?.screenshot({ path: path.join(output, `organization-${runId}-FAIL.png`), fullPage: false }) } catch { /* 保留原始失败事实。 */ }
} finally {
  report.exitCode = exitCode; report.endedAt = new Date().toISOString(); report.passed = report.checks.length
  fs.writeFileSync(path.join(output, 'organization-result.json'), JSON.stringify(report, null, 2) + '\n')
  fs.writeFileSync(path.join(output, `organization-result-${runId}.json`), JSON.stringify(report, null, 2) + '\n')
  await context?.close()
  console.log(`BROWSER_ORGANIZATION_${exitCode === 0 ? 'PASSED' : 'FAILED'} passed=${report.passed} exit=${exitCode}`)
}
process.exit(exitCode)
