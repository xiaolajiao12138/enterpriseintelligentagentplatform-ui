// 内网访问定向验收：真实浏览器登录、同源代理、HTTP兼容性和未保存画布操作。
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'

const root = path.resolve(import.meta.dirname, '../..')
const base = new URL(process.argv[2] || 'http://10.2.26.80:15173').origin
const output = path.join(root, 'evidence/lan-access')
fs.mkdirSync(output, { recursive: true })
process.env.TMPDIR = path.join(root, 'runtime/tmp')
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const report = { base, startedAt: new Date().toISOString(), checks: [], errors: [], mutationPaths: [] }
const browser = await chromium.launch({ executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true })
const context = await browser.newContext({ viewport: { width: 1440, height: 1000 } })
const page = await context.newPage()
page.setDefaultTimeout(15000)
page.on('pageerror', error => report.errors.push(error.message))
page.on('request', request => {
  const url = new URL(request.url())
  if (url.pathname.startsWith('/api/') && !['GET', 'HEAD', 'OPTIONS'].includes(request.method())) report.mutationPaths.push(url.pathname)
})
// 验收不保存Cookie、接口正文或历史消息，只记录成功条件。
function check(name, condition) { assert.ok(condition, name); report.checks.push(name) }

try {
  const documentResponse = await page.goto(`${base}/workbench`, { waitUntil: 'domcontentloaded' })
  check('LAN document HTTP 200', documentResponse.status() === 200)
  await page.getByLabel(/^选择模拟身份/).selectOption('admin')
  await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
  await page.locator('.app-shell').waitFor()
  await page.locator('.chat-workspace').waitFor()
  const health = await context.request.get(`${base}/api/health`)
  check('LAN same-origin API and database healthy', health.ok() && (await health.json()).schema === 'newplatform')
  check('LAN authentication cookie accepted', (await context.request.get(`${base}/api/auth/me`)).ok())
  await page.reload({ waitUntil: 'domcontentloaded' })
  await page.locator('.chat-workspace').waitFor()
  check('LAN refresh retains login', await page.locator('.app-shell').isVisible())

  const ids = await page.evaluate(async () => {
    const api = await import('/src/lib/api.ts')
    const values = Array.from({ length: 128 }, () => api.clientUuid())
    return { secure: isSecureContext, nativeUuid: typeof crypto.randomUUID, unique: new Set(values).size, valid: values.every(value => /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(value)) }
  })
  check('HTTP UUID fallback produces distinct valid UUID v4', !ids.secure && ids.nativeUuid === 'undefined' && ids.unique === 128 && ids.valid)
  report.uuid = ids

  // 使用无敏感信息的临时控件验证真实复制/粘贴，结束后移除，不写入业务数据。
  await page.evaluate(async () => {
    const api = await import('/src/lib/api.ts')
    const button = document.createElement('button'); button.id = 'lan-copy-probe'; button.textContent = 'LAN复制验证'
    const input = document.createElement('textarea'); input.id = 'lan-paste-probe'
    button.style.cssText = 'position:fixed;top:10px;right:10px;z-index:2147483647;padding:10px;background:white'
    input.style.cssText = 'position:fixed;top:60px;right:10px;z-index:2147483647'
    button.onclick = async () => { try { await api.writeClipboard('内网复制验证\nLAN copy check'); button.dataset.result = 'PASS' } catch { button.dataset.result = 'FAIL' } }
    document.body.append(button, input)
  })
  await page.locator('#lan-copy-probe').click()
  await page.waitForFunction(() => document.querySelector('#lan-copy-probe')?.dataset.result)
  check('HTTP clipboard fallback completes after a user click', await page.locator('#lan-copy-probe').getAttribute('data-result') === 'PASS')
  await page.locator('#lan-paste-probe').focus()
  await page.keyboard.press(process.platform === 'darwin' ? 'Meta+V' : 'Control+V')
  check('HTTP clipboard contains copied text', await page.locator('#lan-paste-probe').inputValue() === '内网复制验证\nLAN copy check')
  check('Temporary copy node removed', await page.locator('textarea[style*="-9999px"]').count() === 0)
  await page.evaluate(() => { document.querySelector('#lan-copy-probe').remove(); document.querySelector('#lan-paste-probe').remove() })
  await page.screenshot({ path: path.join(output, 'workbench-lan.png') })

  await page.goto(`${base}/workflows`, { waitUntil: 'domcontentloaded' })
  await page.locator('.workflow-shell').waitFor()
  const nodesBefore = await page.locator('.workflow-node').count()
  await page.locator('.node-palette').getByRole('button', { name: '结束', exact: true }).click()
  await page.waitForFunction(count => document.querySelectorAll('.workflow-node').length === count + 1, nodesBefore)
  check('HTTP workflow node creation works', await page.locator('.workflow-node').count() === nodesBefore + 1)
  await page.getByRole('button', { name: '撤销画布修改', exact: true }).click()
  await page.waitForFunction(count => document.querySelectorAll('.workflow-node').length === count, nodesBefore)
  check('Verification canvas edit undone without saving', await page.locator('.workflow-node').count() === nodesBefore)
  check('No business mutations during validation', report.mutationPaths.every(item => item === '/api/auth/login'))

  const localPage = await context.newPage()
  await localPage.goto('http://127.0.0.1:15173/workbench', { waitUntil: 'domcontentloaded' })
  const native = await localPage.evaluate(async () => { const api = await import('/src/lib/api.ts'); return { secure: isSecureContext, available: typeof crypto.randomUUID === 'function', id: api.clientUuid() } })
  check('Localhost native UUID path still works', native.secure && native.available && /^[0-9a-f-]{36}$/.test(native.id))
  check('No browser runtime exceptions', report.errors.length === 0)
  report.status = 'PASS'
  console.log(`LAN_BROWSER_PASSED checks=${report.checks.length}`)
} catch (error) {
  report.status = 'FAIL'; report.failure = error.message; process.exitCode = 1
  await page.screenshot({ path: path.join(output, 'failure.png') }).catch(() => {})
  console.error(error.message)
} finally {
  // 注销仅本次新建的验证登录态。
  await context.request.post(`${base}/api/auth/logout`).catch(() => {})
  report.endedAt = new Date().toISOString()
  fs.writeFileSync(path.join(output, 'browser-result.json'), JSON.stringify(report, null, 2) + '\n')
  await browser.close()
}
