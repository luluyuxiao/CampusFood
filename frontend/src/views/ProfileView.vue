<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import PointsLedger from '../components/PointsLedger.vue'
import { useActions } from '../composables/requests'
import { useSessionStore } from '../stores/session'

const router = useRouter()
const route = useRoute()
const auth = useSessionStore()
const name = ref(auth.user?.displayName || '')
const { pending, run } = useActions()
watch(() => auth.user?.displayName, value => { name.value = value || '' })

function saveProfile() {
  void run('save', async () => {
    await auth.rename(name.value.trim())
    ElMessage.success('个人信息已保存')
  })
}

function logout() {
  const staff = auth.staff
  void run('logout', async () => {
    try { await auth.logout() } finally {
      await router.replace(staff ? { name: 'login', query: { portal: 'admin' } } : { name: 'menu' })
    }
  })
}
</script>

<template>
  <section :class="route.name === 'admin-profile' ? 'admin-page narrow-page' : 'shell page-section narrow-page'">
    <div class="page-title"><h1>个人信息</h1></div>
    <form v-if="auth.user" class="panel profile-panel field-stack" @submit.prevent="saveProfile">
      <div class="profile-identity">
        <span class="avatar">{{ auth.user.displayName.at(0) }}</span>
        <div><strong>{{ auth.user.displayName }}</strong><p class="muted">{{ auth.user.username }}</p></div>
      </div>
      <label for="profile-name">昵称</label>
      <el-input id="profile-name" v-model="name" required maxlength="40" autocomplete="nickname" />
      <div class="actions-row">
        <button type="submit" class="button button-green" :disabled="pending.size > 0 || !name.trim() || name.trim() === auth.user.displayName">保存修改</button>
        <button type="button" class="button button-outline" :disabled="pending.size > 0" @click="logout">退出登录</button>
        <RouterLink v-if="auth.staff" :to="{ name: 'admin-overview' }" class="text-action">返回工作台</RouterLink>
      </div>
    </form>
    <PointsLedger v-if="auth.user?.role === 'USER'" :key="auth.user.id" />
  </section>
</template>
