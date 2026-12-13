import { ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import type { OrderEvent, PendingSummary } from '../models'

export const useRealtimeStore = defineStore('realtime', () => {
  const connected = ref(false)
  const revision = ref(0)
  const lastEvent = shallowRef<OrderEvent>()
  const pendingSummary = shallowRef<PendingSummary>()
  const pendingChange = shallowRef<{ resolvedId?: number }>()
  const paymentNotices = new Set<number>()

  // 支付响应与消息可能任意先到。两条渠道共用本标签页的订单级提示记录。
  function firstPaymentNotice(orderId: number) {
    if (paymentNotices.has(orderId)) return false
    paymentNotices.add(orderId)
    if (paymentNotices.size > 100) paymentNotices.delete(paymentNotices.values().next().value!)
    return true
  }

  function resetNotices() {
    paymentNotices.clear()
    lastEvent.value = undefined
    pendingChange.value = undefined
  }

  // 摘要有独立的轮询周期。只对连接恢复、订单变更和本地接拒单发出补查信号。
  function checkPending(resolvedId?: number) {
    pendingChange.value = { resolvedId }
  }

  function reconnect() {
    connected.value = true
    revision.value++
    checkPending()
  }

  function receive(event: OrderEvent) {
    lastEvent.value = event
    revision.value++
    if (event.type === 'NEW_ORDER' || event.type === 'ORDER_UPDATED') {
      checkPending(event.status && event.status !== 'PAID' ? event.orderId : undefined)
    }
  }

  return { connected, revision, lastEvent, reconnect, receive, firstPaymentNotice, resetNotices,
    pendingSummary, pendingChange, checkPending }
})
