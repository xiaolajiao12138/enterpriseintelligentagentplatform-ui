import fs from 'node:fs/promises'
import path from 'node:path'
import assert from 'node:assert/strict'
import { chromium } from '/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright/index.mjs'

const runtime = process.argv[2]
const evidence = process.argv[3]
const settings = JSON.parse(await fs.readFile(path.join(runtime, 'settings.json'), 'utf8'))
const fixtures = JSON.parse(await fs.readFile(path.join(runtime, 'fixtures.json'), 'utf8'))
const base = fixtures.frontendUrl
const provider = `http://127.0.0.1:${settings.providerPort}`
const plan = { resourceType: 'TOOL', steps: [{ stepKey: 'main', operationKind: 'CREATE_RESOURCE', resourceType: 'TOOL', dependsOn: [], payload: {
  name: '浏览器合成工具', config: { kind: 'HTTP', readOnly: true, url: `${provider}/query`, method: 'GET', inputSchema: { type: 'object' }, outputSchema: { type: 'object' }, timeoutSeconds: 10 },
} }], missing: [], sources: { purpose: '本轮合成浏览器夹具' } }
await fetch(`${provider}/control`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ mode: 'plan', plan }) })
const browser = await chromium.launch({ executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const context = await browser.newContext({ viewport: { width: 1440, height: 1100 } })
const page = await context.newPage()
const errors = []
const requests = []
page.on('pageerror', error => errors.push(error.message))
page.on('response', response => { if (response.url().startsWith(base + '/api/')) requests.push({ path: new URL(response.url()).pathname, status: response.status(), method: response.request().method() }) })
let result
try {
  const login = await context.request.post(`${base}/api/auth/login`, { data: { userId: 'admin' } })
  assert.equal(login.status(), 200)
  await page.goto(`${base}/workbench?model=${fixtures.modelId}&create=TOOL`)
  await page.getByLabel('任务输入').waitFor()
  await page.getByLabel('任务输入').fill('请创建合成HTTP只读工具；名称先用浏览器合成工具')
  await page.getByLabel('任务输入').press('Enter')
  const panel = page.locator('.creation-panel')
  await panel.getByRole('button', { name: '明确确认：保存草稿／未启用计划', exact: true }).waitFor({ timeout: 45000 })
  await page.screenshot({ path: path.join(evidence, 'browser-01-preview.png'), fullPage: true })
  const confirmation = panel.getByRole('button', { name: '明确确认：保存草稿／未启用计划', exact: true })
  await panel.getByLabel('名称', { exact: true }).fill('浏览器编辑后草稿')
  assert.equal(await confirmation.isDisabled(), true)
  await panel.getByRole('button', { name: '更新预览', exact: true }).click()
  await page.waitForFunction(() => document.querySelector('.creation-panel')?.textContent?.includes('修订 2'))
  await confirmation.waitFor({ state: 'visible' })
  await confirmation.click()
  await page.waitForFunction(() => document.querySelector('.creation-panel')?.textContent?.includes('SUCCEEDED'), { timeout: 30000 })
  await page.screenshot({ path: path.join(evidence, 'browser-02-saved.png'), fullPage: true })
  const savedText = await panel.innerText()
  assert.match(savedText, /DRAFT|草稿/)
  const currentUrl = page.url()
  await page.reload()
  await page.waitForFunction(() => document.querySelector('.creation-panel')?.textContent?.includes('SUCCEEDED'))
  assert.equal(await page.getByRole('button', { name: '明确确认：保存草稿／未启用计划', exact: true }).count(), 0)
  await page.screenshot({ path: path.join(evidence, 'browser-03-refreshed.png'), fullPage: true })
  const resourceResponse = await context.request.get(`${base}/api/resources?type=TOOL&action=VIEW`)
  const resources = await resourceResponse.json()
  const saved = resources.find(resource => resource.name === '浏览器编辑后草稿')
  assert.ok(saved)
  assert.equal(saved.status, 'DRAFT')
  assert.equal(saved.publishedVersion, 0)
  assert.deepEqual(errors, [])
  result = { status: 'PASS', route: currentUrl, realBrowser: true, realHttp: true, mockRoutes: false, defaultCreationMode: true, a2uiPreview: true,
    editedName: saved.name, dirtyConfirmDisabled: true, previewRevision: 2, targetId: saved.id, actualStatus: saved.status, publishedVersion: saved.publishedVersion,
    refreshReceiptPreserved: true, terminalHasNoConfirmButton: true, pageErrors: errors, requests }
} catch (error) {
  await page.screenshot({ path: path.join(evidence, 'browser-failure.png'), fullPage: true }).catch(() => {})
  await fs.writeFile(path.join(evidence, 'browser-failure.html'), await page.content())
  result = { status: 'FAIL', error: error.stack, pageErrors: errors, requests, url: page.url() }
  process.exitCode = 1
} finally {
  await fs.writeFile(path.join(evidence, 'browser-results.json'), JSON.stringify(result, null, 2))
  await context.close()
  await browser.close()
}
console.log(JSON.stringify(result))
