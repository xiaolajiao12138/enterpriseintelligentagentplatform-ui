// 使用真实登录组件、路由及合成 API，不连接业务后端、数据库或用户中心。
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import {homedir} from 'node:os'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = path.resolve(root, process.env.LOGIN_BROWSER_EVIDENCE_DIR || 'evidence/simulated-login-password-20261113/browser')
await fs.mkdir(output, {recursive: true})
const require = createRequire(path.join(root, 'web/package.json'))
const {createServer} = require('vite')
const vue = require('@vitejs/plugin-vue').default
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || path.join(homedir(), '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright'))
let server, browser, pendingLogin, receivedLogin
let mode = 'simulated', modeError = false
const errors = [], payloads = [], checks = []
const pass = name => {
    checks.push(name);
    console.log(`PASS ${name}`)
}

try {
    server = await createServer({
        root: path.join(root, 'web'), configFile: false, appType: 'spa',
        cacheDir: path.join(output, 'vite-cache'),
        server: {host: '127.0.0.1', port: 0},
        plugins: [vue(), {
            name: 'login-verification',
            resolveId: id => id === '/virtual:login-verification.js' ? '\0login-verification' : null,
            load(id) {
                if (id !== '\0login-verification') return null
                return `import '/src/style.css';import '/src/enterprise-ui.css';
import {createApp} from 'vue';import Login from '/src/views/LoginView.vue';import UiSelect from '/src/components/UiSelect.vue';
import {state} from '/src/lib/state';import {initializePreferences} from '/src/lib/preferences';
initializePreferences();window.__loginState=state;createApp(Login).component('UiSelect',UiSelect).mount('#app');`
            },
            configureServer(vite) {
                vite.middlewares.use('/__login__', (_request, response) => {
                    response.setHeader('content-type', 'text/html; charset=utf-8')
                    response.end('<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head><body><div id="app"></div><script type="module" src="/virtual:login-verification.js"></script></body></html>')
                })
            }
        }]
    })
    await server.listen()
    browser = await chromium.launch({
        executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
        headless: true
    })
    const page = await browser.newPage({viewport: {width: 1440, height: 900}, reducedMotion: 'reduce'})
    page.on('pageerror', error => errors.push(error.message))
    await page.route('**/api/**', async route => {
        const apiPath = new URL(route.request().url()).pathname
        if (apiPath === '/api/auth/mode') return route.fulfill({
            status: modeError ? 503 : 200, json: modeError
                ? {code: 'SERVICE_UNAVAILABLE', message: '暂时无法读取登录配置'} : {mode, users: []}
        })
        assert.equal('/api/auth/login', apiPath, '仅允许登录相关合成请求')
        payloads.push(route.request().postDataJSON())
        pendingLogin = route
        receivedLogin?.()
    })
    const origin = `http://127.0.0.1:${server.httpServer.address().port}/__login__/`
    await page.goto(origin, {waitUntil: 'networkidle'})
    const identifier = page.locator('.login-identifier'), password = page.getByLabel('登录密码', {exact: true})
    const submit = page.locator('.login-submit')
    assert.equal('password', await password.getAttribute('type'))
    assert.equal('current-password', await password.getAttribute('autocomplete'))
    assert.equal(true, await submit.isDisabled())
    await identifier.fill('fixture.user')
    assert.equal(true, await submit.isDisabled(), '只有用户名不能提交')
    await page.locator('form').evaluate(form => form.dispatchEvent(new Event('submit', {
        bubbles: true,
        cancelable: true
    })))
    assert.equal(0, payloads.length)
    pass('password-required-and-masked')

    for (const [name, width, height, theme] of [['desktop', 1440, 900, 'light'], ['desktop-dark', 1440, 900, 'dark'], ['narrow', 375, 812, 'light'], ['landscape-dark', 812, 375, 'dark']]) {
        await page.setViewportSize({width, height})
        await page.emulateMedia({colorScheme: theme})
        await page.waitForFunction(value => document.documentElement.dataset.theme === value, theme)
        assert.equal(false, await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), `${name}没有横向溢出`)
        assert.ok((await password.boundingBox()).width > 200)
        await page.screenshot({path: path.join(output, `${name}.png`), fullPage: true})
    }
    pass('desktop-narrow-landscape-light-dark-layout')
    await page.setViewportSize({width: 1440, height: 900})
    await password.fill('typed-password ')
    const firstRequest = new Promise(resolve => {
        receivedLogin = resolve
    })
    await password.press('Enter')
    await firstRequest
    assert.deepEqual({userName: 'fixture.user', password: 'typed-password '}, payloads[0], '密码原样提交且不在前端推算')
    assert.equal(true, await submit.isDisabled())
    assert.equal(true, await identifier.isDisabled())
    assert.equal(true, await password.isDisabled())
    assert.equal(true, await page.getByRole('combobox', {name: '登录标识类型'}).isDisabled())
    assert.match(await submit.innerText(), /登录中/)
    pass('keyboard-submit-and-busy-controls')
    await pendingLogin.fulfill({status: 401, json: {code: 'INVALID_CREDENTIALS', message: '用户名或密码错误'}})
    await page.locator('#login-error').waitFor()
    assert.equal('用户名或密码错误', await page.locator('#login-error').innerText())
    assert.equal('login-error', await password.getAttribute('aria-describedby'))
    assert.equal('fixture.user', await identifier.inputValue())
    assert.equal(null, await page.evaluate(() => window.__loginState.actor))
    await page.screenshot({path: path.join(output, 'password-error.png'), fullPage: true})
    pass('wrong-password-inline-error-and-retry')

    await page.getByRole('combobox', {name: '登录标识类型'}).click()
    await page.getByRole('option', {name: '用户 ID', exact: true}).click()
    await identifier.fill('fixture-user-id')
    await password.fill('fixture.useragent')
    const secondRequest = new Promise(resolve => {
        receivedLogin = resolve
    })
    await submit.click()
    await secondRequest
    assert.deepEqual({userId: 'fixture-user-id', password: 'fixture.useragent'}, payloads[1])
    await pendingLogin.fulfill({status: 200, json: {userId: 'fixture-user-id', displayName: '合成用户'}})
    await page.waitForFunction(() => window.__loginState.actor?.userId === 'fixture-user-id')
    assert.equal('', await password.inputValue(), '成功后清空密码')
    assert.equal(0, await page.locator('#login-error').count())
    pass('user-id-payload-and-success-clears-password')

    mode = 'disabled'
    await page.reload({waitUntil: 'networkidle'})
    assert.equal(0, await page.locator('form').count())
    assert.equal(0, await page.locator('.login-page').count(), '停用后不挂载原登录页')
    assert.equal(true, await page.getByRole('heading', {name: '请从业务系统进入'}).isVisible())
    await page.setViewportSize({width: 375, height: 812})
    assert.equal(false, await page.evaluate(() => document.documentElement.scrollWidth > innerWidth))
    await page.screenshot({path: path.join(output, 'business-entry-narrow.png'), fullPage: true})
    pass('disabled-mode-shows-business-entry-without-login-page')
    modeError = true
    await page.reload({waitUntil: 'networkidle'})
    assert.equal(true, await page.getByText('暂时无法读取登录配置').isVisible())
    modeError = false;
    mode = 'simulated'
    await page.getByRole('button', {name: '重试', exact: true}).click()
    await password.waitFor()
    assert.equal(true, await submit.isDisabled())
    assert.deepEqual([], errors)
    pass('configuration-error-retry')

    const local = await browser.newPage({viewport: {width: 1440, height: 900}, reducedMotion: 'reduce'})
    local.on('pageerror', error => errors.push(error.message))
    const localBase = new URL(origin).origin
    const admin = {
        userId: 'star',
        displayName: '合成管理员',
        orgIds: [],
        roles: [],
        capabilities: [],
        roleNames: {},
        platformAdmin: true
    }
    const member = {...admin, userId: 'fixture-user-liyu', displayName: '合成成员', platformAdmin: false}
    await local.context().addCookies([{name: 'NP_SESSION', value: 'fixture-star', url: localBase}])
    let localRequests = 0
    await local.route('**/api/**', async route => {
        const request = route.request()
        const pathname = new URL(request.url()).pathname
        if (pathname === '/api/auth/me') {
            const cookie = (await request.allHeaders()).cookie || ''
            if (cookie.includes('NP_SESSION=fixture-liyu')) return route.fulfill({json: member})
            if (cookie.includes('NP_SESSION=fixture-star')) return route.fulfill({json: admin})
            return route.fulfill({status: 401, json: {message: '请先登录'}})
        }
        if (pathname === '/api/auth/maintenance-login') {
            assert.equal('POST', request.method())
            const submitted = request.postDataJSON()
            assert.deepEqual({userName: 'v_liyu', password: submitted.password}, submitted)
            localRequests++
            if (submitted.password !== 'fixture-password')
                return route.fulfill({status: 401, json: {code: 'INVALID_CREDENTIALS', message: '应急口令错误'}})
            return route.fulfill({
                json: member,
                headers: {'Set-Cookie': 'NP_SESSION=fixture-liyu; Path=/; HttpOnly; SameSite=Lax'}
            })
        }
        if (pathname === '/api/navigation') return route.fulfill({json: {catalog: [], menuIds: []}})
        return route.fulfill({json: {items: [], page: 1, pageSize: 13, total: 0}})
    })
    await local.goto(localBase + '/maintenance/login?userName=v_liyu')
    await local.getByRole('heading', {name: '应急登录'}).waitFor({timeout: 10000})
    await local.getByText('登录账号 v_liyu', {exact: true}).waitFor()
    await local.setViewportSize({width: 390, height: 844})
    assert.equal(false, await local.evaluate(() => document.documentElement.scrollWidth > innerWidth))
    await local.screenshot({path: path.join(output, 'maintenance-http-narrow.png'), fullPage: true})
    const localPassword = local.getByLabel('应急口令', {exact: true})
    await localPassword.fill('fixture-wrong')
    await localPassword.press('Enter')
    await local.locator('#login-error').getByText('应急口令错误').waitFor()
    await localPassword.fill('fixture-password')
    await localPassword.press('Enter')
    await local.waitForURL(localBase + '/workbench')
    await local.reload()
    await local.getByRole('heading', {name: /合成成员/}).waitFor()
    assert.equal(2, localRequests)
    assert.deepEqual([], errors)
    pass('loopback-http-maintenance-link-selects-account-with-existing-session')
    await fs.writeFile(path.join(output, 'result.json'), JSON.stringify({
        checks,
        browserErrors: errors,
        requests: payloads.length,
        backend: 'SYNTHETIC'
    }, null, 2))
    console.log(`SIMULATED_LOGIN_BROWSER_PASSED checks=${checks.length} screenshots=7 backend=SYNTHETIC`)
} finally {
    await browser?.close()
    await server?.close()
}
