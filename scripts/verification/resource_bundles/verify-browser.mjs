import {createHash} from 'node:crypto'
import fs from 'node:fs/promises'
import http from 'node:http'
import path from 'node:path'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const dist = path.join(root, 'web/dist')
const output = path.resolve(root, process.env.BUNDLE_BROWSER_EVIDENCE_DIR || 'evidence/resource-bundles-20261105/browser')
const sourceFiles = [
    'web/src/App.vue', 'web/src/main.ts', 'web/src/router.ts', 'web/src/style.css',
    'web/src/views/ResourceBundlesView.vue', 'web/src/components/ResourceBinding.vue',
    'web/src/components/PersonPicker.vue', 'web/src/components/OrganizationPicker.vue',
    'web/src/lib/api.ts', 'web/src/lib/state.ts', 'web/src/lib/navigation.ts',
]
await fs.mkdir(output, {recursive: true})
const sourceHashes = Object.fromEntries(await Promise.all(sourceFiles.map(async file => [
    file, createHash('sha256').update(await fs.readFile(path.join(root, file))).digest('hex'),
])))
const require = createRequire(import.meta.url)
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || 'playwright')

const active = {
    id: 'resource-active', type: 'AGENT', name: '有效智能体', description: '可分配功能资源',
    ownerOrgId: 'org-fixture', status: 'PUBLISHED', publishedVersion: 1, recordVersion: 1,
    config: {}, bindings: [], explicitBindings: [], actions: ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN'],
}
const noAssign = {...active, id: 'resource-no-assign', name: '无分配权限资源', actions: ['USE', 'VIEW']}
const resourceMap = new Map([active, noAssign].map(item => [item.id, item]))
const deletedId = 'resource-deleted-legacy'
const bundles = [
    {
        id: 'bundle-mixed', name: '混合历史包', description: '包含有效与已清理成员', recordVersion: 3,
        resourceIds: [active.id, deletedId], unavailableResourceIds: [deletedId],
        cleanedResources: [{id: deletedId, name: '历史合同助手', type: 'AGENT'}], menuIds: [],
    },
    {
        id: 'bundle-unlisted-valid',
        name: '未确认删除包',
        description: '',
        recordVersion: 1,
        resourceIds: [active.id, 'resource-not-returned'],
        unavailableResourceIds: [],
        cleanedResources: [],
        menuIds: [],
    },
    {
        id: 'bundle-no-assign', name: '无分配动作包', description: '', recordVersion: 1,
        resourceIds: [noAssign.id], unavailableResourceIds: [], cleanedResources: [], menuIds: [],
    },
    {
        id: 'bundle-menu-only', name: '历史成员菜单包', description: '', recordVersion: 1,
        resourceIds: [deletedId], unavailableResourceIds: [deletedId],
        cleanedResources: [{id: deletedId, name: '历史合同助手', type: 'AGENT'}], menuIds: ['menu-home'],
    },
    {
        id: 'bundle-empty', name: '已无有效内容包', description: '', recordVersion: 1,
        resourceIds: [deletedId], unavailableResourceIds: [deletedId],
        cleanedResources: [{id: deletedId, name: '历史合同助手', type: 'AGENT'}], menuIds: [],
    },
]
const menuCatalog = [{
    id: 'menu-home',
    to: '/workbench',
    label: '工作台',
    icon: 'Home',
    groupId: 'fixture',
    groupLabel: '平台'
}]
const requests = [], writes = [], unmatched = [], external = [], browserErrors = [], applicationErrors = [],
    checks = [], failures = [],
    exceptions = []
let actor = adminActor(), server, browser, page, origin

function adminActor() {
    return {
        userId: 'fixture-admin',
        displayName: '合成管理员',
        orgIds: ['org-fixture'],
        roles: ['ADMIN'],
        platformAdmin: true,
        capabilities: []
    }
}

function allocatorActor() {
    return {
        userId: 'fixture-allocator',
        displayName: '合成分配员',
        orgIds: ['org-fixture'],
        roles: [],
        platformAdmin: false,
        capabilities: ['AUTHORIZATION_ASSIGN']
    }
}

function pageResult(items, pageNumber = 1, pageSize = 20, total = items.length) {
    return {items, page: pageNumber, pageSize, total, totalPages: Math.max(1, Math.ceil(total / pageSize))}
}

function json(res, value, status = 200) {
    res.statusCode = status
    res.setHeader('Content-Type', 'application/json; charset=utf-8')
    res.end(value === undefined ? '' : JSON.stringify(value))
}

async function requestBody(req) {
    const chunks = []
    for await (const chunk of req) chunks.push(chunk)
    const raw = Buffer.concat(chunks).toString()
    try {
        return raw ? JSON.parse(raw) : {}
    } catch {
        return {raw}
    }
}

async function api(req, res, url) {
    const method = req.method || 'GET', pathname = url.pathname.slice(4)
    const body = method === 'GET' || method === 'HEAD' ? {} : await requestBody(req)
    const record = {method, path: pathname, query: Object.fromEntries(url.searchParams)}
    requests.push(record)
    if (method !== 'GET' && method !== 'HEAD') writes.push({...record, body})
    if (method === 'GET' && pathname === '/auth/me') return json(res, actor)
    if (method === 'GET' && pathname === '/navigation') return json(res, {
        catalog: menuCatalog,
        menuIds: menuCatalog.map(item => item.id)
    })
    if (method === 'GET' && pathname === '/resource-bundles') {
        const query = url.searchParams.get('q') || ''
        const selected = bundles.filter(item => !query || [item.id, item.name, item.description].some(value => value.includes(query)))
        return json(res, url.searchParams.has('page') || url.searchParams.has('pageSize')
            ? pageResult(selected, Number(url.searchParams.get('page') || 1), Number(url.searchParams.get('pageSize') || 20))
            : selected)
    }
    if (method === 'GET' && pathname === '/resource-bundle-grants') {
        return json(res, pageResult([], Number(url.searchParams.get('page') || 1), Number(url.searchParams.get('pageSize') || 20)))
    }
    if (method === 'GET' && pathname === '/resources') {
        const ids = (url.searchParams.get('ids') || '').split(',').filter(Boolean)
        return json(res, ids.map(id => resourceMap.get(id)).filter(Boolean))
    }
    if (method === 'GET' && pathname === '/roles') return json(res, [])
    if (method === 'GET' && pathname === '/identity/users/lookup') {
        const ids = (url.searchParams.get('ids') || '').split(',')
        return json(res, ids.includes('fixture-member') ? [{
            id: 'fixture-member',
            name: '合成成员',
            userName: 'fixture.member',
            enabled: true
        }] : [])
    }
    if (method === 'GET' && pathname === '/identity/organizations') return json(res, pageResult([]))
    if (method === 'GET' && pathname === '/identity/users') {
        return json(res, pageResult([{
            id: 'fixture-member',
            name: '合成成员',
            userName: 'fixture.member',
            workNo: 'F001',
            orgIds: ['org-fixture'],
            enabled: true
        }], Number(url.searchParams.get('page') || 1), Number(url.searchParams.get('pageSize') || 8)))
    }
    if (method === 'GET' && pathname === '/identity/organizations/lookup') return json(res, [])
    if (method === 'POST' && pathname === '/resource-bundle-grants') return json(res, {...body, id: 'fixture-grant'})
    if (method === 'POST' && pathname === '/resource-bundle-grants/batch') return json(res, {
        items: [],
        count: (body.subjectIds || []).length
    })
    if (method === 'PUT' && pathname === '/resource-bundles/bundle-mixed') return json(res, {...bundles[0], ...body})
    unmatched.push({method, path: pathname, body})
    return json(res, {code: 'FIXTURE_NOT_FOUND', message: `Unmatched fixture: ${method} ${pathname}`}, 404)
}

function recordCheck(name, result, detail = '') {
    const item = {name, result: result ? 'PASS' : 'FAIL', ...(detail ? {detail} : {})}
    checks.push(item)
    if (!result) failures.push(item)
    console.log(`${result ? 'PASS' : 'FAIL'} ${name}${detail ? `: ${detail}` : ''}`)
}

async function scenario(name, action) {
    try {
        await action()
    } catch (error) {
        const detail = error?.stack || String(error)
        const item = {name, result: 'EXCEPTION', detail}
        failures.push(item)
        exceptions.push(item)
        console.error(`EXCEPTION ${name}: ${error?.message || error}`)
    }
}

async function selectBundle(name) {
    await page.getByRole('button', {name: new RegExp(name)}).click()
    await page.getByRole('heading', {name, exact: true}).waitFor()
    await page.locator('.bundle-resource-list').first().waitFor().catch(() => {
    })
}

async function start(actorForPage = adminActor()) {
    actor = actorForPage
    await page.goto(`${origin}/resource-bundles`, {waitUntil: 'networkidle'})
    await page.getByRole('heading', {name: '资源包与分配'}).waitFor()
    await page.getByRole('heading', {name: '混合历史包', exact: true}).waitFor()
}

async function writeReport(result) {
    await fs.writeFile(path.join(output, 'report.json'), JSON.stringify({
        result,
        checks,
        failures,
        exceptions,
        requests,
        writes,
        unmatched,
        external,
        browserErrors,
        applicationErrors,
        sourceHashes,
    }, null, 2) + '\n')
}

try {
    await fs.access(path.join(dist, 'index.html'))
    server = http.createServer(async (req, res) => {
        const url = new URL(req.url || '/', 'http://127.0.0.1')
        if (url.pathname.startsWith('/api/')) return api(req, res, url)
        let decoded
        try {
            decoded = decodeURIComponent(url.pathname)
        } catch {
            res.statusCode = 400;
            res.end('bad path');
            return
        }
        const candidate = path.resolve(dist, `.${decoded}`)
        const target = candidate.startsWith(`${dist}${path.sep}`) ? candidate : path.join(dist, 'index.html')
        const stat = await fs.stat(target).catch(() => undefined)
        const file = stat?.isFile() ? target : path.join(dist, 'index.html')
        try {
            const data = await fs.readFile(file)
            res.setHeader('Content-Type', file.endsWith('.js') ? 'text/javascript' : file.endsWith('.css') ? 'text/css' : file.endsWith('.svg') ? 'image/svg+xml' : 'text/html; charset=utf-8')
            res.end(data)
        } catch {
            res.statusCode = 404;
            res.end('not found')
        }
    })
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
    origin = `http://127.0.0.1:${server.address().port}`
    const chromePath = process.env.CHROME_PATH || (process.platform === 'darwin' ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : undefined)
    browser = await chromium.launch({headless: true, ...(chromePath ? {executablePath: chromePath} : {channel: 'chrome'})})
    page = await browser.newPage({viewport: {width: 1440, height: 1000}, colorScheme: 'light'})
    page.setDefaultTimeout(10000)
    await page.exposeFunction('recordBundleApplicationError', message => applicationErrors.push(message))
    await page.addInitScript(() => {
        const reported = new Set()
        new MutationObserver(() => {
            for (const node of document.querySelectorAll('.toast.error > span')) {
                const message = node.textContent || ''
                if (!reported.has(message)) {
                    reported.add(message)
                    window.recordBundleApplicationError(message)
                }
            }
        }).observe(document, {childList: true, subtree: true})
    })
    page.on('pageerror', error => browserErrors.push(error.stack || error.message))
    page.on('console', message => {
        if (message.type() === 'error') browserErrors.push(message.text())
    })
    page.on('request', request => {
        if (new URL(request.url()).origin !== origin) external.push(request.url())
    })
    await page.route('**/*', route => new URL(route.request().url()).origin === origin ? route.continue() : route.abort())

    await scenario('admin-mixed-deleted-member', async () => {
        await start(adminActor())
        await selectBundle('混合历史包')
        const body = await page.locator('.bundle-detail').innerText()
        recordCheck('admin-mixed-effective-count', /1\s*功能资源/.test(body) && !/2\s*功能资源/.test(body))
        recordCheck('admin-deleted-member-safe-name-and-cleaned-state', body.includes('历史合同助手') && /已清理/.test(body))
        recordCheck('admin-mixed-grant-button-enabled', await page.getByRole('button', {name: '分配资源包'}).isEnabled())
        await page.screenshot({path: path.join(output, 'admin-mixed-1440.png'), fullPage: true, animations: 'disabled'})
        await page.getByRole('button', {name: '编辑', exact: true}).click()
        const saveResponse = page.waitForResponse(response => response.url().includes('/api/resource-bundles/bundle-mixed') && response.request().method() === 'PUT')
        await page.getByRole('dialog', {name: '编辑资源包'}).getByRole('button', {name: '保存资源包'}).click()
        await saveResponse
        recordCheck('edit-save-preserves-deleted-history-reference', writes.some(item => item.method === 'PUT' && item.path === '/resource-bundles/bundle-mixed' && item.body.resourceIds?.includes(deletedId)))
    })

    await scenario('ordinary-allocator-mixed-grant-and-history-save', async () => {
        await start(allocatorActor())
        await selectBundle('混合历史包')
        const grantButton = page.getByRole('button', {name: '分配资源包'})
        const enabled = await grantButton.isEnabled()
        recordCheck('allocator-mixed-grant-button-enabled', enabled)
        if (!enabled) return
        await grantButton.click()
        const dialog = page.getByRole('dialog', {name: '分配资源包'})
        await dialog.getByRole('radio', {name: /指定人员/}).check()
        await dialog.getByRole('button', {name: '搜索', exact: true}).click()
        await dialog.getByRole('button', {name: /合成成员/}).click()
        recordCheck('allocator-mixed-effective-actions-include-use', await dialog.locator('.grant-action-choice').filter({hasText: 'USE'}).count() > 0)
        const grantResponse = page.waitForResponse(response => response.url().includes('/api/resource-bundle-grants') && response.request().method() === 'POST')
        await dialog.getByRole('button', {name: '确认分配'}).click()
        await grantResponse
        await page.waitForLoadState('networkidle')
        recordCheck('allocator-grant-posted', writes.some(item => item.method === 'POST' && item.path === '/resource-bundle-grants' && item.body.bundleId === 'bundle-mixed'))
        await page.setViewportSize({width: 390, height: 844})
        await page.screenshot({
            path: path.join(output, 'allocator-mixed-390.png'),
            fullPage: true,
            animations: 'disabled'
        })
        await page.emulateMedia({colorScheme: 'dark'})
        await page.screenshot({
            path: path.join(output, 'allocator-mixed-390-dark.png'),
            fullPage: true,
            animations: 'disabled'
        })
    })

    await scenario('effective-member-without-assign-is-blocked', async () => {
        await start(allocatorActor())
        await selectBundle('无分配动作包')
        recordCheck('effective-resource-lacking-assign-keeps-grant-disabled', await page.getByRole('button', {name: '分配资源包'}).isDisabled())
    })

    await scenario('unreturned-member-without-deleted-confirmation-is-not-ignored', async () => {
        await start(allocatorActor())
        await selectBundle('未确认删除包')
        recordCheck('unconfirmed-missing-member-is-not-treated-as-deleted', await page.getByRole('button', {name: '分配资源包'}).isDisabled())
    })

    await scenario('all-deleted-with-menu-is-menu-only-use', async () => {
        await start(allocatorActor())
        await selectBundle('历史成员菜单包')
        const grantButton = page.getByRole('button', {name: '分配资源包'})
        const enabled = await grantButton.isEnabled()
        recordCheck('all-deleted-menu-bundle-grant-enabled', enabled)
        if (!enabled) {
            recordCheck('menu-only-has-use-action', false, '分配入口未启用，无法打开操作表单')
            recordCheck('menu-only-has-no-other-resource-actions', false, '分配入口未启用，无法检查操作集')
            return
        }
        await grantButton.click()
        const dialog = page.getByRole('dialog', {name: '分配资源包'})
        recordCheck('menu-only-dialog-has-zero-effective-resources', /0\s*个功能资源/.test(await dialog.locator('.grant-bundle-summary').innerText()))
        recordCheck('menu-only-dialog-explains-menu-access', (await dialog.locator('.grant-section-hint').innerText()).includes('纯菜单包'))
        recordCheck('menu-only-has-use-action', await dialog.locator('.grant-action-choice').filter({hasText: 'USE'}).count() > 0)
        recordCheck('menu-only-has-no-other-resource-actions', await dialog.locator('.grant-action-choice').count() === 1)
    })

    await scenario('all-deleted-without-menu-is-empty', async () => {
        await start(allocatorActor())
        await selectBundle('已无有效内容包')
        const guidance = await page.locator('.bundle-grant-guidance').innerText()
        recordCheck('empty-bundle-explicitly-no-effective-content', guidance.includes('暂无有效内容'))
        recordCheck('empty-bundle-cannot-be-assigned', await page.getByRole('button', {name: '分配资源包'}).isDisabled())
    })

    recordCheck('all-api-routes-have-explicit-fixtures', unmatched.length === 0, JSON.stringify(unmatched))
    recordCheck('no-external-browser-requests', external.length === 0, JSON.stringify(external))
    recordCheck('no-browser-runtime-errors', browserErrors.length === 0, JSON.stringify(browserErrors))
    recordCheck('no-application-error-toasts', applicationErrors.length === 0, JSON.stringify(applicationErrors))
} catch (error) {
    const item = {name: 'harness', result: 'EXCEPTION', detail: error?.stack || String(error)}
    failures.push(item)
    exceptions.push(item)
    console.error(error?.stack || error)
} finally {
    const result = failures.length ? 'FAIL' : 'PASS'
    if (page) await page.screenshot({
        path: path.join(output, 'final.png'),
        fullPage: true,
        animations: 'disabled'
    }).catch(() => {
    })
    await writeReport(result).catch(error => console.error(`Cannot write report: ${error.message}`))
    if (browser) await browser.close().catch(() => {
    })
    if (server) await new Promise(resolve => server.close(resolve)).catch(() => {
    })
}
console.log(`BUNDLE_BROWSER_${failures.length ? 'FAILED' : 'PASSED'} checks=${checks.filter(item => item.result === 'PASS').length} failures=${failures.length}`)
process.exitCode = failures.length ? 1 : 0
