/** 使用真实浏览器提交知识助手问题，核对原生工具事件、回答、历史与来源。 */
import { createRequire } from 'node:module'
import fs from 'node:fs/promises'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'
const require=createRequire(import.meta.url)
const {chromium}=require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../../..')
const out=path.join(root,'evidence/acceptance/demo')
const resources=JSON.parse(await fs.readFile(path.join(out,'resources.json'),'utf8'))
const errors=[],failures=[],checks=[],expectedUnauthorized=[]
let authenticated=false
const context=await chromium.launchPersistentContext(path.join(root,'web/node_modules/.cache/demo-browser'),{
  executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,
  viewport:{width:1440,height:1000},locale:'zh-CN',downloadsPath:path.join(out,'downloads')
})
const page=context.pages()[0]||await context.newPage()
page.setDefaultTimeout(10000)
page.on('pageerror',e=>errors.push(e.message))
page.on('response',r=>{if(r.status()>=400&&r.url().includes('/api/')){
  const result={path:new URL(r.url()).pathname,status:r.status()}
  if(!authenticated&&result.path==='/api/auth/me'&&result.status===401)expectedUnauthorized.push(result)
  else failures.push(result)
}})
const check=(name,value,details={})=>{checks.push({name,status:value?'PASS':'FAIL',details});if(!value)throw Error(name)}
const api=async p=>{const response=await context.request.get('http://127.0.0.1:15173/api'+p);if(!response.ok())throw Error(`${p}: ${response.status()}`);return response.json()}
let code=0
const report={startedAt:new Date().toISOString(),checks}
try{
  await page.goto('http://127.0.0.1:15173/login',{waitUntil:'networkidle'})
  await page.locator('.login-card select, .app-shell').first().waitFor()
  if(await page.locator('.login-card select').count()){
    await page.locator('.login-card select').selectOption('admin')
    await page.getByRole('button',{name:'进入工作空间',exact:true}).click()
    await page.locator('.app-shell').waitFor()
  }
  authenticated=true
  await page.goto(resources.webUrl,{waitUntil:'networkidle'})
  check('demo-agent-selected',await page.getByRole('combobox',{name:'选择智能体或流程'}).inputValue()===resources.agentId)
  await page.getByRole('textbox',{name:'任务输入'}).fill('请先检索平台使用说明：按公司分配智能体时，默认是否包含下级部门？拿到智能体使用权后，能否独立下载它绑定知识库的原文？请简短回答并标明来源。')
  const started=Date.now()
  await page.getByRole('button',{name:'发送任务',exact:true}).click()
  await page.locator('.chat-message.assistant .message-content').last().waitFor({timeout:120000})
  report.firstVisibleTextMs=Date.now()-started
  await page.locator('.message-author .badge').filter({hasText:'已完成'}).waitFor({timeout:180000})
  report.completedMs=Date.now()-started
  const text=await page.locator('.chat-message.assistant .message-content').last().innerText()
  check('real-answer-explains-organization-scope',text.includes('本级')&&text.includes('下级'))
  check('real-answer-explains-source-permission',text.includes('授权')&&text.includes('原文'))
  check('real-answer-cites-document',text.includes('平台快速体验说明')||text.includes('平台使用说明'))
  const sessionId=new URL(page.url()).searchParams.get('session')
  const runs=await api('/runs')
  const run=runs.find(item=>item.sessionId===sessionId)
  check('browser-run-completed-in-api',run?.status==='COMPLETED')
  const response=await context.request.get(`http://127.0.0.1:15173/api/runs/${run.id}/events`,{headers:{Accept:'text/event-stream'}})
  const events=(await response.text()).split('\n').filter(line=>line.startsWith('data:')).map(line=>JSON.parse(line.slice(5)))
  const toolName='retrieve_'+resources.knowledgeId.replaceAll('-','')
  check('real-native-retrieval-tool-executed',events.some(e=>e.type==='tool.started'&&e.payload?.name===toolName)&&events.some(e=>e.type==='tool.completed'&&e.payload?.name===toolName))
  check('native-incremental-output',events.filter(e=>e.type==='message.delta').length>1)
  await page.screenshot({path:path.join(out,'workbench-real-answer.png'),fullPage:true})
  await page.reload({waitUntil:'networkidle'})
  await page.locator('.chat-message.assistant .message-content').last().waitFor({timeout:30000})
  check('history-survives-browser-refresh',(await page.locator('.chat-message.assistant .message-content').last().innerText()).includes('本级'))
  check('no-browser-errors',errors.length===0&&failures.length===0,{pageErrors:errors,failedHttp:failures,expectedUnauthenticatedProbe:expectedUnauthorized})
  Object.assign(report,{runId:run.id,sessionId,eventTypes:[...new Set(events.map(e=>e.type))],deltaCount:events.filter(e=>e.type==='message.delta').length,
    answerSha256:crypto.createHash('sha256').update(text).digest('hex'),runUrl:`http://127.0.0.1:15173/workbench?run=${run.id}`})
}catch(e){code=1;report.error=e.message;await page.screenshot({path:path.join(out,'browser-failure.png'),fullPage:true}).catch(()=>{})}
finally{
  report.finishedAt=new Date().toISOString();report.exitCode=code;report.passed=checks.filter(c=>c.status==='PASS').length;report.failed=checks.filter(c=>c.status==='FAIL').length
  await fs.writeFile(path.join(out,'browser-result.json'),JSON.stringify(report,null,2)+'\n')
  await context.close()
}
console.log(JSON.stringify({passed:report.passed,failed:report.failed,exitCode:code,error:report.error,runId:report.runId}))
process.exit(code)
