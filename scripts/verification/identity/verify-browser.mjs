import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import http from 'node:http'
import path from 'node:path'
import {createHash} from 'node:crypto'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = path.resolve(root, process.env.IDENTITY_BROWSER_EVIDENCE_DIR || 'evidence/userhub-20261104/browser')
const dist = path.join(root, 'web/dist')
await fs.mkdir(output, {recursive: true})
const require = createRequire(import.meta.url)
const {chromium} = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')

async function sourceHashes() {
    const files = []

    async function walk(dir) {
        for (const item of await fs.readdir(dir, {withFileTypes: true})) {
            const file = path.join(dir, item.name)
            if (item.isDirectory()) await walk(file)
            else files.push(file)
        }
    }

    await walk(path.join(root, 'web/src'))
    return Object.fromEntries(await Promise.all(files.map(async file => [path.relative(root, file), createHash('sha256').update(await fs.readFile(file)).digest('hex')])))
}

const before = await sourceHashes()
const rootA = {
    id: 'org-root-a',
    name: '模拟分公司甲',
    parentId: '',
    type: 'DEPARTMENT',
    hasChildren: true,
    path: [{id: 'org-root-a', name: '模拟分公司甲'}]
}
const rootB = {
    id: 'org-root-b',
    name: '模拟分公司乙',
    parentId: '',
    type: 'DEPARTMENT',
    hasChildren: true,
    path: [{id: 'org-root-b', name: '模拟分公司乙'}]
}
const branchNodes = Array.from({length: 24}, (_, i) => {
    const id = `org-a-${String(i + 1).padStart(2, '0')}`
    const name = i === 0 ? '同名部门' : `模拟部门甲${String(i + 1).padStart(2, '0')}`
    return {id, name, parentId: rootA.id, type: 'DEPARTMENT', hasChildren: i < 3, path: [...rootA.path, {id, name}]}
})
const duplicateBranch = {
    id: 'org-b-01',
    name: '同名部门',
    parentId: rootB.id,
    type: 'DEPARTMENT',
    hasChildren: false,
    path: [...rootB.path, {id: 'org-b-01', name: '同名部门'}]
}
const deepOwner = {
    id: 'org-a-01-team',
    name: '深层项目组',
    parentId: 'org-a-01',
    type: 'DEPARTMENT',
    hasChildren: false,
    path: [...branchNodes[0].path, {id: 'org-a-01-team', name: '深层项目组'}]
}
const orgs = [rootA, rootB, ...branchNodes, duplicateBranch, deepOwner]
const orgsById = new Map(orgs.map(org => [org.id, org]))
const orgsPage = q => {
    const term = (q.get('q') || '').trim().toLocaleLowerCase()
    const hasParentFilter = q.has('parentId')
    const parentId = q.get('parentId') || ''
    const rows = orgs.filter(org => term
        ? `${org.name} ${org.id} ${org.type}`.toLocaleLowerCase().includes(term)
        : hasParentFilter ? org.parentId === parentId : org.parentId === '')
    return pageResult(rows, q, 13)
}
const people = [
    {
        id: 'uh-user-001',
        name: '合成验收用户',
        userName: 'fixture.user',
        workNo: 'F0001',
        orgIds: ['org-a-01-team'],
        roles: [],
        roleNames: {},
        enabled: true
    },
    {
        id: 'uh-user-002',
        name: '合成停用用户',
        userName: 'fixture.disabled',
        workNo: 'F0002',
        orgIds: ['org-a-01'],
        roles: [],
        roleNames: {},
        enabled: false
    },
    ...Array.from({length: 22}, (_, i) => ({
        id: `uh-user-${String(i + 3).padStart(3, '0')}`,
        name: `模拟人员${i + 1}`,
        userName: `fixture${i + 1}`,
        workNo: `F${String(i + 3).padStart(4, '0')}`,
        orgIds: ['org-a-01'],
        roles: [],
        roleNames: {},
        enabled: true
    })),
]
const roles = [{
    id: 'role-fixture',
    code: 'FIXTURE',
    name: '合成分析角色',
    description: '浏览器验收数据',
    enabled: true,
    systemRole: '',
    recordVersion: 1,
    capabilities: [],
    bundles: [{bundleId: 'bundle-fixture', bundleName: '合成项目包', actions: ['USE']}]
}]
const roleAssignments = [
    {
        id: 'role-user-fixture',
        roleId: 'role-fixture',
        roleName: '合成分析角色',
        subjectType: 'USER',
        subjectId: 'uh-user-001',
        subjectName: '合成验收用户',
        orgScope: 'SELF',
        createdAt: '2026-11-04T00:00:00Z'
    },
    {
        id: 'role-org-fixture',
        roleId: 'role-fixture',
        roleName: '合成分析角色',
        subjectType: 'ORG',
        subjectId: deepOwner.id,
        subjectName: deepOwner.name,
        orgScope: 'SELF',
        createdAt: '2026-11-04T00:00:00Z'
    },
]
const bundles = [{
    id: 'bundle-fixture',
    name: '合成项目包',
    description: '合成验收资源包',
    resourceIds: ['resource-fixture'],
    menuIds: [],
    recordVersion: 1,
    updatedAt: '2026-11-04T00:00:00Z',
    audiences: []
}]
const resources = [{
    id: 'resource-fixture',
    type: 'AGENT',
    name: '合成项目助手',
    description: '浏览器验收',
    ownerOrgId: deepOwner.id,
    status: 'PUBLISHED',
    publishedVersion: 1,
    recordVersion: 1,
    config: {},
    actions: ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN'],
    bindings: [],
    explicitBindings: []
}]
people.push(...Array.from({length: 24}, (_, i) => ({
    id: `op-user-${String(i + 1).padStart(3, '0')}`,
    name: `运行人员${String(i + 1).padStart(2, '0')}`,
    userName: `opfixture${i + 1}`,
    workNo: `OP${String(i + 1).padStart(4, '0')}`,
    orgIds: ['org-ops'],
    roles: [],
    roleNames: {},
    enabled: true
})))
const grantRows = Array.from({length: 24}, (_, i) => ({
    id: `grant-${i + 1}`,
    bundleId: 'bundle-fixture',
    subjectType: 'USER',
    subjectId: people[i].id,
    orgScope: 'SELF',
    actions: ['USE'],
    createdAt: '2026-11-04T00:00:00Z'
}))
grantRows.push({
    id: 'grant-deep-org',
    bundleId: 'bundle-fixture',
    subjectType: 'ORG',
    subjectId: deepOwner.id,
    orgScope: 'SELF',
    actions: ['USE'],
    createdAt: '2026-11-04T00:00:00Z'
})
people.push(
    {
        id: 'org-root-user',
        name: '合成上级人员',
        userName: 'root.person',
        workNo: 'R0001',
        orgIds: [rootA.id],
        roles: [],
        roleNames: {},
        enabled: true
    },
    {
        id: 'org-child-user',
        name: '合成子级人员',
        userName: 'child.person',
        workNo: 'C0001',
        orgIds: [branchNodes[0].id],
        roles: [],
        roleNames: {},
        enabled: true
    },
    {
        id: 'org-sibling-user',
        name: '合成同级人员',
        userName: 'sibling.person',
        workNo: 'S0001',
        orgIds: [branchNodes[1].id],
        roles: [],
        roleNames: {},
        enabled: true
    },
    {
        id: 'org-other-user',
        name: '合成其他公司人员',
        userName: 'other.person',
        workNo: 'O0001',
        orgIds: [duplicateBranch.id],
        roles: [],
        roleNames: {},
        enabled: true
    },
)
const quotaRows = Array.from({length: 24}, (_, i) => ({
    id: `quota-${i + 1}`,
    subjectType: 'USER',
    subjectId: `op-user-${String(i + 1).padStart(3, '0')}`,
    orgScope: 'SELF',
    period: 'DAY',
    maxCalls: 10,
    maxConcurrent: 1,
    enabled: true,
    enforcement: 'BLOCK'
}))
const usageRows = Array.from({length: 24}, (_, i) => ({
    id: `usage-${i + 1}`,
    userId: `op-user-${String(i + 1).padStart(3, '0')}`,
    modelId: 'fixture-model',
    capability: 'CHAT',
    totalTokens: 5,
    reservedTokens: 0,
    status: 'SETTLED',
    outcome: 'SUCCEEDED',
    startedAt: '2026-11-04T00:00:00Z'
}))
const adminActor = {
    userId: 'admin-fixture',
    displayName: '合成管理员',
    orgIds: ['dept-a'],
    roles: ['ADMIN'],
    roleNames: {ADMIN: '平台管理员'},
    platformAdmin: true,
    capabilities: ['AUTHORIZATION_ASSIGN', 'BUNDLE_MANAGE']
}
let actor = null
let pickerFailOnce = false, delayFirstQuotaLookup = false, roleSaveGate
const delayedPickerQueries = new Map()

function createPickerGate() {
    let release, markStarted
    return {
        response: new Promise(resolve => {
            release = resolve
        }),
        started: new Promise(resolve => {
            markStarted = resolve
        }),
        release: () => release(),
        markStarted: () => markStarted(),
    }
}

const requests = [], responses = [], writes = [], unmatchedApi = [], organizationRequests = [], external = [],
    browserErrors = [], expectedBrowserErrors = [], failedRequests = [], lookupFixtures = [], checks = []
const loginPayloads = []
const pass = name => {
    checks.push(name);
    console.log(`PASS ${name}`)
}
const choose = async (label, option) => {
    await page.getByRole('combobox', {name: label}).click()
    await page.getByRole('option', {name: option, exact: true}).click()
}

async function captureOrganizationPickerViewport(dialog, width, screenshot) {
    const height = 900
    await page.setViewportSize({width, height})
    await page.waitForTimeout(80)
    const dialogBox = await dialog.boundingBox()
    assert.ok(dialogBox && dialogBox.x >= 0 && dialogBox.y >= 0 && dialogBox.x + dialogBox.width <= width && dialogBox.y + dialogBox.height <= height, `organization picker dialog fits within ${width}px viewport`)
    const horizontalOverflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth)
    assert.equal(horizontalOverflow, false, `organization picker page has no horizontal overflow at ${width}px`)
    assert.ok(await dialog.locator('.organization-picker-dialog').evaluate(element => element.scrollWidth <= element.clientWidth + 1), `organization picker content has no horizontal overflow at ${width}px`)
    for (const name of ['取消', '确认选择']) {
        const button = dialog.getByRole('button', {name, exact: true})
        assert.equal(await button.isVisible(), true, `${name} is visible in the ${width}px picker dialog`)
    }
    const selections = dialog.locator('.organization-picker-selection li')
    assert.equal(await selections.count(), 3, 'all staged selections remain visible in the picker')
    for (let index = 0; index < await selections.count(); index++) {
        assert.equal(await selections.nth(index).isVisible(), true, `staged selection ${index + 1} is visible at ${width}px`)
    }
    await page.screenshot({path: path.join(output, screenshot)})
}

async function choosePersonOrganization(picker, name, auditDialog = false) {
    const trigger = picker.getByRole('button', {name: '筛选组织', exact: true})
    if (auditDialog) {
        await page.setViewportSize({width: 390, height: 844})
        await page.evaluate(() => {
            document.documentElement.dataset.theme = 'dark'
        })
        await trigger.click()
        const draftDialog = page.getByRole('dialog', {name: '筛选组织', exact: true})
        const bounds = await draftDialog.boundingBox()
        assert.ok(bounds && bounds.x >= 0 && bounds.x + bounds.width <= 390 && bounds.y + bounds.height <= 844)
        assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth), false)
        await page.screenshot({path: path.join(output, 'person-organization-picker-390-dark.png'), fullPage: true})
        await draftDialog.getByRole('button', {name: '取消', exact: true}).click()
        await draftDialog.waitFor({state: 'detached'})
        assert.equal(await picker.locator('.organization-picker-summary').innerText(), '全部可选组织')
        assert.equal(await trigger.evaluate(element => document.activeElement === element), true, 'cancel restores focus to the nested organization trigger')
        await page.setViewportSize({width: 1440, height: 1000})
        await page.evaluate(() => {
            document.documentElement.dataset.theme = 'light'
        })

        await trigger.click()
        const escapeDialog = page.getByRole('dialog', {name: '筛选组织', exact: true})
        await page.setViewportSize({width: 390, height: 844})
        const lightBounds = await escapeDialog.boundingBox()
        assert.ok(lightBounds && lightBounds.x >= 0 && lightBounds.x + lightBounds.width <= 390 && lightBounds.y + lightBounds.height <= 844)
        assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth), false)
        await page.screenshot({path: path.join(output, 'person-organization-picker-390-light.png'), fullPage: true})
        await escapeDialog.getByRole('textbox', {name: '搜索组织'}).fill(name)
        await escapeDialog.getByRole('button', {name: '搜索', exact: true}).click()
        await escapeDialog.locator('.organization-picker-results .organization-picker-option').filter({hasText: name}).click()
        await page.keyboard.press('Escape')
        await escapeDialog.waitFor({state: 'detached'})
        assert.equal(await picker.locator('.organization-picker-summary').innerText(), '全部可选组织')
        assert.equal(await trigger.evaluate(element => document.activeElement === element), true, 'Escape restores focus to the nested organization trigger')
        await page.setViewportSize({width: 1440, height: 1000})
        pass('person-organization-picker-cancel-escape-focus-mobile-dark')
    }
    await trigger.click()
    const dialog = page.getByRole('dialog', {name: '筛选组织', exact: true})
    await dialog.getByRole('textbox', {name: '搜索组织'}).fill(name)
    await dialog.getByRole('button', {name: '搜索', exact: true}).click()
    await dialog.locator('.organization-picker-results .organization-picker-option').filter({hasText: name}).click()
    await dialog.getByRole('button', {name: '确认选择', exact: true}).click()
    await dialog.waitFor({state: 'detached'})
}

const pageResult = (rows, q, defaultPageSize = 20) => {
    const page = Number(q.get('page') || 1), pageSize = Number(q.get('pageSize') || defaultPageSize)
    return {
        items: rows.slice((page - 1) * pageSize, page * pageSize),
        total: rows.length,
        page,
        pageSize,
        totalPages: Math.max(1, Math.ceil(rows.length / pageSize))
    }
}

function filteredPeople(q) {
    const source = q.get('source') === 'userhub'
    const term = (q.get('q') || '').toLocaleLowerCase()
    const field = q.get('searchBy') || 'displayName'
    const fieldName = {displayName: 'name', userName: 'userName', workNo: 'workNo', userId: 'id'}[field] || 'name'
    const selectedOrgId = q.get('orgId')
    const subtreeIds = new Set(selectedOrgId ? [selectedOrgId] : [])
    for (let changed = true; changed;) {
        changed = false
        for (const organization of orgs) {
            if (!subtreeIds.has(organization.id) && subtreeIds.has(organization.parentId)) {
                subtreeIds.add(organization.id);
                changed = true
            }
        }
    }
    return people.filter(person => (!selectedOrgId || person.orgIds.some(id => subtreeIds.has(id)))
        && (source ? !term || String(person[fieldName]).toLocaleLowerCase().includes(term) : (!term || `${person.name} ${person.id} ${person.userName}`.toLocaleLowerCase().includes(term)) && (!['ENABLED', 'DISABLED'].includes(q.get('status')) || person.enabled === (q.get('status') === 'ENABLED'))))
}

function apiFixture(pathname, method, q, body) {
    if (method === 'GET' && pathname === '/auth/me') return actor
    if (method === 'GET' && pathname === '/auth/mode') return {mode: 'simulated', users: []}
    if (method === 'POST' && pathname === '/auth/login') {
        loginPayloads.push(body);
        actor = adminActor;
        return actor
    }
    if (method === 'POST' && pathname === '/auth/logout') return {ok: true}
    if (method === 'GET' && pathname === '/navigation') return {
        catalog: [],
        menuIds: ['agents', 'organization', 'roles', 'resource-bundles', 'operations']
    }
    if (method === 'GET' && pathname === '/identity/organizations') return orgsPage(q)
    if (method === 'GET' && pathname === '/identity/organizations/lookup') return (q.get('ids') || '').split(',').slice(0, 100).map(id => orgsById.get(id)).filter(Boolean)
    if (method === 'POST' && pathname === '/identity/organizations/sync') return {
        batchId: 'fixture-batch',
        syncedAt: '2026-11-04T00:00:00Z',
        count: orgs.length
    }
    if (method === 'GET' && pathname === '/identity/users') return pageResult(filteredPeople(q), q)
    if (method === 'GET' && pathname === '/identity/users/lookup') {
        const result = people.filter(person => (q.get('ids') || '').split(',').includes(person.id))
        lookupFixtures.push({ids: q.get('ids') || '', returned: result.map(person => person.id)})
        return result
    }
    if (method === 'POST' && pathname.startsWith('/identity/users/') && pathname.endsWith('/refresh')) return people.find(person => pathname.includes(encodeURIComponent(person.id))) || people[0]
    if (method === 'GET' && pathname.startsWith('/identity/users/') && pathname.endsWith('/access')) return {
        userId: people[0].id,
        resources: [],
        limitedToManageableResources: false
    }
    if (method === 'GET' && pathname === '/roles') return roles
    if (method === 'GET' && pathname === '/role-assignments') return roleAssignments
    if (method === 'GET' && pathname === '/resources/facets') return {
        categories: [],
        tags: [],
        providers: [],
        protocols: []
    }
    if (method === 'GET' && pathname === '/resources/resource-fixture') return resources[0]
    if (method === 'GET' && pathname === '/resource-bundles') return q.has('page') ? pageResult(bundles, q) : bundles
    if (method === 'GET' && pathname === '/resource-bundle-grants') return q.has('page') ? pageResult(grantRows, q) : []
    if (method === 'GET' && pathname === '/resources') return q.has('page') ? pageResult(resources, q) : resources
    if (method === 'GET' && pathname === '/operations/overview') return {
        totalRuns: 0,
        failedRuns: 0,
        totalTokens: 0,
        totalCost: 0,
        activeRuns: 0
    }
    if (method === 'GET' && pathname === '/sessions') return pageResult([], q)
    if (method === 'GET' && pathname === '/runs') return []
    if (method === 'GET' && pathname === '/operations/quotas') return pageResult(quotaRows, q)
    if (method === 'GET' && pathname === '/operations/usage-records') return pageResult(usageRows, q)
    if (method === 'GET' && pathname.startsWith('/operations/')) return pageResult([], q)
    if (method === 'POST' && pathname === '/role-assignments') return {id: 'assignment-fixture'}
    if (method === 'POST' && pathname === '/role-assignments/batch') return {
        items: body.subjectIds.map(subjectId => ({
            id: `assignment-${subjectId}`,
            roleId: body.roleId,
            subjectType: 'ORG',
            subjectId,
            orgScope: body.orgScope
        })), count: body.subjectIds.length
    }
    if (method === 'POST' && pathname === '/resource-bundle-grants') return {id: 'grant-fixture'}
    if (method === 'POST' && pathname === '/resource-bundle-grants/batch') return {
        items: body.subjectIds.map(subjectId => ({
            id: `grant-${subjectId}`,
            bundleId: body.bundleId,
            subjectType: 'ORG',
            subjectId,
            orgScope: body.orgScope,
            actions: body.actions
        })), count: body.subjectIds.length
    }
    if (method === 'POST' && pathname === '/operations/quotas') return {id: 'quota-fixture'}
    return undefined
}

const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', 'http://127.0.0.1')
    const target = path.resolve(dist, `.${decodeURIComponent(url.pathname)}`)
    const file = target.startsWith(`${dist}${path.sep}`) ? target : path.join(dist, 'index.html')
    try {
        const stat = await fs.stat(file).catch(() => undefined)
        const actual = stat?.isFile() ? file : path.join(dist, 'index.html')
        const content = await fs.readFile(actual)
        res.statusCode = 200
        res.setHeader('Content-Type', actual.endsWith('.js') ? 'text/javascript' : actual.endsWith('.css') ? 'text/css' : 'text/html; charset=utf-8')
        res.end(content)
    } catch {
        res.statusCode = 404;
        res.end('not found')
    }
})
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
const address = server.address()
const origin = `http://127.0.0.1:${address.port}`
const browser = await chromium.launch({
    executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    headless: true
})
const context = await browser.newContext({viewport: {width: 1440, height: 1000}})
const page = await context.newPage()
page.on('console', msg => {
    if (msg.type() !== 'error') return
    if (msg.text().includes('status of 503 (Service Unavailable)')) expectedBrowserErrors.push(msg.text())
    else browserErrors.push(msg.text())
})
page.on('pageerror', error => browserErrors.push(error.message))
page.on('response', response => {
    if (!response.url().startsWith(`${origin}/api/`)) return
    const url = new URL(response.url())
    responses.push({
        path: url.pathname.slice(4),
        status: response.status(),
        query: Object.fromEntries(url.searchParams)
    })
})
page.on('requestfailed', request => failedRequests.push({url: request.url(), error: request.failure()?.errorText}))
await page.route('**/*', async route => {
    const url = route.request().url()
    if (url.startsWith(`${origin}/api/`)) {
        const parsed = new URL(url), method = route.request().method()
        let body = {}
        if (!['GET', 'HEAD'].includes(method)) {
            try {
                body = route.request().postDataJSON() || {}
            } catch {
            }
        }
        requests.push({path: parsed.pathname.slice(4), method, query: Object.fromEntries(parsed.searchParams)})
        if (parsed.pathname === '/api/identity/organizations' || parsed.pathname === '/api/identity/organizations/lookup') organizationRequests.push({
            path: parsed.pathname.slice(4),
            method,
            query: Object.fromEntries(parsed.searchParams)
        })
        if (method !== 'GET') writes.push({path: parsed.pathname.slice(4), method, body: structuredClone(body)})
        if (method === 'GET' && parsed.pathname === '/api/identity/users' && parsed.searchParams.get('source') === 'userhub' && pickerFailOnce) {
            pickerFailOnce = false
            await route.fulfill({
                status: 503,
                contentType: 'application/json',
                body: JSON.stringify({message: '合成用户中心暂时不可用'})
            })
            return
        }
        const delayedQuery = parsed.searchParams.get('q'), delayedScope = parsed.searchParams.get('orgId') || ''
        const delayedGate = delayedPickerQueries.get(`${delayedQuery}:${delayedScope}`) || delayedPickerQueries.get(delayedQuery)
        if (method === 'GET' && parsed.pathname === '/api/identity/users' && parsed.searchParams.get('source') === 'userhub' && delayedGate) {
            const query = delayedQuery
            const gate = delayedGate
            gate.markStarted()
            await gate.response
            if (query === 'late-error') {
                await route.fulfill({
                    status: 503,
                    contentType: 'application/json',
                    body: JSON.stringify({message: '迟到的合成查询错误'})
                })
            } else if (query === 'late-scope') {
                const latePerson = people.find(person => person.id === (delayedScope === rootB.id ? 'org-other-user' : 'uh-user-001'))
                await route.fulfill({
                    status: 200,
                    contentType: 'application/json; charset=utf-8',
                    body: JSON.stringify(pageResult([latePerson], parsed.searchParams))
                })
            } else {
                await route.fulfill({
                    status: 200,
                    contentType: 'application/json; charset=utf-8',
                    body: JSON.stringify(pageResult(filteredPeople(parsed.searchParams), parsed.searchParams))
                })
            }
            return
        }
        if (method === 'GET' && parsed.pathname === '/api/identity/users/lookup' && delayFirstQuotaLookup && (parsed.searchParams.get('ids') || '').includes('op-user-001')) {
            delayFirstQuotaLookup = false
            await new Promise(resolve => setTimeout(resolve, 700))
        }
        if (method === 'POST' && parsed.pathname === '/api/role-assignments' && roleSaveGate) {
            const gate = roleSaveGate
            gate.markStarted()
            await gate.response
            roleSaveGate = undefined
        }
        const value = apiFixture(parsed.pathname.slice(4), method, parsed.searchParams, body)
        if (value === undefined) {
            unmatchedApi.push({path: parsed.pathname.slice(4), method, query: Object.fromEntries(parsed.searchParams)});
            await route.fulfill({
                status: 404,
                contentType: 'application/json',
                body: JSON.stringify({message: 'unmatched synthetic API fixture'})
            });
            return
        }
        await route.fulfill({status: 200, contentType: 'application/json; charset=utf-8', body: JSON.stringify(value)});
        return
    }
    if (url.startsWith(origin)) {
        route.continue();
        return
    }
    external.push(url)
    route.abort('blockedbyclient')
})

let failure
try {
    assert.ok(await fs.stat(path.join(dist, 'index.html')).catch(() => false), 'web/dist/index.html must exist')
    await page.goto(`${origin}/workbench`)
    await choose('登录标识类型', '用户账号')
    await page.locator('.login-identifier').fill('fixture.user')
    await page.getByLabel('登录密码', {exact: true}).fill('fixture.useragent')
    await page.getByRole('button', {name: '继续'}).click()
    await page.goto(`${origin}/organization`)
    await page.getByRole('heading', {name: '组织与授权'}).waitFor({timeout: 15000})
    assert.deepEqual(loginPayloads[0], {userName: 'fixture.user', password: 'fixture.useragent'})
    await page.getByRole('button', {name: '退出登录', exact: true}).click()
    await page.locator('.login-identifier').waitFor()
    await choose('登录标识类型', '用户 ID')
    await page.locator('.login-identifier').fill('uh-user-001')
    await page.getByLabel('登录密码', {exact: true}).fill('fixture.useragent')
    await page.getByRole('button', {name: '继续'}).click()
    await page.getByRole('button', {name: '退出登录', exact: true}).waitFor()
    assert.deepEqual(loginPayloads[1], {userId: 'uh-user-001', password: 'fixture.useragent'})
    await page.goto(`${origin}/organization`)
    await page.getByRole('heading', {name: '组织与授权'}).waitFor()
    pass('simulated-login-userName-and-userId-payloads')

    await page.getByRole('button', {name: '角色分配记录', exact: true}).click()
    const roleRecordSearch = page.getByRole('textbox', {name: '搜索角色分配对象'})
    await page.locator('.main-panel tbody tr').filter({hasText: '合成验收用户'}).waitFor()
    await page.locator('.main-panel tbody tr').filter({hasText: deepOwner.name}).waitFor()
    await roleRecordSearch.fill('深层项目组')
    await page.locator('.main-panel tbody tr').filter({hasText: '深层项目组'}).waitFor()
    await roleRecordSearch.fill('合成验收用户')
    await page.locator('.main-panel tbody tr').filter({hasText: '合成验收用户'}).waitFor()
    pass('organization-role-records-search-person-and-deep-organization-subject-names')
    await page.getByRole('button', {name: '组织人员', exact: true}).click()

    const organizationTree = page.locator('.organization-tree')
    await organizationTree.locator('.organization-tree-list[aria-label="组织目录"]').waitFor()
    const rootReads = organizationRequests.filter(item => item.path === '/identity/organizations')
    assert.ok(rootReads.some(item => item.query.page === '1' && item.query.pageSize === '13' && !('parentId' in item.query)), 'organization view requests one bounded root page with the directory default size')
    assert.equal(rootReads.some(item => item.query.parentId), false, 'organization view does not prefetch child branches')
    const rootAButton = organizationTree.getByRole('button', {name: '展开模拟分公司甲', exact: true})
    await rootAButton.click()
    const branchAReads = organizationRequests.filter(item => item.path === '/identity/organizations' && item.query.parentId === rootA.id)
    await organizationTree.getByText('同名部门', {exact: true}).waitFor()
    assert.ok(branchAReads.some(item => item.query.page === '1' && item.query.pageSize === '13'))
    await organizationTree.getByText('模拟部门甲13', {exact: true}).waitFor()
    assert.equal(await organizationTree.getByText('模拟部门甲14', {exact: true}).count(), 0, 'the default organization page contains 13 direct children')
    assert.equal(branchAReads.some(item => item.query.page === '2'), false, 'a branch loads only its first page until requested')
    const branchList = organizationTree.locator('.organization-tree-list[aria-label="下级组织"]').first()
    await branchList.getByRole('button', {name: '加载更多组织', exact: true}).click()
    await organizationTree.getByText('模拟部门甲24', {exact: true}).waitFor()
    assert.ok(organizationRequests.some(item => item.path === '/identity/organizations' && item.query.parentId === rootA.id && item.query.page === '2' && item.query.pageSize === '13'))

    const userRequestsForOrg = id => requests.filter(item => item.path === '/identity/users' && item.query.orgId === id)
    const directoryReadsBeforeMembers = organizationRequests.filter(item => item.path === '/identity/organizations').length
    const parentUserRequestCount = userRequestsForOrg(rootA.id).length
    await organizationTree.getByRole('button', {name: rootA.name, exact: true}).click()
    const parentRows = page.locator('.main-panel tbody tr')
    await parentRows.filter({hasText: '合成验收用户'}).waitFor()
    assert.ok((await parentRows.allInnerTexts()).some(text => text.includes('合成验收用户')), 'selecting the parent includes a person assigned to its unexpanded grandchild')
    assert.equal(userRequestsForOrg(rootA.id).length, parentUserRequestCount + 1, 'one parent selection produces one paginated people request')
    const firstParentRequest = userRequestsForOrg(rootA.id).at(-1)
    assert.equal(firstParentRequest.query.page, '1')
    assert.equal(firstParentRequest.query.pageSize, '20', 'people lists keep their independent default page size')
    assert.equal(Object.keys(firstParentRequest.query).filter(key => key === 'orgId').length, 1)
    assert.equal('orgIds' in firstParentRequest.query, false, 'the client sends one orgId instead of expanding descendants')
    assert.match(await page.locator('.main-panel .pagination-summary').innerText(), /共 27 条/, 'parent total comes from the paginated server response')
    await page.locator('.main-panel').getByRole('button', {name: '下一页'}).click()
    await parentRows.filter({hasText: '合成上级人员'}).waitFor()
    assert.ok((await parentRows.allInnerTexts()).some(text => text.includes('合成同级人员')), 'parent results include personnel in a different child branch')
    assert.equal((await parentRows.allInnerTexts()).some(text => text.includes('合成其他公司人员')), false, 'parent results exclude the unrelated company branch')
    assert.equal(userRequestsForOrg(rootA.id).length, parentUserRequestCount + 2, 'parent pagination requests only the next server page')
    assert.equal(userRequestsForOrg(rootA.id).at(-1).query.page, '2')

    const parentUserHubRequestCount = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === rootA.id).length
    await page.getByRole('button', {name: '用户中心', exact: true}).click()
    await parentRows.filter({hasText: '合成验收用户'}).waitFor()
    assert.equal(requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === rootA.id).length, parentUserHubRequestCount + 1, 'UserHub parent selection produces one paginated request')
    const parentUserHubRequest = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === rootA.id).at(-1)
    assert.equal(parentUserHubRequest.query.page, '1')
    assert.equal(parentUserHubRequest.query.pageSize, '20', 'UserHub people lists keep their independent default page size')
    assert.equal('orgIds' in parentUserHubRequest.query, false)
    assert.match(await page.locator('.main-panel .pagination-summary').innerText(), /共 27 条/, 'UserHub parent total comes from the server page')
    await page.locator('.main-panel').getByRole('button', {name: '下一页'}).click()
    await parentRows.filter({hasText: '合成上级人员'}).waitFor()
    assert.equal(requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === rootA.id).length, parentUserHubRequestCount + 2, 'UserHub parent pagination requests only the next server page')
    assert.equal(requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === rootA.id).at(-1).query.page, '2')
    await page.getByRole('button', {name: '已同步人员', exact: true}).click()

    const childUserRequestCount = userRequestsForOrg(branchNodes[0].id).length
    await branchList.getByRole('button', {name: '同名部门', exact: true}).click()
    const childRows = page.locator('.main-panel tbody tr')
    await childRows.filter({hasText: '合成验收用户'}).waitFor()
    assert.equal(userRequestsForOrg(branchNodes[0].id).length, childUserRequestCount + 1, 'one child selection produces one paginated people request')
    const firstChildRequest = userRequestsForOrg(branchNodes[0].id).at(-1)
    assert.equal(firstChildRequest.query.orgId, branchNodes[0].id)
    assert.equal('orgIds' in firstChildRequest.query, false)
    assert.match(await page.locator('.main-panel .pagination-summary').innerText(), /共 25 条/, 'child subtree total comes from the server response')
    assert.ok((await childRows.allInnerTexts()).some(text => text.includes('合成验收用户')), 'child selection includes its unexpanded grandchild on the first page')
    await page.locator('.main-panel').getByRole('button', {name: '下一页'}).click()
    await childRows.filter({hasText: '合成子级人员'}).waitFor()
    const childPageTexts = await childRows.allInnerTexts()
    assert.ok(childPageTexts.some(text => text.includes('合成子级人员')), 'the next child page includes the child-organization personnel')
    assert.equal(childPageTexts.some(text => text.includes('合成上级人员')), false, 'child selection excludes personnel assigned directly to its parent')
    assert.equal(childPageTexts.some(text => text.includes('合成同级人员')), false, 'child selection excludes sibling-branch personnel')
    assert.equal(childPageTexts.some(text => text.includes('合成其他公司人员')), false, 'child selection excludes unrelated-company personnel')
    assert.equal(userRequestsForOrg(branchNodes[0].id).length, childUserRequestCount + 2, 'child pagination requests only the next server page')
    assert.equal(userRequestsForOrg(branchNodes[0].id).at(-1).query.page, '2')

    const childUserHubRequestCount = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === branchNodes[0].id).length
    await page.getByRole('button', {name: '用户中心', exact: true}).click()
    await childRows.filter({hasText: '合成验收用户'}).waitFor()
    assert.equal(requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === branchNodes[0].id).length, childUserHubRequestCount + 1, 'UserHub child selection produces one paginated request')
    const childUserHubRequest = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === branchNodes[0].id).at(-1)
    assert.equal(childUserHubRequest.query.page, '1')
    assert.equal(childUserHubRequest.query.pageSize, '20')
    assert.equal('orgIds' in childUserHubRequest.query, false)
    assert.match(await page.locator('.main-panel .pagination-summary').innerText(), /共 25 条/, 'UserHub child total comes from the server page')
    assert.ok((await childRows.allInnerTexts()).some(text => text.includes('合成验收用户')), 'UserHub child selection includes its unexpanded grandchild on the first page')
    await page.locator('.main-panel').getByRole('button', {name: '下一页'}).click()
    await childRows.filter({hasText: '合成子级人员'}).waitFor()
    const childUserHubPageTexts = await childRows.allInnerTexts()
    assert.ok(childUserHubPageTexts.some(text => text.includes('合成子级人员')), 'the next UserHub child page includes child-organization personnel')
    assert.equal(childUserHubPageTexts.some(text => text.includes('合成上级人员')), false, 'UserHub child selection excludes parent personnel')
    assert.equal(childUserHubPageTexts.some(text => text.includes('合成同级人员')), false, 'UserHub child selection excludes sibling-branch personnel')
    assert.equal(childUserHubPageTexts.some(text => text.includes('合成其他公司人员')), false, 'UserHub child selection excludes unrelated-company personnel')
    assert.equal(requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === branchNodes[0].id).length, childUserHubRequestCount + 2, 'UserHub child pagination requests only the next server page')
    assert.equal(requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.orgId === branchNodes[0].id).at(-1).query.page, '2')
    await page.getByRole('button', {name: '已同步人员', exact: true}).click()
    assert.equal(organizationRequests.filter(item => item.path === '/identity/organizations').length, directoryReadsBeforeMembers, 'member filtering does not fetch the remaining organization directory')
    const membershipOrgIds = requests.filter(item => item.path === '/identity/users' && item.query.orgId).map(item => item.query.orgId)
    assert.ok(membershipOrgIds.length > 0 && membershipOrgIds.every(id => [rootA.id, branchNodes[0].id].includes(id)), 'the browser sends only a single selected organization per people request')
    await page.getByRole('button', {name: '全部组织', exact: true}).click()
    pass('organization-member-filter-uses-server-recursive-subtree-and-pagination')

    await organizationTree.getByRole('button', {name: '展开同名部门', exact: true}).click()
    await organizationTree.getByText('深层项目组', {exact: true}).waitFor()
    assert.ok(organizationRequests.some(item => item.path === '/identity/organizations' && item.query.parentId === 'org-a-01' && item.query.page === '1'))
    assert.equal(organizationRequests.some(item => item.path === '/identity/organizations' && item.query.parentId === deepOwner.id), false, 'expanded branches fetch one level only')
    pass('organization-view-root-bounded-lazy-direct-child-pages')

    await page.getByRole('button', {name: '角色分配记录', exact: true}).click()
    await page.getByRole('button', {name: '添加角色分配', exact: true}).click()
    const roleForm = page.getByRole('dialog', {name: '配置角色'})
    const roleOrgPicker = roleForm.getByRole('button', {name: '选择组织'})
    const batchWritesBeforePicker = writes.filter(w => ['/role-assignments/batch', '/resource-bundle-grants/batch'].includes(w.path) && w.method === 'POST').length
    await roleOrgPicker.click()
    let orgPickerDialog = page.getByRole('dialog', {name: '选择组织'})
    let pickerTree = orgPickerDialog.locator('.organization-tree')
    const rootARow = pickerTree.locator('.organization-tree-row').filter({hasText: rootA.name}).first()
    await rootARow.locator('input[type="checkbox"]').check()
    await pickerTree.getByRole('button', {name: `展开${rootA.name}`, exact: true}).click()
    await pickerTree.getByText('同名部门', {exact: true}).waitFor()
    const sameNameRows = pickerTree.locator('.organization-tree-choice').filter({hasText: '同名部门'})
    await sameNameRows.first().locator('input[type="checkbox"]').check()
    await pickerTree.getByRole('button', {name: '展开同名部门', exact: true}).click()
    await pickerTree.getByText(deepOwner.name, {exact: true}).waitFor()
    assert.equal(await pickerTree.locator('.organization-tree-row').filter({hasText: deepOwner.name}).locator('input[type="checkbox"]').isChecked(), false, 'selecting a parent does not select its deep child')
    await pickerTree.getByRole('button', {name: `展开${rootB.name}`, exact: true}).click()
    await pickerTree.locator('.organization-tree-choice').filter({hasText: duplicateBranch.name}).nth(1).locator('input[type="checkbox"]').check()
    const organizationSearch = orgPickerDialog.getByRole('textbox', {name: '搜索组织'})
    await organizationSearch.fill('同名部门')
    await orgPickerDialog.getByRole('button', {name: '搜索', exact: true}).click()
    const sameNameResults = orgPickerDialog.locator('.organization-picker-results .organization-picker-option')
    await sameNameResults.nth(1).waitFor()
    assert.equal(await sameNameResults.count(), 2, 'same-name organizations from separate branches are both searchable')
    assert.deepEqual(await orgPickerDialog.locator('.organization-picker-results li small').allTextContents(), [
        `${rootA.name} / 同名部门`, `${rootB.name} / 同名部门`,
    ])
    const resultA = sameNameResults.nth(0)
    const resultB = sameNameResults.nth(1)
    assert.equal(await resultA.locator('input').isChecked(), true, 'a tree selection remains selected after switching to search')
    assert.equal(await resultB.locator('input').isChecked(), true, 'the other branch selection remains selected in search results')
    assert.equal(await resultA.innerText().then(text => text.includes(`${rootA.name} / 同名部门`)), true)
    await organizationSearch.fill('模拟部门甲')
    await orgPickerDialog.getByRole('button', {name: '搜索', exact: true}).click()
    const searchResults = orgPickerDialog.locator('.organization-picker-results .organization-picker-option')
    await searchResults.first().waitFor()
    assert.equal(await searchResults.count(), 13, 'organization search uses the server default page size of 13')
    assert.ok(organizationRequests.some(item => item.path === '/identity/organizations' && item.query.q === '模拟部门甲' && item.query.page === '1' && item.query.pageSize === '13'))
    await orgPickerDialog.getByRole('combobox', {name: '每页条数'}).click()
    await page.getByRole('option', {name: '20 条', exact: true}).click()
    await searchResults.nth(19).waitFor()
    assert.ok(organizationRequests.some(item => item.path === '/identity/organizations' && item.query.q === '模拟部门甲' && item.query.page === '1' && item.query.pageSize === '20'), 'an explicit picker page size remains supported')
    await orgPickerDialog.getByRole('button', {name: '下一页'}).click()
    await searchResults.first().waitFor()
    assert.equal(await searchResults.count(), 3, 'the explicit 20-row page size controls the remaining result count')
    const pageTwoSelection = searchResults.first()
    await pageTwoSelection.locator('input[type="checkbox"]').check()
    assert.equal(await pageTwoSelection.locator('input[type="checkbox"]').isChecked(), true)
    assert.ok(organizationRequests.some(item => item.path === '/identity/organizations' && item.query.q === '模拟部门甲' && item.query.page === '2' && item.query.pageSize === '20'))
    await orgPickerDialog.getByRole('button', {name: '取消', exact: true}).click()
    await orgPickerDialog.waitFor({state: 'detached'})
    assert.match(await roleForm.locator('.organization-picker-summary').innerText(), /请选择组织/, 'cancel discards all staged selections')
    assert.equal(writes.filter(w => ['/role-assignments/batch', '/resource-bundle-grants/batch'].includes(w.path) && w.method === 'POST').length, batchWritesBeforePicker, 'picker cancel does not submit assignments')
    pass('organization-picker-cross-branch-search-page-retention-and-cancel')

    await roleOrgPicker.click()
    orgPickerDialog = page.getByRole('dialog', {name: '选择组织'})
    pickerTree = orgPickerDialog.locator('.organization-tree')
    await pickerTree.locator('.organization-tree-row').filter({hasText: rootA.name}).first().locator('input[type="checkbox"]').check()
    const stagedSummary = roleForm.locator('.organization-picker-summary')
    await page.keyboard.press('Escape')
    await orgPickerDialog.waitFor({state: 'detached'})
    assert.match(await stagedSummary.innerText(), /请选择组织/, 'Escape discards staged selections without changing the parent value')
    assert.equal(await roleOrgPicker.evaluate(element => document.activeElement === element), true, 'closing the nested picker restores focus to its trigger')
    pass('organization-picker-escape-discards-draft-and-restores-focus')

    await roleOrgPicker.click()
    orgPickerDialog = page.getByRole('dialog', {name: '选择组织'})
    pickerTree = orgPickerDialog.locator('.organization-tree')
    await pickerTree.locator('.organization-tree-row').filter({hasText: rootA.name}).first().locator('input[type="checkbox"]').check()
    await pickerTree.getByRole('button', {name: `展开${rootA.name}`, exact: true}).click()
    await pickerTree.getByText('同名部门', {exact: true}).waitFor()
    await pickerTree.locator('.organization-tree-choice').filter({hasText: '同名部门'}).first().locator('input[type="checkbox"]').check()
    await pickerTree.getByRole('button', {name: `展开${rootB.name}`, exact: true}).click()
    await pickerTree.locator('.organization-tree-choice').filter({hasText: duplicateBranch.name}).nth(1).locator('input[type="checkbox"]').check()
    const selectionIds = [rootA.id, branchNodes[0].id, duplicateBranch.id]
    const confirmWritesBefore = writes.filter(w => ['/role-assignments/batch', '/resource-bundle-grants/batch'].includes(w.path) && w.method === 'POST').length
    await captureOrganizationPickerViewport(orgPickerDialog, 1440, 'organization-picker-dialog-1440.png')
    await captureOrganizationPickerViewport(orgPickerDialog, 390, 'organization-picker-dialog-390.png')
    await page.setViewportSize({width: 1440, height: 1000})
    pass('organization-picker-dialog-fits-desktop-and-mobile-viewports')
    await orgPickerDialog.getByRole('button', {name: '确认选择', exact: true}).click()
    await orgPickerDialog.waitFor({state: 'detached'})
    assert.equal(writes.filter(w => ['/role-assignments/batch', '/resource-bundle-grants/batch'].includes(w.path) && w.method === 'POST').length, confirmWritesBefore, 'confirming the picker only updates its parent form')
    assert.equal(await roleForm.locator('input[type="radio"][value="SELF"]').isChecked(), true, 'organization role scope defaults to SELF')
    await choose('选择平台角色', '合成分析角色')
    await roleForm.getByRole('button', {name: '确认分配角色', exact: true}).click()
    const roleBatchWrites = writes.filter(w => w.path === '/role-assignments/batch' && w.method === 'POST')
    assert.equal(roleBatchWrites.length, 1, 'saving the parent form sends one role batch')
    assert.deepEqual(roleBatchWrites[0].body.subjectIds, selectionIds)
    assert.equal(roleBatchWrites[0].body.orgScope, 'SELF')
    pass('organization-role-save-sends-one-self-batch-with-complete-selection')

    await page.getByRole('button', {name: '添加角色分配', exact: true}).click()
    const individualOrgRole = page.getByRole('dialog', {name: '配置角色'})
    await individualOrgRole.getByRole('combobox', {name: '分配对象类型'}).click()
    await page.getByRole('option', {name: '指定人员', exact: true}).click()
    const individualOrgRolePicker = individualOrgRole.locator('.person-picker')
    await individualOrgRolePicker.getByRole('button', {name: '筛选组织', exact: true}).waitFor()
    await choosePersonOrganization(individualOrgRolePicker, rootA.name)
    await individualOrgRolePicker.getByRole('button', {name: '用户中心', exact: true}).click()
    await individualOrgRolePicker.locator('select').selectOption('userName')
    await individualOrgRolePicker.locator('input').fill('fixture.user')
    await individualOrgRolePicker.getByRole('button', {name: '搜索', exact: true}).click()
    await individualOrgRolePicker.locator('.person-picker-option').filter({hasText: '合成验收用户'}).waitFor()
    const orgRolePersonQuery = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.q === 'fixture.user').at(-1)
    assert.equal(orgRolePersonQuery?.query.orgId, rootA.id)
    await individualOrgRole.getByRole('button', {name: '取消', exact: true}).click()
    await page.getByRole('dialog', {name: '保留未保存的更改？'}).getByRole('button', {
        name: '放弃修改',
        exact: true
    }).click()
    await individualOrgRole.waitFor({state: 'detached'})
    pass('organization-role-individual-person-picker-is-scoped')

    await page.getByRole('button', {name: '添加角色分配', exact: true}).click()
    const disabledPickerForm = page.getByRole('dialog', {name: '配置角色'})
    await disabledPickerForm.getByRole('combobox', {name: '分配对象类型'}).click()
    await page.getByRole('option', {name: '指定人员', exact: true}).click()
    const disabledPersonPicker = disabledPickerForm.locator('.person-picker')
    await choosePersonOrganization(disabledPersonPicker, rootA.name)
    await disabledPersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    await disabledPersonPicker.locator('select').first().selectOption('userName')
    await disabledPersonPicker.locator('input').first().fill('fixture.user')
    await disabledPersonPicker.getByRole('button', {name: '搜索', exact: true}).click()
    await disabledPersonPicker.locator('.person-picker-option').filter({hasText: '合成验收用户'}).click()
    await disabledPickerForm.getByRole('combobox', {name: '选择平台角色'}).click()
    await page.getByRole('option', {name: '合成分析角色', exact: true}).click()
    roleSaveGate = createPickerGate()
    const roleSave = page.waitForResponse(response => {
        const url = new URL(response.url())
        return url.pathname === '/api/role-assignments' && response.request().method() === 'POST'
    })
    await disabledPickerForm.getByRole('button', {name: '确认分配角色', exact: true}).click()
    await roleSaveGate.started
    assert.equal(await disabledPersonPicker.getByRole('button', {name: '筛选组织', exact: true}).isDisabled(), true)
    assert.equal(await disabledPersonPicker.getByRole('button', {name: '清除组织', exact: true}).isDisabled(), true)
    assert.equal(await disabledPersonPicker.getByRole('button', {name: '用户中心', exact: true}).isDisabled(), true)
    roleSaveGate.release()
    await roleSave
    await disabledPickerForm.waitFor({state: 'detached'})
    pass('person-picker-disabled-state-disables-organization-and-clear-controls')

    await page.getByRole('button', {name: '直接资源包记录', exact: true}).click()
    await page.getByRole('button', {name: '追加资源包', exact: true}).click()
    const bundleForm = page.getByRole('dialog', {name: '追加资源包'})
    const bundlePickerTrigger = bundleForm.getByRole('button', {name: '选择组织'})
    await bundlePickerTrigger.click()
    orgPickerDialog = page.getByRole('dialog', {name: '选择组织'})
    pickerTree = orgPickerDialog.locator('.organization-tree')
    await pickerTree.locator('.organization-tree-row').filter({hasText: rootA.name}).first().locator('input[type="checkbox"]').check()
    await pickerTree.getByRole('button', {name: `展开${rootB.name}`, exact: true}).click()
    await pickerTree.locator('.organization-tree-choice').filter({hasText: duplicateBranch.name}).first().locator('input[type="checkbox"]').check()
    const grantSelectionIds = [rootA.id, duplicateBranch.id]
    await orgPickerDialog.getByRole('button', {name: '确认选择', exact: true}).click()
    await orgPickerDialog.waitFor({state: 'detached'})
    assert.equal(writes.filter(w => ['/role-assignments/batch', '/resource-bundle-grants/batch'].includes(w.path) && w.method === 'POST').length, confirmWritesBefore + 1, 'bundle picker confirmation still sends no request')
    assert.equal(await bundleForm.locator('input[type="radio"][value="SELF"]').isChecked(), true, 'resource bundle scope defaults to SELF')
    await bundleForm.locator('input[type="radio"][value="SUBTREE"]').check()
    await bundleForm.getByRole('button', {name: '确认追加资源包', exact: true}).click()
    const bundleBatchWrites = writes.filter(w => w.path === '/resource-bundle-grants/batch' && w.method === 'POST')
    assert.equal(bundleBatchWrites.length, 1, 'saving the parent form sends one resource bundle batch')
    assert.deepEqual(bundleBatchWrites[0].body.subjectIds, grantSelectionIds)
    assert.equal(bundleBatchWrites[0].body.orgScope, 'SUBTREE')
    pass('organization-bundle-save-sends-one-subtree-batch-with-complete-selection')

    await page.getByRole('button', {name: '组织人员', exact: true}).click()
    const userHubQueriesBeforeExplicitSearch = requests.filter(r => r.path === '/identity/users' && r.query.source === 'userhub').length
    await page.getByRole('button', {name: '用户中心', exact: true}).click()
    assert.equal(requests.filter(r => r.path === '/identity/users' && r.query.source === 'userhub').length, userHubQueriesBeforeExplicitSearch, 'no remote user query before explicit search')
    await page.getByRole('button', {name: '查询字段'}).count().then(count => {
        if (count) return
    })
    const fieldSelect = page.locator('.main-panel select').first()
    await choose('查询字段', '账号')
    const peopleSearch = page.getByRole('textbox', {name: '搜索组织人员'})
    await peopleSearch.fill('fixture.user')
    await page.waitForTimeout(300)
    let latestUserQuery = requests.filter(r => r.path === '/identity/users' && r.query.source === 'userhub').at(-1)
    assert.equal(latestUserQuery?.query.searchBy, 'userName')
    assert.equal(latestUserQuery?.query.q, 'fixture.user')
    assert.ok(latestUserQuery?.query.page && latestUserQuery?.query.pageSize)
    await page.locator('.main-panel tbody tr').filter({hasText: '合成验收用户'}).waitFor()
    pass('userhub-search-by-username-with-pagination')
    await choose('查询字段', '用户 ID')
    await peopleSearch.fill('uh-user-001')
    await page.waitForTimeout(300)
    latestUserQuery = requests.filter(r => r.path === '/identity/users' && r.query.source === 'userhub').at(-1)
    assert.equal(latestUserQuery?.query.searchBy, 'userId')
    await page.getByRole('button', {name: '同步部门'}).click()
    await page.getByText(/部门同步完成/).waitFor()
    assert.ok(writes.some(w => w.path === '/identity/organizations/sync' && w.method === 'POST'))
    pass('department-sync-action')

    await page.getByRole('button', {name: '已同步人员', exact: true}).click()
    await page.locator('.main-panel tbody tr').filter({hasText: '合成验收用户'}).getByRole('button', {name: '刷新资料'}).click()
    assert.ok(writes.some(w => w.path === '/identity/users/uh-user-001/refresh' && w.method === 'POST'))
    pass('person-refresh-action')

    await page.locator('.main-panel tbody tr').filter({hasText: '合成验收用户'}).getByRole('button', {name: '追加资源包'}).click()
    const grantForm = page.locator('form.assignment-form')
    await grantForm.locator('.person-picker').getByRole('button', {name: '用户中心', exact: true}).click()
    await grantForm.locator('.person-picker').locator('select').selectOption('userName')
    await grantForm.locator('.person-picker input').fill('fixture.user')
    await grantForm.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await grantForm.locator('.person-picker-option').filter({hasText: '合成验收用户'}).click()
    await choose('选择追加资源包', '合成项目包')
    await grantForm.getByLabel('使用').check().catch(() => {
    })
    await page.getByRole('button', {name: '确认追加资源包'}).waitFor()
    assert.equal(await page.getByRole('button', {name: '确认追加资源包'}).isEnabled(), true, 'authorization form must have a valid selected person, bundle and action')
    const writesBeforeSearch = writes.filter(w => ['/resource-bundle-grants', '/role-assignments'].includes(w.path) && w.method === 'POST').length
    pickerFailOnce = true
    await grantForm.locator('.person-picker input').fill('fixture.user')
    await grantForm.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await grantForm.locator('.person-picker .error-state').waitFor()
    assert.match(await grantForm.locator('.person-picker .error-state').innerText(), /合成用户中心暂时不可用/)
    assert.equal(await page.getByRole('button', {name: '确认追加资源包'}).isEnabled(), true)
    assert.equal(writes.filter(w => ['/resource-bundle-grants', '/role-assignments'].includes(w.path) && w.method === 'POST').length, writesBeforeSearch)
    pass('picker-search-error-visible-with-valid-authorization-target')
    await grantForm.locator('.person-picker').getByRole('button', {name: '重试', exact: true}).click()
    await grantForm.locator('.person-picker-option').filter({hasText: '合成验收用户'}).waitFor()
    assert.equal(writes.filter(w => ['/resource-bundle-grants', '/role-assignments'].includes(w.path) && w.method === 'POST').length, writesBeforeSearch, 'retry must not submit a valid authorization form')
    pass('picker-retry-does-not-submit-authorization-form')
    await grantForm.locator('.person-picker input').fill('fixture.user')
    await grantForm.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => ['/resource-bundle-grants', '/role-assignments'].includes(w.path) && w.method === 'POST').length, writesBeforeSearch, 'nested picker search must not submit authorization form')
    pass('picker-search-does-not-submit-authorization-form')
    await grantForm.locator('.person-picker input').press('Enter')
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => ['/resource-bundle-grants', '/role-assignments'].includes(w.path) && w.method === 'POST').length, writesBeforeSearch, 'picker Enter must not submit authorization form')
    pass('picker-enter-does-not-submit-authorization-form')
    const bundleWritesBeforeExplicitSave = writes.filter(w => w.path === '/resource-bundle-grants' && w.method === 'POST').length
    await grantForm.getByRole('button', {name: '确认追加资源包', exact: true}).click()
    assert.equal(writes.filter(w => w.path === '/resource-bundle-grants' && w.method === 'POST').length, bundleWritesBeforeExplicitSave + 1)
    pass('explicit-authorization-save-produces-one-post')

    await page.goto(`${origin}/resource-bundles`)
    await page.getByRole('heading', {name: '资源包与分配'}).waitFor()
    assert.equal(await page.getByRole('button', {name: /旧身份|模拟身份/, exact: false}).count(), 0)
    pass('resource-bundle-route-and-no-legacy-identity-entry')
    await page.getByRole('button', {name: '分配资源包', exact: true}).click()
    const bundleGrant = page.locator('form.bundle-grant-form')
    await bundleGrant.locator('input[type="radio"][value="USER"]').check()
    const bundlePersonPicker = bundleGrant.locator('.person-picker')
    await bundlePersonPicker.getByRole('button', {name: '筛选组织', exact: true}).waitFor()
    await choosePersonOrganization(bundlePersonPicker, rootA.name)
    await bundlePersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    await bundleGrant.locator('.person-picker select').first().selectOption('userName')
    await bundleGrant.locator('.person-picker input').fill('fixture.user')
    await bundleGrant.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await bundleGrant.locator('.person-picker-option').filter({hasText: '合成验收用户'}).click()
    const bundleScopedRequest = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.q === 'fixture.user').at(-1)
    assert.equal(bundleScopedRequest?.query.orgId, rootA.id)
    pass('resource-bundle-person-picker-is-scoped')
    const bundleGrantWritesBefore = writes.filter(w => w.path === '/resource-bundle-grants' && w.method === 'POST').length
    assert.equal(await page.getByRole('button', {name: '确认分配', exact: true}).isEnabled(), true)
    await bundleGrant.locator('.person-picker input').fill('fixture.user')
    await bundleGrant.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => w.path === '/resource-bundle-grants' && w.method === 'POST').length, bundleGrantWritesBefore)
    await bundleGrant.locator('.person-picker input').press('Enter')
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => w.path === '/resource-bundle-grants' && w.method === 'POST').length, bundleGrantWritesBefore)
    await page.getByRole('button', {name: '确认分配', exact: true}).click()
    assert.equal(writes.filter(w => w.path === '/resource-bundle-grants' && w.method === 'POST').length, bundleGrantWritesBefore + 1)
    pass('resource-bundle-picker-search-enter-safe-explicit-save-only')
    await page.goto(`${origin}/roles`)
    await page.getByRole('heading', {name: '平台角色'}).waitFor()
    await page.getByRole('button', {name: '分配人员'}).first().click()
    const roleAssignment = page.locator('form.role-form').last()
    const rolePersonPicker = roleAssignment.locator('.person-picker')
    const roleOrganizationSelector = rolePersonPicker.getByRole('button', {name: '筛选组织', exact: true})
    await roleOrganizationSelector.waitFor()
    assert.ok(await roleOrganizationSelector.evaluate(element => {
        const tabs = element.closest('.person-picker')?.querySelector('.person-picker-tabs')
        return Boolean(tabs && element.compareDocumentPosition(tabs) & Node.DOCUMENT_POSITION_FOLLOWING)
    }), 'organization selection must appear before person source tabs')
    pass('role-person-picker-organization-before-source-tabs')
    await rolePersonPicker.locator('.person-picker-option').first().waitFor()
    for (const theme of ['light', 'dark']) {
        await page.evaluate(theme => {
            document.documentElement.dataset.theme = theme
        }, theme)
        for (const width of [1440, 390, 360]) {
            await page.setViewportSize({width, height: 1000})
            const layout = await rolePersonPicker.evaluate(element => ({
                overflow: element.scrollWidth > element.clientWidth,
                sections: [...element.querySelectorAll('.person-picker-toolbar, .person-picker-search, .pagination')]
                    .map(section => ({name: section.className, overflow: section.scrollWidth > section.clientWidth}))
            }))
            assert.equal(await rolePersonPicker.getByRole('combobox', {
                name: '每页条数',
                exact: true
            }).isVisible(), true, 'page size control stays visible in the compact footer')
            assert.ok(await rolePersonPicker.locator('.pagination .ui-select-value').evaluate(element => element.scrollWidth <= element.clientWidth), 'page size text stays readable without truncation')
            assert.equal(layout.overflow, false, `person picker overflows at ${width}px in ${theme}`)
            assert.ok(layout.sections.every(section => !section.overflow), `person picker controls overflow: ${JSON.stringify(layout)}`)
            await rolePersonPicker.screenshot({
                path: path.join(output, `person-picker-${width}-${theme}.png`),
                animations: 'disabled'
            })
            pass(`person-picker-layout-${width}-${theme}`)
        }
    }
    await page.setViewportSize({width: 1440, height: 1000})
    await page.evaluate(() => {
        document.documentElement.dataset.theme = 'light'
    })
    const beforeRoleOrganizationChoice = requests.length
    await choosePersonOrganization(rolePersonPicker, rootA.name, true)
    const localScopedRequest = requests.slice(beforeRoleOrganizationChoice).find(item => item.path === '/identity/users' && !item.query.source)
    assert.ok(localScopedRequest, 'organization selection reloads the local people source')
    assert.equal(localScopedRequest.query.orgId, rootA.id)
    assert.equal(localScopedRequest.query.page, '1')
    assert.equal(localScopedRequest.query.pageSize, '8')
    assert.equal('orgIds' in localScopedRequest.query, false)
    await rolePersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    await roleAssignment.locator('.person-picker select').first().selectOption('userName')
    await roleAssignment.locator('.person-picker input').fill('fixture.user')
    await roleAssignment.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await roleAssignment.locator('.person-picker-option').filter({hasText: '合成验收用户'}).click()
    const roleScopedRequest = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.q === 'fixture.user').at(-1)
    assert.ok(roleScopedRequest, 'role person search must call the synthetic people endpoint')
    assert.equal(roleScopedRequest.query.orgId, rootA.id)
    assert.equal(Object.keys(roleScopedRequest.query).filter(key => key === 'orgId').length, 1)
    assert.equal('orgIds' in roleScopedRequest.query, false)
    assert.equal(roleScopedRequest.query.page, '1')
    assert.equal(roleScopedRequest.query.pageSize, '8')
    const requestsBeforeClearingPersonOrganization = requests.length
    await rolePersonPicker.getByRole('button', {name: '清除组织', exact: true}).click()
    assert.equal(await rolePersonPicker.locator('.person-picker-selected').count(), 0, 'clearing organization clears the selected person')
    assert.equal(await roleAssignment.getByRole('button', {name: '确认分配', exact: true}).isEnabled(), false)
    const unscopedRequest = requests.slice(requestsBeforeClearingPersonOrganization).filter(item => item.path === '/identity/users' && !item.query.orgId).at(-1)
    assert.ok(unscopedRequest, 'clearing organization reloads people using the server default scope')
    assert.equal('orgId' in unscopedRequest.query, false)
    assert.equal('orgIds' in unscopedRequest.query, false)
    pass('person-picker-clear-removes-selection-and-keeps-server-default-scope')
    await choosePersonOrganization(rolePersonPicker, rootA.name)
    await rolePersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    await rolePersonPicker.locator('select').first().selectOption('userName')
    await rolePersonPicker.locator('input').first().fill('fixture.user')
    await rolePersonPicker.getByRole('button', {name: '搜索', exact: true}).click()
    await rolePersonPicker.locator('.person-picker-option').filter({hasText: '合成验收用户'}).click()
    await choosePersonOrganization(rolePersonPicker, rootB.name)
    assert.equal(await rolePersonPicker.locator('.person-picker-selected').count(), 0, 'changing organization clears the selected person')
    assert.equal(await roleAssignment.getByRole('button', {name: '确认分配', exact: true}).isEnabled(), false)
    const switchedRequest = requests.filter(item => item.path === '/identity/users' && item.query.orgId === rootB.id).at(-1)
    assert.equal(switchedRequest?.query.page, '1', 'changing organization resets the people page')
    pass('person-picker-switching-organization-clears-selection-and-page')

    const scopedGate = createPickerGate()
    delayedPickerQueries.set(`late-scope:${rootB.id}`, scopedGate)
    const staleScopeResponse = page.waitForResponse(response => {
        const url = new URL(response.url())
        return url.pathname === '/api/identity/users' && url.searchParams.get('source') === 'userhub' && url.searchParams.get('q') === 'late-scope' && url.searchParams.get('orgId') === rootB.id
    })
    await rolePersonPicker.locator('input').first().fill('late-scope')
    await rolePersonPicker.getByRole('button', {name: '搜索', exact: true}).click()
    await scopedGate.started
    await choosePersonOrganization(rolePersonPicker, rootA.name)
    scopedGate.release()
    await staleScopeResponse
    await page.waitForTimeout(80)
    assert.equal(await rolePersonPicker.locator('.person-picker-option').count(), 0, 'late list from the previous organization scope must not reappear')
    delayedPickerQueries.delete(`late-scope:${rootB.id}`)
    pass('person-picker-organization-switch-ignores-late-previous-scope-list')

    await rolePersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    await roleAssignment.locator('.person-picker select').first().selectOption('userName')
    await roleAssignment.locator('.person-picker input').fill('fixture.user')
    await roleAssignment.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await roleAssignment.locator('.person-picker-option').filter({hasText: '合成验收用户'}).click()
    assert.equal(await roleAssignment.getByRole('button', {name: '确认分配', exact: true}).isEnabled(), true)
    const roleWritesBefore = writes.filter(w => w.path === '/role-assignments' && w.method === 'POST').length
    await roleAssignment.locator('.person-picker input').fill('fixture.user')
    await roleAssignment.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => w.path === '/role-assignments' && w.method === 'POST').length, roleWritesBefore)
    await roleAssignment.locator('.person-picker input').press('Enter')
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => w.path === '/role-assignments' && w.method === 'POST').length, roleWritesBefore)
    await rolePersonPicker.getByRole('button', {name: '本地已同步', exact: true}).click()
    await rolePersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    const rolePickerInput = rolePersonPicker.locator('input').first()
    for (const query of ['late-success', 'late-error']) {
        const gate = createPickerGate()
        delayedPickerQueries.set(query, gate)
        const staleResponse = page.waitForResponse(response => {
            const url = new URL(response.url())
            return url.pathname === '/api/identity/users' && url.searchParams.get('source') === 'userhub' && url.searchParams.get('q') === query
        })
        await rolePickerInput.fill(query)
        await rolePersonPicker.getByRole('button', {name: '搜索', exact: true}).click()
        await gate.started
        await rolePickerInput.fill('')
        await rolePickerInput.press('Enter')
        const writesBeforeStaleResponse = writes.length
        gate.release()
        await staleResponse
        await rolePersonPicker.getByText('输入姓名、账号、工号或真实用户 ID 后搜索；不会自动查询全员。').waitFor()
        assert.equal(await rolePersonPicker.locator('.person-picker-option').count(), 0, `${query} response must not restore stale results after clearing and pressing Enter`)
        assert.equal(await rolePersonPicker.locator('.error-state').count(), 0, `${query} response must not restore a stale error after clearing and pressing Enter`)
        assert.equal(writes.length, writesBeforeStaleResponse, `${query} search cancellation must not produce a POST`)
        delayedPickerQueries.delete(query)
        pass(`person-picker-cleared-enter-ignores-late-${query}`)
    }
    await roleAssignment.getByRole('button', {name: '确认分配', exact: true}).click()
    assert.equal(writes.filter(w => w.path === '/role-assignments' && w.method === 'POST').length, roleWritesBefore + 1)
    pass('role-picker-search-and-enter-safe-explicit-save-only')
    await page.goto(`${origin}/organization`)
    await page.getByRole('button', {name: '直接资源包记录', exact: true}).click()
    await page.locator('.main-panel tbody tr').first().waitFor()
    assert.ok((await page.locator('.main-panel tbody tr').first().innerText()).includes('合成验收用户'))
    assert.ok(requests.some(r => r.path === '/identity/users/lookup' && (r.query.ids || '').includes('uh-user-001')))
    await page.getByRole('button', {name: '下一页'}).click()
    await page.locator('.main-panel tbody tr').first().waitFor()
    assert.ok((await page.locator('.main-panel tbody tr').first().innerText()).includes('模拟人员19'))
    await page.locator('.main-panel tbody tr').filter({hasText: deepOwner.name}).waitFor()
    assert.ok(organizationRequests.some(r => r.path === '/identity/organizations/lookup' && (r.query.ids || '').includes(deepOwner.id)), 'paged direct grants resolve the deep organization name')
    pass('organization-direct-grant-pages-resolve-person-and-deep-organization-names')
    await page.goto(`${origin}/operations`)
    await page.getByRole('heading', {name: '运行与治理'}).waitFor()
    await page.getByRole('button', {name: '用量账本', exact: true}).click()
    delayFirstQuotaLookup = true
    await page.getByRole('button', {name: '运行追踪', exact: true}).click()
    await page.getByRole('button', {name: '用量账本', exact: true}).click()
    await page.locator('.governance-main tbody tr').first().waitFor()
    await page.waitForTimeout(800)
    assert.ok((await page.locator('.governance-main tbody tr').first().innerText()).includes('运行人员01'))
    pass('operations-stale-lookup-does-not-overwrite-current-page')
    await page.getByRole('button', {name: '筛选组织', exact: true}).click()
    const governanceOrgDialog = page.getByRole('dialog', {name: '筛选组织', exact: true})
    await governanceOrgDialog.getByRole('textbox', {name: '搜索组织'}).fill(rootA.name)
    await governanceOrgDialog.getByRole('button', {name: '搜索', exact: true}).click()
    await governanceOrgDialog.locator('.organization-picker-results .organization-picker-option').filter({hasText: rootA.name}).click()
    await governanceOrgDialog.getByRole('button', {name: '确认选择', exact: true}).click()
    await page.getByRole('button', {name: '应用筛选', exact: true}).click()
    await page.getByRole('button', {name: '选择筛选用户', exact: true}).click()
    const governancePersonDialog = page.getByRole('dialog', {name: '选择筛选用户', exact: true})
    const governancePersonPicker = governancePersonDialog.locator('.person-picker')
    assert.equal(await governancePersonPicker.getByRole('button', {
        name: '筛选组织',
        exact: true
    }).count(), 0, 'governance passes its existing organization filter into PersonPicker without a duplicate internal selector')
    await governancePersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    await governancePersonPicker.locator('select').first().selectOption('userName')
    await governancePersonPicker.locator('input').fill('fixture.user')
    await governancePersonPicker.getByRole('button', {name: '搜索', exact: true}).click()
    await governancePersonPicker.locator('.person-picker-option').filter({hasText: '合成验收用户'}).waitFor()
    const governanceScopedRequest = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.q === 'fixture.user').at(-1)
    assert.equal(governanceScopedRequest?.query.orgId, rootA.id)
    await page.keyboard.press('Escape')
    await governancePersonDialog.waitFor({state: 'detached'})
    pass('operations-reuses-external-organization-filter-without-duplicate')
    await page.getByRole('button', {name: '配额规则', exact: true}).click()
    await page.getByRole('button', {name: '新建配额', exact: true}).waitFor()
    await page.getByRole('button', {name: '新建配额', exact: true}).click()
    const quota = page.locator('form').filter({has: page.getByRole('button', {name: '保存', exact: true})}).last()
    await quota.getByRole('combobox').first().click()
    await page.getByRole('option', {name: '指定用户', exact: true}).click()
    const quotaPersonPicker = quota.locator('.person-picker')
    await quotaPersonPicker.getByRole('button', {name: '筛选组织', exact: true}).waitFor()
    await choosePersonOrganization(quotaPersonPicker, rootA.name)
    await quotaPersonPicker.getByRole('button', {name: '用户中心', exact: true}).click()
    const input = quota.locator('.person-picker input')
    await quota.locator('.person-picker select').first().selectOption('userName')
    await input.fill('fixture.user')
    await quota.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await quota.locator('.person-picker-option').filter({hasText: '合成验收用户'}).click()
    const quotaScopedRequest = requests.filter(item => item.path === '/identity/users' && item.query.source === 'userhub' && item.query.q === 'fixture.user').at(-1)
    assert.equal(quotaScopedRequest?.query.orgId, rootA.id)
    pass('operations-quota-person-picker-is-scoped')
    const quotaWritesBefore = writes.filter(w => w.path === '/operations/quotas' && w.method === 'POST').length
    assert.equal(await quota.getByRole('button', {
        name: '保存',
        exact: true
    }).isEnabled(), true, 'quota save button must be enabled before nested search')
    pickerFailOnce = true
    await input.fill('fixture.user')
    await quota.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await quota.locator('.person-picker .error-state').waitFor()
    assert.equal(await quota.getByRole('button', {name: '保存', exact: true}).isEnabled(), true)
    assert.equal(writes.filter(w => w.path === '/operations/quotas' && w.method === 'POST').length, quotaWritesBefore)
    await quota.locator('.person-picker').getByRole('button', {name: '重试', exact: true}).click()
    await quota.locator('.person-picker-option').filter({hasText: '合成验收用户'}).waitFor()
    assert.equal(writes.filter(w => w.path === '/operations/quotas' && w.method === 'POST').length, quotaWritesBefore, 'retry must not submit a valid quota form')
    pass('picker-retry-does-not-submit-quota-form')
    await input.fill('fixture.user')
    await quota.locator('.person-picker').getByRole('button', {name: '搜索', exact: true}).click()
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => w.path === '/operations/quotas' && w.method === 'POST').length, quotaWritesBefore)
    pass('picker-search-does-not-submit-quota-form')
    await input.press('Enter')
    await page.waitForTimeout(100)
    assert.equal(writes.filter(w => w.path === '/operations/quotas' && w.method === 'POST').length, quotaWritesBefore)
    pass('picker-enter-does-not-submit-quota-form')
    await quota.getByRole('button', {name: '保存', exact: true}).click()
    assert.equal(writes.filter(w => w.path === '/operations/quotas' && w.method === 'POST').length, quotaWritesBefore + 1)
    pass('explicit-quota-save-produces-one-post')

    await page.goto(`${origin}/agents?resource=resource-fixture`)
    const agentEditor = page.getByRole('dialog', {name: '配置 · 合成项目助手'})
    await agentEditor.waitFor()
    await agentEditor.locator('.organization-picker-summary').filter({hasText: deepOwner.name}).waitFor()
    assert.ok(organizationRequests.some(r => r.path === '/identity/organizations/lookup' && (r.query.ids || '').includes(deepOwner.id)), 'deep owner organization is resolved by ID lookup')
    const writesBeforeOwnerCancel = writes.length
    await agentEditor.getByRole('button', {name: '取消', exact: true}).click()
    await agentEditor.waitFor({state: 'detached'})
    assert.equal(writes.length, writesBeforeOwnerCancel, 'closing the owner editor without saving does not persist changes')
    pass('deep-owner-organization-echo-and-cancel-without-write')

    for (const width of [1440, 390]) {
        await page.setViewportSize({width, height: 900})
        for (const [route, title] of [['/organization', '组织与授权'], ['/roles', '平台角色'], ['/resource-bundles', '资源包与分配'], ['/operations', '运行与治理']]) {
            await page.goto(`${origin}${route}`)
            await page.getByRole('heading', {name: title}).waitFor()
            const overflow = await page.evaluate(() => document.documentElement.scrollWidth > document.documentElement.clientWidth)
            assert.equal(overflow, false, `${route} horizontal overflow at ${width}px`)
            await page.screenshot({path: path.join(output, `${route.slice(1)}-${width}.png`), fullPage: true})
        }
        pass(`primary-routes-responsive-${width}`)
    }
    assert.deepEqual(external, [], 'external network requests blocked and absent')
    assert.deepEqual(unmatchedApi, [], 'every API request must have a synthetic fixture')
    assert.deepEqual(browserErrors, [])
    assert.equal(expectedBrowserErrors.length, 3, 'two search retries and one stale-response error fixture must appear as expected errors')
    assert.deepEqual(failedRequests, [])
    assert.equal(requests.some(r => r.path.startsWith('/identity/mock-users') || r.path.startsWith('/resource-grants')), false)
    pass('no-browser-errors-failed-requests-or-legacy-api-usage')
} catch (error) {
    failure = error.stack || String(error)
    console.error(failure)
    await page.screenshot({path: path.join(output, 'failure.png'), fullPage: true}).catch(() => {
    })
} finally {
    const after = await sourceHashes()
    const report = {
        date: new Intl.DateTimeFormat('en-CA', {timeZone: 'Asia/Shanghai'}).format(new Date()),
        origin,
        sourceHashesBefore: before,
        sourceHashesAfter: after,
        sourceUnchanged: JSON.stringify(before) === JSON.stringify(after),
        checks,
        failed: failure || null,
        requests,
        responses,
        writes,
        loginPayloads,
        lookupFixtures,
        organizationRequests,
        unmatchedApi,
        external,
        browserErrors,
        expectedBrowserErrors,
        failedRequests
    }
    await fs.writeFile(path.join(output, 'report.json'), `${JSON.stringify(report, null, 2)}\n`)
    await browser.close()
    await new Promise(resolve => server.close(resolve))
}
if (failure) process.exitCode = 1
else console.log(`USERHUB_BROWSER_PASSED checks=${checks.length}`)
