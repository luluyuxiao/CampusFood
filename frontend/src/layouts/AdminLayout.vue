<script setup lang="ts">
import { ArrowLeft, Bell, Box, DataAnalysis, Document, Food, Menu, Message, Tickets, User } from '@element-plus/icons-vue'
import { useRoute } from 'vue-router'
import BrandMark from '../components/BrandMark.vue'
import { useRealtimeStore } from '../stores/realtime'
import { useSessionStore } from '../stores/session'

const route = useRoute()
const auth = useSessionStore()
const realtime = useRealtimeStore()
const navigation = [
  { name: 'admin-overview', label: '经营概览', icon: DataAnalysis },
  { name: 'admin-orders', label: '订单管理', icon: Document },
  { name: 'admin-products', label: '菜品与套餐', icon: Food },
  { name: 'admin-categories', label: '菜品分类', icon: Menu },
  { name: 'admin-coupons', label: '优惠券活动', icon: Tickets },
  { name: 'admin-reviews', label: '评价管理', icon: Message },
  { name: 'admin-employees', label: '员工管理', icon: User, admin: true },
  { name: 'admin-messages', label: '消息补偿', icon: Box, admin: true },
]
</script>

<template>
  <a class="skip-link" href="#admin-content">跳至内容</a>
  <div class="admin-layout">
    <aside class="admin-sidebar">
      <BrandMark to="/admin" compact />
      <nav aria-label="商家工作台导航" class="admin-nav">
        <template v-for="entry in navigation" :key="entry.name">
          <RouterLink v-if="!entry.admin || auth.user?.role === 'ADMIN'" :to="{ name: entry.name }"
            :class="{ active: route.name === entry.name || (route.name === 'admin-order' && entry.name === 'admin-orders') }">
            <el-icon><component :is="entry.icon" /></el-icon>{{ entry.label }}
          </RouterLink>
        </template>
      </nav>
      <RouterLink to="/" class="admin-shop-link"><el-icon><ArrowLeft /></el-icon> 查看点餐页</RouterLink>
    </aside>
    <div class="admin-workspace">
      <header class="admin-header">
        <span class="admin-section">商家工作台 <span>/</span> {{ route.meta.label }}</span>
        <div class="admin-tools">
          <span class="connection-state" :class="{ connected: realtime.connected }" role="status">
            <el-icon><Bell /></el-icon>{{ realtime.connected ? '提醒已连接' : '等待连接' }}
          </span>
          <RouterLink :to="{ name: 'admin-profile' }" class="admin-account" aria-label="个人信息">
            <span class="avatar">{{ auth.user?.displayName.at(0) }}</span>
            <span>{{ auth.user?.displayName }}</span>
          </RouterLink>
        </div>
      </header>
      <main id="admin-content" class="admin-content" tabindex="-1"><RouterView /></main>
    </div>
  </div>
</template>
