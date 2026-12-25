// 菜单资源的真实Chrome/API验收；只创建本轮合成资源包、授权和工具，结束后清理。
import {createRequire} from 'node:module'
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'
import {randomUUID} from 'node:crypto'

const root=path.resolve(import.meta.dirname,'../..'),stamp=Date.now().toString(36)+'-'+randomUUID().slice(0,6)
const out=path.join(root,'evidence/menu-permissions/acceptance',stamp)
fs.mkdirSync(out,{recursive:true});process.env.TMPDIR=path.join(root,'runtime/tmp')
const {chromium}=createRequire(import.meta.url)('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const base='http://10.2.26.80:15173',prefix='菜单验收-'+stamp
const report={command:'node scripts/verification/menu_permissions_browser.mjs',cwd:root,status:'RUNNING',checks:[],requests:[],pageErrors:[],cleanup:[]}
const bundles=new Map(),grants=new Map(),resources=new Set(),keys=new Set(),contexts=[]
function save(){fs.writeFileSync(path.join(out,'result.json'),JSON.stringify(report,null,2)+'\n');fs.writeFileSync(path.join(out,'fixtures.json'),JSON.stringify({prefix,bundles:[...bundles.keys()],grants:[...grants.keys()],resources:[...resources],keys:[...keys]},null,2)+'\n')}
function check(name,value){report.checks.push({name,status:value?'PASS':'FAIL'});save();assert.ok(value,name);console.log('PASS '+name)}
const sorted=values=>[...new Set(values)].sort()
const equal=(a,b)=>JSON.stringify(sorted(a))===JSON.stringify(sorted(b))
const browser=await chromium.launch({executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true})
// 新浏览器上下文只持有本轮登录Cookie，不访问原用户聊天。
async function newContext(){const context=await browser.newContext({viewport:{width:1440,height:1000}});contexts.push(context);await context.route('**/api/sessions/c2a7d1ed-0538-4aee-bbe5-8b067f2779ba**',route=>route.abort());return context}
async function api(context,route,method='GET',data,expected=200,headers){const started=Date.now();const response=await context.request.fetch(base+'/api'+route,{method,data,headers,timeout:30000});report.requests.push({route,method,status:response.status(),durationMs:Date.now()-started});assert.equal(response.status(),expected,method+' '+route);const text=await response.text();return text?JSON.parse(text):undefined}
async function login(context,userId){return api(context,'/auth/login','POST',{userId})}
async function menuIds(context){return (await api(context,'/navigation')).menuIds}
async function createBundle(context,suffix,menuIds,resourceIds=[]){const row=await api(context,'/resource-bundles','POST',{name:prefix+'-'+suffix,description:'仅本轮菜单权限验收',menuIds,resourceIds});bundles.set(row.id,context);save();return row}
async function currentBundle(context,id){return (await api(context,'/resource-bundles')).find(row=>row.id===id)}
async function editBundle(context,row,changes){return api(context,'/resource-bundles/'+row.id,'PUT',{name:row.name,description:row.description,resourceIds:row.resourceIds,menuIds:row.menuIds,recordVersion:row.recordVersion,...changes})}
async function grantBundle(row,subjectType,subjectId,orgScope='SELF'){const grant=await api(admin,'/resource-bundle-grants','POST',{bundleId:row.id,subjectType,subjectId,orgScope,actions:['USE']});grants.set(grant.id,row.id);save();return grant}
async function revoke(grant){await api(admin,'/resource-bundle-grants/'+grant.id,'DELETE');grants.delete(grant.id);save()}
async function deleteBundle(row){await api(admin,'/resource-bundles/'+row.id,'DELETE');bundles.delete(row.id);for(const [id,bundleId] of grants)if(bundleId===row.id)grants.delete(id);save()}
async function sidebar(page,ids,catalog){const paths=ids.map(id=>catalog.find(item=>item.id===id).to);await page.waitForFunction(expected=>{const actual=[...document.querySelectorAll('nav .nav-item')].map(item=>item.getAttribute('href'));return JSON.stringify(actual.sort())===JSON.stringify(expected.sort())},paths);return equal(await page.locator('nav .nav-item').evaluateAll(items=>items.map(item=>item.getAttribute('href'))),paths)}
async function browserLogin(context,page,userId,route='/agents'){await page.goto(base+route,{waitUntil:'domcontentloaded'});await page.getByLabel('选择模拟身份').selectOption(userId);await page.getByRole('button',{name:'进入工作空间',exact:true}).click();await page.locator('.sidebar-bottom').waitFor()}
async function focus(page){await page.evaluate(()=>window.dispatchEvent(new Event('focus')))}
const admin=await newContext(),alice=await newContext(),bob=await newContext(),builder=await newContext()
const page=await admin.newPage(),alicePage=await alice.newPage(),bobPage=await bob.newPage()
for(const p of [page,alicePage,bobPage]){p.setDefaultTimeout(20000);p.on('pageerror',error=>report.pageErrors.push(error.message))}
try{
  await browserLogin(admin,page,'admin','/resource-bundles')
  const permissions=await api(admin,'/navigation'),catalog=permissions.catalog
  check('管理员返回完整15项侧栏目录',catalog.length===15&&permissions.menuIds.length===15)
  check('管理员侧栏与后端目录一致',await sidebar(page,permissions.menuIds,catalog))
  const users=await api(admin,'/identity/users'),orgs=await api(admin,'/identity/organizations')
  const aliceUser=users.find(user=>user.id==='alice'),bobUser=users.find(user=>user.id==='bob')
  assert.ok(!aliceUser.roles.includes('ADMIN')&&!bobUser.roles.includes('ADMIN'))
  const org=orgs.find(org=>org.id===aliceUser.orgIds[0]),parent=orgs.find(parent=>parent.id===org.parentId)
  assert.ok(parent&&!bobUser.orgIds.includes(org.id))
  await login(builder,'builder')
  await page.getByRole('button',{name:'新建资源包',exact:true}).click()
  let dialog=page.getByRole('dialog',{name:'新建资源包',exact:true})
  check('资源包分开显示功能资源与菜单资源',await dialog.getByRole('heading',{name:'功能资源',exact:true}).isVisible()&&await dialog.getByRole('heading',{name:'菜单资源',exact:true}).isVisible())
  await dialog.locator('.menu-picker input[type=checkbox]').nth(14).waitFor({state:'attached'})
  check('菜单选择器按3组展示15个可选项',await dialog.locator('.menu-choice-group').count()===3&&await dialog.locator('.menu-picker input[type=checkbox]').count()===15)
  await dialog.getByLabel('名称',{exact:true}).fill(prefix+'-界面纯菜单包')
  await dialog.getByLabel('说明',{exact:true}).fill('浏览器多选、编辑与分配验收')
  for(const id of ['agents','knowledge','personal'])await dialog.locator('.menu-picker .resource-choice').filter({has:page.locator('small',{hasText:new RegExp('^'+id+'$')})}).locator('input').check()
  await dialog.getByPlaceholder('搜索菜单名称或 ID').fill('knowledge')
  check('菜单搜索保留其他已选项',await dialog.locator('.menu-picker input').count()===1&&await dialog.getByText('已选菜单 · 3',{exact:true}).isVisible())
  await dialog.getByPlaceholder('搜索菜单名称或 ID').fill('')
  await page.screenshot({path:path.join(out,'bundle-menu-editor.png')})
  const createResponse=page.waitForResponse(response=>response.url().endsWith('/api/resource-bundles')&&response.request().method()==='POST')
  await dialog.getByRole('button',{name:'保存资源包',exact:true}).click()
  const createdResponse=await createResponse;assert.equal(createdResponse.status(),200)
  let pure=await createdResponse.json();bundles.set(pure.id,admin);save()
  await page.locator('.detail-heading h2').filter({hasText:pure.name}).waitFor()
  check('纯菜单包持久化多选内容',pure.resourceIds.length===0&&equal(pure.menuIds,['agents','knowledge','personal']))
  check('纯菜单包可分配并显示菜单明细',await page.getByRole('button',{name:'分配资源包',exact:true}).isEnabled()&&await page.locator('.bundle-section').filter({has:page.getByRole('heading',{name:'菜单资源',exact:true})}).locator('.bundle-resource').count()===3)
  await page.getByRole('button',{name:'编辑',exact:true}).click()
  dialog=page.getByRole('dialog',{name:'编辑资源包',exact:true})
  check('编辑回显菜单选择及说明',await dialog.getByLabel('说明',{exact:true}).inputValue()==='浏览器多选、编辑与分配验收'&&await dialog.locator('.menu-picker input:checked').count()===3)
  await dialog.getByLabel('说明',{exact:true}).fill('编辑后保留菜单成员')
  const editResponse=page.waitForResponse(response=>response.url().endsWith('/api/resource-bundles/'+pure.id)&&response.request().method()==='PUT')
  await dialog.getByRole('button',{name:'保存资源包',exact:true}).click();pure=await (await editResponse).json()
  check('编辑保存增加版本且保留菜单成员',pure.recordVersion>1&&pure.menuIds.length===3)
  await page.getByRole('button',{name:'分配资源包',exact:true}).click()
  dialog=page.getByRole('dialog',{name:'分配资源包',exact:true})
  await dialog.getByLabel(/^分配对象/).selectOption('USER')
  await dialog.getByLabel(/^人员/).selectOption('alice')
  const grantResponse=page.waitForResponse(response=>response.url().endsWith('/api/resource-bundle-grants')&&response.request().method()==='POST')
  await dialog.getByRole('button',{name:'确认分配',exact:true}).click()
  const direct=await (await grantResponse).json();grants.set(direct.id,pure.id);save()
  check('浏览器创建个人菜单分配',direct.subjectType==='USER'&&direct.subjectId==='alice'&&equal(direct.actions,['USE']))
  await browserLogin(alice,alicePage,'alice')
  check('个人获配的菜单准确显示在侧栏',await sidebar(alicePage,['agents','knowledge','personal'],catalog))
  check('无获配项的侧栏分组自动隐藏',await alicePage.locator('nav .nav-group').count()===3&&await alicePage.locator('nav a[href="/operations"]').count()===0)
  await alicePage.screenshot({path:path.join(out,'assigned-user-sidebar.png')})
  await browserLogin(bob,bobPage,'bob')
  check('未分配用户没有侧栏菜单',await sidebar(bobPage,[],catalog)&&await bobPage.getByText('当前账号尚未分配菜单',{exact:true}).isVisible())
  check('隐藏菜单不额外拦截原有页面路由',new URL(bobPage.url()).pathname==='/agents'&&await bobPage.getByRole('heading',{name:'智能体',exact:true}).isVisible())
  await api(alice,'/resource-bundles','POST',{name:prefix+'-不应创建',resourceIds:[],menuIds:['agents']},403)
  check('普通用户不能新增菜单资源包',true)
  const builderPackage=await createBundle(builder,'分配角色无需自有菜单',['files'])
  check('现有ALLOCATOR可从完整目录配置菜单',equal(builderPackage.menuIds,['files'])&&(await menuIds(builder)).length===0)
  const oldClient=await api(admin,'/resource-bundles/'+pure.id,'PUT',{name:pure.name,description:pure.description,resourceIds:[],recordVersion:pure.recordVersion})
  check('旧客户端省略menuIds保留原菜单',equal(oldClient.menuIds,pure.menuIds))
  await api(admin,'/resource-bundles/'+pure.id,'PUT',{name:pure.name,resourceIds:[],menuIds:['files'],recordVersion:pure.recordVersion},409)
  check('陈旧recordVersion仍返回409',true)
  await api(admin,'/resource-bundles','POST',{name:prefix+'-未知菜单',resourceIds:[],menuIds:['not-a-platform-menu']},400)
  check('未知菜单标识返回400',true)
  const orgPackage=await createBundle(admin,'组织范围',['graphs'])
  const self=await grantBundle(orgPackage,'ORG',parent.id)
  check('组织授权默认SELF不覆盖下级',self.orgScope==='SELF'&&equal(await menuIds(alice),pure.menuIds))
  const tree=await grantBundle(orgPackage,'ORG',parent.id,'SUBTREE')
  check('SUBTREE覆盖下级组织成员',equal(await menuIds(alice),[...pure.menuIds,'graphs']))
  check('SUBTREE不扩展到其他子公司',equal(await menuIds(bob),[]))
  await revoke(tree)
  check('撤销SUBTREE后仅SELF不再覆盖下级',equal(await menuIds(alice),pure.menuIds))
  const local=await grantBundle(orgPackage,'ORG',org.id,'SELF')
  check('SELF授权本级组织成员可见',equal(await menuIds(alice),[...pure.menuIds,'graphs']))
  const carol=await newContext();await login(carol,'carol')
  check('同组织其他成员继承SELF菜单',equal(await menuIds(carol),['graphs']))
  const duplicate=await createBundle(admin,'并集来源',['agents'])
  const second=await grantBundle(duplicate,'USER','alice')
  check('多来源菜单并集自动去重',equal(await menuIds(alice),[...pure.menuIds,'graphs']))
  await revoke(direct)
  check('撤销一个包来源仍保留其他来源',equal(await menuIds(alice),['agents','graphs']))
  await revoke(second)
  check('最后一个来源撤销后菜单消失',equal(await menuIds(alice),['graphs']))
  await focus(alicePage)
  check('窗口聚焦刷新最新菜单权限',await sidebar(alicePage,['graphs'],catalog))
  let editing=await editBundle(admin,await currentBundle(admin,orgPackage.id),{menuIds:['schedules']})
  check('修改资源包菜单对现有分配生效',equal(await menuIds(alice),['schedules'])&&equal(await menuIds(carol),['schedules']))
  editing=await editBundle(admin,editing,{menuIds:[]})
  check('显式空菜单列表清除现有授权效果',equal(await menuIds(alice),[]))
  editing=await editBundle(admin,editing,{menuIds:['graphs']})
  check('逻辑删除的菜单成员可重新恢复',equal(await menuIds(alice),['graphs']))
  await deleteBundle(orgPackage)
  check('删除资源包停用菜单成员及包授权',equal(await menuIds(alice),[])&&equal(await menuIds(carol),[]))
  const tool=await api(admin,'/resources','POST',{type:'TOOL',name:prefix+'-功能独立性',ownerOrgId:'group',config:{kind:'HTTP',readOnly:true,url:'http://127.0.0.1:9/menu-verification'},explicitBindings:[]})
  resources.add(tool.id);save();await api(admin,'/resources/'+tool.id+'/publish','POST',{})
  check('仅菜单授权不授予合成工具USE',(await api(alice,'/resources?action=USE')).every(row=>row.id!==tool.id))
  let mixed=await createBundle(admin,'混合包',['models'],[tool.id]);await grantBundle(mixed,'USER','alice')
  check('混合包独立提供菜单与功能权限',equal(await menuIds(alice),['models'])&&(await api(alice,'/resources?action=USE')).some(row=>row.id===tool.id))
    const key = await api(admin, '/api-keys', 'POST', {
        name: prefix + '-Key隔离',
        ownerOrgId: 'group',
        bundleIds: [mixed.id],
        enabled: true
    })
  keys.add(key.id);save()
  const keyContext=await newContext(),keyHeaders={authorization:'Bearer '+key.secret}
  check('Key仍按混合包功能成员获取资源',(await api(keyContext,'/resources', 'GET',undefined,200,keyHeaders)).some(row=>row.id===tool.id))
    const navigation = await api(keyContext, '/navigation', 'GET', undefined, 200, keyHeaders)
    check('Key可调用导航接口但不获得菜单', Array.isArray(navigation.menuIds) && navigation.menuIds.length === 0)
  mixed=await editBundle(admin,mixed,{menuIds:[]})
  check('移除菜单不撤销原功能资源USE',equal(await menuIds(alice),[])&&(await api(alice,'/resources?action=USE')).some(row=>row.id===tool.id))
  check('移除菜单不改变Key功能资源范围',(await api(keyContext,'/resources','GET',undefined,200,keyHeaders)).some(row=>row.id===tool.id))
  mixed=await editBundle(admin,mixed,{resourceIds:[],menuIds:['models']})
  check('移除功能成员仍保留获配菜单',equal(await menuIds(alice),['models'])&&(await api(alice,'/resources?action=USE')).every(row=>row.id!==tool.id))
  check('菜单不能为Key伪造功能资源',(await api(keyContext,'/resources','GET',undefined,200,keyHeaders)).every(row=>row.id!==tool.id))
  await focus(alicePage);await sidebar(alicePage,['models'],catalog)
  await alicePage.setViewportSize({width:390,height:844});await alicePage.getByRole('button',{name:'展开导航',exact:true}).click()
  check('移动端侧栏只展示获配菜单',await alicePage.locator('.sidebar.open').isVisible()&&await sidebar(alicePage,['models'],catalog))
  await alicePage.screenshot({path:path.join(out,'mobile-menu.png')})
  await alicePage.locator('nav a[href="/models"]').click()
  check('点击菜单关闭移动端导航',await alicePage.locator('.sidebar.open').count()===0)
  await alicePage.setViewportSize({width:1440,height:1000})
  await alicePage.route('**/api/navigation',route=>route.fulfill({status:503,contentType:'application/json',body:JSON.stringify({code:'DEPENDENCY_UNAVAILABLE',message:'菜单加载验收'})}))
  await focus(alicePage);await alicePage.getByText('菜单加载失败',{exact:true}).waitFor()
  check('菜单加载失败不回退全部权限',await alicePage.locator('nav .nav-item').count()===0)
  await alicePage.unroute('**/api/navigation');await alicePage.locator('.nav-error').getByRole('button',{name:'重试',exact:true}).click()
  check('菜单错误可重试恢复',await sidebar(alicePage,['models'],catalog))
  await deleteBundle(mixed);await focus(alicePage)
  check('删除混合包后侧栏恢复无菜单',await sidebar(alicePage,[],catalog))
  await page.reload({waitUntil:'networkidle'})
  await page.locator('.bundle-option').filter({hasText:pure.name}).click()
  const grantAgain=await grantBundle(pure,'USER','alice')
  await page.reload({waitUntil:'networkidle'});await page.locator('.bundle-option').filter({hasText:pure.name}).click()
  const row=page.locator('tbody tr').filter({hasText:'alice'})
  await row.getByRole('button',{name:'撤销',exact:true}).click()
  const revokedResponse=page.waitForResponse(response=>response.url().endsWith('/api/resource-bundle-grants/'+grantAgain.id)&&response.request().method()==='DELETE')
  await page.getByRole('dialog',{name:'确认撤销',exact:true}).getByRole('button',{name:'确认撤销',exact:true}).click();assert.equal((await revokedResponse).status(),200);grants.delete(grantAgain.id);save()
  check('浏览器撤销包分配立即影响菜单API',equal(await menuIds(alice),[]))
  await page.getByRole('button',{name:'删除',exact:true}).click()
  const deletedResponse=page.waitForResponse(response=>response.url().endsWith('/api/resource-bundles/'+pure.id)&&response.request().method()==='DELETE')
  await page.getByRole('dialog',{name:'确认删除',exact:true}).getByRole('button',{name:'确认删除',exact:true}).click();assert.equal((await deletedResponse).status(),200);bundles.delete(pure.id);save()
  check('浏览器删除资源包成功且原管理员菜单保留',!(await api(admin,'/resource-bundles')).some(row=>row.id===pure.id)&&(await menuIds(admin)).length===15)
  check('浏览器无未处理脚本异常',report.pageErrors.length===0)
  report.status='PASS'
}catch(error){report.status='FAIL';report.error=error.stack;console.error(error.stack);process.exitCode=1;await page.screenshot({path:path.join(out,'failure.png')}).catch(()=>{})}
finally{
  // 只清理manifest中记录的本轮对象；审计记录按平台约定保留。
  for(const id of [...keys])try{await api(admin,'/api-keys/'+id,'DELETE');keys.delete(id);report.cleanup.push({kind:'key',id,status:'DELETED'})}catch(error){report.cleanup.push({kind:'key',id,status:'FAILED',message:error.message})}
  for(const id of [...grants.keys()])try{await api(admin,'/resource-bundle-grants/'+id,'DELETE');grants.delete(id);report.cleanup.push({kind:'grant',id,status:'DELETED'})}catch(error){report.cleanup.push({kind:'grant',id,status:'FAILED',message:error.message})}
  for(const id of [...bundles.keys()])try{await api(admin,'/resource-bundles/'+id,'DELETE');bundles.delete(id);report.cleanup.push({kind:'bundle',id,status:'DELETED'})}catch(error){report.cleanup.push({kind:'bundle',id,status:'FAILED',message:error.message})}
  for(const id of [...resources])try{await api(admin,'/resources/'+id,'DELETE');resources.delete(id);report.cleanup.push({kind:'resource',id,status:'DELETED'})}catch(error){report.cleanup.push({kind:'resource',id,status:'FAILED',message:error.message})}
  for(const context of contexts)await context.request.post(base+'/api/auth/logout').catch(()=>{})
  if(report.cleanup.some(item=>item.status==='FAILED')){report.status='FAIL';process.exitCode=1}
  save();await browser.close()
  console.log(`MENU_PERMISSIONS_${report.status} checks=${report.checks.filter(item=>item.status==='PASS').length}/${report.checks.length} evidence=${out}`)
}
