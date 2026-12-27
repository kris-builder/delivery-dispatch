import assert from 'node:assert/strict'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const origin = process.env.OFFLINE_QUEUE_ORIGIN ?? 'http://127.0.0.1:5550'
const playwright = process.env.OFFLINE_QUEUE_PLAYWRIGHT
const { chromium } = playwright ? await import(pathToFileURL(resolve(playwright)).href) : await import('playwright')
const reply = Promise.withResolvers()
const browser = await chromium.launch({ channel: 'msedge', headless: true, timeout: 15_000 })
const key = 'courier-scan-queue:1:7:3'
const legacy = {
  event: {
    clientEventId: 'legacy-pending',
    waybillNo: '000LEGACY',
    action: 'PICKUP',
    occurredAt: '2026-12-05T09:00:00+08:00',
    payload: {},
  },
  status: 'pending',
}

try {
  const context = await browser.newContext()
  context.setDefaultTimeout(8000)
  const session = {
    type: 'EMPLOYEE', employeeId: '7', unitId: '1', networkId: '1', workerId: '3',
    role: 'NETWORK_COURIER', unitName: '离线回归网点', mustChangePassword: false,
  }
  const firstFailed = Promise.withResolvers()
  let attempts = 0
  await context.route('**/api/v1/**', async route => {
    const path = new URL(route.request().url()).pathname
    const respond = (json, status = 200) => route.fulfill({ status, json })
    if (path.startsWith('/api/v1/staff/scan-events/receipts/')) {
      return respond({ code: 'OPERATION_NOT_FOUND', detail: '未查到提交记录' }, 404)
    }
    switch (path) {
      case '/api/v1/auth/session':
        return respond(session)
      case '/api/v1/auth/logout':
        return route.fulfill({ status: 204 })
      case '/api/v1/auth/csrf':
        return respond({ headerName: 'X-CSRF-TOKEN', token: 'synthetic' })
      case '/api/v1/staff/me/pickup-items':
        return respond({ items: [], page: 1, pageSize: 100, total: 0 })
      case '/api/v1/staff/me/delivery-trips/current':
        return respond({ trip: null })
      case '/api/v1/staff/scan-events/batch-sync': {
        const { events } = route.request().postDataJSON()
        if (++attempts === 1) {
          firstFailed.resolve(events)
          return respond({ detail: '合成服务故障' }, 500)
        }
        return respond(await reply.promise)
      }
      default:
        return route.fulfill({ status: 404 })
    }
  })

  let left = await context.newPage()
  let right = await context.newPage()
  await left.goto(origin)
  await left.evaluate(({ key, legacy }) => localStorage.setItem(key, JSON.stringify([legacy])), { key, legacy })
  await Promise.all([left.reload(), right.goto(origin)])

  const panel = page => page.getByRole('region', { name: '离线扫码队列' })
  const row = (page, no) => panel(page).getByRole('listitem').filter({ hasText: no })
  const button = (page, name) => panel(page).getByRole('button', { name, exact: true })
  const input = page => panel(page).getByLabel('离线队列运单号', { exact: true })
  const read = page => page.evaluate(key => JSON.parse(localStorage.getItem(key)), key)
  const ids = items => items.map(item => item.event.clientEventId)

  await Promise.all([row(left, '000LEGACY').waitFor(), row(right, '000LEGACY').waitFor()])
  await context.setOffline(true)
  await Promise.all([input(left).fill('000LEFT'), input(right).fill('000RIGHT')])
  await Promise.all([button(left, '入队').click(), button(right, '入队').click()])
  await Promise.all([row(left, '000LEFT').waitFor(), row(right, '000RIGHT').waitFor()])
  const enqueued = await read(left)
  assert.deepEqual(enqueued.map(item => item.event.waybillNo).sort(), ['000LEFT', '000LEGACY', '000RIGHT'])
  assert.deepEqual(enqueued[0], legacy)
  assert.ok(enqueued.every(item => item.status === 'pending'))

  // Reopen the pages from persistent storage after reconnecting, then control sync manually.
  await Promise.all([left.close(), right.close()])
  await context.setOffline(false)
  left = await context.newPage()
  right = await context.newPage()
  await Promise.all([left.goto(origin), right.goto(origin)])
  await row(left, '000RIGHT').waitFor()
  await row(right, '000LEFT').waitFor()
  assert.deepEqual(ids(await read(left)), ids(enqueued))

  await button(left, '同步队列').click()
  await panel(left).getByRole('alert').filter({ hasText: '合成服务故障' }).waitFor().catch(async error => {
    throw new Error(`同步尝试 ${attempts} 次。A ${await panel(left).innerText()} B ${await panel(right).innerText()}`, { cause: error })
  })
  const afterFailure = await read(left)
  assert.deepEqual(afterFailure.map(({ event, status }) => ({ event, status })), enqueued)
  assert.ok(afterFailure.every(item => item.submittedUnknown === true))

  const syncing = left.waitForRequest('**/api/v1/staff/scan-events/batch-sync')
  await button(left, '同步队列').click()
  const { events: sent } = (await syncing).postDataJSON()
  assert.deepEqual(sent, await firstFailed.promise)
  assert.deepEqual(sent.map(event => event.clientEventId), ids(enqueued))

  await input(right).fill('000DURING')
  await button(right, '入队').click()
  await row(right, '000DURING').waitFor()
  const during = (await read(right)).find(item => item.event.waybillNo === '000DURING')
  reply.resolve({
    accepted: [sent[0].clientEventId, during.event.clientEventId],
    rejected: [{ clientEventId: sent[1].clientEventId, code: 'PARCEL_STATE_CONFLICT', message: '合成状态冲突' }],
  })
  await row(left, '000LEGACY').getByText('已同步', { exact: true }).waitFor()
  await panel(right).getByText('合成状态冲突', { exact: true }).waitFor()
  assert.deepEqual((await read(left)).map(item => item.status), ['accepted', 'rejected', 'pending', 'pending'])
  assert.deepEqual((await read(left)).at(-1), during)

  await button(right, '清除已处理').click()
  await row(left, '000LEGACY').waitFor({ state: 'detached' })
  assert.deepEqual(ids(await read(left)), [sent[2].clientEventId, during.event.clientEventId])

  const otherAccount = await context.newPage()
  await otherAccount.route('**/api/v1/auth/session', route => route.fulfill({ json: { ...session, employeeId: '8' } }))
  await otherAccount.goto(origin)
  const toggleBtn = panel(otherAccount).getByTestId('toggle-offline-queue')
  if (await toggleBtn.isVisible() && (await toggleBtn.getAttribute('aria-expanded')) === 'false') {
    await toggleBtn.click()
  }
  await button(otherAccount, '入队').waitFor()
  assert.equal(await panel(otherAccount).getByRole('listitem').count(), 0)
  // A stale tab still owns the previous courier's queue, but the shared cookie has changed.
  await left.route('**/api/v1/auth/session', route => route.fulfill({ json: { ...session, employeeId: '8' } }))
  await button(left, '同步队列').click()
  await panel(left).waitFor({ state: 'detached' })
  assert.equal(attempts, 2, '禁止用新账号提交旧账号队列')
  assert.deepEqual(ids(await read(right)), [sent[2].clientEventId, during.event.clientEventId])
  // 另一标签页退出时，正在加载的旧会话不能重新打开旧队列。
  const opening = await context.newPage()
  const sessionStarted = Promise.withResolvers()
  const release = Promise.withResolvers()
  await opening.route('**/api/v1/auth/session', async route => {
    sessionStarted.resolve()
    await release.promise
    await route.fulfill({ json: session })
  })
  await opening.goto(origin)
  await sessionStarted.promise
  await otherAccount.getByRole('button', { name: '退出', exact: true }).click()
  await panel(right).waitFor({ state: 'detached', timeout: 3000 })
  release.resolve()
  await opening.getByLabel('登录名').waitFor({ timeout: 3000 })
  assert.equal(await panel(opening).count(), 0)
  assert.deepEqual(ids(await read(right)), [sent[2].clientEventId, during.event.clientEventId])
  console.log('双标签页离线入队、重载恢复、原 ID 重试、提交快照、失败明细及账号隔离通过。')
} finally {
  reply.resolve({ accepted: [], rejected: [] })
  await browser.close()
}
