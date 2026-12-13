<script setup lang="ts">
import { ref, watch } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import ResourceState from '../../components/ResourceState.vue'
import { useActions, useResource } from '../../composables/requests'
import { dateTime } from '../../format'
import { request } from '../../http'
import type { OutboxMessage } from '../../models'

const status = ref('DEAD')
const statuses: Record<string, string> = { DEAD: '失败待补偿', PENDING: '待投递', SENDING: '投递中', SENT: '已投递' }
const eventLabels: Record<string, string> = { COUPON_CLAIM: '历史领券事件', ORDER_TIMEOUT: '订单超时检查', NEW_ORDER: '支付成功', ORDER_UPDATED: '订单状态更新', ORDER_URGED: '催单提醒' }
const groups: Record<string, string> = {
  campusfood_order_consumers: '订单处理与通知',
  campusfood_points_consumers: '用户积分',
  campusfood_sales_consumers: '营业额与销量',
}
const { data, loading, error, load } = useResource<OutboxMessage[]>([])
const { pending, run } = useActions()

function refresh() { return load(signal => request<OutboxMessage[]>('/admin/outbox', { params: { status: status.value || undefined, limit: 100 }, signal })) }
watch(status, refresh, { immediate: true })

function retry(message: OutboxMessage) {
  void run(message.id, async () => {
    await request<null>(`/admin/outbox/${encodeURIComponent(message.id)}/retry`, { method: 'POST' })
    ElMessage.success(message.consumerGroup ? `已提交给「${groups[message.consumerGroup] || message.consumerGroup}」重新处理` : '消息已重新排队投递')
    await refresh()
  })
}
</script>

<template>
  <section class="admin-page">
    <div class="page-title"><div><h1>消息补偿</h1><p class="muted">最近 100 条匹配记录。消费失败时，只重放对应消费者组。</p></div>
      <button type="button" class="button button-outline" :disabled="loading" @click="refresh"><el-icon><Refresh /></el-icon> 刷新</button>
    </div>
    <div class="table-filters"><el-select v-model="status" class="compact-select" placeholder="全部状态" aria-label="投递状态"><el-option label="全部状态" value="" />
      <el-option v-for="[value, label] in Object.entries(statuses)" :key="value" :label="label" :value="value" /></el-select></div>
    <ResourceState v-if="loading || error || !data.length" :loading="loading" :error="error" :empty="status === 'DEAD' ? '没有待补偿的消息' : '没有匹配的消息记录'" @retry="refresh" />
    <div v-else class="panel table-panel"><el-table :data="data" row-key="id">
      <el-table-column label="事件" min-width="138"><template #default="{ row }">
        <div>{{ eventLabels[row.eventType] || row.eventType }}</div>
        <small v-if="row.eventType === 'COUPON_CLAIM'" class="muted">活动 #{{ row.businessId }}</small>
        <RouterLink v-else :to="{ name: 'admin-order', params: { id: row.businessId } }" class="text-action">订单 #{{ row.businessId }}</RouterLink>
      </template></el-table-column>
      <el-table-column label="消费者组 / 环节" min-width="215"><template #default="{ row }">
        <template v-if="row.consumerGroup"><div>{{ groups[row.consumerGroup] || '其他消费者' }}</div><small class="muted">{{ row.consumerGroup }}</small></template>
        <span v-else>消息发送</span>
      </template></el-table-column>
      <el-table-column label="状态" min-width="95"><template #default="{ row }"><el-tag :type="row.status === 'DEAD' ? 'danger' : row.status === 'SENT' ? 'success' : 'warning'">{{ statuses[row.status] || row.status }}</el-tag></template></el-table-column>
      <el-table-column prop="attempts" label="尝试次数" min-width="90" />
      <el-table-column label="时间" min-width="182"><template #default="{ row }"><div>{{ dateTime(row.createdAt) }}</div><small v-if="row.status === 'PENDING'" class="muted">下次 {{ dateTime(row.nextAttemptAt) }}</small></template></el-table-column>
      <el-table-column prop="lastError" label="最近错误" min-width="180" show-overflow-tooltip />
      <el-table-column label="操作" width="110" fixed="right"><template #default="{ row }"><el-button v-if="row.status === 'DEAD' && row.eventType !== 'COUPON_CLAIM'" link type="primary" :loading="pending.has(row.id)" @click="retry(row)">{{ row.consumerGroup ? '仅重放本组' : '重新投递' }}</el-button></template></el-table-column>
    </el-table></div>
  </section>
</template>
