import { ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import type { OrderEvent } from '../models'

export const useRealtimeStore = defineStore('realtime', () => {
  const connected = ref(false)
  const revision = ref(0)
  const lastEvent = shallowRef<OrderEvent>()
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
  }

  function reconnect() {
    connected.value = true
    revision.value++
  }

  function receive(event: OrderEvent) {
    lastEvent.value = event
    revision.value++
  }

  return { connected, revision, lastEvent, reconnect, receive, firstPaymentNotice, resetNotices }
})
