#!/usr/bin/env node
/** 用浏览器History事件验证同一Vue组件中的资源query/type切换；仅复用本轮独占资源，不写业务数据。 */
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const output = path.join(root, 'evidence/gaps/browser')
const args = new Set(process.argv.slice(2))
if (!args.has('--run')) { console.log('BROWSER_ROUTE_SWITCH_READY: no browser or network operation executed.'); process.exit(0) }
assert(args.has('--service-ready'), '--run requires --service-ready')
const main = JSON.parse(fs.readFileSync(path.join(output, 'browser-result.json'), 'utf8'))
assert(main.exitCode === 0 && /^gap-browser-/.test(main.prefix), 'passing isolated main run prerequisite')
const first = main.created['route-first'], second = main.created['route-second'], workflow = main.created.runnable
assert(first?.id && second?.id && workflow?.id, 'owned route fixture IDs')
const base = 'http://127.0.0.1:15173', protectedSession = 'c2a7d1ed-0538-4aee-bbe5-8b067f2779ba'
const report = { command: 'node scripts/verification/gaps/browser_route_switch.mjs --run --service-ready', cwd: root, mainReport: `evidence/gaps/browser/browser-result-${main.prefix}.json`, startedAt: new Date().toISOString(), checks: [], errors: [], requests: [], source: crypto.createHash('sha256').update(fs.readFileSync(path.join(root, 'web/src/views/ResourcesView.vue'))).digest('hex') }
const require = createRequire(import.meta.url), { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
process.env.TMPDIR = path.join(output, 'tmp')
let context, page, exitCode = 1

/** 只触发标准History和popstate，不读写Vue内部状态；哨兵证明页面没有重新加载。 */
async function navigate(route) {
  await page.evaluate(route => { history.pushState({ ...history.state, current: route }, '', route); window.dispatchEvent(new PopStateEvent('popstate', { state: history.state })) }, route)
  await page.waitForURL(base + route)
  assert.equal(await page.evaluate(() => window.__gapBrowserRouteSentinel), main.prefix, 'navigation stays in same document')
}

/** 读取当前独占资源编辑器的名称，证明query变化定位精确目标。 */
async function editor(expected, name) {
  const dialog = page.getByRole('dialog')
  await dialog.waitFor()
  await page.waitForFunction(expected => document.querySelector('[role=dialog] .resource-form input[maxlength="160"]')?.value === expected, expected.name)
  assert.equal(await dialog.getByLabel(/^资源名称/).inputValue(), expected.name)
  report.checks.push({ name, status: 'PASS', resourceId: expected.id })
  const filename = `${main.prefix}-route-switch-${report.checks.length}.png`
  await page.screenshot({ path: path.join(output, filename), fullPage: false, mask: [page.locator('.credential-field input')] })
  report.checks.at(-1).screenshot = `evidence/gaps/browser/${filename}`
}

try {
  context = await chromium.launchPersistentContext(path.join(output, 'profile'), { executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, viewport: { width: 1600, height: 1100 }, env: { ...process.env, TMPDIR: path.join(output, 'tmp') } })
  page = context.pages()[0] || await context.newPage(); page.setDefaultTimeout(12000)
  page.on('pageerror', error => report.errors.push({ name: error.name, message: error.message.split('\n')[0] }))
  page.on('response', response => { const url = new URL(response.url()); if (url.origin === base && url.pathname.startsWith('/api/')) { report.requests.push({ method: response.request().method(), path: url.pathname, status: response.status() }); if (response.status() >= 400) report.errors.push({ name: 'HTTP', status: response.status(), path: url.pathname }) } })
  await page.route('**/api/**', route => { if (route.request().url().includes(protectedSession)) { report.errors.push({ name: 'ProtectedSessionAccess' }); return route.abort() } return route.continue() })
  await page.goto(base + `/resources/GRAPH?resource=${first.id}`, { waitUntil: 'domcontentloaded' })
  await editor(first, 'initial-deep-link')
  await page.evaluate(value => { window.__gapBrowserRouteSentinel = value }, main.prefix)
  await navigate(`/resources/GRAPH?resource=${second.id}`)
  await editor(second, 'same-document-query-switch')
  await navigate(`/resources/WORKFLOW?resource=${workflow.id}`)
  await editor(workflow, 'same-document-type-and-query-switch')
  await navigate(`/resources/GRAPH?resource=${workflow.id}`)
  await page.getByRole('alert').filter({ hasText: '指定资源与当前目录类型不匹配' }).waitFor()
  assert.equal(await page.getByRole('dialog').count(), 0); assert.equal(await page.locator('.route-resource-focus').count(), 0)
  report.checks.push({ name: 'wrong-type-no-fallback', status: 'PASS' })
  await navigate(`/resources/GRAPH?resource=${main.prefix}-missing`)
  await page.getByRole('alert').filter({ hasText: '指定资源不存在或当前身份无权访问' }).waitFor()
  assert.equal(await page.getByRole('dialog').count(), 0); assert.equal(await page.locator('.route-resource-focus').count(), 0)
  report.checks.push({ name: 'missing-id-no-fallback', status: 'PASS' })
  await navigate(`/resources/GRAPH?resource=${first.id}`)
  await editor(first, 'recover-valid-target-after-invalid-query')
  assert.equal(report.errors.length, 0, 'no HTTP/page/protected-session errors')
  assert(report.requests.every(item => item.method === 'GET'), 'read-only route verification')
  exitCode = 0
} catch (error) { report.failure = { message: error.message.split('\n')[0], stack: error.stack?.split('\n').find(line => line.includes('browser_route_switch.mjs:'))?.trim() } }
finally {
  report.exitCode = exitCode; report.endedAt = new Date().toISOString(); report.passed = report.checks.length
  fs.writeFileSync(path.join(output, 'browser-route-switch.json'), JSON.stringify(report, null, 2) + '\n')
  await context?.close()
  console.log(`BROWSER_ROUTE_SWITCH_${exitCode === 0 ? 'PASSED' : 'FAILED'} passed=${report.passed} exit=${exitCode}`)
}
process.exit(exitCode)
