import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import http from 'node:http'
import path from 'node:path'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = path.resolve(root, process.env.PLATFORM_ADMIN_BROWSER_EVIDENCE_DIR || 'evidence/platform-admin-20261104/frontend')
const dist = path.join(root, 'web/dist')
await fs.mkdir(output, {recursive: true})
const require = createRequire(import.meta.url)
const playwrightModule = process.env.PLAYWRIGHT_MODULE || 'playwright'
const {chromium} = require(playwrightModule)
const roles = [
    {
        id: 'role-admin',
        code: 'ADMIN',
        name: '平台管理员',
        description: '管理员历史说明',
        enabled: true,
        systemRole: 'PLATFORM_ADMIN',
        recordVersion: 1,
        capabilities: [],
        bundles: []
    },
    {
        id: 'role-same-name',
        code: 'ANALYST',
        name: '平台管理员',
        description: '同名普通角色',
        enabled: true,
        systemRole: '',
        recordVersion: 1,
        capabilities: [],
        bundles: []
    },
    {
        id: 'role-normal',
        code: 'EDITOR',
        name: '内容编辑员',
        description: '普通角色',
        enabled: true,
        systemRole: '',
        recordVersion: 1,
        capabilities: [],
        bundles: []
    },
]
const assignments = [{
    id: 'assignment-admin',
    roleId: 'role-admin',
    roleName: '平台管理员',
    subjectType: 'USER',
    subjectId: 'user-admin',
    subjectName: '合成管理员',
    orgScope: 'SELF'
}]
const bundles = [{id: 'bundle-one', name: '合成资源包', resourceIds: ['resource-one'], menuIds: [], recordVersion: 1}]
const menuCatalog = [
    ['/workbench', '默认聊天'], ['/agents', '智能体'], ['/models', '模型供应商'], ['/resources', '资源与应用'], ['/knowledge', '知识库'], ['/workflows', '工作流'], ['/schedules', '自动化任务'], ['/graphs', '知识图谱'], ['/files', '文件与成果'], ['/organization', '组织与授权'], ['/roles', '平台角色'], ['/resource-bundles', '资源包与分配'], ['/api-keys', '开放 API Key'], ['/api-key-audits', '开放调用审计'], ['/operations', '运行与治理'], ['/personal', '个人中心'],
].map(([to, label], index) => ({
    id: `menu-${index}`,
    to,
    label,
    icon: 'ShieldCheck',
    groupId: 'all',
    groupLabel: '平台'
}))
const actor = {
    userId: 'user-admin',
    displayName: '合成管理员',
    orgIds: [],
    roles: ['ADMIN'],
    roleNames: {ADMIN: '平台管理员'},
    platformAdmin: true,
    capabilities: []
}
const reqs = [], writes = [], unmatchedApi = [], external = [], browserErrors = [], checks = []
let server, browser, page, exitCode = 0, failure = ''
const pass = name => {
    checks.push(name);
    console.log(`PASS ${name}`)
}

function apiResult(url, method, body) {
    const pathname = url.pathname.slice(4)
    if (method === 'GET' && pathname === '/auth/me') return actor
    if (method === 'GET' && pathname === '/navigation') return {
        catalog: menuCatalog,
        menuIds: menuCatalog.map(item => item.id)
    }
    if (method === 'GET' && pathname === '/roles') return roles
    if (method === 'GET' && pathname === '/resource-bundles') return bundles
    if (method === 'GET' && pathname === '/role-assignments') return assignments
    if (method === 'GET' && pathname === '/identity/users') return {
        items: [{
            id: 'user-member',
            name: '合成分配成员',
            userName: 'fixture.member',
            workNo: 'F1001',
            orgIds: [],
            enabled: true
        }], total: 1, page: 1, pageSize: 8, totalPages: 1
    }
    if (method === 'GET' && pathname === '/identity/organizations') return {
        items: [],
        total: 0,
        page: 1,
        pageSize: 13,
        totalPages: 0
    }
    if (method === 'GET' && pathname === '/resource-bundle-grants') return {
        items: [],
        total: 0,
        page: 1,
        pageSize: 20,
        totalPages: 0
    }
    if (method === 'GET' && pathname === '/identity/users/lookup') return [{id: 'user-admin', name: '合成管理员'}]
    if (method === 'GET' && pathname === '/resources') return [{
        id: 'resource-one',
        type: 'AGENT',
        name: '可维护合成资源',
        description: '服务端投影动作',
        ownerOrgId: 'other-org',
        status: 'PUBLISHED',
        publishedVersion: 1,
        recordVersion: 1,
        config: {},
        actions: ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN'],
        bindings: [],
        explicitBindings: []
    }]
    if (method === 'POST' && pathname === '/role-assignments') {
        const item = {
            id: `assignment-${assignments.length + 1}`,
            roleId: body.roleId,
            roleName: roles.find(role => role.id === body.roleId)?.name,
            subjectType: body.subjectType,
            subjectId: body.subjectId,
            subjectName: '合成新成员',
            orgScope: body.orgScope
        }
        assignments.push(item);
        return item
    }
    if (method === 'DELETE' && pathname.startsWith('/role-assignments/')) {
        const index = assignments.findIndex(item => item.id === pathname.split('/').at(-1));
        if (index >= 0) assignments.splice(index, 1);
        return null
    }
    if (method === 'POST' && pathname === '/roles') {
        roles.push({...body, id: 'role-created', systemRole: '', recordVersion: 1});
        return roles.at(-1)
    }
    if (method === 'PUT' && pathname.startsWith('/roles/')) {
        const role = roles.find(item => item.id === pathname.split('/').at(-1));
        Object.assign(role, body);
        return role
    }
    return undefined
}

async function snapshot() {
    await fs.writeFile(path.join(output, 'report.json'), JSON.stringify({
        result: failure ? 'FAIL' : 'PASS',
        failure,
        passes: checks.length,
        checks,
        requests: reqs,
        writes,
        unmatchedApi,
        external,
        browserErrors
    }, null, 2))
}

try {
    await fs.access(path.join(dist, 'index.html'))
    server = http.createServer(async (req, res) => {
        const url = new URL(req.url || '/', 'http://127.0.0.1')
        const target = path.resolve(dist, `.${decodeURIComponent(url.pathname)}`)
        const file = target.startsWith(`${dist}${path.sep}`) ? target : path.join(dist, 'index.html')
        try {
            const stat = await fs.stat(file).catch(() => undefined);
            const actual = stat?.isFile() ? file : path.join(dist, 'index.html');
            const data = await fs.readFile(actual);
            res.statusCode = 200;
            res.setHeader('Content-Type', actual.endsWith('.js') ? 'text/javascript' : actual.endsWith('.css') ? 'text/css' : 'text/html; charset=utf-8');
            res.end(data)
        } catch {
            res.statusCode = 404;
            res.end('not found')
        }
    })
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
    const origin = `http://127.0.0.1:${server.address().port}`
    const chromePath = process.env.CHROME_PATH || (process.platform === 'darwin' ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : undefined)
    browser = await chromium.launch({headless: true, ...(chromePath ? {executablePath: chromePath} : {channel: 'chrome'})})
    page = await browser.newPage({viewport: {width: 1440, height: 1000}})
    page.on('pageerror', error => browserErrors.push(error.message))
    page.on('console', message => {
        if (message.type() === 'error') browserErrors.push(message.text())
    })
    await page.route('**/*', async route => {
        const url = new URL(route.request().url())
        if (url.origin !== origin) {
            external.push(url.href);
            await route.abort();
            return
        }
        if (url.pathname.startsWith('/api')) {
            const method = route.request().method();
            let body = {}
            try {
                body = route.request().postDataJSON() || {}
            } catch {
            }
            const item = {method, path: url.pathname.slice(4), query: Object.fromEntries(url.searchParams)};
            reqs.push(item)
            if (method !== 'GET' && method !== 'HEAD') writes.push({...item, body})
            const value = apiResult(url, method, body)
            if (value === undefined) {
                unmatchedApi.push(item);
                await route.fulfill({
                    status: 404,
                    contentType: 'application/json',
                    body: JSON.stringify({message: 'unmatched synthetic API'})
                });
                return
            }
            await route.fulfill({
                status: 200,
                contentType: 'application/json; charset=utf-8',
                body: value === null ? '' : JSON.stringify(value)
            });
            return
        }
        await route.continue()
    })
    await page.goto(`${origin}/roles`, {waitUntil: 'networkidle'})
    const adminCard = page.locator('.role-card').filter({hasText: 'ADMIN'})
    await adminCard.waitFor()
    await page.screenshot({path: path.join(output, 'roles-1440.png'), fullPage: true})
    assert.equal(await adminCard.getByRole('button', {name: /编辑角色/}).count(), 0, 'PLATFORM_ADMIN card has no edit button')
    pass('管理员角色卡片无编辑入口')
    assert.equal(await adminCard.getByRole('button', {name: '分配人员'}).count(), 1, 'admin assignment remains available')
    assert.equal(await adminCard.getByRole('link', {name: /查看分配/}).count(), 1, 'admin assignment list remains available')
    pass('管理员角色分配与查看入口保留')
    assert.match(await adminCard.innerText(), /系统预置|定义不可编辑/)
    assert.match(await adminCard.innerText(), /无需功能资格或资源包绑定/)
    pass('管理员卡片说明预置只读及无需资格资源包')
    assert.match(await adminCard.innerText(), /管理员历史说明/)
    pass('管理员历史说明仅展示')
    await adminCard.getByRole('button', {name: '分配人员'}).click()
    const assignDialog = page.getByRole('dialog', {name: '分配平台角色'})
    await assignDialog.locator('.person-picker-option').click()
    await assignDialog.getByRole('button', {name: '确认分配'}).click()
    assert.ok(writes.some(item => item.method === 'POST' && item.path === '/role-assignments' && item.body.roleId === 'role-admin'))
    pass('管理员成员分配入口可完成分配')
    const sameName = page.locator('.role-card').filter({hasText: '同名普通角色'})
    await sameName.getByRole('button', {name: /编辑角色/}).click()
    await page.getByRole('heading', {name: '编辑角色'}).waitFor()
    await page.getByLabel('角色说明').fill('普通角色仍可编辑')
    await page.getByRole('button', {name: '保存角色'}).click()
    assert.ok(writes.some(item => item.method === 'PUT' && item.path === '/roles/role-same-name'))
    pass('同名普通角色仍可编辑并保存')
    await page.locator('.role-card').filter({hasText: '内容编辑员'}).getByRole('button', {name: /编辑角色/}).click()
    await page.getByLabel('启用角色').uncheck()
    await page.getByRole('button', {name: '保存角色'}).click()
    assert.ok(writes.some(item => item.method === 'PUT' && item.path === '/roles/role-normal' && item.body.enabled === false))
    pass('普通角色启停行为保留')
    await page.getByRole('button', {name: '新建角色'}).click()
    await page.getByLabel('角色名称').fill('新建普通角色')
    const roleCode = page.getByLabel('稳定编码')
    await roleCode.fill('NEW-ROLE_1')
    assert.equal(await roleCode.evaluate(element => element.checkValidity()), true, 'letters, digits, underscore, and hyphen remain valid in the role code pattern')
    await roleCode.fill('NEW\\ROLE')
    assert.equal(await roleCode.evaluate(element => element.checkValidity()), false, 'backslash is not a valid role code character')
    await roleCode.fill('NEW ROLE')
    assert.equal(await roleCode.evaluate(element => element.checkValidity()), false, 'space is not a valid role code character')
    await roleCode.fill('NEW-ROLE_1')
    await page.getByRole('button', {name: '保存角色'}).click()
    assert.ok(writes.some(item => item.method === 'POST' && item.path === '/roles' && item.body.code === 'NEW-ROLE_1'))
    pass('新建普通角色行为保留')
    assert.equal(await page.locator('#platform-navigation .nav-item').count(), menuCatalog.length, 'admin gets the full server menu catalog with empty capabilities and bundles')
    pass('管理员空资格空资源包仍显示服务端全部菜单')
    await page.setViewportSize({width: 390, height: 844});
    await page.screenshot({path: path.join(output, 'roles-390.png'), fullPage: true})
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth), false, 'no horizontal overflow at 390px')
    pass('角色页390px无横向溢出')
    await page.setViewportSize({width: 1440, height: 1000})
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth), false, 'no horizontal overflow at 1440px')
    pass('角色页1440px无横向溢出')
    assert.equal(await adminCard.getByRole('link', {name: /查看分配/}).getAttribute('href'), '/organization?roleId=role-admin')
    await adminCard.getByRole('link', {name: /查看分配/}).click()
    await page.getByRole('heading', {name: '组织与授权'}).waitFor()
    const roleFilter = page.getByRole('combobox', {name: '筛选角色'})
    await page.locator('tbody tr').filter({hasText: '合成新成员'}).waitFor()
    await roleFilter.click()
    const roleOptions = page.getByRole('listbox', {name: '筛选角色'}).getByRole('option', {
        name: '平台管理员',
        exact: true
    })
    assert.equal(await roleOptions.count(), 2, 'admin role and same-name ordinary role remain available in assignment filters')
    await page.keyboard.press('Escape')
    pass('角色分配列表保留管理员及同名普通角色选项')
    const assignmentRow = page.locator('tbody tr').filter({hasText: '合成新成员'})
    await assignmentRow.getByRole('button', {name: '撤销角色'}).click()
    await page.getByRole('dialog', {name: '确认撤销角色'}).getByRole('button', {name: '确认撤销角色'}).click()
    assert.ok(writes.some(item => item.method === 'DELETE' && item.path === '/role-assignments/assignment-2'))
    pass('角色分配记录可经组织授权页确认撤销')
    assert.deepEqual(unmatchedApi, [], 'all API requests have explicit synthetic fixtures')
    assert.deepEqual(external, [], 'browser made no external requests')
    assert.deepEqual(browserErrors, [], 'browser reported no errors')
} catch (error) {
    exitCode = 1;
    failure = error.stack || String(error);
    console.error(failure)
} finally {
    if (page) await page.screenshot({
        path: path.join(output, exitCode ? 'red-failure.png' : 'roles-final.png'),
        fullPage: true
    }).catch(() => {
    })
    await snapshot().catch(() => {
    })
    if (browser) await browser.close().catch(() => {
    })
    if (server) await new Promise(resolve => server.close(resolve)).catch(() => {
    })
}
process.exitCode = exitCode
