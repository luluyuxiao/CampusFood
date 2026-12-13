<script setup lang="ts">
import { ref, watch, onScopeDispose } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowDown, Bowl, Grid, Search, TakeawayBox } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import type { Category, Product } from '../../models'
import { request } from '../../http'
import { useActions, useResource } from '../../composables/requests'
import { useSessionStore } from '../../stores/session'
import { useShopStore } from '../../stores/shop'
import DailyRanking from '../../components/DailyRanking.vue'
import FoodPhoto from '../../components/FoodPhoto.vue'
import MerchantPicker from '../../components/MerchantPicker.vue'
import MiniCart from '../../components/MiniCart.vue'
import ProductCard from '../../components/ProductCard.vue'
import ResourceState from '../../components/ResourceState.vue'

const route = useRoute()
const router = useRouter()
const auth = useSessionStore()
const shop = useShopStore()
const category = ref<number | 'all' | 'bundles'>('all')
const search = ref('')
const keyword = ref('')
let searchTimer: number | undefined
const categories = useResource<Category[]>([])
const { data: products, loading, error, load, clear } = useResource<Product[]>([])
const { run } = useActions()

function loadProducts() {
  const id = shop.merchantId
  if (!id || !shop.merchant) return clear()
  void load(signal => request<Product[]>(`/catalog/${id}/products`, {
    anonymous: true, signal,
    params: {
      categoryId: typeof category.value === 'number' ? category.value : undefined,
      keyword: keyword.value || undefined,
      type: category.value === 'bundles' ? 'SETMEAL' : undefined,
    },
  }))
}

function commitSearch() {
  window.clearTimeout(searchTimer)
  keyword.value = search.value.trim()
}

watch(search, () => {
  window.clearTimeout(searchTimer)
  searchTimer = window.setTimeout(commitSearch, 250)
})
onScopeDispose(() => window.clearTimeout(searchTimer))

watch(() => shop.merchant?.id, id => {
  category.value = 'all'
  categories.clear()
  clear()
  if (id) void categories.load(signal => request<Category[]>(`/catalog/${id}/categories`, { anonymous: true, signal }))
}, { immediate: true, flush: 'sync' })
watch([() => shop.merchant?.id, category, keyword], loadProducts, { immediate: true })

function add(product: Product) {
  if (auth.user?.role !== 'USER') {
    void router.push({ name: 'login', query: { redirect: route.fullPath } })
    return
  }
  void run('cart', async () => {
    if (shop.cartError || shop.cartLoading || shop.cartWriting) return
    const item = shop.cart?.items.find(item => item.type === product.type && item.productId === product.id)
    await shop.updateCart(product.type, product.id, (item?.quantity ?? 0) + 1)
    ElMessage.success('已加入购物车')
  })
}
</script>

<template>
  <div class="shell menu-page">
    <section class="shop-hero" aria-labelledby="hero-heading">
      <div class="hero-copy">
        <MerchantPicker />
        <h1 id="hero-heading">校园食堂<br /><em>在线点餐</em></h1>
        <p>浏览食堂菜单，手机下单，到店自取。</p>
        <a href="#menu-list" class="button button-green hero-cta">去看菜单 <el-icon><ArrowDown /></el-icon></a>
      </div>
      <FoodPhoto src="/food/hero.jpg" alt="照烧鸡腿饭，搭配蔬菜和鸡蛋" eager class="hero-photo" />
    </section>

    <DailyRanking v-if="shop.merchant" :key="shop.merchant.id" :merchant-id="shop.merchant.id"
      :busy="shop.cartWriting || shop.cartLoading || !!shop.cartError" @add="add" />

    <section id="menu-list" class="menu-section" aria-labelledby="menu-heading">
      <div class="menu-heading">
        <div><h2 id="menu-heading">食堂菜单</h2><p v-if="shop.merchant?.description" class="muted">{{ shop.merchant.description }}</p></div>
        <form class="menu-search" role="search" @submit.prevent="commitSearch">
          <el-input v-model="search" :prefix-icon="Search" maxlength="60" placeholder="搜索菜品或套餐" aria-label="搜索菜品或套餐" clearable />
        </form>
      </div>
      <div class="menu-layout">
        <div class="menu-main" :aria-busy="loading || shop.merchantsLoading">
          <div class="menu-tabs" aria-label="菜单分类">
            <button type="button" :class="{ selected: category === 'all' }" :aria-pressed="category === 'all'" @click="category = 'all'"><el-icon><Grid /></el-icon> 全部</button>
            <button v-for="entry in categories.data.value" :key="entry.id" type="button" :class="{ selected: category === entry.id }" :aria-pressed="category === entry.id" @click="category = entry.id">
              <el-icon><Bowl /></el-icon>{{ entry.name }}
            </button>
            <button type="button" :class="{ selected: category === 'bundles' }" :aria-pressed="category === 'bundles'" @click="category = 'bundles'"><el-icon><TakeawayBox /></el-icon> 全部套餐</button>
          </div>
          <ResourceState v-if="shop.merchantsLoading || shop.merchantsError || !shop.merchant" :loading="shop.merchantsLoading" :error="shop.merchantsError"
            empty="暂时没有可点餐的餐厅" @retry="shop.loadMerchants(true)" />
          <ResourceState v-else-if="loading || error || !products.length" :loading="loading" :error="error"
            :empty="keyword ? '没有找到匹配的商品' : '这个分类暂时没有商品'" @retry="loadProducts" />
          <div v-else class="menu-grid">
            <ProductCard v-for="product in products" :key="`${product.type}:${product.id}`" :product="product" :merchant-id="shop.merchant.id"
              :busy="shop.cartWriting || shop.cartLoading || !!shop.cartError" @add="add" />
          </div>
          <el-alert v-if="categories.error.value" :title="categories.error.value" type="warning" :closable="false" />
        </div>
        <MiniCart />
      </div>
    </section>
  </div>
</template>
