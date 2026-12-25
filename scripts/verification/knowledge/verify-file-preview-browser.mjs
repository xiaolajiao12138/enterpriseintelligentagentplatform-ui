// 真实FilesView/ArtifactFiles与后端探针产生的HTML及响应头；仅启动自身回环夹具。
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import {homedir} from 'node:os'
import {createRequire} from 'node:module'
import {fileURLToPath, pathToFileURL} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = path.resolve(root, process.env.FILE_PREVIEW_EVIDENCE_DIR || 'evidence/html-watermark-20261201')
const html = await fs.readFile(path.join(output, 'preview.html'))
const downloadedHtml = await fs.readFile(path.join(output, 'download.html'))
const headers = JSON.parse(await fs.readFile(path.join(output, 'preview-headers.json'), 'utf8'))
const require = createRequire(path.join(root, 'web/package.json'))
const {createServer} = require('vite'), vue = require('@vitejs/plugin-vue').default
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || path.join(homedir(), '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright'))
const file = {id: 'html', name: '合成项目资金报表.html', mimeType: 'text/html; charset=UTF-8', size: html.length,
    createdAt: '2026-12-01T00:00:00Z', category: 'ARTIFACT', referenceKinds: ['ARTIFACT'], lifecycle: 'ACTIVE'}
const checks = [], networkEscapes = [], errors = []
let server, browser, denied = false
const pass = label => { checks.push(label); console.log(`PASS ${label}`) }

async function rendered(page, embedded) {
    const frame = embedded ? await page.locator('iframe.file-preview').elementHandle().then(handle => handle.contentFrame()) : page.mainFrame()
    await frame.waitForFunction(() => window.previewChecks?.networkBlocked === true)
    assert.equal(await frame.locator('h1').textContent(), '合成项目资金报表')
    assert.equal(await frame.locator('h1').evaluate(element => getComputedStyle(element).color), 'rgb(24, 74, 122)')
    pass(`${embedded ? '弹窗' : '新窗口'}中文、内嵌CSS及脚本渲染`)
    await frame.getByRole('button', {name: '查看合同'}).click()
    assert.equal(await frame.locator('#detail').isVisible(), true)
    pass('页内按钮切换合成合同明细')
    assert.equal(await frame.evaluate(() => previewChecks.cookieBlocked), true)
    if (embedded) {
        assert.equal(await frame.evaluate(() => previewChecks.parentBlocked), true)
        assert.equal(await page.locator('iframe.file-preview').getAttribute('sandbox'), 'allow-scripts')
        pass('预览源隔离且无法读取父页面')
    }
    pass('预览不能读取Cookie或发起fetch请求')
    assert.equal(await frame.locator('img').evaluate(image => image.complete && image.naturalWidth === 1), true)
    pass('内嵌data图片显示')
    const watermark = frame.locator('#newplatform-html-watermark')
    assert.equal(await watermark.locator('span').count(), 64)
    assert.match(await watermark.locator('span').first().textContent(), /^合成用户<&>  \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/)
    assert.equal(await watermark.getAttribute('aria-hidden'), 'true')
    assert.deepEqual(await watermark.evaluate(element => [getComputedStyle(element).position, getComputedStyle(element).pointerEvents]), ['fixed', 'none'])
    pass('姓名时间水印显示、屏幕阅读器忽略且不阻挡点击')
    const top = await watermark.evaluate(element => element.getBoundingClientRect().top)
    await frame.evaluate(() => { const spacer = document.createElement('div'); spacer.style.height = '1500px'; document.body.append(spacer); scrollTo(0, 600) })
    assert.equal(await watermark.evaluate(element => element.getBoundingClientRect().top), top)
    await frame.evaluate(() => scrollTo(0, 0))
    pass('滚动长报表时水印持续覆盖视口')
    return frame
}

try {
    server = await createServer({root: path.join(root, 'web'), configFile: false, appType: 'custom',
        cacheDir: path.join(output, 'vite-cache'), optimizeDeps: {noDiscovery: true, include: [], entries: []},
        server: {host: '127.0.0.1', port: 0}, plugins: [vue(), {
            name: 'file-preview-fixture',
            resolveId: id => id === '/virtual:file-preview.js' ? '\0file-preview-fixture' : null,
            load(id) {
                if (id !== '\0file-preview-fixture') return null
                return `import '/src/style.css';import '/src/enterprise-ui.css';
import {createApp,h} from 'vue';import {createRouter,createMemoryHistory,RouterView} from 'vue-router';
import FilesView from '/src/views/FilesView.vue';import ArtifactFiles from '/src/components/ArtifactFiles.vue';
import UiSelect from '/src/components/UiSelect.vue';import {state} from '/src/lib/state';
state.actor={userId:'owner',displayName:'合成用户',orgIds:[],roles:[],capabilities:[]};
const router=createRouter({history:createMemoryHistory(),routes:[{path:'/files',component:FilesView}]});
const app=createApp({render:()=>h('main',{style:'padding:16px'},[h(ArtifactFiles,{files:[${JSON.stringify(file)}]}),h(RouterView)])});
app.use(router);app.component('UiSelect',UiSelect);await router.push('/files');await router.isReady();app.mount('#app');`
            },
            configureServer(vite) {
                vite.middlewares.use((request, response, next) => {
                    const url = new URL(request.url, 'http://127.0.0.1')
                    if (url.pathname === '/__file_preview__') {
                        response.setHeader('Content-Type', 'text/html; charset=UTF-8')
                        return response.end('<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"></head><body><div id="app"></div><script type="module" src="/virtual:file-preview.js"></script></body></html>')
                    }
                    if (url.pathname === '/__preview_network_probe') {
                        networkEscapes.push(request.url); response.statusCode = 500; return response.end('不应访问')
                    }
                    if (url.pathname === '/api/files/html/preview') {
                        if (denied) {
                            response.statusCode = 403; response.setHeader('Content-Type', 'application/json')
                            return response.end(JSON.stringify({code: 'PERMISSION_DENIED', message: '合成权限拒绝'}))
                        }
                        for (const [key, values] of Object.entries(headers)) {
                            if (!['connection', 'transfer-encoding', 'date'].includes(key)) response.setHeader(key, values)
                        }
                        return response.end(html)
                    }
                    if (url.pathname === '/api/files/html/download') {
                        response.setHeader('Content-Type', 'text/html'); response.setHeader('Content-Disposition', 'attachment; filename=report.html')
                        return response.end(downloadedHtml)
                    }
                    if (url.pathname.startsWith('/api/')) {
                        assert.equal(request.method, 'GET', '夹具不接受业务写入')
                        response.setHeader('Content-Type', 'application/json; charset=UTF-8')
                        if (url.pathname === '/api/file-folders') return response.end('[]')
                        assert.equal(url.pathname, '/api/files', '只接受文件目录查询')
                        return response.end(JSON.stringify({items: [file], total: 1, page: 1, pageSize: 20, totalPages: 1}))
                    }
                    next()
                })
            }
        }]})
    await server.listen()
    const base = `http://127.0.0.1:${server.httpServer.address().port}`
    browser = await chromium.launch({channel: 'chrome', headless: true})
    const page = await browser.newPage({viewport: {width: 1440, height: 1000}})
    page.on('pageerror', error => errors.push(error.message))
    await page.goto(`${base}/__file_preview__`)
    await page.locator('.file-entry-actions').getByRole('button', {name: '预览', exact: true}).click()
    await rendered(page, true)
    await page.screenshot({path: path.join(output, 'desktop.png'), fullPage: true})
    await page.getByRole('button', {name: '关闭', exact: true}).click()
    const newPage = page.waitForEvent('popup')
    await page.locator('.answer-artifacts').getByRole('link', {name: '预览', exact: true}).click()
    const popup = await newPage
    await popup.waitForLoadState()
    await rendered(popup, false)
    assert.equal(await popup.evaluate(() => window.opener === null), true)
    pass('成果卡片在独立窗口预览且没有opener')
    await popup.close()
    const downloadEvent = page.waitForEvent('download')
    await page.locator('.answer-artifacts').getByRole('link', {name: '下载', exact: true}).click()
    const download = await downloadEvent
    const downloadedPath = path.join(output, 'downloaded-report.html')
    await download.saveAs(downloadedPath)
    assert.deepEqual(await fs.readFile(downloadedPath), downloadedHtml)
    const offline = await browser.newContext({javaScriptEnabled: false, viewport: {width: 1440, height: 1000}})
    const offlinePage = await offline.newPage()
    await offlinePage.goto(pathToFileURL(downloadedPath).href)
    assert.equal(await offlinePage.locator('#newplatform-html-watermark span').count(), 64)
    assert.equal(await offlinePage.locator('#newplatform-html-watermark').isVisible(), true)
    assert.match(await offlinePage.locator('#newplatform-html-watermark span').first().textContent(), /^合成用户<&>  /)
    assert.equal(await offlinePage.locator('h1').evaluate(element => getComputedStyle(element).color), 'rgb(24, 74, 122)')
    await offlinePage.screenshot({path: path.join(output, 'download-offline.png'), fullPage: true})
    await offline.close()
    pass('下载后的HTML离线且禁用脚本仍显示水印及原样式')
    await page.setViewportSize({width: 390, height: 844})
    await page.locator('.file-entry-actions').getByRole('button', {name: '预览', exact: true}).click()
    const narrowFrame = await rendered(page, true)
    assert.equal(await narrowFrame.locator('h1').evaluate(element => getComputedStyle(element).fontSize), '22px')
    assert.equal(await narrowFrame.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    pass('390px窄屏响应式样式生效且页面无横向溢出')
    await page.screenshot({path: path.join(output, 'narrow.png'), fullPage: true})
    await page.getByRole('button', {name: '关闭', exact: true}).click()
    denied = true
    await page.locator('.file-entry-actions').getByRole('button', {name: '预览', exact: true}).click()
    await page.frameLocator('iframe.file-preview').getByText('PERMISSION_DENIED', {exact: false}).waitFor()
    await page.getByRole('button', {name: '关闭', exact: true}).click()
    pass('权限拒绝响应仍可见且弹窗可关闭')
    assert.deepEqual(networkEscapes, [])
    assert.deepEqual(errors, [])
    pass('未向平台API发送报表脚本请求且无页面运行异常')
    await fs.writeFile(path.join(output, 'browser-result.json'), JSON.stringify({checks, networkEscapes, errors,
        scope: '真实Vue组件，回放后端实测响应；未连接生产、数据库、模型或真实业务接口'}, null, 2))
    console.log(`FILE_PREVIEW_BROWSER_CHECKS=${checks.length}`)
} finally {
    await browser?.close()
    await server?.close()
}
