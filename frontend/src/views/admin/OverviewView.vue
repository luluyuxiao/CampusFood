<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { CircleCheck, Money, Tickets } from '@element-plus/icons-vue'
import ResourceState from '../../components/ResourceState.vue'
import { useResource } from '../../composables/requests'
import { money } from '../../format'
import { request } from '../../http'
import type { Stats } from '../../models'
import { useRealtimeStore } from '../../stores/realtime'

const days = ref(7)
const realtime = useRealtimeStore()
const { data, loading, error, load } = useResource<Stats | null>(null)
const maxDaily = computed(() => Math.max(1, ...(data.value?.daily.map(day => day.revenue) || [])))
const metrics = computed(() => data.value ? [
  { label: '营业额', value: `¥${money(data.value.revenue)}`, icon: Money, tone: 'green' },
  { label: '订单量', value: data.value.orderCount, icon: Tickets, tone: 'amber' },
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
    <div class="page-title"><div><h1>经营概览</h1><p class="muted">查看营业额、订单量和热销餐品。</p></div>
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
