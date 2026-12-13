import { computed, onScopeDispose, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElNotification, type NotificationHandle } from 'element-plus'
import { request } from '../http'
import type { PendingSummary } from '../models'
import { useRealtimeStore } from '../stores/realtime'
import { useSessionStore } from '../stores/session'

export const pendingOrdersRoute = { name: 'admin-orders', query: { status: 'PAID' } }
const defaultPollMs = 10_000
const defaultCooldownMs = 60_000

// 与订单连接一起在 App 中创建一次。工作台内切换页面保留本标签页的冷却记录。
export function usePendingOrders(cancelCheck: (orderId: number) => void) {
  const auth = useSessionStore()
  const realtime = useRealtimeStore()
  const router = useRouter()
  const route = useRoute()
  const workspace = computed(() => route.meta.access === 'staff' || route.meta.access === 'admin')
  const reminded = new Map<number, number>()
  const newOrders = new Map<number, NotificationHandle>()
  let lastAggregate = 0
  let aggregate: NotificationHandle | undefined
  let timer: number | undefined
  let running: AbortController | undefined
  let dirty = false
  let scheduled = false
  let pollMs = defaultPollMs
  let cooldownMs = defaultCooldownMs

  function active() {
    return auth.staff && workspace.value && navigator.onLine && document.visibilityState === 'visible'
  }

  function openPending() {
    if (auth.staff) void router.push(pendingOrdersRoute)
  }

  function removeExpired(now: number) {
    for (const [id, time] of reminded) {
      if (now - time >= cooldownMs) reminded.delete(id)
    }
  }

  // 只接受经订单详情核实仍为 PAID 的实时事件。实时提醒和摘要共用订单级冷却时间。
  function notifyNewOrder(id: number) {
    const now = Date.now()
    if (!auth.staff || now - (reminded.get(id) ?? 0) < cooldownMs) return
    if (!active()) removeExpired(now)
    reminded.set(id, now)
    newOrders.set(id, ElNotification({
      title: '收到新订单', message: `订单 #${id} 已付款，请及时接单。`, type: 'success',
      onClick: openPending, onClose: () => newOrders.delete(id),
    }))
  }

  function apply(summary: PendingSummary) {
    realtime.pendingSummary = summary
    // 超出浏览器定时器范围时也避免退化为无间隔请求。
    pollMs = summary.pollIntervalSeconds > 0 ? Math.min(2_147_483_647, summary.pollIntervalSeconds * 1000) : defaultPollMs
    cooldownMs = summary.reminderIntervalSeconds > 0 ? summary.reminderIntervalSeconds * 1000 : defaultCooldownMs
    const now = Date.now()
    removeExpired(now)
    if (!summary.overdueCount) {
      lastAggregate = 0
      aggregate?.close()
      return
    }
    // ID 仅包含最早的 20 笔。总数以服务端为准，队列补位时仍遵守整组提醒冷却。
    if (now - lastAggregate < cooldownMs || !summary.overdueOrderIds.some(id => !reminded.has(id))) return
    lastAggregate = now
    for (const id of summary.overdueOrderIds) reminded.set(id, now)
    aggregate?.close()
    aggregate = ElNotification({
      title: '待接单超时', type: 'warning', onClick: openPending,
      message: `当前有 ${summary.pendingCount} 笔待接单订单，其中 ${summary.overdueCount} 笔已等待至少 ${summary.overdueAfterSeconds} 秒，请及时处理。`,
    })
  }

  // 轮询和事件共用一个定时器。连续事件只安排一次查询，在途时只记一次补查。
  function refresh() {
    if (!active() || scheduled) return
    if (running) {
      dirty = true
      return
    }
    window.clearTimeout(timer)
    scheduled = true
    timer = window.setTimeout(query, 150)
  }

  async function query() {
    scheduled = false
    if (!active()) return
    const controller = new AbortController()
    running = controller
    dirty = false
    try {
      const summary = await request<PendingSummary>('/admin/orders/pending-summary', { signal: controller.signal })
      if (!controller.signal.aborted && active() && !dirty) apply(summary)
    } catch {
      // 保留重试机会。无法确认时不展示过时的数量和超时提示。
      if (!controller.signal.aborted) {
        realtime.pendingSummary = undefined
        aggregate?.close()
      }
    } finally {
      if (running === controller) {
        running = undefined
        if (dirty) refresh()
        else if (active()) timer = window.setTimeout(query, pollMs)
      }
    }
  }

  function pause() {
    window.clearTimeout(timer)
    scheduled = false
    running?.abort()
    running = undefined
  }

  function reset() {
    pause()
    aggregate?.close()
    for (const notice of newOrders.values()) notice.close()
    newOrders.clear()
    reminded.clear()
    lastAggregate = 0
    pollMs = defaultPollMs
    cooldownMs = defaultCooldownMs
    realtime.pendingSummary = undefined
  }

  function resumeOrPause() {
    if (active()) refresh()
    else pause()
  }

  watch(() => realtime.pendingChange, change => {
    if (!auth.staff) return
    const id = change?.resolvedId
    if (id !== undefined) {
      // 接拒单 HTTP 回执也走这里，防止更早发出的支付详情查询随后弹出旧提醒。
      cancelCheck(id)
      reminded.delete(id)
      newOrders.get(id)?.close()
      if (realtime.pendingSummary?.overdueOrderIds.includes(id)) aggregate?.close()
    }
    refresh()
  }, { flush: 'sync' })

  watch([() => auth.token, () => auth.user?.merchantId, () => auth.user?.id, () => auth.staff], () => {
    reset()
    refresh()
  }, { immediate: true })
  watch(workspace, resumeOrPause)
  window.addEventListener('online', resumeOrPause)
  window.addEventListener('offline', pause)
  document.addEventListener('visibilitychange', resumeOrPause)
  onScopeDispose(() => {
    reset()
    window.removeEventListener('online', resumeOrPause)
    window.removeEventListener('offline', pause)
    document.removeEventListener('visibilitychange', resumeOrPause)
  })
  return { notifyNewOrder }
}
