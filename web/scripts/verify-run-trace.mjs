// 合成 AG-UI 与原生事件回归，不连接业务服务、数据库或模型。
import assert from 'node:assert/strict'
import {fileURLToPath} from 'node:url'
import {createServer} from 'vite'
import {projectTraceEvents} from '../src/lib/runTrace.ts'

const web = fileURLToPath(new URL('../', import.meta.url))
const server = await createServer({
    configFile: false, root: web, server: {middlewareMode: true},
    cacheDir: `${web}/node_modules/.cache/run-trace`, optimizeDeps: {noDiscovery: true, include: []}
})
let creationPlatformEvent, parseCreationEvent
try {
    ;({creationPlatformEvent} = await server.ssrLoadModule('/src/lib/resourceCreation/agent.ts'))
    ;({parseCreationEvent} = await server.ssrLoadModule('/src/lib/resourceCreation/protocol.ts'))
} finally {
    await server.close()
}

let checks = 0
const check = (name, verify) => {
    verify();
    checks++;
    console.log(`PASS ${name}`)
}
const timestamp = sequence => new Date(Date.UTC(2026, 10, 13, 1, 0, 0, sequence)).toISOString()
const event = (sequence, payload, type = 'message.delta', runId = 'run-fixture') => ({
    eventId: `${runId}:${sequence}`,
    runId,
    sessionId: 'session-fixture',
    sequence,
    timestamp: timestamp(sequence),
    type,
    payload,
})
const native = sequence => event(sequence, {
    agentId: 'agent-fixture',
    messageId: 'reply-fixture',
    blockId: 'text',
    delta: `片段${sequence}。`
})
const agUi = Array.from({length: 100}, (_, index) => creationPlatformEvent(parseCreationEvent({
    type: 'TEXT_MESSAGE_CONTENT',
    timestamp: Date.parse(timestamp(index + 1)),
    messageId: 'reply-fixture',
    delta: `片段${index + 1}。`,
    metadata: {
        businessRunId: 'run-fixture',
        sessionId: 'session-fixture',
        sequence: index + 1,
        resourceId: 'agent-fixture',
        sourceType: 'message.delta'
    },
})))

check('默认聊天的100段真实AG-UI适配结果合并为一项模型回答', () => {
    assert.equal(undefined, agUi[0].payload.blockId)
    const projected = projectTraceEvents(agUi)
    assert.equal(1, projected.length)
    assert.equal('message.merged', projected[0].type)
    assert.equal(100, projected[0].payload.deltaCount)
    assert.equal(agUi.map(item => item.payload.delta).join(''), projected[0].payload.delta)
    assert.equal(agUi[0].timestamp, projected[0].payload.firstTimestamp)
    assert.equal(agUi.at(-1).timestamp, projected[0].payload.lastTimestamp)
})
check('实时追加保持选中事件标识且历史回放结果一致', () => {
    for (const count of [1, 2, 50, 100]) {
        const live = projectTraceEvents(agUi.slice(0, count))
        assert.equal(1, live.length)
        assert.equal(agUi[0].eventId, live[0].eventId)
        assert.equal(count, live[0].payload.deltaCount)
        assert.deepEqual(live, projectTraceEvents(JSON.parse(JSON.stringify(agUi.slice(0, count)))))
    }
})
check('运行、Agent、消息和显式内容块相互隔离', () => {
    const variants = [
        agUi.slice(0, 2),
        agUi.slice(0, 2).map(item => ({...item, runId: 'other-run'})),
        agUi.slice(0, 2).map(item => ({...item, payload: {...item.payload, agentId: 'other-agent'}})),
        agUi.slice(0, 2).map(item => ({...item, payload: {...item.payload, messageId: 'other-message'}})),
        [native(1), native(2)],
        [native(1), native(2)].map(item => ({...item, payload: {...item.payload, blockId: 'other-block'}})),
    ]
    const projected = projectTraceEvents(variants.flat())
    assert.equal(6, projected.length)
    assert.ok(projected.every(item => item.type === 'message.merged' && item.payload.deltaCount === 2))
})
check('原生回答、思考及交错工具事件保留各自内容和顺序', () => {
    const thinking = [native(3), native(4)].map(item => ({...item, type: 'reasoning.delta'}))
    const tool = event(5, {callId: 'tool-fixture'}, 'tool.completed')
    const ended = event(6, {}, 'message.completed')
    const source = [native(1), thinking[0], tool, native(2), thinking[1], ended]
    const before = JSON.stringify(source)
    const projected = projectTraceEvents(source)
    assert.deepEqual(['message.merged', 'reasoning.merged', 'tool.completed', 'message.completed'], projected.map(item => item.type))
    assert.equal('片段1。片段2。', projected[0].payload.delta)
    assert.equal('片段3。片段4。', projected[1].payload.delta)
    assert.equal(tool, projected[2])
    assert.equal(ended, projected[3])
    assert.equal(before, JSON.stringify(source))
})
check('缺少Agent或消息的旧事件及缺块思考继续独立展示', () => {
    for (const payload of [{delta: '旧事件'}, {agentId: 'agent-fixture', delta: '旧事件'}, {
        messageId: 'reply-fixture',
        delta: '旧事件'
    }]) {
        const source = [event(1, payload), event(2, payload)]
        assert.deepEqual(source, projectTraceEvents(source))
    }
    const source = agUi.slice(0, 2).map(item => ({...item, type: 'reasoning.delta'}))
    assert.deepEqual(source, projectTraceEvents(source))
})
check('合并保留空增量、中文和超过12k的完整正文', () => {
    const source = [event(1, {...agUi[0].payload, delta: ''}), event(2, {
        ...agUi[0].payload,
        delta: '长'.repeat(13000)
    }), event(3, {...agUi[0].payload, delta: '尾部检索标记'})]
    const before = JSON.stringify(source)
    const projected = projectTraceEvents(source)
    assert.equal(1, projected.length)
    assert.equal(3, projected[0].payload.deltaCount)
    assert.equal('长'.repeat(13000) + '尾部检索标记', projected[0].payload.delta)
    assert.equal(before, JSON.stringify(source))
})
console.log(`RUN_TRACE_PASSED checks=${checks}`)
