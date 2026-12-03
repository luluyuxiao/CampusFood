<script setup lang="ts">
import { Plus } from '@element-plus/icons-vue'
import type { Product } from '../models'
import { money } from '../format'
import FoodPhoto from './FoodPhoto.vue'

defineProps<{ product: Product; merchantId: number; busy: boolean }>()
defineEmits<{ add: [product: Product] }>()
</script>

<template>
  <article class="menu-card">
    <RouterLink class="menu-card-photo" :to="{ name: 'product', params: { merchantId, type: product.type, productId: product.id } }" :aria-label="`查看${product.name}`">
      <FoodPhoto :src="product.imageUrl" />
      <span v-if="product.type === 'SETMEAL'" class="photo-tag">套餐</span>
      <span v-else-if="product.stock === 0" class="photo-tag">售罄</span>
    </RouterLink>
    <div class="menu-card-body">
      <h3><RouterLink :to="{ name: 'product', params: { merchantId, type: product.type, productId: product.id } }">{{ product.name }}</RouterLink></h3>
      <p v-if="product.description" class="menu-description">{{ product.description }}</p>
      <div class="menu-card-bottom">
        <span class="price"><small>¥</small>{{ money(product.price) }}</span>
        <button class="add-button" type="button" :aria-label="`将${product.name}加入购物车`" :disabled="busy || !product.available || product.stock <= 0" @click="$emit('add', product)">
          <el-icon><Plus /></el-icon>
        </button>
      </div>
    </div>
  </article>
</template>
