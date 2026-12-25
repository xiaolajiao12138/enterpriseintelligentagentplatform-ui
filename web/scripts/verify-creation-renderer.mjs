import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { build } from 'vite'
import vue from '@vitejs/plugin-vue'
import { a2ui, standardEvents } from './resource-creation-fixtures.mjs'

const root = fileURLToPath(new URL('../../', import.meta.url)), web = `${root}/web`
const outDir = `${web}/node_modules/.cache/resource-creation`
await build({ configFile: false, root: web, plugins: [vue()], logLevel: 'warn', build: {
  ssr: `${web}/scripts/creation-renderer-fixture.ts`, outDir, emptyOutDir: false, minify: false,
  rollupOptions: { output: { entryFileNames: 'fixture.mjs' } },
} })
const { renderFixture, wireFixture } = await import(pathToFileURL(`${outDir}/fixture.mjs`).href)
let checks = 0
const verify = (value, name) => { assert.ok(value, name); checks++; console.log(`PASS ${name}`) }
const html = await renderFixture(a2ui)
for (const marker of ['<select', 'type="checkbox"', '材料', 'type="file"', '确认保存草稿', '仅保存草稿']) verify(html.includes(marker), `真实Vue SSR组件 ${marker}`)
const readOnly = await renderFixture(a2ui, true)
verify(readOnly.includes('disabled'), '历史终态渲染为只读')
await writeFile(`${root}/evidence/resource-creation/dev-handoff-01/renderer.html`, html)
for (const invalid of [
  [{ surfaceUpdate: { surfaceId: 'bad', components: [{ id: 'root', component: { Script: { src: 'not-permitted' } } }] } }],
  [{ beginRendering: { surfaceId: 'bad', root: 'root', catalogId: 'unknown' } }],
  [{ dataModelUpdate: { surfaceId: 'bad', contents: [{ key: 'nested', valueMap: [{ key: 'deep', valueMap: [] }] }] } }],
]) { await assert.rejects(() => renderFixture(invalid)); checks++ }
const serverMessages = JSON.parse(await readFile(`${root}/evidence/resource-creation/dev-handoff-01/server-a2ui.json`, 'utf8'))
verify((await renderFixture(serverMessages)).includes('创建预览'), '后端真实Schema消息可被前端实际组件渲染')
const serverEvents = JSON.parse(await readFile(`${root}/evidence/resource-creation/dev-handoff-01/server-events.json`, 'utf8'))
function response(events) {
  const bytes = new TextEncoder().encode(events.map((event, index) => `id: ${index + 1}\r\ndata: ${JSON.stringify(event)}\r\n\r\n`).join(''))
  return new Response(new ReadableStream({ start(controller) { for (let offset = 0; offset < bytes.length; offset += 13) controller.enqueue(bytes.slice(offset, offset + 13)); controller.close() } }), { headers: { 'Content-Type': 'text/event-stream' } })
}
const original = globalThis.fetch
try {
  globalThis.fetch = async () => response(serverEvents.slice(0, 2))
  const first = await wireFixture()
  verify(first.received.length === 2 && first.platform[0].type === 'run.accepted' && first.platform[1].type === 'run.completed', '生产AbstractAgent适配器消费真实后端事件，不添加非法eventId')
  verify(first.platform[0].runId === 'fixture-B0', '协议请求键与业务Run ID分离')
  globalThis.fetch = async () => response([serverEvents[2]])
  verify((await wireFixture([serverEvents[0]])).platform.at(-1).type === 'run.cancelled', '带种子状态的按游标取消重放')
  const split = 9
  globalThis.fetch = async () => response(standardEvents.slice(split))
  const reconnected = await wireFixture(standardEvents.slice(0, split))
  verify(reconnected.messages.some(message => message.id === 'reply-fixture' && message.content === '请核对草稿。'), 'SDK种子重放与断流续接不丢失正文')
} finally { globalThis.fetch = original }
console.log(`RESOURCE_CREATION_RENDERER_PASSED checks=${checks} renderer=VUE_SSR wire=PRODUCTION_ADAPTER_FAKE_FETCH browser=NOT_EXECUTED`)
