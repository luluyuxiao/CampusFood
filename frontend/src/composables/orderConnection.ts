import { onScopeDispose, watch } from 'vue'
import { ElNotification } from 'element-plus'
import { request } from '../http'
import { orderLabels } from '../format'
import type { Order, OrderEvent } from '../models'
import { useRealtimeStore } from '../stores/realtime'
import { useSessionStore } from '../stores/session'
import { usePendingOrders } from './pendingOrders'

const messageTypes = new Set(['NEW_ORDER', 'ORDER_UPDATED', 'ORDER_URGED'])

export function useOrderConnection() {
  const auth = useSessionStore()
  const realtime = useRealtimeStore()
  let socket: WebSocket | undefined
  let retry: number | undefined
  let heartbeat: number | undefined
  let handshake: AbortController | undefined
  let attempts = 0
  let generation = 0
  let lastPong = 0
  const seen = new Set<string>()
  const checking = new Map<number, AbortController>()
  const { notifyNewOrder } = usePendingOrders(id => checking.get(id)?.abort())

  function stop() {
    generation++
    window.clearTimeout(retry)
    window.clearInterval(heartbeat)
    retry = undefined
    handshake?.abort()
    handshake = undefined
    socket?.close()
    socket = undefined
    for (const controller of checking.values()) controller.abort()
    checking.clear()
    realtime.connected = false
  }

  function schedule() {
    if (!auth.token || retry !== undefined || !navigator.onLine) return
    const delay = Math.min(1000 * 2 ** Math.min(attempts++, 5), 30_000)
    retry = window.setTimeout(() => {
      retry = undefined
      void connect()
    }, delay + Math.random() * 300)
  }

  function receive(raw: unknown) {
    if (raw === 'pong') {
      lastPong = Date.now()
      return
    }
    if (typeof raw !== 'string') return
    let event: OrderEvent
    try { event = JSON.parse(raw) as OrderEvent } catch { return }
    if (!event || !messageTypes.has(event.type) || !Number.isSafeInteger(event.orderId) || !event.eventId) return
    if (seen.has(event.eventId)) return
    seen.add(event.eventId)
    if (seen.size > 100) {
      const first = seen.values().next()
      if (!first.done) seen.delete(first.value)
    }
    realtime.receive(event)
    if (event.type === 'ORDER_UPDATED' && auth.staff) return
    void notify(event)
  }

  async function notify(event: OrderEvent) {
    // 按最新订单状态决定是否弹窗，避免退款后又提示付款成功、商家接单后又催接单。
    checking.get(event.orderId)?.abort()
    const controller = new AbortController()
    checking.set(event.orderId, controller)
    let order: Order
    try {
      order = await request<Order>(`${auth.staff ? '/admin' : ''}/orders/${event.orderId}`, { signal: controller.signal })
    } catch {
      // 查询失败时保留原有列表、详情的定期补拉，不显示未经校验的消息。
      return
    } finally {
      if (checking.get(event.orderId) === controller) checking.delete(event.orderId)
    }
    if (controller.signal.aborted || event.status !== order.status) return
    if (event.type === 'NEW_ORDER' && auth.staff && order.status === 'PAID') {
      notifyNewOrder(order.id)
    } else if (event.type === 'NEW_ORDER' && !auth.staff && order.status === 'PAID' && realtime.firstPaymentNotice(order.id)) {
      ElNotification({ title: '支付成功', message: `订单 #${order.id} 已付款，等待商家接单。`, type: 'success' })
    } else if (event.type === 'ORDER_URGED' && auth.staff) {
      ElNotification({ title: '用户催单', message: `请查看订单 #${event.orderId} 的制作进度。`, type: 'warning' })
    } else if (event.type === 'ORDER_UPDATED' && !auth.staff && event.status) {
      ElNotification({ title: '订单状态更新', message: `订单 #${event.orderId} · ${orderLabels[event.status]}`, type: 'info' })
    }
  }

  async function connect() {
    if (!auth.token || handshake || socket || !navigator.onLine) return
    const current = generation
    const controller = new AbortController()
    handshake = controller
    try {
      const { ticket } = await request<{ ticket: string }>('/auth/ws-ticket', { method: 'POST', signal: controller.signal })
      if (current !== generation) return
      const url = new URL('/ws/orders', window.location.href)
      url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
      url.searchParams.set('ticket', ticket)
      const connection = new WebSocket(url)
      socket = connection
      connection.onopen = () => {
        if (connection !== socket) return
        attempts = 0
        lastPong = Date.now()
        realtime.reconnect()
        heartbeat = window.setInterval(() => {
          if (connection.readyState !== WebSocket.OPEN) return
          if (Date.now() - lastPong > 45_000) connection.close()
          else connection.send('ping')
        }, 20_000)
      }
      connection.onmessage = ({ data }) => { if (connection === socket) receive(data) }
      connection.onclose = () => {
        if (connection !== socket) return
        socket = undefined
        realtime.connected = false
        window.clearInterval(heartbeat)
        schedule()
      }
    } catch {
      if (current === generation) schedule()
    } finally {
      if (handshake === controller) handshake = undefined
    }
  }

  function networkReturned() {
    window.clearTimeout(retry)
    retry = undefined
    void connect()
  }

  function becameVisible() {
    if (document.visibilityState !== 'visible') return
    ++realtime.revision
    if (socket?.readyState === WebSocket.OPEN && Date.now() - lastPong > 45_000) socket.close()
    else networkReturned()
  }

  watch([() => auth.token, () => auth.user?.merchantId, () => auth.user?.id], () => {
    stop()
    seen.clear()
    realtime.resetNotices()
    attempts = 0
    void connect()
  }, { immediate: true })
  window.addEventListener('online', networkReturned)
  window.addEventListener('offline', stop)
  document.addEventListener('visibilitychange', becameVisible)
  // Redis 通知可以丢失。前台页面定期重新读取订单，即使连接一直正常。
  const reconcile = window.setInterval(() => {
    if (auth.token && navigator.onLine && document.visibilityState === 'visible') ++realtime.revision
  }, 45_000 + Math.random() * 15_000)
  onScopeDispose(() => {
    stop()
    window.clearInterval(reconcile)
    window.removeEventListener('online', networkReturned)
    window.removeEventListener('offline', stop)
    document.removeEventListener('visibilitychange', becameVisible)
  })
}
