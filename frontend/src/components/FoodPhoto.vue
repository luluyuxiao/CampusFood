<script setup lang="ts">
import { ref, watch } from 'vue'
import { Bowl } from '@element-plus/icons-vue'

const props = defineProps<{ src?: string | null; alt?: string; eager?: boolean }>()
const failed = ref(false)
watch(() => props.src, () => { failed.value = false })
</script>

<template>
  <div class="food-photo">
    <img v-if="src && !failed" :src="src" :alt="alt || ''" :loading="eager ? 'eager' : 'lazy'"
      decoding="async" @error="failed = true" />
    <span v-else class="food-placeholder" aria-hidden="true"><el-icon><Bowl /></el-icon></span>
  </div>
</template>
