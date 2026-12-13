import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { chromium } from 'playwright-core'

const baseURL = process.env.JOURNEY_WEB_URL || 'http://localhost:8081'
const suffix = randomUUID().slice(0, 8)
const adminPassword = process.env.DEMO_ADMIN_PASSWORD
assert.ok(adminPassword, '请从演示环境加载 DEMO_ADMIN_PASSWORD')
const browser = await chromium.launch({ channel: 'chrome', headless: false })

async function newPage() {
  const context = await browser.newContext({ baseURL, viewport: { width: 1440, height: 960 } })
  const page = await context.newPage()
  page.setDefaultTimeout(20000)
  return page
}

async function merchantLogin(username, password) {
  const page = await newPage()
  await page.goto('/admin/products')
  await page.getByLabel('用户名', { exact: true }).fill(username)
  await page.getByLabel('密码', { exact: true }).fill(password)
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.waitForURL('**/admin/products')
  return page
}

async function api(page, path, method = 'GET', data) {
  return page.evaluate(async ({ path, method, data }) => {
    const session = JSON.parse(sessionStorage.getItem('campusfood.session'))
    const response = await fetch('/api' + path, {
      method,
      headers: { Authorization: 'Bearer ' + session.accessToken, ...(data && { 'Content-Type': 'application/json' }) },
      body: JSON.stringify(data),
    })
    return { status: response.status, body: await response.json() }
  }, { path, method, data })
}

async function submit(page, path, method, button) {
  const [response] = await Promise.all([
    page.waitForResponse(r => new URL(r.url()).pathname === '/api' + path && r.request().method() === method),
    button.click(),
  ])
  const body = await response.json()
  assert.equal(response.status(), 200, body.message)
  assert.equal(body.code, 'OK', body.message)
  return { data: body.data, key: response.request().headers()['idempotency-key'], body: response.request().postDataJSON() }
}

async function createDish(merchant, name, stock) {
  await merchant.getByRole('button', { name: '新建商品' }).click()
  const dialog = merchant.getByRole('dialog', { name: '新建商品' })
  await dialog.locator('.el-select__wrapper').filter({ has: merchant.locator('#product-category') }).click()
  await merchant.getByRole('option').first().click()
  await dialog.getByLabel('名称', { exact: true }).fill(name)
  await dialog.locator('#product-price').fill('10')
  await dialog.locator('#product-stock').fill(String(stock))
  await dialog.locator('#product-stock').press('Tab')
  const { data } = await submit(merchant, '/admin/products', 'POST', dialog.getByRole('button', { name: '保存商品' }))
  assert.equal(data.stock, stock)
  await dialog.waitFor({ state: 'hidden' })
  return data
}

async function productRow(page, name) {
  await page.getByRole('textbox', { name: '商品名称' }).fill(name)
  await page.getByRole('button', { name: '查询', exact: true }).click()
  const row = page.getByRole('row').filter({ has: page.getByText(name, { exact: true }) })
  await row.waitFor()
  return row
}

async function verifyHistory(merchant, dish, expected) {
  const row = await productRow(merchant, dish.name)
  const path = '/api/admin/products/DISH/' + dish.id + '/stock-movements'
  const [response] = await Promise.all([
    merchant.waitForResponse(r => new URL(r.url()).pathname === path),
    row.getByRole('button', { name: '库存明细' }).click(),
  ])
  const dialog = merchant.getByRole('dialog', { name: '库存明细 · ' + dish.name })
  const { data } = await response.json()
  assert.equal(response.status(), 200)
  assert.deepEqual(data.map(r => [r.reason, r.delta, r.stockAfter]), expected.map(r => r.slice(0, 3)))
  for (const [i, row] of expected.entries()) {
    const line = dialog.getByRole('row').filter({ has: merchant.getByText(row[3], { exact: true }) })
    await line.getByRole('cell', { name: row[1] > 0 ? '+' + row[1] : String(row[1]), exact: true }).waitFor()
    await line.getByRole('cell', { name: String(row[2]), exact: true }).waitFor()
    if (data[i].orderId) await line.getByRole('link', { name: '订单 #' + data[i].orderId, exact: true }).waitFor()
    if (data[i].actorType === 'EMPLOYEE') {
      assert.ok(data[i].actorName)
      await line.getByText(data[i].actorName + '（员工 #' + data[i].actorId + '）', { exact: true }).waitFor()
    }
  }
  await merchant.keyboard.press('Escape')
  await dialog.waitFor({ state: 'hidden' })
  return data
}

async function fillCart(student, merchantId, dish, quantity) {
  await student.goto('/menu/' + merchantId + '/DISH/' + dish.id)
  await student.getByRole('button', { name: '加入购物车', exact: true }).click()
  await student.getByText('已加入购物车', { exact: true }).waitFor()
  await student.getByRole('link', { name: '购物车', exact: true }).click()
  if (quantity === 2) {
    await submit(student, '/cart/items', 'PUT', student.getByRole('button', { name: '增加' + dish.name + '数量' }))
  }
}

// 首个 POST 确实抵达后端；拿到其最终响应后才对浏览器断开连接。
async function dropCommittedResponse(page) {
  let committed
  await page.route('**/api/orders', async route => {
    const req = route.request()
    if (req.method() !== 'POST') return route.continue()
    const res = await route.fetch()
    committed = { status: res.status(), result: await res.json(), key: req.headers()['idempotency-key'], body: req.postDataJSON() }
    await route.abort('connectionreset')
  })
  await page.getByRole('button', { name: '提交订单', exact: true }).click()
  await page.getByText('连接服务失败，请检查网络后重试', { exact: true }).waitFor()
  await page.unroute('**/api/orders')
  assert.equal(committed?.status, 200, committed?.result?.message)
  assert.equal(committed.result.code, 'OK')
  assert.ok(committed.key)
  return committed
}

try {
  const merchant = await merchantLogin(process.env.DEMO_ADMIN_USERNAME || 'admin', adminPassword)
  const profile = (await api(merchant, '/auth/me')).body.data
  const dish = await createDish(merchant, '库存验收餐-' + suffix, 100)
  const opening = ['PRODUCT_CREATED', 100, 100, '商品建档']
  const reservation = ['ORDER_RESERVED', -2, 98, '下单预留']
  const release = ['ORDER_EXPIRED', 2, 100, '超时关单回补']
  const adjustment = ['MANUAL_ADJUSTMENT', -3, 97, '手工调整']
  await verifyHistory(merchant, dish, [opening])

  const student = await newPage()
  await student.goto('/login?mode=register')
  await student.getByLabel('用户名', { exact: true }).fill('stock_' + suffix)
  await student.getByLabel('昵称', { exact: true }).fill('库存验收同学')
  await student.getByLabel('密码', { exact: true }).fill(randomUUID())
  await student.getByRole('button', { name: '注册并登录' }).click()
  await student.waitForURL(url => url.pathname === '/')
  await fillCart(student, profile.merchantId, dish, 2)
  await student.locator('#checkout-note').fill('库存验收-' + suffix)
  const first = await dropCommittedResponse(student)
  const order = first.result.data
  assert.equal(order.details.length, 1)
  assert.equal(order.details[0].quantity, 2)
  assert.equal(order.status, 'PENDING_PAYMENT')
  console.log('DISH #%d，订单 #%d，首次成功响应已在浏览器外丢弃', dish.id, order.id)
  await verifyHistory(merchant, dish, [reservation, opening])

  await student.reload()
  await student.getByText('购物车是空的', { exact: true }).waitFor()
  const retry = await submit(student, '/orders', 'POST', student.getByRole('button', { name: '确认上次提交' }))
  assert.equal(retry.key, first.key)
  assert.deepEqual(retry.body, first.body)
  assert.equal(retry.data.id, order.id)
  await student.waitForURL('**/orders/' + order.id)
  await verifyHistory(merchant, dish, [reservation, opening])
  console.log('刷新购物车后重试，键、请求体、返回订单号均一致。库存 98，预留 1 条。')

  if (process.env.INVENTORY_OTHER_USERNAME || process.env.INVENTORY_OTHER_PASSWORD) {
    assert.ok(process.env.INVENTORY_OTHER_USERNAME && process.env.INVENTORY_OTHER_PASSWORD, '需要另一家餐厅的用户名、密码')
    const other = await merchantLogin(process.env.INVENTORY_OTHER_USERNAME, process.env.INVENTORY_OTHER_PASSWORD)
    await other.getByRole('textbox', { name: '商品名称' }).fill(dish.name)
    await other.getByRole('button', { name: '查询', exact: true }).click()
    await other.getByText('未找到符合条件的商品', { exact: true }).waitFor()
    const hidden = await api(other, '/admin/products/DISH/' + dish.id + '/stock-movements')
    assert.equal(hidden.status, 404)
    assert.equal(hidden.body.data, null)
    console.log('另一家商店搜索无此菜品，按商品直接查询流水返回 404。')
  }
  // 实际运行的定时消息/扫描器触发关单。测试不修改订单截止时间。
  const untilScanned = Math.max(0, Date.parse(order.expireAt) - Date.now()) + 90000
  await student.getByText('已取消', { exact: true }).waitFor({ timeout: untilScanned })
  const cancelled = await Promise.all([api(student, '/orders/' + order.id + '/cancel', 'POST'), api(student, '/orders/' + order.id + '/cancel', 'POST')])
  assert.ok(cancelled.every(r => r.status === 200 && r.body.data.status === 'CANCELLED'))
  const restored = await verifyHistory(merchant, dish, [release, reservation, opening])
  assert.deepEqual(restored.slice(0, 2).map(r => [r.orderId, r.actorType]), [[order.id, 'SYSTEM'], [order.id, 'USER']])

  const row = await productRow(merchant, dish.name)
  await row.getByRole('button', { name: '调整库存' }).click()
  const editor = merchant.getByRole('dialog', { name: '调整可售库存' })
  await editor.locator('#stock-delta').fill('-3')
  await editor.locator('#stock-delta').press('Tab')
  const updated = await submit(merchant, '/admin/products/DISH/' + dish.id + '/stock', 'PATCH', editor.getByRole('button', { name: '确认调整' }))
  assert.equal(updated.data.stock, 97)
  await editor.waitFor({ state: 'hidden' })
  const final = await verifyHistory(merchant, dish, [adjustment, release, reservation, opening])
  assert.equal(final[0].actorId, profile.id)
  console.log('DISH #%d，订单 #%d，系统回补一次后员工 #%d 盘点 -3；库存 97，四条流水。', dish.id, order.id, profile.id)

  const secondDish = await createDish(merchant, '新购买验收餐-' + suffix, 1)
  await fillCart(student, profile.merchantId, secondDish, 1)
  const next = await submit(student, '/orders', 'POST', student.getByRole('button', { name: '提交订单', exact: true }))
  assert.ok(next.key)
  assert.notEqual(next.key, first.key)
  assert.notEqual(next.data.id, order.id)
  await student.waitForURL('**/orders/' + next.data.id)
  await student.getByRole('button', { name: '取消订单', exact: true }).click()
  await submit(student, '/orders/' + next.data.id + '/cancel', 'POST', student.getByRole('button', { name: '确认取消', exact: true }))
  console.log('独立购买使用新请求号及新订单 #%d（另一道菜），并已主动取消。', next.data.id)

  // 第二个商品已有建档、预留、回补三条。在该商品补货至 21 条流水，跨越页面的 20 条分页边界。
  for (let i = 0; i < 18; i++) {
    const result = await api(merchant, '/admin/products/DISH/' + secondDish.id + '/stock', 'PATCH', { delta: 1 })
    assert.equal(result.status, 200)
    assert.equal(result.body.data.stock, i + 2)
  }
  let reader = merchant
  if (process.env.INVENTORY_STAFF_USERNAME || process.env.INVENTORY_STAFF_PASSWORD) {
    assert.ok(process.env.INVENTORY_STAFF_USERNAME && process.env.INVENTORY_STAFF_PASSWORD, '需要本店员工的用户名、密码')
    reader = await merchantLogin(process.env.INVENTORY_STAFF_USERNAME, process.env.INVENTORY_STAFF_PASSWORD)
    const staff = (await api(reader, '/auth/me')).body.data
    assert.equal(staff.role, 'STAFF')
    assert.equal(staff.merchantId, profile.merchantId)
  }
  const paginated = await productRow(reader, secondDish.name)
  if (reader !== merchant) assert.equal(await paginated.getByRole('button', { name: '调整库存' }).count(), 0)
  await paginated.getByRole('button', { name: '库存明细' }).click()
  const history = reader.getByRole('dialog', { name: '库存明细 · ' + secondDish.name })
  const older = history.getByRole('button', { name: '加载更多' })
  await older.waitFor()
  assert.equal(await history.getByText('商品建档', { exact: true }).count(), 0)
  await older.click()
  await history.getByText('商品建档', { exact: true }).waitFor()
  assert.equal(await history.locator('tbody tr').count(), 21)
  console.log('第二道菜 18 次相同补货各有一条流水；分页加载 20 + 1 条。')
} finally {
  await browser.close()
}
