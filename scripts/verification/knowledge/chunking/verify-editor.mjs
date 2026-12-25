// 仅挂载真实 Vue 编辑器及其 JSON 编辑器；API、依赖选择器和组织选择器使用本地替身。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import {homedir} from 'node:os'
import {fileURLToPath} from 'node:url'
import {createRequire} from 'node:module'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../..')
const output = path.resolve(process.env.KNOWLEDGE_CHUNKING_EDITOR_EVIDENCE_DIR || path.join(root, 'evidence/knowledge-chunking-20261105/frontend'))
fs.mkdirSync(output, {recursive: true})
const require = createRequire(path.join(root, 'web/package.json'))
const {createServer} = require('vite')
const vuePlugin = require('@vitejs/plugin-vue').default
const playwrightModule = process.env.PLAYWRIGHT_MODULE || path.join(homedir(), '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const {chromium} = createRequire(import.meta.url)(playwrightModule)
const editorPath = path.join(root, 'web/src/components/KnowledgeEditor.vue')
const errors = [], checks = [], observations = [], requestPaths = []
let browser, server

function check(name, condition) {
    assert.ok(condition, name)
    checks.push(name)
    console.log(`PASS ${name}`)
}

const fixturePlugin = {
    name: 'knowledge-editor-fixture',
    enforce: 'pre',
    resolveId(source, importer) {
        if (!importer?.split('?')[0].replaceAll('\\', '/').includes('/src/components/KnowledgeEditor.vue')) return null
        if (source === '../lib/api') return '\0chunking-api'
        if (source === '../lib/state') return '\0chunking-state'
        if (['./Icon.vue', './CredentialField.vue', './ResourceBinding.vue', './ResourcePicker.vue', './OrganizationPicker.vue'].includes(source)) return `\0chunking-component:${source}`
        return null
    },
    load(id) {
        if (id === '\0chunking-api') return `export const report=()=>{}; export const resourceReferenceIds=()=>[]; export const resourcesByIds=async()=>[]`
        if (id === '\0chunking-state') return `export const state={actor:{orgIds:['fixture-org']}}`
        if (id.startsWith('\0chunking-component:')) return `import {defineComponent,h} from 'vue'; export default defineComponent({inheritAttrs:false,setup(_,ctx){return()=>h('span',ctx.attrs,ctx.slots.default?.())}})`
        return null
    },
    configureServer(vite) {
        vite.middlewares.use('/__chunking__', (request, response, next) => {
            if (request.url !== '/' && request.url !== '/index.html') return next()
            response.setHeader('content-type', 'text/html; charset=utf-8')
            response.end('<!doctype html><html><body><div id="app"></div><script type="module" src="/virtual:chunking-harness.js"></script></body></html>')
        })
    },
}

const harnessPlugin = {
    name: 'knowledge-editor-harness',
    resolveId(source) {
        return source === '/virtual:chunking-harness.js' ? '\0chunking-harness' : null
    },
    load(id) {
        if (id !== '\0chunking-harness') return null
        return `import ${JSON.stringify(path.join(root, 'web/src/style.css'))};import ${JSON.stringify(path.join(root, 'web/src/lib/preferences.css'))};import {createApp,defineComponent,h} from 'vue';import {createRouter,createMemoryHistory} from 'vue-router';import KnowledgeEditor from ${JSON.stringify(editorPath)};import UiSelect from ${JSON.stringify(path.join(root, 'web/src/components/UiSelect.vue'))};import Modal from ${JSON.stringify(path.join(root, 'web/src/components/Modal.vue'))};
const scenario=window.__scenario||{};window.__saved=[];const router=createRouter({history:createMemoryHistory(),routes:[]});window.__app=createApp(defineComponent({setup(){return()=>h(Modal,{title:'知识库设置',wide:true,onClose:()=>{}},{default:()=>h(KnowledgeEditor,{resource:scenario.resource,readonly:scenario.readonly,saving:scenario.saving,onSave:value=>window.__saved.push(value),onCancel:()=>{}})})}}));window.__app.use(router);window.__app.component('UiSelect',UiSelect);window.__app.mount('#app');`
    },
}

try {
    server = await createServer({
        root: path.join(root, 'web'),
        cacheDir: path.join(output, 'vite-cache'),
        configFile: false,
        optimizeDeps: {noDiscovery: true, include: [], entries: []},
        plugins: [vuePlugin(), fixturePlugin, harnessPlugin],
        appType: 'custom',
        server: {host: '127.0.0.1', port: 0, strictPort: false}
    })
    await server.listen()
    const address = server.httpServer.address()
    const base = `http://127.0.0.1:${address.port}/__chunking__/`
    browser = await chromium.launch({
        executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
        headless: true
    })
    const page = await browser.newPage()
    page.on('pageerror', error => errors.push(error.message))
    page.on('request', request => requestPaths.push(new URL(request.url()).pathname))
    page.setDefaultTimeout(10000)

    async function mount(resource, flags = {}) {
        await page.evaluate(scenario => localStorage.setItem('chunking-scenario', JSON.stringify(scenario)), {resource, ...flags})
        await page.reload({waitUntil: 'networkidle'})
        await page.locator('.knowledge-editor').waitFor()
        await page.waitForFunction(() => !document.querySelector('.knowledge-editor .knowledge-editor-actions .text-muted'))
    }

    const strategyInput = () => page.locator('.knowledge-model-row .ui-select-native')
    const strategyTrigger = () => page.getByRole('combobox', {name: '分块策略'})
    const strategyValue = () => strategyInput().inputValue()

    async function chooseStrategy(value) {
        const labels = {
            GENERAL: '固定长度（General）',
            RECURSIVE: '递归文本（Recursive）',
            HEADING: '章节结构（Heading）',
            PARENT_CHILD: '父子分块'
        }
        await strategyTrigger().click()
        await page.getByRole('option', {name: labels[value], exact: true}).click()
    }

    await page.addInitScript(() => {
        window.__scenario = JSON.parse(localStorage.getItem('chunking-scenario') || '{}')
    })
    await page.goto(base, {waitUntil: 'networkidle'})

    const legacy = {
        id: 'legacy',
        type: 'KNOWLEDGE',
        name: '旧知识库',
        description: '旧描述',
        ownerOrgId: 'fixture-org',
        config: {parserOptions: {keep: true}},
        explicitBindings: ['dep-a'],
        recordVersion: 11
    }
    await mount(legacy)
    await page.getByLabel('知识库名称').fill('旧知识库')
    await page.locator('.knowledge-advanced > summary').click()
    const legacyDisplay = {
        strategy: await strategyValue(),
        size: await page.getByLabel('切片长度').inputValue(),
        overlap: await page.getByLabel('切片重叠长度').inputValue()
    }
    observations.push(`LEGACY_DEFAULTS ${JSON.stringify(legacyDisplay)}`)
    console.log(observations.at(-1))
    check('legacy absent values display GENERAL and backend length defaults', legacyDisplay.strategy === 'GENERAL' && legacyDisplay.size === '1000' && legacyDisplay.overlap === '150')
    await page.getByLabel('知识库描述').fill('仅修改描述')
    check('legacy description-only save is enabled', await page.getByRole('button', {name: '保存配置'}).isEnabled())
    await page.getByRole('button', {name: '保存配置'}).click()
    const legacySave = await page.evaluate(() => window.__saved[0])
    check('legacy description-only save does not add defaults or strategy', !Object.hasOwn(legacySave.config, 'chunkStrategy') && !Object.hasOwn(legacySave.config, 'chunkSize') && !Object.hasOwn(legacySave.config, 'chunkOverlap'))
    check('legacy save preserves parser options, explicit dependencies and version', JSON.stringify(legacySave.config.parserOptions) === JSON.stringify({keep: true}) && JSON.stringify(legacySave.explicitBindings) === JSON.stringify(['dep-a']) && legacySave.recordVersion === 11)

    await mount({
        ...legacy,
        config: {chunkStrategy: null, chunkSize: null, chunkOverlap: null, parserOptions: {keepNulls: true}}
    })
    await page.getByLabel('知识库名称').fill('旧知识库')
    await page.locator('.knowledge-advanced > summary').click()
    const nullDisplay = {
        strategy: await strategyValue(),
        size: await page.getByLabel('切片长度').inputValue(),
        overlap: await page.getByLabel('切片重叠长度').inputValue()
    }
    observations.push(`LEGACY_NULL_DEFAULTS ${JSON.stringify(nullDisplay)}`)
    console.log(observations.at(-1))
    check('legacy null fields display backend defaults', nullDisplay.strategy === 'GENERAL' && nullDisplay.size === '1000' && nullDisplay.overlap === '150')
    await page.getByLabel('知识库描述').fill('修改空值旧配置描述')
    await page.getByRole('button', {name: '保存配置'}).click()
    const nullSave = await page.evaluate(() => window.__saved[0])
    check('legacy null description save preserves null fields without adding strategy', nullSave.config.chunkStrategy === null && nullSave.config.chunkSize === null && nullSave.config.chunkOverlap === null)

    await mount({...legacy, config: {...legacy.config, chunkStrategy: '  ', chunkSize: 1000, chunkOverlap: 150}})
    check('whitespace-only legacy strategy displays GENERAL without mutation', await strategyValue() === 'GENERAL')
    await page.getByLabel('知识库名称').fill('旧知识库')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByRole('button', {name: '保存配置'}).click()
    check('saving untouched whitespace strategy preserves original config value', (await page.evaluate(() => window.__saved[0].config.chunkStrategy)) === '  ')

    await mount(undefined)
    check('new resource defaults to RECURSIVE', await strategyValue() === 'RECURSIVE')
    await strategyTrigger().focus()
    await strategyTrigger().press('ArrowDown')
    check('real UiSelect opens from ArrowDown inside the modal', await page.getByRole('searchbox', {name: '搜索分块策略'}).isVisible())
    await page.getByRole('searchbox', {name: '搜索分块策略'}).press('Escape')
    check('real UiSelect Escape closes and restores trigger focus', await page.locator('.ui-select-menu').count() === 0 && await strategyTrigger().evaluate(trigger => document.activeElement === trigger))
    await page.getByLabel('知识库名称').fill('受保护的草稿')
    await page.getByRole('button', {name: '关闭'}).click()
    check('real editorGuard blocks Modal close for a dirty draft', await page.getByRole('dialog', {name: '保留未保存的更改？'}).isVisible())
    await page.getByRole('button', {name: '继续编辑'}).click()
    check('Modal guard keeps the dirty editor mounted when continuing edit', await page.locator('.knowledge-editor').isVisible())
    await mount(undefined)
    await chooseStrategy('PARENT_CHILD')
    check('PARENT_CHILD strategy is available', await strategyValue() === 'PARENT_CHILD')
    await page.locator('.knowledge-advanced > summary').click()
    check('parent-child configuration exposes parent chunk length', await page.getByLabel('父块长度（字符）').inputValue() === '4000')
    check('parent-child explains that retrieval returns the parent block', await page.getByText('子块用于检索，命中后返回父块。').isVisible())
    await page.getByLabel('知识库名称').fill('父子默认不补写')
    await page.getByRole('button', {name: '创建知识库'}).click()
    check('parent size display alone does not add it to the save payload', !Object.hasOwn((await page.evaluate(() => window.__saved[0])).config, 'parentChunkSize'))
    for (const strategy of ['GENERAL', 'RECURSIVE', 'HEADING', 'PARENT_CHILD']) {
        await mount(undefined)
        await page.getByLabel('知识库名称').fill('策略写回')
        await page.locator('.knowledge-advanced > summary').click()
        await chooseStrategy(strategy)
        if (strategy === 'HEADING') {
            check('HEADING hides overlap while retaining saved-value semantics', await page.getByLabel('切片重叠长度').count() === 0 && await page.getByText(/章节策略不使用字符重叠/).isVisible())
            await page.getByLabel('切片长度').fill('64')
            check('HEADING permits retained overlap greater than chunk size', await page.getByRole('button', {name: '创建知识库'}).isEnabled())
            await chooseStrategy('RECURSIVE')
            check('switching back to recursive reports retained overlap violation', await page.getByRole('alert').innerText().then(text => text.includes('重叠长度必须小于')) && await page.getByRole('button', {name: '创建知识库'}).isDisabled())
            await page.getByLabel('切片长度').fill('1000')
            await page.getByLabel('切片重叠长度').fill('150')
            await chooseStrategy('HEADING')
        }
        if (strategy === 'PARENT_CHILD') {
            await page.getByLabel('父块长度（字符）').fill('1200')
            await page.getByLabel('子块长度（字符）').fill('500')
            await page.getByLabel('子块重叠（字符）').fill('100')
            check('parent-child accepts parent larger than child and overlap below child size', await page.getByRole('button', {name: '创建知识库'}).isEnabled())
            await chooseStrategy('RECURSIVE')
            await page.getByLabel('父块长度（字符）').count().then(count => check('other strategies hide parent length', count === 0))
            await chooseStrategy('PARENT_CHILD')
            check('switching strategies retains parent and child values', await page.getByLabel('父块长度（字符）').inputValue() === '1200' && await page.getByLabel('子块长度（字符）').inputValue() === '500')
            await page.getByLabel('子块长度（字符）').fill('1200')
            check('equal parent and child lengths block saving', await page.getByRole('alert').innerText().then(text => text.includes('父块长度必须大于子块长度')) && await page.getByRole('button', {name: '创建知识库'}).isDisabled())
            await page.getByLabel('子块长度（字符）').fill('500')
        }
        check(`${strategy} is selected before saving`, await strategyValue() === strategy)
        await page.getByRole('button', {name: '创建知识库'}).click()
        const strategySave = await page.evaluate(() => window.__saved[0].config)
        check(`${strategy} selection is present in emitted save config`, strategySave.chunkStrategy === strategy)
        if (strategy === 'PARENT_CHILD') check('only explicitly edited parent size is persisted', strategySave.parentChunkSize === 1200 && strategySave.chunkSize === 500 && strategySave.chunkOverlap === 100)
        else check(`${strategy} without parent input does not gain a parent size`, !Object.hasOwn(strategySave, 'parentChunkSize'))
    }

    for (const [label, config] of [
        ['parent below child', {chunkStrategy: 'PARENT_CHILD', parentChunkSize: 499, chunkSize: 500, chunkOverlap: 0}],
        ['parent fractional', {chunkStrategy: 'PARENT_CHILD', parentChunkSize: 800.5, chunkSize: 500, chunkOverlap: 0}],
        ['parent below minimum on another strategy', {
            chunkStrategy: 'GENERAL',
            parentChunkSize: 63,
            chunkSize: 1000,
            chunkOverlap: 0
        }],
        ['parent above maximum on another strategy', {
            chunkStrategy: 'GENERAL',
            parentChunkSize: 16001,
            chunkSize: 1000,
            chunkOverlap: 0
        }],
    ]) {
        await mount({...legacy, config})
        await page.locator('.knowledge-advanced > summary').click()
        check(`${label} blocks saving`, await page.getByRole('button', {name: '保存配置'}).isDisabled())
    }

    for (const strategy of ['GENERAL', 'PARENT_CHILD']) {
        const config = {chunkStrategy: strategy, parentChunkSize: null, chunkSize: 1000, chunkOverlap: 100}
        await mount({...legacy, config})
        await page.locator('.knowledge-advanced > summary').click()
        check(`${strategy} accepts explicit null parent length as default`, await page.getByRole('button', {name: '保存配置'}).isEnabled())
        await page.getByRole('button', {name: '保存配置'}).click()
        check(`${strategy} save preserves explicit null parent shape`, (await page.evaluate(() => window.__saved[0].config.parentChunkSize)) === null)
    }

    for (const [label, parentChunkSize] of [['zero', 0], ['numeric string', '1200']]) {
        await mount({...legacy, config: {chunkStrategy: 'GENERAL', parentChunkSize, chunkSize: 1000, chunkOverlap: 0}})
        await page.locator('.knowledge-advanced > summary').click()
        check(`explicit ${label} parent length blocks saving`, await page.getByRole('button', {name: '保存配置'}).isDisabled())
    }

    const completeParentChildConfig = {
        chunkStrategy: 'PARENT_CHILD',
        parentChunkSize: 4000,
        chunkSize: 800,
        chunkOverlap: 120,
        parserOptions: {preserve: true},
        vectorMode: 'DEFAULT'
    }
    await mount({...legacy, config: {chunkStrategy: 'RECURSIVE', chunkSize: 1000, chunkOverlap: 150}})
    await page.locator('.knowledge-advanced > summary').click()
    await page.locator('.knowledge-extra > summary').last().click()
    await page.getByLabel('知识库完整配置').fill(JSON.stringify(completeParentChildConfig))
    check('valid full JSON parent-child configuration enables save', await page.getByRole('button', {name: '保存配置'}).isEnabled())
    await page.getByRole('button', {name: '保存配置'}).click()
    check('full JSON parent-child config and unrelated fields are emitted intact', JSON.stringify((await page.evaluate(() => window.__saved[0])).config) === JSON.stringify(completeParentChildConfig))

    await mount({
        ...legacy,
        config: {chunkStrategy: 'RECURSIVE', chunkSize: 1000, chunkOverlap: 200, parserOptions: {keep: true}}
    })
    await page.getByLabel('知识库名称').fill('旧知识库')
    await page.locator('.knowledge-advanced > summary').click()
    await chooseStrategy('HEADING')
    await page.getByRole('button', {name: '保存配置'}).click()
    const retainedSave = await page.evaluate(() => window.__saved[0])
    check('editing strategy preserves parser options, hidden overlap, dependencies and recordVersion', retainedSave.config.chunkStrategy === 'HEADING' && retainedSave.config.chunkOverlap === 200 && JSON.stringify(retainedSave.config.parserOptions) === JSON.stringify({keep: true}) && JSON.stringify(retainedSave.explicitBindings) === JSON.stringify(['dep-a']) && retainedSave.recordVersion === 11)

    for (const badStrategy of [42, {value: 'RECURSIVE'}]) {
        await mount({...legacy, config: {chunkSize: 1000, chunkOverlap: 150, chunkStrategy: badStrategy}})
        const strategyState = await page.evaluate(() => ({
            select: document.querySelector('[aria-label="分块策略"]')?.value,
            alert: document.querySelector('[role="alert"]')?.textContent,
            disabled: document.querySelector('.knowledge-editor-actions .primary')?.disabled
        }))
        observations.push(`NON_STRING_STRATEGY ${typeof badStrategy} ${JSON.stringify(strategyState)}`)
        console.log(observations.at(-1))
        check(`non-string strategy ${typeof badStrategy} is rejected`, strategyState.alert?.includes('不支持的分块策略') && strategyState.disabled)
    }

    for (const [label, config] of [
        ['unknown JSON strategy', {chunkStrategy: 'OTHER', chunkSize: 1000, chunkOverlap: 150}],
        ['fractional JSON length', {chunkStrategy: 'GENERAL', chunkSize: 1000.5, chunkOverlap: 150}],
        ['numeric-string JSON length', {chunkStrategy: 'GENERAL', chunkSize: '1000', chunkOverlap: 150}],
        ['out-of-range JSON length', {chunkStrategy: 'GENERAL', chunkSize: 16001, chunkOverlap: 150}],
        ['below-range JSON length', {chunkStrategy: 'GENERAL', chunkSize: 63, chunkOverlap: 0}],
        ['fractional JSON overlap', {chunkStrategy: 'GENERAL', chunkSize: 1000, chunkOverlap: 1.5}],
        ['out-of-range JSON overlap', {chunkStrategy: 'GENERAL', chunkSize: 1000, chunkOverlap: 16000}],
        ['empty-string JSON overlap', {chunkStrategy: 'GENERAL', chunkSize: 1000, chunkOverlap: ''}],
    ]) {
        await mount({...legacy, config})
        await page.locator('.knowledge-advanced > summary').click()
        await page.locator('.knowledge-extra > summary').last().click()
        const editor = page.getByLabel('知识库完整配置')
        await editor.fill(JSON.stringify(config))
        await page.getByRole('button', {name: '保存配置'}).waitFor()
        check(`${label} blocks saving`, await page.getByRole('button', {name: '保存配置'}).isDisabled())
    }

    await mount({...legacy, config: {chunkStrategy: 'GENERAL', chunkSize: 1000, chunkOverlap: 150}})
    await page.locator('.knowledge-advanced > summary').click()
    await page.locator('.knowledge-extra > summary').last().click()
    await page.getByLabel('知识库完整配置').fill('{"chunkSize":')
    check('syntactically invalid JSON blocks saving with a visible error', await page.getByRole('button', {name: '保存配置'}).isDisabled() && await page.getByText(/JSON 无效/).isVisible())

    await mount({...legacy, config: {chunkStrategy: 'GENERAL', chunkSize: 1000, chunkOverlap: 150}}, {readonly: true})
    check('readonly mode exposes no save button and disables fields', await page.getByRole('button', {name: '保存配置'}).count() === 0 && await strategyTrigger().isDisabled())
    await mount({...legacy, config: {chunkStrategy: 'GENERAL', chunkSize: 1000, chunkOverlap: 150}}, {saving: true})
    check('saving mode disables save button and fields', await page.locator('.knowledge-editor-actions .primary').isDisabled() && await strategyTrigger().isDisabled())

    await mount(undefined)
    await chooseStrategy('PARENT_CHILD')
    await page.locator('.knowledge-advanced > summary').click()
    for (const [name, width, height, theme] of [['desktop-light', 1440, 1100, 'light'], ['mobile-dark', 390, 844, 'dark']]) {
        await page.setViewportSize({width, height})
        await page.evaluate(themeName => {
            document.documentElement.dataset.theme = themeName
        }, theme)
        await page.getByLabel('父块长度（字符）').evaluate(input => input.scrollIntoView({block: 'start'}))
        await page.locator('.modal-body').evaluate(body => {
            body.scrollTop = Math.max(0, body.scrollTop - 40)
        })
        await page.waitForTimeout(100)
        const layout = await page.evaluate(() => {
            const body = document.querySelector('.modal-body')?.getBoundingClientRect()
            const labels = ['父块长度（字符）', '子块长度（字符）', '子块重叠（字符）'].map(name => {
                const field = [...document.querySelectorAll('input[aria-label]')].find(input => input.getAttribute('aria-label') === name)?.closest('.field')
                const rect = field?.getBoundingClientRect()
                const input = field?.querySelector('input'), label = field?.querySelector('span')
                return {
                    name,
                    top: rect?.top,
                    bottom: rect?.bottom,
                    left: rect?.left,
                    right: rect?.right,
                    inputBackground: input && getComputedStyle(input).backgroundColor,
                    labelColor: label && getComputedStyle(label).color,
                    present: !!field
                }
            })
            const modal = document.querySelector('.modal-body')
            return {
                viewport: innerWidth,
                document: document.documentElement.scrollWidth,
                modalBody: body && {top: body.top, bottom: body.bottom},
                scroll: modal && {top: modal.scrollTop, height: modal.scrollHeight, client: modal.clientHeight},
                labels
            }
        })
        observations.push(`LAYOUT ${name} ${JSON.stringify(layout)}`)
        check(`${name} shows every parent-child field without horizontal overflow`, layout.document <= layout.viewport && layout.labels.every(field => field.present && field.left >= 0 && field.right <= layout.viewport))
        check(`${name} keeps every parent-child field within the modal viewport`, layout.labels.every(field => field.top >= layout.modalBody.top && field.bottom <= layout.modalBody.bottom))
        if (theme === 'dark') check('dark parent-child labels and inputs use readable dark-theme colors', layout.labels.every(field => field.inputBackground !== 'rgb(255, 255, 255)' && field.labelColor.split(/[(), ]+/).filter(Boolean).slice(1, 4).reduce((sum, value) => sum + Number(value), 0) > 300))
        await page.screenshot({path: path.join(output, `parent-child-${name}.png`), fullPage: true})
    }

    check('browser runtime has no errors', errors.length === 0)
    check('fixture made no API requests', requestPaths.every(pathname => pathname !== '/api' && !pathname.startsWith('/api/')))
    fs.writeFileSync(path.join(output, 'interaction.log'), `${checks.map(name => `PASS ${name}`).join('\n')}\nKNOWLEDGE_CHUNKING_INTERACTION_PASSED checks=${checks.length}\n`)
    console.log(`KNOWLEDGE_CHUNKING_INTERACTION_PASSED checks=${checks.length}`)
} catch (error) {
    errors.push(error.stack || error.message)
    fs.writeFileSync(path.join(output, 'interaction.log'), `${observations.join('\n')}\n${checks.map(name => `PASS ${name}`).join('\n')}\nFAIL ${error.message}\n`)
    console.error(error.stack || error.message)
    process.exitCode = 1
} finally {
    await browser?.close()
    await server?.close()
}
