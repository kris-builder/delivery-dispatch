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

const evidence = { scenarioA: {}, scenarioB: {}, scenarioC: {} }

try {
  // Verify transport mode in container
  const transportMode = docker([...compose, 'exec', '-T', 'backend', 'sh', '-c', 'echo "${DELIVERY_ROCKETMQ_TRANSPORT:-local-in-process}"'])
  evidence.scenarioC.transport = transportMode || 'LocalRocketMqTransport (in-process)'

  const dispatcher = await loginStaff('dispatcher-zhou', desktop)
  const operator = await loginStaff('operator-xu', mobile)
  const courier = await loginStaff('courier-chen', mobile)
  const zhang = await newTab(mobile)
  const li = await newTab(mobile)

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
  evidence.scenarioA.autoSettled = true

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

  // Recipient Zhang sees 3rd parcel FAMILY signoff & can download proof; cannot see 2nd parcel; Li gets 404 on Zhang's proof
  await zhang.goto('/recipient.html')
  await waitPost(zhang, '/recipient-auth/login', () => button(zhang, '以张先生登录').click())
  await button(zhang, new RegExp(batchA.bills[2])).waitFor()
  assert.equal(await button(zhang, new RegExp(batchA.bills[1])).count(), 0)
  await button(zhang, new RegExp(batchA.bills[2])).click()
  await zhang.locator('.outcome-panel').getByText(/家人代收/).waitFor()
  const proofLink = zhang.locator('.outcome-panel a', { hasText: '查看签收凭证' })
  await proofLink.waitFor()
  const proofLinkHref = await proofLink.getAttribute('href')
  assert.ok(proofLinkHref, '凭证查看链接应存在')
  // 跟随实际链接：本人获取到与上传一致的正确图片（不再依赖已移除的预览组件）。
  const zhangProofResp = await zhang.request.get(proofLinkHref)
  assert.equal(zhangProofResp.status(), 200)
  assert.match(zhangProofResp.headers()['content-type'] ?? '', /image\//)
  const zhangProofBytes = await zhangProofResp.body()
  assert.deepEqual(zhangProofBytes, proofSample.buffer, '本人通过链接获取的凭证应与上传样例完全一致')
  evidence.scenarioA.zhangProofHttp = zhangProofResp.status()
  evidence.scenarioA.proofLinkHref = proofLinkHref
  evidence.scenarioA.proofBytes = zhangProofBytes.length
  await zhang.locator('.toast').first().waitFor({ state: 'hidden' })
  assert.equal(await zhang.getByText(/100\*+0101/).count(), 1, '详情页仅展示一次收件人信息')
  await zhang.screenshot({ path: output + '/scenario-a-recipient-proof.png' })
  if (saveDocsScreens) {
    await zhang.screenshot({ path: 'docs/screenshots/23-recipient-family-proof.png' })
  }

  await li.goto('/recipient.html')
  await waitPost(li, '/recipient-auth/login', () => button(li, '以李女士登录').click())
  // 他人跟随同一实际链接获取凭证被拒（404）。
  const liProofDenied = await li.request.get(proofLinkHref)
  assert.equal(liProofDenied.status(), 404)
  evidence.scenarioA.liProofCrossDeniedHttp = liProofDenied.status()

  // Verify SQL: 3 valid sort credits & 3 DELIVERY_FEE entries totaling 4.50
  const billListA = batchA.bills.map(b => `'${b}'`).join(',')
  const creditsA = sql(`SELECT COUNT(*) FROM inbound_receipt r JOIN parcel p ON p.id=r.parcel_id
    JOIN sort_credit sc ON sc.receipt_id=r.id AND sc.void_event_id IS NULL
    WHERE p.waybill_no IN (${billListA}) AND r.voided_at IS NULL`)
  assert.equal(creditsA, '3')
  const ledgerA = await pollUntil(() => {
    const val = sql(`SELECT COUNT(*), COUNT(DISTINCT waybill_no), SUM(amount) FROM settlement_ledger
      WHERE waybill_no IN (${billListA}) AND biz_type='DELIVERY_FEE'`)
    return { ok: val === '3\t3\t4.50', value: val }
  }, 15000, 'Scenario A 3 delivery fees')
  evidence.scenarioA.sortCreditsSql = creditsA
  evidence.scenarioA.ledgerSql = ledgerA
  console.log('SCENARIO A PASSED:', JSON.stringify(evidence.scenarioA))

  // =========================================================================
  // SCENARIO B: Delivery failure -> Station return -> 2/3 stats & 2 fees only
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

  // Wait briefly & verify NO 3rd fee exists
  const billListB = batchB.bills.map(b => `'${b}'`).join(',')
  const ledgerBBeforeReturn = await pollUntil(() => {
    const val = sql(`SELECT COUNT(*), COUNT(DISTINCT waybill_no), COALESCE(SUM(amount), 0) FROM settlement_ledger
      WHERE waybill_no IN (${billListB}) AND biz_type='DELIVERY_FEE'`)
    return { ok: val === '2\t2\t3.00', value: val }
  }, 15000, 'Scenario B 2 fees before return')
  assert.equal(ledgerBBeforeReturn, '2\t2\t3.00')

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

  // Recipient Zhang verifies timeline shows load return (not delivered, not the retired station-return wording)
  await zhang.goto('/recipient.html')
  await button(zhang, new RegExp(batchB.bills[2])).waitFor()
  await button(zhang, new RegExp(batchB.bills[2])).click()
  await zhang.locator('.h-stepper').getByText('已回库').waitFor()
  evidence.scenarioB.recipientSeesLoadReturned = true

  // Dispatcher verifies Batch B stats: 已签收 2 / 3, 待领件 0, 配送中 0, 待返站 0, 网点已收回 0, 在站待处理 1
  await button(dispatcher, '刷新批次').click()
  await dispatcher.getByText('已签收 2 / 3').waitFor()
  await dispatcher.locator('[data-stage-count="ready"]').getByText('待领件 0').waitFor()
  await dispatcher.locator('[data-stage-count="delivering"]').getByText('配送中 0').waitFor()
  await dispatcher.locator('[data-stage-count="pendingReturn"]').getByText('待返站 0').waitFor()
  await dispatcher.locator('[data-stage-count="stationReturned"]').getByText('网点已收回 0').waitFor()
  await dispatcher.locator('[data-stage-count="inStation"]').getByText('在站待处理 1').waitFor()
  await button(dispatcher.locator('.batch-lines li').last(), '逐票追溯').click()
  await dispatcher.locator('.inbound [data-testid="staff-parcel-detail"]').getByText(/在站待领/).waitFor()
  await dispatcher.locator('#console-inbound').screenshot({ path: output + '/scenario-b-load-returned.png' })
  if (saveDocsScreens) {
    await dispatcher.locator('#console-inbound').screenshot({ path: 'docs/screenshots/22-load-returned.png' })
  }

  // Courier workbench shows 0 held after self-scan problem return.
  await button(courier, '刷新').click()
  await courier.getByTestId('trip-empty').waitFor()

  // Confirm still ONLY 2 delivery fees for Batch B (problem return does not settle)
  const ledgerBAfterReturn = sql(`SELECT COUNT(*), COUNT(DISTINCT waybill_no), SUM(amount) FROM settlement_ledger
    WHERE waybill_no IN (${billListB}) AND biz_type='DELIVERY_FEE'`)
  assert.equal(ledgerBAfterReturn, '2\t2\t3.00')
  evidence.scenarioB.ledgerSql = ledgerBAfterReturn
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

    // Verify fulfillment committed, outbox_event PENDING, and 0 delivery fees so far
    const outboxRow = sql(`SELECT id, status FROM outbox_event WHERE waybill_no='${billC1}' AND event_type='PARCEL_DELIVERED' ORDER BY id DESC LIMIT 1`)
    const [outboxId, outboxStatus] = outboxRow.split('\t')
    assert.ok(outboxId, 'Expected outbox_event row for ' + billC1)
    assert.equal(outboxStatus, 'PENDING')
    const feeWhilePaused = sql(`SELECT COUNT(*) FROM settlement_ledger WHERE waybill_no='${billC1}' AND biz_type='DELIVERY_FEE'`)
    assert.equal(feeWhilePaused, '0')
    evidence.scenarioC.outboxId = outboxId
    evidence.scenarioC.whilePaused = { outboxStatus, feeCount: feeWhilePaused }

    // Resume Outbox relay via UI button
    const resumeBtn = button(dispatcher, '恢复投递')
    await resumeBtn.waitFor()
    const resumed = await waitPost(dispatcher, '/mq/relay/resume', () => resumeBtn.click(), 200)
    assert.equal(resumed.paused, false)

    // Poll until 1 fee is accrued
    const feeAfterResume = await pollUntil(() => {
      const val = sql(`SELECT COUNT(*), SUM(amount) FROM settlement_ledger WHERE waybill_no='${billC1}' AND biz_type='DELIVERY_FEE'`)
      return { ok: val === '1\t1.50', value: val }
    }, 15000, 'Scenario C fee after resume')
    evidence.scenarioC.afterResume = { relayedCount: resumed.relayedCount, feeSql: feeAfterResume }
    assert.equal(sql(`SELECT status FROM outbox_event WHERE id=${outboxId}`), 'SENT')

    // Controlled redelivery of the exact same outbox event via UI button
    await button(dispatcher, '立即刷新').click()
    const outboxTr = dispatcher.locator('tr').filter({ hasText: billC1 }).filter({ hasText: 'PARCEL_DELIVERED' }).first()
    await outboxTr.waitFor()
    const redelivered = await waitPost(dispatcher, `/mq/outbox/${outboxId}/redeliver`,
      () => button(outboxTr, '重复投递验幂等').click(), 200)
    assert.equal(redelivered.deliveryFeeCount, 1)
    assert.equal(redelivered.consumeResult, 'DONE')

    const dedupStatus = sql(`SELECT consume_status, attempt_count FROM mq_consume_dedup WHERE biz_key='outbox:${outboxId}'`)
    assert.equal(dedupStatus, 'DONE\t1')
    const feeAfterRedeliver = sql(`SELECT COUNT(*), SUM(amount) FROM settlement_ledger WHERE waybill_no='${billC1}' AND biz_type='DELIVERY_FEE'`)
    assert.equal(feeAfterRedeliver, '1\t1.50')
    evidence.scenarioC.afterRedeliver = { consumeResult: redelivered.consumeResult, dedupSql: dedupStatus, feeSql: feeAfterRedeliver }
    await dispatcher.screenshot({ path: output + '/scenario-c-outbox-recovery.png' })
  } finally {
    // Always ensure Outbox relay is resumed before exit
    const resumeBtn = button(dispatcher, '恢复投递')
    if (await resumeBtn.isVisible().catch(() => false)) {
      await waitPost(dispatcher, '/mq/relay/resume', () => resumeBtn.click(), 200)
    }
  }

  // Courier workbench is already auto-settled after billC1 signoff.
  await button(courier, '刷新').click()
  await courier.getByTestId('trip-empty').waitFor()

  evidence.scenarioC.pendingDueNow = sql(`SELECT COUNT(*) FROM outbox_event WHERE status='PENDING' AND deliver_after <= NOW()`)
  assert.deepEqual(pageErrors, [], 'Page errors detected: ' + pageErrors.join('; '))
  console.log('SCENARIO C PASSED:', JSON.stringify(evidence.scenarioC))
  console.log('ALL A/B/C EVIDENCE:', JSON.stringify(evidence, null, 2))
} finally {
  await browser.close()
}
