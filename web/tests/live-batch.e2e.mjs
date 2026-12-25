// Run only against a dedicated, offline -SetupOnly project. No SQL writes.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdirSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const project = process.env.LIVE_PROJECT
const envFile = process.env.LIVE_ENV
const playwright = process.env.LIVE_PLAYWRIGHT
const pageErrors = []
const output = 'logs/live-batch-screens'
mkdirSync(output, { recursive: true })
assert.match(project, /^delivery-interview-[a-z0-9-]{1,32}$/)
assert.match(envFile, /^\.env\.demo(?:-[a-z0-9-]+)?$/)
const config = new Map(readFileSync(envFile, 'utf8').split(/\r?\n/).filter(line => line.includes('='))
  .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]))
const instance = config.get('DEMO_INSTANCE')
const password = config.get('DELIVERY_DEMO_TEMPORARY_PASSWORD')
const binding = `127.0.0.1:${config.get('WEB_HOST_PORT')}`
assert.match(instance ?? '', /^[a-f0-9]{12}$/)
assert.ok(password && !config.get('LLM_API_KEY') && !config.get('LLM_MODEL'), 'Use the offline demo configuration')
const compose = ['compose', '-p', project, '-f', 'compose.demo.yaml', '--env-file', envFile]
function docker(args, input) {
  return execFileSync('docker', args, { input, encoding: 'utf8', timeout: 15000, stdio: ['pipe', 'pipe', 'pipe'] }).trim()
}
const mysqlId = docker([...compose, 'ps', '-q', 'mysql'])
const labels = JSON.parse(docker(['inspect', '--format', '{{json .Config.Labels}}', mysqlId]))
assert.equal(resolve(labels['com.docker.compose.project.working_dir']), resolve('.'))
assert.equal(docker(['inspect', '--format', '{{range .Mounts}}{{if eq .Destination "/var/lib/mysql"}}{{.Name}}{{end}}{{end}}', mysqlId]),
  `${project}_mysql-demo-${instance}`)
assert.equal(docker([...compose, 'port', 'web', '80']), binding)
assert.equal(docker([...compose, 'exec', '-T', 'ai', 'sh', '-c', 'test -z "$LLM_API_KEY" && test -z "$LLM_MODEL" && echo offline']), 'offline')

function sql(query) {
  return docker([...compose, 'exec', '-T', 'mysql', 'sh', '-c',
    'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --default-character-set=utf8mb4 -NB -u "$MYSQL_USER" "$MYSQL_DATABASE"'], query)
    .replaceAll('\r\n', '\n')
}

const { chromium } = await import(playwright ? pathToFileURL(resolve(playwright)).href : 'playwright')
const browser = await chromium.launch({ channel: process.env.LIVE_CHANNEL || undefined })
const mobile = { width: 390, height: 844 }
const desktop = { width: 1440, height: 900 }
const button = (page, name) => page.getByRole('button', { name, exact: typeof name === 'string' })
const field = (page, name) => page.getByLabel(name, { exact: true })
const row = (page, waybill) => page.locator('.parcel-list li').filter({ hasText: waybill })

async function page(viewport) {
  const context = await browser.newContext({ baseURL: `http://${binding}`, viewport })
  const tab = await context.newPage()
  tab.setDefaultTimeout(15000)
  tab.on('pageerror', error => pageErrors.push(error.message))
  return tab
}


async function post(tab, path, run, status = 200) {
  const [response] = await Promise.all([
    tab.waitForResponse(res => res.request().method() === 'POST' && new URL(res.url()).pathname.endsWith(path)),
    run(),
  ])
  const data = await response.json()
  if (path === '/delivery-results' && data.signType === 'FAMILY') {
    const replay = await tab.request.fetch(response.request())
    assert.equal(replay.status(), 200)
    assert.deepEqual(await replay.json(), data)
  }
  assert.equal(response.status(), status, path + ' ' + (data.code || ''))
  return data
}

async function staff(account, viewport) {
  const tab = await page(viewport)
  await tab.goto('/')
  await field(tab, '登录名').fill(account)
  await field(tab, '密码').fill(password)
  await post(tab, '/employee-auth/login', () => button(tab, '登录').click())
  return tab
}

async function runBatch(recipient, login) {
  const dispatcher = await staff('dispatcher-zhou', desktop)
  await button(dispatcher, '入站批次').click()
  let committedId
  if (login) {
    await dispatcher.route('**/staff/inbound-batches/live', async route => {
      const original = await route.fetch()
      assert.equal(original.status(), 201)
      committedId = (await original.json()).id
      await route.abort('failed')
    }, { times: 1 })
    await button(dispatcher, '接收新预报（3 票）').click()
    await dispatcher.locator('.inbound [role="alert"]').first().waitFor()
    await dispatcher.reload()
    await button(dispatcher, '入站批次').click()
  }
  const batch = await post(dispatcher, '/inbound-batches/live',
    () => button(dispatcher, login ? '重试本次预报' : '接收新预报（3 票）').click(), login ? 200 : 201)
  if (login) assert.equal(batch.id, committedId)
  assert.equal(batch.receivedCount, 0)
  const bills = batch.expected.map(line => line.waybillNo)
  assert.equal(bills.length, 3)
  for (const bill of bills) assert.match(bill, /^00[0-9]{13}$/)
  console.log(batch.sourceBatchNo, 'new manifest, zero receipts')
  const operator = await staff('operator-xu', mobile)
  await operator.locator('.inbound > label select').selectOption({ label: batch.sourceBatchNo })
  const lines = operator.locator('.batch-lines li')
  await lines.filter({ hasText: bills[0] }).waitFor()
  await button(operator, '开始扫码').click()
  for (const [step, i] of [0, 1, 0, 2].entries()) {
    await post(operator, '/receipts', () => button(lines.filter({ hasText: bills[i] }), '扫码').click(),
      step === 2 ? 200 : 201)
  }
  await lines.nth(2).getByText('待补分').waitFor()
  await operator.locator('.batch-progress').screenshot({ path: output + '/' + batch.sourceBatchNo + '-inbound.png' })
  await button(operator, '退出扫码').click()
  const auxDetails = operator.locator('#op-aux')
  if ((await auxDetails.getAttribute('open')) === null) {
    await operator.locator('#op-aux summary').click()
  }
  await button(operator, '刷新待分区').click()
  const selects = operator.locator('.assignment-form select')
  await selects.first().selectOption({ label: bills[2] + ' · ' + batch.sourceBatchNo })
  await selects.last().selectOption({ label: '东片区' })
  await post(operator, '/area-assignments', () => button(operator, '确认补分').click())
  await lines.nth(2).getByText('待领件').waitFor()
  console.log('duplicate scan ignored, manual assignment complete')
  const courier = await staff('courier-chen', mobile)
  await courier.getByTestId('start-scan-btn').click()
  for (const bill of bills) {
    const input = courier.getByTestId('pickup-scan-input')
    await input.fill(bill)
    await post(courier, '/me/pickups', () => input.press('Enter'), 201)
    await row(courier, bill).getByRole('button', { name: '确认交给收件人' }).waitFor()
  }
  await courier.getByTestId('stop-scan-btn').click()
  await button(dispatcher, '刷新批次').click()
  await dispatcher.locator('[data-stage-count="delivering"]').getByText('配送中 3').waitFor()
  const progress = dispatcher.locator('.batch-progress')
  await progress.screenshot({ path: output + '/' + batch.sourceBatchNo + '-picked.png' })
  for (let i = 0; i < 3; i++) {
    const item = row(courier, bills[i])
    if (i === 2) {
      await button(dispatcher, '刷新批次').click()
      await dispatcher.getByText('已签收 2 / 3').waitFor()
      await progress.screenshot({ path: output + '/' + batch.sourceBatchNo + '-partial.png' })
      const denied = await post(courier, '/closures', () => courier.getByTestId('close-trip-btn').click(), 409)
      assert.equal(denied.code, 'TRIP_UNSETTLED_PARCELS')
      await item.getByLabel('签收类型').selectOption('FAMILY')
    }
    const result = await post(courier, '/delivery-results',
      () => button(item, i === 2 ? '确认代收' : '确认交给收件人').click())
    assert.equal(result.signType, i === 2 ? 'FAMILY' : 'SELF')
    await item.locator('.signoff-btn').waitFor({ state: 'detached' })
  }
  await post(courier, '/closures', () => courier.getByTestId('close-trip-btn').click())
  await button(dispatcher, '刷新批次').click()
  await dispatcher.getByText('已签收 3 / 3').waitFor()
  await progress.screenshot({ path: output + '/' + batch.sourceBatchNo + '-signed.png' })
  await button(progress.locator('li').last(), '逐票追溯').click()
  await dispatcher.locator('.inbound .lookup-result').getByText(bills[2], { exact: true }).first().waitFor()
  await recipient.goto('/recipient.html')
  if (login) {
    await post(recipient, '/recipient-auth/login', () => button(recipient, '以张先生登录').click())
  }
  await button(recipient, new RegExp(bills[2])).waitFor()
  assert.equal(await button(recipient, new RegExp(bills[1])).count(), 0)
  await button(recipient, new RegExp(bills[2])).click()
  await recipient.locator('.eta-panel').getByText(/家人代收/).waitFor()
  await recipient.locator('.v-timeline').getByText('家人代收', { exact: true }).waitFor()
  await recipient.locator('.eta-panel').screenshot({ path: output + '/' + batch.sourceBatchNo + '-receipt.png' })
  const billList = bills.map(bill => "'" + bill + "'").join(',')
  assert.equal(sql(`SELECT COUNT(*) FROM inbound_receipt r JOIN parcel p ON p.id=r.parcel_id
    JOIN sort_credit sc ON sc.receipt_id=r.id AND sc.void_event_id IS NULL
    WHERE p.waybill_no IN (${billList}) AND r.voided_at IS NULL`), '3')
  const fees = () => sql(`SELECT COUNT(*), COUNT(DISTINCT waybill_no), SUM(amount) FROM settlement_ledger
    WHERE waybill_no IN (${billList}) AND biz_type='DELIVERY_FEE'`)
  const deadline = Date.now() + 15000
  let ledger = fees()
  while (Number(ledger.split('\t')[0]) < 3 && Date.now() < deadline) {
    await new Promise(resolve => setTimeout(resolve, 300))
    ledger = fees()
  }
  assert.equal(ledger, '3\t3\t4.50')
  assert.deepEqual(pageErrors, [])
  console.log(batch.sourceBatchNo, 'signed 3/3, closure 409 then 200, family handover visible, 3 credits, 3 fees')
  for (const tab of [dispatcher, operator, courier]) await tab.context().close()
  return batch.id
}

try {
  const recipient = await page(mobile)
  assert.notEqual(await runBatch(recipient, true), await runBatch(recipient, false))
} finally {
  await browser.close()
}
