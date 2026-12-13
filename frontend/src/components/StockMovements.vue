<script setup lang="ts">
import ResourceState from './ResourceState.vue'
import { useCursorList } from '../composables/cursorList'
import { dateTime, productLabels } from '../format'
import { request } from '../http'
import type { Product, StockMovement } from '../models'

const props = defineProps<{ product: Product }>()
const reasons: Record<StockMovement['reason'], string> = {
  OPENING_BALANCE: '升级时期初库存',
  PRODUCT_CREATED: '商品建档',
  ORDER_RESERVED: '下单预留',
  USER_CANCELLED: '用户取消回补',
  ORDER_EXPIRED: '超时关单回补',
  MERCHANT_REJECTED: '商家拒单回补',
  MANUAL_ADJUSTMENT: '手工调整',
}
const { rows, loading, error, more, refresh, nextPage } = useCursorList<StockMovement>((params, signal) =>
  request(`/admin/products/${props.product.type}/${props.product.id}/stock-movements`, { params, signal }))
void refresh()

function actor(row: StockMovement) {
  if (row.actorType === 'SYSTEM') return '系统'
  if (row.actorType === 'USER') return `用户 #${row.actorId}`
  return `${row.actorName || '员工'}（员工 #${row.actorId}）`
}
</script>

<template>
  <p class="muted">{{ productLabels[product.type] }} #{{ product.id }}</p>
  <ResourceState v-if="!rows.length" :loading="loading" :error="error" empty="暂无库存流水" @retry="refresh()" />
  <template v-else>
    <el-alert v-if="error" :title="error" type="warning" :closable="false" />
    <div class="table-panel"><el-table :data="rows" row-key="id">
      <el-table-column label="时间" min-width="150"><template #default="{ row }">{{ dateTime(row.createdAt) }}</template></el-table-column>
      <el-table-column label="原因" min-width="120"><template #default="{ row }">{{ reasons[row.reason as StockMovement['reason']] }}</template></el-table-column>
      <el-table-column label="变动" min-width="70"><template #default="{ row }">{{ row.delta > 0 ? '+' : '' }}{{ row.delta }}</template></el-table-column>
      <el-table-column prop="stockAfter" label="变动后库存" min-width="95" />
      <el-table-column label="操作人" min-width="140"><template #default="{ row }">{{ actor(row) }}</template></el-table-column>
      <el-table-column label="关联记录" min-width="100"><template #default="{ row }">
        <RouterLink v-if="row.orderId" class="text-action" :to="{ name: 'admin-order', params: { id: row.orderId } }">订单 #{{ row.orderId }}</RouterLink>
        <span v-else>流水 #{{ row.id }}</span>
      </template></el-table-column>
    </el-table></div>
    <div v-if="more" class="load-more"><button type="button" class="button button-outline" :disabled="loading" @click="nextPage">
      {{ loading ? '正在加载…' : error ? '重试' : '加载更多' }}
    </button></div>
  </template>
</template>
