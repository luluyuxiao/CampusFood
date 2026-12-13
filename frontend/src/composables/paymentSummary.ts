import { watch } from 'vue'
import { request } from '../http'
import { useRealtimeStore } from '../stores/realtime'
import { useResource } from './requests'

export function usePaymentSummary<T>(url: string, anonymous = false) {
  const realtime = useRealtimeStore()
  const state = useResource<T | null>(null)
  const refresh = (quiet = false) => state.load(signal => request<T>(url, { signal, anonymous }), quiet)
  watch(() => realtime.revision, (_, previous) => { void refresh(previous !== undefined) }, { immediate: true })

  // 通知组可能先于积分、销售组完成。合并连续事件，稍后再读一次，断线补查仍由 revision 触发。
  watch(() => realtime.lastEvent, (event, _, onCleanup) => {
    if (event?.type !== 'NEW_ORDER' && event?.status !== 'CANCELLED') return
    const timer = window.setTimeout(() => { void refresh(true) }, 1500)
    onCleanup(() => window.clearTimeout(timer))
  }, { immediate: true })
  return { ...state, refresh }
}
