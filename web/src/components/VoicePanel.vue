<script setup lang="ts">
// 浏览器录音经真实 ASR 转写确认，TTS 文件由后端生成。
import {computed, onBeforeUnmount, onMounted, ref} from 'vue'
import Icon from './Icon.vue'
import {api, report, stream} from '../lib/api'
import {toast} from '../lib/state'
import type {Resource, RunEvent} from '../lib/types'

const props = defineProps<{ initialText?: string }>()
const emit = defineEmits<{ insert: [text: string] }>()
const models = ref<Resource[]>([]), asrId = ref(''), ttsId = ref(''), recording = ref(false), processing = ref(false), transcript = ref(''), text = ref(props.initialText || ''), audioId = ref(''), voice = ref('alloy')
let recorder: MediaRecorder | undefined, microphone: MediaStream | undefined
const asrModels = computed(() => models.value.filter(item => !(item.capabilities || item.config?.capabilities) || (item.capabilities || item.config.capabilities).includes('ASR')))
const ttsModels = computed(() => models.value.filter(item => !(item.capabilities || item.config?.capabilities) || (item.capabilities || item.config.capabilities).includes('TTS')))
onMounted(async () => { try { models.value = await api('/resources?type=MODEL&action=USE'); asrId.value = asrModels.value[0]?.id || ''; ttsId.value = ttsModels.value[0]?.id || '' } catch (error) { report(error) } })
onBeforeUnmount(() => { if (recorder?.state === 'recording') recorder.stop(); microphone?.getTracks().forEach(track => track.stop()) })
function consume(event: RunEvent) {
  const payload = event.payload || event as any
  if (/failed|failure|error/.test(event.type || '')) { report(new Error(payload.message || payload.error || '语音处理失败')); return }
  const delta = payload.delta ?? payload.text ?? payload.transcript
  if (typeof delta === 'string') transcript.value = typeof payload.delta === 'string' || payload.partial === true || event.type?.includes('delta') ? transcript.value + delta : delta
  const file = payload.file || payload.audio || payload.artifact
  if (file?.id || payload.fileId) audioId.value = file?.id || payload.fileId
}
async function transcribe(file: File) {
  if (!asrId.value) { toast('请选择已获授权的 ASR 模型', 'info'); return }
  processing.value = true; transcript.value = ''
  const form = new FormData(); form.append('file', file); form.append('modelId', asrId.value)
  try { await stream('/voice/transcribe', 'POST', form, consume) } catch (error) { report(error) } finally { processing.value = false }
}
async function startRecording() {
  if (recording.value) { recorder?.stop(); return }
  if (!navigator.mediaDevices?.getUserMedia || typeof MediaRecorder === 'undefined') { toast('当前浏览器不支持录音，请上传音频文件；录音需要 HTTPS 或 localhost', 'error'); return }
  try {
    microphone = await navigator.mediaDevices.getUserMedia({ audio: true })
    const chunks: BlobPart[] = []
    recorder = new MediaRecorder(microphone)
    recorder.ondataavailable = event => { if (event.data.size) chunks.push(event.data) }
    recorder.onstop = () => { recording.value = false; microphone?.getTracks().forEach(track => track.stop()); const mime = recorder?.mimeType || 'audio/webm'; void transcribe(new File(chunks, `recording.${mime.includes('mp4') ? 'm4a' : mime.includes('ogg') ? 'ogg' : 'webm'}`, { type: mime })) }
    recorder.start(); recording.value = true
  } catch (error) { microphone?.getTracks().forEach(track => track.stop()); report(error) }
}
async function synthesize() {
  processing.value = true; audioId.value = ''
  try { await stream('/voice/synthesize', 'POST', { modelId: ttsId.value, text: text.value, voice: voice.value }, consume) } catch (error) { report(error) } finally { processing.value = false }
}
</script>
<template>
  <div class="voice-panel">
    <div class="form-section">
      <Icon name="Mic"/>
      录音与识别
    </div>
    <label class="field">
      <span>ASR 模型</span>
      <UiSelect v-model="asrId">
        <option value="">选择已配置语音识别能力的模型</option>
        <option v-for="model in asrModels" :key="model.id" :value="model.id">{{ model.name }}</option>
      </UiSelect>
    </label>
    <div class="button-row">
      <button :class="{ 'danger-solid': recording }" :disabled="processing || !asrId" class="button"
              @click="startRecording">
        <Icon :name="recording ? 'Square' : 'Mic'"/>
        {{ recording ? '停止并转写' : '开始录音' }}
      </button>
      <label class="button">
        <Icon name="Upload"/>
        上传音频
        <input :disabled="processing || !asrId" accept="audio/*" class="visually-hidden" type="file"
               @change="($event.target as HTMLInputElement).files?.[0] && transcribe(($event.target as HTMLInputElement).files![0])">
      </label>
      <span v-if="processing" class="text-muted">正在处理真实语音请求…</span>
    </div>
    <label class="field mt">
      <span>转写确认（可修改）</span>
      <textarea v-model="transcript" placeholder="识别结果显示在这里，确认后插入输入框" rows="4"></textarea>
    </label>
    <button :disabled="!transcript" class="button small primary" @click="emit('insert', transcript)">
      <Icon name="CornerDownLeft"/>
      插入工作台
    </button>

    <!-- 暂停展示对话中的文字朗读入口。
    <div class="form-section mt"><Icon name="Volume2" />文字朗读</div>
    <div class="form-grid">
      <label class="field">
        <span>TTS 模型</span>
        <UiSelect v-model="ttsId">
          <option value="">选择语音合成模型</option>
          <option v-for="model in ttsModels" :key="model.id" :value="model.id">{{ model.name }}</option>
        </UiSelect>
      </label>
      <label class="field"><span>音色</span><input v-model="voice" placeholder="alloy"></label>
    </div>
    <label class="field">
      <span>朗读文本</span>
      <textarea v-model="text" rows="4" placeholder="粘贴需要朗读的回答"></textarea>
    </label>
    <button class="button" :disabled="!ttsId || !text.trim() || processing" @click="synthesize"><Icon name="Volume2" />生成音频</button>
    <div v-if="audioId" class="audio-result">
      <audio :src="`/api/files/${audioId}/preview`" controls />
      <a class="text-button" :href="`/api/files/${audioId}/download`">下载音频</a>
    </div>
    -->
    <p class="hint">语音识别使用后端模型。未配置能力时，接口会返回错误。</p>
  </div>
</template>
