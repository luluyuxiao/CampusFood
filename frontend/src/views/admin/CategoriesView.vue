<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { Plus } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ResourceState from '../../components/ResourceState.vue'
import { useActions, useResource } from '../../composables/requests'
import { request } from '../../http'
import type { Category } from '../../models'
import { useSessionStore } from '../../stores/session'

const auth = useSessionStore()
const canEdit = computed(() => auth.user?.role === 'ADMIN')
const { data, loading, error, load } = useResource<Category[]>([])
const { pending, run } = useActions()
const show = ref(false)
const id = ref<number>()
const form = reactive({ name: '', sort: 0 })

function refresh() { return load(signal => request<Category[]>('/admin/categories', { signal })) }
void refresh()

function edit(category?: Category) {
  id.value = category?.id
  form.name = category?.name || ''
  form.sort = category?.sort || 0
  show.value = true
}

function save() {
  void run('save', async () => {
    await request<Category>(id.value ? `/admin/categories/${id.value}` : '/admin/categories', {
      method: id.value ? 'PUT' : 'POST', data: { name: form.name.trim(), sort: form.sort },
    })
    show.value = false
    ElMessage.success('分类已保存')
    await refresh()
  })
}

function remove(category: Category) {
  void run(`delete-${category.id}`, async () => {
    const confirmed = await ElMessageBox.confirm(`删除「${category.name}」？分类下仍有商品时需先移动商品。`, '删除分类', {
      confirmButtonText: '确认删除', cancelButtonText: '取消', type: 'warning',
    }).then(() => true).catch(() => false)
    if (!confirmed) return
    await request<null>(`/admin/categories/${category.id}`, { method: 'DELETE' })
    ElMessage.success('分类已删除')
    await refresh()
  })
}
</script>

<template>
  <section class="admin-page">
    <div class="page-title"><div><h1>菜品分类</h1><p class="muted">管理点餐页面的分类名称和顺序。</p></div>
      <button v-if="canEdit" class="button button-green" type="button" @click="edit()"><el-icon><Plus /></el-icon> 新建分类</button>
    </div>
    <ResourceState v-if="loading || error || !data.length" :loading="loading" :error="error" empty="暂无菜品分类" @retry="refresh" />
    <div v-else class="panel table-panel"><el-table :data="data" row-key="id">
      <el-table-column prop="name" label="分类名称" min-width="170" /><el-table-column prop="sort" label="排序" min-width="90" />
      <el-table-column v-if="canEdit" label="操作" min-width="165"><template #default="{ row }"><el-button link type="primary" @click="edit(row)">编辑</el-button><el-button link type="danger" :loading="pending.has(`delete-${row.id}`)" @click="remove(row)">删除</el-button></template></el-table-column>
    </el-table></div>
    <el-dialog v-model="show" :title="id ? '编辑分类' : '新建分类'" width="min(92vw, 460px)" :close-on-click-modal="false">
      <form class="field-stack" @submit.prevent="save"><label for="category-name">名称</label><el-input id="category-name" v-model="form.name" required maxlength="60" />
        <label for="category-sort">排序值</label><el-input-number id="category-sort" v-model="form.sort" :min="0" :max="32767" :precision="0" />
        <div class="actions-row"><el-button @click="show = false">取消</el-button><el-button type="primary" native-type="submit" :loading="pending.has('save')" :disabled="!form.name.trim() || !Number.isInteger(form.sort)">保存</el-button></div>
      </form>
    </el-dialog>
  </section>
</template>
