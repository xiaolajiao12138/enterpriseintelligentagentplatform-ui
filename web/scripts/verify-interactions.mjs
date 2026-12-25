import assert from 'node:assert/strict'
import { pendingInteractions } from '../src/lib/interactions.mjs'

// 验证并行人工项按交互标识逐一处理，任一响应不抹去其他等待项。
const required = (id,nodeId=id) => ({type:'interaction.required',payload:{interactionId:id,nodeId,prompt:`补充 ${id}`}})
let checks = 0
const verify = (events,accepted,ids) => {assert.deepEqual(pendingInteractions(events,accepted).map(item=>item.interactionId),ids);checks++}
verify([],[],[])
verify([required('a'),required('b')],[],['a','b'])
verify([required('a'),required('b'),{type:'interaction.responded',payload:{interactionId:'a'}}],[],['b'])
verify([required('a'),required('b')],['b'],['a'])
verify([required('a'),required('a')],[],['a'])
verify([required('a'),required('b'),{type:'interaction.responded',payload:{interactionId:'missing'}}],[],['a','b'])
for(const type of ['interaction.responded','interaction.completed','interaction.accepted'])verify([required('a'),required('b'),{type,payload:{interactionId:'b'}}],[],['a'])
verify([{type:'interaction.required',payload:{id:'legacy'}},{type:'heartbeat',payload:{}}],[],['legacy'])
console.log(`INTERACTION_VERIFICATION_PASSED checks=${checks}`)
