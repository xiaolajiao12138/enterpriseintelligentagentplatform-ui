/** 用明确的 WebAudio 媒体输入夹具核验真实 UI 录制、原生编码、供应商 ASR 和确认插入。 */
import { createRequire } from 'node:module'
import fs from 'node:fs/promises'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const { chromium } = require('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/node/node_modules/playwright')
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..')
const output = path.join(root, 'evidence/acceptance/browser/voice')
const sourcePath = path.join(output, 'microphone-source.wav')
const asrId = process.env.VOICE_ASR_RESOURCE_ID
if (!asrId) throw Error('VOICE_ASR_RESOURCE_ID不能为空')
const sourceBase64 = (await fs.readFile(sourcePath)).toString('base64')
const results = [], pageErrors = [], failedRequests = []
let audio, transcript, confirmedText, recordedBytes, mimeType, sourceAudio, error, asrRequests = 0
const context = await chromium.launchPersistentContext(path.join(root, 'web/node_modules/.cache/acceptance-voice-fixture'), {
  executablePath: '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
  headless: true, chromiumSandbox: true, viewport: { width: 1440, height: 1000 }, locale: 'zh-CN'
})
const page = context.pages()[0] || await context.newPage()
page.setDefaultTimeout(90000)
page.on('pageerror', cause => pageErrors.push(cause.message))
page.on('response', response => {
  if (response.status() >= 400 && response.url().includes('/api/') && !response.url().endsWith('/auth/me')) failedRequests.push({ path: new URL(response.url()).pathname, status: response.status() })
})

// 仅将 getUserMedia 输入换成真实 TTS 的 PCM；不替换原生 MediaRecorder、业务 fetch 或响应。
await page.addInitScript(({ sourceBase64 }) => {
  navigator.mediaDevices.getUserMedia = async () => {
    const context = new AudioContext({ sampleRate: 48000 })
    const bytes = Uint8Array.from(atob(sourceBase64), character => character.charCodeAt(0))
    const buffer = await context.decodeAudioData(bytes.buffer)
    const destination = context.createMediaStreamDestination(), source = context.createBufferSource()
    source.buffer = buffer; source.loop = true; source.connect(destination)
    await context.resume(); source.start()
    window.__voiceFixture = { context, source, destination, sourceAudio: { duration: buffer.duration, sampleRate: buffer.sampleRate, channels: buffer.numberOfChannels } }
    return destination.stream
  }
  const start = MediaRecorder.prototype.start
  MediaRecorder.prototype.start = function (...args) {
    window.__recordingCapture = new Promise(resolve => this.addEventListener('dataavailable', async event => resolve({ bytes: Array.from(new Uint8Array(await event.data.arrayBuffer())), mimeType: event.data.type }), { once: true }))
    return start.apply(this, args)
  }
}, { sourceBase64 })

// 只延迟同一真实请求以检查其原生录音能量；静音或无法解码时不消耗供应商调用。
let releaseGate
const gate = new Promise(resolve => { releaseGate = resolve })
await page.route('**/api/voice/transcribe', async route => {
  try {
    const captured = await page.evaluate(() => window.__recordingCapture)
    const recorded = Buffer.from(captured.bytes); recordedBytes = recorded.length; mimeType = captured.mimeType
    await fs.writeFile(path.join(output, 'recorded-fixture.webm'), recorded)
    audio = await page.evaluate(async bytes => {
      const context = new AudioContext(), buffer = await context.decodeAudioData(Uint8Array.from(bytes).buffer)
      let sum = 0, peak = 0
      const samples = buffer.getChannelData(0)
      for (const value of samples) { sum += value * value; peak = Math.max(peak, Math.abs(value)) }
      await context.close()
      return { duration: buffer.duration, sampleRate: buffer.sampleRate, channels: buffer.numberOfChannels, peak, rms: Math.sqrt(sum / samples.length) }
    }, captured.bytes)
    if (!(audio.rms > 0.001) || !(audio.peak > 0.01)) throw Error('原生录音能量不足，已阻止供应商请求')
    asrRequests += 1
    releaseGate({ status: 'PASS' })
    await route.continue()
  } catch (cause) { releaseGate({ status: 'FAIL', message: cause.message }); await route.abort() }
})

try {
  await page.goto('http://127.0.0.1:15173/workbench', { waitUntil: 'networkidle' })
  await page.locator('.app-shell,.login-card').first().waitFor()
  if (await page.locator('.login-card').count()) {
    await page.locator('.login-card select').selectOption('admin')
    await page.getByRole('button', { name: '进入工作空间', exact: true }).click()
    await page.locator('.app-shell').waitFor()
  }
  await page.getByTitle('语音工作室', { exact: true }).click()
  await page.getByLabel('ASR 模型').selectOption(asrId)
  await page.getByRole('button', { name: '开始录音', exact: true }).click()
  await page.getByRole('button', { name: '停止并转写', exact: true }).waitFor()
  sourceAudio = await page.evaluate(() => window.__voiceFixture.sourceAudio)
  await page.waitForTimeout(8500)
  await page.getByRole('button', { name: '停止并转写', exact: true }).click()
  const validated = await gate
  if (validated.status !== 'PASS') throw Error(validated.message)
  results.push({ title: '原生MediaRecorder编码音频可解码且有声', status: 'PASS' })
  await page.waitForFunction(() => {
    const panel = document.querySelector('.voice-panel'), input = panel?.querySelector('textarea')
    return !!input?.value.trim() && !panel?.textContent.includes('正在处理真实语音请求')
  })
  transcript = await page.getByLabel('转写确认（可修改）').inputValue()
  if (!transcript.includes('深圳能源') || !transcript.includes('语音')) throw Error(`原生录制转写未保留已知合成语义：${transcript}`)
  if (asrRequests !== 1) throw Error(`ASR实际请求数不符：${asrRequests}`)
  results.push({ title: '有声WebM经真实供应商ASR保留已知语义', status: 'PASS' })
  confirmedText = `${transcript}（录音已确认）`
  await page.getByLabel('转写确认（可修改）').fill(confirmedText)
  await page.screenshot({ path: path.join(output, '04-fixture-recording-transcription.png'), fullPage: false })
  await page.getByRole('button', { name: '插入工作台', exact: true }).click()
  if (await page.getByRole('textbox', { name: '任务输入' }).inputValue() !== confirmedText) throw Error('录音人工确认文本没有插入工作台')
  results.push({ title: '录音转写可编辑确认并插入真实工作台', status: 'PASS' })
  if (pageErrors.length || failedRequests.length) throw Error(JSON.stringify({ pageErrors, failedRequests }))
  results.push({ title: '无浏览器运行时异常和HTTP失败', status: 'PASS' })
} catch (cause) {
  error = cause.message; results.push({ title: '录音夹具验收', status: 'FAIL', message: error })
  await page.screenshot({ path: path.join(output, 'fixture-recording-failure.png'), fullPage: false }).catch(() => {})
} finally {
  await fs.writeFile(path.join(output, 'fixture-recording-results.json'), JSON.stringify({
    timestamp: new Date().toISOString(), status: error ? 'FAIL' : 'PASS', asrId, sourcePath,
    source: '供应商真实TTS WAV通过AudioContext.decodeAudioData→MediaStreamDestination作为getUserMedia媒体输入夹具；其余UI开始/停止、原生MediaRecorder、真实ASR与确认插入均执行',
    limitation: 'Chrome固定文件假麦克风预检持续静音；本项验证有声媒体录制链路，不代表硬件麦克风、真人语音或环境噪声验收',
    sourceAudio, recordedBytes, mimeType, audio, asrRequests, transcript, confirmedText, results, pageErrors, failedRequests, error
  }, null, 2))
  await context.close()
}
console.log(JSON.stringify({ marker: 'VOICE_FIXTURE_RECORDING_VERIFICATION_FINISHED', passed: results.filter(item => item.status === 'PASS').length, failed: results.filter(item => item.status === 'FAIL').length, audio, transcript, error }, null, 2))
if (error) process.exitCode = 1
