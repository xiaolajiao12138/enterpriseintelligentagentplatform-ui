/** 执行真实Vue策略方法及Vite配置，定向核验完整替换、显式0、真实终态与端口覆盖。 */
import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import ts from 'typescript'
import { loadConfigFromFile } from 'vite'

let checks = 0
const source = await fs.readFile(new URL('../src/components/RetentionPanel.vue', import.meta.url), 'utf8')
const setup = source.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)?.[1]
assert.ok(setup, '找不到实际保留策略组件')
const script = ts.transpileModule(setup.replace(/^import .+ from .+$/gm, ''), { compilerOptions: { target: ts.ScriptTarget.ES2022 } }).outputText
const fields = ['sessionDays', 'fileDays', 'knowledgeDays', 'usageDays', 'auditDays']
let mounted, rejection, saved = Object.fromEntries(fields.map(key => [key, 0]))
const calls = [], errors = [], messages = []
const metadata = [{ id: 'metadata-only', sourceId: 'source', status: 'ARCHIVED', sourceVersion: 2 }]
const result = { id: 'scan', status: 'PARTIAL_FAILED', scanned: 8, archived: 2, existing: 1, protectedRecords: 2, notDue: 2, failed: 1, originalDataRetained: true }
const invoke = async (path, method = 'GET', data) => {
  calls.push({ path, method, data })
  if (rejection?.method === method) throw Error(rejection.message)
  if (path === '/operations/retention' && method === 'GET') return { ...saved }
  if (path === '/operations/retention' && method === 'PUT') { saved = { ...data }; return { ...saved } }
  if (path === '/operations/retention/archive' && method === 'POST') return result
  if (path === '/operations/retention/archives' && method === 'GET') return metadata
  throw Error(`未授权的组件请求：${method} ${path}`)
}
const panel = new Function('ref', 'onMounted', 'api', 'report', 'toast', 'formatDate', 'shortId', `${script};return {load,savePolicy,archive,policy,archives,archiveResult,loading,error,saving,archiving,fields}`)(
  value => ({ value }), callback => { mounted = callback }, invoke, error => errors.push(error.message), (message, kind) => messages.push({ message, kind }), String, String
)
await mounted()
assert.deepEqual(panel.policy.value, saved); assert.deepEqual(panel.archives.value, metadata); assert.equal(panel.loading.value, false); checks++
assert.deepEqual(panel.fields.map(field => field.key), fields); checks++
panel.policy.value = { sessionDays: 1, fileDays: 2, knowledgeDays: 3, usageDays: 4, auditDays: 36500 }
await panel.savePolicy()
assert.deepEqual(calls.find(call => call.method === 'PUT').data, panel.policy.value); assert.equal(panel.saving.value, false); checks++
panel.policy.value = Object.fromEntries(fields.map(key => [key, 0])); await panel.savePolicy()
assert.deepEqual(saved, Object.fromEntries(fields.map(key => [key, 0]))); checks++
const successMessages = messages.length; rejection = { method: 'PUT', message: '服务端校验失败' }
await panel.savePolicy(); assert.equal(errors.at(-1), '服务端校验失败'); assert.equal(messages.length, successMessages); assert.equal(panel.saving.value, false); checks++
rejection = undefined; await panel.archive()
assert.equal(panel.archiveResult.value.status, 'PARTIAL_FAILED'); assert.equal(panel.archiveResult.value.failed, 1); assert.equal(messages.at(-1).kind, 'error'); assert.equal(panel.archiving.value, false); checks++
assert.deepEqual(calls.slice(-2).map(({ path, method }) => ({ path, method })), [{ path: '/operations/retention/archive', method: 'POST' }, { path: '/operations/retention/archives', method: 'GET' }]); checks++
rejection = { method: 'GET', message: '读取归档失败' }; await panel.load()
assert.equal(panel.error.value, '读取归档失败'); assert.equal(panel.loading.value, false); checks++

const prior = process.env.NEWPLATFORM_PORT
try {
  for (const [value, expected] of [[undefined, '18080'], ['', '18080'], ['18081', '18081']]) {
    if (value === undefined) delete process.env.NEWPLATFORM_PORT; else process.env.NEWPLATFORM_PORT = value
    const loaded = await loadConfigFromFile({ command: 'serve', mode: 'development' }, fileURLToPath(new URL('../vite.config.ts', import.meta.url)))
    assert.equal(loaded.config.server.proxy['/api'], `http://127.0.0.1:${expected}`); checks++
  }
} finally { if (prior === undefined) delete process.env.NEWPLATFORM_PORT; else process.env.NEWPLATFORM_PORT = prior }
console.log(`RETENTION_AND_PROXY_VERIFICATION_PASSED checks=${checks}`)
