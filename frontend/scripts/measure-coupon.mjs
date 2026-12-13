// Run on a fresh coupon fixture. The CSV is the simple token,requestKey,userId file produced by perf/fixtures.py.
import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { chromium } from 'playwright-core'

const dir = process.argv[2]
if (!dir) throw new Error('Usage: node frontend/scripts/measure-coupon.mjs <fixture-directory>')
const fixture = JSON.parse(await readFile(join(dir, 'fixture.json'), 'utf8'))
const base = new URL(process.env.WEB_URL || 'http://127.0.0.1:8081').origin
const accounts = (await readFile(join(dir, fixture.csv), 'utf8')).trim().split(/\r?\n/).slice(1)
const list = await fetch(`${fixture.base}/api/coupons/activities?merchantId=${fixture.merchantId}`)
const { title } = (await list.json()).data.find(item => item.id === fixture.activityId)
const browser = await chromium.launch({ channel: 'chrome', headless: false })
try {
  const clients = []
  for (const line of accounts) {
    const [accessToken, , uid] = line.split(',')
    const user = (await (await fetch(fixture.base + '/api/auth/me', {
      headers: { Authorization: 'Bearer ' + accessToken }
    })).json()).data
    assert.equal(user.id, Number(uid))
    const expiresAt = new Date(JSON.parse(Buffer.from(accessToken.split('.')[1], 'base64url')).exp * 1000)
    const context = await browser.newContext()
    await context.addInitScript(({ base, session }) => {
      if (location.origin === base) sessionStorage.setItem('campusfood.session', JSON.stringify(session))
    }, { base, session: { user, expiresAt: expiresAt.toISOString(), accessToken } })
    const page = await context.newPage()
    await page.goto(base + '/coupons')
    const card = page.locator('.offer-ticket').filter({ has: page.getByRole('heading', { name: title, exact: true }) })
    const button = card.getByRole('button', { name: '立即领取' })
    await button.waitFor()
    clients.push({ page, uid })
  }
  const start = performance.now()
  const rows = await Promise.all(clients.map(async ({ page, uid }, index) => {
    await delay(Math.max(0, start + 1000 * index / clients.length - performance.now()))
    const sample = await page.evaluate(async title => {
      const card = () => [...document.querySelectorAll('.offer-ticket')].find(el => el.querySelector('h2')?.textContent === title)
      const button = card()?.querySelector('button')
      if (!button || button.disabled) throw new Error('Coupon unavailable before click')
      return new Promise((resolve, reject) => {
        const timeout = setTimeout(() => { observer.disconnect(); reject(new Error('Timed out waiting for claim')) }, 30000)
        const observer = new MutationObserver(() => {
          const claimed = card()?.querySelector('button')?.textContent.trim() === '已领取'
          const soldOut = [...document.querySelectorAll('.el-message--error')].some(el => el.textContent.includes('优惠券已领完'))
          if (claimed || soldOut) {
            observer.disconnect()
            clearTimeout(timeout)
            resolve({ outcome: claimed ? 'available' : 'soldOut', ms: Math.round(performance.now() - before) })
          }
        })
        observer.observe(document.body, { childList: true, subtree: true, characterData: true })
        const before = performance.now()
        button.click()
      })
    }, title)
    return { userId: Number(uid), ...sample }
  }))
  const groups = {}
  for (const outcome of ['available', 'soldOut']) {
    const sorted = rows.filter(r => r.outcome === outcome).map(r => r.ms).sort((a, b) => a - b)
    groups[outcome] = { samples: sorted.length, p95Ms: sorted[Math.ceil(sorted.length * .95) - 1] }
  }
  await writeFile(join(dir, 'browser-latency.json'), JSON.stringify({ groups, rows }, null, 2) + '\n')
  console.log(groups)
  assert.equal(groups.available.samples, Math.min(accounts.length, fixture.initialStock))
} finally {
  await browser.close()
}
