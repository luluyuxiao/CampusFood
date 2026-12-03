<script setup lang="ts">
import { KnifeFork } from '@element-plus/icons-vue'

withDefaults(defineProps<{ to?: string; compact?: boolean }>(), { to: '/' })
</script>

<template>
  <RouterLink :to="to" class="brand" aria-label="校园美食汇">
    <span class="brand-mark"><el-icon><KnifeFork /></el-icon></span>
    <span class="brand-wordmark">校园美食汇 <small v-if="!compact">CampusFood</small></span>
  </RouterLink>
</template>
