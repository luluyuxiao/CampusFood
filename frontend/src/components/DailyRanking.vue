<script setup lang="ts">
import { ref, watch } from 'vue'
import { ArrowLeft, ArrowRight, Plus, Trophy } from '@element-plus/icons-vue'
import { usePaymentSummary } from '../composables/paymentSummary'
import { money } from '../format'
import type { Product, RankedProduct } from '../models'
import FoodPhoto from './FoodPhoto.vue'

const props = defineProps<{ merchantId: number; busy: boolean }>()
defineEmits<{ add: [product: Product] }>()
const list = ref<HTMLOListElement>()
const previous = ref(false)
const next = ref(false)
const { data, error, refresh } = usePaymentSummary<RankedProduct[]>(`/catalog/${props.merchantId}/ranking/today`, true)

function updateArrows() {
  const element = list.value
  previous.value = !!element && element.scrollLeft > 1
  next.value = !!element && element.scrollWidth - element.clientWidth - element.scrollLeft > 1
}

watch([list, data], ([element], _, onCleanup) => {
  if (!element) return
  const observer = new ResizeObserver(updateArrows)
  observer.observe(element)
  onCleanup(() => observer.disconnect())
}, { flush: 'post' })

function scroll(direction: number) {
  if (list.value) list.value.scrollBy({ left: direction * list.value.clientWidth * 0.9 })
}
</script>

<template>
  <section v-if="data?.length && !error" class="hot-section" aria-labelledby="ranking-title">
    <div class="panel-heading">
      <h2 id="ranking-title"><el-icon><Trophy /></el-icon> 今日热销榜</h2>
      <div class="actions-row">
        <span class="muted">按本店今日销量排名</span>
        <template v-if="previous || next">
          <button class="icon-button" type="button" :disabled="!previous" aria-label="上一组热销商品" @click="scroll(-1)"><el-icon><ArrowLeft /></el-icon></button>
          <button class="icon-button" type="button" :disabled="!next" aria-label="下一组热销商品" @click="scroll(1)"><el-icon><ArrowRight /></el-icon></button>
        </template>
      </div>
    </div>
    <ol ref="list" class="hot-list" @scroll="updateArrows">
      <li v-for="({ product, quantity }, index) in data" :key="`${product.type}:${product.id}`" class="panel">
        <RouterLink :to="{ name: 'product', params: { merchantId, type: product.type, productId: product.id } }">
          <FoodPhoto :src="product.imageUrl" />
          <span class="rank">{{ index + 1 }}</span>
          <strong :title="product.name">{{ product.name }}</strong>
          <small>{{ product.type === 'SETMEAL' ? '套餐 · ' : '' }}今日售出 {{ quantity }} 份</small>
          <span class="price"><small>¥</small>{{ money(product.price) }}</span>
        </RouterLink>
        <button class="add-button" type="button" :aria-label="`将热销商品${product.name}加入购物车`"
          :disabled="busy || !product.available || product.stock <= 0" @click="$emit('add', product)">
          <small v-if="product.stock <= 0">售罄</small>
          <el-icon v-else><Plus /></el-icon>
        </button>
      </li>
    </ol>
  </section>
  <p v-else-if="error" class="hot-section muted">今日热销榜暂时无法加载 <button class="text-action" type="button" @click="refresh()">重试</button></p>
</template>
