<script lang="ts">
/** 只生成服务端已有适配器的配置；厂商预设不代表其他专有协议已被实现。 */
export function modelConnection(profile: string) {
  const common = { protocol: 'OPENAI_COMPATIBLE', capabilities: ['CHAT'], rerankProtocol: 'OPENAI_COMPATIBLE', asrProtocol: 'OPENAI_MULTIPART', ttsProtocol: 'OPENAI_AUDIO' }
  if (profile === 'DASHSCOPE_RERANK') return { ...common, protocol: 'DASHSCOPE', baseUrl: 'https://dashscope.aliyuncs.com/api/v1', capabilities: ['RERANK'], rerankProtocol: 'DASHSCOPE' }
  if (profile === 'DASHSCOPE_ASR') return { ...common, baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1', capabilities: ['ASR'], asrProtocol: 'DASHSCOPE_CHAT_AUDIO' }
  if (profile === 'DASHSCOPE_TTS') return { ...common, protocol: 'DASHSCOPE', baseUrl: 'https://dashscope.aliyuncs.com/api/v1', capabilities: ['TTS'], ttsProtocol: 'DASHSCOPE' }
  return { ...common, baseUrl: profile === 'DEEPSEEK' ? 'https://api.deepseek.com/v1' : profile === 'DASHSCOPE_COMPATIBLE' ? 'https://dashscope.aliyuncs.com/compatible-mode/v1' : profile === 'OPENAI' ? 'https://api.openai.com/v1' : '' }
}
</script>
<script setup lang="ts">
// 四步完成真实资源草稿配置，保存与发布分开，不以预设代替连通性检查。
import {computed, reactive, ref} from 'vue'
import CredentialField from './CredentialField.vue'
import Icon from './Icon.vue'
import OrganizationPicker from './OrganizationPicker.vue'
import { useEditorDraft } from '../lib/editorGuard'
import type {Json} from '../lib/types'
const props = defineProps<{ saving?: boolean }>()
const emit = defineEmits<{ save: [value: Json]; cancel: [] }>()
const step = ref(0), provider = ref('CUSTOM'), profile = ref('CUSTOM')
const form = reactive<Json>({ type: 'MODEL', name: '', description: '', ownerOrgId: '', category: '', tags: [], emoji: '🧠', versionNotes: '', bindings: [], config: { ...modelConnection('CUSTOM'), provider: '自定义', model: '', contextWindow: 32768, supportedReasoningEfforts: [], maxTokens: 4096, temperature: 0.7, timeoutSeconds: 60 } })
const steps = ['选择厂商', '配置接入', '配置模型', '确认草稿']
const stepDescriptions = ['选择模型服务提供方，应用对应的接入预设。', '填写服务地址与凭证，建立模型连接配置。', '填写模型标识，并声明服务实际支持的能力。', '核对以下信息，确认后保存为模型草稿。']
const capabilityLabels: Record<string, string> = {
  CHAT: '对话',
  VISION: '视觉理解',
  EMBEDDING: '向量嵌入',
  RERANK: '重排',
  ASR: '语音识别',
  TTS: '语音合成'
}
const profiles = computed(() => provider.value === 'DASHSCOPE' ? [ { id: 'DASHSCOPE_COMPATIBLE', name: 'OpenAI-compatible 聊天/视觉/向量' }, { id: 'DASHSCOPE_RERANK', name: 'DashScope 专用重排' }, { id: 'DASHSCOPE_ASR', name: 'DashScope chat input_audio 语音识别' }, { id: 'DASHSCOPE_TTS', name: 'DashScope 专用语音合成' } ] : [{ id: provider.value, name: 'OpenAI-compatible' }])
const allowedCapabilities = computed(() => ({ DASHSCOPE_RERANK: ['RERANK'], DASHSCOPE_ASR: ['ASR'], DASHSCOPE_TTS: ['TTS'], DASHSCOPE_COMPATIBLE: ['CHAT', 'VISION', 'EMBEDDING'] } as Record<string, string[]>)[profile.value] || ['CHAT', 'VISION', 'EMBEDDING', 'RERANK', 'ASR', 'TTS'])
function configure() { Object.assign(form.config, modelConnection(profile.value)) }
function chooseProvider() { form.config.provider = ({ OPENAI: 'OpenAI', DEEPSEEK: 'DeepSeek', DASHSCOPE: '阿里云 DashScope', CUSTOM: '自定义' } as Record<string, string>)[provider.value]; profile.value = provider.value === 'DASHSCOPE' ? 'DASHSCOPE_COMPATIBLE' : provider.value; configure() }
function toggle(value: string) { const selected: string[] = form.config.capabilities; form.config.capabilities = selected.includes(value) ? selected.filter(item => item !== value) : [...selected, value] }
function next() { if (step.value < 3) { if (step.value === 2 && !form.config.capabilities.length) return; step.value++ } else emit('save', JSON.parse(JSON.stringify(form))) }
// 表单快照与无效 JSON 都参与关闭保护，浏览候选与切换标签不算修改。
useEditorDraft(() => form, {busy: () => !!props.saving})
</script>
<template>
  <form :aria-busy="!!props.saving" class="model-wizard" @submit.prevent="next">
    <ol aria-label="模型配置进度" class="model-wizard-steps">
      <li v-for="(label,index) in steps" :key="label" :aria-current="step === index ? 'step' : undefined"
          :class="{ current: step === index, complete: step > index }">
        <span class="model-step-number"><Icon v-if="step > index" :size="15" name="Check"/><template v-else>{{
            index + 1
          }}</template></span>
        <span>{{ label }}</span><span v-if="step > index" class="sr-only">（已完成）</span>
      </li>
    </ol>
    <div class="model-wizard-heading">
      <div><h3>{{ steps[step] }}</h3>
        <p>{{ stepDescriptions[step] }}</p></div>
      <span class="model-step-count">{{ step + 1 }} / {{ steps.length }}</span>
    </div>
    <fieldset :disabled="props.saving">
      <div v-if="step === 0" class="form-grid"><label class="field span-2"><span>模型厂商</span>
        <UiSelect v-model="provider" @change="chooseProvider">
          <option value="CUSTOM">自定义 / 本地兼容服务</option>
          <option value="OPENAI">OpenAI</option>
          <option value="DEEPSEEK">DeepSeek</option>
          <option value="DASHSCOPE">阿里云 DashScope</option>
        </UiSelect>
      </label>
        <div class="notice-box span-2">
          <Icon name="Info"/>
          <p>通用接入使用 OpenAI-compatible。DashScope 仅列出当前已实现的重排、chat input_audio 识别和语音合成适配器；厂商其他原生
            API 不在此向导承诺范围内。</p></div>
      </div>
      <div v-else-if="step === 1" class="form-grid"><label class="field span-2"><span>接入方式</span>
        <UiSelect v-model="profile" @change="configure">
          <option v-for="item in profiles" :key="item.id" :value="item.id">{{ item.name }}</option>
        </UiSelect>
      </label><label class="field span-2"><span>API 基础地址</span><input v-model="form.config.baseUrl" placeholder="https://model.example/v1"
                                                                          required
                                                                          type="url"><small>填写基础地址，不填写
        /chat/completions；各能力路径由当前适配器追加。</small></label><label class="field span-2"><span>凭证引用</span>
        <CredentialField v-model="form.config.credentialRef"/>
        <small>公共或本地服务可留空。密钥通过现有凭证入口保存，不写入资源 JSON。</small></label><label class="field"><span>超时（秒）</span><input
          v-model.number="form.config.timeoutSeconds" max="600" min="1" required type="number"></label></div>
      <div v-else-if="step === 2" class="form-grid"><label class="field"><span>资源名称</span><input v-model="form.name"
                                                                                                     maxlength="160"
                                                                                                     required></label>
        <div class="field"><span>维护组织</span>
          <OrganizationPicker v-model="form.ownerOrgId" :disabled="props.saving" label="维护组织" required/>
        </div>
        <label class="field span-2"><span>服务端模型标识</span><input v-model="form.config.model" placeholder="例如：qwen-plus"
                                                                      required><small>手动填写真实服务提供的模型
          ID；平台不会伪造已发现模型列表。</small></label>
        <div class="field span-2"><span>能力声明</span>
          <div class="checkbox-list"><label v-for="cap in allowedCapabilities" :key="cap" class="check-chip"><input
              :checked="form.config.capabilities.includes(cap)" type="checkbox" @change="toggle(cap)">{{ cap }}</label>
          </div>
          <small v-if="!form.config.capabilities.length" class="text-danger">至少选择一项能力</small></div>
        <div v-if="form.config.capabilities.includes('CHAT')" class="field span-2">
          <span>模型真实支持的推理等级（可留空）</span>
          <div class="checkbox-list"><label v-for="effort in ['low','medium','high']" :key="effort"
                                            class="check-chip"><input v-model="form.config.supportedReasoningEfforts"
                                                                      :value="effort" type="checkbox">{{
              effort
            }}</label></div>
          <small>未配置时不发送推理参数；不要按厂商品牌推断支持情况。</small></div>
        <label class="field"><span>上下文窗口（Token）</span><input v-model.number="form.config.contextWindow"
                                                                  min="1" required type="number"></label><label
            class="field"><span>最大输出 Token</span><input v-model.number="form.config.maxTokens" min="1" required
                                                            type="number"></label><label
            class="field span-2"><span>资源说明</span><textarea v-model="form.description" rows="2"></textarea></label>
      </div>
      <div v-else class="model-review">
        <div class="model-review-identity">
          <span class="model-review-icon"><Icon :size="23" name="Cpu"/></span>
          <div class="model-review-name"><h4>{{ form.name }}</h4><code>{{ form.config.model }}</code></div>
          <span class="badge">待保存草稿</span>
        </div>
        <dl class="model-review-details">
          <div>
            <dt>模型厂商</dt>
            <dd>{{ form.config.provider }}</dd>
          </div>
          <div>
            <dt>接入协议</dt>
            <dd><code>{{ form.config.protocol }}</code></dd>
          </div>
          <div class="model-review-wide">
            <dt>API 基础地址</dt>
            <dd><code>{{ form.config.baseUrl }}</code></dd>
          </div>
          <div>
            <dt>模型能力</dt>
            <dd class="model-review-capabilities">
              <span v-for="cap in form.config.capabilities" :key="cap" :title="cap"
                    class="model-capability">{{ capabilityLabels[cap] || cap }}</span>
            </dd>
          </div>
          <div>
            <dt>上下文窗口</dt>
            <dd class="model-review-number">{{ Number(form.config.contextWindow).toLocaleString('en-US') }}
              <span>Token</span></dd>
          </div>
          <div v-if="form.config.capabilities.includes('CHAT')">
            <dt>最大输出</dt>
            <dd class="model-review-number">{{ Number(form.config.maxTokens).toLocaleString('en-US') }}
              <span>Token</span></dd>
          </div>
          <div v-if="form.config.capabilities.includes('RERANK')">
            <dt>重排适配器</dt>
            <dd><code>{{ form.config.rerankProtocol }}</code></dd>
          </div>
          <div v-if="form.config.capabilities.includes('ASR')">
            <dt>语音识别适配器</dt>
            <dd><code>{{ form.config.asrProtocol }}</code></dd>
          </div>
          <div v-if="form.config.capabilities.includes('TTS')">
            <dt>语音合成适配器</dt>
            <dd><code>{{ form.config.ttsProtocol }}</code></dd>
          </div>
          <div v-if="form.description" class="model-review-wide">
            <dt>资源说明</dt>
            <dd class="model-review-description">{{ form.description }}</dd>
          </div>
        </dl>
        <div class="model-review-notice">
          <Icon :size="17" name="Info"/>
          <p>保存后可在模型目录中检查能力，验证通过后再发布。创建草稿不会自动连接或发布模型。</p>
        </div>
      </div>
    </fieldset>
    <div class="editor-actions model-wizard-actions">
      <button :disabled="props.saving" class="button model-wizard-cancel" type="button" @click="emit('cancel')">取消
      </button>
      <button v-if="step > 0" :disabled="props.saving" class="button" type="button" @click="step--">上一步</button>
      <button :disabled="props.saving || (step === 2 && !form.config.capabilities.length)" class="button primary">
        <Icon v-if="props.saving" :size="16" class="model-saving-icon" name="LoaderCircle"/>
        {{ step === 3 ? (props.saving ? '保存中…' : '创建模型草稿') : '下一步' }}
      </button>
    </div>
  </form>
</template>
<style scoped>
.model-wizard {
  min-width: 0;
}

.model-wizard-steps {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 16px;
  padding: 0 0 22px;
  margin: 0 0 24px;
  list-style: none;
  border-bottom: 1px solid var(--border);
}

.model-wizard-steps li {
  position: relative;
  display: flex;
  align-items: center;
  gap: 9px;
  min-width: 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.5;
}

.model-wizard-steps li:not(:last-child)::after {
  content: '';
  flex: 1;
  height: 1px;
  margin-left: 4px;
  background: var(--border);
}

.model-step-number {
  display: inline-flex;
  flex: 0 0 28px;
  align-items: center;
  justify-content: center;
  height: 28px;
  border: 1px solid var(--border);
  border-radius: 50%;
  background: var(--surface);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.model-wizard-steps .current {
  color: var(--primary-ink);
  font-weight: 600;
}

.current .model-step-number {
  color: var(--surface);
  background: var(--text);
  border-color: var(--text);
}

.complete .model-step-number {
  color: var(--primary-ink);
  border-color: color-mix(in srgb, var(--primary) 25%, var(--border));
  background: var(--primary-soft);
}

.model-wizard-heading {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 22px;
}

.model-wizard-heading h3 {
  margin: 0 0 4px;
  color: var(--text);
  font-size: 16px;
  font-weight: 600;
}

.model-wizard-heading p {
  margin: 0;
  color: var(--muted);
  font-size: 13px;
  line-height: 1.7;
}

.model-step-count {
  flex-shrink: 0;
  padding-top: 3px;
  color: var(--muted);
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.model-wizard :deep(.form-grid) {
  column-gap: 24px;
}

.model-wizard :deep(.field) {
  margin-bottom: 22px;
}

.model-review {
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  overflow: hidden;
}

.model-review-identity {
  display: flex;
  align-items: center;
  gap: 13px;
  padding: 20px;
  background: var(--soft);
  border-bottom: 1px solid var(--border);
}

.model-review-icon {
  display: inline-flex;
  flex-shrink: 0;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  background: var(--surface);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  color: var(--text-secondary);
}

.model-review-name {
  flex: 1;
  min-width: 0;
}

.model-review-name h4 {
  margin: 0 0 3px;
  color: var(--text);
  font-size: 17px;
  font-weight: 600;
  line-height: 1.5;
  overflow-wrap: anywhere;
}

.model-review-name code {
  color: var(--muted);
  font-size: 12px;
  overflow-wrap: anywhere;
}

.model-review-identity > .badge {
  align-self: flex-start;
  background: var(--surface);
  border: 1px solid var(--border);
  color: var(--text-secondary);
}

.model-review-details {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 22px 32px;
  margin: 0;
  padding: 22px 20px;
}

.model-review-details > div {
  min-width: 0;
}

.model-review-wide {
  grid-column: 1 / -1;
}

.model-review-details dt {
  margin: 0 0 7px;
  color: var(--muted);
  font-size: 12px;
  line-height: 1.5;
}

.model-review-details dd {
  margin: 0;
  color: var(--text);
  font-size: 14px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}

.model-review-details code {
  font-size: 12px;
}

.model-review-capabilities {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.model-capability {
  display: inline-flex;
  align-items: center;
  padding: 3px 9px;
  border: 1px solid var(--border);
  border-radius: 4px;
  color: var(--text-secondary);
  background: var(--soft);
  font-size: 12px;
}

.model-review-number {
  font-variant-numeric: tabular-nums;
}

.model-review-number span {
  margin-left: 3px;
  color: var(--muted);
  font-size: 12px;
}

.model-review-description {
  white-space: pre-wrap;
}

.model-review-notice {
  display: flex;
  align-items: flex-start;
  gap: 9px;
  padding: 14px 20px;
  border-top: 1px solid var(--border);
  color: var(--muted);
}

.model-review-notice > svg {
  flex-shrink: 0;
  margin-top: 2px;
}

.model-review-notice p {
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
}

.model-wizard-actions {
  position: sticky;
  bottom: 0;
  z-index: 1;
  margin-top: 24px;
  padding: 18px 0 2px;
  background: var(--surface);
}

.model-wizard-actions::after {
  content: '';
  position: absolute;
  top: 100%;
  left: 0;
  right: 0;
  height: 24px;
  background: var(--surface);
}

.model-wizard-cancel {
  margin-right: auto;
}

.model-saving-icon {
  animation: model-saving 1s linear infinite;
}

.sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip-path: inset(50%);
  white-space: nowrap;
  border: 0;
}

@keyframes model-saving {
  to {
    transform: rotate(360deg);
  }
}

@media (prefers-reduced-motion: reduce) {
  .model-saving-icon {
    animation: none;
  }
}

@media (max-width: 600px) {
  .model-wizard-steps {
    gap: 8px;
    padding-bottom: 18px;
    margin-bottom: 20px;
  }

  .model-wizard-steps li {
    flex-direction: column;
    gap: 7px;
    text-align: center;
    font-size: 11px;
  }

  .model-wizard-steps li:not(:last-child)::after {
    position: absolute;
    top: 14px;
    left: calc(50% + 22px);
    width: calc(100% - 36px);
    margin: 0;
  }

  .model-step-number {
    flex-basis: auto;
    width: 28px;
  }

  .model-wizard-heading {
    margin-bottom: 18px;
  }

  .model-wizard-heading p {
    font-size: 12px;
  }

  .model-review-identity {
    display: grid;
    grid-template-columns: 44px minmax(0, 1fr);
    align-items: start;
    padding: 16px;
    gap: 10px;
  }

  .model-review-name h4 {
    font-size: 16px;
  }

  .model-review-identity > .badge {
    grid-column: 2;
    justify-self: start;
  }

  .model-review-details {
    padding: 18px 16px;
    gap: 20px;
    grid-template-columns: minmax(0, 1fr);
  }

  .model-review-notice {
    padding: 13px 16px;
  }

  .model-wizard-actions {
    gap: 8px;
  }

  .model-wizard-actions .button {
    min-height: 44px;
    padding-inline: 11px;
    font-size: 12px;
  }
}
</style>
