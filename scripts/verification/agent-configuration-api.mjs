#!/usr/bin/env node
// Agent MAIN/SUB、头像版本/权限、个人文件引用与真实子Agent委派的HTTP验收。
// 本地 OpenAI-compatible SSE fixture 内嵌于本文件；它只返回合成文本和确定Token用量。
import assert from 'node:assert/strict'
import {createHash, randomUUID} from 'node:crypto'
import {createServer} from 'node:http'
import {deflateSync} from 'node:zlib'
import {mkdir, writeFile} from 'node:fs/promises'
import path from 'node:path'
import {fileURLToPath} from 'node:url'

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const STAMP = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14) + '-' + randomUUID().slice(0, 8)
const PREFIX = `accept-agentcfg-${STAMP}`
const OUT = path.join(ROOT, 'evidence/agent-configuration/api', STAMP)
const BASE = (process.argv.find(arg => arg.startsWith('--base='))?.slice(7) || 'http://127.0.0.1:18080').replace(/\/$/, '')
const RESOURCES = []
const GRANTS = []
const BUNDLES = []
const KEYS = []
const FILES = []
const SESSIONS = []
const CHECKS = []
const REQUESTS = []
const PROVIDER_CALLS = []

function crc32(bytes) {
  let crc = 0xffffffff
  for (const byte of bytes) {
    crc ^= byte
    for (let bit = 0; bit < 8; bit++) crc = (crc >>> 1) ^ (crc & 1 ? 0xedb88320 : 0)
  }
  return (crc ^ 0xffffffff) >>> 0
}

function pngChunk(type, data) {
  const name = Buffer.from(type)
  const chunk = Buffer.alloc(12 + data.length)
  chunk.writeUInt32BE(data.length, 0)
  name.copy(chunk, 4)
  data.copy(chunk, 8)
  chunk.writeUInt32BE(crc32(chunk.subarray(4, 8 + data.length)), 8 + data.length)
  return chunk
}

function makePng(red, green, blue) {
  const header = Buffer.alloc(13)
  header.writeUInt32BE(1, 0)
  header.writeUInt32BE(1, 4)
  header[8] = 8
  header[9] = 6
  const pixels = Buffer.from([0, red, green, blue, 255])
  return Buffer.concat([
    Buffer.from('89504e470d0a1a0a', 'hex'),
    pngChunk('IHDR', header),
    pngChunk('IDAT', deflateSync(pixels)),
    pngChunk('IEND', Buffer.alloc(0)),
  ])
}

const PNGS = [makePng(30, 90, 180), makePng(210, 80, 40)]

function saveReport(status = 'RUNNING') {
  return mkdir(OUT, { recursive: true }).then(() => writeFile(path.join(OUT, 'result.json'), JSON.stringify({
    prefix: PREFIX,
    status,
    checks: CHECKS,
    requests: REQUESTS,
    resources: RESOURCES.map(({ id, type }) => ({ id, type })),
    bundles: BUNDLES,
    apiKeys: KEYS,
    files: FILES.map(({ id, sha256 }) => ({ id, sha256 })),
    fixture: { calls: PROVIDER_CALLS.map(call => ({ model: call.model, stream: call.stream, toolCall: call.toolCall })) },
    limitations: ['仅验证本地OpenAI协议fixture，不代表真实模型效果；不写入Token、Cookie或模型正文'],
  }, null, 2) + '\n'))
}

async function check(name, condition, details = {}) {
  CHECKS.push({ name, status: condition ? 'PASS' : 'FAIL', details })
  await saveReport()
  console.log(`${condition ? 'PASS' : 'FAIL'} ${name}`)
  assert.ok(condition, name)
}

class Api {
  constructor(user) { this.user = user; this.cookie = ''; this.bearer = '' }

  useBearer(secret) { this.bearer = secret }

  async request(method, route, body, options = {}) {
    assert.ok(route.startsWith('/api/'))
    const headers = { accept: '*/*' }
    let payload
    if (options.multipart) {
      const boundary = `agentcfg-${randomUUID()}`
      headers['content-type'] = `multipart/form-data; boundary=${boundary}`
      payload = Buffer.concat([
        Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="file"; filename="${options.filename}"\r\nContent-Type: image/png\r\n\r\n`),
        body,
        Buffer.from(`\r\n--${boundary}--\r\n`),
      ])
    } else if (body !== undefined) {
      headers['content-type'] = 'application/json'
      payload = Buffer.from(JSON.stringify(body))
    }
    if (this.cookie) headers.cookie = this.cookie
    if (this.bearer) headers.authorization = `Bearer ${this.bearer}`
    let response
    try {
      response = await fetch(BASE + route, { method, headers, body: payload, signal: AbortSignal.timeout(180_000) })
    } catch (error) {
      throw new Error(`${method} ${route} network failure (${error.name})`)
    }
    const cookie = response.headers.get('set-cookie')
    if (cookie) this.cookie = cookie.split(';', 1)[0]
    const contentType = response.headers.get('content-type') || ''
    const isSse = contentType.includes('text/event-stream')
    const bytes = Buffer.from(await response.arrayBuffer())
    let value = bytes
    if (!options.binary && !isSse && bytes.length) {
      try { value = JSON.parse(bytes.toString('utf8')) } catch { value = null }
    }
    const safe = { method, path: route, status: response.status, contentType, user: this.user, bytes: bytes.length }
    if (isSse) safe.eventTypes = parseSse(bytes.toString('utf8')).map(event => event.type).filter(Boolean)
    REQUESTS.push(safe)
    await saveReport()
    if (!options.expected.includes(response.status)) {
      const code = value && typeof value === 'object' ? value.code : undefined
      throw new Error(`${method} ${route} expected=${options.expected.join('|')} actual=${response.status}${code ? ` code=${code}` : ''}`)
    }
    return { status: response.status, headers: response.headers, value, bytes }
  }

  async json(method, route, body, expected = [200]) {
    return (await this.request(method, route, body, { expected })).value
  }

  async login() {
    const actor = await this.json('POST', '/api/auth/login', { userId: this.user })
    await check(`login-${this.user}-separate-cookie`, actor.userId === this.user && Boolean(this.cookie))
    return actor
  }
}

function parseSse(text) {
  return text.split(/\r?\n\r?\n/).map(frame => {
    const data = frame.split(/\r?\n/).find(line => line.startsWith('data:'))
    if (!data) return null
    try { return JSON.parse(data.slice(5).trim()) } catch { return null }
  }).filter(Boolean)
}

function sha256(bytes) { return createHash('sha256').update(bytes).digest('hex') }

function startProvider() {
  // FIXTURE: synthesize exactly one parent delegate call, one child answer, then a parent summary.
  const server = createServer(async (request, response) => {
    if (request.method !== 'POST' || request.url !== '/v1/chat/completions') {
      response.writeHead(404).end()
      return
    }
    let raw = ''
    for await (const chunk of request) raw += chunk
    const body = JSON.parse(raw)
    const model = String(body.model || '')
    const parent = model === 'agentcfg-parent-fixture'
    const isFirstParentTurn = parent && !(body.messages || []).some(message => message.role === 'tool' || message.role === 'function')
    const tool = isFirstParentTurn ? (body.tools || []).find(item => item.function?.name?.startsWith('delegate_')) : null
    PROVIDER_CALLS.push({ model, stream: body.stream === true, toolCall: Boolean(tool) })
    response.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache', connection: 'keep-alive' })
    const base = { id: `fixture-${PROVIDER_CALLS.length}`, object: 'chat.completion.chunk', created: 1, model, choices: [] }
    const emit = chunk => response.write(`data: ${JSON.stringify(chunk)}\n\n`)
    if (tool) {
      const toolName = tool.function.name
      emit({ ...base, choices: [{ index: 0, delta: { role: 'assistant', tool_calls: [{ index: 0, id: `call-${STAMP}`, type: 'function', function: { name: toolName, arguments: JSON.stringify({ input: '合成子任务' }) } }] }, finish_reason: null }] })
      emit({ ...base, choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }], usage: { prompt_tokens: 11, completion_tokens: 3, total_tokens: 14 } })
    } else {
      const content = parent ? '父Agent合成汇总完成。' : '子Agent合成结论完成。'
      emit({ ...base, choices: [{ index: 0, delta: { role: 'assistant', content }, finish_reason: null }] })
      const usage = parent ? { prompt_tokens: 13, completion_tokens: 4, total_tokens: 17 } : { prompt_tokens: 7, completion_tokens: 4, total_tokens: 11 }
      emit({ ...base, choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage })
    }
    response.end('data: [DONE]\n\n')
  })
  return new Promise(resolve => server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port })))
}

async function createResource(admin, type, suffix, config, bindings = [], publish = true) {
  const row = await admin.json('POST', '/api/resources', {
    type, name: `${PREFIX}-${suffix}`, description: '合成Agent配置验收', ownerOrgId: 'group', config, bindings,
  })
  RESOURCES.push({ id: row.id, type })
  await saveReport()
  return publish ? admin.json('POST', `/api/resources/${row.id}/publish`, {}) : row
}

async function grant(admin, resourceId, userId, actions) {
  const row = await admin.json('POST', '/api/resource-grants', { resourceId, subjectType: 'USER', subjectId: userId, actions })
  GRANTS.push(row.id)
  await saveReport()
  return row
}

async function keyAvatarChecks(admin, parent, model, firstAvatar, secondAvatar) {
  const outsider = await createResource(admin, 'AGENT', 'outside-bundle', {
    agentRole: 'SUB', modelId: model.id, systemPrompt: '资源包外头像权限探针。', avatarFileId: firstAvatar.id,
  })
  const bundle = await admin.json('POST', '/api/resource-bundles', {
    name: `${PREFIX}-avatar-resource-bundle`, description: '只包含带头像主Agent的合成资源包', resourceIds: [parent.id],
  })
  BUNDLES.push(bundle.id)
  await saveReport()
  const key = await admin.json('POST', '/api/api-keys', {
    name: `${PREFIX}-avatar-read-key`, ownerOrgId: 'group', description: '仅本轮头像权限验收',
      bundleIds: [bundle.id], enabled: true,
  })
  KEYS.push(key.id)
  await saveReport()
  const keyClient = new Api('key-resources-read')
  keyClient.useBearer(key.secret)
    await check('key-has-no-interface-scope-selection', Array.isArray(key.apiScopes) && key.apiScopes.length === 0)

  const visible = await keyClient.json('GET', '/api/resources')
  const keyParent = visible.find(row => row.id === parent.id)
  await check('key-resource-directory-is-limited-to-resource-bundle', Boolean(keyParent) && !visible.some(row => row.id === outsider.id))
  assert.equal(typeof keyParent?.avatarUrl, 'string')
  const avatar = new URL(keyParent.avatarUrl, BASE)
  assert.equal(avatar.origin, BASE)
  assert.equal(avatar.pathname, `/api/agents/${parent.id}/avatar`)
  assert.equal(avatar.searchParams.get('publishedVersion'), '2')
  const image = await keyClient.request('GET', avatar.pathname + avatar.search, undefined, { expected: [200], binary: true })
  await check('resources-read-key-reads-published-avatar-url', sha256(image.bytes) === secondAvatar.sha256)

  const draft = await keyClient.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=0`, undefined, { expected: [403] })
  await check('resources-read-key-cannot-read-draft-avatar', draft.status === 403)
  const file = await keyClient.request('GET', `/api/files/${secondAvatar.id}/download`, undefined, { expected: [403] })
  await check('resources-read-key-cannot-download-avatar-file', file.status === 403)
  const outside = await keyClient.request('GET', `/api/agents/${outsider.id}/avatar?publishedVersion=1`, undefined, { expected: [403] })
  await check('resources-read-key-cannot-read-avatar-outside-bundle', outside.status === 403)
}

async function uploadPng(admin, index) {
  const bytes = PNGS[index]
  const result = await admin.request('POST', '/api/files', bytes, { multipart: true, filename: `${PREFIX}-${index + 1}.png`, expected: [200] })
  const id = result.value.id
  const digest = sha256(bytes)
  FILES.push({ id, sha256: digest })
  await saveReport()
  assert.equal(result.value.mimeType, 'image/png')
  return { id, bytes, sha256: digest }
}

async function runEvents(admin, parentId) {
  const session = await admin.json('POST', '/api/sessions', { title: `${PREFIX}-run`, agentId: parentId })
  SESSIONS.push(session.id)
  const result = await admin.request('POST', `/api/sessions/${session.id}/runs`, {
    resourceId: parentId, input: '请委派子任务并汇总。', clientRequestId: randomUUID(),
  }, { expected: [200] })
  assert.ok(result.headers.get('content-type')?.includes('text/event-stream'))
  const events = parseSse(result.bytes.toString('utf8'))
  const runIds = [...new Set(events.map(event => event.runId).filter(Boolean))]
  const terminal = events.filter(event => ['run.completed', 'run.failed', 'run.cancelled', 'run.interrupted'].includes(event.type)).at(-1)
  const delegated = events.some(event => event.type === 'tool.started' && String(event.payload?.name || '').startsWith('delegate_'))
  const childTagged = events.some(event => event.payload?.agentId === CHILD_ID)
  await check('main-run-has-real-delegation-child-events-and-terminal', delegated && childTagged && runIds.length === 1 && terminal?.type === 'run.completed', {
    eventTypes: [...new Set(events.map(event => event.type))], runCount: runIds.length, terminal: terminal?.type,
  })
  return { sessionId: session.id, runId: runIds[0], eventTypes: events.map(event => event.type) }
}

let CHILD_ID = ''
let provider
let admin
let originalError

async function cleanup() {
  if (!admin) return
  const failures = []
  const remove = async (method, route, body) => {
    try { await admin.json(method, route, body) } catch { failures.push(`${method} ${route}`) }
  }
  for (const id of [...KEYS].reverse()) await remove('DELETE', `/api/api-keys/${id}`)
  for (const id of [...BUNDLES].reverse()) await remove('DELETE', `/api/resource-bundles/${id}`)
  for (const id of [...GRANTS].reverse()) await remove('DELETE', `/api/resource-grants/${id}`)
  for (const id of [...SESSIONS].reverse()) await remove('DELETE', `/api/sessions/${id}`)
  for (const resource of [...RESOURCES].reverse()) await remove('DELETE', `/api/resources/${resource.id}`)
  for (const file of [...FILES].reverse()) await remove('DELETE', `/api/files/${file.id}`)
  for (const client of [admin, ALICE, BOB]) {
    if (!client?.cookie) continue
    try { await client.json('POST', '/api/auth/logout', {}) } catch { failures.push(`POST /api/auth/logout (${client.user})`) }
  }
  if (failures.length) throw new Error(`cleanup-failed-count=${failures.length}`)
}

let ALICE
let BOB

async function main() {
  assert.match(BASE, /^http:\/\/127\.0\.0\.1(?::\d+)?$/, 'Only loopback HTTP targets are permitted')
  await saveReport()
  const health = await fetch(BASE + '/api/health', { signal: AbortSignal.timeout(5000) }).then(response => response.json())
  assert.equal(health.schema, 'newplatform', 'Refusing to run outside the isolated newplatform schema')
  admin = new Api('admin')
  const adminActor = await admin.login()
  ALICE = new Api('alice')
  BOB = new Api('bob')
  await ALICE.login()
  await BOB.login()
  assert.ok(adminActor.roles?.includes('ADMIN') || adminActor.roles?.includes('BUILDER'), 'admin login needs resource builder role')
  const users = await admin.json('GET', '/api/identity/users')
  for (const id of ['admin', 'alice', 'bob']) assert.ok(users.some(user => user.id === id), `Required mock user ${id} is unavailable`)
  await check('independent-users-ready-for-resource-grants', true)

  provider = await startProvider()
  const parentModel = await createResource(admin, 'MODEL', 'parent-model', {
    baseUrl: `http://127.0.0.1:${provider.port}/v1`, model: 'agentcfg-parent-fixture', capabilities: ['CHAT'], maxTokens: 128, timeoutSeconds: 20,
  })
  const childModel = await createResource(admin, 'MODEL', 'child-model', {
    baseUrl: `http://127.0.0.1:${provider.port}/v1`, model: 'agentcfg-child-fixture', capabilities: ['CHAT'], maxTokens: 128, timeoutSeconds: 20,
  })
  const child = await createResource(admin, 'AGENT', 'child-sub', { agentRole: 'SUB', modelId: childModel.id, systemPrompt: '你是子Agent。' })
  CHILD_ID = child.id
  await check('sub-agent-role-and-summary', child.agentRole === 'SUB')

  const firstAvatar = await uploadPng(admin, 0)
  const secondAvatar = await uploadPng(admin, 1)
  const parent = await createResource(admin, 'AGENT', 'parent-main', {
    agentRole: 'MAIN', modelId: parentModel.id, systemPrompt: '需要时委派给子Agent。', avatarFileId: firstAvatar.id,
  }, [child.id])
  assert.equal(parent.agentRole, 'MAIN')
  await grant(admin, parent.id, 'alice', ['USE'])
  await check('main-binds-sub-child-agent', (parent.bindings || []).includes(child.id))
  const aliceAgents = await ALICE.json('GET', '/api/resources?type=AGENT&action=USE')
  const aliceParent = aliceAgents.find(row => row.id === parent.id)
  await check('agent-summary-exposes-role-and-authorized-avatar-url', aliceParent?.agentRole === 'MAIN' && typeof aliceParent.avatarUrl === 'string' && aliceParent.avatarUrl.includes(`/api/agents/${parent.id}/avatar`))

  const other = await admin.request('POST', '/api/resources', {
    type: 'TOOL', name: `${PREFIX}-nonagent-binding`, ownerOrgId: 'group', config: { kind: 'HTTP', readOnly: true }, bindings: [child.id],
  }, { expected: [400] })
  await check('non-agent-cannot-add-new-agent-binding', other.status === 400)

  const blankAvatar = await admin.request('GET', `/api/agents/${child.id}/avatar?publishedVersion=1`, undefined, { expected: [404] })
  await check('agent-without-avatar-returns-404', blankAvatar.status === 404)
  const draftBefore = await admin.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=0`, undefined, { expected: [200], binary: true })
  assert.equal(sha256(draftBefore.bytes), firstAvatar.sha256)
  await check('draft-avatar-version-zero-uses-current-draft', true)
  const deniedDraft = await ALICE.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=0`, undefined, { expected: [403] })
  await check('use-only-user-cannot-read-draft-avatar', deniedDraft.status === 403)

  const draftConfig = { ...parent.config, avatarFileId: secondAvatar.id }
  const updated = await admin.json('PUT', `/api/resources/${parent.id}`, { config: draftConfig, bindings: [child.id], recordVersion: parent.recordVersion })
  const draftAfter = await admin.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=0`, undefined, { expected: [200], binary: true })
  const version1AfterEdit = await admin.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=1`, undefined, { expected: [200], binary: true })
  assert.equal(sha256(draftAfter.bytes), secondAvatar.sha256)
  assert.equal(sha256(version1AfterEdit.bytes), firstAvatar.sha256)
  await check('draft-change-does-not-mutate-published-avatar-version', true)
  await admin.json('POST', `/api/resources/${parent.id}/publish`, {})
  const aliceVersion1 = await ALICE.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=1`, undefined, { expected: [200], binary: true })
  const aliceVersion2 = await ALICE.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=2`, undefined, { expected: [200], binary: true })
  assert.equal(sha256(aliceVersion1.bytes), firstAvatar.sha256)
  assert.equal(sha256(aliceVersion2.bytes), secondAvatar.sha256)
  await check('use-user-reads-exact-published-avatar-versions', true)
  const aliceFileDownload = await ALICE.request('GET', `/api/files/${firstAvatar.id}/download`, undefined, { expected: [403] })
  await check('avatar-access-does-not-grant-generic-file-download', aliceFileDownload.status === 403)
  const bobAvatar = await BOB.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=2`, undefined, { expected: [403] })
  await check('unallocated-user-cannot-read-published-avatar', bobAvatar.status === 403)

  await keyAvatarChecks(admin, parent, parentModel, firstAvatar, secondAvatar)

  const firstRemoval = await admin.json('DELETE', `/api/files/${firstAvatar.id}`)
  await check('published-avatar-reference-protects-personal-file', firstRemoval.retainedForReferences === true && firstRemoval.referenceKinds?.includes('AGENT_AVATAR'))
  const secondRemoval = await admin.json('DELETE', `/api/files/${secondAvatar.id}`)
  await check('current-and-published-avatar-references-protect-file', secondRemoval.retainedForReferences === true && secondRemoval.referenceKinds?.includes('AGENT_AVATAR'))
  const afterRemove = await ALICE.request('GET', `/api/agents/${parent.id}/avatar?publishedVersion=2`, undefined, { expected: [200], binary: true })
  await check('avatar-remains-readable-after-personal-entry-removal', sha256(afterRemove.bytes) === secondAvatar.sha256)

  const run = await runEvents(admin, parent.id)
  const usageDeadline = Date.now() + 30_000
  let usage = []
  while (Date.now() < usageDeadline) {
    usage = await admin.json('GET', '/api/operations/usage')
    const runUsage = usage.filter(row => row.runId === run.runId && row.status === 'SETTLED')
    if (runUsage.length >= 3) break
    await new Promise(resolve => setTimeout(resolve, 250))
  }
  const runUsage = usage.filter(row => row.runId === run.runId && row.status === 'SETTLED')
  assert.equal(runUsage.length, 3, 'Expected two parent model turns and one child model turn')
  const totalsByModel = new Map()
  for (const row of runUsage) totalsByModel.set(row.modelId, (totalsByModel.get(row.modelId) || 0) + row.totalTokens)
  await check('same-run-has-usage-for-parent-and-child-models', totalsByModel.get(parentModel.id) === 31 && totalsByModel.get(childModel.id) === 11, {
    calls: runUsage.length, modelIds: [...totalsByModel.keys()], totalTokens: [...totalsByModel.values()],
  })
  const parentCalls = PROVIDER_CALLS.filter(call => call.model === 'agentcfg-parent-fixture')
  const childCalls = PROVIDER_CALLS.filter(call => call.model === 'agentcfg-child-fixture')
  await check('fixture-observed-streaming-parent-child-parent-call-order', PROVIDER_CALLS.every(call => call.stream) && PROVIDER_CALLS.map(call => call.model).join(',') === 'agentcfg-parent-fixture,agentcfg-child-fixture,agentcfg-parent-fixture' && parentCalls.length === 2 && childCalls.length === 1 && parentCalls[0].toolCall && !parentCalls[1].toolCall)
}

try {
  await main()
} catch (error) {
  originalError = error
  CHECKS.push({ name: 'run', status: 'FAIL', details: { errorType: error.name } })
} finally {
  if (provider) await new Promise(resolve => provider.server.close(resolve))
  try { await cleanup() }
  catch (error) {
    originalError ||= error
    CHECKS.push({ name: 'cleanup', status: 'FAIL', details: { errorType: error.name } })
  }
  await saveReport(originalError ? 'FAIL' : 'PASS')
}

if (originalError) {
  console.error(`AGENT_CONFIGURATION_API_FAILED ${originalError.name}`)
  process.exitCode = 1
} else console.log(`AGENT_CONFIGURATION_API_PASSED checks=${CHECKS.filter(item => item.status === 'PASS').length}`)
