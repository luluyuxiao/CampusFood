import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { setTimeout as delay } from 'node:timers/promises'
import { chromium } from 'playwright-core'

// 只在独立演示环境运行。创建两笔实际支付，第一笔接单，第二笔拒单。
const baseURL = process.env.JOURNEY_WEB_URL || 'http://localhost:8081'
const password = process.env.DEMO_ADMIN_PASSWORD
assert.ok(password, '请先从演示环境加载 DEMO_ADMIN_PASSWORD')
const summaryPath = '/api/admin/orders/pending-summary'
const isSummary = request => new URL(request.url()).pathname === summaryPath
const browser = await chromium.launch({ channel: 'chrome', headless: true })
const merchant = await browser.newPage({ baseURL, viewport: { width: 1440, height: 960 } })
const student = await browser.newPage({ baseURL })
const created = new Set()
const badge = merchant.locator('.pending-count')
const banner = merchant.locator('.pending-overdue')
let studentRequests = 0
let merchantRequests = 0
student.on('request', req => { if (isSummary(req)) studentRequests++ })
merchant.on('request', req => { if (isSummary(req)) merchantRequests++ })

async function login(page, admin) {
  await page.goto(admin ? '/admin/products' : '/login?mode=register')
  const username = admin ? process.env.DEMO_ADMIN_USERNAME || 'admin' : 'alarm_' + randomUUID().slice(0, 8)
  await page.getByLabel('用户名', { exact: true }).fill(username)
  await page.getByLabel('密码', { exact: true }).fill(admin ? password : randomUUID())
  if (!admin) await page.getByLabel('昵称', { exact: true }).fill('提醒验收同学')
  await page.getByRole('button', { name: admin ? '登录' : '注册并登录', exact: true }).click()
  await page.waitForURL(url => url.pathname === (admin ? '/admin/products' : '/'))
}

async function api(page, path, method = 'GET', body) {
  return page.evaluate(async ({ path, method, body, key }) => {
    const token = JSON.parse(sessionStorage.getItem('campusfood.session')).accessToken
    const headers = { Authorization: 'Bearer ' + token }
    if (body) headers['Content-Type'] = 'application/json'
    if (path === '/orders') headers['Idempotency-Key'] = key
    const response = await fetch('/api' + path, { method, headers, body: JSON.stringify(body) })
    const { code, message, data } = await response.json()
    if (!response.ok || code !== 'OK') throw new Error(path + ' ' + message)
    return data
  }, { path, method, body, key: randomUUID() })
}

async function place(merchantId, productId) {
  await api(student, '/cart/items', 'PUT', { merchantId, type: 'DISH', productId, quantity: 1 })
  const order = await api(student, '/orders', 'POST', { merchantId, remark: '商家提醒功能验收' })
  created.add(order.id)
  return order.id
}

async function waitBadge(count, timeout = 5000) {
  await badge.filter({ hasText: new RegExp('^\\s*' + count + '\\s*$') }).waitFor({ timeout })
}

async function notifications(title, count, timeout) {
  await merchant.waitForFunction(({ title, count }) =>
    window.notices.filter(n => n.title === title).length >= count, { title, count }, { timeout })
  return merchant.evaluate(title => window.notices.filter(n => n.title === title), title)
}

async function openPending(id) {
  await banner.click()
  await merchant.waitForURL(url => url.pathname === '/admin/orders' && url.searchParams.get('status') === 'PAID')
  await merchant.locator('.order-tabs [aria-pressed="true"]').filter({ hasText: '待接单' }).waitFor()
  const row = merchant.getByRole('row').filter({ has: merchant.getByText('#' + id, { exact: true }) })
  await row.getByRole('link').click()
  await merchant.waitForURL('**/admin/orders/' + id)
}

async function transition(id, accept) {
  if (!accept) {
    await merchant.getByRole('button', { name: '拒单', exact: true }).click()
    await merchant.getByLabel('拒单原因').fill('漏单补偿功能验收')
  }
  const [response] = await Promise.all([
    merchant.waitForResponse(r => r.url().endsWith('/api/admin/orders/' + id + '/transition')),
    merchant.getByRole('button', { name: accept ? '接单' : '确认拒单', exact: true }).click(),
  ])
  assert.equal((await response.json()).data.status, accept ? 'PREPARING' : 'CANCELLED')
  created.delete(id)
}

try {
  // 只拦截订单 WebSocket，保留实际握手、心跳、重连和 Broker 推送。
  let connection
  const frames = new Map()
  let droppedId
  await merchant.routeWebSocket(/\/ws\/orders\?/, client => {
    connection = client
    const server = client.connectToServer()
    server.onMessage(raw => {
      if (typeof raw === 'string' && raw.startsWith('{')) {
        const event = JSON.parse(raw)
        if (event.type === 'NEW_ORDER') frames.set(event.orderId, event)
        // 接单和拒单后的计数必须能依赖本地操作刷新，不能依赖推送。
        if (event.orderId === droppedId || event.type === 'ORDER_UPDATED') return
      }
      client.send(raw)
    })
  })
  await merchant.addInitScript(() => {
    const seen = new WeakSet()
    window.notices = []
    new MutationObserver(() => {
      for (const node of document.querySelectorAll('.el-notification__title')) {
        if (seen.has(node)) continue
        seen.add(node)
        window.notices.push({ title: node.textContent.trim(), time: Date.now() })
      }
    }).observe(document, { childList: true, subtree: true })
  })

  const [initial] = await Promise.all([
    merchant.waitForResponse(isSummary), login(merchant, true), login(student, false),
  ])
  const config = (await initial.json()).data
  assert.equal(config.pendingCount, 0, '请使用没有其他待接单订单的独立演示库')
  const poll = config.pollIntervalSeconds * 1000
  const overdue = config.overdueAfterSeconds * 1000
  const cooldown = config.reminderIntervalSeconds * 1000
  assert.ok(poll > 0 && overdue > 0 && cooldown > 0)
  await waitBadge(0)
  await merchant.locator('.connection-state.connected').waitFor()
  const { merchantId } = await api(merchant, '/auth/me')
  const menu = await api(student, '/catalog/' + merchantId + '/products?type=DISH')
  const dish = menu.find(item => item.name === '番茄牛腩饭' && item.available && item.stock >= 2)
  assert.ok(dish, '演示商家需要至少两份在售番茄牛腩饭')

  const first = await place(merchantId, dish.id)
  assert.equal((await api(student, '/orders/' + first + '/pay', 'POST')).status, 'PAID')
  await notifications('收到新订单', 1, 20000)
  await waitBadge(1)
  const replay = (id, original = false) => {
    const event = frames.get(id)
    assert.ok(event?.eventId, '缺少真实支付通知 #' + id)
    connection.send(JSON.stringify(original ? event : { ...event, eventId: randomUUID() }))
  }
  replay(first, true)
  replay(first)
  await merchant.getByRole('link', { name: '员工管理' }).click()
  await merchant.waitForURL('**/admin/employees')
  await delay(700) // 等合并后的补查和详情校验结束
  assert.equal((await notifications('收到新订单', 1)).length, 1)
  console.log('菜品页收到订单 #%d，重复事件和换 ID 的同单通知只提示一次', first)

  droppedId = await place(merchantId, dish.id)
  assert.equal((await api(student, '/orders/' + droppedId + '/pay', 'POST')).status, 'PAID')
  await waitBadge(2, poll + 5000)
  assert.ok(frames.has(droppedId), '第二笔支付事件应到达代理并被丢弃')
  assert.equal((await notifications('收到新订单', 1)).length, 1)
  console.log('员工管理页丢弃订单 #%d 的支付推送后，摘要补查发现两笔待接单', droppedId)

  await merchant.context().setOffline(true)
  await merchant.locator('.connection-state:not(.connected)').waitFor()
  const before = merchantRequests
  await delay(poll + 500)
  assert.equal(merchantRequests, before, '离线时不应继续轮询')
  const [reconnected] = await Promise.all([
    merchant.waitForResponse(isSummary, { timeout: 5000 }), merchant.context().setOffline(false),
  ])
  assert.equal((await reconnected.json()).data.pendingCount, 2)
  await merchant.locator('.connection-state.connected').waitFor()
  console.log('断网期间停止轮询，恢复后立即补查并重连')

  await banner.filter({ hasText: /2\s*笔/ }).waitFor({ timeout: overdue + poll * 2 + 5000 })
  const firstDue = await notifications('待接单超时', 1, poll + 5000)
  assert.equal(firstDue.length, 1)
  const due = await api(merchant, '/admin/orders/pending-summary')
  assert.deepEqual(due.overdueOrderIds, [first, droppedId])
  assert.ok(due.oldestWaitingSeconds >= config.overdueAfterSeconds)
  assert.match(await banner.innerText(), /最长等待/)
  console.log('两单均已超时，最长等待 %d 秒，仅弹出一次聚合提醒', due.oldestWaitingSeconds)
  if (process.env.PENDING_SCREENSHOTS) {
    await merchant.screenshot({ path: process.env.PENDING_SCREENSHOTS + '/overdue.png', fullPage: true })
  }

  await openPending(first)
  await merchant.getByRole('button', { name: '接单', exact: true }).waitFor()
  // 延迟一次真实的两单摘要，接单完成后才放行，确认旧快照不能覆盖最新状态。
  const captured = Promise.withResolvers()
  const release = Promise.withResolvers()
  await merchant.route('**' + summaryPath, async route => {
    try {
      const response = await route.fetch({ timeout: 5000 })
      captured.resolve((await response.json()).data)
      await release.promise
      await route.fulfill({ response })
    } catch (error) {
      captured.reject(error)
      await route.abort().catch(() => {})
    }
  }, { times: 1 })
  const timeout = setTimeout(() => captured.reject(new Error('重新可见后未能取得摘要')), 8000)
  try {
    await merchant.evaluate(() => document.dispatchEvent(new Event('visibilitychange')))
    assert.equal((await captured.promise).pendingCount, 2)
    const whileHeld = merchantRequests
    await transition(first, true)
    await merchant.getByRole('button', { name: '制作完成', exact: true }).waitFor({ timeout: 4000 })
    assert.equal(merchantRequests, whileHeld, '前一笔查询未返回时不应并发补查')
  } finally {
    clearTimeout(timeout)
    release.resolve()
  }
  await waitBadge(1)
  await banner.filter({ hasText: /1\s*笔/ }).waitFor()
  replay(first)
  await delay(700)
  assert.equal((await notifications('收到新订单', 1)).length, 1)
  assert.equal((await notifications('待接单超时', 1)).length, 1)
  console.log('横幅跳转自动筛选 PAID，接单后只剩一笔，旧摘要及迟到支付事件未误报')

  const repeated = await notifications('待接单超时', 2, cooldown + poll * 2 + 5000)
  const elapsed = repeated[1].time - repeated[0].time
  assert.ok(elapsed >= cooldown - 200, '同一订单在冷却期内重复提醒，间隔 ' + elapsed + ' 毫秒')
  assert.deepEqual((await api(merchant, '/admin/orders/pending-summary')).overdueOrderIds, [droppedId])
  console.log('剩余订单 #%d 仍未接单，冷却 %s 秒后再次提醒', droppedId, (elapsed / 1000).toFixed(1))

  await openPending(droppedId)
  await transition(droppedId, false)
  await waitBadge(0)
  await banner.waitFor({ state: 'hidden' })
  replay(first)
  replay(droppedId)
  await delay(700)
  await waitBadge(0)
  assert.equal((await notifications('待接单超时', 2)).length, 2)
  assert.equal((await notifications('收到新订单', 1)).length, 1)
  const final = await api(merchant, '/admin/orders/pending-summary')
  assert.equal(final.pendingCount, 0)
  assert.equal(final.overdueCount, 0)
  assert.equal(final.oldestWaitingSeconds, 0)
  assert.deepEqual(final.overdueOrderIds, [])

  await merchant.getByRole('link', { name: '个人信息' }).click()
  await merchant.getByRole('button', { name: '退出登录' }).click()
  await merchant.waitForURL(url => url.pathname === '/login')
  const afterLogout = merchantRequests
  await delay(poll + 500)
  assert.equal(merchantRequests, afterLogout, '退出登录后仍发起待接单查询')
  assert.equal(studentRequests, 0, '学生页面不应查询商家待接单摘要')
  console.log('拒单后清空角标与横幅，乱序消息未误报，退出后停止轮询，学生端无商家查询')
} finally {
  // 失败时只处理本次脚本创建且仍为 PAID 的演示订单，便于在同一个隔离环境重跑。
  await merchant.context().setOffline(false).catch(() => {})
  for (const id of created) {
    try {
      const order = await api(merchant, '/admin/orders/' + id)
      if (order.status === 'PAID') {
        await api(merchant, '/admin/orders/' + id + '/transition', 'POST', { action: 'REJECT', reason: '提醒验收中断' })
      }
    } catch (error) {
      console.warn('请核对本次验收订单 #' + id, error.message)
    }
  }
  await browser.close()
}
