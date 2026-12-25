/** 单独核验 Chrome 固定假麦克风，留存实际上传录音及能量指标，不替换业务请求。 */
import {createRequire} from 'node:module'
import fs from 'node:fs/promises'
import path from 'node:path'
import {fileURLToPath} from 'node:url'
const require=createRequire(import.meta.url),{chromium}=require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../../..'),output=path.join(root,'evidence/acceptance/browser/voice')
const source=path.join(output,'microphone-source-48k.wav'),asrId=process.env.VOICE_ASR_RESOURCE_ID
if(!asrId)throw Error('VOICE_ASR_RESOURCE_ID不能为空')
const context=await chromium.launchPersistentContext(path.join(root,'web/node_modules/.cache/acceptance-voice-browser'),{executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,chromiumSandbox:true,viewport:{width:1440,height:1000},permissions:['microphone'],args:['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream',`--use-file-for-fake-audio-capture=${source}`]})
const page=context.pages()[0]||await context.newPage();page.setDefaultTimeout(30000)
let recorded,audio,transcript,error
// 只观察原生 MediaRecorder 的真实 dataavailable，原始 start 调用和业务 fetch 均保持执行。
await page.addInitScript(()=>{const start=MediaRecorder.prototype.start;MediaRecorder.prototype.start=function(...args){window.__recordingCapture=new Promise(resolve=>this.addEventListener('dataavailable',async event=>resolve(Array.from(new Uint8Array(await event.data.arrayBuffer()))),{once:true}));return start.apply(this,args)}})
try{
 await page.goto('http://127.0.0.1:15173/workbench',{waitUntil:'networkidle'});await page.locator('.app-shell,.login-card').first().waitFor();if(await page.locator('.login-card').count()){await page.locator('.login-card select').selectOption('admin');await page.getByRole('button',{name:'进入工作空间',exact:true}).click();await page.locator('.app-shell').waitFor()}
 await page.getByTitle('语音工作室',{exact:true}).click();await page.getByLabel('ASR 模型').selectOption(asrId);await page.getByRole('button',{name:'开始录音',exact:true}).click();await page.getByRole('button',{name:'停止并转写',exact:true}).waitFor();await page.waitForTimeout(8500);const responsePromise=page.waitForResponse(response=>response.url().endsWith('/voice/transcribe'));await page.getByRole('button',{name:'停止并转写',exact:true}).click();const response=await responsePromise;await response.finished();recorded=Buffer.from(await page.evaluate(()=>window.__recordingCapture));await fs.writeFile(path.join(output,'recorded.webm'),recorded);await page.waitForTimeout(200);transcript=await page.getByLabel('转写确认（可修改）').inputValue();audio=await page.evaluate(async base64=>{const bytes=Uint8Array.from(atob(base64),character=>character.charCodeAt(0)),context=new AudioContext(),buffer=await context.decodeAudioData(bytes.buffer);let sum=0,peak=0;const samples=buffer.getChannelData(0);for(const value of samples){sum+=value*value;peak=Math.max(peak,Math.abs(value))}await context.close();return {duration:buffer.duration,sampleRate:buffer.sampleRate,channels:buffer.numberOfChannels,peak,rms:Math.sqrt(sum/samples.length)}},recorded.toString('base64'));await page.screenshot({path:path.join(output,'03-microphone-transcription.png'),fullPage:false});if(!transcript.includes('深圳能源')||!transcript.includes('语音'))throw Error('固定假麦录音未保留已知合成语义')
}catch(cause){error=cause.message}
finally{await fs.writeFile(path.join(output,'recording-results.json'),JSON.stringify({timestamp:new Date().toISOString(),status:error?'FAIL':'PASS',source:'Chrome固定假麦克风输入供应商真实TTS合成WAV，48kHz双声道；实际UI MediaRecorder录制，不代表真人麦克风验收',asrId,sourcePath:source,recordedBytes:recorded?.length,audio,transcript,error},null,2));await context.close()}
console.log(JSON.stringify({marker:'VOICE_RECORDING_VERIFICATION_FINISHED',status:error?'FAIL':'PASS',audio,transcript,error},null,2));if(error)process.exitCode=1
