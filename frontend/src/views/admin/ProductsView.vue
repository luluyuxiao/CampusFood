<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { Plus, Search } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import FoodPhoto from '../../components/FoodPhoto.vue'
import ResourceState from '../../components/ResourceState.vue'
import StockMovements from '../../components/StockMovements.vue'
import { useActions, useResource } from '../../composables/requests'
import { money, productLabels } from '../../format'
import { request } from '../../http'
import type { Category, Product, ProductType } from '../../models'
import { useSessionStore } from '../../stores/session'

const auth = useSessionStore()
const canEdit = computed(() => auth.user?.role === 'ADMIN')
const { data, loading, error, load } = useResource<Product[]>([])
const categories = useResource<Category[]>([])
const dishes = useResource<Product[]>([])
const { pending, run } = useActions()
const type = ref<ProductType | ''>('')
const categoryId = ref<number>()
const keyword = ref('')
const editor = ref(false)
const id = ref<number>()
const stockItem = ref<Product>()
const stockEditor = ref(false)
const historyProduct = ref<Product>()
const historyOpen = ref(false)
const delta = ref(0)

interface FormItem { key: number; dishId?: number; quantity: number }
let nextKey = 0
const form = reactive({ type: 'DISH' as ProductType, categoryId: undefined as number | undefined, name: '', description: '', imageUrl: '', price: 0, stock: 0, available: true, items: [] as FormItem[] })
const valid = computed(() => !!form.name.trim() && !!form.categoryId && form.price > 0 && (id.value || Number.isInteger(form.stock)) &&
  (form.type === 'DISH' || (form.items.length > 0 && form.items.every(item => item.dishId && item.quantity > 0) && new Set(form.items.map(item => item.dishId)).size === form.items.length)))

function loadCategories() { void categories.load(signal => request<Category[]>('/admin/categories', { signal })) }
function loadDishes() { void dishes.load(signal => request<Product[]>('/admin/products', { params: { type: 'DISH' }, signal })) }
function refresh() {
  return load(signal => request<Product[]>('/admin/products', { params: { type: type.value || undefined, categoryId: categoryId.value, keyword: keyword.value.trim() || undefined }, signal }))
}
watch([type, categoryId], refresh, { immediate: true })
loadCategories()

function edit(product?: Product) {
  id.value = product?.id
  Object.assign(form, {
    type: product?.type ?? (type.value || 'DISH'), categoryId: product?.categoryId ?? categoryId.value ?? categories.data.value[0]?.id,
    name: product?.name ?? '', description: product?.description ?? '', imageUrl: product?.imageUrl ?? '', price: product?.price ?? 0,
    stock: product?.stock ?? 0, available: product?.available ?? true,
    items: (product?.items || []).map(item => ({ key: nextKey++, dishId: item.dishId, quantity: item.quantity })),
  })
  editor.value = true
  if (form.type === 'SETMEAL') loadDishes()
}

watch(() => form.type, value => { if (value === 'SETMEAL' && editor.value) loadDishes() })

function save() {
  if (!valid.value) return
  void run('save', async () => {
    const { type, categoryId, name, description, imageUrl, price, stock, available, items } = form
    await request<Product>(id.value ? `/admin/products/${type}/${id.value}` : '/admin/products', {
      method: id.value ? 'PUT' : 'POST',
      data: { type, categoryId, name: name.trim(), description: description.trim(), imageUrl: imageUrl.trim(), price, available,
        ...(id.value ? {} : { stock }), items: type === 'SETMEAL' ? items.map(({ dishId, quantity }) => ({ dishId, quantity })) : [] },
    })
    editor.value = false
    ElMessage.success('商品已保存')
    await refresh()
  })
}

function toggle(product: Product) {
  void run(`${product.type}:${product.id}`, async () => {
    await request<Product>(`/admin/products/${product.type}/${product.id}/availability`, { method: 'PATCH', data: { available: !product.available } })
    ElMessage.success(product.available ? '商品已下架' : '商品已上架')
    await refresh()
  })
}

function openInventory(product: Product) {
  stockItem.value = product
  delta.value = 0
  stockEditor.value = true
}

function openHistory(product: Product) {
  historyProduct.value = product
  historyOpen.value = true
}

function adjustInventory() {
  const item = stockItem.value
  if (!item || !delta.value) return
  void run('stock', async () => {
    await request<Product>(`/admin/products/${item.type}/${item.id}/stock`, { method: 'PATCH', data: { delta: delta.value } })
    stockEditor.value = false
    ElMessage.success('库存已调整')
    await refresh()
  })
}
</script>

<template>
  <section class="admin-page">
    <div class="page-title"><div><h1>菜品与套餐</h1><p class="muted">编辑菜单、调整可售库存和上下架状态。</p></div>
      <button v-if="canEdit" type="button" class="button button-green" @click="edit()"><el-icon><Plus /></el-icon> 新建商品</button>
    </div>
    <form class="table-filters" @submit.prevent="refresh">
      <el-select v-model="type" class="compact-select" placeholder="全部类型" aria-label="商品类型"><el-option label="全部类型" value="" /><el-option label="菜品" value="DISH" /><el-option label="套餐" value="SETMEAL" /></el-select>
      <el-select v-model="categoryId" class="compact-select" clearable placeholder="全部分类" aria-label="商品分类">
        <el-option v-for="category in categories.data.value" :key="category.id" :label="category.name" :value="category.id" />
      </el-select>
      <el-input v-model="keyword" :prefix-icon="Search" maxlength="60" clearable placeholder="输入商品名称" aria-label="商品名称" @clear="refresh" />
      <el-button native-type="submit" :loading="loading">查询</el-button>
    </form>
    <el-alert v-if="categories.error.value" :title="categories.error.value" type="warning" :closable="false" />
    <ResourceState v-if="loading || error || !data.length" :loading="loading" :error="error" empty="未找到符合条件的商品" @retry="refresh" />
    <div v-else class="panel table-panel"><el-table :data="data" :row-key="(row: Product) => `${row.type}:${row.id}`">
      <el-table-column label="商品" min-width="210"><template #default="{ row }"><div class="product-cell"><FoodPhoto :src="row.imageUrl" /><div><strong>{{ row.name }}</strong><span class="muted">{{ productLabels[row.type as ProductType] }}</span></div></div></template></el-table-column>
      <el-table-column label="价格" min-width="90"><template #default="{ row }">¥{{ money(row.price) }}</template></el-table-column>
      <el-table-column prop="stock" label="可售库存" min-width="90" />
      <el-table-column label="状态" min-width="88"><template #default="{ row }"><el-tag :type="row.available ? 'success' : 'info'">{{ row.available ? '已上架' : '已下架' }}</el-tag></template></el-table-column>
      <el-table-column label="操作" :min-width="canEdit ? 260 : 100"><template #default="{ row }">
        <el-button link type="primary" @click="openHistory(row)">库存明细</el-button>
        <template v-if="canEdit">
          <el-button link type="primary" @click="edit(row)">编辑</el-button>
          <el-button link type="primary" @click="openInventory(row)">调整库存</el-button>
          <el-button link :type="row.available ? 'danger' : 'success'" :loading="pending.has(`${row.type}:${row.id}`)" @click="toggle(row)">{{ row.available ? '下架' : '上架' }}</el-button>
        </template>
      </template></el-table-column>
    </el-table></div>
    <el-dialog v-model="historyOpen" :title="`库存明细 · ${historyProduct?.name || ''}`" width="min(94vw, 960px)" destroy-on-close>
      <StockMovements v-if="historyProduct" :key="`${historyProduct.type}:${historyProduct.id}`" :product="historyProduct" />
    </el-dialog>
    <el-dialog v-model="editor" :title="id ? '编辑商品' : '新建商品'" width="min(92vw, 600px)" :close-on-click-modal="false">
      <form class="field-stack" @submit.prevent="save">
        <div class="form-columns"><div class="field-stack"><label for="product-type">类型</label><el-select id="product-type" v-model="form.type" :disabled="!!id"><el-option label="菜品" value="DISH" /><el-option label="套餐" value="SETMEAL" /></el-select></div>
          <div class="field-stack"><label for="product-category">分类</label><el-select id="product-category" v-model="form.categoryId" :loading="categories.loading.value" placeholder="选择分类"><el-option v-for="category in categories.data.value" :key="category.id" :label="category.name" :value="category.id" /></el-select></div></div>
        <p v-if="!categories.data.value.length" class="inline-error">请先添加分类。<RouterLink :to="{ name: 'admin-categories' }" class="text-action">管理分类</RouterLink></p>
        <label for="product-name">名称</label><el-input id="product-name" v-model="form.name" maxlength="80" required />
        <label for="product-description">描述</label><el-input id="product-description" v-model="form.description" type="textarea" :rows="2" maxlength="400" />
        <label for="product-image">图片地址</label><el-input id="product-image" v-model="form.imageUrl" maxlength="512" placeholder="/food/chicken.jpg 或 HTTPS 图片地址" />
        <div class="form-columns"><div class="field-stack"><label for="product-price">价格（元）</label><el-input-number id="product-price" v-model="form.price" :min="0" :max="9999999" :step="0.01" :precision="2" /></div>
          <div v-if="!id" class="field-stack"><label for="product-stock">初始可售库存</label><el-input-number id="product-stock" v-model="form.stock" :min="0" :max="1000000" :precision="0" /></div></div>
        <div class="toggle-field"><label for="product-active">立即上架</label><el-switch id="product-active" v-model="form.available" /></div>
        <fieldset v-if="form.type === 'SETMEAL'" class="form-fieldset"><legend>套餐餐品</legend>
          <div v-for="(item, index) in form.items" :key="item.key" class="meal-form-row">
            <el-select v-model="item.dishId" filterable :loading="dishes.loading.value" placeholder="选择菜品" :aria-label="`第 ${index + 1} 项菜品`"><el-option v-for="dish in dishes.data.value" :key="dish.id" :label="dish.name" :value="dish.id" /></el-select>
            <el-input-number v-model="item.quantity" :min="1" :max="99" :precision="0" :aria-label="`第 ${index + 1} 项数量`" />
            <el-button type="danger" link @click="form.items.splice(index, 1)">移除</el-button>
          </div>
          <el-alert v-if="dishes.error.value" :title="dishes.error.value" type="warning" :closable="false" />
          <el-button :icon="Plus" :disabled="form.items.length >= 30" @click="form.items.push({ key: nextKey++, quantity: 1 })">添加菜品</el-button>
        </fieldset>
        <div class="actions-row"><el-button @click="editor = false">取消</el-button><el-button type="primary" native-type="submit" :loading="pending.has('save')" :disabled="!valid">保存商品</el-button></div>
      </form>
    </el-dialog>
    <el-dialog v-model="stockEditor" title="调整可售库存" width="min(92vw, 460px)" :close-on-click-modal="false">
      <form v-if="stockItem" class="field-stack" @submit.prevent="adjustInventory">
        <p>{{ stockItem.name }} · 当前可售 <strong>{{ stockItem.stock }}</strong> 份</p><label for="stock-delta">变动数量（正数补货，负数扣减）</label>
        <el-input-number id="stock-delta" v-model="delta" :min="-stockItem.stock" :max="1000000" :precision="0" />
        <div class="actions-row"><el-button @click="stockEditor = false">取消</el-button><el-button type="primary" :loading="pending.has('stock')" :disabled="!delta" native-type="submit">确认调整</el-button></div>
      </form>
    </el-dialog>
  </section>
</template>
