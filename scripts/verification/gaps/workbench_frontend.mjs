/** 直接执行当前 Vue setup 中的局部逻辑，验证真实表单、向导、规则匹配与画布历史。 */
import fs from 'node:fs'
import path from 'node:path'
import vm from 'node:vm'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import { webcrypto } from 'node:crypto'
import { parseSchemaInput, schemaDefaults, schemaError, serializeSchemaInput } from '../../../web/src/lib/schemaInput.mjs'
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const require = createRequire(path.join(root, 'web/package.json'))
const ts = require('typescript'), vue = require('vue'), { parse } = require('@vue/compiler-sfc')
const { compile } = require('@vue/compiler-dom')
const output = path.join(root, 'evidence/gaps/workbench')
fs.mkdirSync(output, { recursive: true })
const checks = []
function check(name, valid) { checks.push({ name, passed: !!valid }); if (!valid) throw Error(name); console.log('PASS', name) }

/** 去除外部导入后执行实际setup，API仅替换为记录调用的隔离桩，不写数据库。 */
function setup(name, folder='views', props={}, overrides={}) {
  const source = fs.readFileSync(path.join(root, 'web/src',folder, name+'.vue'), 'utf8')
  let script = parse(source).descriptor.scriptSetup.content
  const ast = ts.createSourceFile(name+'.ts', script, ts.ScriptTarget.Latest, true)
  for (const node of [...ast.statements].reverse()) if (ts.isImportDeclaration(node)) script = script.slice(0,node.getFullStart())+script.slice(node.end)
  const reactiveProps=vue.reactive(props)
  const requests = [], context = vm.createContext({
    ...vue, Date, Map, Set, JSON, Object, String, Number, Math, Array, Promise, structuredClone, crypto: webcrypto,
    AbortController, setTimeout, clearTimeout, window: { confirm:()=>true, addEventListener(){}, removeEventListener(){}, matchMedia:()=>({matches:false}) },
    useRoute:()=>overrides.route || {query:{}},useRouter:()=>({replace(value){requests.push({navigation:value})},push(value){requests.push({navigation:value})}}),onMounted(){},onBeforeUnmount(){},onBeforeRouteLeave(){},
    defineProps:()=>reactiveProps,defineEmits:()=>((event,value)=>{requests.push({event,value});if(event==='update:modelValue')reactiveProps.modelValue=value}),
    useLoad:()=>({data:vue.ref([]),loading:vue.ref(false),error:vue.ref(''),reload:async()=>{}}),
    api:async(url,method,data)=>{requests.push({url,method,data});if(overrides.api)return overrides.api(url,method,data);if(url==='/sessions'&&method==='POST')return {id:'session-1'};if(url.startsWith('/resources/')&&method==='PUT')return {id:url.split('/')[2],actions:['EDIT'],...data};return []},
    stream:async(url,method,data,consume,signal)=>{requests.push({url,method,data});if(overrides.stream)return overrides.stream(url,method,data,consume,signal)},visibleResources:async()=>[],report:error=>{throw error},toast(){},
    can:(item,action)=>item?.actions?.includes(action),state:{actor:{displayName:'验证用户'}},pendingInteractions:()=>[],
    parseSchemaInput,schemaDefaults,schemaError,serializeSchemaInput,typeLabel:type=>type,
    formatDate:value=>value,pretty:value=>JSON.stringify(value),shortId:value=>value?.slice(0,8),copy(){},upload(){}
  })
  vm.runInContext(ts.transpileModule(script,{compilerOptions:{target:ts.ScriptTarget.ES2022,module:ts.ModuleKind.None}}).outputText,context)
  return { run: code=>vm.runInContext(code,context), requests }
}
let exit=0,error
try {
  const schema={type:'object',required:['topic','count'],additionalProperties:false,properties:{topic:{type:'string',minLength:1},count:{type:'integer',minimum:1},enabled:{type:'boolean',default:false},labels:{type:'array',items:{type:'string'}}}}
  check('schema-default-keeps-false',schemaDefaults(schema).enabled===false)
  check('schema-missing-required-rejected',schemaError({},schema).includes('topic'))
  check('schema-preserves-types',!schemaError(parseSchemaInput('{"topic":"月报","count":2,"enabled":false,"labels":["A"]}',schema),schema))
  check('schema-explicit-unknown-field-rejected',schemaError({topic:'月报',count:2,extra:true},schema).includes('extra'))
  check('schema-unknown-field-allowed-without-rule',!schemaError({topic:'月报',count:2,extra:true},{...schema,additionalProperties:true}))
  check('schema-integer-and-array-validation',!!schemaError({topic:'月报',count:1.5},schema)&&!!schemaError({topic:'月报',count:2,labels:[1]},schema))
  check('string-schema-free-text-retained',parseSchemaInput('原始文本',{type:'string'})==='原始文本')
  check('nullable-string-schema-retains-text',parseSchemaInput('原始文本',{type:['null','string']})==='原始文本')
  const form=setup('SchemaInputForm','components',{schema,modelValue:'{"topic":"保留主题","count":2,"enabled":false}'})
  await vue.nextTick()
  check('schema-form-retains-explicit-existing-values',form.run("values.value.topic==='保留主题'&&values.value.count===2&&values.value.enabled===false"))
  form.run("updateField({name:'count',type:'integer'},{target:{value:'3'}})");await vue.nextTick()
  check('schema-form-emits-string-with-number',form.run("JSON.parse(props.modelValue).count===3"))
  form.run("updateField({name:'count',type:'integer'},{target:{value:''}})");await vue.nextTick()
  check('schema-form-clear-required-disables-input',form.run("error.value.includes('count')"))
  form.run("updateField({name:'labels',type:'array'},{target:{value:'[bad'}})");await vue.nextTick()
  check('schema-form-invalid-nested-json-does-not-submit',form.run("!!rawErrors.value.labels&&!!error.value"))
  const schedules=setup('SchedulesView')
  check('daily-cron',schedules.run("schedulePlan('DAILY','09:05',1,1,1).cron")==='0 5 9 * * *')
  check('weekly-cron',schedules.run("schedulePlan('WEEKLY','18:30',7,1,1).cron")==='0 30 18 * * 7')
  check('monthly-cron',schedules.run("schedulePlan('MONTHLY','08:00',1,31,1).cron")==='0 0 8 31 * *')
  check('every-n-hours-interval',schedules.run("schedulePlan('HOURS','09:00',1,1,6).intervalSeconds")===21600)
  check('custom-cron-stays-custom',schedules.run("schedulePlan('CRON','09:00',1,1,1).kind")==='CRON')
  check('hourly-invalid-rejected',schedules.run("(()=>{try{schedulePlan('HOURS','09:00',1,1,0);return false}catch{return true}})()"))
  check('statistics-from-real-records',schedules.run("JSON.stringify(triggerStatistics([{createdAt:'2026-10-23T12:00:00',status:'COMPLETED'},{createdAt:'2026-10-23T12:01:00',status:'FAILED'},{createdAt:'2026-10-23T12:02:00',status:'SKIPPED_OVERLAP'},{createdAt:'2026-10-22T12:00:00',status:'COMPLETED'}],new Date('2026-10-23T15:00:00')))")==='{"count":3,"rate":"50%","finished":2}')
  schedules.run("readPlan({kind:'CRON',cron:'0 15 10 * * 2'})")
  check('saved-weekly-cron-restores-wizard',schedules.run("planMode.value==='WEEKLY'&&weekDay.value===2&&planTime.value==='10:15'"))
  const strictSchema={type:'object',required:['topic'],additionalProperties:false,properties:{topic:{type:'string',minLength:1}}}
  schedules.run(`resources.value=[{id:'strict',invocation:{inputSchema:${JSON.stringify(strictSchema)}}},{id:'counter',invocation:{inputSchema:{type:'object',additionalProperties:false,properties:{count:{type:'integer',default:3}}}}},{id:'free'}];edit()`)
  check('new-schedule-uses-strict-schema-defaults',schedules.run("taskInput.value==='{}'&&!Object.hasOwn(form.value.parameters,'input')"))
  const strictForm=setup('SchemaInputForm','components',{schema:strictSchema,modelValue:schedules.run('taskInput.value')})
  strictForm.run("updateField({name:'topic',type:'string'},{target:{value:'月报'}})");await vue.nextTick()
  schedules.run(`taskInput.value=${JSON.stringify(strictForm.run('props.modelValue'))};inputValid.value=${!strictForm.run('error.value')}`)
  await schedules.run('save()')
  check('strict-schema-schedule-saves-filled-topic-without-hidden-input',schedules.requests.some(item=>item.method==='POST'&&item.url==='/schedules'&&JSON.stringify(item.data.parameters)==='{"topic":"月报"}'))
  schedules.run("edit({id:'existing',resourceId:'strict',kind:'INTERVAL',intervalSeconds:3600,parameters:{topic:'原主题',extra:'显式保留'}})")
  check('editing-schedule-retains-explicit-parameters',schedules.run("JSON.parse(taskInput.value).topic==='原主题'&&JSON.parse(taskInput.value).extra==='显式保留'&&!inputValid.value"))
  schedules.run("form.value.resourceId='counter';resetTaskInput()")
  check('switching-schedule-entry-uses-new-contract',schedules.run("JSON.stringify(form.value.parameters)==='{\"count\":3}'&&taskInput.value==='{\"count\":3}'&&inputValid.value"))
  schedules.run("form.value.resourceId='free';resetTaskInput()")
  check('switching-schedule-to-free-text-restores-input-contract',schedules.run("taskInput.value==='{\"input\":\"\"}'&&form.value.parameters.input===''"))
  const bench=setup('WorkbenchView')
  bench.run("resources.value=[{id:'a',type:'AGENT',name:'财务月报',description:'汇总资金',tags:['月报'],publishedVersion:1,status:'PUBLISHED',actions:['USE'],invocation:{inputSchema:{}}},{id:'b',type:'WORKFLOW',name:'合同分析',description:'分析条款',publishedVersion:1,status:'PUBLISHED',actions:['USE']},{id:'draft',type:'AGENT',name:'财务月报',publishedVersion:0,status:'DRAFT'}];runs.value=[{resourceId:'a'},{resourceId:'a'},{resourceId:'b'}]")
  check('frequent-counts-only-actual-owned-runs',bench.run("frequent.value[0].id==='a'&&frequent.value[0].runCount===2&&frequent.value[1].runCount===1"))
  check('rule-matching-uses-published-metadata',bench.run("recommendResources('请生成财务月报',resources.value)[0].item.id==='a'&&recommendResources('财务月报',resources.value).every(item=>item.item.id!=='draft')"))
  check('no-match-does-not-guess',bench.run("recommendResources('zzzz',resources.value).length===0"))
  bench.run("input.value='请生成财务月报';autoMatch.value=true")
  await bench.run('submit()')
  check('unique-rule-auto-matches-and-runs',bench.requests.some(item=>item.url?.includes('/runs')&&item.data?.resourceId==='a'))
  check('automatic-match-reason-is-visible',bench.run("matchReason.value.includes('月报')"))
  bench.run("resources.value.push({...resources.value[0],id:'tie'});selectedResource.value='';input.value='财务月报';activeRun.value=undefined")
  const count=bench.requests.length;await bench.run('submit()')
  check('tied-rule-requires-user-choice',bench.requests.length===count&&bench.run("selectedResource.value===''") )
  bench.run("selectedResource.value='explicit-unknown';input.value='财务月报'");await bench.run('submit()')
  check('explicit-resource-is-never-fallback',bench.requests.some(item=>item.url?.includes('/runs')&&item.data?.resourceId==='explicit-unknown'))
  let releaseNewSession
  const newSessionResponse=new Promise(resolve=>{releaseNewSession=resolve})
  const lateNew=setup('WorkbenchView','views',{}, {api:(url,method)=>url==='/sessions'&&method==='POST'?newSessionResponse:[]})
  lateNew.run("selectedResource.value='original';input.value='原始任务'")
  const newPending=lateNew.run('submit()');await vue.nextTick()
  lateNew.run("newSession();selectedResource.value='next';input.value='下一条任务'")
  releaseNewSession({id:'late-new'});await newPending
  check('late-session-creation-does-not-overwrite-new-conversation',lateNew.run("!session.value&&selectedResource.value==='next'&&input.value==='下一条任务'&&historyMessages.value.length===0"))
  check('late-session-creation-does-not-start-run-after-new-conversation',!lateNew.requests.some(item=>item.url?.includes('/runs')&&item.method==='POST'))
  check('late-session-creation-does-not-rewrite-new-route',!lateNew.requests.some(item=>item.navigation?.query?.session==='late-new'))
  let releaseHistorySession
  const historyResponse=new Promise(resolve=>{releaseHistorySession=resolve})
  const lateHistory=setup('WorkbenchView','views',{}, {api:(url,method)=>url==='/sessions'&&method==='POST'?historyResponse:url==='/sessions/history/messages'?[{id:'old-message',role:'assistant',content:'既有历史'}]:[]})
  lateHistory.run("selectedResource.value='original';input.value='原始任务'")
  const historyPending=lateHistory.run('submit()');await vue.nextTick()
  await lateHistory.run("selectSession({id:'history',agentId:'history-resource'})")
  lateHistory.run('connected.value=true')
  releaseHistorySession({id:'late-history'});await historyPending
  check('late-session-creation-preserves-selected-history',lateHistory.run("session.value.id==='history'&&selectedResource.value==='history-resource'&&historyMessages.value[0].content==='既有历史'&&connected.value"))
  check('late-session-creation-does-not-start-run-in-selected-history',!lateHistory.requests.some(item=>item.url?.includes('/runs')&&item.method==='POST'))
  let releaseSnapshot
  const snapshotResponse=new Promise(resolve=>{releaseSnapshot=resolve}), snapshotRoute={query:{debug:'true'}}
  const fixedSubmit=setup('WorkbenchView','views',{}, {route:snapshotRoute,api:(url,method)=>url==='/sessions'&&method==='POST'?snapshotResponse:[]})
  fixedSubmit.run("selectedResource.value='fixed-resource';input.value='固定任务';attachments.value=[{id:'fixed-file'}]")
  const fixedPending=fixedSubmit.run('submit()');await vue.nextTick()
  fixedSubmit.run("selectedResource.value='changed-resource';input.value='后改任务';attachments.value=[{id:'changed-file'}]");snapshotRoute.query.debug='false'
  releaseSnapshot({id:'fixed-session'});await fixedPending
  check('submit-snapshot-retains-original-resource-input-files-and-debug',fixedSubmit.requests.some(item=>item.url==='/sessions/fixed-session/runs'&&item.data.resourceId==='fixed-resource'&&item.data.input==='固定任务'&&item.data.attachmentIds[0]==='fixed-file'&&item.data.debug===true))
  let releaseStream, oldConsume, oldSignal
  const oldStream=new Promise(resolve=>{releaseStream=resolve})
  const background=setup('WorkbenchView','views',{}, {stream:(url,method,data,consume,signal)=>{oldConsume=consume;oldSignal=signal;return oldStream}})
  background.run("session.value={id:'background-session'};selectedResource.value='original';input.value='后台任务'")
  const streamPending=background.run('submit()');await vue.nextTick()
  background.run('newSession()');oldConsume({runId:'background-run',sequence:1,type:'run.started',payload:{}});releaseStream();await streamPending
  check('switched-conversation-ignores-late-old-run-events',background.run('events.value.length===0&&!activeRun.value&&!connected.value'))
  check('switching-conversation-closes-observer-without-cancelling-backend',oldSignal.aborted&&!background.requests.some(item=>item.url?.endsWith('/cancel')))
  const canvas=setup('WorkflowView')
  canvas.run("flows.value=[{id:'flow-1',name:'初始流程',description:'原描述',config:{nodes:[{id:'s',type:'START',position:{x:100,y:100},config:{},inputMap:{}},{id:'e',type:'END',position:{x:500,y:100},config:{},inputMap:{}}],edges:[{id:'edge-1',source:'s',target:'e'}]},bindings:['removed-node-dependency','manual-dependency'],explicitBindings:['manual-dependency'],actions:['EDIT']}];selected.value='flow-1';loadFlow()")
  await vue.nextTick()
  check('loaded-canvas-is-clean',canvas.run('!dirty.value'))
  canvas.run("drag={id:'s'};definition.value.nodes[0].position={x:160,y:120}");await vue.nextTick()
  check('drag-is-one-history-action',canvas.run('history.value.length===1&&dirty.value'))
  canvas.run('dragEnd()');await vue.nextTick()
  check('drag-end-recorded',canvas.run('history.value.length===2'))
  canvas.run("selectedEdgeId.value='edge-1';edge.value.style.type='elbow';edge.value.style.color='#112233';edge.value.style.dashed=true");await vue.nextTick()
  canvas.run('restoreHistory(-1)');await vue.nextTick()
  check('undo-restores-edge-configuration',canvas.run("definition.value.edges[0].style.type==='bezier'&&!definition.value.edges[0].style.dashed"))
  canvas.run('restoreHistory(1)');await vue.nextTick()
  check('redo-restores-edge-configuration',canvas.run("definition.value.edges[0].style.color==='#112233'&&definition.value.edges[0].style.dashed"))
  canvas.run("basicInfo.value.name='新名称';basicInfo.value.description='新描述';definition.value.contextVariables={region:'华南'};definition.value.maxParallel=8");await vue.nextTick()
  check('metadata-context-and-parallel-mark-dirty',canvas.run('dirty.value'))
  canvas.run('clearCanvas()');await vue.nextTick();canvas.run('restoreHistory(-1)');await vue.nextTick()
  check('clear-is-recoverable',canvas.run("definition.value.nodes.length===2&&definition.value.contextVariables.region==='华南'&&basicInfo.value.name==='新名称'"))
  await canvas.run('save()')
  check('save-sends-metadata-context-parallel',canvas.requests.some(item=>item.method==='PUT'&&item.data.name==='新名称'&&item.data.config.maxParallel===8&&item.data.config.contextVariables.region==='华南'))
  check('canvas-save-retains-only-explicit-binding-contract',canvas.requests.some(item=>item.method==='PUT'&&!Object.hasOwn(item.data,'bindings')&&JSON.stringify(item.data.explicitBindings)==='["manual-dependency"]'))
  check('save-captures-clean-snapshot',canvas.run('!dirty.value'))
  canvas.run("editorValidity('context',false)")
  check('invalid-json-marks-unsaved',canvas.run('dirty.value'))
  canvas.run('closeSettings()')
  check('closing-discards-invalid-local-json',canvas.run('!dirty.value'))
  canvas.run("openAdvanced();advancedDefinition.value.maxParallel=6")
  check('advanced-json-is-isolated-before-apply',canvas.run('definition.value.maxParallel===8&&!dirty.value'))
  canvas.run('applyAdvanced()');await vue.nextTick()
  check('advanced-json-enters-history-on-apply',canvas.run('definition.value.maxParallel===6&&dirty.value'))
  canvas.run('restoreHistory(-1)');await vue.nextTick()
  check('advanced-json-undo-restores-saved-state',canvas.run('definition.value.maxParallel===8&&!dirty.value'))
  canvas.run("openAdvanced();advancedDefinition.value={nodes:[{id:'s',type:'START'},{id:'c',type:'CONDITION'},{id:'e',type:'END'}],edges:[{id:'sc',source:'s',target:'c'},{id:'ce',source:'c',target:'e',condition:'true'}]};applyAdvanced()")
  await vue.nextTick()
  check('advanced-dag-without-positions-gets-shared-canvas-defaults',canvas.run('definition.value.nodes[0].position.x===100&&definition.value.nodes[1].position.x===370&&definition.value.nodes[2].position.x===640&&definition.value.nodes.every(item=>item.config&&item.inputMap)'))
  check('advanced-dag-without-positions-draws-finite-edge-path',canvas.run("edgePath(definition.value.edges[1]).startsWith('M 590 160')&&!edgePath(definition.value.edges[1]).includes('NaN')"))
  // 编译并执行当前模板中的条件标签，覆盖真实渲染表达式而非源码字符串断言。
  const template=parse(fs.readFileSync(path.join(root,'web/src/views/WorkflowView.vue'),'utf8')).descriptor.template.content
  const label=template.match(/<text v-if="item.condition"[\s\S]*?<\/text>/)?.[0]
  if(!label)throw Error('conditional edge label template missing')
  const renderCode=compile(label,{mode:'function',expressionPlugins:['typescript']}).code
  const renderLabel=new Function('Vue',ts.transpileModule(renderCode,{compilerOptions:{target:ts.ScriptTarget.ES2022}}).outputText)(vue)
  const renderedLabel=renderLabel(canvas.run('({definition:definition.value,position,item:definition.value.edges[1]})'),[])
  check('positionless-conditional-dag-label-template-renders',renderedLabel.type==='text'&&renderedLabel.props.x===605&&renderedLabel.props.y===148&&renderedLabel.children==='true')
} catch(cause) { exit=1;error=cause.stack;console.error(error) }
fs.writeFileSync(path.join(output,'frontend-result.json'),JSON.stringify({command:'node scripts/verification/gaps/workbench_frontend.mjs',exitCode:exit,checks,error},null,2)+'\n')
console.log(`WORKBENCH_FRONTEND_${exit?'FAILED':'PASSED'} checks=${checks.length}`)
process.exit(exit)
