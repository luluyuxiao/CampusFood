import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { EventEmitter, once } from 'node:events'
import { chromium } from 'playwright-core'

const baseURL = process.env.JOURNEY_WEB_URL || 'http://localhost:8081'
const adminPassword = process.env.DEMO_ADMIN_PASSWORD
assert.ok(adminPassword, '请从演示环境加载 DEMO_ADMIN_PASSWORD')
const browser = await chromium.launch({ channel: 'chrome', headless: false })

async function newPage() {
  const context = await browser.newContext({ baseURL, viewport: { width: 1440, height: 960 } })
  const page = await context.newPage()
  page.setDefaultTimeout(20000)
  return page
}

async function openMerchant() {
  const page = await newPage()
  await page.goto('/admin/orders')
  await page.getByLabel('用户名', { exact: true }).fill(process.env.DEMO_ADMIN_USERNAME || 'admin')
  await page.getByLabel('密码', { exact: true }).fill(adminPassword)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.waitForURL('**/admin/orders')
  await page.getByRole('heading', { name: '取餐核销' }).waitFor()
  return page
}

async function submitPickup(page) {
  const [response] = await Promise.all([
    page.waitForResponse(r => r.url().endsWith('/api/admin/orders/pickup/redeem') && r.request().method() === 'POST'),
    page.getByRole('button', { name: '核销取餐码' }).click(),
  ])
  assert.equal(response.status(), 200)
  return (await response.json()).data
}

try {
  const student = await newPage()
  const notifications = new EventEmitter()
  student.on('websocket', ws => ws.on('framereceived', ({ payload }) => {
    if (typeof payload !== 'string' || !payload.startsWith('{')) return
    const event = JSON.parse(payload)
    if (event.type === 'ORDER_UPDATED' && event.status === 'READY') notifications.emit('ready-' + event.orderId)
  }))

  await student.goto('/login?mode=register')
  await student.getByLabel('用户名', { exact: true }).fill('journey_' + randomUUID().slice(0, 8))
  await student.getByLabel('昵称', { exact: true }).fill('验收同学')
  await student.getByLabel('密码', { exact: true }).fill(randomUUID())
  await student.getByRole('button', { name: '注册并登录' }).click()
  await student.waitForURL(url => url.pathname === '/')
  await student.getByRole('link', { name: '领优惠券' }).click()
  const offer = student.locator('article.offer-ticket').filter({ hasText: '开饭福利' })
  await offer.getByRole('button', { name: '立即领取' }).click()
  await offer.getByRole('button', { name: '已领取' }).waitFor()
  await student.getByRole('button', { name: '我的优惠券' }).click()
  await offer.getByText('可使用', { exact: true }).waitFor()
  console.log('学生注册、领取午餐券并在券包确认可用')

  await student.getByRole('link', { name: '发现美食' }).click()
  await student.locator('article.menu-card').getByRole('link', { name: '番茄牛腩饭', exact: true }).click()
  await student.getByRole('button', { name: '加入购物车', exact: true }).click()
  await student.getByText('已加入购物车', { exact: true }).waitFor()
  await student.getByRole('link', { name: '购物车', exact: true }).click()
  await student.locator('.checkout-summary .el-select__wrapper').click()
  await student.getByRole('option', { name: /开饭福利/ }).click()
  await student.getByRole('button', { name: '提交订单' }).click()
  await student.waitForURL(/\/orders\/\d+$/)
  const orderId = Number(new URL(student.url()).pathname.split('/').pop())
  assert.equal(await student.locator('dd.bill-total').innerText(), '¥17.80')
  await student.getByRole('button', { name: '模拟支付', exact: true }).click()
  const [pay] = await Promise.all([
    student.waitForResponse(response => response.url().endsWith('/api/orders/' + orderId + '/pay')),
    student.getByRole('button', { name: '确认模拟支付' }).click(),
  ])
  const payment = await pay.json()
  assert.equal(payment.code, 'OK', payment.message)
  assert.equal(payment.data.status, 'PAID')
  await student.locator('.order-stages [aria-current="step"]').filter({ hasText: '待接单' }).waitFor()
  console.log('订单 #%d 结算 22.80 元、券抵扣 5.00 元、模拟支付 17.80 元', orderId)

  const merchant = await openMerchant()
  await merchant.getByRole('row').filter({ has: merchant.getByText('#' + orderId, { exact: true }) })
    .getByRole('link').click()
  await merchant.getByRole('button', { name: '接单', exact: true }).click()
  await Promise.all([
    once(notifications, 'ready-' + orderId, { signal: AbortSignal.timeout(60000) }),
    merchant.getByRole('button', { name: '制作完成' }).click(),
  ])
  await student.getByRole('button', { name: '出示取餐码' }).click()
  const image = await student.getByLabel('取餐二维码').screenshot()
  const code = await student.getByLabel('取餐凭据（可复制）').inputValue()
  assert.match(code, /^[A-Za-z0-9_-]{43}$/)
  console.log('学生收到待取餐 WebSocket 事件并出示二维码')

  await merchant.getByRole('link', { name: '前往取餐核销' }).click()
  await merchant.getByLabel('或读取取餐码图片').setInputFiles({ name: 'pickup.png', mimeType: 'image/png', buffer: image })
  await merchant.waitForFunction(expected => document.getElementById('scan-code')?.value === expected, code)
  const secondWindow = await openMerchant()
  await secondWindow.getByLabel('扫描或粘贴顾客的取餐凭据').fill(code)
  const receipts = await Promise.all([submitPickup(merchant), submitPickup(secondWindow)])
  assert.deepEqual(receipts.map(r => r.alreadyPickedUp).sort(), [false, true])
  assert.ok(receipts.every(r => r.orderId === orderId))
  assert.equal(receipts[0].redeemedAt, receipts[1].redeemedAt)
  for (const [index, page] of [merchant, secondWindow].entries()) {
    const message = receipts[index].alreadyPickedUp ? '已取餐，请勿重复交付' : '核销成功，已取餐'
    await page.locator('#pickup-redemption').getByText(`订单 #${orderId} · ${message}`).waitFor()
  }
  await student.locator('.order-stages [aria-current="step"]').filter({ hasText: '已完成' }).waitFor()
  console.log('商家双窗口读图和粘贴并发核销，一次成功、一次已取餐，学生订单已完成')
} finally {
  await browser.close()
}
