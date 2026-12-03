<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { Plus } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import ResourceState from '../../components/ResourceState.vue'
import { useActions, useClock, useResource } from '../../composables/requests'
import { dateTime, money } from '../../format'
import { request } from '../../http'
import type { Activity } from '../../models'
import { useSessionStore } from '../../stores/session'

const endpoint = '/admin/coupons/activities'
const auth = useSessionStore()
const now = useClock()
const { data, loading, error, load } = useResource<Activity[]>([])
const { pending, run } = useActions()
const publisher = ref(false)
const stockEditor = ref(false)
const selected = ref<Activity>()
const delta = ref(0)
const form = reactive({ title: '', totalStock: 100, amount: 5, threshold: 20, startAt: null as Date | null, endAt: null as Date | null, validUntil: null as Date | null })
const valid = computed(() => form.title.trim() && form.totalStock > 0 && form.amount > 0 && form.threshold >= 0 &&
  form.startAt && form.endAt && form.validUntil && form.startAt < form.endAt && form.endAt < form.validUntil && +form.endAt > now.value)

function refresh() { return load(signal => request<Activity[]>(endpoint, { signal })) }
void refresh()

function openPublisher() {
  Object.assign(form, { title: '', totalStock: 100, amount: 5, threshold: 20, startAt: null, endAt: null, validUntil: null })
  publisher.value = true
}

function publish() {
  if (!valid.value) return
  void run('publish', async () => {
    await request<Activity>(endpoint, { method: 'POST', data: {
      ...form, title: form.title.trim(), startAt: form.startAt?.toISOString(), endAt: form.endAt?.toISOString(), validUntil: form.validUntil?.toISOString(),
    } })
    publisher.value = false
    ElMessage.success('优惠券活动已发布')
    await refresh()
  })
}

function state(activity: Activity) {
  if (Date.parse(activity.startAt) > now.value) return { label: '待开始', tone: 'warning' as const }
  if (Date.parse(activity.endAt) <= now.value) return { label: '已结束', tone: 'info' as const }
  return { label: '进行中', tone: 'success' as const }
}

function openStock(activity: Activity) {
  selected.value = activity
  delta.value = 0
  stockEditor.value = true
}

function changeStock() {
  const activity = selected.value
  if (!activity || !delta.value) return
  void run('stock', async () => {
    await request<Activity>(`${endpoint}/${activity.id}/stock`, { method: 'PATCH', data: { delta: delta.value } })
    stockEditor.value = false
    ElMessage.success('优惠券库存已调整')
    await refresh()
  })
}

function warm(activity: Activity) {
  void run(`warm-${activity.id}`, async () => {
    await request<Activity>(`${endpoint}/${activity.id}/warm`, { method: 'POST' })
    ElMessage.success('活动预热已检查')
    await refresh()
  })
}
</script>

<template>
  <section class="admin-page">
    <div class="page-title"><div><h1>优惠券活动</h1><p class="muted">查看限量领券活动和剩余库存。</p></div>
      <button v-if="auth.user?.role === 'ADMIN'" type="button" class="button button-green" @click="openPublisher"><el-icon><Plus /></el-icon> 发布活动</button>
    </div>
    <ResourceState v-if="loading || error || !data.length" :loading="loading" :error="error" empty="暂无优惠券活动" @retry="refresh" />
    <div v-else class="panel table-panel"><el-table :data="data" row-key="id">
      <el-table-column prop="title" label="活动名称" min-width="150" />
      <el-table-column label="优惠" min-width="130"><template #default="{ row }">满 ¥{{ money(row.threshold) }} 减 ¥{{ money(row.amount) }}</template></el-table-column>
      <el-table-column label="库存 / 总量" min-width="100"><template #default="{ row }">{{ row.stock }} / {{ row.totalStock }}</template></el-table-column>
      <el-table-column label="活动时间" min-width="178"><template #default="{ row }"><div>{{ dateTime(row.startAt) }}</div><div class="muted">至 {{ dateTime(row.endAt) }}</div></template></el-table-column>
      <el-table-column label="状态" min-width="85"><template #default="{ row }"><el-tag :type="state(row).tone">{{ state(row).label }}</el-tag></template></el-table-column>
      <el-table-column v-if="auth.user?.role === 'ADMIN'" label="操作" min-width="155"><template #default="{ row }">
        <el-button link type="primary" :disabled="Date.parse(row.startAt) <= now" @click="openStock(row)">调整库存</el-button>
        <el-button link type="primary" :loading="pending.has(`warm-${row.id}`)" :disabled="Date.parse(row.endAt) <= now" @click="warm(row)">检查预热</el-button>
      </template></el-table-column>
    </el-table></div>
    <el-dialog v-model="publisher" title="发布优惠券活动" width="min(92vw, 570px)" :close-on-click-modal="false">
      <form class="field-stack" @submit.prevent="publish">
        <label for="activity-title">活动名称</label><el-input id="activity-title" v-model="form.title" maxlength="100" required />
        <div class="form-columns"><div class="field-stack"><label for="activity-amount">优惠金额（元）</label><el-input-number id="activity-amount" v-model="form.amount" :min="0.01" :max="99999999" :step="0.01" :precision="2" /></div>
          <div class="field-stack"><label for="activity-threshold">最低消费（元）</label><el-input-number id="activity-threshold" v-model="form.threshold" :min="0" :max="99999999" :step="0.01" :precision="2" /></div></div>
        <label for="activity-stock">发放数量</label><el-input-number id="activity-stock" v-model="form.totalStock" :min="1" :max="1000000" :precision="0" />
        <label for="activity-start">开始时间（设备时区）</label><el-date-picker id="activity-start" v-model="form.startAt" type="datetime" placeholder="选择开始时间" />
        <label for="activity-end">结束时间（设备时区）</label><el-date-picker id="activity-end" v-model="form.endAt" type="datetime" placeholder="选择结束时间" />
        <label for="activity-valid">券有效期至（设备时区）</label><el-date-picker id="activity-valid" v-model="form.validUntil" type="datetime" placeholder="选择有效期截止时间" />
        <small class="muted">券有效期须晚于活动结束时间。</small>
        <div class="actions-row"><el-button @click="publisher = false">取消</el-button><el-button type="primary" native-type="submit" :loading="pending.has('publish')" :disabled="!valid">发布</el-button></div>
      </form>
    </el-dialog>
    <el-dialog v-model="stockEditor" title="调整优惠券库存" width="min(92vw, 460px)" :close-on-click-modal="false">
      <form v-if="selected" class="field-stack" @submit.prevent="changeStock"><p>{{ selected.title }} · 剩余 {{ selected.stock }} 张</p>
        <label for="coupon-delta">变动数量（正数增加，负数减少）</label><el-input-number id="coupon-delta" v-model="delta" :min="1 - selected.totalStock" :max="1000000 - selected.totalStock" :precision="0" />
        <div class="actions-row"><el-button @click="stockEditor = false">取消</el-button><el-button type="primary" native-type="submit" :loading="pending.has('stock')" :disabled="!delta">确认调整</el-button></div>
      </form>
    </el-dialog>
  </section>
</template>
