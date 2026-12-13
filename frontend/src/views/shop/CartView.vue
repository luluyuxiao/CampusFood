<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ArrowLeft, ArrowRight, CreditCard } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import CartLine from '../../components/CartLine.vue'
import MerchantPicker from '../../components/MerchantPicker.vue'
import ResourceState from '../../components/ResourceState.vue'
import { useActions, useClock, useResource } from '../../composables/requests'
import { cents, money } from '../../format'
import { ApiError, request } from '../../http'
import type { CartItem, Coupon, Order } from '../../models'
import { useSessionStore } from '../../stores/session'
import { useShopStore } from '../../stores/shop'

interface CheckoutAttempt {
  key: string
  body: { merchantId: number; couponId?: number; remark?: string }
}

const router = useRouter()
const shop = useShopStore()
const auth = useSessionStore()
const couponId = ref<number>()
const remark = ref('')
const retry = ref<CheckoutAttempt>()
const now = useClock()
const { pending, run } = useActions()
const { data: coupons, error: couponsError, loading: couponsLoading, load, clear } = useResource<Coupon[]>([])
const total = computed(() => shop.cart?.total || 0)
const couponsAvailable = computed(() => coupons.value.filter(coupon => coupon.status === 'AVAILABLE' && Date.parse(coupon.validUntil) > now.value))
const eligible = computed(() => couponsAvailable.value.filter(coupon => cents(total.value) >= cents(coupon.threshold)))
const selected = computed(() => eligible.value.find(coupon => coupon.id === couponId.value))
const discount = computed(() => selected.value ? Math.min(cents(total.value), cents(selected.value.amount)) / 100 : 0)
const checkoutTotal = computed(() => (cents(total.value) - cents(discount.value)) / 100)
const validCart = computed(() => !!shop.cart?.items.length && shop.cart.items.every(item => item.available && item.stock >= item.quantity))
const storageKey = computed(() => `campusfood.checkout.${auth.user?.id}.${shop.merchant?.id}`)

function loadCoupons() {
  const merchantId = shop.merchant?.id
  if (!merchantId) return clear()
  void load(signal => request<Coupon[]>('/coupons/mine', { params: { merchantId }, signal }))
}

watch(storageKey, () => {
  couponId.value = undefined
  remark.value = ''
  retry.value = undefined
  try {
    const saved = JSON.parse(sessionStorage.getItem(storageKey.value) || 'null') as CheckoutAttempt | null
    if (saved?.key && saved.body.merchantId === shop.merchant?.id) {
      retry.value = saved
      couponId.value = saved.body.couponId
      remark.value = saved.body.remark || ''
    }
  } catch { /* the active page can still retry without storage */ }
  loadCoupons()
}, { immediate: true })

watch(eligible, list => {
  if (!retry.value && !list.some(coupon => coupon.id === couponId.value)) couponId.value = undefined
})

function quantity(item: CartItem, value: number) {
  void run('cart', () => shop.updateCart(item.type, item.productId, value))
}

function emptyCart() {
  void run('cart', async () => {
    const confirmed = await ElMessageBox.confirm('确定移除这个餐厅购物车中的所有商品？', '清空购物车', {
      confirmButtonText: '清空', cancelButtonText: '保留商品', type: 'warning',
    }).then(() => true).catch(() => false)
    if (confirmed) await shop.emptyCart()
  })
}

function checkout() {
  const merchantId = shop.merchant?.id
  if (!merchantId || shop.cartWriting || (!retry.value && !validCart.value)) return
  void run('checkout', async () => {
    const slot = storageKey.value
    const attempt = retry.value || {
      key: globalThis.crypto.randomUUID?.() || Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join(''),
      body: { merchantId, couponId: selected.value?.id, remark: remark.value.trim() || undefined },
    }
    // 保留原请求体和幂等键。响应丢失时，即使购物车已清空也能找回原订单。
    retry.value = attempt
    try { sessionStorage.setItem(slot, JSON.stringify(attempt)) } catch { /* optional persistence */ }

    function clearAttempt() {
      if (storageKey.value === slot) retry.value = undefined
      try { sessionStorage.removeItem(slot) } catch { /* optional persistence */ }
    }

    let order: Order
    try {
      order = await request<Order>('/orders', { method: 'POST', data: attempt.body, headers: { 'Idempotency-Key': attempt.key } })
    } catch (error) {
      // 鉴权失败时可能正在找回一笔已经提交的订单。重新登录后仍需带上原键。
      if (error instanceof ApiError && error.code !== 'REQUEST_FAILED' &&
          (error.status === 400 || error.status === 404 || error.status === 409)) {
        clearAttempt()
        await shop.refreshCart()
      }
      throw error
    }
    clearAttempt()
    void shop.refreshCart()
    ElMessage.success('订单提交成功')
    await router.push({ name: 'order', params: { id: order.id } })
  })
}
</script>

<template>
  <section class="shell page-section">
    <RouterLink :to="{ name: 'menu' }" class="back-link"><el-icon><ArrowLeft /></el-icon> 继续点餐</RouterLink>
    <div class="page-title"><h1>购物车</h1><MerchantPicker /></div>
    <ResourceState v-if="shop.merchantsLoading || shop.merchantsError || !shop.merchant" :loading="shop.merchantsLoading" :error="shop.merchantsError"
      empty="暂时没有可点餐的餐厅" @retry="shop.loadMerchants(true)" />
    <div v-else class="checkout-layout">
      <section class="panel checkout-cart">
        <div class="panel-heading"><h2>已选商品<span v-if="shop.cartCount" class="muted"> · {{ shop.cartCount }} 件</span></h2>
          <button v-if="shop.cartCount" type="button" class="text-action" :disabled="!!retry || pending.size > 0 || shop.cartWriting" @click="emptyCart">清空购物车</button>
        </div>
        <ResourceState v-if="shop.cartLoading || shop.cartError || !shop.cart?.items.length" :loading="shop.cartLoading" :error="shop.cartError"
          empty="购物车是空的" description="从菜单加入喜欢的菜品" @retry="shop.refreshCart" />
        <ul v-else class="cart-lines">
          <CartLine v-for="item in shop.cart.items" :key="`${item.type}:${item.productId}`" :item="item" full
            :disabled="!!retry || shop.cartWriting || pending.size > 0" @quantity="quantity" />
        </ul>
      </section>
      <form class="panel checkout-summary" @submit.prevent="checkout">
        <div class="panel-heading"><h2><el-icon><CreditCard /></el-icon> 订单结算</h2></div>
        <el-alert v-if="retry" title="上次提交结果尚未确认，请继续查询原订单。" type="warning" :closable="false" show-icon />
        <div v-else class="field-stack">
          <label for="checkout-coupon">优惠券</label>
          <el-select id="checkout-coupon" v-model="couponId" clearable :loading="couponsLoading" :disabled="pending.size > 0"
            :placeholder="eligible.length ? '选择优惠券' : '暂无符合门槛的优惠券'">
            <el-option v-for="coupon in couponsAvailable" :key="coupon.id" :label="`${coupon.title} · 满 ¥${money(coupon.threshold)} 减 ¥${money(coupon.amount)}`"
              :value="coupon.id" :disabled="!eligible.some(item => item.id === coupon.id)" />
          </el-select>
          <div v-if="couponsError" class="inline-error">{{ couponsError }} <button type="button" class="text-action" @click="loadCoupons">重试</button></div>
          <label for="checkout-note">备注</label>
          <el-input id="checkout-note" v-model="remark" type="textarea" :rows="2" maxlength="200" show-word-limit placeholder="选填，例如少辣" :disabled="pending.size > 0" />
        </div>
        <dl v-if="!retry" class="bill-lines"><dt>商品小计</dt><dd>¥{{ money(total) }}</dd><dt>优惠抵扣</dt><dd>− ¥{{ money(discount) }}</dd>
          <dt class="bill-total">预计应付</dt><dd class="bill-total price">¥{{ money(checkoutTotal) }}</dd></dl>
        <el-alert v-if="shop.cartCount && !validCart && !retry" title="请先移除下架商品或调整超出库存的数量。" type="warning" :closable="false" />
        <button type="submit" class="button button-green" :disabled="pending.size > 0 || shop.cartLoading || shop.cartWriting || (!retry && !validCart)">
          {{ pending.has('checkout') ? '正在确认…' : retry ? '确认上次提交' : '提交订单' }} <el-icon><ArrowRight /></el-icon>
        </button>
      </form>
    </div>
  </section>
</template>
