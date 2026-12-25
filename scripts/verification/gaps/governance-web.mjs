// 直接解析当前Vue源码，并用浏览器替身运行真实偏好模块；不生成前端构建产物。
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'
import vm from 'node:vm'
import crypto from 'node:crypto'
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../../..')
const output=path.join(root,'evidence/gaps/governance-web')
fs.mkdirSync(output,{recursive:true})
const require=createRequire(path.join(root,'web/package.json'))
const {parse,compileScript,compileTemplate}=require('@vue/compiler-sfc'),ts=require('typescript')
const results=[],sources={}
function check(name,condition){if(!condition)throw Error(name);results.push(name);console.log(`PASS ${name}`)}
for(const name of ['OperationsView.vue','OrganizationView.vue','PersonalView.vue']){
  const file=path.join(root,'web/src/views',name),source=fs.readFileSync(file,'utf8');sources[name]=crypto.createHash('sha256').update(source).digest('hex')
  const parsed=parse(source,{filename:file});check(`${name}-sfc-parse`,parsed.errors.length===0)
  const script=compileScript(parsed.descriptor,{id:name});const compiled=compileTemplate({source:parsed.descriptor.template.content,filename:file,id:name,compilerOptions:{bindingMetadata:script.bindings,expressionPlugins:['typescript']}})
  check(`${name}-template-compile`,compiled.errors.length===0)
  const transpiled=ts.transpileModule(script.content,{compilerOptions:{target:ts.ScriptTarget.ES2022,module:ts.ModuleKind.ESNext},reportDiagnostics:true});check(`${name}-typescript-syntax`,!transpiled.diagnostics?.some(item=>item.category===ts.DiagnosticCategory.Error))
}
const preferenceFile=path.join(root,'web/src/lib/preferences.ts'),source=fs.readFileSync(preferenceFile,'utf8');sources['preferences.ts']=crypto.createHash('sha256').update(source).digest('hex')
const storage=new Map([['energy:preferences','{broken-json']]),listeners={},style={},rootElement={dataset:{},style:{setProperty:(key,value)=>style[key]=value}},media={matches:true,addEventListener:(key,fn)=>listeners.media=fn}
const exports={},context={exports,localStorage:{getItem:key=>storage.get(key),setItem:(key,value)=>storage.set(key,value)},document:{documentElement:rootElement},window:{matchMedia:()=>media,addEventListener:(key,fn)=>listeners[key]=fn},reactive:value=>value}
const code=ts.transpileModule(source.replace(/^import .*$/gm,''),{compilerOptions:{target:ts.ScriptTarget.ES2022,module:ts.ModuleKind.CommonJS}}).outputText
vm.runInNewContext(code,context)
check('corrupted-local-json-falls-back-without-throw',exports.browserPreferences.theme==='system')
exports.initializePreferences();check('system-theme-initially-resolves-os-dark',rootElement.dataset.theme==='dark')
media.matches=false;listeners.media();check('system-theme-listens-to-os-changes',rootElement.dataset.theme==='light')
exports.saveBrowserPreferences({...exports.browserPreferences,theme:'dark',primaryColor:'#aabbcc',secondaryColor:'#112233',density:'compact',focus:true})
check('explicit-theme-colors-density-focus-applied',rootElement.dataset.theme==='dark'&&rootElement.dataset.density==='compact'&&rootElement.dataset.focus==='true'&&style['--preference-primary']==='#aabbcc'&&style['--preference-secondary']==='#112233')
check('browser-only-preferences-persisted',JSON.parse(storage.get('energy:preferences')).focus===true)
media.matches=false;listeners.media();check('explicit-theme-ignores-os-preference',rootElement.dataset.theme==='dark')
exports.saveBrowserPreferences({...exports.browserPreferences,primaryColor:'url(secret)',focus:false});check('invalid-color-not-injected-and-focus-exits',style['--preference-primary']==='#2563eb'&&rootElement.dataset.focus==='false')
// 使用当前App的真实退出函数，注入Storage写入失败，核验退出和错误展示两条路径。
exports.saveBrowserPreferences({...exports.browserPreferences,focus:true})
const appSource=fs.readFileSync(path.join(root,'web/src/App.vue'),'utf8'),exitFunction=appSource.match(/^function exitFocus\(\) .*$/m)?.[0],visibleErrors=[]
check('actual-app-focus-exit-handler-present',!!exitFunction)
const storageFailure=new Error('SYNTHETIC_STORAGE_QUOTA_EXCEEDED')
context.localStorage.setItem=()=>{throw storageFailure}
vm.runInNewContext(`${exitFunction}; exitFocus();`,{browserPreferences:exports.browserPreferences,saveBrowserPreferences:exports.saveBrowserPreferences,report:error=>visibleErrors.push(error)})
check('storage-failure-still-exits-reactive-and-dom-focus',exports.browserPreferences.focus===false&&rootElement.dataset.focus==='false')
check('storage-failure-reported-by-actual-app-handler',visibleErrors.length===1&&visibleErrors[0]===storageFailure)
check('failed-persistence-not-misreported-as-saved',JSON.parse(storage.get('energy:preferences')).focus===true)
const personalSource=fs.readFileSync(path.join(root,'web/src/views/PersonalView.vue'),'utf8'),saveFunction=personalSource.match(/^function savePreferences\(\).*$/m)?.[0],personalErrors=[],successToasts=[]
check('actual-personal-preference-save-handler-present',!!saveFunction)
vm.runInNewContext(`${saveFunction}; savePreferences();`,{preferences:{value:{...exports.browserPreferences,focus:false}},saveBrowserPreferences:exports.saveBrowserPreferences,report:error=>personalErrors.push(error),toast:message=>successToasts.push(message)})
check('failed-save-reports-error-without-success-toast',personalErrors.length===1&&personalErrors[0]===storageFailure&&successToasts.length===0)
sources['App.vue-readonly-handler']=crypto.createHash('sha256').update(appSource).digest('hex')
fs.writeFileSync(path.join(output,'result.json'),JSON.stringify({cwd:root,command:'node scripts/verification/gaps/governance-web.mjs',passed:results.length,checks:results,sources,limitations:['纯Vue语法和偏好逻辑验证；未运行统一vue-tsc/Vite构建或浏览器视觉验收']},null,2))
console.log(`GOVERNANCE_WEB_PASSED ${results.length}`)
