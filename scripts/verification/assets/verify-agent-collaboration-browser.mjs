// 实际编辑器、资源选择器和目录配合合成 API；不连接业务后端或模型。
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import {homedir} from 'node:os'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = path.resolve(root, process.env.AGENT_COLLABORATION_EVIDENCE_DIR || 'evidence/agent-collaboration-20261113')
await fs.mkdir(output, {recursive: true})
const require = createRequire(path.join(root, 'web/package.json'))
const {createServer} = require('vite'), vue = require('@vitejs/plugin-vue').default
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || path.join(homedir(), '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright'))
const resource = (id, name, type = 'AGENT', role = 'MAIN') => ({
    id,
    name,
    type,
    description: `${name}的职责`,
    ownerOrgId: 'org-fixture',
    status: 'PUBLISHED',
    publishedVersion: 1,
    recordVersion: 1,
    actions: ['USE', 'VIEW', 'EDIT', 'PUBLISH'],
    bindings: [],
    explicitBindings: [],
    config: type === 'AGENT' ? {
        agentRole: role,
        modelId: 'model-fixture',
        systemPrompt: '合成提示词',
        inputSchema: {},
        outputSchema: {}
    } : {}
})
const main = resource('peer-main', '普通协作助手'), legacy = resource('peer-legacy', '历史协作助手', 'AGENT', 'SUB')
const model = resource('model-fixture', '测试模型', 'MODEL'), tool = resource('tool-fixture', '已绑定工具', 'TOOL')
const current = {
    ...resource('agent-current', '当前智能体', 'AGENT', 'SUB'),
    explicitBindings: [legacy.id, tool.id, 'unknown-fixture']
}
const all = [current, main, legacy, model, tool]
const checks = [], errors = [], requests = []
const pass = name => {
    checks.push(name);
    console.log(`PASS ${name}`)
}
let server, browser, candidateError = false
try {
    server = await createServer({
        root: path.join(root, 'web'),
        configFile: false,
        appType: 'custom',
        cacheDir: path.join(output, 'vite-cache'),
        optimizeDeps: {noDiscovery: true, include: [], entries: []},
        server: {host: '127.0.0.1', port: 0},
        plugins: [vue(), {
            name: 'agent-collaboration-fixture',
            resolveId: id => id === '/virtual:collaboration.js' ? '\0collaboration-fixture' : null,
            load(id) {
                if (id !== '\0collaboration-fixture') return null
                return `import '/src/style.css';import '/src/enterprise-ui.css';
import {createApp,h,reactive} from 'vue';import {createRouter,createMemoryHistory,RouterView} from 'vue-router';
import AgentEditor from '/src/components/AgentEditor.vue';import ResourcesView from '/src/views/ResourcesView.vue';import UiSelect from '/src/components/UiSelect.vue';
import {state} from '/src/lib/state';import {initializePreferences} from '/src/lib/preferences';initializePreferences();
state.actor={userId:'fixture-user',displayName:'测试用户',orgIds:['org-fixture'],platformAdmin:true,roles:[],capabilities:[]};
const scenario=JSON.parse(localStorage.getItem('collaboration-scenario')||'{}');window.saved=[];window.fixture=reactive(scenario);
const router=createRouter({history:createMemoryHistory(),routes:[{path:'/agents',component:ResourcesView,meta:{resourceType:'AGENT',title:'智能体'}}]});
const app=createApp({render:()=>scenario.catalog?h(RouterView):h(AgentEditor,{...window.fixture,onSave:value=>window.saved.push(value)})});
app.use(router);app.component('UiSelect',UiSelect);await router.push('/agents');await router.isReady();app.mount('#app');`
            },
            configureServer(vite) {
                vite.middlewares.use('/__collaboration__', (_request, response) => {
                    response.setHeader('content-type', 'text/html; charset=utf-8')
                    response.end('<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head><body><div id="app" style="padding:16px"></div><script type="module" src="/virtual:collaboration.js"></script></body></html>')
                })
            },
        }]
    })
    await server.listen()
    browser = await chromium.launch({
        executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
        headless: true
    })
    const page = await browser.newPage({viewport: {width: 1440, height: 1000}, reducedMotion: 'reduce'})
    page.setDefaultTimeout(15000)
    page.on('pageerror', error => errors.push(error.message))
    await page.route(url => url.pathname.startsWith('/api/'), async route => {
        const request = route.request(), url = new URL(request.url()), params = url.searchParams
        requests.push({method: request.method(), path: url.pathname, query: Object.fromEntries(params)})
        assert.equal('GET', request.method(), '业务写入不在此夹具范围内')
        if (url.pathname === '/api/identity/organizations/lookup') return route.fulfill({
            json: [{
                id: 'org-fixture',
                name: '测试组织',
                path: []
            }]
        })
        if (url.pathname === '/api/resources/facets') return route.fulfill({
            json: {
                categories: [],
                tags: [],
                providers: [],
                protocols: []
            }
        })
        assert.equal('/api/resources', url.pathname, '只允许已声明的合成接口')
        if (params.has('ids')) return route.fulfill({json: all.filter(item => params.get('ids').split(',').includes(item.id))})
        const candidates = params.get('actions') === 'USE' && params.get('type') === 'AGENT'
        if (candidates && candidateError) return route.fulfill({status: 503, json: {message: '合成候选读取失败'}})
        let items = all.filter(item => !params.has('type') || item.type === params.get('type'))
        if (params.has('agentRole')) items = items.filter(item => item.config.agentRole === params.get('agentRole'))
        if (params.has('excludeIds')) items = items.filter(item => !params.get('excludeIds').split(',').includes(item.id))
        if (params.get('q')) items = items.filter(item => item.name.includes(params.get('q')))
        return route.fulfill({
            json: {
                items,
                total: items.length,
                page: 1,
                pageSize: Number(params.get('pageSize') || 10),
                totalPages: 1
            }
        })
    })
    const url = `http://127.0.0.1:${server.httpServer.address().port}/__collaboration__/`
    await page.goto(url, {waitUntil: 'networkidle'})

    async function mount(scenario = {}) {
        await page.evaluate(value => localStorage.setItem('collaboration-scenario', JSON.stringify(value)), scenario)
        await page.reload({waitUntil: 'networkidle'})
    }

    const tab = () => page.getByRole('button', {name: '协作智能体', exact: true})
    const pick = () => page.getByRole('button', {name: '选择协作智能体', exact: true})
    const draftSave = () => page.getByRole('button', {name: '仅保存草稿', exact: true})

    await mount({resource: current})
    assert.equal(0, await page.getByText('智能体角色', {exact: true}).count())
    assert.equal(0, await page.getByRole('button', {name: '子智能体', exact: true}).count())
    await tab().click()
    await page.getByText('历史协作助手', {exact: true}).waitFor()
    assert.match(await page.locator('.notice-box:visible').innerText(), /将任务分派给这里配置的协作智能体/)
    pass('协作命名、分派说明及历史绑定回显')

    await pick().click()
    const dialog = page.getByRole('dialog', {name: '选择协作智能体', exact: true})
    const peer = dialog.locator('.binding-candidate').filter({hasText: main.name})
    await peer.waitFor()
    assert.equal(0, await dialog.locator('.binding-candidate').filter({hasText: current.name}).count())
    const query = requests.filter(item => item.query.actions === 'USE' && item.query.type === 'AGENT').at(-1).query
    assert.equal(undefined, query.agentRole)
    assert.equal(current.id, query.excludeIds)
    assert.equal('true', await dialog.locator('.binding-candidate').filter({hasText: legacy.name}).getAttribute('aria-pressed'))
    await peer.click()
    await dialog.getByRole('button', {name: '确认选择', exact: true}).click()
    await draftSave().click()
    let saved = await page.evaluate(() => window.saved.at(-1))
    assert.equal('MAIN', saved.config.agentRole)
    assert.deepEqual([...current.explicitBindings, main.id].sort(), saved.explicitBindings.slice().sort())
    assert.equal(current.recordVersion, saved.recordVersion)
    pass('普通及历史分类均可协作、排除自身、保存MAIN并保留其他依赖')

    await mount({resource: {...current, ...saved}})
    await tab().click()
    await page.getByText(main.name, {exact: true}).waitFor()
    await pick().click()
    await dialog.locator('.binding-candidate').filter({hasText: main.name}).click()
    await dialog.getByRole('button', {name: '取消', exact: true}).click()
    assert.equal(1, await page.locator('.binding-item').filter({hasText: main.name}).count())
    await page.getByRole('button', {name: `移除${main.name}`, exact: true}).click()
    await draftSave().click()
    saved = await page.evaluate(() => window.saved.at(-1))
    assert.deepEqual(current.explicitBindings.slice().sort(), saved.explicitBindings.slice().sort())
    pass('保存重开、取消选择及移除仅影响协作绑定')

    candidateError = true
    await pick().click()
    await dialog.getByRole('alert').waitFor()
    candidateError = false
    await dialog.getByRole('button', {name: '重试', exact: true}).click()
    await peer.waitFor()
    await dialog.getByRole('textbox', {name: '搜索协作智能体'}).fill('不存在的名字')
    await dialog.getByText('没有匹配的协作智能体', {exact: true}).waitFor()
    await dialog.getByRole('button', {name: '取消', exact: true}).click()
    pass('候选错误重试和搜索空态')

    await page.evaluate(() => {
        window.fixture.saving = true
    })
    assert.equal(true, await pick().isDisabled())
    assert.equal(true, await draftSave().isDisabled())
    await mount({resource: current, readonly: true})
    await tab().click()
    assert.equal(0, await pick().count())
    assert.equal(0, await draftSave().count())
    assert.equal(0, await page.getByRole('button', {name: /^移除历史协作助手$/}).count())
    pass('保存禁用及只读绑定展示')

    await mount()
    await page.getByLabel('智能体名称').fill('新建协作智能体')
    await tab().click()
    await pick().click()
    await peer.click()
    await dialog.getByRole('button', {name: '确认选择', exact: true}).click()
    await page.getByRole('button', {name: '保存智能体草稿', exact: true}).click()
    saved = await page.evaluate(() => window.saved.at(-1))
    assert.equal('MAIN', saved.config.agentRole)
    assert.deepEqual([main.id], saved.explicitBindings)
    pass('新建默认MAIN且可配置协作智能体')

    await mount({resource: current})
    await tab().click()
    for (const [name, width, height, theme] of [['desktop', 1440, 1000, 'light'], ['narrow', 375, 812, 'light'], ['narrow-dark', 375, 812, 'dark']]) {
        await page.setViewportSize({width, height});
        await page.emulateMedia({colorScheme: theme})
        await page.waitForFunction(value => document.documentElement.dataset.theme === value, theme)
        assert.equal(false, await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), name)
        await page.screenshot({path: path.join(output, `${name}.png`), fullPage: true})
        await pick().click();
        await peer.waitFor()
        assert.equal(false, await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), `${name}-picker`)
        await page.screenshot({path: path.join(output, `${name}-picker.png`), fullPage: true})
        await dialog.getByRole('button', {name: '取消', exact: true}).click()
    }
    pass('桌面窄屏深浅主题与真实选择弹窗布局')

    await page.setViewportSize({width: 1440, height: 1000})
    await mount({catalog: true})
    await page.locator('.catalog-kind').first().waitFor()
    assert.ok((await page.locator('.catalog-kind').allTextContents()).every(text => text.trim() === '智能体'))
    await page.getByRole('button', {name: '列表视图', exact: true}).click()
    await page.locator('tbody tr').first().waitFor()
    assert.equal(1, await page.getByRole('columnheader', {name: '类型', exact: true}).count())
    assert.doesNotMatch(await page.locator('tbody').innerText(), /主 Agent|子 Agent|主智能体|子智能体/)
    pass('目录卡片与表格统一智能体标签')
    assert.deepEqual([], errors)
    pass('无浏览器异常')
} finally {
    await fs.writeFile(path.join(output, 'browser-result.json'), JSON.stringify({checks, errors, requests}, null, 2))
    await browser?.close();
    await server?.close()
}
console.log(`AGENT_COLLABORATION_BROWSER_PASSED checks=${checks.length}`)
