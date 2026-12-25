import assert from 'node:assert/strict'
import fs from 'node:fs/promises'
import path from 'node:path'
import { createHash } from 'node:crypto'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { createServer } from '../../../web/node_modules/vite/dist/node/index.js'
import vue from '../../../web/node_modules/@vitejs/plugin-vue/dist/index.mjs'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const output = path.join(root, 'evidence/tool-parameters-20261028/ui-browser')
await fs.mkdir(output, { recursive: true })
const files = ['web/src/components/ResourceEditor.vue', 'web/src/components/WebSearchEditor.vue', 'web/src/components/ToolParametersEditor.vue', 'web/src/lib/toolParameters.mjs', 'web/src/lib/webSearch.ts']
const hashes = async () => Object.fromEntries(await Promise.all(files.map(async name => [name, createHash('sha256').update(await fs.readFile(path.join(root, name))).digest('hex')])))
const before = await hashes(), checks = [], errors = [], unexpected = [], requests = [], submittedPayloads = []
const reviewFailures = [], reviewOnly = process.argv.includes('--review-regressions')
const schema = { type: 'object', properties: { query: { type: 'string', description: '原有说明', minLength: 1, maxLength: 500, 'x-vendor': 'retained' } }, required: ['query'], additionalProperties: false, $defs: { kept: { type: 'string' } }, 'x-root': { kept: true } }
const fixedSchema = { type: 'object', properties: { count: { type: 'integer', description: '原实现说明', default: 5, minimum: 1, maximum: 10 } }, required: [], additionalProperties: false }
const script = { id: 'script-base', type: 'SCRIPT', name: '已发布脚本', ownerOrgId: 'org-1', publishedVersion: 1, status: 'PUBLISHED', hasUnpublishedChanges: true, actions: ['USE', 'VIEW', 'EDIT'], config: { argumentsSchema: { ...fixedSchema, properties: { count: { ...fixedSchema.properties.count, default: 9 } } } }, bindings: [] }
const limitedScript = { ...script, id: 'limited-script', actions: ['USE'] }; delete limitedScript.config
const entry = `import { createApp, reactive, h, provide } from 'vue'
import ResourceEditor from '/src/components/ResourceEditor.vue'
import UiSelect from '/src/components/UiSelect.vue'
import { editorGuardKey } from '/src/lib/editorGuard.ts'
import { createWebSearchConfig } from '/src/lib/webSearch.ts'
import '/src/style.css'
import '/src/enterprise-ui.css'
const schema = ${JSON.stringify(schema)}, fixedSchema = ${JSON.stringify(fixedSchema)}
const scenario = new URLSearchParams(location.search).get('scenario') || 'http'
const resource = { id: 'fixture-resource', type: scenario === 'script' ? 'SCRIPT' : 'TOOL', name: '参数验收资源', description: '', ownerOrgId: 'org-1', status: 'DRAFT', recordVersion: 3, publishedVersion: 0, actions: ['USE','VIEW','EDIT'], bindings: [], explicitBindings: [], config: scenario.startsWith('search') ? createWebSearchConfig() : scenario === 'java' || scenario.startsWith('missing-java') ? { kind:'JAVA', handlerId: scenario === 'java' ? 'fixture-handler' : 'unavailable' } : scenario.startsWith('bound-script') ? {kind:'SCRIPT',scriptId:scenario==='bound-script-use'?'limited-script':'script-base'} : scenario === 'script' ? {kind:'SCRIPT',scriptId:'script-base',argumentsSchema:schema,timeoutSeconds:30} : {kind:'HTTP',method:'GET',url:'https://fixture.invalid/read',readOnly:true,inputSchema:schema,headers:{},outputMapping:{},outputSchema:{},timeoutSeconds:30} }
if(scenario.startsWith('search'))resource.config.credentialRef='DB:fixture-search'
if(scenario==='search-null')resource.config.inputSchema=null
if(scenario==='search-empty')resource.config.inputSchema={}
if(scenario==='search-alias'){resource.config.body.queryInputField='searchTerm';resource.config.body.countInputField='size'}
if(scenario==='missing-java-override')resource.config.inputSchema=fixedSchema
if(scenario==='http-mapped')resource.config.parameterMapping={query:{name:'q',in:'query'}}
const state = reactive({ resource, readonly:false, saving:false })
window.fixture = { state, payloads:[], guard:undefined }
createApp({ setup(){ provide(editorGuardKey, guard => { window.fixture.guard=guard; return () => {} }); return () => h('main',{style:'max-width:1000px;margin:0 auto;padding:20px'},[h(ResourceEditor,{resource:state.resource,readonly:state.readonly,saving:state.saving,onSave:value=>window.fixture.payloads.push(JSON.parse(JSON.stringify(value)))})]) } }).component('UiSelect',UiSelect).mount('#app')
window.fixture.ready=true`
const html = '<!doctype html><html lang="zh-CN"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>工具参数验收</title></head><body><div id="app"></div><script type="module" src="/__parameters_entry.ts"></script></body></html>'
const plugin = { name:'tool-parameters-fixture', resolveId(id){ if(id === '/__parameters_entry.ts')return '\0tool-parameters-fixture' }, load(id){ if(id==='\0tool-parameters-fixture')return entry }, configureServer(server){server.middlewares.use((request,response,next)=>{
  const url=new URL(request.url||'/', 'http://127.0.0.1')
  if(url.pathname==='/__parameters_fixture'){response.setHeader('Content-Type','text/html; charset=utf-8');response.end(html);return}
  if(!url.pathname.startsWith('/api/')){next();return}
  requests.push({method:request.method,path:url.pathname,query:Object.fromEntries(url.searchParams)})
  response.setHeader('Content-Type','application/json; charset=utf-8')
  if(request.method!=='GET'){unexpected.push({method:request.method,path:url.pathname});response.statusCode=405;response.end('{}');return}
  if(url.pathname==='/api/identity/organizations'){response.end(JSON.stringify([{id:'org-1',name:'验收组织'}]));return}
  if(url.pathname==='/api/java-tools'){response.end(JSON.stringify([{handlerId:'fixture-handler',name:'固定能力',description:'固定能力',inputSchema:fixedSchema}]));return}
  if(url.pathname==='/api/resources'){response.end(JSON.stringify(url.searchParams.has('ids')?[url.searchParams.get('ids').includes('limited-script')?limitedScript:script]:{items:[],total:0,page:1,pageSize:10,totalPages:0}));return}
  if(url.pathname==='/api/resources/script-base/versions'){response.end(JSON.stringify({items:[{...script,config:{argumentsSchema:fixedSchema}}],total:1,page:1,pageSize:1,totalPages:1}));return}
  unexpected.push({method:request.method,path:url.pathname});response.statusCode=404;response.end('{}')
})}}
const server=await createServer({configFile:false,root:path.join(root,'web'),cacheDir:path.join(output,'vite-cache'),plugins:[vue(),plugin],server:{host:'127.0.0.1',port:0,strictPort:false}})
const require=createRequire(import.meta.url)
const {chromium}=require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
let browser,page,origin,failure
const pass=name=>{checks.push(name);console.log(`PASS ${name}`)}
const choose=async(label,option)=>{await page.getByRole('combobox',{name:label,exact:true}).click();await page.getByRole('option',{name:option,exact:true}).click()}
const row=index=>page.locator('.parameter-row').nth(index)
const input=(container,label)=>container.locator('label.field').filter({has:page.locator('span',{hasText:new RegExp(`^${label}$`)})}).locator('input,textarea')
const save=()=>page.locator('.editor-actions button.primary')
const disabled=async locator=>assert.equal(await locator.isDisabled(),true)
async function load(scenario){await page.goto(`${origin}/__parameters_fixture?scenario=${scenario}`);await page.waitForFunction(()=>window.fixture?.ready);await page.waitForFunction(()=>!document.querySelector('.editor-actions button.primary')?.disabled || document.body.textContent.includes('尚未加载所选实现'));await page.waitForTimeout(40)}
async function payload(){await save().click();const value=await page.evaluate(()=>window.fixture.payloads.at(-1));submittedPayloads.push({scenario:new URL(page.url()).searchParams.get('scenario'),payload:value});return value}
async function reviewRegression(name,run){try{await run();pass(name)}catch(error){reviewFailures.push({name,error:error.stack||String(error)});console.error(`FAIL ${name}: ${error.message}`);await page.screenshot({path:path.join(output,`review-failure-${reviewFailures.length}.png`),fullPage:true})}}
try{
  await server.listen();origin=`http://127.0.0.1:${server.httpServer.address().port}`
  browser=await chromium.launch({headless:true,executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'})
  const context=await browser.newContext({viewport:{width:1200,height:1000}});page=await context.newPage();page.setDefaultTimeout(10000)
  page.on('pageerror',error=>errors.push(error.message))
  await page.route('**/*',route=>new URL(route.request().url()).origin===origin?route.continue():route.abort())
  await reviewRegression('P2 主动恢复默认清除同Schema的无效JSON，普通切tab继续保护',async()=>{
    await load('search');await choose('参数模式','自定义参数')
    await page.getByText('高级 Schema JSON',{exact:true}).click();await page.locator('.parameter-json textarea').fill('{');await disabled(save())
    await page.getByRole('button',{name:'高级参数',exact:true}).click();assert.equal(await page.locator('.parameter-json textarea').inputValue(),'{');await disabled(save())
    await page.getByRole('button',{name:'基本信息与配置',exact:true}).click();assert.equal(await page.locator('.parameter-json textarea').inputValue(),'{');await disabled(save())
    await choose('参数模式','默认参数');assert.equal(await save().isEnabled(),true,'主动恢复默认必须清除无效Schema草稿并重新允许保存')
    assert.equal('inputSchema'in(await payload()).config,false)
    await choose('参数模式','自定义参数');assert.equal(await save().isEnabled(),true)
    assert.equal((await payload()).config.inputSchema.properties.query.type,'string')
  })
  await reviewRegression('P2 普通HTTP参数重命名同步下游映射，冲突不覆盖',async()=>{
    await load('http-mapped');await input(row(0),'参数名').fill('searchText');await input(row(0),'参数名').blur()
    const renamed=(await payload()).config
    assert.deepEqual(renamed.parameterMapping,{searchText:{name:'q',in:'query'}},'参数改名后提交映射键必须同步')
    assert.equal(renamed.inputSchema.properties.searchText.type,'string');assert.deepEqual(renamed.inputSchema.required,['searchText'])
    await load('http-mapped')
    const mapping=page.locator('label.field').filter({hasText:'参数传递映射 JSON'}).locator('textarea')
    const conflict={query:{name:'q',in:'query'},searchText:{name:'existing',in:'query'}}
    await mapping.fill(JSON.stringify(conflict));await input(row(0),'参数名').fill('searchText');await input(row(0),'参数名').blur()
    await disabled(save());assert.deepEqual(JSON.parse(await mapping.inputValue()),conflict)
    assert.match(await page.locator('.resource-form').innerText(),/映射.*query.*未对应/)
    await mapping.fill(JSON.stringify({searchText:conflict.searchText}));assert.deepEqual((await payload()).config.parameterMapping,{searchText:conflict.searchText})
  })
  await reviewRegression('P2 删除普通HTTP参数留下映射时阻止保存并可显式修正',async()=>{
    await load('http-mapped');await page.getByRole('button',{name:'移除参数 1',exact:true}).click()
    assert.equal(await save().isDisabled(),true,'删除参数后的悬空映射必须阻止保存')
    assert.match(await page.locator('.resource-form').innerText(),/映射.*query.*未对应/)
    const mapping=page.locator('label.field').filter({hasText:'参数传递映射 JSON'}).locator('textarea')
    assert.deepEqual(JSON.parse(await mapping.inputValue()),{query:{name:'q',in:'query'}})
    await mapping.fill('{}');const corrected=(await payload()).config
    assert.deepEqual(corrected.inputSchema.properties,{});assert.deepEqual(corrected.parameterMapping,{})
  })
  await reviewRegression('P2 高级Schema的patternProperties与扩展条件字段映射可原样保存',async()=>{
    await load('http')
    await page.getByText('高级 Schema JSON',{exact:true}).click()
    const advanced=page.locator('.parameter-json textarea')
    const pattern={type:'object',properties:{},patternProperties:{'^x_':{type:'string'}},additionalProperties:false,$defs:{kept:{type:'string'}},'x-vendor':{preserved:true}}
    await advanced.fill(JSON.stringify(pattern))
    const mapping=page.locator('label.field').filter({hasText:'参数传递映射 JSON'}).locator('textarea')
    const rules={x_region:{name:'area',in:'query'}}
    await mapping.fill(JSON.stringify(rules));assert.equal(await save().isEnabled(),true)
    const patterned=(await payload()).config
    assert.deepEqual(patterned.inputSchema,pattern);assert.deepEqual(patterned.parameterMapping,rules)
    const conditional={type:'object',properties:{},additionalProperties:true,if:{properties:{mode:{const:'region'}}},then:{properties:{x_region:{type:'string'}}},else:{properties:{x_region:{type:'string',description:'备用区域'}}},dependentSchemas:{mode:{properties:{x_region:{type:'string'}}}}}
    await advanced.fill(JSON.stringify(conditional));assert.equal(await save().isEnabled(),true)
    const conditionalSaved=(await payload()).config
    assert.deepEqual(conditionalSaved.inputSchema,conditional);assert.deepEqual(conditionalSaved.parameterMapping,rules)
  })
  if(reviewFailures.length)throw new Error(`${reviewFailures.length} 条前端审查回归失败，详见 report.json 的 reviewFailures`)
  if(!reviewOnly){
  await load('http')
  assert.equal(await page.evaluate(()=>window.fixture.guard.dirty()),false)
  assert.deepEqual((await payload()).config.inputSchema,schema)
  await input(row(0),'参数说明').fill('查询业务项目的搜索词')
  assert.equal((await payload()).config.inputSchema.properties.query['x-vendor'],'retained')
  await page.getByRole('button',{name:'添加参数',exact:true}).click();await disabled(save())
  await input(row(1),'参数名').fill('query');await disabled(save());assert.match(await page.locator('.parameter-errors').innerText(),/重复/)
  await input(row(1),'参数名').fill('limit');await input(row(1),'参数名').blur()
  await row(1).getByRole('combobox',{name:'类型',exact:true}).click();await page.getByRole('option',{name:'integer',exact:true}).click()
  await input(row(1),'默认值（JSON，可选）').fill('oops');await disabled(save())
  await input(row(1),'默认值（JSON，可选）').fill('3')
  await input(row(1),'最小值').fill('5');await disabled(save())
  await input(row(1),'最小值').fill('1');await input(row(1),'最大值').fill('10');await input(row(1),'枚举（JSON 数组，可选）').fill('[2,3]')
  const result=(await payload()).config.inputSchema
  assert.equal(result.properties.limit.default,3);assert.deepEqual(result.$defs,schema.$defs);assert.deepEqual(result['x-root'],schema['x-root'])
  await page.getByText('高级 Schema JSON',{exact:true}).click()
  const advanced=page.locator('.parameter-json textarea')
  await advanced.fill('{');await disabled(save());assert.equal(await page.evaluate(()=>window.fixture.guard.dirty()),true)
  await advanced.fill('{"type":"object","properties":{"same":{"type":"string"},"same":{"type":"integer"}}}');await disabled(save());assert.match(await page.locator('.parameter-errors').innerText(),/重复/)
  await advanced.fill(JSON.stringify(result));assert.equal(await save().isEnabled(),true)
  await page.getByRole('button',{name:'高级参数',exact:true}).click()
  const fullConfig=page.locator('label.field').filter({hasText:'完整资源配置'}).locator('textarea')
  await fullConfig.fill('{');await disabled(save())
  await page.getByRole('button',{name:'基本信息与配置',exact:true}).click();await disabled(save())
  await page.getByRole('button',{name:'高级参数',exact:true}).click();assert.equal(await fullConfig.inputValue(),'{')
  const repairedConfig={kind:'HTTP',method:'GET',url:'https://fixture.invalid/read',readOnly:true,inputSchema:result,headers:{},outputMapping:{},outputSchema:{},timeoutSeconds:30}
  await fullConfig.fill(JSON.stringify(repairedConfig));assert.equal(await save().isEnabled(),true)
  pass('HTTP参数增改、重复名、类型与范围、非法JSON和草稿保护')

  await load('search')
  assert.equal(await page.evaluate(()=>window.fixture.guard.dirty()),false)
  const defaultSaved=await payload();assert.equal('inputSchema'in defaultSaved.config,false)
  await choose('参数模式','自定义参数')
  let search=(await payload()).config
  assert.equal(search.inputSchema.properties.count.default,5);assert.equal(search.inputSchema.properties.count.maximum,5)
  await input(row(0),'参数名').fill('searchText');await input(row(0),'参数名').blur()
  search=(await payload()).config;assert.equal(search.body.queryInputField,'searchText');assert.deepEqual(search.inputSchema.required,['searchText'])
  await choose('服务商','自定义 HTTP 服务')
  await page.getByRole('button',{name:'添加参数',exact:true}).click();await input(row(2),'参数名').fill('region');await input(row(2),'参数名').blur()
  const mapping=page.locator('label.field').filter({hasText:'下游参数映射 JSON'}).locator('textarea')
  await mapping.fill(JSON.stringify({region:{name:'region_code',in:'body'}}))
  search=(await payload()).config;assert.deepEqual(search.parameterMapping.region,{name:'region_code',in:'body'});assert.equal(search.body.queryInputField,'searchText')
  const referenced={...search.inputSchema,$defs:{query:search.inputSchema.properties.searchText,count:search.inputSchema.properties.count},properties:{...search.inputSchema.properties,searchText:{$ref:'#/$defs/query'},count:{allOf:[{$ref:'#/$defs/count'}]}}}
  await page.getByText('高级 Schema JSON',{exact:true}).click();await page.locator('.parameter-json textarea').fill(JSON.stringify(referenced))
  search=(await payload()).config;assert.deepEqual(search.inputSchema,referenced)
  await mapping.fill(JSON.stringify({region:{name:'query',in:'body'}}));await disabled(save())
  await mapping.fill(JSON.stringify({region:{name:'region_code',in:'body'}}))
  await choose('服务商','Tavily');await disabled(save());assert.match(await page.locator('.web-search-editor').innerText(),/额外业务参数/)
  await choose('服务商','自定义 HTTP 服务')
  assert.deepEqual((await payload()).config.inputSchema,search.inputSchema)
  await mapping.fill('{}');await choose('参数模式','默认参数')
  const restored=(await payload()).config;assert.equal('inputSchema'in restored,false);assert.equal('queryInputField'in restored.body,false)
  pass('联网搜索默认不固化、显式自定义、角色重命名、映射冲突与provider保留')

  for(const scenario of ['search-null','search-empty']){
    await load(scenario);assert.equal(await page.evaluate(()=>window.fixture.guard.dirty()),false)
    assert.deepEqual((await payload()).config.inputSchema,scenario==='search-null'?null:{})
    await input(page.locator('.web-search-editor'),'最大结果数').fill('8')
    assert.equal(await input(row(1),'默认值（JSON，可选）').inputValue(),'8')
    assert.equal(await input(row(1),'最大值').inputValue(),'8')
    assert.deepEqual((await payload()).config.inputSchema,scenario==='search-null'?null:{})
  }
  await load('search-alias');assert.equal(await input(row(0),'参数名').inputValue(),'searchTerm')
  await choose('参数模式','自定义参数');assert.equal((await payload()).config.inputSchema.properties.searchTerm.type,'string')
  pass('null与空对象默认模式、动态最大值和已有角色名保持一致')

  for(const scenario of ['java','bound-script']){
    await load(scenario)
    assert.equal('inputSchema'in(await payload()).config,false)
    await choose('参数说明来源','自定义说明覆盖')
    assert.equal(await input(row(0),'参数名').getAttribute('readonly'),'')
    await input(row(0),'参数说明').fill('本次需要查询的业务条数')
    const overridden=(await payload()).config.inputSchema
    assert.equal(overridden.properties.count.description,'本次需要查询的业务条数');assert.equal(overridden.properties.count.default,5);assert.equal(overridden.properties.count.type,'integer')
    if(scenario==='java'){
      const config=(await payload()).config;config.inputSchema.properties.count.default=6
      await page.getByRole('button',{name:'高级参数',exact:true}).click()
      await page.locator('label.field').filter({hasText:'完整资源配置'}).locator('textarea').fill(JSON.stringify(config));await disabled(save())
      assert.match(await page.locator('.resource-form').innerText(),/参数结构必须与实现一致/)
      await page.getByRole('button',{name:'基本信息与配置',exact:true}).click()
    }
    await choose('参数说明来源','默认说明（沿用实现）');assert.equal('inputSchema'in(await payload()).config,false)
  }
  pass('固定Java和绑定脚本只编辑说明、完整保存覆盖并恢复默认')
  for(const scenario of ['missing-java','bound-script-use']){
    await load(scenario);assert.equal('inputSchema'in(await payload()).config,false)
    await page.getByRole('combobox',{name:'参数说明来源',exact:true}).click()
    assert.equal(await page.getByRole('option',{name:'自定义说明覆盖',exact:true}).getAttribute('aria-disabled'),'true')
    await page.keyboard.press('Escape')
  }
  await load('missing-java-override');await disabled(save());assert.match(await page.locator('.tool-parameters-editor').innerText(),/尚未加载/)
  await choose('参数说明来源','默认说明（沿用实现）');assert.equal('inputSchema'in(await payload()).config,false)
  pass('缺基准默认绑定可保存、仅显式覆盖受阻且可恢复默认，脚本使用发布契约')

  await load('script');await input(row(0),'参数说明').fill('脚本业务输入')
  assert.equal((await payload()).config.argumentsSchema.properties.query.description,'脚本业务输入')
  await page.evaluate(()=>{window.fixture.state.saving=true});await disabled(input(row(0),'参数说明'));await disabled(save())
  await page.evaluate(()=>{window.fixture.state.saving=false;window.fixture.state.readonly=true});assert.equal(await save().count(),0);await disabled(input(row(0),'参数说明'))
  pass('直接脚本参数表单和只读、保存中冻结')

  await load('search');await choose('参数模式','自定义参数')
  assert.equal(await page.locator('.resource-form').count(),1)
  assert.equal(await page.locator('.web-search-editor').count(),1)
  assert.equal(await page.locator('.tool-parameters-editor').count(),1)
  await fs.writeFile(path.join(output,'dom.json'),JSON.stringify(await page.evaluate(()=>({text:document.body.innerText,forms:document.querySelectorAll('form').length})),null,2))
  await page.setViewportSize({width:375,height:900})
  await page.locator('.tool-parameters-editor').screenshot({path:path.join(output,'parameters-mobile.png')})
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth>innerWidth),false)
  await page.setViewportSize({width:1200,height:1000});await page.locator('.tool-parameters-editor').screenshot({path:path.join(output,'parameters-desktop.png')})
  pass('375px响应式布局无横向溢出')
  }
  assert.deepEqual(errors,[]);assert.deepEqual(unexpected,[])
  assert.deepEqual(await hashes(),before)
  pass('只使用fixture API、没有浏览器异常、验证源码状态稳定')
  console.log(`TOOL_PARAMETERS_BROWSER_PASSED ${checks.length}`)
}catch(error){failure=error.stack||String(error);console.error(failure);if(page)await page.screenshot({path:path.join(output,'failure.png'),fullPage:true}).catch(()=>{});process.exitCode=1}
finally{await fs.writeFile(path.join(output,'report.json'),JSON.stringify({checks,errors,unexpected,requests,reviewFailures,failure,before,after:await hashes()},null,2));await fs.writeFile(path.join(root,'evidence/tool-parameters-20261028/ui-payloads.json'),JSON.stringify({source:'ResourceEditor submit events captured in an isolated browser fixture; synthetic data only',payloads:submittedPayloads},null,2));await browser?.close();await server.close()}
