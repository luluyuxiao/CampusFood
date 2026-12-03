<script setup lang="ts">
import { computed, onScopeDispose, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Clock, Ticket } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { useActions, useClock, useResource } from '../../composables/requests'
import { countdown, couponLabels, dateTime, money, remaining } from '../../format'
import { ApiError, request } from '../../http'
import type { Activity, Claim, Coupon } from '../../models'
import { useSessionStore } from '../../stores/session'
import { useShopStore } from '../../stores/shop'
import MerchantPicker from '../../components/MerchantPicker.vue'
import ResourceState from '../../components/ResourceState.vue'

const route = useRoute()
const router = useRouter()
const auth = useSessionStore()
const shop = useShopStore()
const now = useClock()
const tab = ref<'activities' | 'mine'>('activities')
const { data: activities, loading, error, load, clear } = useResource<Activity[]>([])
const mine = useResource<Coupon[]>([])
const { pending, run } = useActions()
const claims = ref<Record<number, Claim>>({})
const claimStorage = computed(() => `campusfood.claims.${auth.user?.id}`)
const timers = new Map<number, number>()
let pollController = new AbortController()

function loadActivities() {
  const merchantId = shop.merchant?.id
  if (!merchantId) return clear()
  void load(signal => request<Activity[]>('/coupons/activities', { anonymous: true, params: { merchantId }, signal }))
}

function loadMine() {
  const merchantId = shop.merchant?.id
  if (!merchantId || auth.user?.role !== 'USER') return mine.clear()
  void mine.load(signal => request<Coupon[]>('/coupons/mine', { params: { merchantId }, signal }))
}

function persistClaims() {
  try { sessionStorage.setItem(claimStorage.value, JSON.stringify(claims.value)) } catch { /* optional persistence */ }
}

function saveClaim(claim: Claim) {
  claims.value[claim.activityId] = claim
  persistClaims()
}

function stopPolling() {
  for (const timer of timers.values()) window.clearTimeout(timer)
  timers.clear()
  pollController.abort()
  pollController = new AbortController()
}

function poll(claim: Claim, delay = 1000) {
  if (claim.status !== 'PENDING') return
  const previous = timers.get(claim.activityId)
  if (previous !== undefined) window.clearTimeout(previous)
  const signal = pollController.signal
  timers.set(claim.activityId, window.setTimeout(async () => {
    timers.delete(claim.activityId)
    const nextDelay = Math.min(8000, delay * 1.5)
    try {
      const result = await request<Claim>(`/coupons/claims/${encodeURIComponent(claim.requestId)}`, { signal })
      if (signal.aborted) return
      saveClaim(result)
      if (result.status === 'PENDING') poll(result, nextDelay)
      else {
        if (result.status === 'SUCCEEDED') ElMessage.success('优惠券领取成功')
        else ElMessage.warning(result.message || '本次领取未成功')
        loadMine()
        loadActivities()
      }
    } catch (failure) {
      if (signal.aborted) return
      if (failure instanceof ApiError && failure.code === 'COUPON_REQUEST_NOT_FOUND') {
        delete claims.value[claim.activityId]
        persistClaims()
        ElMessage.warning('暂未查询到领取申请，请刷新领券活动后重试')
        loadMine()
        loadActivities()
      } else {
        poll(claim, nextDelay)
      }
    }
  }, delay))
}

watch(() => auth.token, () => {
  stopPolling()
  claims.value = {}
  if (auth.user?.role === 'USER') {
    try {
      claims.value = JSON.parse(sessionStorage.getItem(claimStorage.value) || '{}') as Record<number, Claim>
    } catch { /* this page starts with an empty claim history */ }
    for (const value of Object.values(claims.value)) poll(value)
  }
  loadMine()
}, { immediate: true })
watch(() => shop.merchant?.id, () => { mine.clear(); clear(); loadActivities(); loadMine() }, { immediate: true })
onScopeDispose(stopPolling)

function claimState(activity: Activity) {
  const current = claims.value[activity.id]
  if (current?.status === 'SUCCEEDED' || mine.data.value.some(coupon => coupon.activityId === activity.id)) return 'CLAIMED'
  if (current?.status === 'PENDING') return 'PENDING'
  if (Date.parse(activity.startAt) > now.value) return 'UPCOMING'
  if (Date.parse(activity.endAt) <= now.value) return 'ENDED'
  return activity.stock > 0 ? 'OPEN' : 'SOLD_OUT'
}

const activityLabels = { CLAIMED: '已领取', PENDING: '领取处理中', UPCOMING: '尚未开始', ENDED: '活动已结束', OPEN: '立即领取', SOLD_OUT: '已领完' }

function claim(activity: Activity) {
  if (auth.user?.role !== 'USER') {
    void router.push({ name: 'login', query: { redirect: route.fullPath } })
    return
  }
  const token = auth.token
  const signal = pollController.signal
  void run(String(activity.id), async () => {
    const result = await request<Claim>(`/coupons/activities/${activity.id}/claim`, { method: 'POST', signal })
    if (token !== auth.token || signal.aborted) return
    saveClaim(result)
    if (result.status === 'PENDING') poll(result)
    else {
      if (result.status === 'SUCCEEDED') ElMessage.success('优惠券领取成功')
      loadMine()
    }
  })
}
</script>

<template>
  <section class="shell page-section">
    <div class="page-title coupon-title">
      <div><span class="section-icon"><el-icon><Ticket /></el-icon></span><h1>优惠券中心</h1><p class="muted">领取餐厅优惠券，点餐结算时使用。</p></div>
      <MerchantPicker />
    </div>
    <div class="menu-tabs coupon-tabs" aria-label="优惠券导航">
      <button type="button" :class="{ selected: tab === 'activities' }" :aria-pressed="tab === 'activities'" @click="tab = 'activities'; loadActivities()">领券活动</button>
      <button type="button" :class="{ selected: tab === 'mine' }" :aria-pressed="tab === 'mine'" @click="tab = 'mine'; loadMine()">我的优惠券</button>
    </div>
    <ResourceState v-if="shop.merchantsLoading || shop.merchantsError || !shop.merchant" :loading="shop.merchantsLoading" :error="shop.merchantsError"
      empty="暂无可选餐厅" @retry="shop.loadMerchants(true)" />
    <template v-else-if="tab === 'activities'">
      <ResourceState v-if="loading || error || !activities.length" :loading="loading" :error="error" empty="餐厅暂时没有优惠活动" @retry="loadActivities" />
      <div v-else class="ticket-grid">
        <article v-for="activity in activities" :key="activity.id" class="offer-ticket">
          <div class="ticket-value"><span class="price"><small>¥</small>{{ money(activity.amount) }}</span><span>满 ¥{{ money(activity.threshold) }} 可用</span></div>
          <div class="ticket-details">
            <h2>{{ activity.title }}</h2>
            <span v-if="claimState(activity) === 'UPCOMING'" class="ticket-time"><el-icon><Clock /></el-icon> {{ countdown(remaining(activity.startAt, now)) }} 后开始</span>
            <span v-else-if="claimState(activity) === 'OPEN'" class="ticket-time"><el-icon><Clock /></el-icon> {{ countdown(remaining(activity.endAt, now)) }} 后结束</span>
            <span v-else class="ticket-time">{{ dateTime(activity.endAt) }} 截止</span>
            <small v-if="claims[activity.id]?.status === 'FAILED'" class="inline-error">{{ claims[activity.id].message || '上次领取失败' }}</small>
            <button type="button" class="button button-green button-small" :disabled="pending.has(String(activity.id)) || claimState(activity) !== 'OPEN'" @click="claim(activity)">
              {{ pending.has(String(activity.id)) ? '正在提交…' : activityLabels[claimState(activity)] }}
            </button>
          </div>
        </article>
      </div>
    </template>
    <template v-else>
      <div v-if="auth.user?.role !== 'USER'" class="guest-coupons panel">
        <ResourceState empty="登录后查看优惠券" />
        <RouterLink :to="{ name: 'login', query: { redirect: route.fullPath } }" class="button button-green">去登录</RouterLink>
      </div>
      <ResourceState v-else-if="mine.loading.value || mine.error.value || !mine.data.value.length" :loading="mine.loading.value" :error="mine.error.value"
        empty="还没有领取优惠券" @retry="loadMine" />
      <div v-else class="ticket-grid">
        <article v-for="coupon in mine.data.value" :key="coupon.id" class="offer-ticket" :class="{ 'ticket-inactive': coupon.status !== 'AVAILABLE' }">
          <div class="ticket-value"><span class="price"><small>¥</small>{{ money(coupon.amount) }}</span><span>满 ¥{{ money(coupon.threshold) }} 可用</span></div>
          <div class="ticket-details"><h2>{{ coupon.title }}</h2><span class="ticket-time">有效至 {{ dateTime(coupon.validUntil) }}</span>
            <el-tag :type="coupon.status === 'AVAILABLE' ? 'success' : 'info'">{{ couponLabels[coupon.status] }}</el-tag></div>
        </article>
      </div>
    </template>
  </section>
</template>
