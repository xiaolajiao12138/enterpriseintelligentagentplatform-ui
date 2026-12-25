// 核验开放平台管理页的接口契约入口及一次性 secret 边界，不调用服务或生成业务数据。
import assert from 'node:assert/strict'
import {readFile} from 'node:fs/promises'
import {createRequire} from 'node:module'

const root = new URL('../../../', import.meta.url)
const require = createRequire(new URL('../../../web/package.json', import.meta.url))
const { parse } = require('@vue/compiler-sfc')
const files = [
  'web/src/views/ResourceBundlesView.vue',
  'web/src/views/ApiKeysView.vue',
  'web/src/views/ApiKeyAuditsView.vue',
]
const sources = new Map()
for (const file of files) {
  const source = await readFile(new URL(file, root), 'utf8')
  const parsed = parse(source, { filename: file })
  assert.equal(parsed.errors.length, 0, `${file} SFC parse errors`)
  sources.set(file, source)
}
const bundles = sources.get(files[0])
const keys = sources.get(files[1])
const audits = sources.get(files[2])
const controller = await readFile(new URL('server/src/main/java/com/shenzhenenergy/newplatform/openapi/ApiKeyController.java', root), 'utf8')
const identityController = await readFile(new URL('server/src/main/java/com/shenzhenenergy/newplatform/identity/IdentityController.java', root), 'utf8')
const identityService = await readFile(new URL('server/src/main/java/com/shenzhenenergy/newplatform/identity/IdentityService.java', root), 'utf8')
const capabilityController = await readFile(new URL('server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityController.java', root), 'utf8')
for (const endpoint of ['/resource-bundles', '/resource-bundle-grants']) assert.ok(bundles.includes(endpoint), `resource bundle endpoint ${endpoint}`)
for (const endpoint of ['/api-keys', '/rotate', '/revoke', '删除']) assert.ok(keys.includes(endpoint), `API Key endpoint ${endpoint}`)
assert.match(controller, /@GetMapping\("\/api-keys\/scopes"\)/, 'legacy scopes endpoint remains server-compatible')
assert.match(controller, /@DeleteMapping\("\/api-keys\/\{id\}"\).*keys\.delete/, 'DELETE API Key is wired to logical deletion')
assert.match(controller, /@PostMapping\("\/api-keys\/\{id\}\/revoke"\).*keys\.revoke/, 'revoke remains an explicit lifecycle action')
for (const field of ['recordVersion', 'resourceIds', 'orgScope', 'SUBTREE']) assert.ok(bundles.includes(field), `bundle field ${field}`)
for (const field of ['secretPrefix', 'apiScopes', 'bundleIds', 'expiresAt', 'closeSecret']) assert.ok(keys.includes(field), `Key field/boundary ${field}`)
assert.match(keys, /全部业务接口开放/, 'API Key editor states that all business interfaces are open')
assert.doesNotMatch(keys, /class="scope-choice"|开放接口范围/, 'API Key editor no longer exposes scope selection')
assert.doesNotMatch(keys, /api-keys\/scopes/, 'API Key editor does not depend on the legacy scope catalog')
assert.ok(!/localStorage|sessionStorage|console\.(log|info|debug)/.test(keys), 'secret is not persisted or logged by the API Key view')
assert.match(identityService, /requireHuman\(ServerWebExchange exchange\)/, 'identity service exposes a human-only boundary')
for (const endpoint of ['/identity/organizations', '/identity/organizations/lookup', '/identity/users', '/identity/users/lookup', '/identity/users/{id}/refresh', '/identity/organizations/sync', '/identity/users/{id}/access']) {
    assert.ok(identityController.includes(endpoint), `identity endpoint ${endpoint} remains present`)
}
assert.equal((identityController.match(/identities\.requireHuman\(exchange\)/g) || []).length, 7, 'identity directory and management endpoints use the human-only boundary')
assert.match(capabilityController, /@GetMapping\("\/java-tools"\)[\s\S]*identity\.requireHuman\(exchange\)/, 'Java tool catalog is not exposed to API Keys')
for (const field of ['requestId', 'traceId', 'runs', 'modelUsage', 'UNKNOWN', 'totalTokens', 'tokenTotalsKnown']) assert.ok(audits.includes(field), `audit field ${field}`)
console.log(`OPEN_PLATFORM_ADMIN_CONTRACT_PASS ${files.length} views`)
