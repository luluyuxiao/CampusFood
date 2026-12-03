<script setup lang="ts">
import { CircleClose, Loading, TakeawayBox } from '@element-plus/icons-vue'

defineProps<{ loading?: boolean; error?: string; empty?: string; description?: string }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <div class="resource-state" :role="error ? 'alert' : 'status'">
    <span class="state-icon" :class="{ 'state-error': error }">
      <el-icon v-if="loading" class="is-loading"><Loading /></el-icon>
      <el-icon v-else-if="error"><CircleClose /></el-icon>
      <el-icon v-else><TakeawayBox /></el-icon>
    </span>
    <strong>{{ loading ? '正在加载' : error || empty || '暂无数据' }}</strong>
    <p v-if="description && !error && !loading">{{ description }}</p>
    <button v-if="error && !loading" class="text-action" type="button" @click="$emit('retry')">重新加载</button>
  </div>
</template>
