export type Role = 'USER' | 'STAFF' | 'ADMIN'
export type ProductType = 'DISH' | 'SETMEAL'
export type OrderStatus = 'PENDING_PAYMENT' | 'PAID' | 'PREPARING' | 'READY' | 'COMPLETED' | 'CANCELLED'
export type Transition = 'ACCEPT' | 'REJECT' | 'READY'
export type CouponStatus = 'AVAILABLE' | 'LOCKED' | 'USED' | 'EXPIRED'

export interface User {
  id: number
  username: string
  displayName: string
  role: Role
  merchantId: number | null
}

export interface Session {
  accessToken: string
  expiresAt: string
  user: User
}

export interface Employee extends Omit<User, 'merchantId' | 'role'> {
  role: 'STAFF' | 'ADMIN'
  enabled: boolean
}

export interface Merchant {
  id: number
  name: string
  description: string
  address: string
}

export interface Category {
  id: number
  name: string
  sort: number
}

export interface MealItem {
  dishId: number
  name: string
  quantity: number
}

export interface ReviewSummary {
  displayName: string
  rating: number
  comment: string
  createdAt: string
}

export interface Product {
  id: number
  type: ProductType
  categoryId: number
  name: string
  description: string
  imageUrl: string | null
  price: number
  stock: number
  available: boolean
  items: MealItem[]
  reviews?: ReviewSummary[]
}

export interface CartItem {
  type: ProductType
  productId: number
  name: string
  imageUrl: string | null
  price: number
  quantity: number
  stock: number
  available: boolean
  lineTotal: number
}

export interface StockMovement {
  id: number
  merchantId: number
  type: ProductType
  productId: number
  delta: number
  stockAfter: number
  reason: 'OPENING_BALANCE' | 'PRODUCT_CREATED' | 'ORDER_RESERVED' | 'USER_CANCELLED' | 'ORDER_EXPIRED' | 'MERCHANT_REJECTED' | 'MANUAL_ADJUSTMENT'
  orderId: number | null
  actorType: 'EMPLOYEE' | 'USER' | 'SYSTEM'
  actorId: number | null
  actorName: string | null
  createdAt: string
}

export interface Cart {
  merchantId: number
  items: CartItem[]
  total: number
}

export interface OrderItem {
  id: number
  type: ProductType
  productId: number
  name: string
  unitPrice: number
  quantity: number
  lineTotal: number
  reviewed: boolean
}

export interface Order {
  id: number
  merchantId: number
  merchantName: string
  status: OrderStatus
  subtotal: number
  discount: number
  total: number
  expireAt: string
  createdAt: string
  paidAt: string | null
  remark: string | null
  cancelReason: string | null
  lastUrgedAt: string | null
  details: OrderItem[]
  couponId: number | null
}

export interface Review extends ReviewSummary {
  id: number
  orderId: number
  orderDetailId: number
  productName: string
  visible: boolean
}

export interface Activity {
  id: number
  merchantId: number
  title: string
  totalStock: number
  stock: number
  amount: number
  threshold: number
  startAt: string
  endAt: string
  validUntil: string
}

export interface Coupon {
  id: number
  activityId: number
  title: string
  amount: number
  threshold: number
  status: CouponStatus
  validUntil: string
}

export interface Stats {
  revenue: number
  orderCount: number
  completedCount: number
  daily: Array<{ date: string; revenue: number; orderCount: number }>
  popular: Array<{ name: string; quantity: number }>
}

export interface Points {
  balance: number
  entries: Array<{ id: number; orderId: number; delta: number; reason: 'PAYMENT' | 'REFUND'; createdAt: string }>
}

export interface RankedProduct {
  product: Product
  quantity: number
}

export interface TodayStats {
  date: string
  revenue: number
  paidOrders: number
  popular: RankedProduct[]
}

export interface OutboxMessage {
  id: string
  businessId: number
  eventType: string
  consumerGroup: string | null
  status: string
  attempts: number
  nextAttemptAt: string | null
  createdAt: string
  lastError: string | null
}

export interface PendingSummary {
  pendingCount: number
  overdueCount: number
  oldestWaitingSeconds: number
  overdueOrderIds: number[]
  overdueAfterSeconds: number
  reminderIntervalSeconds: number
  pollIntervalSeconds: number
}

export interface OrderEvent {
  eventId: string
  type: 'NEW_ORDER' | 'ORDER_UPDATED' | 'ORDER_URGED'
  orderId: number
  status?: OrderStatus
}
