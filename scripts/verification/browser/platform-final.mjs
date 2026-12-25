/** 最后一次启停后，通过真实页面读取已有运行，确认持久历史与当前保留配置。 */
import {createRequire} from 'node:module'
import fs from 'node:fs/promises'
import path from 'node:path'
import {fileURLToPath} from 'node:url'
const require=createRequire(import.meta.url)
const {chromium}=require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../../..')
const out=path.join(root,'evidence/acceptance/demo')
const original=JSON.parse(await fs.readFile(path.join(out,'browser-result.json'),'utf8'))
const context=await chromium.launchPersistentContext(path.join(root,'web/node_modules/.cache/final-browser'),{
  executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,
  viewport:{width:1440,height:1000},locale:'zh-CN',downloadsPath:path.join(out,'downloads')
})
const page=context.pages()[0]||await context.newPage(),errors=[],checks=[]
page.setDefaultTimeout(20000)
page.on('pageerror',e=>errors.push(e.message))
const check=(name,condition,details={})=>{checks.push({name,status:condition?'PASS':'FAIL',details});if(!condition)throw Error(name)}
const json=async url=>{const response=await context.request.get('http://127.0.0.1:15173/api'+url);if(!response.ok())throw Error(`${url}: HTTP ${response.status()}`);return response.json()}
let exitCode=0,error
try{
  await page.goto('http://127.0.0.1:15173',{waitUntil:'networkidle'})
  await page.locator('.login-card select, .app-shell').first().waitFor()
  if(await page.locator('.login-card select').count()){
    await page.locator('.login-card select').selectOption('admin')
    await page.getByRole('button',{name:'进入工作空间',exact:true}).click()
    await page.locator('.app-shell').waitFor()
  }
  await page.goto(original.runUrl,{waitUntil:'networkidle'})
  await page.locator('.message-author .badge').filter({hasText:'已完成'}).waitFor()
  const text=await page.locator('.chat-message.assistant .message-content').last().innerText()
  check('persisted-answer-after-process-restart',text.includes('本级')&&text.includes('原文'))
  const snapshot=await json('/runs/'+original.runId)
  check('same-run-not-reexecuted',snapshot.id===original.runId&&snapshot.status==='COMPLETED')
  const policy=await json('/operations/retention')
  check('all-retention-policies-restored-zero',Object.values(policy).every(value=>value===0),policy)
  check('no-page-error',errors.length===0,{errors})
  await page.screenshot({path:path.join(out,'workbench-final.png'),fullPage:true})
}catch(e){exitCode=1;error=e.message;await page.screenshot({path:path.join(out,'final-browser-failure.png'),fullPage:true}).catch(()=>{})}
finally{
  await fs.writeFile(path.join(out,'final-browser-result.json'),JSON.stringify({checkedAt:new Date().toISOString(),runId:original.runId,
    command:'node scripts/verification/browser/platform-final.mjs',checks,exitCode,error,
    passed:checks.filter(c=>c.status==='PASS').length,failed:checks.filter(c=>c.status==='FAIL').length},null,2)+'\n')
  await context.close()
}
console.log(`FINAL_BROWSER exit=${exitCode} passed=${checks.filter(c=>c.status==='PASS').length}`)
process.exit(exitCode)
