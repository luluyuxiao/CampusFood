<script setup lang="ts">
import { ElMessage } from 'element-plus'
import ResourceState from '../../components/ResourceState.vue'
import { useCursorList } from '../../composables/cursorList'
import { useActions } from '../../composables/requests'
import { dateTime } from '../../format'
import { request } from '../../http'
import type { Review } from '../../models'

const { rows, loading, error, more, refresh, nextPage } = useCursorList<Review>((params, signal) => {
  return request<Review[]>('/admin/reviews', { params, signal })
})
const { pending, run } = useActions()
void refresh()

function toggle(review: Review) {
  void run(String(review.id), async () => {
    await request<Review>(`/admin/reviews/${review.id}`, { method: 'PATCH', data: { visible: !review.visible } })
    ElMessage.success(review.visible ? '评价已隐藏' : '评价已恢复显示')
    await refresh(true)
  })
}
</script>

<template>
  <section class="admin-page">
    <div class="page-title"><div><h1>评价管理</h1><p class="muted">查看顾客对菜品的评分和评价内容。</p></div></div>
    <ResourceState v-if="!rows.length" :loading="loading" :error="error" empty="暂无菜品评价" @retry="refresh()" />
    <template v-else>
      <el-alert v-if="error" :title="error" type="warning" :closable="false" show-icon />
      <div class="panel table-panel"><el-table :data="rows" row-key="id">
        <el-table-column prop="productName" label="菜品" min-width="125" />
        <el-table-column label="顾客" min-width="110"><template #default="{ row }">{{ row.displayName }}</template></el-table-column>
        <el-table-column label="评分" min-width="80"><template #default="{ row }">{{ row.rating }} / 5</template></el-table-column>
        <el-table-column prop="comment" label="评价内容" min-width="195" show-overflow-tooltip />
        <el-table-column label="发布时间" min-width="160"><template #default="{ row }">{{ dateTime(row.createdAt) }}</template></el-table-column>
        <el-table-column label="展示状态" min-width="95"><template #default="{ row }"><el-tag :type="row.visible ? 'success' : 'info'">{{ row.visible ? '公开' : '已隐藏' }}</el-tag></template></el-table-column>
        <el-table-column label="操作" min-width="105"><template #default="{ row }"><el-button link :type="row.visible ? 'danger' : 'primary'" :loading="pending.has(String(row.id))" @click="toggle(row)">{{ row.visible ? '隐藏评价' : '恢复显示' }}</el-button></template></el-table-column>
      </el-table></div>
      <div v-if="more || error" class="load-more"><button type="button" class="button button-outline" :disabled="loading" @click="more ? nextPage() : refresh()">{{ loading ? '正在加载…' : error ? '重试' : '加载更多' }}</button></div>
    </template>
  </section>
</template>
