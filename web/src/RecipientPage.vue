<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ApiError, postJson, requestJson } from './api'

type RecipientSession = { type: 'RECIPIENT'; recipientId: string }
type Session = RecipientSession | { type: 'EMPLOYEE' }
type Challenge = { challengeId: string; expiresAt: string }

const loading = ref(true)
const busy = ref(false)
const session = ref<Session | null>(null)
const phone = ref('')
const code = ref('')
const challenge = ref<Challenge | null>(null)
const error = ref('')
const expiryTime = new Intl.DateTimeFormat('zh-CN', {
  hour: '2-digit', minute: '2-digit', second: '2-digit', timeZone: 'Asia/Shanghai', hourCycle: 'h23',
})

function showError(reason: unknown) {
  error.value = reason instanceof ApiError ? reason.message : '服务暂不可用，请重试。'
}

onMounted(async () => {
  try {
    session.value = await requestJson<Session>('/auth/session')
  } catch (reason) {
    if (!(reason instanceof ApiError && reason.status === 401)) showError(reason)
  } finally {
    loading.value = false
  }
})

async function run(action: () => Promise<void>) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    await action()
  } catch (reason) {
    showError(reason)
  } finally {
    busy.value = false
  }
}

function clearChallenge() {
  challenge.value = null
  code.value = ''
}

function sendCode() {
  return run(async () => {
    challenge.value = await postJson<Challenge>('/recipient-auth/otp-challenges', { phone: phone.value })
    code.value = ''
  })
}

function login() {
  if (!challenge.value) return sendCode()
  const challengeId = challenge.value.challengeId
  return run(async () => {
    session.value = await postJson<RecipientSession>('/recipient-auth/login', { phone: phone.value, challengeId, code: code.value })
    clearChallenge()
    phone.value = ''
  })
}

function logout() {
  return run(async () => {
    try {
      await postJson<void>('/auth/logout')
    } catch (reason) {
      if (!(reason instanceof ApiError && reason.status === 401)) throw reason
    }
    session.value = null
  })
}
</script>

<template>
  <header><strong>末端配送</strong><a href="/">员工入口</a></header>
  <main>
    <p v-if="loading" role="status">正在读取会话</p>
    <section v-else-if="session?.type === 'EMPLOYEE'" class="panel">
      <h1>当前使用员工会话</h1>
      <p>退出员工会话后即可登录收件人账号。</p>
      <button type="button" :disabled="busy" @click="logout">退出员工会话</button>
    </section>
    <section v-else-if="session?.type === 'RECIPIENT'" class="panel">
      <h1>收件人已登录</h1>
      <button type="button" :disabled="busy" @click="logout">退出登录</button>
    </section>
    <form v-else class="panel" @submit.prevent="login">
      <h1>收件人登录</h1>
      <label>手机号
        <input v-model="phone" type="tel" autocomplete="tel" required maxlength="32" :disabled="busy" @input="clearChallenge">
      </label>
      <template v-if="challenge">
        <p role="status">请求已受理，验证码有效至北京时间 {{ expiryTime.format(new Date(challenge.expiresAt)) }}。</p>
        <label>验证码
          <input v-model="code" autocomplete="one-time-code" inputmode="numeric" required pattern="[0-9]{6}" maxlength="6" :disabled="busy">
        </label>
        <button :disabled="busy">登录</button>
        <button type="button" :disabled="busy" @click="sendCode">重新获取</button>
      </template>
      <button v-else :disabled="busy">获取验证码</button>
    </form>
    <p v-if="error" class="error" role="alert">{{ error }}</p>
  </main>
</template>

<style>
:root { font: 15px/1.5 system-ui, 'Microsoft YaHei', sans-serif; background: #f1f5f2; color: #192c26; }
body, h1, p { margin: 0; }
header { display: flex; justify-content: space-between; background: #17382f; color: white; padding: 16px; }
header a { color: inherit; }
main { width: min(calc(100% - 32px), 420px); margin: 30px auto; }
.panel { display: grid; gap: 14px; background: white; border: 1px solid #d7e3dd; border-radius: 7px; padding: 18px; }
h1 { font-size: 25px; }
label { display: grid; gap: 5px; }
button, input { box-sizing: border-box; min-height: 44px; font: inherit; border: 1px solid #acc9bd; border-radius: 5px; padding: 7px 10px; }
button { color: #0c5946; background: #edf7f1; cursor: pointer; }
button:disabled { opacity: .55; cursor: default; }
.error { color: #972b2b; margin-top: 12px; }
</style>
