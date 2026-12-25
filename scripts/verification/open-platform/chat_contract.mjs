/** 离线验证聊天入口选择与历史路由，断言不产生后端写入。 */
import assert from 'node:assert/strict'
import { chatLocation, chatModelMetadata, isChatModel, latestSessionRun } from '../../../web/src/lib/chatNavigation.mjs'
const model = { id:'model-1', type:'MODEL', status:'PUBLISHED', publishedVersion:1, actions:['USE'], capabilities:['CHAT'] }
const checks = [
  ['CHAT模型可用于默认聊天',() => assert.equal(isChatModel(model),true)],
  ['VISION模型可用于默认聊天',() => assert.equal(isChatModel({...model,capabilities:['VISION']}),true)],
  ['排除向量/语音模型',() => { for (const capability of ['EMBEDDING','RERANK','ASR','TTS']) assert.equal(isChatModel({...model,capabilities:[capability]}),false) }],
  ['发布和USE不可缺少',() => { for (const value of [{status:'DRAFT'},{publishedVersion:0},{actions:['VIEW']}]) assert.equal(!!isChatModel({...model,...value}),false) }],
  ['集中模型元信息兼容',() => assert.deepEqual(chatModelMetadata({...model,modelMetadata:{provider:'本地',model:'vision',capabilities:['VISION'],contextWindow:32768}}),{provider:'本地',model:'vision',capabilities:['VISION'],contextWindow:32768})],
  ['MODEL会话和Run保持默认路由',() => { assert.deepEqual(chatLocation(model,{session:'session-model'}),{path:'/workbench',query:{session:'session-model'}}); assert.deepEqual(chatLocation(model,{run:'run-model'}),{path:'/workbench',query:{run:'run-model'}}) }],
  ['默认模型新建路由持久选择',() => assert.deepEqual(chatLocation(model),{path:'/workbench',query:{model:'model-1'}})],
  ['AGENT和WORKFLOW进入专属路由',() => { for (const type of ['AGENT','WORKFLOW']) assert.deepEqual(chatLocation({id:'app /中文',type},{session:'s'}),{path:'/agents/app%20%2F%E4%B8%AD%E6%96%87/chat',query:{session:'s'}}) }],
  ['草稿调试保留专属身份',() => assert.deepEqual(chatLocation({id:'agent-1',type:'AGENT'},{debug:true}),{path:'/agents/agent-1/chat',query:{debug:'true'}})],
  ['按受理时间恢复最新实际模型',() => assert.equal(latestSessionRun([{id:'r1',sessionId:'s',resourceId:'model-old',acceptedAt:'2026-10-23T01:00:00Z'},{id:'r2',sessionId:'s',resourceId:'model-new',acceptedAt:'2026-10-23T02:00:00Z'},{id:'other',sessionId:'another',acceptedAt:'2026-10-24T02:00:00Z'}],'s').resourceId,'model-new')],
]
for (const [name,check] of checks) { check(); console.log(`PASS ${name}`) }
console.log(`CHAT_CONTRACT_OK ${checks.length}/${checks.length}`)
