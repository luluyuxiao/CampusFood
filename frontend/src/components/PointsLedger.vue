<script setup lang="ts">
import { Coin, Refresh } from '@element-plus/icons-vue'
import { usePaymentSummary } from '../composables/paymentSummary'
import { dateTime } from '../format'
import type { Points } from '../models'
import ResourceState from './ResourceState.vue'

const { data, loading, error, refresh } = usePaymentSummary<Points>('/me/points')
</script>

<template>
  <section class="panel points-panel" aria-labelledby="points-title">
    <div class="panel-heading">
      <h2 id="points-title"><el-icon><Coin /></el-icon> 我的积分</h2>
      <button class="text-action" type="button" :disabled="loading" @click="refresh(true)"><el-icon><Refresh /></el-icon> 刷新积分</button>
    </div>
    <ResourceState v-if="loading || error || !data" :loading="loading" :error="error" @retry="refresh()" />
    <template v-else>
      <div class="points-balance">
        <strong>{{ data.balance }}</strong> 分
        <p>每笔实付满 1 元积 1 分，退款后扣回。积分到账可能稍有延迟。</p>
      </div>
      <div class="panel-heading"><h2>积分明细</h2><span class="muted">最近 20 条</span></div>
      <ol v-if="data.entries.length" class="points-list">
        <li v-for="entry in data.entries" :key="entry.id">
          <div>
            <strong>{{ entry.reason === 'PAYMENT' ? '支付奖励' : '退款扣回' }}</strong>
            <RouterLink :to="{ name: 'order', params: { id: entry.orderId } }" class="text-action">订单 #{{ entry.orderId }}</RouterLink>
            <time class="muted" :datetime="entry.createdAt">{{ dateTime(entry.createdAt) }}</time>
          </div>
          <strong :class="entry.delta < 0 ? 'debit' : 'credit'">{{ entry.delta > 0 ? '+' : '' }}{{ entry.delta }}</strong>
        </li>
      </ol>
      <p v-else class="muted">暂无积分变动</p>
    </template>
  </section>
</template>
