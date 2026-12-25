// 使用真实工作台和合成 API 验证历史轨迹刷新，所有业务请求都限定在探针自己的回环地址。
import assert from 'node:assert/strict'
import {createRequire} from 'node:module'
import {join} from 'node:path'
import {homedir, tmpdir} from 'node:os'
import {mkdtemp} from 'node:fs/promises'
import {fileURLToPath} from 'node:url'

const web = fileURLToPath(new URL('../../../web/', import.meta.url))
const require = createRequire(join(web, 'package.json'))
const {createServer} = require('vite')
const vue = require('@vitejs/plugin-vue').default
const {chromium} = require(process.env.PLAYWRIGHT_MODULE || join(homedir(), '.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright'))
const evidence = await mkdtemp(join(tmpdir(), 'newplatform-history-trace-browser.'))
const server = await createServer({
    root: web, configFile: false, plugins: [vue()], cacheDir: join(evidence, 'vite-cache'),
    server: {host: '127.0.0.1', port: 0, hmr: false}
})
const session = {id: 'test-session', resourceId: 'test-model', title: '合成会话'}
const webModel = {
    id: 'test-model',
    type: 'MODEL',
    name: '合成对话模型',
    status: 'PUBLISHED',
    publishedVersion: 1,
    actions: ['USE'],
    capabilities: ['CHAT']
}
const agent = {...webModel, id: 'test-agent', type: 'AGENT', name: '合成专属智能体', invocation: {inputSchema: {}}}
const standardSession = {...session, id: 'test-standard-session', resourceId: agent.id}
const otherSession = {...session, id: 'test-other-session', title: '第二条合成会话'}
const started = '2026-11-24T11:07:56Z', finished = '2026-11-24T11:07:59Z'
const run = (id, scope = session, mode = 'ASSISTED_CREATION') => ({
    id, sessionId: scope.id, resourceId: scope.resourceId, status: 'COMPLETED', executionMode: mode,
    clientRequestId: id + '-request', createdAt: started, startedAt: started, finishedAt: finished,
    result: {text: id + ' 回答'},
})
const earlier = run('earlier-run'), latest = run('latest-run')
const standard = run('standard-run', standardSession, 'STANDARD'), other = run('other-run', otherSession)
const byId = new Map([earlier, latest, standard, other].map(item => [item.id, item]))
const sessionRuns = new Map([[session.id, [earlier, latest]], [standardSession.id, [standard]], [otherSession.id, [other]]])
const sessionRows = [session, standardSession, otherSession]
const messageRows = runs => runs.flatMap(item => [
    {id: item.id + '-question', runId: item.id, role: 'user', content: item.id + ' 问题', run: item},
    {id: item.id + '-answer', runId: item.id, role: 'assistant', content: item.result.text, run: item},
])
const pageResult = items => ({items, page: 1, pageSize: 20, total: items.length, totalPages: items.length ? 1 : 0})

function responseEvents(item, isAgUi, after) {
    const routeRows = [
        ['run.accepted', {status: 'QUEUED', executionMode: item.executionMode}],
        ['run.started', {status: 'RUNNING'}],
        ['reasoning.delta', {
            agentId: item.resourceId,
            messageId: 'think',
            blockId: 'reason',
            delta: item.id + ' 思考前半段，'
        }],
        ['reasoning.delta', {agentId: item.resourceId, messageId: 'think', blockId: 'reason', delta: '思考后半段。'}],
        ['reasoning.completed', {agentId: item.resourceId, messageId: 'think', blockId: 'reason'}],
        ['tool.started', {
            agentId: item.resourceId,
            callId: 'tool-id',
            name: 'lookup',
            displayName: item.id + ' 工具',
            startedAt: started
        }],
        ['tool.arguments', {
            agentId: item.resourceId,
            callId: 'tool-id',
            name: 'lookup',
            displayName: item.id + ' 工具',
            arguments: {query: 'fixture'}
        }],
        ['tool.completed', {
            agentId: item.resourceId,
            callId: 'tool-id',
            name: 'lookup',
            displayName: item.id + ' 工具',
            state: 'SUCCESS',
            durationMs: 1000,
            result: {ok: true}
        }],
        ['run.completed', {status: 'COMPLETED', result: item.result}],
    ]
    return routeRows.map(([type, payload], index) => {
        const sequence = index + 1, timestamp = new Date(Date.parse(started) + sequence * 50)
        if (sequence <= after) return ''
        let data = {
            type,
            eventId: item.id + ':' + sequence,
            sequence,
            runId: item.id,
            sessionId: item.sessionId,
            timestamp: timestamp.toISOString(),
            payload
        }
        if (isAgUi) {
            const metadata = {
                sourceType: type,
                sequence,
                businessRunId: item.id,
                sessionId: item.sessionId,
                resourceId: item.resourceId
            }
            if (type === 'run.accepted') data = {
                type: 'RUN_STARTED',
                protocolVersion: '1.0',
                threadId: item.sessionId,
                runId: item.clientRequestId
            }
            else if (type === 'run.completed') data = {
                type: 'RUN_FINISHED',
                outcome: {type: 'success'},
                threadId: item.sessionId,
                runId: item.clientRequestId,
                result: item.result
            }
            else data = {type: 'CUSTOM', name: 'platform.' + type, value: payload}
            Object.assign(data, {metadata, timestamp: timestamp.getTime()})
        }
        return 'id: ' + sequence + '\nevent: ' + data.type + '\ndata: ' + JSON.stringify(data) + '\n\n'
    }).join('')
}

await server.listen()
const address = 'http://127.0.0.1:' + server.httpServer.address().port
const browser = await chromium.launch({
    executablePath: process.env.CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    headless: true
})
const replay = [], errors = []
let failLatest = false, gateReply
try {
    const context = await browser.newContext({viewport: {width: 1440, height: 960}, reducedMotion: 'reduce'})
    const page = await context.newPage()
    page.setDefaultTimeout(6500)
    page.on('pageerror', error => errors.push(error.message))
    await context.route('**/api/**', async route => {
        const request = route.request(), url = new URL(request.url()), path = url.pathname
        if (url.origin !== address || request.method() !== 'GET') {
            errors.push(request.method() + ' unexpected request ' + path);
            return route.abort()
        }
        if (path === '/api/auth/me') return route.fulfill({
            json: {
                userId: 'fixture-user',
                displayName: '合成管理员',
                roles: [],
                orgIds: [],
                capabilities: [],
                platformAdmin: true
            }
        })
        if (path === '/api/navigation') return route.fulfill({json: {catalog: [], menuIds: []}})
        if (path === '/api/resources') return route.fulfill({json: pageResult([webModel])})
        if (path === '/api/resources/test-agent') return route.fulfill({json: agent})
        if (path === '/api/sessions') return route.fulfill({json: pageResult(sessionRows)})
        for (const row of sessionRows) {
            const sessionPath = '/api/sessions/' + row.id
            if (path === sessionPath) return route.fulfill({json: row})
            if (path === sessionPath + '/messages') return route.fulfill({json: messageRows(sessionRuns.get(row.id))})
        }
        if (path === '/api/runs') return route.fulfill({json: pageResult(sessionRuns.get(url.searchParams.get('sessionId'))?.slice(-1) || [])})
        const match = /^\/api\/(ag-ui\/)?runs\/([^/]+)(\/events)?$/.exec(path)
        if (!match) {
            errors.push('unexpected request ' + path);
            return route.fulfill({status: 404, json: {message: '未知合成路径'}})
        }
        const item = byId.get(match[2])
        if (!item) {
            errors.push('unexpected run ' + match[2]);
            return route.fulfill({status: 404, json: {message: '未知合成运行'}})
        }
        if (!match[3]) return route.fulfill({json: item})
        replay.push({id: item.id, isAgUi: !!match[1], after: url.searchParams.get('after')})
        if (item.id === latest.id && gateReply) await gateReply
        if (item.id === latest.id && failLatest) return route.fulfill({
            status: 503,
            json: {message: '合成轨迹服务暂时不可用'}
        })
        return route.fulfill({
            contentType: 'text/event-stream',
            body: responseEvents(item, !!match[1], Number(url.searchParams.get('after')))
        })
    })
    const topTrace = page.getByRole('navigation', {name: '对话视图'}).getByRole('button', {name: '轨迹', exact: true})
    const answer = item => page.locator('article.assistant[data-run-id="' + item.id + '"]')
    const assertInline = async item => {
        await answer(item).locator('.reasoning-text').waitFor()
        assert.equal(await answer(item).locator('.reasoning-text').innerText(), item.id + ' 思考前半段，思考后半段。')
        assert.equal(await answer(item).locator('.tool-call').count(), 1)
        assert.match(await answer(item).locator('.tool-call summary').innerText(), new RegExp(item.id + ' 工具'))
    }
    const currentTrace = async item => {
        await page.getByRole('button', {name: '工具：' + item.id + ' 工具'}).waitFor()
        await page.locator('.trace-event').filter({hasText: '模型思考'}).click()
        assert.match(await page.locator('.trace-detail').innerText(), new RegExp(item.id + ' 思考前半段，思考后半段。'))
        assert.equal(await page.getByRole('button', {name: '工具：' + item.id + ' 工具'}).count(), 1)
    }
    await page.goto(address + '/workbench?session=' + session.id)
    await answer(latest).getByText(latest.result.text).waitFor()
    try {
        await assertInline(latest)
    } catch (error) {
        throw new Error('刷新恢复历史后未自动读取当前回答的思考和工具。读取的运行：' + JSON.stringify(replay), {cause: error})
    }
    assert.deepEqual(replay.map(item => item.id), [latest.id])
    assert.equal(await answer(earlier).locator('.reasoning-text').count(), 0)
    await answer(earlier).getByRole('button', {name: '轨迹', exact: true}).click()
    await currentTrace(earlier)
    assert.equal(new URL(page.url()).searchParams.get('trace'), earlier.id)
    await page.reload()
    await currentTrace(earlier)
    assert.equal(await topTrace.getAttribute('aria-pressed'), 'true')
    assert.deepEqual(replay.map(item => item.id), [latest.id, earlier.id, earlier.id])
    assert.ok(replay.every(item => item.isAgUi && item.after === '0'))
    await page.getByRole('navigation', {name: '对话视图'}).getByRole('button', {name: '对话', exact: true}).click()
    await assertInline(earlier)
    assert.equal(new URL(page.url()).searchParams.has('trace'), false)
    await page.setViewportSize({width: 390, height: 844})
    failLatest = true
    let release
    gateReply = new Promise(resolve => {
        release = resolve
    })
    await page.reload()
    const loading = answer(latest).getByRole('button', {name: '加载统计…', exact: true})
    await loading.waitFor()
    assert.equal(await loading.isDisabled(), true)
    release()
    await answer(latest).getByRole('button', {name: '重试统计', exact: true}).waitFor()
    failLatest = false
    gateReply = undefined
    await answer(latest).getByRole('button', {name: '重试统计', exact: true}).click()
    await assertInline(latest)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), 390)
    await page.goto(address + '/workbench?run=' + earlier.id)
    await assertInline(earlier)
    assert.equal(replay.at(-1).id, earlier.id)
    await page.goto(address + '/workbench?session=' + session.id + '&trace=' + standard.id)
    await assertInline(latest)
    assert.equal(await topTrace.getAttribute('aria-pressed'), 'false')
    assert.equal(replay.some(item => item.id === standard.id), false)
    await page.goto(address + '/agents/test-agent/chat?session=' + standardSession.id)
    await assertInline(standard)
    assert.deepEqual(replay.at(-1), {id: standard.id, isAgUi: false, after: '0'})
    await page.screenshot({path: join(evidence, 'history-trace-390.png')})

    latest.status = 'RUNNING'
    const activeRequestsStart = replay.length
    const isLatestEvents = request => new URL(request.url()).pathname === '/api/ag-ui/runs/' + latest.id + '/events'
    const liveRequest = page.waitForRequest(isLatestEvents)
    await page.goto(address + '/workbench?session=' + session.id + '&trace=' + earlier.id)
    await liveRequest
    await currentTrace(earlier)
    assert.deepEqual(replay.slice(activeRequestsStart).map(item => item.id).sort(), [earlier.id, latest.id].sort())
    latest.status = 'COMPLETED'

    await page.setViewportSize({width: 1440, height: 960})
    gateReply = new Promise(resolve => {
        release = resolve
    })
    const slowRequest = page.waitForRequest(isLatestEvents)
    await page.goto(address + '/workbench?session=' + session.id)
    await slowRequest
    const interrupted = page.waitForEvent('requestfailed', isLatestEvents)
    await page.getByRole('button', {name: otherSession.title, exact: true}).click()
    await assertInline(other)
    await interrupted
    release()
    gateReply = undefined
    assert.equal(await answer(latest).count(), 0)
    assert.deepEqual(errors, [])
    console.log('WORKBENCH_TRACE_BROWSER_PASSED history=latest+older refresh=trace direct=run isolation=session retry=390px mode=AGUI+STANDARD active=observed stale=aborted')
} finally {
    await browser.close()
    await server.close()
}
