import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const project = process.env.E_RETURN_PROJECT ?? 'delivery-interview-e'
const envFile = process.env.E_RETURN_ENV ?? '.env.demo'
const output = resolve(process.env.E_RETURN_OUTPUT ?? 'logs/interview-e')
const playwright = process.env.E_RETURN_PLAYWRIGHT
const [signed, target, other] = ['002', '003', '004'].map(suffix => `000726080${suffix}`)
const overviewPath = '/api/v1/staff/dashboard/overview'
const returnPath = '/api/v1/staff/station-returns'
const checks = { browserVersion: '', http: [], mysql: {}, layouts: [], pendingCounts: [], support: [], ready: false }
const pageErrors = []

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

function snapshot(label) {
  const facts = sql(`
    SELECT p.waybill_no,p.stage,p.holder_kind,COALESCE(u.code,'-'),COALESCE(w.worker_no,'-'),
           p.version,t.status,COALESCE(tp.outcome,'-'),COALESCE(tp.closed_event_id,0),
           (SELECT COUNT(*) FROM delivery_attempt a WHERE a.parcel_id=p.id AND a.counts_as_attempt),
           (SELECT COUNT(*) FROM parcel_event e WHERE e.parcel_id=p.id AND e.event_type='STATION_RETURN_RECEIVED')
    FROM parcel p JOIN trip_parcel tp ON tp.parcel_id=p.id JOIN delivery_trip t ON t.id=tp.trip_id
    LEFT JOIN org_unit u ON u.id=p.holder_unit_id LEFT JOIN worker_profile w ON w.id=p.holder_worker_id
    WHERE p.waybill_no IN ('${signed}','${target}','${other}') ORDER BY p.waybill_no;
    SELECT event_type,occurred_at,COALESCE(c.from_kind,'-'),COALESCE(c.to_kind,'-'),
           (o.committed_at IS NOT NULL),e.id
    FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id JOIN operation_receipt o ON o.id=e.operation_receipt_id
    LEFT JOIN custody_handover c ON c.event_id=e.id WHERE p.waybill_no='${target}' ORDER BY occurred_at,e.id;
    SELECT command,COUNT(*) FROM operation_receipt
    WHERE command IN ('STATION_RETURN_RECEIVED','COURIER_TRIP_CLOSURE') GROUP BY command ORDER BY command;
  `)
  checks.mysql[label] = facts
  return facts
}

const hash = value => value ? createHash('sha256').update(value).digest('hex').slice(0, 12) : null
function record(label, response, expected, key) {
  const headers = response.headers()
  const entry = { label, status: response.status(), request: hash(headers['x-request-id']), trace: hash(headers['x-trace-id']), key: hash(key) }
  checks.http.push(entry)
  assert.equal(response.status(), expected, label)
  return entry
}

checks.mysql.server = sql('SELECT DATABASE(), @@version, @@time_zone;')
assert.match(checks.mysql.server, new RegExp(`^delivery_demo_${instance}\\t8\\.4\\..*\\t\\+08:00$`))
assert.equal(sql(`SELECT COUNT(*) FROM parcel; SELECT COUNT(*) FROM parcel WHERE
  (waybill_no='${signed}' AND stage='OUT_FOR_DELIVERY') OR
  (waybill_no IN ('${target}','${other}') AND stage='PENDING_STATION_RETURN');`), '8\n3', 'Run against a fresh seeded scenario')
assert.equal(sql(`SELECT reason_code FROM delivery_attempt a JOIN parcel p ON p.id=a.parcel_id
  WHERE p.waybill_no='${target}' AND a.counts_as_attempt;`), 'RECIPIENT_UNREACHABLE')
snapshot('seed')

const { chromium } = await import(playwright ? pathToFileURL(resolve(playwright)).href : 'playwright')
const browser = await chromium.launch({ channel: process.env.E_RETURN_CHANNEL || undefined })
checks.browserVersion = browser.version()
mkdirSync(output, { recursive: true })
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

async function action(page, label, path, run, expected = 200, method = 'POST') {
  const waiting = page.waitForResponse(response => response.request().method() === method &&
    new URL(response.url()).pathname.endsWith(path), { timeout: 25000 })
  const [response] = await Promise.all([waiting, run()])
  const entry = record(label, response, expected, response.request().headers()['idempotency-key'])
  if (expected >= 400) entry.code = (await response.json()).code
  return response
}

async function post(page, label, path, data, expected, key) {
  const csrf = await page.request.get('/api/v1/auth/csrf')
  assert.equal(csrf.status(), 200)
  const { headerName, token } = await csrf.json()
  const headers = { [headerName]: token }
  if (key) headers['Idempotency-Key'] = key
  const response = await page.request.post(path, { data, headers })
  const entry = record(label, response, expected, key)
  const body = await response.json()
  if (expected >= 400) entry.code = body.code
  return body
}

async function staff(account, viewport) {
  const tab = await page(viewport)
  await tab.goto('/')
  await field(tab, '登录名').fill(account)
  await field(tab, '密码').fill(password)
  await action(tab, `${account} login`, '/employee-auth/login', () => button(tab, '登录').click())
  return tab
}

async function capture(tab, name, anchor) {
  if (anchor) await anchor.scrollIntoViewIfNeeded()
  await tab.locator('.toast-host .toast').first().waitFor({ state: 'hidden' })
  const layout = await tab.evaluate(() => ({ width: innerWidth, height: innerHeight,
    scrollWidth: document.documentElement.scrollWidth, fakeStatus: !!document.querySelector('.phone-statusbar'),
    openDebug: !!document.querySelector('.tech-details[open]') }))
  checks.layouts.push({ name, ...layout })
  assert.ok(layout.scrollWidth <= layout.width && !layout.fakeStatus && !layout.openDebug, name)
  await tab.screenshot({ path: resolve(output, `${name}.png`), animations: 'disabled' })
}

async function scan(tab, waybill) {
  await field(tab, '待返站运单号').fill(waybill)
  await button(tab, '确认实物收回').click()
}

async function ask(tab, label, holderKind, wording) {
  await button(tab, 'AI 客服').click()
  const response = await action(tab, label, '/support-messages/stream', () => button(tab, '现在谁在保管').click())
  assert.match(response.headers()['content-type'], /^text\/event-stream/)
  // Read the stream bytes through Fetch in the browser. DevTools can decode
  // charset-less text as Windows-1252 when returning the body to Playwright.
  await tab.waitForFunction(() => typeof window.eReturnSupportStream === 'string')
  const stream = await tab.evaluate(() => {
    const body = window.eReturnSupportStream
    delete window.eReturnSupportStream
    return body
  })
  const done = stream.match(/event:\s*done\r?\ndata:\s*([^\r\n]+)/)
  assert.ok(done, 'SSE completes with authoritative facts')
  const reply = JSON.parse(done[1])
  assert.equal(reply.degraded, false)
  assert.equal(reply.facts.waybillNo, target)
  assert.equal(reply.facts.holderKind, holderKind)
  assert.equal(reply.facts.latestEvent.eventType, holderKind === 'WORKER' ? 'DELIVERY_FAILED' : 'STATION_RETURN_RECEIVED')
  assert.match(reply.answer, wording)
  assert.doesNotMatch(JSON.stringify(reply), /10000000101|403室|courier-chen|https?:\/\//)
  await tab.locator('.ai-msg.assistant').getByText(reply.answer, { exact: true }).waitFor()
  checks.support.push({ holderKind, answer: reply.answer, event: reply.facts.latestEvent.eventType,
    eventTime: reply.facts.latestEvent.occurredAt, degraded: reply.degraded })
  assert.match(reply.facts.latestEvent.occurredAt, /\+08:00$/)
  await capture(tab, label)
  await tab.getByRole('dialog').getByRole('button', { name: '关闭客服' }).click()
}

try {
  const courier = await staff('courier-chen', mobile)
  const operator = await staff('operator-xu', mobile)
  const dispatcher = await staff('dispatcher-zhou', desktop)
  const recipient = await page(mobile)
  const overview = dispatcher.getByRole('region', { name: '调度概览' })
  const readOverview = () => action(dispatcher, 'overview', overviewPath, () => button(overview, '刷新').click(), 200, 'GET')
  async function assertPending(expected) {
    const data = await (await readOverview()).json()
    const count = data.current.find(metric => metric.filter.displayState === 'PENDING_STATION_RETURN').count
    assert.equal(count, expected)
    checks.pendingCounts.push(count)
  }
  await button(overview, /^待返站\s+2$/).waitFor()
  await assertPending(2)

  await button(row(courier, signed), '登记投递失败').waitFor()
  const delivered = await action(courier, '002 signed', '/delivery-results',
    () => button(row(courier, signed), '确认交给收件人').click())
  assert.equal((await delivered.json()).parcelStage, 'DELIVERED')
  await button(operator, '补分·返站').click()
  const received004 = await action(operator, '004 returned with scanner Enter suffix', returnPath, async () => {
    await field(operator, '待返站运单号').fill(other)
    await field(operator, '待返站运单号').press('Enter')
  })
  assert.equal((await received004.json()).parcelStage, 'STATION_RETURNED')
  await courier.getByTestId('refresh-btn').click()
  await row(courier, other).getByText('网点已收回').waitFor()
  await row(courier, target).getByText('有效投递尝试 1 次', { exact: false }).waitFor()
  await capture(courier, '01-courier-pending-390', row(courier, target))

  await assertPending(1)
  await overview.getByRole('row').filter({ hasText: target }).getByText('本次派送未成功').waitFor()
  await capture(dispatcher, '02-dispatch-pending-1440')
  await button(overview, /^待返站\s+1$/).click()
  await dispatcher.getByRole('row').filter({ hasText: target }).getByText('待返站', { exact: true }).waitFor()

  await button(dispatcher, '调度概览').click()
  await field(overview, '完整运单号').fill(target)
  await button(overview, '查件').click()
  await overview.getByText(/^待返站 · /).waitFor()
  await button(overview, '结算流水').click()
  await overview.getByText('筛选范围内暂无结算流水。', { exact: true }).waitFor()

  await recipient.addInitScript(() => {
    const fetch = window.fetch.bind(window)
    window.fetch = async (...args) => {
      const response = await fetch(...args)
      if (response.ok && response.url.endsWith('/support-messages/stream')) {
        void response.clone().text().then(body => { window.eReturnSupportStream = body })
      }
      return response
    }
  })
  await recipient.goto('/recipient.html')
  await button(recipient, '以张先生登录').click()
  await button(recipient, new RegExp(target)).click()
  await recipient.locator('.hero-status').getByText('派送异常').waitFor()
  assert.equal(await recipient.getByText('网点已收回', { exact: true }).count(), 0)
  await ask(recipient, '03-support-worker-390', 'WORKER', /当前保管方是配送作业人员/)

  const before = snapshot('before-rejections')
  const failedId = sql(`SELECT id FROM parcel WHERE waybill_no='${target}';`)
  const attempt = await post(courier, '003 seed failure replay', `/api/v1/staff/parcels/${failedId}/delivery-attempts`,
    { reasonCode: 'RECIPIENT_UNREACHABLE' }, 200, `showcase-fail-${target}`)
  assert.equal(attempt.parcelStage, 'PENDING_STATION_RETURN')
  assert.equal(attempt.holderKind, 'WORKER')
  const blocked = await action(courier, 'unsettled closure', '/closures', () => courier.getByTestId('close-trip-btn').click(), 409)
  const problem = await blocked.json()
  assert.equal(problem.code, 'TRIP_UNSETTLED_PARCELS')
  assert.deepEqual(problem.conflicts.map(item => item.waybillNo), [target])
  await courier.getByTestId('closure-blocking-waybills').getByText(target, { exact: true }).waitFor()
  await capture(courier, '04-close-blocked-390', courier.getByTestId('closure-blocked-banner'))

  // Showcase has no foreign operator. Bind one synthetic account only in the guarded demo database.
  sql(`INSERT INTO employee_account (unit_id, login_name, password_hash, role_code, must_change_password)
    SELECT u.id,'e-foreign-operator',a.password_hash,'NETWORK_OPERATOR',FALSE
    FROM org_unit u CROSS JOIN employee_account a WHERE u.code='OTHER-DEMO' AND a.login_name='operator-xu';`)
  const foreign = await staff('e-foreign-operator', mobile)
  await button(foreign, '补分·返站').click()
  const denied = await action(foreign, 'cross-network return', returnPath, () => scan(foreign, target), 404)
  assert.equal((await denied.json()).code, 'RESOURCE_NOT_FOUND')
  assert.equal(snapshot('after-rejections'), before)

  let first
  let operationKey
  let originalBody
  await operator.route(`**${returnPath}`, async route => {
    operationKey = route.request().headers()['idempotency-key']
    originalBody = route.request().postDataJSON()
    const response = await route.fetch({ maxRetries: 0 })
    record('003 committed; response dropped at browser', response, 200, operationKey)
    first = await response.json()
    await route.abort('connectionreset')
  }, { times: 1 })
  await scan(operator, target)
  const retry = button(operator, '重试本次返站')
  await retry.waitFor()
  await operator.getByText('结果待确认，请重试本次返站。', { exact: true }).first().waitFor()
  assert.ok(operationKey)
  assert.deepEqual(originalBody, { waybillNo: target })
  assert.equal(first.parcelStage, 'STATION_RETURNED')
  assert.equal(first.holderKind, 'NETWORK')
  assert.equal(first.eventType, 'STATION_RETURN_RECEIVED')
  assert.match(first.occurredAt, /\+08:00$/)
  const committed = snapshot('after-commit-before-retry')
  assert.match(committed, /000726080003\tSTATION_RETURNED\tNETWORK\tJIANGAN-DEMO\t-\t\d+\tOPEN\tSTATION_RETURN_RECEIVED\t\d+\t1\t1/)
  assert.match(committed, /STATION_RETURN_RECEIVED\t[^\t]+\tWORKER\tNETWORK\t1\t\d+/)
  await capture(operator, '05-return-uncertain-390', retry)

  const replay = await action(operator, '003 same-key replay', returnPath, () => retry.click())
  assert.equal(replay.request().headers()['idempotency-key'], operationKey)
  assert.deepEqual(replay.request().postDataJSON(), originalBody)
  assert.deepEqual(await replay.json(), first)
  await operator.getByRole('region', { name: '返站收回' }).getByText(`${target} 已返站收回。`).waitFor()
  await capture(operator, '06-operator-returned-390', operator.getByRole('region', { name: '返站收回' }))
  const modified = await post(operator, 'same-key modified body', returnPath, { waybillNo: other }, 409, operationKey)
  assert.equal(modified.code, 'IDEMPOTENCY_KEY_REUSED')
  const duplicate = await post(operator, 'new-key duplicate', returnPath, originalBody, 409, randomUUID())
  assert.equal(duplicate.code, 'PARCEL_STATE_CONFLICT')
  assert.equal(snapshot('after-retries'), committed)

  await dispatcher.setViewportSize({ width: 1366, height: 768 })
  await assertPending(0)
  await button(overview, /^待返站\s+0$/).waitFor()
  await overview.getByText('筛选范围内暂无结算流水。', { exact: true }).waitFor()
  await overview.getByText(/^已收回 · /).waitFor()
  for (const event of ['网点已收回问题件', '本次派送未成功']) {
    const node = overview.locator('.v-node').filter({ hasText: event })
    assert.match(await node.locator('time').getAttribute('datetime'), /\+08:00$/)
  }
  const trace = overview.getByRole('region', { name: '保管与异常追溯' })
  await trace.getByRole('heading', { name: '交接记录' }).waitFor()
  await trace.getByText('第 1 次 · 联系不上收件人', { exact: true }).waitFor()
  await button(overview, '结算流水').click()
  await capture(dispatcher, '07-dispatch-returned-1366')

  await courier.getByTestId('refresh-btn').click()
  await row(courier, target).getByText('网点已收回').waitFor()
  await recipient.reload()
  await button(recipient, new RegExp(target)).click()
  await recipient.locator('.hero-status').getByText('网点已收回').waitFor()
  await recipient.getByText('本次派送未成功', { exact: true }).waitFor()
  await capture(recipient, '08-recipient-returned-390')
  await ask(recipient, '09-support-network-390', 'NETWORK', /当前保管方是网点/)

  await action(courier, 'settled closure', '/closures', () => courier.getByTestId('close-trip-btn').click())
  await capture(courier, '10-trip-closed-390', courier.getByTestId('closure-success-banner'))
  assert.match(snapshot('after-closure'), /000726080003\tSTATION_RETURNED\tNETWORK\tJIANGAN-DEMO\t-\t\d+\tCLOSED\t/)
  assert.deepEqual(pageErrors, [])
  checks.ready = true
  console.log('E browser regression passed: four roles plus foreign operator, 390px, 1366×768, 1440×900')
} finally {
  writeFileSync(resolve(output, 'results.json'), JSON.stringify({ ...checks, pageErrors }, null, 2))
  await browser.close()
}
