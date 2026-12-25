#!/usr/bin/env node
/** 只读核对所有本轮浏览器报告的独占资源已清理，并汇总真实证据；不创建或修改业务记录。 */
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const args = new Set(process.argv.slice(2))
if (!args.has('--run')) { console.log('OPEN_BROWSER_INVENTORY_READY: no browser, request or business write executed.'); process.exit(0) }
if (!args.has('--service-ready')) throw new Error('--run requires --service-ready')
const output = path.join(root, 'evidence/open-platform/browser')
const runId = new Date().toISOString().replace(/[-:.TZ]/g, '')
const temp = path.join(output, `inventory-tmp-${runId}`)
fs.mkdirSync(temp, { recursive: true }); process.env.TMPDIR = temp
const reports = fs.readdirSync(output, { withFileTypes: true }).filter(item => item.isDirectory() && /^open-browser-/.test(item.name)).map(item => path.join(output, item.name, 'result.json')).filter(filename => fs.existsSync(filename)).sort().map(filename => ({ path: path.relative(root, filename), data: JSON.parse(fs.readFileSync(filename, 'utf8')) }))
const result = { command: 'node scripts/verification/open-platform/browser_inventory.mjs --run --service-ready', cwd: root, startedAt: new Date().toISOString(), assertions: 0, reports: [], checks: [], screenshots: [], errors: [] }
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
let browser, context, page, exitCode = 1
/** 只记录固定断言名称，不序列化API原文。 */
function check(condition, label) { if (!condition) throw new Error(label); result.assertions++; result.checks.push({ name: label, status: 'PASS' }) }
/** 管理员列表读取用于判断逻辑删除，避免以已删资源的403误判仍存活。 */
async function read(route) {
  const response = await context.request.get('http://127.0.0.1:15173/api' + route)
  check(response.status() === 200, `read-only inventory GET ${route} returns 200`)
  return response.json()
}
try {
  check(reports.length > 0 && reports.every(item => /^open-browser-/.test(item.data.prefix)), 'all inventory inputs belong to this browser verification prefix')
  browser = await chromium.launch({ executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, env: { ...process.env, TMPDIR: temp } })
  context = await browser.newContext(); page = await context.newPage(); page.setDefaultTimeout(15000)
  page.on('pageerror', error => result.errors.push({ kind: 'pageerror', name: error.name }))
  await page.route('**/api/**', route => route.request().url().includes('c2a7d1ed-0538-4aee-bbe5-8b067f2779ba') ? route.abort() : route.continue())
  await page.goto('http://127.0.0.1:15173/workbench', { waitUntil: 'domcontentloaded' })
  await page.getByLabel(/^选择模拟身份/).selectOption('admin'); await page.getByRole('button', { name: '进入工作空间', exact: true }).click(); await page.locator('.app-shell').waitFor()
  check((await read('/auth/me')).userId === 'admin', 'inventory uses real admin browser identity')
  const resources = await read('/resources?action=EDIT'), bundles = await read('/resource-bundles'), keys = await read('/api-keys')
  const resourceIds = new Set(resources.map(item => item.id)), bundleIds = new Set(bundles.map(item => item.id))
  const latestCases = new Map(), allScreenshots = new Set()
  const first = reports[0].data.frozenSources
  const current = Object.fromEntries(Object.keys(first).map(filename => [filename, crypto.createHash('sha256').update(fs.readFileSync(path.join(root, filename))).digest('hex')]))
  result.runtimeJarSha256 = current['runtime/app/newplatform-server-1.0.0.jar']; result.frozenSources = current
  result.frontendServerConfigSha256 = crypto.createHash('sha256').update(fs.readFileSync(path.join(root, 'web/vite.config.ts'))).digest('hex')
  for (const item of reports) {
    const data = item.data, ownResources = data.ownedResourceIds || Object.values(data.created || {}).filter(value => value && typeof value === 'object' && ['MODEL', 'AGENT', 'SKILL'].includes(value.type)).map(value => value.id)
    const ownBundles = [...new Set([...(data.ownedBundleIds || []), data.created?.bundle?.id, data.created?.secondBundle?.id].filter(Boolean))]
    const remainingResources = ownResources.filter(id => resourceIds.has(id)), remainingBundles = ownBundles.filter(id => bundleIds.has(id))
    const ownKeys = keys.filter(key => key.name === `${data.prefix}-key`).map(key => ({ id: key.id, status: key.status }))
    check(remainingResources.length === 0, `${data.prefix}: owned resources absent from admin EDIT catalog`)
    check(remainingBundles.length === 0, `${data.prefix}: owned bundles absent from admin catalog`)
    if (data.created?.key) check(ownKeys.some(key => key.id === data.created.key.id), `${data.prefix}: created Key tombstone remains visible`)
    check(ownKeys.every(key => key.status === 'REVOKED'), `${data.prefix}: all owned keys revoked with tombstones retained`)
    check(JSON.stringify(data.frozenSources) === JSON.stringify(current), `${data.prefix}: source and runtime JAR hashes still match`)
    if (data.frontendServerConfigSha256) check(data.frontendServerConfigSha256 === result.frontendServerConfigSha256, `${data.prefix}: recorded frontend proxy configuration matches current`)
    result.reports.push({ path: item.path, prefix: data.prefix, exitCode: data.exitCode, assertions: data.assertions, passed: data.passed, failed: data.failed, cleanupReported: data.cleanupComplete, inventoryVerifiedClean: true, ownedResourceIds: ownResources, ownedBundleIds: ownBundles, keys: ownKeys, pageErrors: data.errors.filter(error => error.kind === 'pageerror').length, unexpectedHttpErrors: data.errors.filter(error => error.kind === 'http').length, requests: data.requests.length, expectedHttpErrors: data.requests.filter(request => request.status >= 400 && request.expected).length, observerCoverage: data.observerCoverage || { pageApiResponses: true, mainDocumentResponses: false, fixtureContextApiResponses: false, nodeKeyResponses: true }, frontendServerConfigSha256: data.frontendServerConfigSha256 || null, failure: data.failure || null, reusedDefaultEvidence: data.reusedDefaultEvidence || null, reusedBundlesEvidence: data.reusedBundlesEvidence || null, reusedGrantsEvidence: data.reusedGrantsEvidence || null })
    for (const scenario of data.checks.filter(scenario => scenario.status === 'PASS')) latestCases.set(scenario.name, { name: scenario.name, report: item.path, screenshot: scenario.screenshot, assertions: scenario.assertions ?? null })
    for (const screenshot of data.screenshots || []) allScreenshots.add(screenshot)
  }
  result.passedCases = [...latestCases.values()]; result.passedCaseCount = latestCases.size
  result.recordedAssertionsAcrossRuns = reports.reduce((sum, item) => sum + item.data.assertions, 0)
  // 历史报告不补造遗漏的网络事件；统计仅代表各报告当时实际观察到的范围。
  result.networkTotals = { capturedRequests: result.reports.reduce((sum, item) => sum + item.requests, 0), pageErrors: result.reports.reduce((sum, item) => sum + item.pageErrors, 0), unexpectedHttpErrors: result.reports.reduce((sum, item) => sum + item.unexpectedHttpErrors, 0), expectedHttpErrors: result.reports.reduce((sum, item) => sum + item.expectedHttpErrors, 0), historicalDocumentObservationGap: result.reports.some(item => !item.observerCoverage.mainDocumentResponses) }
  result.screenshots = [...allScreenshots]
  check(result.errors.length === 0, 'read-only inventory has no browser page errors')
  exitCode = 0
} catch (error) { result.failure = { reason: String(error.message).split('\n')[0].slice(0, 220) } }
finally {
  await context?.close(); await browser?.close()
  result.exitCode = exitCode; result.endedAt = new Date().toISOString()
  fs.writeFileSync(path.join(output, `inventory-${runId}.json`), JSON.stringify(result, null, 2) + '\n')
  console.log(`OPEN_BROWSER_INVENTORY_${exitCode === 0 ? 'PASSED' : 'FAILED'} assertions=${result.assertions} cases=${result.passedCaseCount || 0} report=evidence/open-platform/browser/inventory-${runId}.json`)
}
process.exit(exitCode)
