import { ref, shallowRef } from 'vue'
import { defineStore } from 'pinia'
import type { OrderEvent } from '../models'

export const useRealtimeStore = defineStore('realtime', () => {
  const connected = ref(false)
  const revision = ref(0)
  const lastEvent = shallowRef<OrderEvent>()

  function reconnect() {
    connected.value = true
    revision.value++
  }

  function receive(event: OrderEvent) {
    lastEvent.value = event
    revision.value++
  }

  return { connected, revision, lastEvent, reconnect, receive }
})
