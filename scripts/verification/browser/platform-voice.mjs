/** 真实供应商语音验收：UI 合成/播放/上传/确认，并将合成音频接入 Chrome 假麦克风。 */
import { createRequire } from 'node:module'
import { spawnSync } from 'node:child_process'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
const require=createRequire(import.meta.url)
const {chromium}=require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),'../../..')
const output=path.join(root,'evidence/acceptance/browser/voice')
await fs.mkdir(output,{recursive:true})
const asrId=process.env.VOICE_ASR_RESOURCE_ID,ttsId=process.env.VOICE_TTS_RESOURCE_ID,voice=process.env.VOICE_TTS_VOICE||'Cherry'
if(!asrId||!ttsId){console.error('VOICE_BROWSER_BLOCKED: specify VOICE_ASR_RESOURCE_ID and VOICE_TTS_RESOURCE_ID');process.exit(2)}
const results=[],pageErrors=[],failedRequests=[],sourceText='深圳能源正在验证语音识别和语音合成功能。'
let context,page,sourceFileId,uploadedText,recordedText
const profile=path.join(root,'web/node_modules/.cache/acceptance-voice-browser')
const launch=async(audioPath)=>{context=await chromium.launchPersistentContext(profile,{executablePath:'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',headless:true,chromiumSandbox:true,viewport:{width:1440,height:1000},locale:'zh-CN',permissions:['microphone'],args:audioPath?['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream',`--use-file-for-fake-audio-capture=${audioPath}`]:[]});page=context.pages()[0]||await context.newPage();page.setDefaultTimeout(60000);page.on('pageerror',error=>pageErrors.push(error.message));page.on('response',response=>{if(response.status()>=400&&response.url().includes('/api/')&&!response.url().endsWith('/auth/me'))failedRequests.push({url:new URL(response.url()).pathname,status:response.status()})});await page.goto('http://127.0.0.1:15173/workbench',{waitUntil:'networkidle'});await page.locator('.app-shell,.login-card').first().waitFor();if(await page.locator('.login-card').count()){await page.locator('.login-card select').selectOption('admin');await page.getByRole('button',{name:'进入工作空间',exact:true}).click();await page.locator('.app-shell').waitFor()}}
const openVoice=async()=>{await page.getByTitle('语音工作室',{exact:true}).click();await page.locator('.voice-panel').waitFor();await page.getByLabel('ASR 模型').selectOption(asrId);await page.getByLabel('TTS 模型').selectOption(ttsId)}
const waitTranscript=async()=>{const field=page.getByLabel('转写确认（可修改）');await page.waitForFunction(()=>{const panel=document.querySelector('.voice-panel');const input=panel?.querySelector('textarea');return !!input?.value.trim()&&!panel?.textContent.includes('正在处理真实语音请求')},{},{timeout:90000});return field.inputValue()}
const record=async(title,task)=>{try{await task();results.push({title,status:'PASS'});console.log(`PASS ${title}`)}catch(error){results.push({title,status:'FAIL',message:error.message});console.log(`FAIL ${title}: ${error.message}`);await page?.screenshot({path:path.join(output,`failure-${results.length}.png`),fullPage:true}).catch(()=>{})}}
try{
  await launch()
  await openVoice()
  await record('真实TTS界面合成与HTML音频播放',async()=>{await page.getByLabel('音色').fill(voice);await page.getByLabel('朗读文本').fill(sourceText);await page.getByRole('button',{name:'生成音频',exact:true}).click();await page.locator('.audio-result audio').waitFor({timeout:90000});sourceFileId=await page.locator('.audio-result audio').getAttribute('src');sourceFileId=sourceFileId.match(/\/files\/([^/]+)\//)[1];await page.locator('.audio-result audio').evaluate(async audio=>{await audio.play()});await page.waitForFunction(()=>document.querySelector('.audio-result audio')?.currentTime>0.1);await page.locator('.audio-result audio').evaluate(audio=>audio.pause());const response=await context.request.get(`http://127.0.0.1:15173/api/files/${sourceFileId}/download`);if(!response.ok())throw Error(`合成音频下载失败 ${response.status()}`);const sourcePath=path.join(output,'source-tts-audio');await fs.writeFile(sourcePath,await response.body());const converted=spawnSync('/usr/bin/afconvert',['-f','WAVE','-d','LEI16',sourcePath,path.join(output,'microphone-source.wav')],{encoding:'utf8'});if(converted.status!==0)throw Error(`真实音频转换失败 ${converted.stderr}`);await page.screenshot({path:path.join(output,'01-tts-playback.png'),fullPage:false})})
  await record('真实音频UI上传转写与人工确认插入',async()=>{const sourcePath=path.join(output,'microphone-source.wav');await page.locator('.voice-panel input[type=file]').setInputFiles(sourcePath);uploadedText=await waitTranscript();if(!uploadedText.includes('深圳能源')||!uploadedText.includes('语音'))throw Error(`上传转写未保留已知合成语义：${uploadedText}`);const confirmed=`${uploadedText}（已确认）`;await page.getByLabel('转写确认（可修改）').fill(confirmed);await page.screenshot({path:path.join(output,'02-upload-transcription.png'),fullPage:false});await page.getByRole('button',{name:'插入工作台',exact:true}).click();if(await page.getByRole('textbox',{name:'任务输入'}).inputValue()!==confirmed)throw Error('确认文本没有插入工作台')})
  await context.close();context=undefined
  await launch(path.join(output,'microphone-source.wav'))
  await openVoice()
  await record('真实合成WAV经Chrome固定假麦克风录制并ASR',async()=>{await page.getByRole('button',{name:'开始录音',exact:true}).click();await page.getByRole('button',{name:'停止并转写',exact:true}).waitFor();await page.waitForTimeout(7500);await page.getByRole('button',{name:'停止并转写',exact:true}).click();recordedText=await waitTranscript();await page.screenshot({path:path.join(output,'03-microphone-transcription.png'),fullPage:false});if(!recordedText.includes('深圳能源')||!recordedText.includes('语音'))throw Error(`固定假麦录制转写未保留已知合成语义：${recordedText}`)})
  await record('语音浏览器无运行时异常和HTTP失败',async()=>{if(pageErrors.length||failedRequests.length)throw Error(JSON.stringify({pageErrors,failedRequests}))})
}catch(error){results.push({title:'语音浏览器运行',status:'FAIL',message:error.message})}
finally{await fs.writeFile(path.join(output,'results.json'),JSON.stringify({timestamp:new Date().toISOString(),asrId,ttsId,voice,sourceText,sourceFileId,source:'供应商真实TTS合成音频，经afconvert转换为WAV；没有替换fetch响应',microphoneMode:'Chrome固定假麦克风输入真实TTS音频；验证MediaRecorder及平台ASR链路，不代表真人麦克风或实际环境噪声验收',uploadedText,recordedText,results,pageErrors,failedRequests},null,2));await context?.close()}
console.log(JSON.stringify({marker:'VOICE_BROWSER_VERIFICATION_FINISHED',passed:results.filter(item=>item.status==='PASS').length,failed:results.filter(item=>item.status==='FAIL').length,output},null,2))
if(results.some(item=>item.status==='FAIL'))process.exitCode=1
