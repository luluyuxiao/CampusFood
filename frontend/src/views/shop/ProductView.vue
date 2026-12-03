<script setup lang="ts">
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, ShoppingBag } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { ApiError, request } from '../../http'
import { dateTime, money, productLabels } from '../../format'
import type { Product } from '../../models'
import { useActions, useResource } from '../../composables/requests'
import { useShopStore } from '../../stores/shop'
import { useSessionStore } from '../../stores/session'
import FoodPhoto from '../../components/FoodPhoto.vue'
import ResourceState from '../../components/ResourceState.vue'

const route = useRoute()
const router = useRouter()
const auth = useSessionStore()
const shop = useShopStore()
const merchantId = computed(() => Number(route.params.merchantId))
const { data: product, loading, error, load, clear } = useResource<Product | null>(null)
const { pending, run } = useActions()

function refresh() {
  const merchant = merchantId.value
  const id = Number(route.params.productId)
  const type = route.params.type
  clear()
  return load(async signal => {
    if (!Number.isSafeInteger(merchant) || merchant < 1 || !Number.isSafeInteger(id) || id < 1 || (type !== 'DISH' && type !== 'SETMEAL')) {
      throw new ApiError('商品地址无效', 'INVALID_PRODUCT')
    }
    const result = await request<Product>(`/catalog/${merchant}/products/${type}/${id}`, { anonymous: true, signal })
    if (!signal.aborted && shop.merchantId !== merchant) shop.selectMerchant(merchant)
    return result
  })
}

watch(() => route.params, refresh, { immediate: true })

function add() {
  const current = product.value
  if (!current || !current.available || !current.stock) return
  if (auth.user?.role !== 'USER') {
    void router.push({ name: 'login', query: { redirect: route.fullPath } })
    return
  }
  void run('add', async () => {
    if (shop.merchantId !== merchantId.value || shop.cartLoading || shop.cartWriting) return
    if (shop.cartError) throw new ApiError(shop.cartError, 'CART_READ_FAILED')
    const item = shop.cart?.items.find(item => item.type === current.type && item.productId === current.id)
    await shop.updateCart(current.type, current.id, (item?.quantity || 0) + 1)
    ElMessage.success('已加入购物车')
  })
}
</script>

<template>
  <section class="shell page-section">
    <RouterLink :to="{ name: 'menu' }" class="back-link"><el-icon><ArrowLeft /></el-icon> 返回菜单</RouterLink>
    <ResourceState v-if="loading || error || !product" :loading="loading" :error="error" empty="没有找到该商品" @retry="refresh" />
    <template v-else>
      <article class="product-detail panel">
        <FoodPhoto :src="product.imageUrl" :alt="product.name" eager />
        <div class="product-detail-copy">
          <span class="product-kind">{{ productLabels[product.type] }}</span>
          <h1>{{ product.name }}</h1>
          <p class="muted">{{ product.description }}</p>
          <dl v-if="product.items?.length" class="meal-contents">
            <template v-for="dish in product.items" :key="dish.dishId"><dt>{{ dish.name }}</dt><dd>× {{ dish.quantity }}</dd></template>
          </dl>
          <span class="stock-label">{{ product.stock > 0 ? `还可点 ${product.stock} 份` : '今日售罄' }}</span>
          <strong class="price detail-price"><small>¥</small>{{ money(product.price) }}</strong>
          <button class="button button-green" type="button" :disabled="pending.has('add') || shop.cartWriting || shop.cartLoading || !product.available || !product.stock" @click="add">
            <el-icon><ShoppingBag /></el-icon> {{ pending.has('add') ? '正在加入…' : '加入购物车' }}
          </button>
        </div>
      </article>
      <section v-if="product.type === 'DISH'" class="panel reviews-panel" aria-labelledby="reviews-heading">
        <h2 id="reviews-heading">食客评价</h2>
        <p v-if="!product.reviews?.length" class="muted">这道菜还没有评价。</p>
        <article v-for="(review, index) in product.reviews" :key="index" class="public-review">
          <div><strong>{{ review.displayName }}</strong><time :datetime="review.createdAt">{{ dateTime(review.createdAt) }}</time></div>
          <el-rate :model-value="review.rating" disabled :aria-label="`${review.rating} 分`" />
          <p>{{ review.comment }}</p>
        </article>
      </section>
    </template>
  </section>
</template>
