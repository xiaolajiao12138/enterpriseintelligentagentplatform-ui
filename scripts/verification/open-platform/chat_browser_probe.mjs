/** 隔离的浏览器组件探针：全部 /api 请求均由本脚本夹具响应，不代表真实模型或后端验收。 */
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root = fileURLToPath(new URL('../../..',import.meta.url))
const reviewOnly = process.env.CHAT_REVIEW_ONLY === '1'
const output = path.join(root,'evidence/open-platform/chat-ui',reviewOnly ? 'review-regressions' : '')
await fs.mkdir(output,{recursive:true})
const base = process.env.CHAT_UI_URL || 'http://127.0.0.1:15173'
const resources = [
  {id:'model-chat',type:'MODEL',name:'通用对话模型',capabilities:['CHAT'],provider:'企业本地',model:'chat-v1',contextWindow:32768},
  {id:'model-vision',type:'MODEL',name:'视觉理解模型',capabilities:['VISION'],provider:'视觉服务',model:'vision-v1'},
  {id:'model-embed',type:'MODEL',name:'不能聊天的向量模型',capabilities:['EMBEDDING']},
  {id:'agent-a',type:'AGENT',name:'运维工单助手',emoji:'🤖',description:'查询工单详情与处理进度，帮助你整理运维工作。',invocation:{inputSchema:{}}},
  {id:'agent-b',type:'AGENT',name:'报告助手',description:'另一个应用，用于验证独立会话历史。',invocation:{inputSchema:{}}},
  {id:'workflow-a',type:'WORKFLOW',name:'结构化任务流程',description:'根据任务与月份生成汇总。',invocation:{inputSchema:{type:'object',properties:{task:{type:'string',title:'任务内容'},month:{type:'integer',title:'月份',minimum:1,maximum:12,default:10}},required:['task']}}},
].map(item=>({...item,status:'PUBLISHED',publishedVersion:1,actions:['USE'],config:{},ownerOrgId:'group',bindings:[]}))
const sessions = [{id:'s-model',agentId:'model-chat',title:'模型历史问题'},{id:'s-agent',agentId:'agent-a',title:'工单历史问题'},{id:'s-other',agentId:'agent-b',title:'另一个助手的历史'},{id:'s-flow',agentId:'workflow-a',title:'流程历史问题'},{id:'s-slow',agentId:'agent-a',title:'迟到的历史'}]
const runs = [{id:'r-model',sessionId:'s-model',resourceId:'model-chat',status:'COMPLETED',acceptedAt:'2026-10-23T02:00:00Z',result:{text:'模型历史回答'}},{id:'r-agent',sessionId:'s-agent',resourceId:'agent-a',status:'COMPLETED',acceptedAt:'2026-10-23T01:00:00Z',result:{text:'工单历史回答'}}]
// 资源已不可达，但这些会话和运行仍属于当前用户。
for (const [id,resourceId] of [['s-revoked','agent-revoked'],['s-deleted','model-deleted']]) {
  sessions.push({id,agentId:resourceId,title:`本人历史-${id}`})
  runs.push({id:`r-${id}`,sessionId:id,resourceId,status:'COMPLETED',acceptedAt:'2026-10-24T01:00:00Z',result:{text:`历史回答-${id}`}})
}
const messages = new Map(sessions.map(item=>[item.id,[{id:`u-${item.id}`,role:'user',content:item.title},{id:`a-${item.id}`,role:'assistant',content:item.id === 's-slow' ? '迟到内容不应覆盖新会话' : `${item.title}的回答`}]]))
const requests = [],errors = [],results = []
let sequence = 0, cancelled = 0, slowStarted = false
const browser = await chromium.launch({executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true})
const context = await browser.newContext({viewport:{width:1440,height:1000},locale:'zh-CN'})
await context.route('**/api/**',async route=>{
  const req=route.request(),url=new URL(req.url()),pathname=url.pathname.slice(4),method=req.method()
  const json=async body=>route.fulfill({status:200,contentType:'application/json',body:JSON.stringify(body)})
  let body={};try{body=req.postDataJSON() || {}}catch{}
  requests.push({method,path:pathname,...(method==='POST'?{body}: {})})
  if(pathname==='/auth/me')return json({userId:'probe',displayName:'探针用户',roles:['ADMIN'],orgIds:['group']})
  if(pathname==='/resources')return json(resources)
  if(pathname.startsWith('/resources/')) {
    const id=decodeURIComponent(pathname.slice(11))
    if (['agent-revoked','model-deleted'].includes(id)) return route.fulfill({status:id==='agent-revoked'?403:404,contentType:'application/json',body:JSON.stringify({code:id==='agent-revoked'?'PERMISSION_DENIED':'NOT_FOUND',message:'资源已撤权或删除'})})
    return json(resources.find(item=>item.id===id))
  }
  if(pathname==='/sessions' && method==='GET')return json(sessions)
  if(pathname==='/runs')return json(runs)
  if(pathname==='/sessions' && method==='POST'){const item={...body,id:`s-new-${++sequence}`};sessions.push(item);messages.set(item.id,[]);return json(item)}
  const history=pathname.match(/^\/sessions\/([^/]+)\/messages$/)
  if(history){if(history[1]==='s-slow'){slowStarted=true;await new Promise(resolve=>setTimeout(resolve,800))}return json(messages.get(history[1]) || [])}
  const accept=pathname.match(/^\/sessions\/([^/]+)\/runs$/)
  const observe=pathname.match(/^\/runs\/([^/]+)\/events$/)
  if(accept || observe){
    let run
    if(accept){run={id:`r-new-${++sequence}`,sessionId:accept[1],resourceId:body.resourceId,status:body.input==='P2 second run'?'RUNNING':'COMPLETED',acceptedAt:new Date(Date.now()+sequence).toISOString(),result:{text:body.input==='P2 second run'?'P2恢复的R2回答':`夹具回答：${body.resourceId}`}};runs.push(run);messages.get(accept[1]).push({id:`u-${run.id}`,role:'user',content:body.input});if(run.status==='COMPLETED')messages.get(accept[1]).push({id:`a-${run.id}`,runId:run.id,role:'assistant',content:run.result.text})}
    else run=runs.find(item=>item.id===observe[1])
    // 延迟受理响应让页面有机会新建会话，模拟旧提交 finally 已失效而服务端仍运行的 R2。
    if (accept && body.input==='P2 second run') {
      await new Promise(resolve=>setTimeout(resolve,800))
      return route.fulfill({status:200,contentType:'text/event-stream',body:`data: ${JSON.stringify({eventId:`${run.id}:1`,runId:run.id,sessionId:run.sessionId,sequence:1,type:'run.accepted',payload:{resourceId:run.resourceId}})}\n\n`}).catch(()=>{})
    }
    if (observe && run.status==='RUNNING') {run.status='COMPLETED';messages.get(run.sessionId).push({id:`a-${run.id}`,runId:run.id,role:'assistant',content:run.result.text})}
    const events=[{type:'run.accepted',payload:{resourceId:run.resourceId}},{type:'message.delta',payload:{delta:run.result.text}},{type:'run.completed',payload:{result:run.result}}].map((item,index)=>({...item,eventId:`${run.id}:${index+1}`,runId:run.id,sessionId:run.sessionId,sequence:index+1,timestamp:new Date().toISOString()}))
    return route.fulfill({status:200,contentType:'text/event-stream',body:events.map(event=>`data: ${JSON.stringify(event)}\n\n`).join('')})
  }
  const snapshot=pathname.match(/^\/runs\/([^/]+)$/)
  if(snapshot)return json(runs.find(item=>item.id===snapshot[1]))
  if(pathname.endsWith('/cancel')){cancelled++;return json({status:'CANCELLED'})}
  if(pathname==='/files/upload')return json({id:'file-probe',name:'probe.txt'})
  return route.fulfill({status:404,contentType:'application/json',body:JSON.stringify({code:'PROBE_NOT_IMPLEMENTED',message:`探针未定义：${method} ${pathname}`})})
})
const page=await context.newPage();page.setDefaultTimeout(8000);page.on('pageerror',error=>errors.push(error.message))
const assertVisible=async selector=>assert.equal(await page.locator(selector).isVisible(),true,selector)
const go=async url=>{await page.goto(`${base}${url}`,{waitUntil:'networkidle'});await page.locator('.chat-workspace').waitFor();await page.locator('.loading-state').waitFor({state:'hidden'})}
const navigate=async url=>{await page.evaluate(async value=>{await document.querySelector('#app').__vue_app__.config.globalProperties.$router.push(value)},url);await page.locator('.loading-state').waitFor({state:'hidden'})}
const check=async(name,fn)=>{if(reviewOnly && !name.startsWith('P2 '))return;try{await fn();results.push({name,status:'PASS'});console.log(`PASS ${name}`)}catch(error){results.push({name,status:'FAIL',message:error.message});console.error(`FAIL ${name}: ${error.message}`);await page.screenshot({path:path.join(output,`probe-failure-${results.length}.png`),fullPage:true}).catch(()=>{})}}
try{
  await check('默认页面独立模型聊天与折叠执行详情',async()=>{await go('/workbench');await assertVisible('.chat-workspace[data-chat-mode="default"]');assert.equal(await page.locator('.chat-run-sidebar').count(),0);assert.equal(await page.locator('.session-sidebar').count(),0);await assertVisible('.default-greeting');await assertVisible('.chat-model-picker');await page.screenshot({path:path.join(output,'probe-default-desktop.png'),fullPage:true})})
  await check('模型选择排除向量模型并提供视觉模型',async()=>{await page.getByLabel('选择聊天模型').click();assert.equal(await page.locator('.model-option').count(),2);assert.equal(await page.locator('.model-option').filter({hasText:'不能聊天'}).count(),0);await page.locator('.model-option').filter({hasText:'视觉理解模型'}).click();assert.equal(new URL(page.url()).searchParams.get('model'),'model-vision');await page.getByLabel('选择聊天模型').click();await page.screenshot({path:path.join(output,'probe-model-picker.png'),fullPage:true});await page.getByLabel('选择聊天模型').click()})
  await check('默认聊天直接提交MODEL并保留SSE回答',async()=>{await page.getByLabel('任务输入').fill('默认模型聊天探针');await page.getByLabel('发送任务').click();await page.getByText('夹具回答：model-vision',{exact:true}).waitFor();const post=requests.filter(item=>item.method==='POST' && /\/sessions\/[^/]+\/runs$/.test(item.path)).at(-1);assert.equal(post.body.resourceId,'model-vision');assert.equal(new URL(page.url()).pathname,'/workbench');assert.ok(new URL(page.url()).searchParams.get('session'))})
  await check('MODEL会话刷新保持默认路由并还原模型',async()=>{await page.reload({waitUntil:'networkidle'});await page.getByText('夹具回答：model-vision',{exact:true}).waitFor();await assertVisible('.chat-workspace[data-chat-mode="default"]');assert.match(await page.locator('.chat-model-picker summary').innerText(),/视觉理解模型/)})
  await check('专属Agent固定身份与新建保留身份',async()=>{await go('/agents/agent-a/chat');await assertVisible('.chat-workspace[data-chat-mode="agent"]');assert.equal(await page.locator('.chat-identity strong').innerText(),'运维工单助手');assert.equal(await page.locator('.chat-model-picker').count(),0);await page.getByRole('button',{name:'介绍一下你能做什么',exact:false}).click();await page.getByLabel('发送任务').click();await page.getByText('夹具回答：agent-a',{exact:true}).waitFor();await page.getByLabel('开启新对话',{exact:true}).click();assert.equal(new URL(page.url()).pathname,'/agents/agent-a/chat');assert.equal(new URL(page.url()).searchParams.has('session'),false);assert.equal(await page.locator('.chat-identity strong').innerText(),'运维工单助手');await page.screenshot({path:path.join(output,'probe-agent-desktop.png'),fullPage:true})})
  await check('专属会话历史隔离其他Agent和MODEL',async()=>{await page.getByLabel('会话历史',{exact:true}).click();const text=await page.getByRole('dialog').innerText();assert.match(text,/工单历史问题/);assert.doesNotMatch(text,/模型历史问题|另一个助手的历史|流程历史问题/);await page.getByRole('dialog').getByLabel('关闭',{exact:true}).click()})
  await check('旧resource自动进入专属路径',async()=>{await go('/workbench?resource=agent-a');assert.equal(new URL(page.url()).pathname,'/agents/agent-a/chat');assert.equal(new URL(page.url()).searchParams.has('resource'),false)})
  await check('旧MODEL resource仍在默认路径',async()=>{await go('/workbench?resource=model-chat');assert.equal(new URL(page.url()).pathname,'/workbench');assert.equal(new URL(page.url()).searchParams.get('model'),'model-chat')})
  await check('session实际Agent恢复到专属路由',async()=>{await go('/workbench?session=s-agent');assert.equal(new URL(page.url()).pathname,'/agents/agent-a/chat');await page.getByText('工单历史问题的回答',{exact:true}).waitFor()})
  await check('专属路径里的MODEL session纠正回默认路由',async()=>{await go('/agents/agent-a/chat?session=s-model');assert.equal(new URL(page.url()).pathname,'/workbench');await page.getByText('模型历史问题的回答',{exact:true}).waitFor();await assertVisible('.chat-model-picker')})
  await check('run实际MODEL恢复默认并回放SSE',async()=>{await go('/agents/agent-a/chat?run=r-model');assert.equal(new URL(page.url()).pathname,'/workbench');await page.getByText('模型历史回答',{exact:true}).waitFor()})
  await check('WORKFLOW专属页面提供Schema表单',async()=>{await go('/agents/workflow-a/chat');assert.equal(await page.locator('.chat-identity strong').innerText(),'结构化任务流程');await assertVisible('.schema-input');await page.getByLabel('任务内容 *',{exact:true}).fill('整理月度任务');await page.locator('.schema-fields input[type=number]').fill('10');await page.getByLabel('发送任务').click();await page.getByText('夹具回答：workflow-a',{exact:true}).waitFor();const post=requests.filter(item=>item.method==='POST' && /\/sessions\/[^/]+\/runs$/.test(item.path)).at(-1);assert.deepEqual(JSON.parse(post.body.input),{task:'整理月度任务',month:10})})
  await check('同路由新建会话丢弃迟到历史响应',async()=>{await go('/agents/agent-a/chat');await page.evaluate(async()=>{await document.querySelector('#app').__vue_app__.config.globalProperties.$router.push('/agents/agent-a/chat?session=s-slow')});await page.locator('.loading-state').waitFor();await page.waitForTimeout(50);assert.equal(slowStarted,true);await page.getByLabel('开启新对话',{exact:true}).click();await page.waitForTimeout(950);assert.equal(new URL(page.url()).searchParams.has('session'),false);assert.equal(await page.getByText('迟到内容不应覆盖新会话',{exact:true}).count(),0);await assertVisible('.agent-welcome')})
  await check('默认历史只展示模型会话且新建保持默认',async()=>{await go('/workbench');await page.getByLabel('会话历史',{exact:true}).click();const text=await page.getByRole('dialog').innerText();assert.match(text,/模型历史问题/);assert.doesNotMatch(text,/工单历史问题|另一个助手的历史/);await page.getByRole('dialog').getByRole('button',{name:'开启新对话',exact:true}).click();assert.equal(new URL(page.url()).pathname,'/workbench');assert.equal(new URL(page.url()).searchParams.has('session'),false)})
  await check('手机默认/专属无水平溢出且输入在视口内',async()=>{await page.setViewportSize({width:390,height:844});for(const [url,file] of [['/workbench','probe-default-mobile.png'],['/agents/agent-a/chat','probe-agent-mobile.png']]){await go(url);const sizes=await page.evaluate(()=>({scroll:document.documentElement.scrollWidth,viewport:innerWidth,composer:document.querySelector('.chat-composer').getBoundingClientRect().toJSON()}));assert.ok(sizes.scroll<=sizes.viewport,JSON.stringify(sizes));assert.ok(sizes.composer.bottom<=844,JSON.stringify(sizes));await page.screenshot({path:path.join(output,file),fullPage:true})}})
  await check('深色主题沿用主题变量',async()=>{await page.setViewportSize({width:1440,height:1000});await go('/agents/agent-a/chat');await page.evaluate(()=>document.documentElement.dataset.theme='dark');await page.screenshot({path:path.join(output,'probe-agent-dark.png'),fullPage:true});const colors=await page.locator('.chat-composer').evaluate(el=>({background:getComputedStyle(el).backgroundColor,text:getComputedStyle(el).color}));assert.notEqual(colors.background,'rgb(255, 255, 255)')})
  await check('离开页面未发取消运行请求',async()=>{await navigate('/workbench');assert.equal(cancelled,0);assert.deepEqual(errors,[])})
  await check('P2 Schema新建清空字段恢复默认并重新校验required',async()=>{
    await go('/agents/workflow-a/chat');await page.getByLabel('任务内容 *',{exact:true}).fill('旧任务');await page.locator('.schema-fields input[type=number]').fill('3')
    assert.equal(await page.getByLabel('发送任务').isEnabled(),true)
    await page.getByLabel('开启新对话',{exact:true}).click()
    await page.waitForFunction(()=>document.querySelector('.schema-fields input')?.value==='')
    assert.equal(await page.getByLabel('任务内容 *',{exact:true}).inputValue(),'');assert.equal(await page.locator('.schema-fields input[type=number]').inputValue(),'10')
    assert.equal(await page.getByLabel('发送任务').isDisabled(),true)
    await page.getByLabel('任务内容 *',{exact:true}).fill('重置后的新任务');assert.equal(await page.getByLabel('发送任务').isEnabled(),true)
    await page.getByLabel('发送任务').click();await page.getByText('夹具回答：workflow-a',{exact:true}).waitFor()
    const posted=requests.filter(item=>item.method==='POST' && /\/sessions\/[^/]+\/runs$/.test(item.path)).at(-1)
    assert.deepEqual(JSON.parse(posted.body.input),{task:'重置后的新任务',month:10})
  })
  await check('P2 历史恢复重新查询服务端并观察同会话R2',async()=>{
    await go('/agents/agent-a/chat');await page.getByLabel('任务输入').fill('P2 first run');await page.getByLabel('发送任务').click();await page.getByText('夹具回答：agent-a',{exact:true}).waitFor()
    const sessionId=new URL(page.url()).searchParams.get('session');await page.getByLabel('任务输入').fill('P2 second run')
    const started=page.waitForRequest(request=>request.method()==='POST' && request.postData()?.includes('P2 second run'))
    await page.getByLabel('发送任务').click();await started;await page.waitForTimeout(30)
    const r2=runs.findLast(item=>item.sessionId===sessionId);assert.equal(r2.status,'RUNNING')
    await page.getByLabel('开启新对话',{exact:true}).click();const before=requests.length
    await page.getByLabel('会话历史',{exact:true}).click();await page.getByRole('dialog').locator('.run-record').filter({hasText:'P2 first run'}).click()
    await page.getByText('P2恢复的R2回答',{exact:true}).waitFor()
    const restored=requests.slice(before);assert.ok(restored.some(item=>item.method==='GET' && item.path==='/runs'))
    assert.ok(restored.some(item=>item.path===`/runs/${r2.id}/events`));assert.equal(cancelled,0)
  })
  for (const [id,url] of [['s-revoked','/agents/agent-revoked/chat?session=s-revoked'],['s-deleted','/workbench?session=s-deleted']]) await check(`P2 资源不可达仍展示本人历史且禁止发送 ${id}`,async()=>{
    await go('/workbench');await navigate(url);await page.getByText(`本人历史-${id}的回答`,{exact:true}).waitFor()
    assert.match(await page.locator('.chat-error').innerText(),/资源不可用/);assert.match(await page.locator('.chat-error').innerText(),/已完成/)
    assert.equal(new URL(page.url()).pathname,new URL(url,base).pathname)
    await page.getByLabel('任务输入').fill('不应提交的历史任务');assert.equal(await page.getByLabel('发送任务').isDisabled(),true)
    if(id==='s-deleted')assert.doesNotMatch(await page.locator('.chat-model-picker summary').innerText(),/通用对话模型|视觉理解模型/)
    const count=requests.filter(item=>item.method==='POST').length;await page.getByLabel('任务输入').press('Enter');assert.equal(requests.filter(item=>item.method==='POST').length,count)
  })
}finally{
  await fs.writeFile(path.join(output,'browser-probe.json'),JSON.stringify({kind:'MOCKED_UI_PROBE_NOT_LIVE_ACCEPTANCE',results,errors,requestCount:requests.length,cancelled},null,2))
  await browser.close()
}
if(results.some(item=>item.status==='FAIL'))process.exitCode=1
else console.log(`CHAT_BROWSER_PROBE_OK ${results.length}/${results.length}`)
