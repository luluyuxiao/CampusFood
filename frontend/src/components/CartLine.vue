<script setup lang="ts">
import { Delete, Minus, Plus } from '@element-plus/icons-vue'
import type { CartItem } from '../models'
import { money } from '../format'
import FoodPhoto from './FoodPhoto.vue'

defineProps<{ item: CartItem; disabled?: boolean; full?: boolean }>()
defineEmits<{ quantity: [item: CartItem, value: number] }>()
</script>

<template>
  <li class="cart-line" :class="{ 'cart-line-full': full }">
    <FoodPhoto :src="item.imageUrl" />
    <div class="cart-line-copy">
      <strong>{{ item.name }}</strong>
      <span v-if="item.available" class="muted">¥{{ money(item.price) }}</span>
      <span v-else class="cart-invalid">已下架</span>
      <span v-if="item.available && item.quantity > item.stock" class="cart-invalid">库存仅剩 {{ item.stock }} 份</span>
    </div>
    <div class="stepper" :aria-label="`${item.name}数量`">
      <button type="button" :aria-label="`减少${item.name}数量`" :disabled="disabled" @click="$emit('quantity', item, item.quantity - 1)"><el-icon><Minus /></el-icon></button>
      <span>{{ item.quantity }}</span>
      <button type="button" :aria-label="`增加${item.name}数量`" :disabled="disabled || !item.available || item.quantity >= item.stock || item.quantity >= 99"
        @click="$emit('quantity', item, item.quantity + 1)"><el-icon><Plus /></el-icon></button>
    </div>
    <span v-if="full" class="price line-total"><small>¥</small>{{ money(item.lineTotal) }}</span>
    <button v-if="full || !item.available || item.quantity > item.stock" class="icon-button remove-line" type="button" :aria-label="`移除${item.name}`"
      :disabled="disabled" @click="$emit('quantity', item, 0)"><el-icon><Delete /></el-icon></button>
  </li>
</template>
