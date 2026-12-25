// 使用独立浏览器上下文验收内网资源目录与多选交互，不保存业务内容或修改既有资源。
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'

const root = path.resolve(import.meta.dirname, '../..')
const output = path.join(root, 'evidence/resources-performance')
const base = 'http://10.2.26.80:15173'
process.env.TMPDIR = path.join(root, 'runtime/tmp')
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const report = { checks: [], errors: [], mutationPaths: [] }
const browser = await chromium.launch({ executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } })
const page = await context.newPage()
page.setDefaultTimeout(20000)
page.on('pageerror', error => report.errors.push(error.message))
page.on('request', request => {
  const url = new URL(request.url())
  if (url.pathname.startsWith('/api/') && !['GET', 'HEAD', 'OPTIONS'].includes(request.method())) report.mutationPaths.push(url.pathname)
})
// 证据只包含断言标签、耗时和数量，不记录资源配置及会话正文。
function check(name, value) { assert.ok(value, name); report.checks.push(name) }

try {
  await page.goto(`${base}/workbench`, { waitUntil: 'domcontentloaded' })
  await page.getByLabel(/^选择模拟身份/).selectOption('admin')
  await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await page.locator('.app-shell').waitFor()
  check('LAN login succeeds', await page.locator('.app-shell').isVisible())
  await page.goto(`${base}/resource-bundles`, { waitUntil: 'networkidle' })
  await page.getByRole('button', { name: '新建资源包', exact: true }).click()
  const dialog = page.getByRole('dialog', { name: '新建资源包', exact: true })
  await dialog.locator('.resource-choice').first().waitFor()
  const count = await dialog.locator('.resource-choice').count()
  check('Assignable resource picker populated', count >= 2)
  await dialog.locator('.resource-choice input').nth(0).check()
  await dialog.locator('.resource-choice input').nth(1).check()
  check('Multiple resources can be selected', await dialog.locator('.selected-resource').count() === 2)
  await dialog.locator('.selected-resource').first().click()
  check('Selected resource can be removed', await dialog.locator('.selected-resource').count() === 1)
  await dialog.getByPlaceholder('搜索名称或资源 ID').fill('no-match-' + Date.now())
  check('Resource search filters the picker', await dialog.locator('.resource-choice').count() === 0)
  await dialog.getByPlaceholder('搜索名称或资源 ID').fill('')
  check('Clearing search restores the picker', await dialog.locator('.resource-choice').count() === count)
  await page.screenshot({ path: path.join(output, 'resource-picker-after.png') })
  await dialog.getByRole('button', { name: '取消', exact: true }).click()
  check('Closing unsaved picker leaves no dialog', await page.getByRole('dialog').count() === 0)
  await page.goto(`${base}/organization`, { waitUntil: 'networkidle' })
  await page.getByRole('button', { name: '分配单个资源', exact: true }).click()
  const grantDialog = page.getByRole('dialog', { name: '分配企业资源', exact: true })
  await grantDialog.waitFor()
  check('Single resource assignment directory populated', await grantDialog.locator('select').first().locator('option').count() > 1)
  await grantDialog.getByRole('button', { name: '取消', exact: true }).click()
  report.browserRequest = await page.evaluate(async () => {
    const start = performance.now()
    const response = await fetch('/api/resources?action=ASSIGN')
    const values = await response.json()
    return { durationMs: Math.round((performance.now() - start) * 100) / 100, status: response.status, resourceCount: values.length }
  })
  check('Browser same-origin ASSIGN succeeds', report.browserRequest.status === 200 && report.browserRequest.resourceCount === count)
  check('No business modifications during browser checks', report.mutationPaths.every(item => item === '/api/auth/login'))
  check('No browser runtime exceptions', report.errors.length === 0)
  report.status = 'PASS'
  console.log(`RESOURCE_BROWSER_PASSED checks=${report.checks.length} durationMs=${report.browserRequest.durationMs}`)
} catch (error) {
  report.status = 'FAIL'; report.failure = error.message; process.exitCode = 1
  await page.screenshot({ path: path.join(output, 'browser-failure.png') }).catch(() => {})
  console.error(error.message)
} finally {
  await context.request.post(`${base}/api/auth/logout`).catch(() => {})
  fs.writeFileSync(path.join(output, 'browser-result.json'), JSON.stringify(report, null, 2) + '\n')
  await browser.close()
}
