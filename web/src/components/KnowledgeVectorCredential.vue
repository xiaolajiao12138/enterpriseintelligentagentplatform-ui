<script lang="ts" setup>
import {computed, ref, watch} from 'vue'
import Icon from './Icon.vue'
import {api} from '../lib/api'
import {toast} from '../lib/state'

type VectorType = 'QDRANT' | 'MILVUS' | 'WEAVIATE' | 'PGVECTOR' | 'ELASTICSEARCH'
const props = defineProps<{
  resourceId?: string
  mode: unknown
  type: unknown
  url: unknown
  credentialRef: unknown
  typePresent: boolean
  urlPresent: boolean
  credentialRefPresent: boolean
  readonly?: boolean
  saving?: boolean
}>()
const emit = defineEmits<{
  mode: [value: string]
  type: [value: string]
  url: [value: string]
  credentialRef: [value: string]
  valid: [value: boolean]
  pending: [value: boolean]
  credentialBusy: [value: boolean]
}>()

const secret = ref('')
const databaseUsername = ref('')
const databasePassword = ref('')
const savingCredential = ref(false)
const credentialError = ref('')
const credentialNotice = ref('')
const supportedTypes: VectorType[] = ['QDRANT', 'MILVUS', 'WEAVIATE', 'PGVECTOR', 'ELASTICSEARCH']
const mode = computed(() => props.mode == null || typeof props.mode === 'string' && !props.mode.trim()
    ? 'DEFAULT'
    : typeof props.mode === 'string' ? props.mode.trim() : props.mode)
const custom = computed(() => mode.value === 'CUSTOM')
const effectiveType = computed(() => props.type == null || typeof props.type === 'string' && !props.type.trim()
    ? 'QDRANT'
    : typeof props.type === 'string' ? props.type.trim() : props.type)
const credentialPattern = /^DB:knowledge\.vector\.[0-9a-f]{64}\.[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/

function isHttpEndpoint(value: string): boolean {
  try {
    const endpoint = new URL(value)
    const authority = value.match(/^[a-z][a-z0-9+.-]*:\/\/([^/?#]*)/i)?.[1] || ''
    return (endpoint.protocol === 'http:' || endpoint.protocol === 'https:')
        && !!endpoint.hostname
        && !authority.includes('@')
        && !endpoint.username
        && !endpoint.password
        && !value.includes('?')
        && !value.includes('#')
        && !endpoint.search
        && !endpoint.hash
  } catch {
    return false
  }
}

function isPostgresEndpoint(value: string): boolean {
  try {
    if (!/^(?:jdbc:)?postgresql:\/\//i.test(value)) return false
    const normalized = value.replace(/^jdbc:/i, '')
    const endpoint = new URL(normalized)
    const authority = normalized.match(/^postgresql:\/\/([^/?#]*)/i)?.[1] || ''
    const queryIndex = normalized.indexOf('?')
    const rawQuery = queryIndex < 0 ? null : normalized.slice(queryIndex + 1)
    return endpoint.protocol === 'postgresql:'
        && !!endpoint.hostname
        && !authority.includes('@')
        && !endpoint.username
        && !endpoint.password
        && /^\/[^/]+$/.test(endpoint.pathname)
        && !normalized.includes('#')
        && (rawQuery === null || /^(?:sslmode=(?:disable|allow|prefer|require|verify-ca|verify-full))$/.test(rawQuery))
        && (!endpoint.port || Number(endpoint.port) >= 1 && Number(endpoint.port) <= 65535)
  } catch {
    return false
  }
}

const errors = computed(() => {
  const result: string[] = []
  if (props.mode != null && typeof props.mode !== 'string') result.push('向量服务模式必须是字符串。')
  else if (typeof mode.value === 'string' && !['DEFAULT', 'CUSTOM'].includes(mode.value)) result.push('不支持的向量服务模式。')

  if (props.typePresent && props.type != null && typeof props.type !== 'string') result.push('向量服务类型必须是字符串。')
  else if (typeof effectiveType.value === 'string' && !supportedTypes.includes(effectiveType.value as VectorType)) result.push('不支持的向量服务类型。')
  if (props.urlPresent && props.url != null && typeof props.url !== 'string') result.push('向量服务 URL 必须是字符串。')
  if (props.credentialRefPresent && props.credentialRef != null && typeof props.credentialRef !== 'string') result.push('向量服务凭证引用必须是字符串。')
  if (typeof props.url === 'string' && props.url.trim() && !(isPostgres.value ? isPostgresEndpoint(props.url.trim()) : isHttpEndpoint(props.url.trim()))) {
    result.push(isPostgres.value ? '请输入有效的 PostgreSQL JDBC 或连接地址。' : '请输入不含用户名、密码、查询参数或片段的 HTTP(S) URL。')
  }
  if (typeof props.credentialRef === 'string' && props.credentialRef.trim() && !credentialPattern.test(props.credentialRef.trim())) result.push('凭证引用格式无效。')

  if (custom.value) {
    if (!supportedTypes.includes(effectiveType.value as VectorType)) result.push('请选择有效的向量服务类型。')
    if (typeof props.url !== 'string' || !props.url.trim()) result.push('请输入向量服务 URL。')
    if (isPostgres.value) {
      if (!displayedCredentialRef.value) result.push('先保存数据库凭证，再保存知识库。')
      if (databaseUsername.value || databasePassword.value) result.push('请先保存或清空未保存的数据库凭证。')
    } else if (secret.value.trim()) result.push('请先保存密钥，或清空未保存的密钥后再保存知识库。')
  }
  return result
})
const displayedMode = computed(() => typeof mode.value === 'string' ? mode.value : '')
const displayedType = computed(() => typeof effectiveType.value === 'string' ? effectiveType.value : '')
const displayedUrl = computed(() => typeof props.url === 'string' ? props.url : '')
const displayedCredentialRef = computed(() => typeof props.credentialRef === 'string' ? props.credentialRef : '')
const isPostgres = computed(() => effectiveType.value === 'PGVECTOR')
const pendingCredential = computed(() => isPostgres.value ? !!databaseUsername.value || !!databasePassword.value : !!secret.value)
const connectionValid = computed(() => custom.value && supportedTypes.includes(effectiveType.value as VectorType)
    && typeof props.url === 'string' && !!props.url.trim() && (isPostgres.value ? isPostgresEndpoint(props.url.trim()) : isHttpEndpoint(props.url.trim())))
watch(errors, value => emit('valid', value.length === 0), {immediate: true})
watch(pendingCredential, value => emit('pending', value), {immediate: true})
watch(mode, value => {
  if (value === 'DEFAULT') clearPendingCredential()
})
watch(isPostgres, clearPendingCredential)
let lastCredentialRef = displayedCredentialRef.value
watch(() => [effectiveType.value, displayedUrl.value] as const, ([type], [previousType]) => {
  if (type !== previousType) clearPendingCredential()
  if (!displayedCredentialRef.value || displayedCredentialRef.value !== lastCredentialRef) return
  emit('credentialRef', '')
  lastCredentialRef = ''
  credentialNotice.value = isPostgres.value
      ? '连接类型或地址已更改，旧凭证引用已清除；如服务需要认证，请重新保存凭证。'
      : '连接类型或地址已更改，旧密钥引用已清除；如服务需要认证，请重新保存密钥。'
})
watch(displayedCredentialRef, value => {
  lastCredentialRef = value
})

function clearPendingCredential() {
  secret.value = ''
  databaseUsername.value = ''
  databasePassword.value = ''
}

function changeMode(value: string) {
  credentialError.value = ''
  if (value === 'DEFAULT') clearPendingCredential()
  emit('mode', value)
}

function changeEndpoint(field: 'type' | 'url', value: string) {
  credentialError.value = ''
  if (field === 'type' && value !== displayedType.value) clearPendingCredential()
  if (displayedCredentialRef.value) {
    emit('credentialRef', '')
    lastCredentialRef = ''
    credentialNotice.value = isPostgres.value
        ? '连接类型或地址已更改，旧凭证引用已清除；如服务需要认证，请重新保存凭证。'
        : '连接类型或地址已更改，旧密钥引用已清除；如服务需要认证，请重新保存密钥。'
  }
  if (field === 'type') emit('type', value)
  else emit('url', value)
}

function clearCredentialRef() {
  emit('credentialRef', '')
  lastCredentialRef = ''
  credentialNotice.value = isPostgres.value ? '已清除凭证引用；如服务需要认证，请保存新凭证。' : '已清除密钥引用；如服务需要认证，请保存新密钥。'
}

async function saveCredential() {
  if (props.readonly || props.saving || savingCredential.value || !connectionValid.value) return
  if (isPostgres.value ? !databaseUsername.value.trim() : !secret.value) return
  savingCredential.value = true
  emit('credentialBusy', true)
  credentialError.value = ''
  try {
    const result = await api<{ credentialRef: string }>('/knowledge-vector-credentials', 'POST', {
      ...(props.resourceId ? {resourceId: props.resourceId} : {}),
      vectorType: effectiveType.value,
      vectorUrl: typeof props.url === 'string' ? props.url : '',
      value: isPostgres.value
          ? JSON.stringify({username: databaseUsername.value, password: databasePassword.value})
          : secret.value,
    })
    if (typeof result?.credentialRef !== 'string' || !credentialPattern.test(result.credentialRef)) throw new Error('invalid credential reference')
    emit('credentialRef', result.credentialRef)
    clearPendingCredential()
    credentialNotice.value = ''
    toast(isPostgres.value ? '数据库凭证已安全保存' : '向量服务密钥已安全保存')
  } catch {
    credentialError.value = isPostgres.value ? '数据库凭证保存失败，请重试。' : '密钥保存失败，请重试。'
  } finally {
    savingCredential.value = false
    emit('credentialBusy', false)
  }
}
</script>

<template>
  <section aria-label="向量连接" class="knowledge-vector-credential">
    <div class="knowledge-vector-header">
      <h3>向量连接</h3>
      <label class="field knowledge-vector-mode">
        <span>连接方式</span>
        <UiSelect :disabled="readonly || saving" :model-value="displayedMode" aria-label="向量服务模式"
                  @update:model-value="changeMode">
          <option v-if="!['DEFAULT','CUSTOM'].includes(displayedMode)" :value="displayedMode" disabled>
            未知模式（不支持保存）
          </option>
          <option value="DEFAULT">使用平台默认</option>
          <option value="CUSTOM">自定义连接</option>
        </UiSelect>
      </label>
    </div>
    <p v-if="!custom && !errors.length" class="hint knowledge-vector-default">使用平台默认连接，无需填写地址和密钥。</p>
    <div v-if="custom" class="knowledge-vector-fields">
      <label class="field">
        <span>数据库类型</span>
        <UiSelect :disabled="readonly || saving || savingCredential" :model-value="displayedType"
                  aria-label="向量服务类型"
                  @update:model-value="changeEndpoint('type', $event)">
          <option value="">请选择</option>
          <option v-if="displayedType && !supportedTypes.includes(displayedType as VectorType)" :value="displayedType"
                  disabled>未知类型（不支持保存）
          </option>
          <option value="QDRANT">Qdrant</option>
          <option value="MILVUS">Milvus</option>
          <option value="WEAVIATE">Weaviate</option>
          <option value="PGVECTOR">PostgreSQL（pgvector）</option>
          <option value="ELASTICSEARCH">Elasticsearch</option>
        </UiSelect>
      </label>
      <label class="field">
        <span>服务地址</span>
        <input :disabled="readonly || saving || savingCredential" :inputmode="isPostgres ? 'text' : 'url'" :placeholder="isPostgres ? 'jdbc:postgresql://db.example.com:5432/knowledge' : effectiveType === 'ELASTICSEARCH' ? 'https://search.example.com' : 'https://vector.example.com'"
               :value="displayedUrl" aria-label="向量服务 URL" autocomplete="url"
               type="text"
               @input="changeEndpoint('url', ($event.target as HTMLInputElement).value)">
      </label>
      <div class="knowledge-vector-key">
        <div v-if="isPostgres && !displayedCredentialRef"
             class="knowledge-vector-secret knowledge-vector-postgres-secret">
          <label class="field">
            <span>数据库用户名</span>
            <input v-model="databaseUsername" :disabled="readonly || saving || savingCredential" aria-label="数据库用户名" autocomplete="username"
                   placeholder="输入数据库用户名" type="text">
          </label>
          <label class="field">
            <span>数据库密码 <small>可选</small></span>
            <input v-model="databasePassword" :disabled="readonly || saving || savingCredential" aria-label="数据库密码" autocomplete="new-password"
                   placeholder="输入数据库密码" type="password">
          </label>
          <button :disabled="readonly || saving || savingCredential || !databaseUsername.trim() || !connectionValid" class="button"
                  type="button"
                  @click="saveCredential">{{ savingCredential ? '保存中…' : '保存数据库凭证' }}
          </button>
        </div>
        <div v-else-if="!isPostgres" class="knowledge-vector-secret">
          <label class="field">
            <span>访问密钥 <small>可选</small></span>
            <input v-model="secret" :disabled="readonly || saving || savingCredential" aria-label="向量服务密钥" autocomplete="new-password"
                   placeholder="输入访问密钥" type="password">
          </label>
          <button :disabled="readonly || saving || savingCredential || !secret || !connectionValid" class="button"
                  type="button"
                  @click="saveCredential">{{ savingCredential ? '保存中…' : '保存密钥' }}
          </button>
        </div>
        <small v-if="isPostgres" class="hint">数据库用户名必填；密码可留空。</small>
        <small v-else class="hint">无需认证可留空；填写后请先保存密钥。</small>
      </div>
      <div v-if="displayedCredentialRef" class="knowledge-vector-reference">
        <div class="knowledge-vector-saved">
          <span><Icon :size="16" name="CircleCheck"/>{{ isPostgres ? '数据库凭证已保存' : '密钥已保存' }}</span>
          <button :disabled="readonly || saving || savingCredential" aria-label="清除已保存密钥引用" class="text-button"
                  type="button" @click="clearCredentialRef">
            清除{{ isPostgres ? '凭证' : '密钥' }}
          </button>
        </div>
        <details>
          <summary>查看{{ isPostgres ? '凭证' : '密钥' }}引用</summary>
          <input :value="displayedCredentialRef" aria-label="向量服务凭证引用" autocomplete="off" readonly>
        </details>
      </div>
      <small v-if="credentialNotice" class="knowledge-vector-notice" role="status">{{ credentialNotice }}</small>
    </div>
    <p v-if="errors.length" class="text-danger" role="alert">{{ [...new Set(errors)].join(' ') }}</p>
    <p v-if="credentialError" class="text-danger" role="alert">{{ credentialError }}</p>
  </section>
</template>

<style scoped>
.knowledge-vector-credential {
  display: grid;
  gap: 18px;
  min-width: 0;
  margin-block: 18px;
  padding-block: 20px;
  border-block: 1px solid var(--border);
}

.knowledge-vector-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.knowledge-vector-header h3 {
  color: var(--text);
  font-size: 14px;
  font-weight: 600;
}

.knowledge-vector-credential .field {
  min-width: 0;
  margin: 0;
  gap: 8px;
}

.knowledge-vector-credential .field > span {
  color: var(--text-secondary);
  font-size: 12px;
  font-weight: 550;
}

.knowledge-vector-credential .field small {
  margin-left: 4px;
  color: var(--muted);
  font-size: 12px;
  font-weight: 400;
}

.knowledge-vector-credential .knowledge-vector-mode {
  flex-direction: row;
  align-items: center;
  gap: 12px;
}

.knowledge-vector-mode > span {
  white-space: nowrap;
}

.knowledge-vector-mode :deep(.ui-select) {
  width: 190px;
}

.knowledge-vector-credential :deep(.ui-select-trigger) {
  min-height: 40px;
  font-size: 13px;
}

.knowledge-vector-fields {
  display: grid;
  grid-template-columns: minmax(160px, 1fr) minmax(0, 2fr);
  gap: 18px 16px;
  min-width: 0;
}

.knowledge-vector-credential input {
  width: 100%;
  min-width: 0;
  min-height: 40px;
  border-color: var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  color: var(--text);
  font-size: 13px;
}

.knowledge-vector-key, .knowledge-vector-reference, .knowledge-vector-notice {
  grid-column: 1 / -1;
}

.knowledge-vector-key {
  display: grid;
  gap: 8px;
}

.knowledge-vector-secret {
  display: flex;
  align-items: flex-end;
  gap: 10px;
}

.knowledge-vector-postgres-secret {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr)) auto;
  align-items: end;
}

.knowledge-vector-secret > .field {
  flex: 1;
}

.knowledge-vector-secret > .button {
  flex: none;
  min-height: 40px;
  white-space: nowrap;
}

.knowledge-vector-reference {
  display: grid;
  gap: 8px;
  padding: 12px 14px;
  border-radius: var(--radius-md);
  background: var(--soft);
}

.knowledge-vector-saved {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 12px;
}

.knowledge-vector-saved > span {
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--success);
}

.knowledge-vector-reference summary {
  width: fit-content;
  color: var(--muted);
  font-size: 12px;
  cursor: pointer;
}

.knowledge-vector-reference details input {
  margin-top: 10px;
  font-size: 12px;
}

.knowledge-vector-notice {
  color: var(--warning);
  font-size: 12px;
  line-height: 1.7;
}

.knowledge-vector-default, .knowledge-vector-credential > [role="alert"] {
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
}

@media (max-width: 600px) {
  .knowledge-vector-header {
    flex-direction: column;
    align-items: stretch;
    gap: 14px;
  }

  .knowledge-vector-credential .knowledge-vector-mode {
    flex-direction: column;
    align-items: stretch;
    gap: 8px;
  }

  .knowledge-vector-mode :deep(.ui-select) {
    width: 100%;
  }

  .knowledge-vector-fields {
    grid-template-columns: minmax(0, 1fr);
  }

  .knowledge-vector-postgres-secret {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
