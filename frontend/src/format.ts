import type { CouponStatus, OrderStatus, ProductType } from './models'

export const orderLabels: Record<OrderStatus, string> = {
  PENDING_PAYMENT: '待支付',
  PAID: '待接单',
  PREPARING: '制作中',
  READY: '待取餐',
  COMPLETED: '已完成',
  CANCELLED: '已取消',
}

export const orderTones: Record<OrderStatus, 'warning' | 'primary' | 'success' | 'info' | 'danger'> = {
  PENDING_PAYMENT: 'warning',
  PAID: 'primary',
  PREPARING: 'warning',
  READY: 'success',
  COMPLETED: 'success',
  CANCELLED: 'info',
}

export const couponLabels: Record<CouponStatus, string> = {
  AVAILABLE: '可使用',
  LOCKED: '订单占用中',
  USED: '已使用',
  EXPIRED: '已过期',
}

export const productLabels: Record<ProductType, string> = { DISH: '菜品', SETMEAL: '套餐' }
export const money = (value: number) => Number(value).toFixed(2)
export const cents = (value: number) => Math.round(Number(value) * 100)

const dateFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai',
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
})

export function dateTime(value?: string | null) {
  const date = new Date(value ?? '')
  return Number.isNaN(date.getTime()) ? '—' : dateFormatter.format(date)
}

export function remaining(until: string, now: number) {
  return Math.max(0, Math.ceil((Date.parse(until) - now) / 1000))
}

export function countdown(seconds: number) {
  const days = Math.floor(seconds / 86400)
  const hours = Math.floor(seconds / 3600) % 24
  const minutes = Math.floor(seconds / 60) % 60
  const parts = [hours, minutes, seconds % 60].map(value => String(value).padStart(2, '0'))
  return days > 0 ? `${days} 天 ${parts.join(':')}` : parts.join(':')
}

export function safeRedirect(value: unknown, fallback: string) {
  return typeof value === 'string' && /^\/(?![\\/])/.test(value) ? value : fallback
}
