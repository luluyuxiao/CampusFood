<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { Plus } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import ResourceState from '../../components/ResourceState.vue'
import { useActions, useResource } from '../../composables/requests'
import { request } from '../../http'
import type { Employee } from '../../models'
import { useSessionStore } from '../../stores/session'

const auth = useSessionStore()
const endpoint = '/admin/employees'
const { data, loading, error, load } = useResource<Employee[]>([])
const { pending, run } = useActions()
const editor = ref(false)
const id = ref<number>()
const form = reactive({ username: '', password: '', displayName: '', role: 'STAFF' as Employee['role'], enabled: true })
const self = computed(() => auth.user?.id === id.value)
const passwordLength = computed(() => new TextEncoder().encode(form.password).length)
const valid = computed(() => form.displayName.trim() && /^[a-zA-Z0-9_]{3,32}$/.test(form.username) &&
  ((!form.password && !!id.value) || (form.password.length >= 8 && passwordLength.value <= 72)))

function refresh() { return load(signal => request<Employee[]>(endpoint, { signal })) }
void refresh()

function edit(employee?: Employee) {
  id.value = employee?.id
  Object.assign(form, { username: employee?.username || '', displayName: employee?.displayName || '', role: employee?.role || 'STAFF', enabled: employee?.enabled ?? true, password: '' })
  editor.value = true
}

function save() {
  if (!valid.value) return
  void run('save', async () => {
    const update = { displayName: form.displayName.trim(), role: form.role, ...(form.password && { password: form.password }) }
    await request<Employee>(id.value ? `${endpoint}/${id.value}` : endpoint, {
      method: id.value ? 'PUT' : 'POST', data: id.value ? { ...update, enabled: form.enabled } : { ...update, username: form.username },
    })
    editor.value = false
    form.password = ''
    ElMessage.success('员工账号已保存')
    await refresh()
  })
}
</script>

<template>
  <section class="admin-page">
    <div class="page-title"><div><h1>员工管理</h1><p class="muted">维护餐厅的员工账号、角色和启用状态。</p></div>
      <button type="button" class="button button-green" @click="edit()"><el-icon><Plus /></el-icon> 添加员工</button>
    </div>
    <ResourceState v-if="loading || error || !data.length" :loading="loading" :error="error" empty="暂无员工" @retry="refresh" />
    <div v-else class="panel table-panel"><el-table :data="data" row-key="id">
      <el-table-column prop="username" label="用户名" min-width="145" /><el-table-column prop="displayName" label="昵称" min-width="145" />
      <el-table-column label="角色" min-width="100"><template #default="{ row }">{{ row.role === 'ADMIN' ? '管理员' : '商家员工' }}</template></el-table-column>
      <el-table-column label="账号状态" min-width="95"><template #default="{ row }"><el-tag :type="row.enabled ? 'success' : 'info'">{{ row.enabled ? '已启用' : '已禁用' }}</el-tag></template></el-table-column>
      <el-table-column label="操作" min-width="90"><template #default="{ row }"><el-button link type="primary" @click="edit(row)">编辑</el-button></template></el-table-column>
    </el-table></div>
    <el-dialog v-model="editor" :title="id ? '编辑员工' : '添加员工'" width="min(92vw, 470px)" :close-on-click-modal="false">
      <form class="field-stack" @submit.prevent="save">
        <label for="staff-user">用户名</label><el-input id="staff-user" v-model="form.username" :disabled="!!id" maxlength="32" placeholder="3–32 位字母、数字或下划线" required />
        <label for="staff-name">昵称</label><el-input id="staff-name" v-model="form.displayName" maxlength="40" required />
        <label for="staff-password">{{ id ? '新密码' : '初始密码' }}</label><el-input id="staff-password" v-model="form.password" :required="!id" type="password" show-password autocomplete="new-password" maxlength="72" :placeholder="id ? '留空以保留原密码' : '至少 8 个字符'" />
        <label for="staff-role">角色</label><el-select id="staff-role" v-model="form.role" :disabled="self"><el-option label="商家员工" value="STAFF" /><el-option label="管理员" value="ADMIN" /></el-select>
        <div v-if="id" class="toggle-field"><label for="staff-enabled">启用账号</label><el-switch id="staff-enabled" v-model="form.enabled" :disabled="self" /></div>
        <div class="actions-row"><el-button @click="editor = false">取消</el-button><el-button type="primary" native-type="submit" :loading="pending.has('save')" :disabled="!valid">保存</el-button></div>
      </form>
    </el-dialog>
  </section>
</template>
