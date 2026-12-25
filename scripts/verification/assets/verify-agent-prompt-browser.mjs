// 本地浏览器夹具验证智能体提示词回填，不调用真实模型或业务服务。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import {homedir} from 'node:os'
import {fileURLToPath} from 'node:url'
import {createRequire} from 'node:module'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const output = process.env.AGENT_PROMPT_BROWSER_EVIDENCE_DIR || path.join(root, 'evidence/agent-prompt-browser')
fs.mkdirSync(output, {recursive: true})
const require = createRequire(path.join(root, 'web/package.json'))
const {createServer} = require('vite')
const vuePlugin = require('@vitejs/plugin-vue').default
const playwrightModule = process.env.PLAYWRIGHT_MODULE || path.join(homedir(), '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const {chromium} = createRequire(import.meta.url)(playwrightModule)
const editorPath = path.join(root, 'web/src/components/AgentEditor.vue')
const errors = []
let browser, server

const fixture = {
    name: 'agent-prompt-fixture',
    enforce: 'pre',
    resolveId(source, importer) {
        const file = importer?.split('?')[0].replaceAll('\\', '/') || ''
        if (!file.includes('/src/components/AgentEditor.vue')) return null
        if (source === '../lib/api') return '\0agent-prompt-api'
        if (source === '../lib/state') return '\0agent-prompt-state'
        if (source === '../lib/editorGuard') return '\0agent-prompt-guard'
        if (['./ResourcePicker.vue', './ResourceBinding.vue', './OrganizationPicker.vue'].includes(source)) return `\0agent-prompt-${path.basename(source, '.vue')}`
        return null
    },
    load(id) {
        if (id === '\0agent-prompt-api') return `
export class ApiError extends Error { constructor(status,code,message,traceId){super(message);this.status=status;this.code=code;this.traceId=traceId} }
export const report=()=>{};export const resourceReferenceIds=()=>[];export const resourcesByIds=async()=>[];export const upload=async()=>({});
export async function api(path,method,data){window.__calls.push({path,method,data});return new Promise((resolve,reject)=>{window.__finish={resolve,reject}})};`
        if (id === '\0agent-prompt-state') return `export const state={actor:{orgIds:['org-1']}};export const toast=message=>window.__toasts.push(message);`
        if (id === '\0agent-prompt-guard') return `export const useEditorDraft=(_read,options)=>{window.__busy=()=>options.busy();return {}};`
        if (id === '\0agent-prompt-ResourcePicker') return `import {defineComponent,h} from 'vue';export default defineComponent({props:['modelValue','title'],emits:['update:modelValue'],setup(props,{emit}){return()=>h('label',{class:'field'},[h('span',props.title),h('select',{value:props.modelValue,onChange:event=>emit('update:modelValue',event.target.value)},[h('option',{value:''},'请选择'),h('option',{value:'model-1'},'测试模型')])])}})`
        if (id === '\0agent-prompt-OrganizationPicker') return `import {defineComponent,h} from 'vue';export default defineComponent({props:['modelValue'],emits:['update:modelValue'],setup(props,{emit}){return()=>h('input',{value:props.modelValue,onInput:event=>emit('update:modelValue',event.target.value)})}})`
        if (id === '\0agent-prompt-ResourceBinding') return `import {defineComponent,h} from 'vue';export default defineComponent({setup(){return()=>h('div')}})`
        if (id === '\0agent-prompt-harness') return `import '/src/style.css';import '/src/enterprise-ui.css';import '/src/lib/preferences.css';import {createApp,defineComponent,h} from 'vue';import AgentEditor from ${JSON.stringify(editorPath)};
const scenario=JSON.parse(localStorage.getItem('agent-prompt-scenario')||'{}');window.__calls=[];window.__toasts=[];window.__saved=[];
const select=defineComponent({props:['modelValue'],emits:['update:modelValue'],setup(props,{emit,slots,attrs}){return()=>h('select',{...attrs,value:props.modelValue,onChange:event=>emit('update:modelValue',event.target.value)},slots.default?.())}});
const app=createApp(defineComponent({setup(){return()=>h(AgentEditor,{resource:scenario.resource,readonly:scenario.readonly,onSave:value=>window.__saved.push(value),onCancel:()=>{}})}}));app.component('UiSelect',select);app.mount('#app');`
        return null
    },
    resolveDynamicImport() {
        return null
    },
    configureServer(vite) {
        vite.middlewares.use('/__agent_prompt__', (request, response, next) => {
            if (request.url !== '/' && request.url !== '/index.html') return next()
            response.setHeader('content-type', 'text/html; charset=utf-8')
            response.end('<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head><body><div id="app"></div><script type="module" src="/virtual:agent-prompt-harness.js"></script></body></html>')
        })
    }
}
const harness = {
    name: 'agent-prompt-harness',
    resolveId(source) {
        return source === '/virtual:agent-prompt-harness.js' ? '\0agent-prompt-harness' : null
    },
}

try {
    server = await createServer({
        root: path.join(root, 'web'),
        cacheDir: path.join(output, 'vite-cache'),
        configFile: false,
        optimizeDeps: {noDiscovery: true, include: [], entries: []},
        plugins: [vuePlugin(), fixture, harness],
        appType: 'custom',
        server: {host: '127.0.0.1', port: 0}
    })
    await server.listen()
    browser = await chromium.launch({
        executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
        headless: true
    })
    const page = await browser.newPage({viewport: {width: 1440, height: 900}})
    page.on('pageerror', error => errors.push(error.message))
    const address = server.httpServer.address()
    const url = `http://127.0.0.1:${address.port}/__agent_prompt__/`

    async function mount(resource, readonly = false) {
        if (page.url() === 'about:blank') await page.goto(url, {waitUntil: 'networkidle'})
        await page.evaluate(value => localStorage.setItem('agent-prompt-scenario', JSON.stringify(value)), {
            resource,
            readonly
        })
        await page.reload({waitUntil: 'networkidle'})
        await page.getByLabel('系统提示词').waitFor()
    }

    await mount()
    const button = page.getByRole('button', {name: '优化提示词'})
    assert.equal(await button.isDisabled(), true, '未选模型时禁用优化')
    await page.getByLabel('对话模型').selectOption('model-1')
    await page.getByLabel('智能体名称').fill('项目分析助手')
    await page.getByLabel('智能体说明').fill('分析项目进度与风险')
    await page.getByLabel('系统提示词').fill('请回答项目问题')
    await button.click()
    await page.waitForFunction(() => window.__calls.length === 1)
    const request = await page.evaluate(() => window.__calls[0])
    assert.equal(request.path, '/agents/optimize-prompt')
    assert.equal(request.method, 'POST')
    assert.equal(request.data.agent.name, '项目分析助手')
    assert.equal(request.data.agent.description, '分析项目进度与风险')
    assert.equal(request.data.agent.config.systemPrompt, '请回答项目问题')
    assert.equal(request.data.agent.config.modelId, 'model-1')
    assert.equal(await page.getByLabel('系统提示词').isDisabled(), true, '优化中禁用表单')
    assert.equal(await page.getByRole('button', {name: '保存智能体草稿'}).isDisabled(), true, '优化中禁用保存')
    assert.equal(await page.evaluate(() => window.__busy()), true, '优化中阻止关闭')
    await page.evaluate(() => window.__finish.resolve({systemPrompt: '优化后的完整提示词'}))
    await page.getByRole('button', {name: '优化提示词'}).waitFor()
    assert.equal(await page.getByLabel('系统提示词').inputValue(), '优化后的完整提示词')
    assert.equal(await page.evaluate(() => window.__saved.length), 0, '优化不自动保存')
    await page.screenshot({path: path.join(output, 'new-desktop.png')})

    await page.getByRole('button', {name: '优化提示词'}).click()
    await page.waitForFunction(() => window.__calls.length === 2)
    await page.evaluate(() => window.__finish.reject(new Error('模型暂不可用')))
    await page.getByRole('alert').getByText('模型暂不可用').waitFor()
    assert.equal(await page.getByLabel('系统提示词').inputValue(), '优化后的完整提示词', '失败保留原文')

    const resource = {
        id: 'agent-1',
        type: 'AGENT',
        name: '现有智能体',
        description: '现有说明',
        ownerOrgId: 'org-1',
        config: {modelId: 'model-1', systemPrompt: '旧提示词', agentRole: 'MAIN'},
        explicitBindings: ['tool-1'],
        actions: ['EDIT']
    }
    await mount(resource)
    await page.getByRole('button', {name: '优化提示词'}).click()
    await page.waitForFunction(() => window.__calls.length === 1)
    assert.equal((await page.evaluate(() => window.__calls[0].data.agent)).id, 'agent-1', '编辑表单发送资源 ID 和当前绑定')
    assert.deepEqual((await page.evaluate(() => window.__calls[0].data.agent.explicitBindings)), ['tool-1'])
    await page.evaluate(() => window.__finish.resolve({systemPrompt: '编辑优化结果'}))
    await page.getByRole('button', {name: '优化提示词'}).waitFor()
    assert.equal(await page.getByLabel('系统提示词').inputValue(), '编辑优化结果')

    await page.setViewportSize({width: 390, height: 844})
    await page.screenshot({path: path.join(output, 'edit-mobile.png')})
    const layout = await page.evaluate(() => ({
        width: innerWidth, scrollWidth: document.documentElement.scrollWidth,
        heading: document.querySelector('.prompt-heading').getBoundingClientRect().toJSON(),
        button: document.querySelector('.prompt-heading button').getBoundingClientRect().toJSON()
    }))
    assert.ok(layout.scrollWidth <= layout.width, '窄屏没有水平溢出')
    assert.ok(layout.button.right <= layout.width && layout.button.left >= 0, '窄屏按钮完整可见')
    await page.evaluate(() => document.documentElement.dataset.theme = 'dark')
    await page.waitForTimeout(250)
    await page.screenshot({path: path.join(output, 'edit-mobile-dark.png')})
    assert.ok((await page.evaluate(() => getComputedStyle(document.body).backgroundColor)) !== 'rgb(255, 255, 255)', '深色主题背景生效')
    const darkButton = await page.evaluate(() => {
        const element = document.querySelector('.prompt-heading button')
        const style = getComputedStyle(element)
        return {disabled: element.disabled, background: style.backgroundColor, color: style.color}
    })
    assert.equal(darkButton.disabled, false, '深色主题下优化按钮可用')
    assert.notEqual(darkButton.background, 'rgb(255, 255, 255)', '深色主题下按钮背景不为纯白')
    await page.getByRole('button', {name: '高级配置'}).click()
    await page.getByText('完整智能体配置').click()
    await page.getByLabel('完整配置').fill('{"systemPrompt":')
    await page.getByRole('button', {name: '基础配置'}).click()
    assert.equal(await page.getByRole('button', {name: '优化提示词'}).isDisabled(), true, '高级 JSON 无效时禁止优化')
    assert.equal(await page.getByLabel('系统提示词').inputValue(), '编辑优化结果', '无效 JSON 不覆盖当前提示词')
    await mount(resource, true)
    assert.equal(await page.getByRole('button', {name: '优化提示词'}).count(), 0, '只读模式隐藏按钮')
    assert.deepEqual(errors, [], '无浏览器运行时异常')
    console.log('PASS agent prompt browser checks: new, edit, loading, failure, invalid JSON, readonly, responsive, dark theme')
    console.log(`Evidence: ${output}`)
} finally {
    await browser?.close()
    await server?.close()
}
