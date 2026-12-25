// 通过本地 Vite 与 Playwright 夹具验证知识库向量连接 UI，不调用真实后端。
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import {homedir} from 'node:os'
import {fileURLToPath} from 'node:url'
import {createRequire} from 'node:module'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../../..')
const output = process.env.KNOWLEDGE_VECTOR_EDITOR_EVIDENCE_DIR || path.join(root, 'evidence/knowledge-vector-20261105/frontend')
fs.mkdirSync(output, {recursive: true})
const require = createRequire(path.join(root, 'web/package.json'))
const {createServer} = require('vite')
const vuePlugin = require('@vitejs/plugin-vue').default
const playwrightModule = process.env.PLAYWRIGHT_MODULE || path.join(homedir(), '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const {chromium} = createRequire(import.meta.url)(playwrightModule)
const editorPath = path.join(root, 'web/src/components/KnowledgeEditor.vue')
const checks = [], errors = [], calls = [], consoleMessages = []
let browser, server

function check(name, condition) {
    assert.ok(condition, name)
    checks.push(name)
    console.log(`PASS ${name}`)
}

const fixturePlugin = {
    name: 'knowledge-vector-fixture',
    enforce: 'pre',
    resolveId(source, importer) {
        const sourceFile = importer?.split('?')[0].replaceAll('\\', '/') || ''
        if (!sourceFile.includes('/src/components/KnowledgeEditor.vue') && !sourceFile.includes('/src/components/KnowledgeVectorCredential.vue')) return null
        if (source === '../lib/api') return 'vector:api'
        if (source === '../lib/state') return 'vector:state'
        if (source === '../lib/editorGuard') return 'vector:guard'
        if (['./Icon.vue', './CredentialField.vue', './ResourceBinding.vue', './ResourcePicker.vue', './OrganizationPicker.vue'].includes(source)) return `vector-component-${path.basename(source, '.vue')}.js`
        return null
    },
    load(id) {
        if (id === 'vector:api') return `export const report=()=>{}; export const resourceReferenceIds=()=>[]; export const resourcesByIds=async()=>[]; export async function api(path,method,data){window.__apiCalls.push({path,method,data});if(window.__apiFailure)throw new Error('fixture failure');if(window.__apiDelay)await new Promise(resolve=>window.__resolveApi=resolve);return {credentialRef:'DB:knowledge.vector.aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.123e4567-e89b-42d3-a456-426614174000'}}`
        if (id === 'vector:state') return `export const state={actor:{orgIds:['fixture-org']}}; export const toast=()=>{}`
        if (id === 'vector:guard') return `export const useEditorDraft=(read,options)=>{window.__draftInvalid=()=>!!options.invalid?.();window.__draftBusy=()=>!!options.busy?.();return {}}`
        if (id.startsWith('vector-component-')) return `import {defineComponent,h} from 'vue';export default defineComponent({inheritAttrs:false,setup(_,ctx){return()=>h('span',ctx.attrs,ctx.slots.default?.())}})`
        return null
    },
    configureServer(vite) {
        vite.middlewares.use('/__vector__', (request, response, next) => {
            if (request.url !== '/' && request.url !== '/index.html') return next()
            response.setHeader('content-type', 'text/html; charset=utf-8')
            response.end('<!doctype html><html><body><div id="app"></div><script type="module" src="/virtual:vector-harness.js"></script></body></html>')
        })
    },
}

const harnessPlugin = {
    name: 'knowledge-vector-harness',
    resolveId(source) {
        return source === '/virtual:vector-harness.js' ? '\0vector-harness' : null
    },
    load(id) {
        if (id !== '\0vector-harness') return null
        return `import {createApp,defineComponent,h} from 'vue';import KnowledgeEditor from ${JSON.stringify(editorPath)};
const select=defineComponent({props:{modelValue:{},ariaLabel:{}},emits:['update:modelValue'],setup(props,{emit,slots,attrs}){return()=>h('select',{...attrs,'aria-label':props.ariaLabel,value:props.modelValue,onChange:event=>emit('update:modelValue',event.target.value)},slots.default?.())}});
const scenario=JSON.parse(localStorage.getItem('vector-scenario')||'{}');window.__saved=[];window.__apiCalls=[];window.__app=createApp(defineComponent({setup(){return()=>h(KnowledgeEditor,{resource:scenario.resource,readonly:scenario.readonly,saving:scenario.saving,onSave:value=>window.__saved.push(value),onCancel:()=>{}})}}));window.__app.component('UiSelect',select);window.__app.mount('#app');`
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
    browser = await chromium.launch({
        executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
        headless: true
    })
    const page = await browser.newPage()
    page.on('pageerror', error => errors.push(error.message))
    page.on('console', message => consoleMessages.push(message.text()))
    page.setDefaultTimeout(10000)
    await page.goto(`http://127.0.0.1:${address.port}/__vector__/`, {waitUntil: 'networkidle'})

    async function mount(resource, flags = {}) {
        await page.evaluate(({resource, flags}) => {
            localStorage.setItem('vector-scenario', JSON.stringify({resource, ...flags}));
            window.__apiFailure = false
        }, {resource, flags})
        await page.reload({waitUntil: 'networkidle'})
        await page.locator('.knowledge-editor').waitFor()
        await page.waitForFunction(() => !document.querySelector('.knowledge-editor .knowledge-editor-actions .text-muted'))
    }

    const legacy = {
        id: 'kb-1',
        type: 'KNOWLEDGE',
        name: '知识库',
        description: '',
        ownerOrgId: 'fixture-org',
        config: {qdrantCredentialRef: 'DB:legacy', qdrantUrl: 'http://old', parserOptions: {keep: true}},
        explicitBindings: [],
        recordVersion: 3
    }
    const secureRef = 'DB:knowledge.vector.aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.123e4567-e89b-42d3-a456-426614174000'
    await mount(undefined)
    await page.getByLabel('知识库名称').fill('新知识库')
    await page.locator('.knowledge-advanced > summary').click()
    check('new knowledge base defaults to platform vector config', await page.getByLabel('向量服务模式').inputValue() === 'DEFAULT' && await page.getByText(/无需填写地址和密钥/).isVisible())
    check('default mode hides endpoint and credential inputs', await page.getByLabel('向量服务类型').count() === 0 && await page.getByLabel('向量服务 URL').count() === 0 && await page.getByLabel('向量服务密钥').count() === 0)
    await page.getByRole('button', {name: '创建知识库'}).click()
    check('new resource persists DEFAULT mode without hidden endpoint fields', (await page.evaluate(() => window.__saved[0].config.vectorMode)) === 'DEFAULT' && !(await page.evaluate(() => Object.hasOwn(window.__saved[0].config, 'vectorUrl'))))

    for (const [type, url] of [['QDRANT', 'https://qdrant.example.test'], ['MILVUS', 'http://milvus.example.test'], ['WEAVIATE', 'https://weaviate.example.test'], ['PGVECTOR', 'postgresql://db.example.test:5432/knowledge'], ['ELASTICSEARCH', 'https://search.example.test']]) {
        await mount(undefined)
        await page.getByLabel('知识库名称').fill('自定义连接')
        await page.locator('.knowledge-advanced > summary').click()
        await page.getByLabel('向量服务模式').selectOption('CUSTOM')
        check(`${type} is available`, await page.getByLabel('向量服务类型').locator(`option[value="${type}"]`).count() === 1)
        await page.getByLabel('向量服务类型').selectOption(type)
        await page.getByLabel('向量服务 URL').fill(url)
        if (type === 'PGVECTOR') {
            check('PGvector requires a saved credential reference before knowledge save', await page.getByRole('button', {name: '创建知识库'}).isDisabled() && await page.getByText(/先保存数据库凭证/).isVisible())
            await page.getByLabel('数据库用户名').fill('fixture-user')
            check('unsaved PostgreSQL username participates in pending close protection', await page.evaluate(() => window.__draftInvalid()))
            await page.getByLabel('数据库密码').fill('pg-secret')
            await page.getByRole('button', {name: '保存数据库凭证'}).click()
            await page.waitForFunction(() => window.__apiCalls.length === 1)
            const pgApiCall = await page.evaluate(() => window.__apiCalls[0])
            calls.push(pgApiCall)
            check('PostgreSQL credentials use the dedicated endpoint and JSON payload', pgApiCall.path === '/knowledge-vector-credentials' && pgApiCall.data.vectorType === 'PGVECTOR' && pgApiCall.data.vectorUrl === url && pgApiCall.data.value === JSON.stringify({
                username: 'fixture-user',
                password: 'pg-secret'
            }))
            check('PostgreSQL credential fields clear after save and editor keeps only reference', await page.getByLabel('数据库用户名').count() === 0 && await page.getByLabel('数据库密码').count() === 0 && await page.getByLabel('向量服务凭证引用').inputValue() === 'DB:knowledge.vector.aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.123e4567-e89b-42d3-a456-426614174000')
            check('PostgreSQL credentials never enter save event config or persistent storage', !JSON.stringify(await page.evaluate(() => window.__saved)).includes('fixture-user') && !JSON.stringify(await page.evaluate(() => ({
                local: localStorage,
                session: sessionStorage
            }))).includes('pg-secret'))
        } else {
            check(`${type} valid custom URL enables save with optional credential`, await page.getByRole('button', {name: '创建知识库'}).isEnabled())
        }
        await page.getByRole('button', {name: '创建知识库'}).click()
        const config = await page.evaluate(() => window.__saved[0].config)
        check(`${type} selection and URL are saved`, config.vectorMode === 'CUSTOM' && config.vectorType === type && config.vectorUrl === url)
    }

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('PostgreSQL地址校验')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('PGVECTOR')
    await page.getByLabel('数据库用户名').fill('fixture-user')
    for (const url of ['jdbc:postgresql://db.example.test/knowledge', 'postgresql://db.example.test:5432/knowledge', ...['disable', 'allow', 'prefer', 'require', 'verify-ca', 'verify-full'].map(mode => `jdbc:postgresql://db.example.test/knowledge?sslmode=${mode}`)]) {
        await page.getByLabel('向量服务 URL').fill(url)
        check(`valid PostgreSQL URL enables credential save: ${url}`, await page.getByRole('button', {name: '保存数据库凭证'}).isEnabled() && await page.evaluate(() => window.__apiCalls.length === 0))
    }
    for (const url of ['http://db.example.test/knowledge', 'jdbc:postgresql://user:pass@db.example.test/knowledge', 'postgresql://db.example.test/knowledge#fragment', 'postgresql://db.example.test/knowledge?user=secret', 'postgresql://db.example.test/knowledge?sslmode=invalid', 'postgresql://db.example.test/knowledge?sslmode=require&user=x', 'postgresql://db.example.test/knowledge?foo=bar=require', 'postgresql://db.example.test/knowledge?', 'postgresql://db.example.test/knowledge#', 'postgresql://@db.example.test/knowledge', 'postgresql://db.example.test:65536/knowledge', 'postgresql://db.example.test/']) {
        await page.getByLabel('向量服务 URL').fill(url)
        check(`invalid PostgreSQL URL disables credential save and sends no request: ${url}`, await page.getByRole('button', {name: '保存数据库凭证'}).isDisabled() && await page.evaluate(() => window.__apiCalls.length === 0))
    }
    await page.getByLabel('向量服务 URL').fill('jdbc:postgresql://db.example.test/knowledge?sslmode=require')
    check('valid PostgreSQL URL sends credentials only after save is activated', await page.getByRole('button', {name: '保存数据库凭证'}).isEnabled())
    await page.getByRole('button', {name: '保存数据库凭证'}).click()
    await page.waitForFunction(() => window.__apiCalls.length === 1)
    check('valid PostgreSQL URL sends one dedicated credential request', await page.evaluate(() => window.__apiCalls.length === 1 && window.__apiCalls[0].data.vectorType === 'PGVECTOR'))
    await mount(undefined)
    await page.getByLabel('知识库名称').fill('校验连接')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('PGVECTOR')
    await page.getByLabel('向量服务 URL').fill('jdbc:postgresql://db.example.test/knowledge?sslmode=require')
    await page.getByLabel('数据库用户名').fill('fixture-user')
    check('PostgreSQL username without saved reference blocks knowledge save', await page.getByRole('button', {name: '创建知识库'}).isDisabled())
    await page.getByLabel('数据库用户名').fill('')
    check('PostgreSQL with no saved reference blocks knowledge save even with blank credentials', await page.getByRole('button', {name: '创建知识库'}).isDisabled() && await page.evaluate(() => window.__saved.length === 0))

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('PostgreSQL凭证清理')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('PGVECTOR')
    await page.getByLabel('向量服务 URL').fill('postgresql://db.example.test/knowledge')
    await page.getByLabel('数据库用户名').fill('temporary-user')
    await page.getByLabel('数据库密码').fill('temporary-password')
    await page.getByLabel('向量服务类型').selectOption('ELASTICSEARCH')
    check('switching away from PostgreSQL clears unsaved username and password', await page.getByLabel('数据库用户名').count() === 0 && await page.getByLabel('数据库密码').count() === 0 && await page.getByLabel('向量服务密钥').inputValue() === '')
    await page.getByLabel('向量服务类型').selectOption('PGVECTOR')
    check('switching back to PostgreSQL does not restore unsaved credentials', await page.getByLabel('数据库用户名').inputValue() === '' && await page.getByLabel('数据库密码').inputValue() === '')
    await page.getByLabel('数据库用户名').fill('temporary-user')
    await page.getByLabel('数据库密码').fill('temporary-password')
    await page.getByLabel('向量服务模式').selectOption('DEFAULT')
    check('switching to DEFAULT clears both unsaved PostgreSQL credential fields', await page.getByLabel('数据库用户名').count() === 0 && await page.getByLabel('数据库密码').count() === 0 && !(await page.evaluate(() => window.__draftInvalid())))

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('PostgreSQL JSON默认清理')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('PGVECTOR')
    await page.getByLabel('向量服务 URL').fill('postgresql://db.example.test/knowledge')
    await page.getByLabel('数据库用户名').fill('json-user')
    await page.getByLabel('数据库密码').fill('json-password')
    await page.locator('.knowledge-extra > summary').last().click()
    await page.getByLabel('知识库完整配置').fill('{"vectorMode":"DEFAULT","vectorType":"PGVECTOR","vectorUrl":"postgresql://db.example.test/knowledge"}')
    check('advanced JSON switching to DEFAULT clears unsaved PostgreSQL credentials', await page.getByLabel('数据库用户名').count() === 0 && await page.getByLabel('数据库密码').count() === 0 && !(await page.evaluate(() => window.__draftInvalid())))

    await mount({
        ...legacy,
        config: {
            vectorMode: 'CUSTOM',
            vectorType: 'PGVECTOR',
            vectorUrl: 'postgresql://db.example.test/knowledge',
            vectorCredentialRef: secureRef
        }
    })
    await page.locator('.knowledge-advanced > summary').click()
    check('saved PostgreSQL reference does not require re-entering username or password', await page.getByLabel('数据库用户名').count() === 0 && await page.getByLabel('数据库密码').count() === 0 && await page.getByRole('button', {name: '保存配置'}).isEnabled())

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('PostgreSQL空密码')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('PGVECTOR')
    await page.getByLabel('向量服务 URL').fill('postgresql://db.example.test/knowledge')
    await page.getByLabel('数据库用户名').fill('fixture-user')
    check('PostgreSQL credential can be saved with a blank password', await page.getByRole('button', {name: '保存数据库凭证'}).isEnabled())
    await page.getByRole('button', {name: '保存数据库凭证'}).click()
    await page.waitForFunction(() => window.__apiCalls.length === 1)
    check('blank PostgreSQL password is serialized as an empty JSON string', (await page.evaluate(() => window.__apiCalls[0].data.value)) === JSON.stringify({
        username: 'fixture-user',
        password: ''
    }))

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('PostgreSQL凭证保存中')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('PGVECTOR')
    await page.getByLabel('向量服务 URL').fill('postgresql://db.example.test/knowledge')
    await page.getByLabel('数据库用户名').fill('fixture-user')
    await page.getByLabel('数据库密码').fill('busy-secret')
    await page.evaluate(() => {
        window.__apiDelay = true
    })
    await page.getByRole('button', {name: '保存数据库凭证'}).click()
    await page.waitForFunction(() => typeof window.__resolveApi === 'function')
    check('PostgreSQL credential request marks draft busy and disables credential fields', await page.evaluate(() => window.__draftBusy()) && await page.getByLabel('数据库用户名').isDisabled() && await page.getByLabel('数据库密码').isDisabled() && await page.getByLabel('向量服务 URL').isDisabled())
    await page.evaluate(() => window.__resolveApi())
    await page.waitForFunction(() => document.querySelector('[aria-label="数据库用户名"]') === null)

    await mount({
        ...legacy,
        config: {
            vectorMode: 'CUSTOM',
            vectorType: 'PGVECTOR',
            vectorUrl: 'postgresql://db.example.test/knowledge',
            vectorCredentialRef: secureRef
        }
    }, {readonly: true})
    await page.locator('.knowledge-advanced > summary').click()
    check('readonly PostgreSQL connection disables type and URL and hides save action', await page.getByLabel('向量服务类型').isDisabled() && await page.getByLabel('向量服务 URL').isDisabled() && await page.getByRole('button', {name: '保存配置'}).count() === 0)

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('校验连接')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    check('custom mode requires a vector type and URL', await page.getByRole('button', {name: '创建知识库'}).isDisabled())
    await page.getByLabel('向量服务类型').selectOption('QDRANT')
    for (const url of ['ftp://qdrant.example.test', 'https://user:pass@qdrant.example.test', 'https://@qdrant.example.test', 'https://qdrant.example.test/path?key=secret', 'https://qdrant.example.test/?', 'https://qdrant.example.test/#fragment', 'https://qdrant.example.test/#', 'not a URL']) {
        await page.getByLabel('向量服务 URL').fill(url)
        check(`invalid URL rejected: ${url}`, await page.getByRole('button', {name: '创建知识库'}).isDisabled())
    }
    await page.getByLabel('向量服务 URL').fill('https://qdrant.example.test')
    await page.getByLabel('向量服务密钥').fill('fixture-secret')
    await page.getByRole('button', {name: '保存密钥'}).click()
    await page.waitForFunction(() => window.__apiCalls.length === 1)
    const apiCall = await page.evaluate(() => window.__apiCalls[0])
    calls.push(apiCall)
    check('secret is posted with current vector type and endpoint only to dedicated endpoint', apiCall.path === '/knowledge-vector-credentials' && apiCall.method === 'POST' && apiCall.data.value === 'fixture-secret' && apiCall.data.vectorType === 'QDRANT' && apiCall.data.vectorUrl === 'https://qdrant.example.test' && !Object.hasOwn(apiCall.data, 'name') && apiCall.data.resourceId === undefined)
    check('successful credential save clears secret and stores only generated reference', await page.getByLabel('向量服务密钥').inputValue() === '' && await page.getByLabel('向量服务凭证引用').inputValue() === 'DB:knowledge.vector.aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.123e4567-e89b-42d3-a456-426614174000')
    const visibleText = await page.locator('.knowledge-editor').innerText()
    check('secret is not echoed into editor content', !visibleText.includes('fixture-secret'))
    await page.getByRole('button', {name: '创建知识库'}).click()
    const savedCustom = await page.evaluate(() => window.__saved[0].config)
    check('saved config contains reference but never credential plaintext', savedCustom.vectorCredentialRef === 'DB:knowledge.vector.aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.123e4567-e89b-42d3-a456-426614174000' && JSON.stringify(savedCustom).includes('fixture-secret') === false)

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('密钥失败')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('QDRANT')
    await page.getByLabel('向量服务 URL').fill('https://qdrant.example.test')
    await page.getByLabel('向量服务密钥').fill('retry-secret')
    check('unsaved credential marks the editor draft invalid for close protection', await page.evaluate(() => window.__draftInvalid()))
    await page.evaluate(() => {
        window.__apiFailure = true
    })
    await page.getByRole('button', {name: '保存密钥'}).click()
    check('failed credential save retains secret only in password field and blocks config save', await page.getByLabel('向量服务密钥').inputValue() === 'retry-secret' && await page.getByRole('button', {name: '创建知识库'}).isDisabled())
    check('failed credential secret is not echoed into error UI', !(await page.locator('.knowledge-editor').innerText()).includes('retry-secret'))
    await page.getByLabel('向量服务模式').selectOption('DEFAULT')
    check('switching to DEFAULT clears unsaved secret and hides custom values', await page.getByLabel('向量服务密钥').count() === 0 && await page.getByLabel('向量服务 URL').count() === 0)
    check('clearing an unsaved secret removes the close-protection blocker', !(await page.evaluate(() => window.__draftInvalid())))
    check('secret is absent from browser persistent storage', !(await page.evaluate(() => JSON.stringify({
        local: localStorage,
        session: sessionStorage
    }).includes('retry-secret'))))
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    check('switching back to CUSTOM restores prior type and URL but not plaintext secret', await page.getByLabel('向量服务类型').inputValue() === 'QDRANT' && await page.getByLabel('向量服务 URL').inputValue() === 'https://qdrant.example.test' && await page.getByLabel('向量服务密钥').inputValue() === '')
    await page.getByLabel('向量服务模式').selectOption('DEFAULT')
    await page.getByRole('button', {name: '创建知识库'}).click()
    const defaultAfterSecret = await page.evaluate(() => window.__saved[0].config)
    check('switch to DEFAULT never submits unsaved secret', defaultAfterSecret.vectorMode === 'DEFAULT' && !JSON.stringify(defaultAfterSecret).includes('retry-secret'))

    await mount({...legacy, config: {vectorMode: 'CUSTOM', vectorUrl: 'https://qdrant.example.test'}})
    await page.getByLabel('知识库名称').fill('类型缺省旧库')
    await page.locator('.knowledge-advanced > summary').click()
    check('custom mode displays QDRANT for missing vectorType', await page.getByLabel('向量服务类型').inputValue() === 'QDRANT')
    await page.getByRole('button', {name: '保存配置'}).click()
    const missingTypeSave = await page.evaluate(() => window.__saved[0].config)
    check('untouched missing vectorType remains absent on save', !Object.hasOwn(missingTypeSave, 'vectorType'))

    await mount({
        ...legacy,
        config: {
            vectorMode: 'CUSTOM',
            vectorType: 'QDRANT',
            vectorUrl: 'https://qdrant.example.test',
            vectorCredentialRef: secureRef
        }
    })
    await page.getByLabel('知识库名称').fill('连接变更')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务 URL').fill('https://other-qdrant.example.test')
    check('changing endpoint clears the previously bound key and prompts for re-save', await page.getByLabel('向量服务凭证引用').count() === 0 && await page.getByText(/旧密钥引用已清除/).isVisible())
    await page.getByRole('button', {name: '保存配置'}).click()
    check('changed endpoint cannot save with the prior credential reference', (await page.evaluate(() => window.__saved[0].config.vectorCredentialRef)) === '')

    await mount({
        ...legacy,
        config: {
            vectorMode: 'CUSTOM',
            vectorType: 'QDRANT',
            vectorUrl: 'https://qdrant.example.test',
            vectorCredentialRef: secureRef
        }
    })
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByRole('button', {name: '清除已保存密钥引用'}).click()
    check('saved credential reference can be explicitly cleared', await page.getByLabel('向量服务凭证引用').count() === 0 && await page.getByText(/已清除密钥引用/).isVisible())

    await mount({
        ...legacy,
        config: {
            vectorMode: 'CUSTOM',
            vectorType: 'QDRANT',
            vectorUrl: 'https://qdrant.example.test',
            vectorCredentialRef: ''
        }
    })
    await page.getByLabel('知识库名称').fill('现有知识库')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务密钥').fill('existing-resource-secret')
    await page.evaluate(() => {
        window.__apiDelay = true
    })
    await page.getByRole('button', {name: '保存密钥'}).click()
    await page.waitForFunction(() => typeof window.__resolveApi === 'function')
    check('credential request marks the editor as busy until its response', await page.evaluate(() => window.__draftBusy()))
    await page.evaluate(() => window.__resolveApi())
    await page.waitForFunction(() => document.querySelector('[aria-label="向量服务密钥"]').value === '')
    check('credential request releases the busy guard after completion', !(await page.evaluate(() => window.__draftBusy())))
    await page.waitForFunction(() => window.__apiCalls.length === 1)
    const editApiCall = await page.evaluate(() => window.__apiCalls[0])
    calls.push(editApiCall)
    check('existing resource credential request carries its resourceId', editApiCall.path === '/knowledge-vector-credentials' && editApiCall.data.resourceId === 'kb-1')
    check('browser console never prints credential plaintext', consoleMessages.every(message => !message.includes('existing-resource-secret')))

    await mount(legacy)
    await page.getByLabel('知识库名称').fill('知识库')
    await page.locator('.knowledge-advanced > summary').click()
    check('legacy absent mode displays DEFAULT without breaking editor', await page.getByLabel('向量服务模式').inputValue() === 'DEFAULT')
    await page.getByLabel('知识库描述').fill('仅改描述')
    await page.getByRole('button', {name: '保存配置'}).click()
    const oldSaved = await page.evaluate(() => window.__saved[0].config)
    check('legacy absent mode is not backfilled and legacy qdrant credential stays untouched', !Object.hasOwn(oldSaved, 'vectorMode') && oldSaved.qdrantCredentialRef === 'DB:legacy')
    check('legacy qdrant URL remains stripped at established boundary', !Object.hasOwn(oldSaved, 'qdrantUrl'))
    for (const mode of [null, '  ']) {
        await mount({...legacy, config: {vectorMode: mode}})
        await page.getByLabel('知识库名称').fill('知识库')
        await page.locator('.knowledge-advanced > summary').click()
        check(`legacy ${String(mode)} vectorMode displays DEFAULT`, await page.getByLabel('向量服务模式').inputValue() === 'DEFAULT')
        await page.getByLabel('知识库描述').fill('修改描述')
        await page.getByRole('button', {name: '保存配置'}).click()
        const config = await page.evaluate(() => window.__saved[0].config)
        check(`legacy ${String(mode)} vectorMode is preserved without backfill`, config.vectorMode === mode)
    }

    for (const mode of [42, 'OTHER']) {
        await mount({...legacy, config: {vectorMode: mode}})
        const state = await page.evaluate(() => ({
            error: document.querySelector('[role="alert"]')?.textContent,
            disabled: document.querySelector('.knowledge-editor-actions .primary')?.disabled
        }))
        check(`invalid vectorMode ${String(mode)} blocks save with error`, !!state.error && state.disabled)
    }
    for (const type of [42, 'OTHER']) {
        await mount({
            ...legacy,
            config: {vectorMode: 'CUSTOM', vectorType: type, vectorUrl: 'https://qdrant.example.test'}
        })
        const state = await page.evaluate(() => ({
            error: document.querySelector('[role="alert"]')?.textContent,
            disabled: document.querySelector('.knowledge-editor-actions .primary')?.disabled
        }))
        check(`invalid vectorType ${String(type)} blocks save with error`, !!state.error && state.disabled)
    }
    await mount({...legacy, config: {vectorMode: 'DEFAULT', vectorType: 42}})
    const illegalDefaultType = await page.evaluate(() => ({
        error: document.querySelector('[role="alert"]')?.textContent,
        disabled: document.querySelector('.knowledge-editor-actions .primary')?.disabled
    }))
    check('non-string vectorType is rejected even when mode is DEFAULT', !!illegalDefaultType.error && illegalDefaultType.disabled)
    await mount({...legacy, config: {vectorMode: 'DEFAULT', vectorType: null}})
    await page.getByLabel('知识库名称').fill('知识库')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('知识库描述').fill('保留空类型')
    await page.getByRole('button', {name: '保存配置'}).click()
    check('null vectorType remains untouched in DEFAULT mode', (await page.evaluate(() => window.__saved[0].config.vectorType)) === null)
    for (const [name, config] of [
        ['invalid default URL', {vectorMode: 'DEFAULT', vectorUrl: 'https://user:pass@qdrant.example.test'}],
        ['invalid default credential reference', {vectorMode: 'DEFAULT', vectorCredentialRef: 'legacy-name'}],
    ]) {
        await mount({...legacy, config})
        const state = await page.evaluate(() => ({
            error: document.querySelector('[role="alert"]')?.textContent,
            disabled: document.querySelector('.knowledge-editor-actions .primary')?.disabled
        }))
        check(`${name} blocks saving`, !!state.error && state.disabled)
    }

    await mount({...legacy, config: {vectorMode: 'DEFAULT'}})
    await page.locator('.knowledge-advanced > summary').click()
    await page.locator('.knowledge-extra > summary').last().click()
    const jsonEditor = page.getByLabel('知识库完整配置')
    await jsonEditor.fill('{"vectorMode":"CUSTOM","vectorType":"MILVUS","vectorUrl":"https://milvus.example.test","apiKey":"plaintext"}')
    check('advanced JSON injection of apiKey blocks saving', await page.getByRole('button', {name: '保存配置'}).isDisabled())
    await jsonEditor.fill('{"vectorMode":"CUSTOM","vectorType":"MILVUS","vectorUrl":"https://milvus.example.test","secret":"plaintext"}')
    check('advanced JSON injection of secret blocks saving', await page.getByRole('button', {name: '保存配置'}).isDisabled())
    await jsonEditor.fill('{"vectorMode":"DEFAULT","vectorCredentialRef":"DB:storage.s3.secret"}')
    check('advanced JSON injection of platform storage credential is rejected', await page.getByRole('button', {name: '保存配置'}).isDisabled())
    for (const [label, config] of [
        ['vectorApiKey', {vectorMode: 'DEFAULT', vectorApiKey: 'credential'}],
        ['api_key', {nested: [{api_key: 'credential'}]}],
        ['token', {nested: [{token: 'credential'}]}],
        ['password', {password: 'credential'}],
        ['authorization', {authorization: 'credential'}],
        ['cookie', {cookie: 'credential'}],
    ]) {
        await jsonEditor.fill(JSON.stringify(config))
        const saveDisabled = await page.getByRole('button', {name: '保存配置'}).isDisabled()
        await page.locator('.knowledge-editor').evaluate(form => form.dispatchEvent(new Event('submit', {
            bubbles: true,
            cancelable: true
        })))
        check(`advanced JSON credential field ${label} blocks save emission`, saveDisabled && await page.evaluate(() => window.__saved.length === 0))
    }
    await jsonEditor.fill('{"vectorMode":"DEFAULT","apiKey":null,"api_key":"","secret":null,"token":""}')
    check('null and blank credential fields are permitted', await page.getByRole('button', {name: '保存配置'}).isEnabled())
    await jsonEditor.fill('{"vectorMode":"CUSTOM","vectorType":"MILVUS","vectorUrl":"https://milvus.example.test"}')
    await page.getByRole('button', {name: '保存配置'}).click()
    check('advanced JSON updates validated vector fields', await page.evaluate(() => window.__saved[0].config.vectorMode) === 'CUSTOM')

    await mount({
        ...legacy,
        config: {
            vectorMode: 'CUSTOM',
            vectorType: 'QDRANT',
            vectorUrl: 'http://qdrant.example.test',
            vectorCredentialRef: 'DB:knowledge.vector.old'
        }
    }, {readonly: true})
    await page.locator('.knowledge-advanced > summary').click()
    check('readonly mode disables vector form and hides save action', await page.getByLabel('向量服务模式').isDisabled() && await page.getByRole('button', {name: '保存配置'}).count() === 0)
    await mount(undefined, {saving: true})
    await page.locator('.knowledge-advanced > summary').click()
    check('saving mode disables vector form and save action', await page.getByLabel('向量服务模式').isDisabled() && await page.locator('.knowledge-editor-actions .primary').isDisabled())

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('密钥保存期间锁定')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('QDRANT')
    await page.getByLabel('向量服务 URL').fill('https://qdrant.example.test')
    await page.getByLabel('向量服务密钥').fill('locked-request-secret')
    await page.evaluate(() => {
        window.__apiDelay = true
    })
    await page.getByRole('button', {name: '保存密钥'}).click()
    await page.waitForFunction(() => typeof window.__resolveApi === 'function')
    check('pending credential request disables endpoint, mode, clear, JSON and cancel controls', await page.getByLabel('向量服务模式').isDisabled() && await page.getByLabel('向量服务类型').isDisabled() && await page.getByLabel('向量服务 URL').isDisabled() && await page.getByLabel('知识库完整配置').isDisabled() && await page.getByRole('button', {name: '取消'}).isDisabled())
    await page.evaluate(() => window.__resolveApi())
    await page.waitForFunction(() => !document.querySelector('[aria-label="向量服务密钥"]').value)
    check('endpoint is enabled again after credential response completes', await page.getByLabel('向量服务 URL').isEnabled())

    await mount(undefined)
    await page.getByLabel('知识库名称').fill('JSON切回默认')
    await page.locator('.knowledge-advanced > summary').click()
    await page.getByLabel('向量服务模式').selectOption('CUSTOM')
    await page.getByLabel('向量服务类型').selectOption('QDRANT')
    await page.getByLabel('向量服务 URL').fill('https://qdrant.example.test')
    await page.getByLabel('向量服务密钥').fill('json-default-secret')
    await page.locator('.knowledge-extra > summary').last().click()
    await page.getByLabel('知识库完整配置').fill('{"vectorMode":"DEFAULT","vectorType":"QDRANT","vectorUrl":"https://qdrant.example.test"}')
    check('advanced JSON switching to DEFAULT clears unsaved secret', await page.getByLabel('向量服务密钥').count() === 0)
    await page.getByRole('button', {name: '创建知识库'}).click()
    check('JSON default save event contains no pending secret', !JSON.stringify(await page.evaluate(() => window.__saved[0].config)).includes('json-default-secret'))

    await mount({
        ...legacy,
        config: {vectorMode: ' CUSTOM ', vectorType: ' QDRANT ', vectorUrl: ' https://qdrant.example.test '}
    })
    await page.getByLabel('知识库名称').fill('保留空白形态')
    await page.locator('.knowledge-advanced > summary').click()
    check('padded mode and type validate using trimmed values', await page.getByLabel('向量服务模式').inputValue() === 'CUSTOM' && await page.getByLabel('向量服务类型').inputValue() === 'QDRANT' && await page.getByRole('button', {name: '保存配置'}).isEnabled())
    await page.getByRole('button', {name: '保存配置'}).click()
    const paddedConfig = await page.evaluate(() => window.__saved[0].config)
    check('untouched padded vector settings keep their persisted shapes', paddedConfig.vectorMode === ' CUSTOM ' && paddedConfig.vectorType === ' QDRANT ' && paddedConfig.vectorUrl === ' https://qdrant.example.test ')

    check('fixture browser has no runtime errors', errors.length === 0)
    check('secret is absent from browser console output', consoleMessages.every(message => !message.includes('fixture-secret') && !message.includes('retry-secret')))
    check('only dedicated vector credential API is called', calls.every(call => call.path === '/knowledge-vector-credentials'))
    fs.writeFileSync(path.join(output, 'interaction.log'), `${checks.map(name => `PASS ${name}`).join('\n')}\nKNOWLEDGE_VECTOR_INTERACTION_PASSED checks=${checks.length}\n`)
    console.log(`KNOWLEDGE_VECTOR_INTERACTION_PASSED checks=${checks.length}`)
} catch (error) {
    fs.writeFileSync(path.join(output, 'interaction.log'), `${checks.map(name => `PASS ${name}`).join('\n')}\nFAIL ${error.stack || error.message}\n`)
    console.error(error.stack || error.message)
    process.exitCode = 1
} finally {
    await browser?.close()
    await server?.close()
}
