<script setup lang="ts">
import { ArrowRight, ShoppingBag } from '@element-plus/icons-vue'
import type { CartItem } from '../models'
import { money } from '../format'
import { useActions } from '../composables/requests'
import { useShopStore } from '../stores/shop'
import CartLine from './CartLine.vue'
import ResourceState from './ResourceState.vue'

const shop = useShopStore()
const { run } = useActions()

function quantity(item: CartItem, value: number) {
  void run('cart', () => shop.updateCart(item.type, item.productId, value))
}
</script>

<template>
  <aside class="mini-cart panel" aria-label="购物车预览">
    <div class="mini-cart-header">
      <span class="section-icon"><el-icon><ShoppingBag /></el-icon></span>
      <h2>购物车</h2>
      <span v-if="shop.cartCount" class="item-count">{{ shop.cartCount }} 件</span>
    </div>
    <ResourceState v-if="shop.cartLoading || shop.cartError || !shop.cart?.items.length" :loading="shop.cartLoading" :error="shop.cartError"
      empty="购物车是空的" description="从菜单加入喜欢的菜品" @retry="shop.refreshCart" />
    <ul v-else class="cart-lines mini-cart-lines">
      <CartLine v-for="item in shop.cart.items" :key="`${item.type}:${item.productId}`" :item="item" :disabled="shop.cartWriting" @quantity="quantity" />
    </ul>
    <div class="mini-cart-footer">
      <div class="cart-subtotal"><span>小计</span><strong class="price"><small>¥</small>{{ money(shop.cart?.total ?? 0) }}</strong></div>
      <RouterLink v-if="shop.cartCount" class="button button-green" :to="{ name: 'cart' }">去结算 <el-icon><ArrowRight /></el-icon></RouterLink>
      <button v-else class="button button-green" type="button" disabled>去结算 <el-icon><ArrowRight /></el-icon></button>
    </div>
  </aside>
</template>
