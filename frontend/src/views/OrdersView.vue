<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowRight, Refresh } from '@element-plus/icons-vue'
import PickupRedemption from '../components/PickupRedemption.vue'
import ResourceState from '../components/ResourceState.vue'
import { useCursorList } from '../composables/cursorList'
import { dateTime, money, orderLabels, orderTones } from '../format'
import { request } from '../http'
import type { Order, OrderStatus } from '../models'
import { useRealtimeStore } from '../stores/realtime'

const route = useRoute()
const router = useRouter()
const realtime = useRealtimeStore()
const admin = computed(() => route.name === 'admin-orders')
const status = ref<OrderStatus | ''>('')
const statuses = Object.entries(orderLabels) as [OrderStatus, string][]
const { rows, loading, error, more, refresh, nextPage, clear } = useCursorList<Order>((params, signal) => {
  return request<Order[]>(admin.value ? '/admin/orders' : '/orders', { params: { ...params, status: status.value || undefined }, signal })
})

watch([admin, () => route.query.status], ([staff, value]) => {
  status.value = staff ? statuses.find(([key]) => key === value)?.[0] ?? '' : ''
}, { immediate: true })
watch([admin, status], () => { clear(); void refresh() }, { immediate: true })
watch(() => realtime.revision, () => { void refresh(true) })
watch(() => realtime.pendingSummary?.pendingCount, count => {
  // 热门时段即使漏掉 WebSocket，也能让正在查看待接单列表的员工看到缺少的订单。
  if (admin.value && status.value === 'PAID' && count !== undefined && !loading.value
      && (more.value || count !== rows.value.length)) void refresh(true)
})

function filter(value: OrderStatus | '') {
  if (!admin.value) status.value = value
  else void router.replace({ query: { ...route.query, status: value || undefined } })
}

function destination(id: number) {
  return { name: admin.value ? 'admin-order' : 'order', params: { id } }
}
</script>

<template>
  <section :class="admin ? 'admin-page' : 'shell page-section'">
    <div class="page-title">
      <div><h1>{{ admin ? '订单管理' : '我的订单' }}</h1><p class="muted">{{ admin ? '查询订单，安排制作和取餐。' : '查看支付、制作和取餐进度。' }}</p></div>
      <button type="button" class="button button-outline" :disabled="loading" @click="refresh()"><el-icon><Refresh /></el-icon> 刷新</button>
    </div>
    <PickupRedemption v-if="admin" @redeemed="refresh(true)" />
    <div class="menu-tabs order-tabs" aria-label="订单状态筛选">
      <button type="button" :class="{ selected: !status }" :aria-pressed="!status" @click="filter('')">全部订单</button>
      <button v-for="[key, label] in statuses" :key="key" type="button" :class="{ selected: status === key }" :aria-pressed="status === key" @click="filter(key)">{{ label }}</button>
    </div>
    <ResourceState v-if="!rows.length" :loading="loading" :error="error" empty="这个状态下暂无订单" @retry="refresh()" />
    <template v-else>
      <el-alert v-if="error" :title="error" type="warning" :closable="false" show-icon />
      <div v-if="admin" class="panel table-panel">
        <el-table :data="rows" row-key="id">
          <el-table-column label="订单号" min-width="110"><template #default="{ row }"><strong>#{{ row.id }}</strong></template></el-table-column>
          <el-table-column label="下单时间" min-width="165"><template #default="{ row }">{{ dateTime(row.createdAt) }}</template></el-table-column>
          <el-table-column label="状态" min-width="105"><template #default="{ row }"><el-tag :type="orderTones[row.status as OrderStatus]">{{ orderLabels[row.status as OrderStatus] }}</el-tag></template></el-table-column>
          <el-table-column label="订单金额" min-width="105"><template #default="{ row }">¥{{ money(row.total) }}</template></el-table-column>
          <el-table-column label="最近催单" min-width="160"><template #default="{ row }">{{ dateTime(row.lastUrgedAt) }}</template></el-table-column>
          <el-table-column label="操作" min-width="120"><template #default="{ row }"><RouterLink :to="destination(row.id)" class="text-action">查看详情 <el-icon><ArrowRight /></el-icon></RouterLink></template></el-table-column>
        </el-table>
      </div>
      <div v-else class="order-grid">
        <article v-for="order in rows" :key="order.id" class="panel order-card">
          <div class="order-card-title"><div><h2>{{ order.merchantName }}</h2><span class="muted">订单 #{{ order.id }}</span></div><el-tag :type="orderTones[order.status]">{{ orderLabels[order.status] }}</el-tag></div>
          <p v-if="order.details?.length" class="order-summary-items">{{ order.details.map(item => `${item.name} × ${item.quantity}`).join('、') }}</p>
          <time class="muted" :datetime="order.createdAt">{{ dateTime(order.createdAt) }}</time>
          <div class="order-card-bottom"><strong class="price"><small>¥</small>{{ money(order.total) }}</strong><RouterLink :to="destination(order.id)" class="text-action">查看订单 <el-icon><ArrowRight /></el-icon></RouterLink></div>
        </article>
      </div>
      <div v-if="more || error" class="load-more"><button type="button" class="button button-outline" :disabled="loading" @click="more ? nextPage() : refresh()">{{ loading ? '正在加载…' : error ? '重试' : '加载更多' }}</button></div>
    </template>
  </section>
</template>
