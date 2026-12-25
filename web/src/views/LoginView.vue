<script setup lang="ts">
// 应急入口由链接选择账号，开发环境允许通过本机 HTTP 验证。
import {computed, onMounted, ref} from 'vue'
import {useRoute, useRouter} from 'vue-router'
import Icon from '../components/Icon.vue'
import {api, report} from '../lib/api'
import {state} from '../lib/state'

const props = defineProps<{ maintenance?: boolean }>()
const route = props.maintenance ? useRoute() : undefined
const router = props.maintenance ? useRouter() : undefined
const maintenanceUserName = computed(() => {
  const selected = route?.query.userName
  if (selected === undefined) return 'star'
  return typeof selected === 'string' ? selected.trim() : ''
})
const mode = ref<'simulated' | 'disabled'>(), identifier = ref(''), password = ref(''),
    identifierType = ref<'userName' | 'userId'>('userName'), busy = ref(false), error = ref(''),
    loginError = ref('')
const maintenanceTransport = !props.maintenance || window.location.protocol === 'https:'
    || (import.meta.env.DEV && window.location.protocol === 'http:'
        && ['localhost', '127.0.0.1', '[::1]'].includes(window.location.hostname))
const showForm = computed(() => props.maintenance ? maintenanceTransport && !!maintenanceUserName.value : mode.value === 'simulated')
const canSubmit = computed(() => !busy.value && !!password.value && (props.maintenance || !!identifier.value.trim()))

async function load() {
  error.value = ''
  try {
    mode.value = (await api<{ mode: 'simulated' | 'disabled'; users: [] }>('/auth/mode')).mode
  } catch (cause) {
    error.value = (cause as Error).message
    report(cause)
  }
}

onMounted(() => {
  if (!props.maintenance) void load()
})

async function login() {
  if (!showForm.value || !canSubmit.value) return
  busy.value = true
  loginError.value = ''
  try {
    state.actor = await api(props.maintenance ? '/auth/maintenance-login' : '/auth/login', 'POST',
        props.maintenance ? {userName: maintenanceUserName.value, password: password.value} : {
          [identifierType.value]: identifier.value.trim(),
          password: password.value
        }, {isCurrent: () => !props.maintenance})
    password.value = ''
    if (router) void router.replace('/workbench')
  } catch (cause) {
    loginError.value = (cause as Error).message
    report(cause)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <main v-if="!showForm" class="initial-loading entry-status">
    <h1 v-if="maintenance && !maintenanceTransport">请通过 HTTPS 打开应急登录页</h1>
    <h1 v-else-if="maintenance">链接中的登录账号无效</h1>
    <template v-else-if="mode === 'disabled'">
      <h1>请从业务系统进入</h1>
      <p>登录业务系统后，从该系统打开智能平台。</p>
    </template>
    <div v-else-if="error" class="error-state" role="alert">
      <span>{{ error }}</span>
      <button class="button" @click="load">重试</button>
    </div>
    <p v-else class="loading-state" role="status">
      <Icon class="spin" name="LoaderCircle"/>
      正在确认访问方式…
    </p>
  </main>
  <main v-else class="login-page">
    <a class="skip-link" href="#login-content">跳转到登录内容</a>
    <section class="login-story" aria-label="深能智能平台">
      <div class="brand light">
        <span class="brand-mark"><Icon name="Building2" :size="20"/></span>
        <span class="brand-name"><strong>深能智能平台</strong><small>深圳能源集团</small></span>
      </div>
      <div class="login-copy">
        <h2>企业智能<br>工作平台</h2>
        <p>统一使用智能体、企业知识与业务工具。</p>
      </div>
      <small class="login-copyright">深圳能源集团 · 企业智能工作平台</small>
    </section>

    <section id="login-content" tabindex="-1" class="login-form-panel">
      <div class="login-card">
        <div class="login-heading">
          <span class="login-mini-mark" aria-hidden="true"><Icon name="Building2" :size="22"/></span>
          <span class="eyebrow">深能智能平台</span>
          <h1>{{ maintenance ? '应急登录' : '登录工作空间' }}</h1>
          <p class="text-muted">{{ maintenance ? '登录账号 ' + maintenanceUserName : '使用企业账号继续。' }}</p>
        </div>

        <div v-if="!maintenance" class="notice-box warning">
          <Icon name="FlaskConical"/>
          <div><strong>模拟登录</strong>
            <p>演示账号：<code>star</code></p>
            <p>演示密码：<code>staragent</code></p></div>
        </div>
        <form class="login-form" @submit.prevent="login">
          <label v-if="!maintenance" class="field">
            <span>登录标识</span>
            <UiSelect v-model="identifierType" :disabled="busy" aria-label="登录标识类型">
              <option value="userName">用户账号</option>
              <option value="userId">用户 ID</option>
            </UiSelect>
            <input v-model="identifier" :autocomplete="identifierType === 'userName' ? 'username' : 'off'"
                   :disabled="busy"
                   :placeholder="identifierType === 'userName' ? '输入用户账号' : '输入真实用户 ID'"
                   class="login-identifier"
                   required>
          </label>
          <label class="field">
            <span>{{ maintenance ? '应急口令' : '登录密码' }}</span>
            <input v-model="password" :aria-describedby="loginError ? 'login-error' : undefined" :disabled="busy"
                   :placeholder="maintenance ? '输入应急口令' : '输入登录密码'"
                   autocomplete="current-password" required type="password">
          </label>
          <p v-if="loginError" id="login-error" class="error-state" role="alert">{{ loginError }}</p>
          <button :disabled="!canSubmit" class="button primary full large login-submit">
            <Icon :class="{ spin: busy }" :name="busy ? 'LoaderCircle' : 'ArrowRight'"/>
            {{ busy ? '登录中…' : '继续' }}
          </button>
        </form>

        <p class="login-footnote">
          <Icon name="LockKeyhole" :size="14"/>
          仅限已授权的企业成员访问。
        </p>
      </div>
    </section>
  </main>
</template>

<style scoped>
.login-page {
  min-height: 100dvh;
  display: grid;
  grid-template-columns:minmax(0, .9fr) minmax(420px, 1.1fr);
  background: var(--surface);
  color: var(--text);
}

.login-story {
  display: flex;
  flex-direction: column;
  width: auto;
  min-width: 0;
  padding: clamp(32px, 6vw, 80px);
  background: var(--brand-ink);
  border-right: 1px solid var(--border);
  color: var(--on-brand);
}

.brand {
  display: inline-flex;
  align-items: center;
  gap: 12px;
  width: max-content;
}

.brand.light {
  padding: 0;
}

.brand.light .brand-mark {
  width: 32px;
  height: 32px;
  border: 1px solid #ffffff35;
  border-radius: 6px;
  background: #ffffff12;
  color: var(--on-brand);
}

.brand.light .brand-name strong {
  color: var(--on-brand);
  font-size: 16px;
  font-weight: 600;
}

.brand.light .brand-name small {
  color: #c4d3e4;
  font-size: 12px;
  letter-spacing: 0;
  margin-top: 4px;
}

.login-copy {
  width: 100%;
  max-width: 480px;
  margin: auto 0;
  padding: 64px 0;
}

.login-copy h2 {
  color: var(--on-brand);
  font-size: clamp(32px, 3.6vw, 48px);
  font-weight: 500;
  line-height: 1.5;
  letter-spacing: 2px;
}

.login-copy p {
  margin-top: 22px;
  color: #c4d3e4;
  font-size: 14px;
  line-height: 1.8;
}

.login-copyright {
  padding-top: 32px;
  color: #c4d3e4;
  font-size: 12px;
}

.login-form-panel {
  display: grid;
  place-items: center;
  min-width: 0;
  padding: clamp(28px, 6vw, 80px);
  background: var(--surface);
}

.login-card {
  width: 100%;
  max-width: 360px;
}

.login-heading {
  margin-bottom: 32px;
}

.login-mini-mark {
  display: none;
}

.login-heading .eyebrow {
  display: block;
  margin-bottom: 12px;
  color: var(--muted);
  font-size: 12px;
  letter-spacing: 0;
}

.login-heading h1 {
  font-size: 26px;
  font-weight: 600;
  line-height: 1.5;
  color: var(--text);
}

.login-heading .text-muted {
  margin-top: 8px;
  font-size: 14px;
  line-height: 1.7;
}

.login-form {
  margin-top: 24px;
}

.login-form :deep(.field) {
  display: block;
  margin-bottom: 24px;
}

.login-form :deep(.field>span) {
  display: block;
  margin-bottom: 8px;
  color: var(--text);
  font-size: 13px;
  font-weight: 500;
}

.login-form :deep(.ui-select) {
  width: 100%;
  min-height: 44px;
}

.login-form input {
  width: 100%;
}

.login-identifier {
  margin-top: 10px;
}

.login-submit {
  min-height: 44px;
  margin-top: 4px;
  font-size: 14px;
}

.notice-box {
  gap: 12px;
  padding: 14px;
  border-radius: 6px;
}

.notice-box strong {
  font-size: 12px;
}

.notice-box p {
  margin-top: 5px;
  font-size: 12px;
  line-height: 1.7;
  overflow-wrap: anywhere;
}

.entry-status {
  flex-direction: column;
  padding: 24px;
  text-align: center;
  color: var(--text);
}

.error-state {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  color: var(--danger);
  font-size: 13px;
  overflow-wrap: anywhere;
}

.loading-state {
  display: flex;
  align-items: center;
  gap: 10px;
  color: var(--muted);
  font-size: 13px;
}

.login-footnote {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin-top: 32px;
  padding-top: 18px;
  border-top: 1px solid var(--border);
  color: var(--muted);
  font-size: 12px;
  line-height: 1.7;
}

.login-footnote svg {
  margin-top: 3px;
  flex-shrink: 0;
}

@media (max-width: 980px) {
  .login-page {
    display: block;
  }

  .login-story {
    display: none;
  }

  .login-form-panel {
    min-height: 100dvh;
    padding: 32px 24px;
  }

  .login-card {
    max-width: 380px;
  }

  .login-mini-mark {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    width: 36px;
    height: 36px;
    margin-bottom: 24px;
    border-radius: 6px;
    background: var(--text);
    color: var(--surface);
  }

  .login-heading h1 {
    font-size: 24px;
  }
}

@media (max-width: 400px) {
  .login-form-panel {
    padding: 24px 20px;
  }

  .login-heading h1 {
    font-size: 22px;
  }
}
</style>
