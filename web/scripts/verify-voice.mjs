import assert from 'node:assert/strict'
import fs from 'node:fs'

// 执行实际 Vue 消费函数，校验增量 ASR、完整转写和 TTS 文件事件的兼容边界。
const source=fs.readFileSync(new URL('../src/components/VoicePanel.vue',import.meta.url),'utf8')
const body=source.match(/function consume\(event: RunEvent\) \{([\s\S]*?)\n\}/)?.[1]
assert.ok(body,'找不到语音事件消费函数')
const transcript={value:''},audioId={value:''},errors=[]
const consume=new Function('event','transcript','audioId','report',body.replace('event as any','event'))
const send=(type,payload)=>consume({type,payload},transcript,audioId,error=>errors.push(error.message))
let checks=0
send('capability.result',{delta:'深圳',text:'深圳',partial:true});send('capability.result',{delta:'能源',text:'能源',partial:true});assert.equal(transcript.value,'深圳能源');checks++
send('capability.result',{text:'完整识别结果'});assert.equal(transcript.value,'完整识别结果');checks++
send('transcript.delta',{text:'，追加'});assert.equal(transcript.value,'完整识别结果，追加');checks++
send('capability.result',{text:'片段',partial:true});assert.equal(transcript.value,'完整识别结果，追加片段');checks++
send('capability.result',{file:{id:'audio-file'}});assert.equal(audioId.value,'audio-file');assert.equal(transcript.value,'完整识别结果，追加片段');checks++
send('capability.failure',{message:'供应商错误'});assert.deepEqual(errors,['供应商错误']);assert.equal(transcript.value,'完整识别结果，追加片段');checks++
console.log(`VOICE_CONSUMPTION_VERIFICATION_PASSED checks=${checks}`)
