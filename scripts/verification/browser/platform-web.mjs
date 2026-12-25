/** 真实浏览器验收：操作本地平台页面并保存截图，不伪造后端响应或模型结果。 */
import { createRequire } from 'node:module'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const output = path.join(root, 'evidence/acceptance/browser')
await fs.mkdir(output, { recursive: true })
const health = await fetch('http://127.0.0.1:18080/api/health').catch(() => null)
if (!health?.ok) { console.error('BROWSER_BLOCKED: backend /api/health unavailable'); process.exit(2) }
const context = await chromium.launchPersistentContext(path.join(root,'web/node_modules/.cache/acceptance-browser'), { executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome', headless: true, chromiumSandbox: true, viewport: { width:1440,height:1000 }, locale:'zh-CN', downloadsPath: path.join(output,'downloads') })
const page = context.pages()[0] || await context.newPage()
page.setDefaultTimeout(10000)
const errors=[], failedRequests=[],results=[]
page.on('pageerror', error=>errors.push(error.message))
page.on('response', response=>{ if(response.status()>=400 && response.url().includes('/api/')) failedRequests.push({url:new URL(response.url()).pathname,status:response.status()}) })
const stamp = Date.now().toString().slice(-7), name=`浏览器验收-${stamp}`
const record = async (title,task) => { try { await task(); results.push({title,status:'PASS'}); console.log(`PASS ${title}`) } catch(error) {results.push({title,status:'FAIL',message:error.message});console.log(`FAIL ${title}: ${error.message}`);await page.screenshot({path:path.join(output,`failure-${results.length}.png`),fullPage:true}).catch(()=>{})} }
const shot = async name => { await page.screenshot({path:path.join(output,`${name}.png`),fullPage:true}) }
const dialog=()=>page.getByRole('dialog').last()
// 维护组织异步加载完成后再提交，避免自动化抢在表单选项前点击。
const saveDraft=async()=>{const modal=dialog();await modal.getByLabel('维护组织').selectOption('group');await modal.getByRole('button',{name:'保存草稿',exact:true}).click();await modal.waitFor({state:'hidden'})}
// 建立独立验收夹具仍走真实 API，不替换任何业务响应。
const api=async(url,method='GET',data)=>{const response=await context.request.fetch(`http://127.0.0.1:15173/api${url}`,{method,data});if(!response.ok())throw Error(`${method} ${url}: ${response.status()} ${await response.text()}`);const text=await response.text();try{return text?JSON.parse(text):undefined}catch{return text}}
const assert= (condition,message)=>{if(!condition)throw Error(message)}
let publishedFlow
try {
  await page.goto('http://127.0.0.1:15173',{waitUntil:'networkidle',timeout:30000})
  await record('显式模拟登录',async()=>{
    if(await page.getByText('选择模拟身份').isVisible().catch(()=>false)) {await page.locator('.login-card select').selectOption('admin');await page.getByRole('button',{name:'进入工作空间',exact:true}).click()}
    await page.locator('.app-shell').waitFor();await shot('01-workbench-desktop')
  })
  for(const [route,title,file] of [['/resources','资源与应用','02-resources'],['/knowledge','知识中心','03-knowledge'],['/graphs','知识图谱','04-graphs'],['/workflows','流程画布','05-workflows'],['/schedules','自动化任务','06-schedules'],['/files','文件与成果','07-files'],['/organization','组织与授权','08-organization'],['/operations','运行与治理','09-operations'],['/personal','个人中心','10-personal']]) {
    await record(`路由${route}`,async()=>{await page.goto(`http://127.0.0.1:15173${route}`,{waitUntil:'networkidle'});await page.getByRole('heading',{name:title,exact:true}).first().waitFor();await shot(file)})
  }
  await record('资源草稿创建与配置',async()=>{
    await page.goto('http://127.0.0.1:15173/resources',{waitUntil:'networkidle'})
    await page.getByRole('button',{name:'新建资源',exact:true}).click()
    await dialog().getByLabel('资源名称').fill(name)
    await dialog().getByLabel('资源说明').fill('由真实浏览器验收创建的草稿，不代表模型已配置或完成执行。')
    await saveDraft()
    await page.getByRole('heading',{name,exact:true}).waitFor()
    const card=page.locator('.resource-card').filter({has:page.getByRole('heading',{name,exact:true})})
    await card.getByRole('button',{name:'配置',exact:true}).click();await dialog().getByLabel('资源名称').waitFor();await shot('11-resource-editor');await dialog().getByRole('button',{name:'取消',exact:true}).click()
    await card.getByRole('button',{name:'收藏',exact:true}).click()
    await page.reload({waitUntil:'networkidle'});await page.locator('.resource-card').filter({has:page.getByRole('heading',{name,exact:true})}).locator('.favorite-button.favorited').waitFor()
  })
  await record('资源授权默认SELF与指定人员',async()=>{
    await page.goto('http://127.0.0.1:15173/organization',{waitUntil:'networkidle'});await page.getByRole('button',{name:'分配资源',exact:true}).first().click()
    const modal=dialog();await modal.getByLabel('选择已有资源').selectOption({label:`${name} · 智能体`})
    const self=modal.locator('input[type=radio][value=SELF]');if(!await self.isChecked())throw Error('默认不是SELF')
    await shot('12-grant-default-self');await modal.getByLabel('分配对象').selectOption('USER');await modal.getByLabel(/^人员/).selectOption('alice');await modal.getByRole('button',{name:'确认分配',exact:true}).click();await modal.waitFor({state:'hidden'});await page.getByRole('button',{name:'资源授权记录',exact:true}).click();await shot('13-grants')
  })
  await record('个人记忆显式保存与更正',async()=>{
    await page.goto('http://127.0.0.1:15173/personal',{waitUntil:'networkidle'});await page.getByRole('button',{name:'显式保存记忆',exact:true}).click();await dialog().getByLabel('记忆内容').fill(`${name}：工作回答需要保留来源。`);await dialog().getByLabel('标签').fill('浏览器验收,偏好');await dialog().getByRole('button',{name:'保存记忆',exact:true}).click();await page.getByText(`${name}：工作回答需要保留来源。`,{exact:true}).waitFor();await shot('14-personal-memory');const card=page.locator('.memory-card').filter({has:page.getByText(`${name}：工作回答需要保留来源。`,{exact:true})});await card.getByRole('button',{name:'更正',exact:true}).click();await dialog().getByLabel('记忆内容').fill(`${name}：工作回答需要保留来源与日期。`);await dialog().getByRole('button',{name:'保存记忆',exact:true}).click();await page.getByText(`${name}：工作回答需要保留来源与日期。`,{exact:true}).waitFor()
  })
  await record('真实文件上传与预览入口',async()=>{
    await page.goto('http://127.0.0.1:15173/files',{waitUntil:'networkidle'});await page.locator('input[type=file]').setInputFiles({name:`${name}.txt`,mimeType:'text/plain',buffer:Buffer.from('浏览器验收文件。用于验证文件上传、列表、预览和下载。')});await page.getByText(`${name}.txt`,{exact:true}).waitFor();const row=page.locator('tr').filter({has:page.getByText(`${name}.txt`,{exact:true})});await row.getByRole('button',{name:'预览',exact:true}).click();await dialog().locator('iframe').waitFor();await shot('15-file-preview');await dialog().getByRole('button',{name:'关闭',exact:true}).click()
  })
  await record('图谱创建与实体关系编辑',async()=>{
    await page.goto('http://127.0.0.1:15173/graphs',{waitUntil:'networkidle'});await page.getByRole('button',{name:'新建图谱',exact:true}).click();await dialog().getByLabel('资源名称').fill(`${name}-图谱`);await saveDraft();await page.getByRole('button',{name:'实体与关系',exact:true}).click();await page.getByRole('button',{name:'添加实体',exact:true}).click();await dialog().getByLabel('实体名称').fill(`${name}-甲`);await dialog().getByRole('button',{name:'保存实体',exact:true}).click();await page.getByText(`${name}-甲`,{exact:true}).waitFor();await page.getByRole('button',{name:'添加实体',exact:true}).click();await dialog().getByLabel('实体名称').fill(`${name}-乙`);await dialog().getByRole('button',{name:'保存实体',exact:true}).click();await page.getByText(`${name}-乙`,{exact:true}).waitFor();await page.getByRole('button',{name:'添加关系',exact:true}).click();await dialog().getByLabel('终点实体').selectOption({label:`${name}-乙`});await dialog().getByRole('button',{name:'保存关系',exact:true}).click();await dialog().waitFor({state:'hidden'});await page.getByRole('button',{name:'可视化探索',exact:true}).click();await page.locator('.graph-node').first().waitFor();await shot('16-graph-populated')
  })
  await record('流程画布节点连线与保存',async()=>{
    await page.goto('http://127.0.0.1:15173/workflows',{waitUntil:'networkidle'});await page.getByRole('button',{name:'新建流程',exact:true}).first().click();await dialog().getByLabel('资源名称').fill(`${name}-流程`);await saveDraft();await page.locator('.canvas-toolbar strong').filter({hasText:`${name}-流程`}).waitFor();await page.locator('.workflow-node').filter({hasText:'开始'}).getByRole('button',{name:'从开始开始连线',exact:true}).click();await page.locator('.workflow-node').filter({hasText:'结束'}).getByRole('button',{name:'连接到结束',exact:true}).click();await page.locator('.canvas-toolbar').getByRole('button',{name:'保存',exact:true}).click();await page.getByText('流程草稿已保存',{exact:true}).waitFor();await shot('17-workflow-connected');await page.reload({waitUntil:'networkidle'});await page.locator('.page-heading select').selectOption({label:`${name}-流程`});await page.locator('.workflow-edges .workflow-edge').first().waitFor({state:'attached'});await page.getByRole('button',{name:'发布版本',exact:true}).click();await page.getByText('流程已发布',{exact:true}).waitFor()
  })
  await record('知识空间创建与真实文档入库',async()=>{
    await page.goto('http://127.0.0.1:15173/knowledge',{waitUntil:'networkidle'});await page.getByRole('button',{name:'新建知识空间',exact:true}).click();await dialog().getByLabel('资源名称').fill(`${name}-知识`);await saveDraft();await page.getByRole('heading',{name:`${name}-知识`,exact:true}).waitFor();await page.locator('input[type=file]').setInputFiles({name:`${name}-知识.txt`,mimeType:'text/plain',buffer:Buffer.from('深圳能源是一家能源企业。本材料仅供浏览器入库验收。')});await page.getByText(`${name}-知识.txt`,{exact:true}).waitFor();await page.getByRole('button',{name:/处理任务/}).click();await shot('20-knowledge-jobs');await page.getByRole('button',{name:'检索调试',exact:true}).click();await page.getByLabel('检索问题').fill('深圳能源');await shot('21-knowledge-search-form')
  })
  await record('发布工作流真实SSE运行',async()=>{
    await page.goto('http://127.0.0.1:15173/workbench',{waitUntil:'networkidle'});await page.getByRole('combobox',{name:'选择智能体或流程'}).selectOption({label:`${name}-流程 · 流程`});await page.getByRole('textbox',{name:'任务输入'}).fill('执行浏览器验收的开始至结束流程');await page.getByRole('button',{name:'发送任务',exact:true}).click();await page.locator('.message-author .badge').filter({hasText:'已完成'}).waitFor({timeout:30000});await shot('22-real-workflow-run')
  })
  await record('并行人工节点逐项结构化响应与恢复用户问题',async()=>{
    const config={nodes:[{id:'start',type:'START'},{id:'fork',type:'PARALLEL'},{id:'human_a',type:'HUMAN',config:{prompt:'请确认批准甲',fields:[{name:'approved',label:'批准甲',type:'boolean',required:true}]}},{id:'human_b',type:'HUMAN',config:{prompt:'请确认批准乙',fields:[{name:'approved',label:'批准乙',type:'boolean',required:true}]}},{id:'join',type:'JOIN'},{id:'end',type:'END',inputMap:{first:'${nodes.human_a.output.approved}',second:'${nodes.human_b.output.approved}'}}],edges:[['start','fork'],['fork','human_a'],['fork','human_b'],['human_a','join'],['human_b','join'],['join','end']].map(([source,target],index)=>({id:`edge-${index}`,source,target}))}
    const resource=await api('/resources','POST',{type:'WORKFLOW',name:`${name}-并行人工`,ownerOrgId:'group',config,bindings:[]});await api(`/resources/${resource.id}/publish`,'POST')
    await page.goto(`http://127.0.0.1:15173/workbench?resource=${resource.id}`,{waitUntil:'networkidle'});const question=`${name}-人工问题必须保留`;await page.getByRole('textbox',{name:'任务输入'}).fill(question);await page.getByRole('button',{name:'发送任务',exact:true}).click();await page.getByText('待补充 2 项',{exact:true}).waitFor();await page.getByRole('button',{name:'human_b',exact:true}).click();await page.getByLabel('批准乙').check();const sent=page.waitForRequest(request=>request.url().includes('/responses')&&request.method()==='POST');await page.getByRole('button',{name:'提交本项并继续',exact:true}).click();assert((await sent).postDataJSON().response.approved===true,'响应没有提交布尔对象');await page.getByText('请确认批准甲',{exact:true}).waitFor();assert(await page.locator('.interaction-card').count()===1,'回答乙后甲没有保留');await page.getByLabel('批准甲').check();await page.getByRole('button',{name:'提交本项并继续',exact:true}).click();await page.locator('.message-author .badge').filter({hasText:'已完成'}).waitFor({timeout:30000});const sessionId=new URL(page.url()).searchParams.get('session');const runs=await api('/runs');const run=runs.find(item=>item.sessionId===sessionId);const snapshot=await api(`/runs/${run.id}`);assert(snapshot.nodes.human_a.output.approved===true&&snapshot.nodes.human_b.output.approved===true,'服务端没有保存两个独立结构化响应');assert(snapshot.result.first===true&&snapshot.result.second===true,'END未解析人工节点结构化字段');await page.goto(`http://127.0.0.1:15173/workbench?run=${run.id}`,{waitUntil:'networkidle'});await page.locator('.chat-message.user').getByText(question,{exact:true}).waitFor();assert(await page.locator('.chat-message.user').count()===1,'恢复Run时用户问题丢失或重复');await shot('26-parallel-human-restored')
  })
  await record('会话A/B消息与Run快照延迟竞态',async()=>{
    const resources=await api('/resources?action=USE');publishedFlow=resources.find(item=>item.name===`${name}-流程`);assert(publishedFlow,'找不到本轮已发布工作流')
    const a=await api('/sessions','POST',{title:`${name}-会话A`,agentId:publishedFlow.id}),b=await api('/sessions','POST',{title:`${name}-会话B`,agentId:publishedFlow.id});for(const [session,letter] of [[a,'A'],[b,'B']])await api(`/sessions/${session.id}/runs`,'POST',{resourceId:publishedFlow.id,input:`${name}-仅属于${letter}的消息`,attachmentIds:[],debug:false,clientRequestId:crypto.randomUUID()});const runs=await api('/runs');const runA=runs.find(item=>item.sessionId===a.id)
    await page.goto('http://127.0.0.1:15173/workbench',{waitUntil:'networkidle'});const messagesPattern=`**/api/sessions/${a.id}/messages`;await page.route(messagesPattern,async route=>{await new Promise(resolve=>setTimeout(resolve,700));await route.continue()});const delayed=page.waitForResponse(response=>response.url().endsWith(`/sessions/${a.id}/messages`));await page.locator('.session-item').filter({hasText:`${name}-会话A`}).getByRole('button').first().click();await page.locator('.session-item').filter({hasText:`${name}-会话B`}).getByRole('button').first().click();await page.locator('.chat-message.user').getByText(`${name}-仅属于B的消息`,{exact:true}).waitFor();await delayed;await page.waitForTimeout(100);assert(await page.locator('.chat-message.user').getByText(`${name}-仅属于A的消息`,{exact:true}).count()===0,'旧A请求覆盖了B会话');await page.unroute(messagesPattern)
    const snapshotPattern=`**/api/runs/${runA.id}`;await page.route(snapshotPattern,async route=>{await new Promise(resolve=>setTimeout(resolve,700));await route.continue()});const delayedSnapshot=page.waitForResponse(response=>response.url().endsWith(`/api/runs/${runA.id}`));await page.goto(`http://127.0.0.1:15173/workbench?run=${runA.id}`,{waitUntil:'domcontentloaded'});await page.locator('.session-item').filter({hasText:`${name}-会话B`}).getByRole('button').first().click();await page.locator('.chat-message.user').getByText(`${name}-仅属于B的消息`,{exact:true}).waitFor();await delayedSnapshot;await page.waitForTimeout(100);assert(new URL(page.url()).searchParams.get('session')===b.id,'旧Run快照覆盖了B会话');assert(await page.locator('.chat-message.user').getByText(`${name}-仅属于A的消息`,{exact:true}).count()===0,'旧Run消息污染B会话');await page.unroute(snapshotPattern);await shot('27-session-race-preserved')
  })
  await record('EDIT与ASSIGN独立授权目录',async()=>{
    const edit=await api('/resources','POST',{type:'WORKFLOW',name:`${name}-仅编辑`,ownerOrgId:'group',config:{nodes:[{id:'s',type:'START'},{id:'e',type:'END'}],edges:[{id:'se',source:'s',target:'e'}]},bindings:[]});const assign=await api('/resources','POST',{type:'WORKFLOW',name:`${name}-仅分配`,ownerOrgId:'group',config:{nodes:[{id:'s',type:'START'},{id:'e',type:'END'}],edges:[{id:'se',source:'s',target:'e'}]},bindings:[]});for(const [resource,action] of [[edit,'EDIT'],[assign,'ASSIGN']])await api('/resource-grants','POST',{resourceId:resource.id,subjectType:'USER',subjectId:'builder',actions:[action],orgScope:'SELF'});await api('/auth/login','POST',{userId:'builder'});try{await page.goto('http://127.0.0.1:15173/resources',{waitUntil:'networkidle'});const card=page.locator('.resource-card').filter({has:page.getByRole('heading',{name:edit.name,exact:true})});await card.getByRole('button',{name:'配置',exact:true}).waitFor();assert(await card.getByRole('button',{name:'运行',exact:true}).count()===0,'EDIT错误隐含USE');assert(await card.getByRole('button',{name:'版本记录',exact:true}).count()===0,'EDIT错误隐含VIEW');await card.getByRole('button',{name:'配置',exact:true}).click();await dialog().getByLabel('资源名称').waitFor();await dialog().getByRole('button',{name:'取消',exact:true}).click();await page.goto('http://127.0.0.1:15173/organization',{waitUntil:'networkidle'});await page.getByRole('button',{name:'分配资源',exact:true}).first().click();await dialog().getByLabel('选择已有资源').selectOption(assign.id);await shot('28-assign-only-catalog');await dialog().getByRole('button',{name:'取消',exact:true}).click()}finally{await api('/auth/login','POST',{userId:'admin'})}
  })
  await record('自动化计划创建与触发记录',async()=>{
    await page.goto('http://127.0.0.1:15173/schedules',{waitUntil:'networkidle'});await page.getByRole('button',{name:'新建计划',exact:true}).click();await dialog().getByLabel('任务名称').fill(`${name}-计划`);await dialog().getByLabel('执行资源').selectOption({label:`${name}-流程`});await dialog().getByLabel('任务输入').fill('浏览器计划任务验收');await dialog().getByRole('checkbox',{name:'保存后启用'}).uncheck();await dialog().getByRole('button',{name:'保存计划',exact:true}).click();await page.getByText(`${name}-计划`,{exact:true}).waitFor();const row=page.locator('tr').filter({has:page.getByText(`${name}-计划`,{exact:true})});await row.getByRole('button',{name:'记录',exact:true}).click();await dialog().getByRole('heading',{name:`${name}-计划 · 触发记录`,exact:true}).waitFor();await shot('23-schedule-created');await dialog().getByRole('button',{name:'关闭',exact:true}).click()
  })
  await record('治理用量配额审计界面',async()=>{
    await page.goto('http://127.0.0.1:15173/operations',{waitUntil:'networkidle'});for(const title of ['用量账本','硬配额','审计记录'])await page.getByRole('button',{name:title,exact:true}).click();await shot('24-audits');await page.getByRole('button',{name:'硬配额',exact:true}).click();await page.getByRole('button',{name:'设置配额',exact:true}).click();await dialog().getByLabel('调用次数上限').waitFor();await shot('25-quota-form');await dialog().getByRole('button',{name:'取消',exact:true}).click()
  })
  await record('移动端导航与页面宽度',async()=>{await page.setViewportSize({width:390,height:844});await page.goto('http://127.0.0.1:15173/resources',{waitUntil:'networkidle'});await page.getByRole('button',{name:'展开导航',exact:true}).click();await page.getByRole('navigation',{name:'主导航'}).waitFor();await shot('18-mobile-navigation');await page.locator('.sidebar-scrim').click({position:{x:300,y:100}});await shot('19-mobile-resources');const overflow=await page.evaluate(()=>document.documentElement.scrollWidth>window.innerWidth+1);if(overflow)throw Error('移动端文档出现横向溢出')})
  await record('无浏览器运行时异常',async()=>{if(errors.length)throw Error(errors.join('\n'))})
} catch(error) {results.push({title:'浏览器启动或服务连接',status:'FAIL',message:error.message})}
finally {await fs.writeFile(path.join(output,'results.json'),JSON.stringify({timestamp:new Date().toISOString(),name,results,pageErrors:errors,failedRequests},null,2));await context.close()}
console.log(JSON.stringify({marker:'BROWSER_VERIFICATION_FINISHED',passed:results.filter(item=>item.status==='PASS').length,failed:results.filter(item=>item.status==='FAIL').length,pageErrors:errors.length,output},null,2))
if(results.some(item=>item.status==='FAIL'))process.exitCode=1
