import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { execFileSync } from 'node:child_process'
import { AbstractAgent } from '@ag-ui/client'
import { EventSchema, RunAgentInputSchema } from '@ag-ui/core/schemas'
import { from } from 'rxjs'
import { parseCreationEvent, parseCreationInput } from '../src/lib/resourceCreation/protocol.ts'
import { applyA2uiMessage, createA2uiAction, updateBinding, clientActionSchema } from '../src/lib/resourceCreation/a2ui.ts'
import { input, a2ui, standardEvents, chunkEvents, started, finished, waiting, errorEvent, cancelled, negativeEvents, schemaFixtures } from './resource-creation-fixtures.mjs'

const suite = process.argv[process.argv.indexOf('--suite') + 1] ?? 'protocol'
const root = fileURLToPath(new URL('../../', import.meta.url))
assert.ok(['protocol', 'lifecycle', 'renderer', 'unsupported'].includes(suite), '未知套件')
if (suite === 'lifecycle') { execFileSync('bash', ['scripts/verification/resource_creation/verify-local.sh'], { cwd: root, stdio: 'inherit' }); process.exit(0) }
if (suite === 'renderer' || suite === 'unsupported') { execFileSync(process.execPath, ['web/scripts/verify-creation-renderer.mjs'], { cwd: root, stdio: 'inherit' }); process.exit(0) }
let checks = 0
const verify = (predicate, message) => { assert.ok(predicate, message); checks++ }
const manifest = JSON.parse(await readFile(`${root}/web/package.json`, 'utf8'))
for (const [name, version] of Object.entries({ '@ag-ui/core': '1.0.3', '@ag-ui/client': '1.0.3', rxjs: '7.8.1', zod: '3.25.76' })) {
  const installed = JSON.parse(await readFile(`${root}/web/node_modules/${name}/package.json`, 'utf8'))
  verify(installed.version === version && manifest.dependencies[name] === version, `固定版本 ${name}`)
}
RunAgentInputSchema.parse(input)
checks++
for (const event of [...standardEvents, ...chunkEvents, errorEvent, cancelled]) {
  EventSchema.parse(event)
  checks++
}
for (const event of negativeEvents) {
  assert.throws(() => parseCreationEvent(event), undefined, `非法事件被拒绝 ${JSON.stringify(event)}`)
  checks++
}
parseCreationInput(input)
checks++
assert.throws(() => parseCreationInput({ ...input, protocolVersion: '0.0' }), /PROTOCOL_UNSUPPORTED/)
assert.throws(() => parseCreationEvent({ ...started, protocolVersion: '0.0' }), /PROTOCOL_UNSUPPORTED/)
assert.throws(() => parseCreationInput({ ...input, tools: [{ name: 'create', description: 'illegal', parameters: {} }] }), /CLIENT_CAPABILITY_INJECTION/)
checks += 3
assert.throws(() => parseCreationInput({ ...input, forwardedProps: { ...input.forwardedProps, protocols: { ...input.forwardedProps.protocols, catalogId: 'unknown' } } }), /PROTOCOL_UNSUPPORTED/)
checks++
const surfaces = new Map()
for (const message of a2ui) { applyA2uiMessage(surfaces, message); checks++ }
const surface = surfaces.values().next().value
verify(surface.active && surface.root === 'root', '九组件目录可激活')
verify(createA2uiAction(surface, 'confirm').userAction.context.revision === 1, '动作按 data model 解析')
updateBinding(surface, '/name', '修订名称')
assert.throws(() => createA2uiAction(surface, 'confirm'), /PROPOSAL_DIRTY/)
checks++
for (const message of [
  { beginRendering: { surfaceId: surface.id, root: 'root', catalogId: 'unknown' } },
  { surfaceUpdate: { surfaceId: surface.id, components: [{ id: 'bad', component: { Script: {} } }] } },
  { surfaceUpdate: { surfaceId: surface.id, components: [{ id: 'bad', component: { Button: { child: 'notice', action: { name: 'publish' } } } }] } },
]) { assert.throws(() => applyA2uiMessage(surfaces, message)); checks++ }
verify(!clientActionSchema.safeParse({ userAction: { name: 'publish' } }).success, '未知动作拒绝')

class FixtureAgent extends AbstractAgent {
  constructor(events) { super({ threadId: input.threadId, initialMessages: input.messages }); this.events = events }
  get maxProtocolVersion() { return '1.0' }
  run() { return from(this.events.map(event => parseCreationEvent(event))) }
}
async function reduce(events) {
  const agent = new FixtureAgent(events)
  const observed = []
  let terminal
  await agent.runAgent({ runId: input.runId }, { onEvent: ({ event }) => {
    observed.push(event.type)
    if (event.type === 'RUN_FINISHED' || event.type === 'RUN_ERROR') terminal = event
  } })
  return { messages: agent.messages, state: agent.state, observed, terminal }
}
const first = await reduce(standardEvents)
assert.deepEqual(await reduce(standardEvents), first)
checks++
verify(first.messages.some(message => message.id === 'reply-fixture' && message.content === '请核对草稿。'), 'SDK 归约正文')
verify(first.state.ready === true && first.state.creation.revision === 1, 'SDK 归约 state snapshot/delta')
verify(first.messages.some(message => message.id === 'result-fixture' && message.role === 'tool'), 'SDK 归约工具结果')
verify(first.messages.some(message => message.id === 'activity-fixture' && message.content.ready === true), 'SDK 归约 activity')
verify(first.observed.includes('SUBAGENT_FINISHED') && first.observed.includes('REASONING_END'), '其他标准事件族经过 SDK')
const chunks = await reduce(chunkEvents)
verify(chunks.messages.some(message => message.id === 'chunk-fixture' && message.content === '分片文本'), 'SDK 归约 CHUNK')
const paused = await reduce([started, waiting])
verify(!paused.observed.includes('RUN_FINISHED') && !paused.observed.includes('RUN_ERROR'), '等待不能伪造终态')
const cancelledRun = await reduce([started, cancelled])
verify(cancelledRun.terminal.result.creation.phase === 'CANCELLED', '取消保留真实业务结果')
const failedRun = await reduce([started, errorEvent])
verify(failedRun.terminal.type === 'RUN_ERROR' && failedRun.terminal.code === 'CREATION_MODEL_UNSUPPORTED', '协议失败由终态事件判定，不能按 Promise resolve 算成功')
verify(standardEvents.filter(event => event.type === 'RUN_STARTED').length === 1, '一个开始')
verify(standardEvents.filter(event => ['RUN_FINISHED', 'RUN_ERROR'].includes(event.type)).length === 1, '一个终态')
verify(a2ui.length === 3 && first.observed.includes('CUSTOM'), 'A2UI 通过标准 CUSTOM 承载')
await writeFile(`${root}/evidence/resource-creation/dev-handoff-01/schema-fixtures.json`, `${JSON.stringify(schemaFixtures, null, 2)}\n`)
console.log(`RESOURCE_CREATION_SDK_PASSED suite=${suite} checks=${checks} eventTypes=${new Set([...standardEvents, ...chunkEvents, errorEvent].map(event => event.type)).size} schemaFixtures=${schemaFixtures.length}`)
