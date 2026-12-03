import { createRouter, createWebHistory } from 'vue-router'
import { useSessionStore } from './stores/session'

declare module 'vue-router' {
  interface RouteMeta { label?: string; access?: 'signed' | 'user' | 'staff' | 'admin' }
}

export const router = createRouter({
  history: createWebHistory(),
  scrollBehavior: (_to, _from, saved) => saved || { top: 0 },
  routes: [
    { path: '/login', name: 'login', component: () => import('./views/LoginView.vue'), meta: { label: '登录' } },
    {
      path: '/', component: () => import('./layouts/ShopLayout.vue'), children: [
        { path: '', name: 'menu', component: () => import('./views/shop/MenuView.vue') },
        { path: 'menu/:merchantId/:type/:productId', name: 'product', component: () => import('./views/shop/ProductView.vue'), meta: { label: '商品详情' } },
        { path: 'cart', name: 'cart', component: () => import('./views/shop/CartView.vue'), meta: { label: '购物车', access: 'user' } },
        { path: 'coupons', name: 'coupons', component: () => import('./views/shop/CouponView.vue'), meta: { label: '优惠券' } },
        { path: 'orders', name: 'orders', component: () => import('./views/OrdersView.vue'), meta: { label: '我的订单', access: 'user' } },
        { path: 'orders/:id', name: 'order', component: () => import('./views/OrderView.vue'), meta: { label: '订单详情', access: 'user' } },
        { path: 'profile', name: 'profile', component: () => import('./views/ProfileView.vue'), meta: { label: '个人信息', access: 'signed' } },
      ],
    },
    {
      path: '/admin', component: () => import('./layouts/AdminLayout.vue'), meta: { access: 'staff' }, children: [
        { path: '', name: 'admin-overview', component: () => import('./views/admin/OverviewView.vue'), meta: { label: '经营概览' } },
        { path: 'orders', name: 'admin-orders', component: () => import('./views/OrdersView.vue'), meta: { label: '订单管理' } },
        { path: 'orders/:id', name: 'admin-order', component: () => import('./views/OrderView.vue'), meta: { label: '订单详情' } },
        { path: 'products', name: 'admin-products', component: () => import('./views/admin/ProductsView.vue'), meta: { label: '菜品与套餐' } },
        { path: 'categories', name: 'admin-categories', component: () => import('./views/admin/CategoriesView.vue'), meta: { label: '菜品分类' } },
        { path: 'coupons', name: 'admin-coupons', component: () => import('./views/admin/ActivitiesView.vue'), meta: { label: '优惠券活动' } },
        { path: 'reviews', name: 'admin-reviews', component: () => import('./views/admin/ReviewsView.vue'), meta: { label: '评价管理' } },
        { path: 'employees', name: 'admin-employees', component: () => import('./views/admin/EmployeesView.vue'), meta: { label: '员工管理', access: 'admin' } },
        { path: 'messages', name: 'admin-messages', component: () => import('./views/admin/MessagesView.vue'), meta: { label: '消息补偿', access: 'admin' } },
        { path: 'profile', name: 'admin-profile', component: () => import('./views/ProfileView.vue'), meta: { label: '个人信息' } },
      ],
    },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})

router.beforeEach(async to => {
  if (!to.meta.access) return true
  const auth = useSessionStore()
  const admin = to.meta.access === 'staff' || to.meta.access === 'admin'
  if (!await auth.verify()) {
    return { name: 'login', query: { redirect: to.fullPath, ...(admin && { portal: 'admin' }) } }
  }
  if (admin && !auth.staff) return { name: 'login', query: { portal: 'admin', redirect: to.fullPath } }
  if (to.meta.access === 'admin' && auth.user?.role !== 'ADMIN') return { name: 'admin-overview' }
  if (to.meta.access === 'user' && auth.staff) return { name: 'login', query: { redirect: to.fullPath } }
  return true
})

router.afterEach(to => {
  document.title = to.meta.label ? `${to.meta.label} · 校园美食汇` : '校园美食汇 · CampusFood'
})
