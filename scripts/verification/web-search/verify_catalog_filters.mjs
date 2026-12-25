import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import vm from 'node:vm'
import {createRequire} from 'node:module'
import {fileURLToPath} from 'node:url'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = path.join(root, 'evidence/tool-parameters-20261028/catalog-filter-result.json')
const require = createRequire(import.meta.url)
const ts = require(path.join(root, 'web/node_modules/typescript'))
const { parse } = require(path.join(root, 'web/node_modules/@vue/compiler-sfc'))
const checks = []
const pass = name => { checks.push(name); console.log(`PASS ${name}`) }

async function setupSource(file) {
  const source = await fs.readFile(path.join(root, file), 'utf8')
  const parsed = parse(source, { filename: file })
  assert.equal(parsed.errors.length, 0, `${file} SFC parse errors`)
  const content = parsed.descriptor.scriptSetup.content
  return { content, ast: ts.createSourceFile(file, content, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS) }
}

function nodeText(source, ast, name, kind) {
  const match = ast.statements.find(statement => {
    if (kind === 'function') return ts.isFunctionDeclaration(statement) && statement.name?.text === name
    return ts.isVariableStatement(statement) && statement.declarationList.declarations.some(item => item.name.getText(ast) === name)
  })
  assert.ok(match, `missing ${kind} ${name}`)
  return match.getText(ast)
}

function execute(source, context, append) {
  const javascript = ts.transpileModule(`${source}\n${append}`, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.None },
  }).outputText
  vm.runInContext(javascript, context)
}

const view = await setupSource('web/src/views/ResourcesView.vue')
const binding = await setupSource('web/src/components/ResourceBinding.vue')
const viewCode = name => nodeText(view.content, view.ast, name, ['catalogToolKind', 'catalogAccess'].includes(name) ? 'variable' : 'function')
const bindingCode = name => nodeText(binding.content, binding.ast, name, name === 'selectedToolKind' ? 'variable' : 'function')
const ref = value => ({ value })
const evidence = { requests: [], passed: checks }

const viewContext = vm.createContext({
  URLSearchParams, console,
  computed: fn => ({ get value() { return fn() } }),
  filter: ref('TOOL'), page: ref(1), pageSize: ref(12), loading: ref(false), error: ref(''),
  listRequest: 0, facetsRequest: 0, total: ref(0), resources: ref([]), knownCategories: ref([]), knownTags: ref([]),
  knownProviders: ref([]), knownProtocols: ref([]), searchText: ref(''), status: ref('ALL'),
  category: ref('ALL'), tag: ref('ALL'), provider: ref('ALL'), protocol: ref('ALL'), capability: ref('ALL'),
  onlyMine: ref(false), onlyFavorites: ref(false), modelValue: () => undefined,
  report: cause => { throw cause },
  apiPage: async (endpoint, params) => {
    evidence.requests.push({ endpoint, params: { ...params } })
    return { items: [], total: 0, totalPages: 1 }
  },
  api: async url => { evidence.requests.push({ endpoint: url }); return { categories: [], tags: [], providers: [], protocols: [] } },
})
execute(['catalogToolKind', 'catalogAccess', 'reload', 'loadFacets', 'modelCapabilityFilters'].map(viewCode).join('\n'), viewContext,
    'globalThis.catalog = { reload, loadFacets, modelCapabilityFilters }')

for (const [type, expectedKind] of [['TOOL', '!WEB_SEARCH'], ['WEB_SEARCH', 'WEB_SEARCH'], ['ALL', undefined]]) {
  viewContext.filter.value = type
  await viewContext.catalog.reload()
  const request = evidence.requests.at(-1)
  assert.equal(request.endpoint, '/resources')
    assert.equal(String(request.params.excludeInternal), 'true', '资源目录查询应排除服务内部资源')
  assert.equal(request.params.type, type === 'WEB_SEARCH' ? 'TOOL' : type === 'ALL' ? undefined : type)
  assert.equal(request.params.toolKind, expectedKind)
  await viewContext.catalog.loadFacets()
  const facets = new URL(evidence.requests.at(-1).endpoint, 'http://fixture.invalid')
  assert.equal(facets.pathname, '/resources/facets')
    assert.equal(facets.searchParams.get('excludeInternal'), 'true')
  assert.equal(facets.searchParams.get('type'), type === 'WEB_SEARCH' ? 'TOOL' : type === 'ALL' ? null : type)
  assert.equal(facets.searchParams.get('toolKind'), expectedKind ?? null)
  pass(`resource-list-and-facets-${type.toLowerCase()}-filter`)
}
assert.equal(String(viewContext.catalog.modelCapabilityFilters('VISION').excludeInternal), 'true')
pass('model-capability-counts-exclude-internal-resources')

const bindingContext = vm.createContext({
  console,
  computed: fn => ({ get value() { return fn() } }),
  selectedType: ref(''), props: { toolKind: undefined, resourceType: undefined, actions: 'USE', excludeIds: [] },
  page: ref(1), query: ref(''), open: ref(true), staticMode: ref(false), generation: 0,
  actionQuery: ref('USE'),
  loading: ref(false), error: ref(''), rows: ref([]), total: ref(0), emit: () => {},
  apiPage: async (endpoint, params) => {
    evidence.requests.push({ endpoint, params: { ...params } })
    return { items: [], total: 0 }
  },
})
execute([bindingCode('selectedToolKind'), bindingCode('loadPage')].join('\n'), bindingContext,
  'globalThis.picker = { loadPage }')
for (const [type, expectedKind] of [['TOOL', '!WEB_SEARCH'], ['WEB_SEARCH', 'WEB_SEARCH'], ['', undefined]]) {
  bindingContext.selectedType.value = type
  await bindingContext.picker.loadPage()
  assert.equal(evidence.requests.at(-1).params.toolKind, expectedKind)
    assert.equal(evidence.requests.at(-1).params.excludeInternal, undefined)
  pass(`generic-resource-picker-${type || 'all'}-request-filter`)
}
bindingContext.selectedType.value = 'TOOL'
bindingContext.props.toolKind = 'WEB_SEARCH'
await bindingContext.picker.loadPage()
assert.equal(evidence.requests.at(-1).params.toolKind, 'WEB_SEARCH')
pass('explicit-tool-kind-prop-retains-precedence')
for (const [type, expectedKind] of [['TOOL', '!WEB_SEARCH'], ['WEB_SEARCH', 'WEB_SEARCH'], ['KNOWLEDGE', undefined]]) {
  bindingContext.selectedType.value = ''
  bindingContext.props = { toolKind: undefined, resourceType: type, actions: 'USE', excludeIds: [] }
  await bindingContext.picker.loadPage()
  assert.equal(evidence.requests.at(-1).params.type, type === 'WEB_SEARCH' ? 'TOOL' : type)
  assert.equal(evidence.requests.at(-1).params.toolKind, expectedKind)
  pass(`fixed-resource-type-${type.toLowerCase()}-request-filter`)
}
bindingContext.selectedType.value = ''
bindingContext.props = { toolKind: 'WEB_SEARCH', resourceType: 'TOOL', actions: 'USE', excludeIds: [] }
await bindingContext.picker.loadPage()
assert.equal(evidence.requests.at(-1).params.toolKind, 'WEB_SEARCH')
pass('fixed-tool-type-explicit-kind-overrides-default')
bindingContext.props = { toolKind: 'WEB_SEARCH', resourceType: undefined, actions: 'USE', excludeIds: [] }
await bindingContext.picker.loadPage()
assert.equal(evidence.requests.at(-1).params.toolKind, 'WEB_SEARCH')
pass('all-types-explicit-kind-is-retained')

const routeError = ref('')
const routeContext = vm.createContext({
    console,
    URLSearchParams,
    clearTimeout,
    searchTimer: undefined,
  route: { query: { resource: 'search-id' }, path: '/resources/TOOL' },
  filter: ref('TOOL'), fixedType: ref(''), loading: ref(false), error: ref(''),
  listRequest: 0, routeRequest: 0, followedRouteKey: '',
    focusedResource: ref(undefined),
    routeResourceError: routeError,
    routeResourceNotice: ref(''),
    skillPreview: ref(undefined),
  editor: ref(false), editing: ref(undefined), modelWizard: ref(false), mcpImport: ref(false), versionResource: ref(undefined),
  versions: ref(undefined), packageKind: ref(''), query: ref(''), searchText: ref(''), status: ref('ALL'), category: ref('ALL'),
  tag: ref('ALL'), provider: ref('ALL'), protocol: ref('ALL'), capability: ref('ALL'), onlyMine: ref(false),
  onlyFavorites: ref(false), view: ref('cards'), focusedResourceId: ref(''), closeDebug: () => {},
  nextTick: async () => {}, can: () => true, opened: ref(undefined), openEditor: target => { routeContext.opened.value = target },
    api: async endpoint => {
        const url = new URL(endpoint, 'http://fixture.invalid')
        assert.ok(url.pathname.startsWith('/resources/'))
        assert.equal(url.searchParams.get('excludeInternal'), 'true')
        const id = url.pathname.split('/').at(-1)
        if (id === 'search-id') return {id, type: 'TOOL', toolKind: 'WEB_SEARCH', config: {kind: 'WEB_SEARCH'}}
        if (id === 'tool-id') return {id, type: 'TOOL', toolKind: 'HTTP', actions: ['VIEW'], config: {kind: 'HTTP'}}
        throw new Error('指定资源不存在或当前身份无权访问')
    },
  isWebSearch: item => item?.toolKind === 'WEB_SEARCH' || item?.config?.kind === 'WEB_SEARCH',
  report: cause => { throw cause },
})
execute(['catalogAccess', 'followRouteResource'].map(viewCode).join('\n'), routeContext, 'globalThis.follow = followRouteResource')
routeContext.route.query.resource = 'investment-policy-id'
await routeContext.follow()
assert.equal(routeContext.routeResourceError.value, '指定资源不存在或当前身份无权访问')
assert.equal(routeContext.opened.value, undefined)
pass('tool-directory-deep-link-excludes-internal-policy')
routeContext.route.query.resource = 'search-id'
await routeContext.follow()
assert.equal(routeContext.routeResourceError.value, '指定资源与当前目录类型不匹配')
pass('tool-directory-deep-link-rejects-web-search')
routeContext.route.query.resource = 'tool-id'
await routeContext.follow()
assert.equal(routeContext.routeResourceError.value, '')
assert.equal(routeContext.opened.value.id, 'tool-id')
pass('tool-directory-deep-link-accepts-ordinary-tool')

await fs.mkdir(path.dirname(output), { recursive: true })
await fs.writeFile(output, JSON.stringify({ passed: checks.length, checks, requests: evidence.requests }, null, 2))
console.log(`RESULT ${checks.length} checks passed; evidence ${path.relative(root, output)}`)
