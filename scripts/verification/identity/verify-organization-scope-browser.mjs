import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import http from 'node:http'
import path from 'node:path'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const evidence = path.resolve(root, process.env.ORGANIZATION_SCOPE_BROWSER_EVIDENCE_DIR || 'evidence/platform-admin-20261104/organization-scope/frontend')
const dist = path.join(root, 'web/dist')
await fs.mkdir(evidence, {recursive: true})
const require = createRequire(import.meta.url), {chromium} = require(process.env.PLAYWRIGHT_MODULE || 'playwright')
const phase = process.env.ORGANIZATION_SCOPE_PHASE || 'green'
const orgs = {
    deep: {
        id: 'org-deep',
        name: '成员所在部门',
        parentId: 'physical-parent',
        type: 'DEPARTMENT',
        hasChildren: true,
        path: [{id: 'company', name: '集团总部'}, {id: 'division', name: '事业部'}, {
            id: 'org-deep',
            name: '成员所在部门'
        }]
    },
    child: {
        id: 'org-subteam',
        name: '项目子组',
        parentId: 'org-deep',
        type: 'DEPARTMENT',
        hasChildren: false,
        path: [{id: 'company', name: '集团总部'}, {id: 'division', name: '事业部'}, {
            id: 'org-deep',
            name: '成员所在部门'
        }, {id: 'org-subteam', name: '项目子组'}]
    },
    second: {
        id: 'org-second',
        name: '第二授权组织',
        parentId: '',
        type: 'DEPARTMENT',
        hasChildren: false,
        path: [{id: 'org-second', name: '第二授权组织'}]
    },
    outside: {
        id: 'org-outside',
        name: '无关分公司',
        parentId: '',
        type: 'DEPARTMENT',
        hasChildren: false,
        path: [{id: 'org-outside', name: '无关分公司'}]
    },
}
const menus = [['/workbench', '默认聊天'], ['/resources', '资源与应用'], ['/organization', '组织与授权'], ['/resource-bundles', '资源包与分配'], ['/operations', '运行与治理'], ['/api-keys', '开放 API Key'], ['/roles', '平台角色']].map(([to, label], i) => ({
    id: `menu-${i}`,
    to,
    label,
    icon: 'Building2',
    groupId: 'platform',
    groupLabel: '平台'
}))
const actors = {
    member: {
        userId: 'fixture-member',
        displayName: '合成普通成员',
        platformAdmin: false,
        orgIds: ['org-deep', 'org-second'],
        roles: ['MEMBER'],
        roleNames: {MEMBER: '普通成员'},
        capabilities: ['RESOURCE_CREATE', 'AUTHORIZATION_ASSIGN', 'BUNDLE_MANAGE']
    },
    empty: {
        userId: 'fixture-empty',
        displayName: '无组织成员',
        platformAdmin: false,
        orgIds: [],
        roles: ['MEMBER'],
        roleNames: {MEMBER: '普通成员'},
        capabilities: ['RESOURCE_CREATE']
    },
    admin: {
        userId: 'fixture-admin',
        displayName: '合成管理员',
        platformAdmin: true,
        orgIds: [],
        roles: ['ADMIN'],
        roleNames: {ADMIN: '平台管理员'},
        capabilities: []
    },
}
const requests = [], writes = [], unmatchedApi = [], external = [], browserErrors = [], checks = []
let activeActor = actors.member, server, browser, page, exitCode = 0, failure = ''
let lookupFailure, expectedForbiddenConsoleErrors = 0, expectedLookupFailureConsoleErrors = 0
const pass = name => {
    checks.push(name);
    console.log(`PASS ${name}`)
}
const pageResult = (items, q) => {
    const page = Number(q.get('page') || 1), pageSize = Number(q.get('pageSize') || 13), start = (page - 1) * pageSize;
    return {
        items: items.slice(start, start + pageSize),
        total: items.length,
        page,
        pageSize,
        totalPages: Math.ceil(items.length / pageSize)
    }
}
const memberOrgs = () => activeActor.platformAdmin ? Object.values(orgs) : activeActor.orgIds.flatMap(id => id === 'org-deep' ? [orgs.deep, orgs.child] : id === 'org-second' ? [orgs.second] : [])

function fixture(url, method, body) {
    const pathname = url.pathname.slice(4), q = url.searchParams, member = memberOrgs()
    if (method === 'GET' && pathname === '/auth/me') return activeActor
    if (method === 'GET' && pathname === '/navigation') return {catalog: menus, menuIds: menus.map(item => item.id)}
    if (method === 'GET' && pathname === '/identity/organizations/lookup') {
        const ids = (q.get('ids') || '').split(',').filter(Boolean),
            found = ids.map(id => member.find(org => org.id === id)).filter(Boolean)
        if (lookupFailure && ids.includes(lookupFailure.id)) return {
            status: lookupFailure.status,
            body: {code: lookupFailure.code, message: '合成组织名称查询失败'}
        }
        return found.length === ids.length ? found : {
            status: 403,
            body: {code: 'PERMISSION_DENIED', message: '组织超出当前授权范围'}
        }
    }
    if (method === 'GET' && pathname === '/identity/organizations') {
        let rows = member
        if (q.has('q')) rows = rows.filter(item => `${item.name} ${item.id} ${item.path.map(part => part.name).join(' ')}`.toLocaleLowerCase().includes((q.get('q') || '').toLocaleLowerCase()))
        else if (q.has('parentId')) rows = rows.filter(item => item.parentId === q.get('parentId'))
        else rows = rows.filter(item => item.id === 'org-deep' || item.id === 'org-second' || item.id === 'org-outside')
        return pageResult(rows, q)
    }
    if (method === 'GET' && pathname === '/resources') return pageResult([], q)
    if (method === 'GET' && pathname === '/resources/facets') return {
        categories: [],
        tags: [],
        providers: [],
        protocols: []
    }
    if (method === 'POST' && pathname === '/resources') return {
        id: 'skill-fixture',
        type: 'SKILL',
        name: body.name,
        description: '',
        ownerOrgId: body.ownerOrgId,
        status: 'DRAFT',
        recordVersion: 1,
        config: {},
        bindings: [],
        actions: ['VIEW', 'EDIT']
    }
    if (method === 'POST' && pathname === '/skills/import') return {resourceId: 'skill-fixture'}
    if (method === 'GET' && pathname === '/operations/overview') return {summary: {}, trend: [], modelRanking: []}
    if (method === 'GET' && pathname === '/operations/quotas') return pageResult([{
        id: 'quota-subtree',
        subjectType: 'ORG',
        subjectId: 'org-outside',
        orgScope: 'SUBTREE',
        period: 'DAY',
        enabled: true,
        enforcement: 'BLOCK'
    }], q)
    if (method === 'GET' && pathname === '/api-keys') return pageResult([], q)
    if (method === 'GET' && pathname === '/api-keys/scopes') return []
    if (method === 'GET' && pathname === '/resource-bundles') return []
    if (method === 'GET' && pathname === '/roles') return [{
        id: 'role-member',
        code: 'MEMBER',
        name: '普通成员',
        enabled: true,
        systemRole: '',
        capabilities: [],
        bundles: []
    }]
    if (method === 'GET' && pathname === '/role-assignments') return []
    if (method === 'GET' && pathname === '/identity/users') {
        const items = phase === 'readonly-labels' ? [{
            id: 'member-with-outside-org',
            name: '范围外组织成员',
            userName: 'member',
            workNo: '001',
            orgIds: [lookupFailure?.id || 'org-outside'],
            roles: [],
            enabled: true
        }] : []
        return {
            items,
            total: items.length,
            page: 1,
            pageSize: Number(q.get('pageSize') || 20),
            totalPages: items.length ? 1 : 0
        }
    }
    if (method === 'GET' && pathname === '/resource-bundle-grants') return {
        items: [],
        total: 0,
        page: 1,
        pageSize: 20,
        totalPages: 0
    }
    return undefined
}

async function chooseDescendant(pickerDialog) {
    const tree = pickerDialog.locator('.organization-tree')
    await tree.getByRole('button', {name: '展开成员所在部门', exact: true}).click()
    const child = tree.getByRole('button', {name: '项目子组', exact: true})
    await child.waitFor()
    await child.click()
    await pickerDialog.getByRole('button', {name: '确认选择', exact: true}).click()
}

try {
    await fs.access(path.join(dist, 'index.html'))
    server = http.createServer(async (req, res) => {
        const url = new URL(req.url || '/', 'http://127.0.0.1'),
            target = path.resolve(dist, `.${decodeURIComponent(url.pathname)}`),
            file = target.startsWith(`${dist}${path.sep}`) ? target : path.join(dist, 'index.html')
        try {
            const stat = await fs.stat(file).catch(() => undefined),
                actual = stat?.isFile() ? file : path.join(dist, 'index.html'), data = await fs.readFile(actual);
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
    const chrome = process.env.CHROME_PATH || (process.platform === 'darwin' ? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' : undefined)
    browser = await chromium.launch({headless: true, ...(chrome ? {executablePath: chrome} : {channel: 'chrome'})})
    page = await browser.newPage({viewport: {width: 1440, height: 1000}})
    page.on('pageerror', error => browserErrors.push(error.message))
    page.on('console', message => {
        if (message.type() !== 'error') return
        if (message.text() === 'Failed to load resource: the server responded with a status of 403 (Forbidden)' && expectedForbiddenConsoleErrors > 0) {
            expectedForbiddenConsoleErrors--;
            return
        }
        if (message.text() === 'Failed to load resource: the server responded with a status of 500 (Internal Server Error)' && expectedLookupFailureConsoleErrors > 0) {
            expectedLookupFailureConsoleErrors--;
            return
        }
        browserErrors.push(message.text())
    })
    await page.route('**/*', async route => {
        const url = new URL(route.request().url())
        if (url.origin !== origin) {
            external.push(url.href);
            await route.abort();
            return
        }
        if (url.pathname.startsWith('/api/')) {
            const method = route.request().method();
            let body = {};
            try {
                body = route.request().postDataJSON() || {}
            } catch {
            }
            const item = {method, path: url.pathname.slice(4), query: Object.fromEntries(url.searchParams)};
            requests.push(item);
            if (!['GET', 'HEAD'].includes(method)) writes.push({...item, body})
            const result = fixture(url, method, body)
            if (result === undefined) {
                unmatchedApi.push(item);
                await route.fulfill({
                    status: 404,
                    contentType: 'application/json',
                    body: JSON.stringify({message: 'unmatched synthetic API'})
                });
                return
            }
            if (typeof result?.status === 'number' && result.body !== undefined) {
                item.responseStatus = result.status;
                if (item.path === '/identity/organizations/lookup' && result.status === 403 && result.body.code === 'PERMISSION_DENIED') expectedForbiddenConsoleErrors++;
                if (item.path === '/identity/organizations/lookup' && result.status === 500 && result.body.code === 'SYNTHETIC_FAILURE') expectedLookupFailureConsoleErrors++;
                await route.fulfill({
                    status: result.status,
                    contentType: 'application/json',
                    body: JSON.stringify(result.body)
                });
                return
            }
            item.responseStatus = 200
            await route.fulfill({
                status: 200,
                contentType: 'application/json; charset=utf-8',
                body: JSON.stringify(result)
            });
            return
        }
        await route.continue()
    })

    activeActor = actors.member
    if (phase === 'readonly-labels') {
        await page.goto(`${origin}/organization`, {waitUntil: 'networkidle'})
        await page.getByText('范围外组织成员', {exact: true}).waitFor()
        assert.ok(await page.locator('tbody').getByText('org-outside', {exact: true}).count())
        assert.ok(requests.some(item => item.path === '/identity/organizations/lookup' && item.query.ids === 'org-outside' && item.responseStatus === 403), 'out-of-scope label lookup remains a real 403')
        pass('普通成员人员页保留成员并回退显示越权组织 ID')

        await page.goto(`${origin}/operations`, {waitUntil: 'networkidle'})
        await page.getByRole('button', {name: '配额规则', exact: true}).click()
        await page.locator('tbody tr').filter({hasText: 'org-outside'}).waitFor()
        assert.ok(requests.some(item => item.path === '/identity/organizations/lookup' && item.query.ids === 'org-outside' && item.responseStatus === 403), 'SUBTREE quota label lookup remains a real 403')
        pass('普通成员仍可查看 SUBTREE 配额并回退显示主组织 ID')

        lookupFailure = {id: 'org-failure', status: 500, code: 'SYNTHETIC_FAILURE'}
        await page.goto(`${origin}/organization`, {waitUntil: 'networkidle'})
        await page.getByText('合成组织名称查询失败', {exact: true}).waitFor()
        assert.equal(await page.getByText('范围外组织成员', {exact: true}).count(), 0, 'non-permission lookup failures must preserve the people error state')
        assert.ok(requests.some(item => item.path === '/identity/organizations/lookup' && item.query.ids === 'org-failure' && item.responseStatus === 500))
        pass('非权限组织查询失败仍显示人员页错误状态')
    } else {
        await page.goto(`${origin}/resources`, {waitUntil: 'networkidle'})
        await page.getByRole('button', {name: '导入 Skill 包'}).click()
        const skillDialog = page.getByRole('dialog', {name: '导入 Skill ZIP 包'})
        await skillDialog.waitFor()
        if (phase === 'red') {
            await skillDialog.getByRole('combobox', {name: '维护组织'}).click()
            const choices = await page.getByRole('listbox', {name: '维护组织'}).getByRole('option').allTextContents()
            assert.ok(choices.some(value => value.includes('项目子组')), `旧 Skill ZIP 维护组织控件应提供已授权下级组织，实际候选：${choices.join('、')}`)
            pass('旧 Skill ZIP 组织控件可选授权子组织')
        } else {
            await skillDialog.getByRole('button', {name: '维护组织', exact: true}).click()
            const picker = page.getByRole('dialog', {name: '维护组织'})
            await chooseDescendant(picker)
            assert.equal(await skillDialog.locator('.organization-picker-summary').innerText(), '项目子组')
            await skillDialog.getByLabel('新建 Skill 名称').fill('范围内 Skill')
            await skillDialog.locator('input[type="file"]').setInputFiles({
                name: 'fixture.zip',
                mimeType: 'application/zip',
                buffer: Buffer.from('synthetic zip fixture')
            })
            await skillDialog.getByRole('button', {name: '上传并登记'}).click()
            for (let i = 0; i < 40 && !writes.some(item => item.path === '/skills/import'); i++) await page.waitForTimeout(50)
            assert.ok(writes.some(item => item.method === 'POST' && item.path === '/resources' && item.body.ownerOrgId === 'org-subteam'), 'new Skill resource uses the selected authorized child organization')
            assert.ok(writes.some(item => item.method === 'POST' && item.path === '/skills/import'), 'synthetic upload endpoint receives the package')
            pass('Skill ZIP 新建资源可选择并提交授权下级组织')
            await page.screenshot({path: path.join(evidence, 'skill-zip-picker-regular.png'), fullPage: true})

            await page.goto(`${origin}/operations`, {waitUntil: 'networkidle'})
            await page.getByRole('button', {name: '筛选组织', exact: true}).click()
            const operationPicker = page.getByRole('dialog', {name: '筛选组织'})
            await operationPicker.getByRole('textbox', {name: '搜索组织'}).fill('项目子组')
            await operationPicker.getByRole('button', {name: '搜索', exact: true}).click()
            const result = operationPicker.locator('.organization-picker-results .organization-picker-option').filter({hasText: '项目子组'})
            await result.waitFor()
            await result.click()
            await operationPicker.getByRole('button', {name: '确认选择', exact: true}).click()
            for (let i = 0; i < 40 && !requests.some(item => item.path === '/operations/overview' && item.query.orgId === 'org-subteam'); i++) await page.waitForTimeout(50)
            assert.ok(requests.some(item => item.path === '/identity/organizations' && item.query.q === '项目子组'), 'operations selector searches through the shared organization directory')
            assert.ok(requests.some(item => item.path === '/operations/overview' && item.query.orgId === 'org-subteam'), 'operations filter submits only the selected organization ID')
            pass('运行治理组织筛选可搜索并应用范围内下级组织')
            await page.screenshot({path: path.join(evidence, 'operations-filter-regular.png'), fullPage: true})

            activeActor = actors.empty
            await page.goto(`${origin}/resources`, {waitUntil: 'networkidle'})
            await page.getByRole('button', {name: '导入 Skill 包'}).click()
            const emptySkill = page.getByRole('dialog', {name: '导入 Skill ZIP 包'})
            await emptySkill.getByRole('button', {name: '维护组织', exact: true}).click()
            const emptyPicker = page.getByRole('dialog', {name: '维护组织'})
            await emptyPicker.getByText('暂无组织', {exact: true}).waitFor()
            assert.equal(await emptyPicker.locator('.organization-tree-choice').count(), 0)
            pass('无组织成员目录显示空态且没有可选组织')
            await page.screenshot({path: path.join(evidence, 'skill-zip-picker-empty.png'), fullPage: true})

            activeActor = actors.admin
            await page.goto(`${origin}/organization`, {waitUntil: 'networkidle'})
            await page.getByRole('button', {name: '角色分配记录', exact: true}).click()
            await page.getByRole('button', {name: '添加角色分配', exact: true}).click()
            const assignment = page.getByRole('dialog', {name: '配置角色'})
            await assignment.getByRole('button', {name: /选择组织/}).click()
            const adminAssignmentPicker = page.getByRole('dialog', {name: '选择组织'})
            const adminOutside = adminAssignmentPicker.locator('.organization-tree-choice').filter({hasText: '无关分公司'})
            await adminOutside.waitFor()
            await adminOutside.locator('input[type="checkbox"]').check()
            await adminAssignmentPicker.getByRole('button', {name: '确认选择', exact: true}).click()
            assert.ok(requests.some(item => item.path === '/identity/organizations' && !item.query.parentId), 'administrator authorization picker reads the root directory')
            pass('管理员授权入口通过共享目录选择全局组织')
            await page.screenshot({path: path.join(evidence, 'authorization-picker-admin.png'), fullPage: true})

            await page.goto(`${origin}/api-keys`, {waitUntil: 'networkidle'})
            await page.getByRole('button', {name: '创建 API Key', exact: true}).click()
            const keyDialog = page.getByRole('dialog', {name: '创建 API Key'})
            await keyDialog.getByRole('button', {name: '所属组织', exact: true}).click()
            const keyPicker = page.getByRole('dialog', {name: '所属组织'})
            await keyPicker.locator('.organization-tree-choice').filter({hasText: '无关分公司'}).waitFor()
            pass('管理员 API Key 表单复用完整组织目录选择器')
            await page.screenshot({path: path.join(evidence, 'api-key-picker-admin.png'), fullPage: true})
        }
    }
    assert.deepEqual(unmatchedApi, [], 'every API request has a synthetic fixture')
    assert.deepEqual(external, [], 'no external requests were made')
    assert.deepEqual(browserErrors, [], 'browser reported no errors')
} catch (error) {
    exitCode = 1;
    failure = error.stack || String(error);
    console.error(failure)
} finally {
    if (page) await page.screenshot({
        path: path.join(evidence, exitCode ? 'failure.png' : 'final.png'),
        fullPage: true
    }).catch(() => {
    })
    await fs.writeFile(path.join(evidence, 'report.json'), JSON.stringify({
        result: exitCode ? 'FAIL' : 'PASS',
        phase,
        failure,
        passes: checks.length,
        checks,
        requests,
        writes,
        unmatchedApi,
        external,
        browserErrors
    }, null, 2)).catch(() => {
    })
    if (browser) await browser.close().catch(() => {
    })
    if (server) await new Promise(resolve => server.close(resolve)).catch(() => {
    })
}
process.exitCode = exitCode
