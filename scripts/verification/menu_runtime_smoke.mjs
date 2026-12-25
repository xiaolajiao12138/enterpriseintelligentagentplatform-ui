// 最终重启后检查内网入口与真实菜单选择器，只打开表单，不创建业务数据。
import {createRequire} from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'
const root=path.resolve(import.meta.dirname,'../..'),out=path.join(root,'evidence/menu-permissions')
process.env.TMPDIR=path.join(root,'runtime/tmp')
const base='http://10.2.26.80:15173'
const report={command:'node scripts/verification/menu_runtime_smoke.mjs',cwd:root,status:'RUNNING',checks:[],errors:[]}
const {chromium}=createRequire(import.meta.url)('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const browser=await chromium.launch({executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true})
const context=await browser.newContext({viewport:{width:1440,height:1000}}),page=await context.newPage()
page.on('pageerror',error=>report.errors.push(error.message));page.setDefaultTimeout(20000)
function check(name,pass){assert.ok(pass,name);report.checks.push(name);console.log('PASS '+name)}
try{
  const health=await context.request.get(base+'/api/health');const result=await health.json()
  check('内网同源健康接口返回UP和独立schema',health.status()===200&&result.status==='UP'&&result.schema==='newplatform')
  await page.goto(base+'/resource-bundles',{waitUntil:'domcontentloaded'})
  await page.getByLabel('选择模拟身份').selectOption('admin');await page.getByRole('button',{name:'进入工作空间',exact:true}).click()
  await page.waitForFunction(()=>document.querySelectorAll('nav .nav-item').length===15)
  check('最终重启后侧栏正常加载15项管理员菜单',await page.locator('nav .nav-item').count()===15)
  await page.getByRole('button',{name:'新建资源包',exact:true}).click()
  const dialog=page.getByRole('dialog',{name:'新建资源包',exact:true})
  await dialog.locator('.menu-picker input').nth(14).waitFor({state:'attached'})
  for(const id of ['agents','knowledge','personal'])await dialog.locator('.menu-picker .resource-choice').filter({has:page.locator('small',{hasText:new RegExp('^'+id+'$')})}).locator('input').check()
  await dialog.locator('.modal-body').evaluate(element=>{element.scrollTop=element.scrollHeight})
  check('最终运行版本支持菜单多选',await dialog.locator('.menu-picker input:checked').count()===3)
  await page.screenshot({path:path.join(out,'final-menu-picker.png')})
  await dialog.getByRole('button',{name:'取消',exact:true}).click()
  await page.locator('.bundle-list .loading-state').waitFor({state:'hidden'})
  await page.screenshot({path:path.join(out,'final-resource-bundles.png')})
  check('最终浏览器无未处理异常',report.errors.length===0)
  report.status='PASS';console.log('MENU_RUNTIME_SMOKE_PASSED checks='+report.checks.length)
}catch(error){report.status='FAIL';report.error=error.message;process.exitCode=1;console.error(error.message)}
finally{await context.request.post(base+'/api/auth/logout').catch(()=>{});await browser.close();fs.writeFileSync(path.join(out,'runtime-smoke.json'),JSON.stringify(report,null,2)+'\n')}
