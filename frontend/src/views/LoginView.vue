<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, ArrowRight, Lock, User } from '@element-plus/icons-vue'
import BrandMark from '../components/BrandMark.vue'
import FoodPhoto from '../components/FoodPhoto.vue'
import { safeRedirect } from '../format'
import { errorMessage } from '../http'
import { useSessionStore } from '../stores/session'

const route = useRoute()
const router = useRouter()
const auth = useSessionStore()
const portal = computed(() => route.query.portal === 'admin' ? 'ADMIN' : 'USER')
const registering = computed(() => portal.value === 'USER' && route.query.mode === 'register')
const title = computed(() => portal.value === 'ADMIN' ? '登录商家工作台' : registering.value ? '创建校园账号' : '登录校园美食汇')
const username = ref('')
const password = ref('')
const displayName = ref('')
const error = ref('')
const busy = ref(false)
const destination = computed(() => safeRedirect(route.query.redirect, portal.value === 'ADMIN' ? '/admin' : '/'))

watch(() => [portal.value, registering.value], () => {
  error.value = ''
  password.value = ''
})

async function submit() {
  if (busy.value) return
  if (registering.value && (password.value.length < 8 || new TextEncoder().encode(password.value).length > 72)) {
    error.value = '密码至少 8 个字符，且不能超过 72 字节'
    return
  }
  busy.value = true
  error.value = ''
  try {
    await auth.authenticate(username.value.trim(), password.value, portal.value, registering.value ? displayName.value.trim() : undefined)
    await router.replace(destination.value)
  } catch (failure) {
    error.value = errorMessage(failure)
  } finally {
    busy.value = false
  }
}

async function switchAccount() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await auth.logout() } catch (failure) { error.value = errorMessage(failure) } finally { busy.value = false }
}
</script>

<template>
  <main class="login-layout">
    <div class="login-content">
      <div class="login-top">
        <BrandMark />
        <RouterLink to="/" class="back-link"><el-icon><ArrowLeft /></el-icon> 返回菜单</RouterLink>
      </div>
      <section class="login-panel">
        <nav class="segmented" aria-label="登录身份">
          <RouterLink :to="{ name: 'login' }" :class="{ selected: portal === 'USER' }">校园用户</RouterLink>
          <RouterLink :to="{ name: 'login', query: { portal: 'admin' } }" :class="{ selected: portal === 'ADMIN' }">商家员工</RouterLink>
        </nav>
        <h1>{{ title }}</h1>
        <p v-if="!auth.user" class="muted">{{ portal === 'ADMIN' ? '使用餐厅分配的账号管理菜单和订单。' : '登录后即可点餐、领券和查询订单。' }}</p>
        <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />
        <div v-if="auth.user" class="login-current">
          <p>当前账号为 <strong>{{ auth.user.displayName }}</strong></p>
          <RouterLink v-if="(portal === 'ADMIN') === auth.staff" class="button button-green" :to="destination">继续使用当前账号 <el-icon><ArrowRight /></el-icon></RouterLink>
          <button class="button button-outline" type="button" :disabled="busy" @click="switchAccount">退出并切换账号</button>
        </div>
        <form v-else class="login-form" @submit.prevent="submit">
          <label for="login-user">用户名</label>
          <el-input id="login-user" v-model="username" :prefix-icon="User" size="large" autocomplete="username"
            required maxlength="32" pattern="[a-zA-Z0-9_]{3,32}" placeholder="输入用户名" />
          <template v-if="registering">
            <label for="login-name">昵称</label>
            <el-input id="login-name" v-model="displayName" size="large" autocomplete="nickname" required maxlength="40" placeholder="点餐时显示的昵称" />
          </template>
          <label for="login-password">密码</label>
          <el-input id="login-password" v-model="password" :prefix-icon="Lock" size="large" type="password" show-password
            :autocomplete="registering ? 'new-password' : 'current-password'" required maxlength="72" placeholder="输入密码" />
          <button class="button button-green login-submit" type="submit" :disabled="busy">
            {{ busy ? '正在提交…' : registering ? '注册并登录' : '登录' }} <el-icon><ArrowRight /></el-icon>
          </button>
          <p v-if="portal === 'USER'" class="login-switch">
            {{ registering ? '已有账号？' : '还没有账号？' }}
            <RouterLink class="text-action" :to="{ name: 'login', query: { redirect: route.query.redirect, mode: registering ? undefined : 'register' } }">
              {{ registering ? '返回登录' : '注册账号' }}
            </RouterLink>
          </p>
        </form>
      </section>
    </div>
    <FoodPhoto class="login-art" src="/food/hero.jpg" eager />
  </main>
</template>
