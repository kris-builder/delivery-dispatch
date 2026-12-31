// End-to-end verification for Refinement Acceptance Scenarios A, B, and C
// Runs against an isolated -SetupOnly Docker Compose demo project. No SQL writes.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { mkdirSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const project = process.env.LIVE_PROJECT
const envFile = process.env.LIVE_ENV
const playwright = process.env.LIVE_PLAYWRIGHT
const saveDocsScreens = process.env.SAVE_DOCS_SCREENS === '1'
const pageErrors = []
const output = 'logs/refinement-abc-screens'
mkdirSync(output, { recursive: true })

assert.match(project ?? '', /^delivery-interview-[a-z0-9-]{1,32}$/, 'Set LIVE_PROJECT')
assert.match(envFile ?? '', /^\.env\.demo(?:-[a-z0-9-]+)?$/, 'Set LIVE_ENV')

const config = new Map(readFileSync(envFile, 'utf8').split(/\r?\n/).filter(line => line.includes('='))
  .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]))
const password = config.get('DELIVERY_DEMO_TEMPORARY_PASSWORD')
const binding = `127.0.0.1:${config.get('WEB_HOST_PORT')}`
assert.ok(password, 'Missing DELIVERY_DEMO_TEMPORARY_PASSWORD in envFile')

const compose = ['compose', '-p', project, '-f', 'compose.demo.yaml', '--env-file', envFile]
function docker(args, input) {
  return execFileSync('docker', args, { input, encoding: 'utf8', timeout: 20000, stdio: ['pipe', 'pipe', 'pipe'] }).trim()
}
function sql(query) {
  return docker([...compose, 'exec', '-T', 'mysql', 'sh', '-c',
    'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --default-character-set=utf8mb4 -NB -u "$MYSQL_USER" "$MYSQL_DATABASE"'], query)
    .replaceAll('\r\n', '\n')
}
async function pollUntil(fn, timeoutMs = 15000, label = 'condition') {
  const deadline = Date.now() + timeoutMs
  let last
  while (Date.now() < deadline) {
    last = await fn()
    if (last.ok) return last.value
    await new Promise(resolve => setTimeout(resolve, 300))
  }
  throw new Error(`Poll timeout (${timeoutMs}ms) waiting for ${label}; last=${JSON.stringify(last)}`)
}

// A clearly labelled synthetic receipt, uploaded through the same file input as a real proof.
async function sampleReceipt(page, waybill) {
  const data = await page.evaluate(no => {
    const canvas = document.createElement('canvas')
    canvas.width = 660
    canvas.height = 450
    const ctx = canvas.getContext('2d')
    ctx.fillStyle = '#f1f6fb'
    ctx.fillRect(0, 0, 660, 450)
    ctx.fillStyle = '#124c47'
    ctx.fillRect(0, 0, 660, 106)
    ctx.fillStyle = 'white'
    ctx.font = 'bold 44px sans-serif'
    ctx.fillText('交付回执', 36, 70)
    ctx.font = '32px sans-serif'
    ctx.fillText('合成样例', 486, 68)
    ctx.fillStyle = '#172a40'
    ctx.font = 'bold 48px monospace'
    ctx.fillText(no, 36, 210, 585)
    ctx.font = '40px sans-serif'
    ctx.fillText('上门配送  ·  家人代收', 36, 304)
    ctx.font = '30px sans-serif'
    ctx.fillText('仅用于测试凭证上传和查验', 36, 397)
    return canvas.toDataURL().split(',')[1]
  }, waybill)
  return { name: 'synthetic-proof.png', mimeType: 'image/png', buffer: Buffer.from(data, 'base64') }
}

const { chromium } = await import(playwright ? pathToFileURL(resolve(playwright)).href : 'playwright')
const launchOpts = { headless: true }
if (process.env.LIVE_CHANNEL) launchOpts.channel = process.env.LIVE_CHANNEL
const browser = await chromium.launch(launchOpts)
const mobile = { width: 390, height: 844 }
const desktop = { width: 1440, height: 900 }
const button = (page, name) => page.getByRole('button', { name, exact: typeof name === 'string' })
const field = (page, name) => page.getByLabel(name, { exact: true })
const row = (page, waybill) => page.locator('.parcel-list li').filter({ hasText: waybill })

async function newTab(viewport) {
  const context = await browser.newContext({ baseURL: `http://${binding}`, viewport })
  const tab = await context.newPage()
  tab.setDefaultTimeout(15000)
  tab.on('pageerror', error => pageErrors.push(error.message))
  return tab
}

async function waitPost(tab, pathSuffix, run, expectedStatus = 200) {
  const [response] = await Promise.all([
    tab.waitForResponse(res => res.request().method() === 'POST' && new URL(res.url()).pathname.endsWith(pathSuffix)),
    run(),
  ])
  const data = await response.json().catch(() => ({}))
  assert.equal(response.status(), expectedStatus, `${pathSuffix} expected ${expectedStatus}, got ${response.status()} ${JSON.stringify(data)}`)
  return data
}

async function loginStaff(account, viewport) {
  const tab = await newTab(viewport)
  await tab.goto('/')
  await field(tab, '登录名').fill(account)
  await field(tab, '密码').fill(password)
  await waitPost(tab, '/employee-auth/login', () => button(tab, '登录').click())
  return tab
}

// 带幂等键的直接 API 写入（用于重复回库等无法经 UI 复扫的场景）。
async function postKey(tab, path, data, expected, key) {
  const csrf = await tab.request.get('/api/v1/auth/csrf')
  assert.equal(csrf.status(), 200)
  const { headerName, token } = await csrf.json()
  const response = await tab.request.post(path, { data, headers: { [headerName]: token, 'Idempotency-Key': key } })
  const body = await response.json().catch(() => ({}))
  assert.equal(response.status(), expected, `${path} expected ${expected}, got ${response.status()} ${JSON.stringify(body)}`)
  return body
}

async function createAndScanLiveBatch(dispatcher, operator) {
  await button(dispatcher, '入站批次').click()
  const batch = await waitPost(dispatcher, '/inbound-batches/live',
    () => button(dispatcher, '接收新预报（3 票）').click(), 201)
  assert.equal(batch.receivedCount, 0)
  const bills = batch.expected.map(line => line.waybillNo)
  assert.equal(bills.length, 3)

  await operator.locator('#op-scan').getByRole('button', { name: '刷新批次', exact: true }).click()
  await operator.locator('.inbound > label select').selectOption({ label: batch.sourceBatchNo })
  const lines = operator.locator('.batch-lines li')
  await lines.filter({ hasText: bills[0] }).waitFor()
  await button(operator, '开始扫码').click()
  for (const [step, idx] of [0, 1, 0, 2].entries()) {
    await waitPost(operator, '/receipts', () => button(lines.filter({ hasText: bills[idx] }), '扫码').click(),
      step === 2 ? 200 : 201)
  }
  await lines.nth(2).getByText('待补分').waitFor()
  await button(operator, '退出扫码').click()

  const auxDetails = operator.locator('#op-aux')
  if ((await auxDetails.getAttribute('open')) === null) {
    await operator.locator('#op-aux summary').click()
  }
  await button(operator, '刷新待分区').click()
  const selects = operator.locator('.assignment-form select')
  await selects.first().selectOption({ label: bills[2] + ' · ' + batch.sourceBatchNo })
  await selects.last().selectOption({ label: '东片区' })
  await waitPost(operator, '/area-assignments', () => button(operator, '确认补分').click())
  await lines.nth(2).getByText('待领件').waitFor()
  return { batch, bills }
}

async function courierPickupAll(courier, bills) {
  await button(courier, '刷新').click()
  await courier.getByTestId('start-scan-btn').click()
  for (const bill of bills) {
    const input = courier.getByTestId('pickup-scan-input')
    await input.fill(bill)
    await waitPost(courier, '/me/pickups', () => input.press('Enter'), 201)
    await row(courier, bill).getByRole('button', { name: '确认送达' }).waitFor()
  }
  await courier.getByTestId('stop-scan-btn').click()
}

function deliveredFacts(billList) {
  return sql(`SELECT COUNT(*), COUNT(DISTINCT p.waybill_no)
    FROM delivery_action d JOIN parcel p ON p.id=d.parcel_id
    JOIN custody_handover h ON h.event_id=d.event_id
    WHERE p.waybill_no IN (${billList}) AND d.row_kind='RESULT' AND d.action_kind='DELIVERED_TO_RECIPIENT'
      AND h.from_kind='WORKER' AND h.from_employee_id IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM delivery_action n WHERE n.row_kind='RESULT' AND n.supersedes_action_id=d.id)`)
}

const evidence = { scenarioA: {}, scenarioB: {}, scenarioC: {} }

try {
  // Verify transport mode in container
  const transportMode = docker([...compose, 'exec', '-T', 'backend', 'sh', '-c', 'echo "${DELIVERY_ROCKETMQ_TRANSPORT:-local-in-process}"'])
  evidence.scenarioC.transport = transportMode || 'LocalRocketMqTransport (in-process)'

  const dispatcher = await loginStaff('dispatcher-zhou', desktop)
  const operator = await loginStaff('operator-xu', mobile)
  const courier = await loginStaff('courier-chen', mobile)

  // =========================================================================
  // SCENARIO A: Live new batch normal signoff + synthetic proof + ownership
  // =========================================================================
  const batchA = await createAndScanLiveBatch(dispatcher, operator)
  evidence.scenarioA.batchNo = batchA.batch.sourceBatchNo
  evidence.scenarioA.waybills = batchA.bills

  await courierPickupAll(courier, batchA.bills)

  // Sign first 2 parcels as SELF -> 1 remaining, no manual closure button exists.
  for (let i = 0; i < 2; i++) {
    const item = row(courier, batchA.bills[i])
    const res = await waitPost(courier, '/delivery-results', () => button(item, '确认送达').click())
    assert.equal(res.signType, 'SELF')
    await item.locator('.signoff-btn').waitFor({ state: 'detached' })
  }
  assert.equal(await courier.getByTestId('close-trip-btn').count(), 0)
  await courier.getByTestId('picked-up-count').getByText('1', { exact: true }).waitFor()

  // Upload synthetic PNG proof on 3rd parcel & sign as FAMILY -> auto-closes, 0 remaining, processed still visible.
  const itemA3 = row(courier, batchA.bills[2])
  await itemA3.getByText('代收或加凭证').click()
  const proofSample = await sampleReceipt(courier, batchA.bills[2])
  const uploadRes = await waitPost(courier, '/proof', async () => {
    await itemA3.locator('input[type="file"]').setInputFiles(proofSample)
  }, 200)
  assert.ok(uploadRes.objectKey)
  evidence.scenarioA.proofObjectKey = uploadRes.objectKey
  await itemA3.getByLabel('签收类型').selectOption('FAMILY')
  const signA3 = await waitPost(courier, '/delivery-results', () => button(itemA3, '确认代收').click())
  assert.equal(signA3.signType, 'FAMILY')
  const parcelA3Id = signA3.parcelId
  await courier.getByTestId('trip-empty').waitFor()
  evidence.scenarioA.courierQueueCleared = true

  // Dispatcher verifies 3/3 and cross-role trace
  await button(dispatcher, '刷新批次').click()
  await dispatcher.getByText('已签收 3 / 3').waitFor()
  await button(dispatcher.locator('.batch-lines li').last(), '逐票追溯').click()
  await dispatcher.locator('.inbound [data-testid="staff-parcel-detail"]').waitFor()
  await dispatcher.locator('.inbound .lookup-result').getByText(batchA.bills[2], { exact: true }).first().waitFor()
  await dispatcher.locator('#console-inbound').screenshot({ path: output + '/scenario-a-cross-role-trace.png' })
  if (saveDocsScreens) {
    await dispatcher.locator('#console-inbound').screenshot({ path: 'docs/screenshots/21-live-cross-role-trace.png' })
  }

  // Dispatcher follows the actual staff proof link; a new unauthenticated browser cannot.
  const outcome = dispatcher.locator('.inbound [data-testid="staff-parcel-detail"] .outcome-panel')
  await outcome.getByText('家人代收').waitFor()
  const proofLink = outcome.getByRole('link', { name: '查看签收凭证' })
  await proofLink.waitFor()
  const proofLinkHref = await proofLink.getAttribute('href')
  assert.equal(proofLinkHref, '/api/v1/staff/parcels/' + parcelA3Id + '/proof')
  const staffProof = await dispatcher.request.get(proofLinkHref)
  assert.equal(staffProof.status(), 200)
  assert.match(staffProof.headers()['content-type'] ?? '', /image\//)
  const staffBytes = await staffProof.body()
  assert.deepEqual(staffBytes, proofSample.buffer)
  evidence.scenarioA.staffProofHttp = staffProof.status()
  evidence.scenarioA.proofLinkHref = proofLinkHref
  evidence.scenarioA.proofBytes = staffBytes.length
  await outcome.screenshot({ path: output + '/scenario-a-staff-proof.png' })

  const anonymous = await newTab(mobile)
  assert.equal((await anonymous.request.get(proofLinkHref)).status(), 401)
  assert.equal((await anonymous.request.get('/recipient.html')).status(), 404)
  await anonymous.context().close()

  // Verify physical results: 3 valid sort credits and 3 distinct courier deliveries.
  const billListA = batchA.bills.map(b => `'${b}'`).join(',')
  const creditsA = sql(`SELECT COUNT(*) FROM inbound_receipt r JOIN parcel p ON p.id=r.parcel_id
    WHERE r.credited_employee_id IS NOT NULL AND r.credit_void_event_id IS NULL AND p.waybill_no IN (${billListA}) AND r.voided_at IS NULL`)
  assert.equal(creditsA, '3')
  const deliveriesA = deliveredFacts(billListA)
  assert.equal(deliveriesA, '3\t3')
  evidence.scenarioA.sortCreditsSql = creditsA
  evidence.scenarioA.deliveryFactsSql = deliveriesA
  console.log('SCENARIO A PASSED:', JSON.stringify(evidence.scenarioA))

  // =========================================================================
  // SCENARIO B: Delivery failure -> Station return -> 2/3 delivery facts only
  // =========================================================================
  const batchB = await createAndScanLiveBatch(dispatcher, operator)
  evidence.scenarioB.batchNo = batchB.batch.sourceBatchNo
  evidence.scenarioB.waybills = batchB.bills

  await courierPickupAll(courier, batchB.bills)

  // Select the future return, hide it, then sign only the matching parcel.
  const filter = courier.getByLabel('按地址或运单号筛选待送件')
  await courier.getByTestId('toggle-batch-mode').click()
  await courier.getByLabel('选择 ' + batchB.bills[2], { exact: true }).check()
  await filter.fill(batchB.bills[0])
  await courier.getByLabel('选择 ' + batchB.bills[0], { exact: true }).check()
  const signed = await waitPost(courier, '/delivery-signoffs/batch', () => courier.getByTestId('batch-signoff-btn').click())
  assert.equal(signed.succeeded.length, 1)
  assert.deepEqual(signed.failed, [])
  await filter.clear()
  await courier.getByTestId('toggle-batch-mode').click()
  const second = row(courier, batchB.bills[1])
  await waitPost(courier, '/delivery-results', () => button(second, '确认送达').click())
  await second.locator('.signoff-btn').waitFor({ state: 'detached' })

  // Register delivery blocked on 3rd parcel (new model: still held by courier, OUT_FOR_DELIVERY)
  const itemB3 = row(courier, batchB.bills[2])
  await button(itemB3, '登记受阻').click()
  await itemB3.getByLabel('受阻原因').selectOption('RECIPIENT_UNREACHABLE')
  const failB3 = await waitPost(courier, '/delivery-attempts', () => button(itemB3, '确认登记受阻').click())
  assert.equal(failB3.parcelStage, 'OUT_FOR_DELIVERY')
  assert.equal(failB3.holderKind, 'WORKER')
  evidence.scenarioB.afterFailStage = `${failB3.parcelStage}/${failB3.holderKind}`

  // A blocked item is not a completed delivery.
  const billListB = batchB.bills.map(b => `'${b}'`).join(',')
  assert.equal(deliveredFacts(billListB), '2\t2')

  // Courier self-scan problem return for 3rd parcel (one-step load return, no operator station-returns).
  await courier.getByTestId('start-load-return-btn').click()
  await courier.getByTestId('pickup-scan-input').fill(batchB.bills[2])
  const retRes = await waitPost(courier, '/me/load-returns', () => courier.getByTestId('pickup-scan-submit').click())
  assert.equal(retRes.status, 'LOAD_RETURNED')
  assert.equal(retRes.parcelStage, 'IN_STATION')
  assert.equal(retRes.holderKind, 'NETWORK')
  assert.equal(retRes.restorable, false, '问题回库未解决前不可再领')
  assert.equal(retRes.reasonCode, 'RECIPIENT_UNREACHABLE')
  evidence.scenarioB.afterReturnStage = `${retRes.parcelStage}/${retRes.holderKind}`

  // Duplicate new-key return is a neutral 200 ALREADY_LOAD_RETURNED and creates NO second handover event.
  const dupRes = await postKey(courier, '/api/v1/staff/me/load-returns',
    { waybillNo: batchB.bills[2], reasonCode: 'RECIPIENT_UNREACHABLE' }, 200, randomUUID())
  assert.equal(dupRes.status, 'ALREADY_LOAD_RETURNED')
  const returnEventCount = sql(`SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id
    WHERE p.waybill_no='${batchB.bills[2]}' AND e.event_type='COURIER_LOAD_RETURNED'`)
  assert.equal(returnEventCount, '1')
  evidence.scenarioB.duplicateReturnBlocked = `200 ALREADY_LOAD_RETURNED (events=${returnEventCount})`

  // Dispatcher verifies Batch B stats: 已签收 2 / 3, 待领件 0, 配送中 0, 待返站 0, 网点已收回 0, 在站待处理 1
  await button(dispatcher, '刷新批次').click()
  await dispatcher.getByText('已签收 2 / 3').waitFor()
  await dispatcher.locator('[data-stage-count="ready"]').getByText('待领件 0').waitFor()
  await dispatcher.locator('[data-stage-count="delivering"]').getByText('配送中 0').waitFor()
  assert.equal(await dispatcher.locator('[data-stage-count="pendingReturn"]').count(), 0, '零历史待返站不占常规徽标')
  await dispatcher.locator('[data-stage-count="stationReturned"]').getByText('网点已收回 0').waitFor()
  await dispatcher.locator('[data-stage-count="inStation"]').getByText('在站待处理 1').waitFor()
  await button(dispatcher.locator('.batch-lines li').last(), '逐票追溯').click()
  await dispatcher.locator('.inbound [data-testid="staff-parcel-detail"]').getByText(/在站待领/).waitFor()
  await dispatcher.locator('.inbound [data-testid="staff-parcel-detail"]').getByRole('region', { name: '保管与异常追溯' }).getByText('配送员已回交网点', { exact: true }).waitFor()
  evidence.scenarioB.staffSeesLoadReturned = true
  await dispatcher.locator('#console-inbound').screenshot({ path: output + '/scenario-b-load-returned.png' })
  if (saveDocsScreens) {
    await dispatcher.locator('#console-inbound').screenshot({ path: 'docs/screenshots/22-load-returned.png' })
  }

  // Courier workbench shows 0 held after self-scan problem return.
  await button(courier, '刷新').click()
  await courier.getByTestId('trip-empty').waitFor()

  // The return changes custody, not the completed delivery count.
  const deliveriesBAfterReturn = deliveredFacts(billListB)
  assert.equal(deliveriesBAfterReturn, '2\t2')
  evidence.scenarioB.deliveryFactsSql = deliveriesBAfterReturn
  console.log('SCENARIO B PASSED:', JSON.stringify(evidence.scenarioB))

  // =========================================================================
  // SCENARIO C: Pause Outbox -> Signoff -> Verify backlog -> Resume -> Redeliver -> Dedup
  // =========================================================================
  const batchC = await createAndScanLiveBatch(dispatcher, operator)
  evidence.scenarioC.batchNo = batchC.batch.sourceBatchNo
  const billC1 = batchC.bills[0]
  evidence.scenarioC.waybill = billC1

  await courierPickupAll(courier, [billC1])

  // Navigate dispatcher to Tech Observability & Drill and pause instance Outbox relay
  await dispatcher.goto('/?view=observability')
  try {
    const pauseBtn = button(dispatcher, '暂停本实例 Outbox 投递')
    await pauseBtn.waitFor()
    await waitPost(dispatcher, '/mq/relay/pause', () => pauseBtn.click(), 200)
    await dispatcher.getByText('本实例 Outbox 投递已暂停').first().waitFor()

    // Courier signs billC1 while Outbox relay is paused
    const itemC1 = row(courier, billC1)
    await waitPost(courier, '/delivery-results', () => button(itemC1, '确认送达').click(), 200)

    // Verify the delivery fact commits with the queued event, independently of consumption.
    const outboxRow = sql(`SELECT id, status FROM outbox_event WHERE waybill_no='${billC1}' AND event_type='PARCEL_DELIVERED' ORDER BY id DESC LIMIT 1`)
    const [outboxId, outboxStatus] = outboxRow.split('\t')
    assert.ok(outboxId, 'Expected outbox_event row for ' + billC1)
    assert.equal(outboxStatus, 'PENDING')
    const deliveryWhilePaused = deliveredFacts(`'${billC1}'`)
    assert.equal(deliveryWhilePaused, '1\t1')
    assert.equal(sql(`SELECT COUNT(*) FROM mq_consume_dedup WHERE biz_key='outbox:${outboxId}'`), '0')
    evidence.scenarioC.outboxId = outboxId
    evidence.scenarioC.whilePaused = { outboxStatus, deliveryFacts: deliveryWhilePaused }

    // Resume Outbox relay via UI button
    const resumeBtn = button(dispatcher, '恢复投递')
    await resumeBtn.waitFor()
    const resumed = await waitPost(dispatcher, '/mq/relay/resume', () => resumeBtn.click(), 200)
    assert.equal(resumed.paused, false)

    const outboxAfterResume = await pollUntil(() => {
      const val = sql(`SELECT o.status, m.consume_status, m.attempt_count
        FROM outbox_event o JOIN mq_consume_dedup m ON m.biz_key=CONCAT('outbox:', o.id) WHERE o.id=${outboxId}`)
      return { ok: val === 'SENT\tDONE\t1', value: val }
    }, 15000, 'Scenario C outbox acknowledged once')
    evidence.scenarioC.afterResume = { relayedCount: resumed.relayedCount, outboxSql: outboxAfterResume }

    // Controlled redelivery of the exact same outbox event via UI button
    await button(dispatcher, '立即刷新').click()
    const outboxTr = dispatcher.locator('tr').filter({ hasText: billC1 }).filter({ hasText: 'PARCEL_DELIVERED' }).first()
    await outboxTr.waitFor()
    const redelivered = await waitPost(dispatcher, `/mq/outbox/${outboxId}/redeliver`,
      () => button(outboxTr, '重复投递验幂等').click(), 200)
    assert.equal(redelivered.consumeResult, 'DONE')

    const dedupStatus = sql(`SELECT consume_status, attempt_count FROM mq_consume_dedup WHERE biz_key='outbox:${outboxId}'`)
    assert.equal(dedupStatus, 'DONE\t1')
    const deliveryAfterRedeliver = deliveredFacts(`'${billC1}'`)
    assert.equal(deliveryAfterRedeliver, deliveryWhilePaused)
    const retention = sql(`SELECT event_type, status FROM outbox_event WHERE waybill_no='${billC1}'
      AND event_type IN ('RETENTION_CHECK_6H','RETENTION_CHECK_24H') ORDER BY delay_seconds`)
    assert.equal(retention, 'RETENTION_CHECK_6H\tPENDING\nRETENTION_CHECK_24H\tPENDING', '延期检查不得提前消费')
    evidence.scenarioC.afterRedeliver = { consumeResult: redelivered.consumeResult, dedupSql: dedupStatus, deliveryFacts: deliveryAfterRedeliver, retention }
    await dispatcher.screenshot({ path: output + '/scenario-c-outbox-recovery.png' })
  } finally {
    // Always ensure Outbox relay is resumed before exit
    const resumeBtn = button(dispatcher, '恢复投递')
    if (await resumeBtn.isVisible().catch(() => false)) {
      await waitPost(dispatcher, '/mq/relay/resume', () => resumeBtn.click(), 200)
    }
  }

  // Courier workbench no longer holds the signed parcel.
  await button(courier, '刷新').click()
  await courier.getByTestId('trip-empty').waitFor()

  evidence.scenarioC.pendingDueNow = sql(`SELECT COUNT(*) FROM outbox_event WHERE status='PENDING' AND deliver_after <= NOW()`)
  assert.deepEqual(pageErrors, [], 'Page errors detected: ' + pageErrors.join('; '))
  console.log('SCENARIO C PASSED:', JSON.stringify(evidence.scenarioC))
  console.log('ALL A/B/C EVIDENCE:', JSON.stringify(evidence, null, 2))
} finally {
  await browser.close()
}
