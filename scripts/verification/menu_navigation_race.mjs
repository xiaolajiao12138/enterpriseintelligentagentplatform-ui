// 真实浏览器复现旧身份导航401迟到，不写入业务数据或读取聊天正文。
import { createRequire } from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'

const root=path.resolve(import.meta.dirname,'../..')
const out=path.join(root,'evidence/menu-permissions')
fs.mkdirSync(out,{recursive:true})
process.env.TMPDIR=path.join(root,'runtime/tmp')
const {chromium}=createRequire(import.meta.url)('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const base='http://10.2.26.80:15173'
const browser=await chromium.launch({executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true})
const context=await browser.newContext(), page=await context.newPage()
page.setDefaultTimeout(20000)
await context.route('**/api/sessions/c2a7d1ed-0538-4aee-bbe5-8b067f2779ba**',route=>route.abort())
const report={command:'node scripts/verification/menu_navigation_race.mjs',cwd:root,status:'RUNNING',checks:[]}
try{
  await page.goto(base+'/agents')
  await page.getByLabel('选择模拟身份').selectOption('admin')
  await page.getByRole('button',{name:'进入工作空间',exact:true}).click()
  await page.locator('nav .nav-item').first().waitFor()
  let release, intercept
  const held=new Promise(resolve=>{intercept=resolve})
  await page.route('**/api/navigation',async route=>{
    if(release)return route.continue()
    release=()=>route.fulfill({status:401,contentType:'application/json',body:JSON.stringify({code:'UNAUTHENTICATED',message:'旧身份已退出'})})
    intercept()
  })
  await page.evaluate(async()=>{
    const {loadNavigation}=await import('/src/lib/navigation.ts')
    window.__oldMenuRequest=loadNavigation()
  })
  await held
  await page.getByRole('button',{name:'退出登录',exact:true}).click()
  await page.getByLabel('选择模拟身份').selectOption('alice')
  await page.getByRole('button',{name:'进入工作空间',exact:true}).click()
  await page.locator('.sidebar-bottom').waitFor()
  await page.waitForFunction(async()=>{
    const {navigation}=await import('/src/lib/navigation.ts')
    return !!navigation.value
  })
  await release()
  await page.evaluate(()=>window.__oldMenuRequest)
  const userId=await page.evaluate(async()=> (await import('/src/lib/state.ts')).state.actor?.userId||null)
  report.checks.push({name:'迟到的旧身份401不清除新身份',actualUserId:userId,pass:userId==='alice'})
  assert.equal(userId,'alice','旧身份菜单401不能登出新账号')
  report.status='PASS'
  console.log('MENU_NAVIGATION_RACE_PASSED')
}catch(error){report.status='FAIL';report.error=error.message;console.error(error.message);process.exitCode=1}
finally{
  fs.writeFileSync(path.join(out,'navigation-race-'+(report.status==='PASS'?'after':'before')+'.json'),JSON.stringify(report,null,2)+'\n')
  await context.request.post(base+'/api/auth/logout').catch(()=>{})
  await browser.close()
}
