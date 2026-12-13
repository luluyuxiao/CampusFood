<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useActions } from '../composables/requests'
import { request } from '../http'

const emit = defineEmits<{ redeemed: [] }>()
const code = ref('')
const receipt = ref<{ orderId: number; alreadyPickedUp: boolean }>()
const { pending, run } = useActions()

function redeem() {
  const value = code.value.trim()
  if (!value) return
  void run('redeem', async () => {
    receipt.value = undefined
    receipt.value = await request('/admin/orders/pickup/redeem', { method: 'POST', data: { code: value } })
    code.value = ''
    emit('redeemed')
  })
}

async function readImage(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  code.value = ''
  receipt.value = undefined
  await run('decode', async () => {
    const bitmap = await createImageBitmap(file)
    try {
      const scale = Math.min(1, 1600 / Math.max(bitmap.width, bitmap.height))
      const canvas = document.createElement('canvas')
      canvas.width = Math.max(1, Math.round(bitmap.width * scale))
      canvas.height = Math.max(1, Math.round(bitmap.height * scale))
      const context = canvas.getContext('2d')!
      context.drawImage(bitmap, 0, 0, canvas.width, canvas.height)
      const pixels = context.getImageData(0, 0, canvas.width, canvas.height)
      const { default: jsQR } = await import('jsqr')
      const decoded = jsQR(pixels.data, pixels.width, pixels.height)
      if (decoded) code.value = decoded.data
      else ElMessage.warning('未识别到二维码，请选择清晰的取餐码图片')
    } finally {
      bitmap.close()
    }
  })
}
</script>

<template>
  <form id="pickup-redemption" class="panel field-stack" @submit.prevent="redeem">
    <h2>取餐核销</h2>
    <label for="scan-code">扫描或粘贴顾客的取餐凭据</label>
    <input id="scan-code" v-model="code" autocomplete="off" :disabled="!!pending.size" />
    <label for="scan-image">或读取取餐码图片</label>
    <input id="scan-image" type="file" accept="image/*" :disabled="!!pending.size" @change="readImage" />
    <button type="submit" class="button button-green" :disabled="!code.trim() || !!pending.size">核销取餐码</button>
    <p v-if="receipt" role="status">订单 #{{ receipt.orderId }} · {{ receipt.alreadyPickedUp ? '已取餐，请勿重复交付' : '核销成功，已取餐' }}</p>
  </form>
</template>
