import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { EventEmitter, once } from 'node:events'
import { chromium } from 'playwright-core'

const baseURL = process.env.JOURNEY_WEB_URL || 'http://localhost:8081'
const screenshots = process.env.PAYMENT_SCREENSHOTS
const username = 'points_' + randomUUID().slice(0, 8)
const password = randomUUID()
const adminPassword = process.env.DEMO_ADMIN_PASSWORD
const dish = '番茄牛腩饭'
assert.ok(adminPassword, '请从演示环境加载 DEMO_ADMIN_PASSWORD')
const browser = await chromium.launch({ channel: 'chrome', headless: true })
const events = new EventEmitter()

async function login(device) {
  const admin = device === 'merchant'
  const register = device === 'payer'
  const viewport = device === 'second' ? { width: 390, height: 844 } : { width: 1440, height: 960 }
  const page = await browser.newPage({ baseURL, viewport })
  page.setDefaultTimeout(30_000)
  page.on('websocket', socket => socket.on('framereceived', ({ payload }) => {
    if (typeof payload !== 'string' || !payload.startsWith('{')) return
    const { eventId, type, orderId, status } = JSON.parse(payload)
    events.emit(`${device}-${type}-${orderId}-${status}`, eventId)
  }))
  await page.goto(admin ? '/admin' : register ? '/login?mode=register' : '/profile')
  await page.getByLabel('用户名', { exact: true }).fill(admin ? process.env.DEMO_ADMIN_USERNAME || 'admin' : username)
  await page.getByLabel('密码', { exact: true }).fill(admin ? adminPassword : password)
  if (register) await page.getByLabel('昵称', { exact: true }).fill('积分验收同学')
  await page.getByRole('button', { name: register ? '注册并登录' : '登录', exact: true }).click()
  await page.waitForURL(url => url.pathname === (admin ? '/admin' : register ? '/' : '/profile'))
  return page
}

async function snapshot(page, name) {
  if (!screenshots) return
  await page.locator('.el-message').first().waitFor({ state: 'hidden' })
  await page.screenshot({ path: `${screenshots}/${name}.png`, fullPage: true, animations: 'disabled' })
}

async function sales(page) {
  return page.evaluate(async () => {
    const token = JSON.parse(sessionStorage.getItem('campusfood.session')).accessToken
    const response = await fetch('/api/admin/stats/today', { headers: { Authorization: 'Bearer ' + token } })
    const result = await response.json()
    if (!response.ok) throw new Error(result.message)
    return result.data
  })
}

async function checkSales(page, cents, orders, quantity) {
  const panel = page.locator('.today-summary')
  await panel.getByText('¥' + (cents / 100).toFixed(2), { exact: true }).waitFor()
  await panel.locator('dd').filter({ hasText: new RegExp(`^${orders}$`) }).waitFor()
  const row = panel.getByRole('listitem').filter({ hasText: dish })
  if (quantity) await row.getByText(quantity + ' 份', { exact: true }).waitFor()
  else await row.waitFor({ state: 'hidden' })
}

async function submitAndVerifyEvents(button, id, type, status) {
  const frames = ['payer', 'second', 'merchant'].map(device =>
    once(events, `${device}-${type}-${id}-${status}`, { signal: AbortSignal.timeout(30_000) }))
  const [payer, second, merchant] = await Promise.all([...frames, button.click()])
  assert.ok(payer[0])
  assert.equal(payer[0], second[0])
  assert.equal(payer[0], merchant[0])
}

try {
  const merchant = await login('merchant')
  await merchant.locator('.connection-state.connected').waitFor()
  const previous = await sales(merchant)
  const revenue = Math.round(previous.revenue * 100)
  const sold = previous.popular.find(row => row.product.name === dish)?.quantity || 0
  const payer = await login('payer')
  const second = await login('second')
  await second.locator('.points-balance strong').waitFor()
  assert.equal(await second.locator('.points-balance strong').innerText(), '0')

  await payer.getByRole('link', { name: '领优惠券' }).click()
  const offer = payer.locator('article.offer-ticket').filter({ hasText: '开饭福利' })
  await offer.getByRole('button', { name: '立即领取' }).click()
  await offer.getByRole('button', { name: '已领取' }).waitFor()
  await payer.getByRole('link', { name: '发现美食' }).click()
  await payer.locator('article.menu-card').getByRole('button', { name: `将${dish}加入购物车` }).click()
  await payer.getByText('已加入购物车', { exact: true }).waitFor()
  await payer.getByRole('link', { name: '购物车', exact: true }).click()
  await payer.getByRole('button', { name: `增加${dish}数量` }).click()
  await payer.locator('.stepper').getByText('2', { exact: true }).waitFor()
  await payer.locator('.checkout-summary .el-select__wrapper').click()
  await payer.getByRole('option', { name: /开饭福利/ }).click()
  await payer.getByRole('button', { name: '提交订单' }).click()
  await payer.waitForURL(/\/orders\/\d+$/)
  const id = Number(new URL(payer.url()).pathname.split('/').pop())
  await payer.getByText('¥40.60', { exact: true }).waitFor()
  // 记录 HTTP 和实时通知两个通道实际插入的提示，避免弹窗消失后漏检。
  await payer.evaluate(() => {
    const messages = new Set()
    window.paymentMessages = messages
    new MutationObserver(() => {
      for (const node of document.querySelectorAll('.el-message__content, .el-notification__title')) {
        if (node.textContent.includes('支付成功')) messages.add(node)
      }
    }).observe(document.body, { childList: true, subtree: true })
  })
  // 可选地延迟已提交的 HTTP 响应，验证 WebSocket 先到时同样不会出现两个成功提示。
  if (process.env.PAYMENT_WS_FIRST === '1') {
    await payer.route(`**/api/orders/${id}/pay`, async route => {
      const response = await route.fetch()
      await payer.getByText('支付成功', { exact: true }).waitFor({ timeout: 9_000 })
      await route.fulfill({ response })
    })
  }
  await payer.getByRole('button', { name: '模拟支付', exact: true }).click()
  const [paid] = await Promise.all([
    payer.waitForResponse(response => response.url().endsWith(`/api/orders/${id}/pay`)),
    submitAndVerifyEvents(payer.getByRole('button', { name: '确认模拟支付' }), id, 'NEW_ORDER', 'PAID'),
  ])
  assert.equal((await paid.json()).data.status, 'PAID')
  await second.getByText('支付成功', { exact: true }).waitFor()
  await merchant.getByText('收到新订单', { exact: true }).waitFor()
  await payer.locator('.order-stages [aria-current="step"]').filter({ hasText: '待接单' }).waitFor()
  await second.locator('.points-list').getByText('+40', { exact: true }).waitFor()
  await second.getByRole('link', { name: '订单 #' + id, exact: true }).waitFor()
  await checkSales(merchant, revenue + 4060, previous.paidOrders + 1, sold + 2)
  assert.equal(await payer.evaluate(() => window.paymentMessages.size), 1)
  await snapshot(second, 'points')
  await snapshot(merchant, 'overview')
  console.log('订单 #%d 实付 40.60 元，双端同一事件，付款页只提示一次，积分 +40、收入 +40.60、有效订单 +1、销量 +2', id)

  await payer.getByRole('link', { name: '发现美食' }).click()
  const hot = payer.locator('.hot-list li').filter({ hasText: dish })
  await hot.getByText(`今日售出 ${sold + 2} 份`).waitFor()
  await snapshot(payer, 'ranking')
  await hot.getByRole('button').click()
  await payer.getByText('已加入购物车', { exact: true }).waitFor()
  await hot.getByRole('link').click()
  await payer.getByRole('heading', { name: dish }).waitFor()
  await payer.getByRole('link', { name: '返回菜单' }).click()
  await hot.waitFor()

  await merchant.getByRole('link', { name: '订单管理' }).click()
  await merchant.getByRole('row').filter({ has: merchant.getByText('#' + id, { exact: true }) }).getByRole('link').click()
  await merchant.getByRole('button', { name: '拒单', exact: true }).click()
  await merchant.getByLabel('拒单原因').fill('支付事件验收')
  await submitAndVerifyEvents(merchant.getByRole('button', { name: '确认拒单' }), id, 'ORDER_UPDATED', 'CANCELLED')
  await second.locator('.points-list').getByText('-40', { exact: true }).waitFor()
  assert.equal(await second.locator('.points-balance strong').innerText(), '0')
  assert.equal(await second.locator('.points-list li').count(), 2)
  await merchant.getByRole('link', { name: '经营概览' }).click()
  await checkSales(merchant, revenue, previous.paidOrders, sold)
  if (sold) await hot.getByText(`今日售出 ${sold} 份`).waitFor()
  else await hot.waitFor({ state: 'hidden' })
  await snapshot(second, 'refund')
  console.log('今日热销榜加购、详情跳转通过。拒单后积分 0，两条流水，营业额、有效订单和销量恢复支付前数值')
  await merchant.getByRole('link', { name: '消息补偿' }).click()
  await merchant.locator('.table-filters .el-select__wrapper').click()
  await merchant.getByRole('option', { name: '已投递' }).click()
  const sent = merchant.getByRole('row').filter({ hasText: '支付成功' })
    .filter({ has: merchant.getByRole('link', { name: '订单 #' + id, exact: true }) })
  await sent.getByText('消息发送', { exact: true }).waitFor()
  await snapshot(merchant, 'messages')
  console.log('消息补偿页已显示本次支付事件及关联订单')
} finally {
  await browser.close()
}
