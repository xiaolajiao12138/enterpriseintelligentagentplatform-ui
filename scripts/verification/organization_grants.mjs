#!/usr/bin/env node
/** 执行组织页真实 setup 和 watcher，隔离 API 验证授权回显、追加及请求竞态，不写业务数据。 */
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import vm from 'node:vm'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..')
const require = createRequire(path.join(root, 'web/package.json'))
const vue = require('vue'), compiler = require('@vue/compiler-sfc'), ts = require('typescript')
const sourcePath = path.join(root, 'web/src/views/OrganizationView.vue')
const parsed = compiler.parse(fs.readFileSync(sourcePath, 'utf8'), { filename: sourcePath })
assert.deepEqual(parsed.errors, [])
let script = parsed.descriptor.scriptSetup.content
const ast = ts.createSourceFile(sourcePath + '.ts', script, ts.ScriptTarget.Latest, true)
for (const node of [...ast.statements].reverse()) if (ts.isImportDeclaration(node)) script = script.slice(0, node.getFullStart()) + script.slice(node.end)
const compiled = ts.transpileModule(script, { compilerOptions: { module: ts.ModuleKind.None, target: ts.ScriptTarget.ES2022 } }).outputText
const actions = ['USE', 'VIEW', 'EDIT', 'PUBLISH', 'ASSIGN']
const copy = value => JSON.parse(JSON.stringify(value))
const grant = (resourceId, subjectId, grantedActions, extra = {}) => ({ id: `${resourceId}-${subjectId}-${grantedActions.join('-')}`, resourceId, subjectType: 'USER', subjectId, orgScope: 'SELF', actions: grantedActions, ...extra })
const deferred = () => { let resolve, reject; const promise = new Promise((yes, no) => { resolve = yes; reject = no }); return { promise, resolve, reject } }
async function settle() { await vue.nextTick(); await Promise.resolve(); await vue.nextTick() }

function setup(records = [], resources = [{ id: 'model-a', actions }, { id: 'model-b', actions }]) {
  const saved = copy(records), calls = [], errors = [], notices = [], scope = vue.effectScope()
  let lookup
  const context = vm.createContext({ ...vue, console, URLSearchParams, setTimeout, clearTimeout,
    onMounted() {}, onBeforeUnmount() {}, state: { actor: { roles: ['ADMIN'] } },
    can: (resource, action) => !!resource?.actions?.includes(action),
    toast: message => notices.push(message), report: error => errors.push(error.message),
    api: async (url, method = 'GET', body) => {
      calls.push({ url, method, body: body && copy(body) })
      assert.equal(new URL(url, 'http://fixture.test').pathname, '/resource-grants')
      if (method === 'GET') {
        const resourceId = new URL(url, 'http://fixture.test').searchParams.get('resourceId')
        return lookup ? lookup(resourceId) : copy(saved.filter(item => item.resourceId === resourceId))
      }
      assert.equal(method, 'POST')
      const item = { ...copy(body), id: `new-${saved.length}` }; saved.push(item); return item
    },
    apiPage: async (url, filters) => {
      assert.equal(url, '/resource-grants')
      const items = copy(saved.filter(item => item.resourceId === filters.resourceId))
      return { items, page: 1, pageSize: 20, total: items.length, totalPages: 1 }
    },
  })
  scope.run(() => vm.runInContext(compiled, context))
  const run = code => vm.runInContext(code, context)
  run(`resources.value = ${JSON.stringify(resources)}; selectedResource.value = 'model-a'`)
  return { run, saved, calls, errors, notices, stop: () => scope.stop(),
    selected: () => copy(run('grantForm.value.actions')),
    posts: () => calls.filter(call => call.method === 'POST'),
    setLookup: value => { lookup = value },
    open: async (person = 'alice') => { run(`newGrant({id:${JSON.stringify(person)}})`); await settle() },
    set: async code => { run(code); await settle() },
  }
}

let passed = 0
async function check(name, task) { await task(); passed++; console.log('PASS ' + name) }

await check('saved-use-and-publish-reappear-after-reopen', async () => {
  const page = setup([grant('model-a', 'alice', ['USE', 'PUBLISH'])])
  try {
    await page.open(); assert.deepEqual(page.selected(), ['USE', 'PUBLISH'])
    await page.set('grantOpen.value=false'); await page.open()
    assert.deepEqual(page.selected(), ['USE', 'PUBLISH'])
  } finally { page.stop() }
})

await check('duplicate-sources-merge-and-saving-unchanged-does-not-create-record', async () => {
  const page = setup([grant('model-a', 'alice', ['USE', 'PUBLISH']), grant('model-a', 'alice', ['USE', 'PUBLISH'])])
  try {
    await page.open(); assert.deepEqual(page.selected(), ['USE', 'PUBLISH'])
    await page.run('saveGrant()'); assert.equal(page.posts().length, 0); assert.equal(page.saved.length, 2)
  } finally { page.stop() }
})

await check('append-saves-only-new-actions-and-reopen-keeps-all-saved-actions', async () => {
  const page = setup([grant('model-a', 'alice', ['USE', 'PUBLISH'])])
  try {
    await page.open(); page.run("grantForm.value.actions.push('VIEW')"); await page.run('saveGrant()')
    assert.equal(page.posts().length, 1); assert.deepEqual(page.posts()[0].body.actions, ['VIEW'])
    assert.deepEqual(page.saved[0].actions, ['USE', 'PUBLISH'])
    await page.open(); assert.deepEqual(page.selected(), ['USE', 'VIEW', 'PUBLISH'])
  } finally { page.stop() }
})

await check('subject-and-resource-switches-do-not-reuse-another-targets-actions', async () => {
  const page = setup([grant('model-a', 'alice', ['USE', 'PUBLISH']), grant('model-a', 'bob', ['VIEW']), grant('model-b', 'bob', ['EDIT'])])
  try {
    await page.open(); await page.set("grantForm.value.subjectId='bob'"); assert.deepEqual(page.selected(), ['VIEW'])
    await page.set("grantForm.value.resourceId='model-b'"); assert.deepEqual(page.selected(), ['EDIT'])
    await page.set("grantForm.value.subjectId='unassigned'"); assert.deepEqual(page.selected(), ['USE'])
  } finally { page.stop() }
})

await check('organization-self-and-subtree-authorizations-remain-separate', async () => {
  const page = setup([grant('model-a', 'group', ['PUBLISH'], { subjectType: 'ORG' }), grant('model-a', 'group', ['VIEW'], { subjectType: 'ORG', orgScope: 'SUBTREE' })])
  try {
    await page.open(); await page.set("grantForm.value.subjectType='ORG'; grantForm.value.subjectId='group'")
    assert.deepEqual(page.selected(), ['PUBLISH'])
    await page.set("grantForm.value.orgScope='SUBTREE'"); assert.deepEqual(page.selected(), ['VIEW'])
  } finally { page.stop() }
})

await check('slow-lookup-blocks-save-and-late-response-cannot-cross-resource-selection', async () => {
  const page = setup(), pending = deferred()
  page.setLookup(resourceId => resourceId === 'model-a' ? pending.promise : Promise.resolve([grant('model-b', 'alice', ['VIEW'])]))
  try {
    await page.open(); await page.run('saveGrant()'); assert.equal(page.posts().length, 0)
    await page.set("grantForm.value.resourceId='model-b'"); assert.deepEqual(page.selected(), ['VIEW'])
    pending.resolve([grant('model-a', 'alice', ['USE', 'PUBLISH'])]); await settle()
    assert.deepEqual(page.selected(), ['VIEW']); assert.equal(page.errors.length, 0)
  } finally { page.stop() }
})

await check('late-lookup-error-from-closed-window-does-not-affect-reopened-window', async () => {
  const page = setup(), pending = deferred(); page.setLookup(() => pending.promise)
  try {
    await page.open(); await page.set('grantOpen.value=false')
    page.setLookup(() => Promise.resolve([grant('model-a', 'alice', ['EDIT'])])); await page.open()
    pending.reject(new Error('old lookup failed')); await settle()
    assert.deepEqual(page.selected(), ['EDIT']); assert.equal(page.errors.length, 0)
  } finally { page.stop() }
})

await check('failed-lookup-blocks-write-and-retry-reads-saved-actions', async () => {
  const page = setup(); page.setLookup(() => Promise.reject(new Error('lookup unavailable')))
  try {
    await page.open(); await page.run('saveGrant()'); assert.equal(page.posts().length, 0)
    assert.equal(page.run('grantLookupError.value'), 'lookup unavailable')
    page.setLookup(() => Promise.resolve([grant('model-a', 'alice', ['PUBLISH'])]))
    await page.run('loadExistingGrantActions()'); assert.deepEqual(page.selected(), ['PUBLISH'])
  } finally { page.stop() }
})

await check('existing-permissions-do-not-expand-the-assigners-transferable-actions', async () => {
  const page = setup([grant('model-a', 'alice', ['USE', 'PUBLISH'])], [{ id: 'model-a', actions: ['ASSIGN'] }])
  try {
    await page.open(); assert.deepEqual(page.selected(), [])
    await page.set("grantForm.value.actions=['ASSIGN']"); await page.run('saveGrant()')
    assert.deepEqual(page.posts()[0].body.actions, ['ASSIGN'])
  } finally { page.stop() }
})

await check('sfc-template-still-compiles', async () => {
  const component = compiler.compileScript(parsed.descriptor, { id: 'organization-grant-replay', inlineTemplate: true })
  const result = ts.transpileModule(component.content, { compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 }, reportDiagnostics: true })
  assert.equal((result.diagnostics || []).filter(item => item.category === ts.DiagnosticCategory.Error).length, 0)
})

console.log(`ORGANIZATION_GRANTS_PASS ${passed}/${passed}`)
