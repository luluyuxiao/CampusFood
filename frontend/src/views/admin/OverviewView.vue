<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { CircleCheck, Money, Refresh, Tickets } from '@element-plus/icons-vue'
import ResourceState from '../../components/ResourceState.vue'
import { usePaymentSummary } from '../../composables/paymentSummary'
import { useResource } from '../../composables/requests'
import { money } from '../../format'
import { request } from '../../http'
import type { Stats, TodayStats } from '../../models'
import { useRealtimeStore } from '../../stores/realtime'

const days = ref(7)
const realtime = useRealtimeStore()
const { data: today, loading: todayLoading, error: todayError, refresh: refreshToday } = usePaymentSummary<TodayStats>('/admin/stats/today')
const { data, loading, error, load } = useResource<Stats | null>(null)
const maxDaily = computed(() => Math.max(1, ...(data.value?.daily.map(day => day.revenue) || [])))
const metrics = computed(() => data.value ? [
  { label: '净营业额', value: `¥${money(data.value.revenue)}`, icon: Money, tone: 'green' },
  { label: '创建订单量', value: data.value.orderCount, icon: Tickets, tone: 'amber' },
  { label: '已完成订单', value: data.value.completedCount, icon: CircleCheck, tone: 'blue' },
] : [])

function refresh(quiet = false) {
  return load(signal => request<Stats>('/admin/stats', { params: { days: days.value }, signal }), quiet)
}

watch(days, () => { void refresh() }, { immediate: true })
watch(() => realtime.revision, () => { void refresh(true) })
</script>

<template>
  <section class="admin-page">
    <div class="page-title"><div><h1>经营概览</h1><p class="muted">按北京时间统计，退款冲减原支付日的数据。</p></div>
      <button class="button button-outline" type="button" :disabled="todayLoading || loading" @click="refreshToday(); refresh()"><el-icon><Refresh /></el-icon> 刷新</button>
    </div>
    <ResourceState v-if="todayLoading || todayError || !today" :loading="todayLoading" :error="todayError" empty="暂无今日统计" @retry="refreshToday()" />
    <section v-else class="dashboard-grid today-summary" aria-labelledby="today-heading">
      <div class="panel today-metrics">
        <div class="panel-heading"><h2 id="today-heading">今日经营</h2><time :datetime="today.date">{{ today.date }}</time></div>
        <dl>
          <div><dt>今日净营业额</dt><dd>¥{{ money(today.revenue) }}</dd></div>
          <div><dt>有效支付订单量</dt><dd>{{ today.paidOrders }}</dd></div>
        </dl>
        <p>已扣除退款订单，支付和退款后数据可能稍有延迟。</p>
      </div>
      <aside class="panel popular-panel" aria-labelledby="today-ranking">
        <div class="panel-heading"><h2 id="today-ranking">今日热门商品</h2><span class="muted">按销量排名</span></div>
        <p v-if="!today.popular.length" class="muted">今日暂无销售记录</p>
        <ol v-else class="popular-list">
          <li v-for="({ product, quantity }, index) in today.popular" :key="`${product.type}:${product.id}`">
            <span class="rank">{{ index + 1 }}</span><strong>{{ product.name }}</strong>
            <small v-if="!product.available" class="muted">已下架</small><span class="muted">{{ quantity }} 份</span>
          </li>
        </ol>
      </aside>
    </section>
    <div class="panel-heading range-heading">
      <h2>近 {{ days }} 日经营</h2>
      <el-select v-model="days" class="compact-select" aria-label="统计时间范围"><el-option v-for="count in [7, 14, 30]" :key="count" :label="`近 ${count} 日`" :value="count" /></el-select>
    </div>
    <ResourceState v-if="loading || error || !data" :loading="loading" :error="error" empty="暂无统计数据" @retry="refresh()" />
    <template v-else>
      <div class="metrics-grid">
        <article v-for="metric in metrics" :key="metric.label" class="panel metric-card">
          <span :class="['section-icon', `metric-${metric.tone}`]"><el-icon><component :is="metric.icon" /></el-icon></span>
          <span class="muted">{{ metric.label }}</span><strong>{{ metric.value }}</strong>
        </article>
      </div>
      <div class="dashboard-grid">
        <section class="panel chart-panel" aria-labelledby="revenue-chart-heading">
          <div class="panel-heading"><h2 id="revenue-chart-heading">日营业额</h2><span class="muted">单位 ¥</span></div>
          <ResourceState v-if="!data.daily.length" empty="暂无营收记录" />
          <div v-else class="chart-scroll">
            <ul class="bar-chart" :style="{ minWidth: `${data.daily.length * 36}px` }">
              <li v-for="day in data.daily" :key="day.date" tabindex="0" :title="`${day.date} · ¥${money(day.revenue)} · ${day.orderCount} 单`">
                <div class="bar-track"><span :style="{ height: `max(2px, ${Math.max(0, day.revenue) * 100 / maxDaily}%)` }"></span></div>
                <time :datetime="day.date">{{ day.date.slice(5) }}</time>
              </li>
            </ul>
          </div>
        </section>
        <section class="panel popular-panel" aria-labelledby="popular-heading">
          <div class="panel-heading"><h2 id="popular-heading">热销餐品</h2></div>
          <ResourceState v-if="!data.popular.length" empty="暂无销售记录" />
          <ol v-else class="popular-list">
            <li v-for="(item, index) in data.popular" :key="`${item.name}-${index}`"><span class="rank">{{ index + 1 }}</span><strong>{{ item.name }}</strong><span class="muted">{{ item.quantity }} 份</span></li>
          </ol>
        </section>
      </div>
    </template>
  </section>
</template>
