import { computed, ref, watch } from 'vue'
import { defineStore } from 'pinia'
import { errorMessage, request } from '../http'
import type { Cart, Merchant, ProductType } from '../models'
import { useSessionStore } from './session'

function lastMerchant() {
  try { return Number(localStorage.getItem('campusfood.merchant')) || null } catch { return null }
}

export const useShopStore = defineStore('shop', () => {
  const auth = useSessionStore()
  const merchants = ref<Merchant[]>([])
  const merchantId = ref(lastMerchant())
  const merchant = computed(() => merchants.value.find(entry => entry.id === merchantId.value))
  const merchantsLoading = ref(false)
  const merchantsError = ref('')
  let merchantsRequest: Promise<void> | undefined
  let merchantsLoaded = false
  const cart = ref<Cart | null>(null)
  const cartCount = computed(() => cart.value?.items.reduce((total, item) => total + item.quantity, 0) || 0)
  const cartLoading = ref(false)
  const cartError = ref('')
  const cartWriting = ref(false)
  let cartRevision = 0

  function selectMerchant(id: number) {
    merchantId.value = id
    try { localStorage.setItem('campusfood.merchant', String(id)) } catch { /* preferences are optional */ }
  }

  async function loadMerchants(reload = false) {
    if (merchantsLoaded && !reload) return
    if (merchantsRequest) return merchantsRequest
    merchantsLoading.value = true
    merchantsError.value = ''
    merchantsRequest = request<Merchant[]>('/catalog/merchants', { anonymous: true }).then(entries => {
      merchants.value = entries
      merchantsLoaded = true
      if (!merchant.value) {
        if (entries[0]) selectMerchant(entries[0].id)
        else merchantId.value = null
      }
    }).catch(error => {
      merchantsError.value = errorMessage(error)
    }).finally(() => {
      merchantsLoading.value = false
      merchantsRequest = undefined
    })
    return merchantsRequest
  }

  async function refreshCart() {
    const id = merchantId.value
    const revision = ++cartRevision
    cartError.value = ''
    if (!id || auth.user?.role !== 'USER') {
      cart.value = null
      cartLoading.value = false
      return
    }
    cartLoading.value = true
    try {
      const value = await request<Cart>('/cart', { params: { merchantId: id } })
      if (revision === cartRevision) cart.value = value
    } catch (error) {
      if (revision === cartRevision) cartError.value = errorMessage(error)
    } finally {
      if (revision === cartRevision) cartLoading.value = false
    }
  }

  async function updateCart(type: ProductType, productId: number, quantity: number) {
    const id = merchantId.value
    const token = auth.token
    if (!id || !token || cartWriting.value) return
    cartWriting.value = true
    // 同一页面串行写购物车，避免较早的完整购物车快照覆盖较新的数量。
    ++cartRevision
    cartLoading.value = false
    try {
      const value = await request<Cart>('/cart/items', {
        method: 'PUT', data: { merchantId: id, type, productId, quantity },
      })
      if (id === merchantId.value && token === auth.token) {
        ++cartRevision
        cartLoading.value = false
        cartError.value = ''
        cart.value = value
      }
    } finally {
      cartWriting.value = false
    }
  }

  async function emptyCart() {
    const id = merchantId.value
    if (!id || cartWriting.value) return
    cartWriting.value = true
    try {
      await request<null>('/cart', { method: 'DELETE', params: { merchantId: id } })
      await refreshCart()
    } finally {
      cartWriting.value = false
    }
  }

  watch([merchantId, () => auth.token], () => {
    cart.value = null
    void refreshCart()
  }, { immediate: true })

  return {
    merchants, merchantId, merchant, merchantsLoading, merchantsError, loadMerchants, selectMerchant,
    cart, cartCount, cartLoading, cartError, cartWriting, refreshCart, updateCart, emptyCart,
  }
})
