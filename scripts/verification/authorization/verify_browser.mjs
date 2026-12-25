import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { createHash } from 'node:crypto'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { createServer } from '../../../web/node_modules/vite/dist/node/index.js'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const phase = process.argv[2] || 'green'
const output = '/tmp/newplatform-authorization-browser' + (phase === 'green' ? '' : '-' + phase)
await fs.mkdir(output, { recursive: true })
async function sourceHashes() {
  const files = []
  async function walk(directory) { for (const item of await fs.readdir(directory, { withFileTypes: true })) { const file = path.join(directory, item.name); if (item.isDirectory()) await walk(file); else files.push(file) } }
  await walk(path.join(root, 'web/src'))
  return Object.fromEntries(await Promise.all(files.map(async file => [path.relative(root, file), createHash('sha256').update(await fs.readFile(file)).digest('hex')])))
}
const before = await sourceHashes()
const actions = ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN']
const orgs = [{ id: 'root', name: '集团总部' }, { id: 'a', name: '研发部', parentId: 'root', type: 'DEPARTMENT' }, { id: 'a-child', name: '项目组', parentId: 'a', type: 'DEPARTMENT' }, { id: 'b', name: '运营部', parentId: 'root', type: 'DEPARTMENT' }]
const roleList = [
  { id: 'admin-role', code: 'ADMIN', name: '平台管理员', description: '系统治理', enabled: true, systemRole: 'PLATFORM_ADMIN', recordVersion: 1, capabilities: [], bundles: [] },
  { id: 'research-role', code: 'RESEARCHER', name: '项目分析使用者', description: '研究项目使用能力', enabled: true, systemRole: '', recordVersion: 1, capabilities: [], bundles: [{ bundleId: 'agent-bundle', bundleName: '协作智能体包', actions: ['USE', 'VIEW'] }, { bundleId: 'model-bundle', bundleName: '模型使用包', actions: ['USE'] }] },
]
const people = [{ id: 'admin', name: '验收管理员', orgIds: ['root'], roles: ['ADMIN'], roleNames: { ADMIN: '平台管理员' }, enabled: true }, { id: 'alice', name: '陈晓', orgIds: ['a'], roles: ['RESEARCHER'], roleNames: { RESEARCHER: '项目分析使用者' }, enabled: true }, { id: 'bob', name: '李明', orgIds: ['b'], roles: [], roleNames: {}, enabled: true }, ...Array.from({ length: 23 }, (_, i) => ({ id: `person-${i}`, name: `模拟成员${String(i).padStart(2, '0')}`, orgIds: ['a'], roles: [], roleNames: {}, enabled: true }))]
let assignments = [{ id: 'assignment-admin', roleId: 'admin-role', roleName: '平台管理员', subjectType: 'USER', subjectId: 'admin', orgScope: 'SELF', grantedBy: 'admin', createdAt: '2026-10-29T00:00:00Z' }, { id: 'assignment-research', roleId: 'research-role', roleName: '项目分析使用者', subjectType: 'USER', subjectId: 'alice', orgScope: 'SELF', grantedBy: 'admin', createdAt: '2026-10-29T00:00:00Z' }]
let grants = [{ id: 'direct-alice', bundleId: 'agent-bundle', subjectType: 'USER', subjectId: 'alice', orgScope: 'SELF', actions: ['USE'], createdAt: '2026-10-29T00:00:00Z', grantedBy: 'admin' }]
const resourceList = [{ id: 'agent', type: 'AGENT', name: '项目分析助手', description: '用于项目分析', ownerOrgId: 'a', status: 'PUBLISHED', publishedVersion: 1, recordVersion: 1, config: { agentRole: 'MAIN', modelId: 'model' }, actions, bindings: ['model'], explicitBindings: [] }, { id: 'model', type: 'MODEL', name: '核心模型', description: '业务模型', ownerOrgId: 'root', status: 'PUBLISHED', publishedVersion: 1, recordVersion: 1, config: { model: 'fixture', capabilities: ['CHAT'] }, actions, bindings: [], explicitBindings: [] }]
const bundleList = [{ id: 'agent-bundle', name: '协作智能体包', description: '研究项目的统一入口', resourceIds: ['agent'], menuIds: ['agents'], recordVersion: 1, updatedAt: '2026-10-29T00:00:00Z' }, { id: 'model-bundle', name: '模型使用包', description: '模型资源', resourceIds: ['model'], menuIds: [], recordVersion: 1, updatedAt: '2026-10-29T00:00:00Z' }, { id: 'menu-bundle', name: '管理菜单包', description: '入口导航', resourceIds: [], menuIds: ['resource-bundles', 'organization', 'resources'], recordVersion: 1, updatedAt: '2026-10-29T00:00:00Z' }]
let actor = { userId: 'admin', displayName: '验收管理员', orgIds: ['root'], roles: ['ADMIN'], roleNames: { ADMIN: '平台管理员' }, platformAdmin: true, capabilities: [] }
let identityMode = 'iam', denyGrant = false, sequence = 0, firstCreateMode = false
const catalog = [ ['roles', '/roles', '平台角色', 'ShieldCheck'], ['organization', '/organization', '组织与授权', 'Building2'], ['resource-bundles', '/resource-bundles', '资源包与分配', 'PackageOpen'], ['resources', '/resources', '资源与应用', 'Boxes'], ['agents', '/agents', '智能体', 'Bot'], ['models', '/models', '模型供应商', 'Cpu'], ['knowledge', '/knowledge', '知识库', 'Library'], ['graphs', '/graphs', '知识图谱', 'Network'], ['workflows', '/workflows', '工作流', 'Workflow'], ['mock-identities', '/development/mock-identities', '开发模拟身份', 'FlaskConical'] ].map(([id, to, label, icon]) => ({ id, to, label, icon, groupId: 'platform', groupLabel: '工作空间' }))
const requests = [], writes = [], unexpected = [], browserErrors = [], external = [], checks = []
const pass = name => { checks.push(name); console.log(`PASS ${name}`) }
function paged(rows, params) { if (!params.has('page')) return rows; const page = Number(params.get('page') || 1), pageSize = Number(params.get('pageSize') || 20); return { items: rows.slice((page - 1) * pageSize, page * pageSize), total: rows.length, page, pageSize, totalPages: Math.max(1, Math.ceil(rows.length / pageSize)) } }
function bundleView(bundle) {
  const audiences = grants.filter(g => g.bundleId === bundle.id).flatMap(g => g.actions.map(action => ({ ...g, type: 'DIRECT_BUNDLE', action })))
  for (const assignment of assignments) {
    const role = roleList.find(r => r.id === assignment.roleId && r.enabled), binding = role?.bundles.find(b => b.bundleId === bundle.id)
    if (binding) for (const action of binding.actions) audiences.push({ ...assignment, bundleId: bundle.id, action, type: 'ROLE_BUNDLE' })
  }
  if (bundle.id === 'agent-bundle') audiences.push({ id: 'fixture-key', bundleId: bundle.id, subjectType: 'ORG', subjectId: 'a', orgScope: 'SELF', action: 'USE', type: 'API_KEY_BUNDLE' })
  return { ...bundle, audiences }
}
function permissionsFor(userId) {
  const resources = []
  for (const resource of resourceList) {
    const sources = []
    for (const grant of grants.filter(g => g.subjectType === 'USER' && g.subjectId === userId)) {
      const bundle = bundleList.find(b => b.id === grant.bundleId && b.resourceIds.includes(resource.id))
      if (bundle) sources.push({ ...grant, type: 'DIRECT_BUNDLE', bundleName: bundle.name, actions: grant.actions })
    }
    for (const assignment of assignments.filter(a => a.subjectType === 'USER' && a.subjectId === userId)) {
      const role = roleList.find(r => r.id === assignment.roleId && r.enabled)
      for (const binding of role?.bundles || []) {
        const bundle = bundleList.find(b => b.id === binding.bundleId && b.resourceIds.includes(resource.id))
        if (bundle) sources.push({ ...assignment, type: 'ROLE_BUNDLE', roleName: role.name, bundleName: bundle.name, bundleId: bundle.id, actions: binding.actions })
      }
    }
    if (sources.length) resources.push({ id: resource.id, name: resource.name, actions: [...new Set(sources.flatMap(s => s.actions))], sources })
  }
  return { userId, resources, limitedToManageableResources: !actor.platformAdmin }
}
const html = `<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>组织与授权验收</title></head><body><div id="app"></div><script type="module">await import('/src/main.ts');const {router}=await import('/src/router.ts');window.fixtureRouter=router;window.fixtureReady=true;</script></body></html>`
const plugin = { name: 'authorization-fixture', configureServer(server) { server.middlewares.use(async (req, res, next) => {
  const url = new URL(req.url || '/', 'http://127.0.0.1'), p = url.pathname.slice(4), method = req.method || 'GET', q = url.searchParams
  if (req.headers.accept?.includes('text/html')) { res.setHeader('Content-Type', 'text/html'); res.end(html); return }
  if (!url.pathname.startsWith('/api/')) { next(); return }
  requests.push({ path: p, method, query: Object.fromEntries(q) })
  let body = {}; if (!['GET', 'DELETE'].includes(method)) { const chunks = []; for await (const chunk of req) chunks.push(chunk); body = JSON.parse(Buffer.concat(chunks).toString() || '{}') }
  const send = (value, status = 200) => { res.statusCode = status; res.setHeader('Content-Type', 'application/json; charset=utf-8'); res.end(JSON.stringify(value)) }
  if (method !== 'GET') writes.push({ path: p, method, body: structuredClone(body) })
  if (method === 'GET' && p === '/auth/me') return send(actor)
  if (method === 'GET' && p === '/auth/mode') return send({ mode: identityMode })
  if (method === 'GET' && p === '/navigation') return send({ catalog: catalog.filter(item => item.id !== 'mock-identities' || actor.platformAdmin && identityMode === 'mock'), menuIds: firstCreateMode ? ['resources', 'agents', 'models', 'knowledge', 'graphs', 'workflows'] : catalog.filter(item => actor.platformAdmin || !['roles', 'mock-identities'].includes(item.id)).map(item => item.id) })
  if (method === 'GET' && p === '/identity/organizations') return send(orgs)
  if (method === 'GET' && p === '/identity/users') {
    let rows = people.filter(person => (!q.get('orgId') || person.orgIds.includes(q.get('orgId'))) && (!q.get('q') || `${person.name} ${person.id}`.includes(q.get('q'))) && (!['ENABLED', 'DISABLED'].includes(q.get('status')) || person.enabled === (q.get('status') === 'ENABLED')))
    return send(paged(rows, q))
  }
  if (method === 'GET' && /^\/identity\/users\/[^/]+\/access$/.test(p)) return send(permissionsFor(p.split('/')[3]))
  if (method === 'PUT' && p.startsWith('/development/mock-users/')) { const person = people.find(u => u.id === p.split('/').at(-1)); Object.assign(person, body); return send(person) }
  if (method === 'GET' && p === '/roles') return send(roleList)
  if ((method === 'POST' && p === '/roles') || (method === 'PUT' && p.startsWith('/roles/'))) {
    assert.ok(!Object.hasOwn(body, 'systemRole')); assert.ok(!Object.hasOwn(body, 'platformAdmin'))
    let role = roleList.find(r => r.id === p.split('/').at(-1))
    if (role) Object.assign(role, body, { recordVersion: role.recordVersion + 1 })
    else { role = { ...body, id: `new-role-${++sequence}`, systemRole: '', recordVersion: 1 }; roleList.push(role) }
    return send(role)
  }
  if (method === 'GET' && p === '/role-assignments') return send(assignments.filter(a => (!q.get('roleId') || a.roleId === q.get('roleId')) && (!q.get('subjectType') || a.subjectType === q.get('subjectType')) && (!q.get('subjectId') || a.subjectId === q.get('subjectId'))))
  if (method === 'POST' && p === '/role-assignments') { const row = { ...body, id: `assignment-${++sequence}`, roleName: roleList.find(r => r.id === body.roleId)?.name, grantedBy: actor.userId, createdAt: '2026-10-29T01:00:00Z' }; assignments.push(row); return send(row) }
  if (method === 'DELETE' && p.startsWith('/role-assignments/')) { assignments = assignments.filter(a => a.id !== p.split('/').at(-1)); return send({}) }
  if (method === 'GET' && p === '/resource-bundles') return send(paged(bundleList.filter(b => !q.get('q') || `${b.id} ${b.name} ${b.description}`.includes(q.get('q'))).map(bundleView), q))
  if (method === 'PUT' && p.startsWith('/resource-bundles/')) { const bundle = bundleList.find(b => b.id === p.split('/').at(-1)); Object.assign(bundle, body, { recordVersion: bundle.recordVersion + 1 }); return send(bundleView(bundle)) }
  if (method === 'POST' && p === '/resource-bundles') { const bundle = { ...body, id: `bundle-${++sequence}`, recordVersion: 1 }; bundleList.push(bundle); return send(bundleView(bundle)) }
  if (method === 'GET' && p === '/resource-bundle-grants') return send(paged(grants.filter(g => g.bundleId === q.get('bundleId')), q))
  if (method === 'POST' && p === '/resource-bundle-grants') {
    if (denyGrant) return send({ code: 'PERMISSION_DENIED', message: '没有资源「核心模型」的ASSIGN权限' }, 403)
    const row = { ...body, id: `grant-${++sequence}`, grantedBy: actor.userId, createdAt: '2026-10-29T01:00:00Z' }; grants.push(row); return send(row)
  }
  if (method === 'DELETE' && p.startsWith('/resource-bundle-grants/')) { grants = grants.filter(g => g.id !== p.split('/').at(-1)); return send({}) }
  if (method === 'GET' && p === '/resources/facets') return send({ categories: [], tags: [], providers: [], protocols: [] })
  if (method === 'GET' && p === '/resources') {
    let rows = resourceList.filter(r => (!firstCreateMode || r.type === 'MODEL') && (!q.get('type') || r.type === q.get('type')) && (!q.get('ids') || q.get('ids').split(',').includes(r.id))).map(r => firstCreateMode ? { ...r, actions: ['USE'] } : r)
    return send(paged(rows, q))
  }
  if (method === 'GET' && p.startsWith('/resources/')) { const resource = resourceList.find(r => r.id === p.split('/')[2]); if (resource) return send(resource) }
  unexpected.push({ method, path: p }); return send({ message: `Missing fixture: ${method} ${p}` }, 404)
}) } }
const server = await createServer({ root: path.join(root, 'web'), cacheDir: path.join(output, 'vite-cache'), plugins: [plugin], server: { host: '127.0.0.1', port: 0, strictPort: false } })
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
let browser, page, origin, failure = '', completed = false
async function navigate(route) { await page.goto(origin + route); await page.waitForFunction(() => window.fixtureReady); await page.locator('.initial-loading').waitFor({ state: 'hidden' }); await page.locator('.page-state-loading').waitFor({ state: 'hidden' }).catch(() => {}); }
async function select(locator, label) { await locator.click(); await page.getByRole('option', { name: label, exact: true }).click() }
const dialog = title => page.getByRole('dialog', { name: title, exact: true })
async function closeModal(title) { await dialog(title).getByRole('button', { name: '取消', exact: true }).click(); if (await dialog('保留未保存的更改？').isVisible()) await dialog('保留未保存的更改？').getByRole('button', { name: '放弃修改' }).click(); await dialog(title).waitFor({ state: 'hidden' }) }
async function screenshot(name) { await page.screenshot({ path: path.join(output, name + '.png'), fullPage: true }) }
async function noHorizontalOverflow() { assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true) }
try {
  await server.listen(); origin = `http://127.0.0.1:${server.httpServer.address().port}`
  browser = await chromium.launch({ headless: true, executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome' })
  page = await browser.newPage({ viewport: { width: 1440, height: 1000 } })
  page.setDefaultTimeout(10000)
  page.on('pageerror', error => browserErrors.push(error.message))
  await page.route('**/*', async route => { if (!route.request().url().startsWith(origin)) { external.push(route.request().url()); await route.abort(); return } await route.continue() })
  await navigate('/roles'); await page.getByRole('button', { name: '新建角色', exact: true }).waitFor()
  assert.ok(await page.getByRole('heading', { name: '项目分析使用者' }).isVisible()); pass('dynamic-role-name-and-admin-entry')
  await page.getByRole('button', { name: '新建角色', exact: true }).click(); let modal = dialog('新建角色')
  await modal.getByLabel('角色名称', { exact: true }).fill('项目建设协作员'); await modal.getByLabel('稳定编码').fill('PROJECT_BUILDER')
  await modal.getByLabel('新建资源', { exact: true }).check()
  await modal.getByRole('button', { name: '添加资源包', exact: true }).click(); await select(modal.getByRole('combobox', { name: '资源包 1', exact: true }), '模型使用包 · 1 个资源 / 0 个菜单')
  await modal.getByRole('button', { name: '添加资源包', exact: true }).click(); await select(modal.getByRole('combobox', { name: '资源包 2', exact: true }), '协作智能体包 · 1 个资源 / 1 个菜单')
  await modal.locator('.binding-editor').nth(1).getByLabel('维护编辑', { exact: true }).check()
  await modal.getByRole('button', { name: '保存角色', exact: true }).click(); await modal.waitFor({ state: 'hidden' })
  const created = roleList.find(role => role.code === 'PROJECT_BUILDER'); assert.deepEqual(created.capabilities, ['RESOURCE_CREATE']); assert.deepEqual(created.bundles, [{ bundleId: 'model-bundle', actions: ['USE'] }, { bundleId: 'agent-bundle', actions: ['USE', 'EDIT'] }]); pass('role-create-multiple-bundles-independent-actions')
  await page.getByRole('button', { name: '编辑角色 项目分析使用者', exact: true }).click(); modal = dialog('编辑角色')
  assert.ok(await modal.getByText('本次变更影响 1 条现有分配').isVisible()); assert.ok(await modal.getByLabel('稳定编码').isDisabled())
  await modal.getByLabel('启用角色', { exact: true }).uncheck(); await modal.getByRole('button', { name: '保存角色', exact: true }).click(); await modal.waitFor({ state: 'hidden' })
  assert.equal(roleList.find(role => role.id === 'research-role').enabled, false); pass('role-disable-preserves-assignment-impact-and-immutable-code')
  roleList.find(role => role.id === 'research-role').enabled = true
  await navigate('/organization'); await page.getByRole('button', { name: '配置角色', exact: true }).first().waitFor()
  assert.equal(await page.getByRole('button', { name: /身份映射|分配单个资源|编辑模拟资料/ }).count(), 0)
  assert.ok(await page.getByText('项目分析使用者', { exact: true }).first().isVisible()); pass('iam-person-data-readonly-and-role-name-visible')
  assert.equal(await page.locator('.main-panel tbody tr').count(), 20)
  await page.getByRole('button', { name: '下一页', exact: true }).click(); await page.waitForFunction(() => document.querySelectorAll('.main-panel tbody tr').length === 6); pass('person-server-pagination')
  await page.getByRole('textbox', { name: '搜索组织人员' }).fill('陈晓'); await page.waitForFunction(() => document.querySelectorAll('.main-panel tbody tr').length === 1)
  let personRow = page.locator('.main-panel tbody tr').filter({ hasText: '陈晓' })
  await personRow.getByRole('button', { name: '配置角色', exact: true }).click(); modal = dialog('配置角色')
  assert.ok(await modal.getByText('当前对象的直接角色分配').isVisible()); await select(modal.getByRole('combobox', { name: '选择平台角色' }), '项目建设协作员')
  await modal.getByRole('button', { name: '确认分配角色', exact: true }).click(); await modal.waitFor({ state: 'hidden' })
  assert.ok(assignments.some(a => a.subjectId === 'alice' && a.subjectType === 'USER' && a.orgScope === 'SELF' && a.roleId === created.id)); pass('person-role-assignment-uses-stable-user-id')
  await page.getByRole('button', { name: '研发部', exact: true }).click(); await page.getByRole('button', { name: '分配组织角色', exact: true }).click(); modal = dialog('配置角色')
  assert.ok(await modal.getByRole('radio', { name: /仅本级组织/ }).isChecked()); await select(modal.getByRole('combobox', { name: '选择平台角色' }), '项目分析使用者')
  await modal.getByRole('button', { name: '确认分配角色', exact: true }).click(); await modal.waitFor({ state: 'hidden' }); assert.ok(assignments.some(a => a.subjectId === 'a' && a.subjectType === 'ORG' && a.orgScope === 'SELF')); pass('organization-role-default-self')
  await page.getByRole('button', { name: '分配组织角色', exact: true }).click(); modal = dialog('配置角色'); await modal.getByRole('radio', { name: /包含下级组织/ }).check(); await select(modal.getByRole('combobox', { name: '选择平台角色' }), '项目建设协作员')
  await modal.getByRole('button', { name: '确认分配角色', exact: true }).click(); await modal.waitFor({ state: 'hidden' }); assert.ok(assignments.some(a => a.subjectId === 'a' && a.orgScope === 'SUBTREE' && a.roleId === created.id)); pass('organization-role-explicit-subtree')
  personRow = page.locator('.main-panel tbody tr').filter({ hasText: '陈晓' }); await personRow.getByRole('button', { name: '追加资源包', exact: true }).click(); modal = dialog('追加资源包')
  await modal.getByText('当前对象已有直接操作：使用。撤销请到直接资源包记录。').waitFor(); assert.ok(await modal.getByLabel('使用（已有）', { exact: true }).isDisabled())
  await modal.getByLabel('维护编辑', { exact: true }).check(); denyGrant = true
  await modal.getByRole('button', { name: '确认追加资源包', exact: true }).click(); await modal.getByRole('alert').waitFor(); assert.ok((await modal.getByRole('alert').innerText()).includes('核心模型')); assert.ok(await modal.getByLabel('维护编辑', { exact: true }).isChecked()); pass('grant-error-keeps-draft-and-shows-resource-action')
  denyGrant = false; await modal.getByRole('button', { name: '确认追加资源包', exact: true }).click(); await modal.waitFor({ state: 'hidden' })
  const added = grants.at(-1); assert.deepEqual(added.actions, ['EDIT']); assert.equal(added.subjectId, 'alice'); pass('direct-bundle-adds-only-new-actions')
  await personRow.getByRole('button', { name: '有效权限', exact: true }).click(); modal = dialog('陈晓的有效权限'); await modal.locator('.permission-resource').first().waitFor()
  let sourceNames = await modal.locator('.permission-resource').filter({ has: page.getByRole('heading', { name: '项目分析助手', exact: true }) }).locator('.permission-source strong').allTextContents()
  assert.ok(sourceNames.includes('项目分析使用者 · 协作智能体包')); assert.ok(sourceNames.includes('项目建设协作员 · 协作智能体包')); assert.equal(sourceNames.filter(name => name === '直接资源包 · 协作智能体包').length, 2)
  await screenshot('permission-sources-1440'); await modal.getByRole('button', { name: '关闭', exact: true }).click(); pass('person-permission-real-role-and-bundle-name-contract')
  await personRow.getByRole('button', { name: '配置角色', exact: true }).click(); modal = dialog('配置角色')
  await modal.locator('.existing-roles>div').filter({ hasText: '项目分析使用者' }).getByRole('button', { name: '撤销角色', exact: true }).click(); await dialog('确认撤销角色').getByRole('button', { name: '确认撤销角色', exact: true }).click(); await page.waitForFunction(() => !document.querySelector('.existing-roles')?.textContent.includes('项目分析使用者')); await closeModal('配置角色')
  assert.ok(!assignments.some(a => a.id === 'assignment-research')); assert.ok(grants.some(g => g.id === 'direct-alice'))
  await personRow.getByRole('button', { name: '有效权限', exact: true }).click(); modal = dialog('陈晓的有效权限'); await modal.locator('.permission-resource').first().waitFor()
  sourceNames = await modal.locator('.permission-resource').filter({ has: page.getByRole('heading', { name: '项目分析助手', exact: true }) }).locator('.permission-source strong').allTextContents()
  assert.ok(!sourceNames.includes('项目分析使用者 · 协作智能体包')); assert.ok(sourceNames.includes('项目建设协作员 · 协作智能体包')); assert.ok(sourceNames.includes('直接资源包 · 协作智能体包'))
  await modal.getByRole('button', { name: '关闭', exact: true }).click(); pass('revoke-one-role-source-retains-named-role-and-direct-source')
  await page.getByRole('button', { name: '角色分配记录', exact: true }).click(); await select(page.getByRole('combobox', { name: '筛选角色' }), '项目建设协作员'); assert.ok((await page.locator('.main-panel tbody').innerText()).includes('项目建设协作员')); pass('role-assignment-record-filter')
  await page.getByRole('button', { name: '直接资源包记录', exact: true }).click(); await page.locator('.main-panel tbody tr').first().waitFor(); await page.locator('.main-panel tbody tr').filter({ hasText: '维护编辑' }).getByRole('button', { name: '撤销此来源' }).click(); await dialog('确认撤销此来源').getByRole('button', { name: '确认撤销此来源' }).click(); await page.waitForFunction(() => !document.querySelector('.main-panel tbody')?.textContent.includes('维护编辑')); assert.ok(grants.some(g => g.id === 'direct-alice')); assert.ok(!grants.some(g => g.id === added.id)); pass('revoke-one-direct-source-retains-other-source')
  await navigate('/resource-bundles'); await page.getByRole('heading', { name: '当前授权受众', exact: true }).waitFor(); assert.ok((await page.locator('.bundle-audiences').innerText()).includes('API Key · fixture-key')); assert.ok((await page.locator('.bundle-audiences').innerText()).includes('角色 · 项目建设协作员')); pass('bundle-impact-includes-role-direct-and-key')
  await page.getByRole('button', { name: '编辑', exact: true }).click(); modal = dialog('编辑资源包'); assert.ok((await modal.locator('.editor-audiences').innerText()).includes('fixture-key')); await modal.getByLabel('说明', { exact: true }).fill('更新后协作包'); await modal.getByRole('button', { name: '保存资源包', exact: true }).click(); await modal.waitFor({ state: 'hidden' }); assert.equal(bundleList[0].description, '更新后协作包'); pass('bundle-edit-shows-audiences-and-saves-version')
  identityMode = 'mock'; await navigate('/development/mock-identities'); await page.getByRole('button', { name: '编辑模拟资料' }).first().waitFor(); await page.locator('tbody tr').filter({ hasText: '陈晓' }).getByRole('button', { name: '编辑模拟资料' }).click(); modal = dialog('编辑模拟身份资料')
  assert.equal(await modal.getByText('操作角色', { exact: true }).count(), 0); await modal.getByLabel('姓名', { exact: true }).fill('陈晓（模拟）'); await modal.getByRole('button', { name: '保存模拟资料', exact: true }).click(); await modal.waitFor({ state: 'hidden' }); const identityWrite = writes.filter(w => w.path.startsWith('/development/mock-users/')).at(-1); assert.deepEqual(Object.keys(identityWrite.body).sort(), ['enabled', 'name', 'orgIds']); pass('mock-editor-separate-route-and-no-role-write')
  identityMode = 'iam'; await navigate('/development/mock-identities'); await page.getByText('当前环境不可维护模拟身份', { exact: true }).waitFor(); pass('real-iam-mode-hides-mock-editor')
  actor = { userId: 'alice', displayName: '陈晓', orgIds: ['a'], roles: ['ADMIN'], roleNames: { ADMIN: '普通自定义角色' }, platformAdmin: false, capabilities: [] }
  const roleRequests = requests.filter(r => r.path === '/roles').length
  await navigate('/roles'); await page.getByText('仅平台管理员可维护角色', { exact: true }).waitFor(); assert.equal(requests.filter(r => r.path === '/roles').length, roleRequests); pass('role-code-admin-does-not-unlock-admin-page')
  await navigate('/agents'); await page.getByRole('heading', { name: '选择适合任务的智能体' }).waitFor(); assert.equal(await page.getByRole('button', { name: '新建智能体', exact: true }).count(), 0); assert.ok(await page.getByRole('button', { name: '配置', exact: true }).isVisible()); pass('owner-maintenance-visible-without-create-capability')
  actor = { ...actor, userId: 'first-creator', roles: ['PROJECT_CREATOR', 'MODEL_USE'], roleNames: { PROJECT_CREATOR: '项目资源创建者', MODEL_USE: '模型使用者' }, capabilities: ['RESOURCE_CREATE'] }; firstCreateMode = true
  await navigate('/resources'); await page.getByRole('navigation', { name: '主导航' }).getByRole('link', { name: '智能体', exact: true }).click()
  await page.getByRole('button', { name: '新建智能体', exact: true }).first().waitFor(); assert.ok((await page.locator('.identity-info').innerText()).includes('项目资源创建者'))
  await page.getByRole('button', { name: '新建智能体', exact: true }).first().click(); modal = dialog('新建智能体'); await modal.getByRole('button', { name: '选择对话模型', exact: true }).click()
  const modelPicker = dialog('选择对话模型'); await modelPicker.getByText('核心模型', { exact: true }).waitFor(); assert.ok(await modelPicker.getByText('核心模型', { exact: true }).isVisible())
  await modelPicker.getByRole('button', { name: '取消', exact: true }).click(); await closeModal('新建智能体'); firstCreateMode = false
  pass('first-creator-with-model-use-enters-agent-create-from-sidebar')
  actor = { ...actor, capabilities: [], roles: [], roleNames: {} }; await page.evaluate(() => window.dispatchEvent(new Event('focus'))); await page.getByRole('button', { name: '新建智能体', exact: true }).first().waitFor({ state: 'hidden' }); assert.equal(await page.getByRole('button', { name: '新建智能体', exact: true }).count(), 0); pass('focus-refresh-updates-capabilities-and-buttons')
  actor = { ...actor, capabilities: ['BUNDLE_MANAGE'] }; await navigate('/resource-bundles'); await page.getByRole('button', { name: '新建资源包', exact: true }).waitFor(); assert.equal(await page.getByRole('button', { name: '分配资源包', exact: true }).count(), 0); assert.equal(await page.getByRole('button', { name: '撤销', exact: true }).count(), 0); pass('bundle-management-capability-does-not-show-grant-controls')
  actor = { ...actor, capabilities: ['AUTHORIZATION_ASSIGN'] }; await navigate('/resource-bundles'); await page.getByRole('button', { name: '分配资源包', exact: true }).waitFor(); assert.equal(await page.getByRole('button', { name: '新建资源包', exact: true }).count(), 0); assert.equal(await page.getByRole('button', { name: '编辑', exact: true }).count(), 0); pass('allocation-capability-does-not-show-bundle-edit-controls')
  await navigate('/organization'); await page.getByRole('button', { name: '追加资源包', exact: true }).first().waitFor(); assert.equal(await page.getByRole('button', { name: '配置角色', exact: true }).count(), 0); assert.equal(await page.getByRole('button', { name: '角色分配记录', exact: true }).count(), 0); pass('allocator-person-actions-exclude-role-administration')
  actor = { userId: 'admin', displayName: '验收管理员', orgIds: ['root'], roles: ['ADMIN'], roleNames: { ADMIN: '平台管理员' }, platformAdmin: true, capabilities: [] }
  for (const width of [1440, 375]) {
    await page.setViewportSize({ width, height: 1000 })
    for (const [route, name, ready] of [['/roles', 'roles', '新建角色'], ['/organization', 'organization', '配置角色'], ['/resource-bundles', 'bundles', '编辑']]) {
      await navigate(route); await page.getByRole('button', { name: ready, exact: true }).first().waitFor(); await noHorizontalOverflow(); await screenshot(`${name}-${width}`)
    }
    await navigate('/roles'); await page.getByRole('button', { name: '新建角色', exact: true }).click(); modal = dialog('新建角色'); await modal.getByRole('button', { name: '添加资源包', exact: true }).click(); await select(modal.getByRole('combobox', { name: '资源包 1', exact: true }), '协作智能体包 · 1 个资源 / 1 个菜单'); await noHorizontalOverflow(); await screenshot(`role-editor-${width}`); await closeModal('新建角色')
    pass(`responsive-layout-and-role-editor-${width}`)
  }
  assert.deepEqual(unexpected, []); assert.deepEqual(browserErrors, []); assert.deepEqual(external, []); assert.equal(requests.some(r => r.path.startsWith('/resource-grants')), false); assert.equal(writes.some(r => r.path.startsWith('/identity/users/')), false); pass('no-legacy-grant-or-identity-write-and-no-browser-errors')
  completed = true
} catch (error) { failure = error.stack || String(error); console.error(failure); if (page) await screenshot('failure').catch(() => {}) }
finally {
  const after = await sourceHashes(), stable = JSON.stringify(before) === JSON.stringify(after)
  const result = { completed, failure, checks, passed: checks.length, stable, sourceSha256: before, requests, writes, unexpected, browserErrors, external, scope: 'Local Vue UI with intercepted fixture API; does not verify deployed HTTP, real IAM, or business database' }
  await fs.writeFile(path.join(output, 'result.json'), JSON.stringify(result, null, 2))
  await browser?.close(); await server.close()
  console.log(`AUTHORIZATION_BROWSER_RESULT passed=${checks.length} completed=${completed} stable=${stable} ${output}/result.json`)
  if (!completed || !stable) process.exitCode = 1
}
