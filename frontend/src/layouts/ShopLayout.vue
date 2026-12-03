<script setup lang="ts">
import { ShoppingBag, User } from '@element-plus/icons-vue'
import BrandMark from '../components/BrandMark.vue'
import { useSessionStore } from '../stores/session'
import { useShopStore } from '../stores/shop'

const auth = useSessionStore()
const shop = useShopStore()
void shop.loadMerchants()
</script>

<template>
  <a class="skip-link" href="#shop-content">跳至内容</a>
  <div class="shop-layout">
    <header class="shop-header">
      <div class="shell shop-header-inner">
        <BrandMark />
        <nav class="shop-nav" aria-label="点餐导航">
          <RouterLink :to="{ name: 'menu' }" exact-active-class="active">发现美食</RouterLink>
          <RouterLink :to="{ name: 'coupons' }" active-class="active">领优惠券</RouterLink>
          <RouterLink :to="{ name: 'orders' }" active-class="active">我的订单</RouterLink>
        </nav>
        <div class="shop-account">
          <RouterLink :to="{ name: 'cart' }" class="cart-link" aria-label="购物车" title="购物车">
            <el-icon><ShoppingBag /></el-icon>
            <span v-if="shop.cartCount" class="cart-badge">{{ shop.cartCount }}</span>
          </RouterLink>
          <RouterLink v-if="auth.user" class="account-link" :to="{ name: 'profile' }">
            <el-icon><User /></el-icon><span>{{ auth.user.displayName }}</span>
          </RouterLink>
          <RouterLink v-else class="button button-small button-green" :to="{ name: 'login' }">登录</RouterLink>
        </div>
      </div>
    </header>
    <main id="shop-content" class="shop-content" tabindex="-1"><RouterView /></main>
    <footer class="shop-footer">
      <div class="shell footer-inner">
        <span>校园美食汇 <small>CampusFood</small></span>
        <RouterLink :to="auth.staff ? { name: 'admin-overview' } : { name: 'login', query: { portal: 'admin' } }">商家工作台</RouterLink>
      </div>
    </footer>
  </div>
</template>
