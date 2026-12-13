<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ArrowLeft, Bell, Clock, CreditCard, Refresh } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import PickupCode from '../components/PickupCode.vue'
import ResourceState from '../components/ResourceState.vue'
import { useActions, useClock, useResource } from '../composables/requests'
import { countdown, dateTime, money, orderLabels, orderTones, remaining } from '../format'
import { request } from '../http'
import type { Order, OrderItem, OrderStatus, Review, Transition } from '../models'
import { useRealtimeStore } from '../stores/realtime'
import { useSessionStore } from '../stores/session'

const route = useRoute()
const realtime = useRealtimeStore()
const auth = useSessionStore()
const now = useClock()
const admin = computed(() => route.name === 'admin-order')
const id = computed(() => Number(route.params.id))
const { data: order, loading, error, load, clear } = useResource<Order | null>(null)
const { pending, run } = useActions()
const reviewItem = ref<OrderItem>()
const reviewVisible = ref(false)
const rating = ref(5)
const reviewText = ref('')
const rejectVisible = ref(false)
const reason = ref('')
const stages: OrderStatus[] = ['PENDING_PAYMENT', 'PAID', 'PREPARING', 'READY', 'COMPLETED']
const stage = computed(() => order.value ? stages.indexOf(order.value.status) : -1)
const seconds = computed(() => order.value ? remaining(order.value.expireAt, now.value) : 0)
const urgeCooldown = computed(() => order.value?.lastUrgedAt ? Math.max(0, Math.ceil((Date.parse(order.value.lastUrgedAt) + 60_000 - now.value) / 1000)) : 0)
const canUrge = computed(() => order.value?.status === 'PAID' || order.value?.status === 'PREPARING')
const path = computed(() => `${admin.value ? '/admin/orders' : '/orders'}/${id.value}`)
let checkedTimeout = 0

function reload(quiet = false) {
  return load(signal => request<Order>(path.value, { signal }), quiet)
}

watch([admin, id], () => {
  checkedTimeout = 0
  reviewVisible.value = false
  rejectVisible.value = false
  clear()
  void reload()
}, { immediate: true })
watch(() => realtime.revision, () => { void reload(true) })
watch(now, value => {
  if (order.value?.status !== 'PENDING_PAYMENT' || seconds.value || loading.value || pending.size || value - checkedTimeout < 5000) return
  checkedTimeout = value
  void reload(true)
})

async function confirm(message: string, title: string, label: string) {
  return ElMessageBox.confirm(message, title, { confirmButtonText: label, cancelButtonText: '返回', type: 'warning' })
    .then(() => true).catch(() => false)
}

function userAction(action: 'pay' | 'cancel' | 'urge') {
  void run(action, async () => {
    const token = auth.token
    const endpoint = `${path.value}/${action}`
    if (action === 'pay' && !await confirm(`确认模拟支付 ¥${money(order.value?.total || 0)}？此操作仅生成本地模拟流水。`, '模拟支付', '确认模拟支付')) return
    if (action === 'cancel' && !await confirm('确认取消这笔待支付订单？预留库存将释放。', '取消订单', '确认取消')) return
    try {
      const updated = await request<Order>(endpoint, { method: 'POST' })
      if (token !== auth.token) return
      if (action === 'pay') {
        if (updated.status === 'CANCELLED') ElMessage.info(updated.cancelReason || '订单已取消')
        else if (realtime.firstPaymentNotice(updated.id)) ElMessage.success('模拟支付成功')
      } else ElMessage.success(action === 'cancel' ? '订单已取消' : '已向餐厅发送催单提醒')
    } finally {
      await reload(true)
    }
  })
}

function transition(action: Transition) {
  void run('transition', async () => {
    const token = auth.token
    const endpoint = `${path.value}/transition`
    const updated = await request<Order>(endpoint, { method: 'POST', data: { action, ...(action === 'REJECT' && { reason: reason.value.trim() }) } })
    if (token !== auth.token) return
    if (action === 'ACCEPT' || action === 'REJECT') realtime.checkPending(updated.id)
    rejectVisible.value = false
    ElMessage.success('订单状态已更新')
    await reload(true)
  })
}

function openReview(item: OrderItem) {
  reviewItem.value = item
  rating.value = 5
  reviewText.value = ''
  reviewVisible.value = true
}

function postReview() {
  const item = reviewItem.value
  if (!item || !rating.value || !reviewText.value.trim()) return
  void run('review', async () => {
    await request<Review>(`${path.value}/reviews`, { method: 'POST', data: { orderDetailId: item.id, rating: rating.value, comment: reviewText.value.trim() } })
    reviewVisible.value = false
    ElMessage.success('评价已发布')
    await reload(true)
  })
}
</script>

<template>
  <section :class="admin ? 'admin-page' : 'shell page-section'">
    <RouterLink :to="{ name: admin ? 'admin-orders' : 'orders' }" class="back-link"><el-icon><ArrowLeft /></el-icon> 返回订单列表</RouterLink>
    <div class="page-title"><h1>订单 #{{ id }}</h1><button type="button" class="button button-outline" :disabled="loading" @click="reload()"><el-icon><Refresh /></el-icon> 刷新</button></div>
    <ResourceState v-if="loading || (!order && error) || !order" :loading="loading" :error="error" empty="没有找到该订单" @retry="reload()" />
    <template v-else>
      <el-alert v-if="error" :title="error" type="warning" :closable="false" show-icon />
      <div class="order-detail-grid">
        <div class="order-detail-main">
          <section class="panel order-flow">
            <div class="panel-heading"><h2>{{ order.merchantName }}</h2><el-tag :type="orderTones[order.status]">{{ orderLabels[order.status] }}</el-tag></div>
            <ol v-if="order.status !== 'CANCELLED'" class="order-stages" aria-label="订单进度">
              <li v-for="(step, index) in stages" :key="step" :class="{ done: index <= stage }" :aria-current="index === stage ? 'step' : undefined"><span></span>{{ orderLabels[step] }}</li>
            </ol>
            <p v-else class="muted">{{ order.cancelReason || '订单已取消' }}</p>
            <p v-if="order.status === 'PENDING_PAYMENT'" class="deadline"><el-icon><Clock /></el-icon>{{ seconds ? `剩余支付时间 ${countdown(seconds)}` : '支付时间已到，正在确认订单状态' }}</p>
            <p v-if="!admin && order.status === 'READY'" class="pickup-note">餐品已备好，请前往餐厅取餐。</p>
            <p v-if="admin && order.lastUrgedAt" class="deadline"><el-icon><Bell /></el-icon> 最近催单 {{ dateTime(order.lastUrgedAt) }}</p>
            <div class="actions-row order-actions">
              <template v-if="!admin">
                <template v-if="order.status === 'PENDING_PAYMENT'">
                  <button type="button" class="button button-green" :disabled="!!pending.size || !seconds" @click="userAction('pay')"><el-icon><CreditCard /></el-icon> 模拟支付</button>
                  <button type="button" class="button button-outline" :disabled="!!pending.size" @click="userAction('cancel')">取消订单</button>
                </template>
                <button v-if="canUrge" type="button" class="button button-outline" :disabled="!!pending.size || !!urgeCooldown" @click="userAction('urge')"><el-icon><Bell /></el-icon> {{ urgeCooldown ? `${urgeCooldown} 秒后可催单` : '催单' }}</button>
              </template>
              <template v-else>
                <template v-if="order.status === 'PAID'">
                  <button type="button" class="button button-green" :disabled="!!pending.size" @click="transition('ACCEPT')">接单</button>
                  <button type="button" class="button button-outline" :disabled="!!pending.size" @click="reason = ''; rejectVisible = true">拒单</button>
                </template>
                <button v-if="order.status === 'PREPARING'" type="button" class="button button-green" :disabled="!!pending.size" @click="transition('READY')">制作完成</button>
                <RouterLink v-if="order.status === 'READY'" :to="{ name: 'admin-orders', hash: '#pickup-redemption' }" class="button button-green">前往取餐核销</RouterLink>
              </template>
            </div>
          </section>
          <PickupCode v-if="!admin && order.status === 'READY'" :key="order.id" :order-id="order.id" />
          <section class="panel order-products">
            <div class="panel-heading"><h2>餐品明细</h2></div>
            <ul class="ordered-items">
              <li v-for="item in order.details" :key="item.id"><div><strong>{{ item.name }}</strong><span class="muted">¥{{ money(item.unitPrice) }} × {{ item.quantity }}</span></div>
                <div><strong>¥{{ money(item.lineTotal) }}</strong><button v-if="!admin && order.status === 'COMPLETED' && item.type === 'DISH' && !item.reviewed" type="button" class="text-action" @click="openReview(item)">评价菜品</button><span v-else-if="item.reviewed && !admin" class="muted">已评价</span></div></li>
            </ul>
          </section>
        </div>
        <aside class="panel order-bill">
          <div class="panel-heading"><h2>订单信息</h2></div>
          <dl class="bill-lines"><dt>下单时间</dt><dd>{{ dateTime(order.createdAt) }}</dd><dt v-if="order.paidAt">支付时间</dt><dd v-if="order.paidAt">{{ dateTime(order.paidAt) }}</dd><dt>备注</dt><dd>{{ order.remark || '—' }}</dd></dl>
          <dl class="bill-lines"><dt>商品小计</dt><dd>¥{{ money(order.subtotal) }}</dd><dt>优惠抵扣</dt><dd>− ¥{{ money(order.discount) }}</dd><dt class="bill-total">订单金额</dt><dd class="bill-total price">¥{{ money(order.total) }}</dd></dl>
        </aside>
      </div>
    </template>
    <el-dialog v-model="reviewVisible" :title="`评价 ${reviewItem?.name || '菜品'}`" width="min(92vw, 460px)" :close-on-click-modal="false">
      <form class="field-stack" @submit.prevent="postReview"><label>评分</label><el-rate v-model="rating" aria-label="评分" />
        <label for="review-text">评价内容</label><el-input id="review-text" v-model="reviewText" type="textarea" :rows="4" maxlength="500" show-word-limit required />
        <div class="actions-row"><el-button @click="reviewVisible = false">取消</el-button><el-button type="primary" native-type="submit" :loading="pending.has('review')" :disabled="!reviewText.trim() || !rating">发布评价</el-button></div>
      </form>
    </el-dialog>
    <el-dialog v-model="rejectVisible" title="拒绝订单" width="min(92vw, 440px)" :close-on-click-modal="false">
      <form class="field-stack" @submit.prevent="transition('REJECT')"><label for="reject-reason">拒单原因</label><el-input id="reject-reason" v-model="reason" type="textarea" :rows="3" maxlength="200" required />
        <div class="actions-row"><el-button @click="rejectVisible = false">返回</el-button><el-button type="danger" native-type="submit" :loading="pending.has('transition')" :disabled="!reason.trim()">确认拒单</el-button></div>
      </form>
    </el-dialog>
  </section>
</template>
