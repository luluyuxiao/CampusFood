<script setup lang="ts">
import { computed, ref } from 'vue'
import QrcodeVue from 'qrcode.vue'
import { useActions, useClock } from '../composables/requests'
import { countdown, remaining } from '../format'
import { request } from '../http'

const props = defineProps<{ orderId: number }>()
const ticket = ref<{ code: string; expiresAt: string }>()
const now = useClock()
const { pending, run } = useActions()
const seconds = computed(() => ticket.value ? remaining(ticket.value.expiresAt, now.value) : 0)

function issue() {
  void run('issue', async () => {
    ticket.value = await request(`/orders/${props.orderId}/pickup-code`, { method: 'POST' })
  })
}
</script>

<template>
  <section class="panel field-stack">
    <h2>到店取餐</h2>
    <template v-if="ticket && seconds">
      <qrcode-vue :value="ticket.code" :size="192" :margin="4" level="M" render-as="svg" aria-label="取餐二维码" />
      <span>请向本店员工出示二维码，剩余 {{ countdown(seconds) }}。</span>
      <label for="pickup-text">取餐凭据（可复制）</label>
      <input id="pickup-text" :value="ticket.code" readonly @focus="($event.target as HTMLInputElement).select()" />
    </template>
    <p v-else-if="ticket">取餐码已过期，可重新领取。</p>
    <button class="button button-green" type="button" :disabled="pending.size > 0" @click="issue">
      {{ ticket ? '换领新码并使旧码失效' : '出示取餐码' }}
    </button>
  </section>
</template>
