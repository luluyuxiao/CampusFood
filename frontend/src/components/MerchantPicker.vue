<script setup lang="ts">
import { Location } from '@element-plus/icons-vue'
import { useShopStore } from '../stores/shop'

const shop = useShopStore()
</script>

<template>
  <div v-if="shop.merchant" class="merchant-picker">
    <span class="merchant-marker"><el-icon><Location /></el-icon></span>
    <div>
      <el-select v-if="shop.merchants.length > 1" :model-value="shop.merchantId" aria-label="选择餐厅"
        @update:model-value="shop.selectMerchant">
        <el-option v-for="option in shop.merchants" :key="option.id" :label="option.name" :value="option.id" />
      </el-select>
      <strong v-else>{{ shop.merchant.name }}</strong>
      <span v-if="shop.merchant.address" class="merchant-address">{{ shop.merchant.address }}</span>
    </div>
  </div>
</template>
