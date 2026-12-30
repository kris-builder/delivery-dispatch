import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash, randomUUID } from 'node:crypto'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

// 任务书 §177：旧「操作员扫码收回 / 待返站」两段式已清退。本脚本验证新模型——
// 配送员本人扫码一次回库（受阻件按真实原因问题回库），网点两岗处理问题件，
// 无趟次、无 PENDING_STATION_RETURN 新写入；保留合成三票、重复键、越权、落库与派费断言。
const project = process.env.E_RETURN_PROJECT ?? 'delivery-interview-e'
const envFile = process.env.E_RETURN_ENV ?? '.env.demo'
const output = resolve(process.env.E_RETURN_OUTPUT ?? 'logs/interview-e')
const playwright = process.env.E_RETURN_PLAYWRIGHT
const [signed, target, other] = ['002', '003', '004'].map(suffix => `000726080${suffix}`)
const overviewPath = '/api/v1/staff/dashboard/overview'
const loadReturnPath = '/api/v1/staff/me/load-returns'
const resolvePath = '/resolve'
const checks = { browserVersion: '', http: [], mysql: {}, layouts: [], pendingCounts: [], ready: false }
const pageErrors = []

assert.match(project, /^delivery-interview-[a-z0-9-]{1,32}$/)
assert.match(envFile, /^\.env\.demo(?:-[a-z0-9-]+)?$/)
const config = new Map(readFileSync(envFile, 'utf8').split(/\r?\n/).filter(line => line.includes('='))
  .map(line => [line.slice(0, line.indexOf('=')), line.slice(line.indexOf('=') + 1)]))
const instance = config.get('DEMO_INSTANCE')
const password = config.get('DELIVERY_DEMO_TEMPORARY_PASSWORD')
const binding = `127.0.0.1:${config.get('WEB_HOST_PORT')}`
assert.match(instance ?? '', /^[a-f0-9]{12}$/)
assert.ok(password, 'Use the offline demo configuration')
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

function sql(query) {
  return docker([...compose, 'exec', '-T', 'mysql', 'sh', '-c',
    'export MYSQL_PWD="$MYSQL_PASSWORD"; exec mysql --default-character-set=utf8mb4 -NB -u "$MYSQL_USER" "$MYSQL_DATABASE"'], query)
    .replaceAll('\r\n', '\n')
}

// 新模型快照：不再 JOIN trip_parcel / delivery_trip（已删表）。保管事实直接读 parcel，
// 回库事实数以 COURIER_LOAD_RETURNED 事件与操作回执为准。
function snapshot(label) {
  const facts = sql(`
    SELECT p.waybill_no,p.stage,p.holder_kind,COALESCE(u.code,'-'),COALESCE(w.worker_no,'-'),
           p.version,
           (SELECT COUNT(*) FROM delivery_attempt a WHERE a.parcel_id=p.id AND a.counts_as_attempt),
           (SELECT COUNT(*) FROM parcel_event e WHERE e.parcel_id=p.id AND e.event_type='COURIER_LOAD_RETURNED')
    FROM parcel p
    LEFT JOIN org_unit u ON u.id=p.holder_unit_id LEFT JOIN worker_profile w ON w.id=p.holder_worker_id
    WHERE p.waybill_no IN ('${signed}','${target}','${other}') ORDER BY p.waybill_no;
    SELECT event_type,occurred_at,COALESCE(c.from_kind,'-'),COALESCE(c.to_kind,'-'),
           (o.committed_at IS NOT NULL),e.id
    FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id JOIN operation_receipt o ON o.id=e.operation_receipt_id
    LEFT JOIN custody_handover c ON c.event_id=e.id WHERE p.waybill_no='${target}' ORDER BY occurred_at,e.id;
    SELECT command,COUNT(*) FROM operation_receipt
    WHERE command = 'COURIER_LOAD_RETURN' GROUP BY command ORDER BY command;
  `)
  checks.mysql[label] = facts
  return facts
}

const hash = value => value ? createHash('sha256').update(value).digest('hex').slice(0, 12) : null
// 「只交接一次」的不变量是包裹状态＋COURIER_LOAD_RETURNED 事件，而非操作回执条数：
// 新键重复回库（200 ALREADY_LOAD_RETURNED）与越权/改体请求都会登记 operation_receipt，
// 但不会新增实物交接事件。比对时剥离末行回执计数。
const stateOf = facts => facts.trimEnd().split('\n').slice(0, -1).join('\n')
function record(label, response, expected, key) {
  const headers = response.headers()
  const entry = { label, status: response.status(), request: hash(headers['x-request-id']), trace: hash(headers['x-trace-id']), key: hash(key) }
  checks.http.push(entry)
  assert.equal(response.status(), expected, label)
  return entry
}

checks.mysql.server = sql('SELECT DATABASE(), @@version, @@time_zone;')
assert.match(checks.mysql.server, new RegExp(`^delivery_demo_${instance}\\t8\\.4\\..*\\t\\+08:00$`))
// 种子：002 手持待签，003/004 受阻仍手持（OUT_FOR_DELIVERY，各 1 次尝试），无待返站。
assert.equal(sql(`SELECT COUNT(*) FROM parcel; SELECT COUNT(*) FROM parcel WHERE
  (waybill_no='${signed}' AND stage='OUT_FOR_DELIVERY') OR
  (waybill_no IN ('${target}','${other}') AND stage='OUT_FOR_DELIVERY');`), '8\n3', 'Run against a fresh seeded scenario')
assert.equal(sql(`SELECT reason_code FROM delivery_attempt a JOIN parcel p ON p.id=a.parcel_id
  WHERE p.waybill_no='${target}' AND a.counts_as_attempt;`), 'RECIPIENT_UNREACHABLE')
assert.equal(sql(`SELECT reason_code FROM delivery_attempt a JOIN parcel p ON p.id=a.parcel_id
  WHERE p.waybill_no='${other}' AND a.counts_as_attempt;`), 'ACCESS_BLOCKED')
assert.equal(sql(`SELECT COUNT(*) FROM parcel WHERE stage='PENDING_STATION_RETURN';`), '0', '新模型不再产生待返站')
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

// 本人扫码交回：进入回库扫码模式后复扫运单号（受阻件自动带出最近未解决原因）。
async function enterReturnMode(tab) {
  await tab.getByTestId('start-load-return-btn').click()
  await tab.getByTestId('pickup-scan-input').waitFor()
}
async function scanReturn(tab, waybill) {
  await tab.getByTestId('pickup-scan-input').fill(waybill)
  await tab.getByTestId('pickup-scan-submit').click()
}

// 派费流水独立视图：核验指定运单无派费流水（问题回库不结算）后返回调度概览。
async function assertNoLedger(tab, waybill) {
  await tab.locator('details').filter({ hasText: '更多业务' }).first().evaluate(el => { el.open = true })
  await button(tab, '派费结算').click()
  const settle = tab.getByRole('region', { name: '派费流水与对账' })
  await field(settle, '运单号').fill(waybill)
  await button(settle, '查询流水').click()
  await settle.getByText('筛选范围内暂无派费流水。', { exact: true }).waitFor()
  await button(tab, '调度概览').click()
}

async function checkRecipient(tab, label) {
  const link = tab.getByTestId('recipient-contact')
  await link.waitFor()
  assert.match(await link.getAttribute('href'), /^tel:/)
  await capture(tab, label)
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
    const metric = data.current.find(item => item.filter.displayState === 'PENDING_STATION_RETURN')
    const count = metric ? metric.count : 0
    assert.equal(count, expected)
    checks.pendingCounts.push(count)
  }
  // 新模型全程无待返站；手持 3 件、受阻 2 件。
  await assertPending(0)
  await courier.getByTestId('picked-up-count').filter({ hasText: '3' }).waitFor()
  await courier.getByTestId('blocked-count').filter({ hasText: '2' }).waitFor()
  assert.equal(await courier.getByTestId('close-trip-btn').count(), 0, '无手动关趟')

  // 002 本人签收。
  const delivered = await action(courier, '002 signed', '/delivery-results',
    () => button(row(courier, signed), '确认送达').click())
  assert.equal((await delivered.json()).parcelStage, 'DELIVERED')

  // 004 受阻件本人扫码问题回库（ACCESS_BLOCKED 自动带出）。
  await enterReturnMode(courier)
  const received004 = await action(courier, '004 problem return', loadReturnPath, () => scanReturn(courier, other))
  const body004 = await received004.json()
  assert.equal(body004.status, 'LOAD_RETURNED')
  assert.equal(body004.parcelStage, 'IN_STATION')
  assert.equal(body004.holderKind, 'NETWORK')
  assert.equal(body004.restorable, false, '问题回库未解决前不可再领')
  assert.equal(body004.reasonCode, 'ACCESS_BLOCKED')
  assert.match(body004.returnedAt, /\+08:00$/)
  await courier.getByTestId('blocked-count').filter({ hasText: '1' }).waitFor()

  // 003 受阻件扫码回库：提交成功但响应在浏览器侧中断，原键重试只产生一条实际交接。
  const before = snapshot('before-rejections')
  let first
  let operationKey
  let originalBody
  await courier.route(`**${loadReturnPath}`, async route => {
    operationKey = route.request().headers()['idempotency-key']
    originalBody = route.request().postDataJSON()
    const response = await route.fetch({ maxRetries: 0 })
    record('003 committed; response dropped at browser', response, 200, operationKey)
    first = await response.json()
    await route.abort('connectionreset')
  }, { times: 1 })
  await scanReturn(courier, target)
  await courier.getByTestId('pending-confirmation').waitFor()
  const retry = courier.getByTestId('retry-pickup-btn')
  await courier.getByText(/结果待确认/).first().waitFor()
  assert.ok(operationKey)
  assert.equal(originalBody.waybillNo, target)
  assert.equal(originalBody.reasonCode, 'RECIPIENT_UNREACHABLE')
  assert.equal(first.status, 'LOAD_RETURNED')
  assert.equal(first.parcelStage, 'IN_STATION')
  assert.equal(first.holderKind, 'NETWORK')
  assert.equal(first.reasonCode, 'RECIPIENT_UNREACHABLE')
  const committed = snapshot('after-commit-before-retry')
  assert.match(committed, /000726080003\tIN_STATION\tNETWORK\tJIANGAN-DEMO\t-\t\d+\t1\t1/)
  assert.match(committed, /COURIER_LOAD_RETURNED\t[^\t]+\tWORKER\tNETWORK\t1\t\d+/)
  await capture(courier, '01-return-uncertain-390', retry)

  const replay = await action(courier, '003 same-key retry', loadReturnPath, () => retry.click())
  assert.equal(replay.request().headers()['idempotency-key'], operationKey)
  assert.deepEqual(replay.request().postDataJSON(), originalBody)
  assert.deepEqual(await replay.json(), first)
  await courier.getByTestId('blocked-count').filter({ hasText: '0' }).waitFor()
  await courier.getByTestId('trip-empty').waitFor()
  await capture(courier, '02-courier-returned-390', courier.getByTestId('trip-empty'))

  // 重复回库：新键中性 200 ALREADY_LOAD_RETURNED；同键改体 409 IDEMPOTENCY_KEY_REUSED。
  const duplicate = await post(courier, 'new-key duplicate', loadReturnPath, originalBody, 200, randomUUID())
  assert.equal(duplicate.status, 'ALREADY_LOAD_RETURNED')
  assert.equal(duplicate.parcelStage, 'IN_STATION')
  const modified = await post(courier, 'same-key modified body', loadReturnPath, { ...originalBody, waybillNo: other }, 409, operationKey)
  assert.equal(modified.code, 'IDEMPOTENCY_KEY_REUSED')
  assert.equal(stateOf(snapshot('after-retries')), stateOf(committed), '重复/改体不新增实物交接')

  // 越权：对照网点配送员（绑定 courier-wang 工号）扫本网点件 → 403 LOAD_RETURN_NOT_AUTHORIZED。
  sql(`INSERT INTO employee_account (unit_id, worker_id, login_name, password_hash, role_code, status, must_change_password)
    SELECT u.id, w.id, 'e-foreign-courier', a.password_hash, 'NETWORK_COURIER', 'ACTIVE', FALSE
    FROM org_unit u
    JOIN worker_profile w ON w.unit_id=u.id AND w.worker_no='courier-wang'
    CROSS JOIN employee_account a WHERE u.code='OTHER-DEMO' AND a.login_name='courier-chen';`)
  const foreign = await staff('e-foreign-courier', mobile)
  const denied = await post(foreign, 'cross-network return', loadReturnPath,
    { waybillNo: target, reasonCode: 'RECIPIENT_UNREACHABLE' }, 403, randomUUID())
  assert.equal(denied.code, 'LOAD_RETURN_NOT_AUTHORIZED')
  assert.equal(stateOf(snapshot('after-rejections')), stateOf(committed), '越权不新增实物交接')

  // 网点两岗处理：操作员在「补分·问题」记录真实处理结果，问题解决后件恢复可领。
  await button(operator, '补分·问题').click()
  const problems = operator.getByRole('region', { name: '问题件处理' })
  await problems.getByTestId('problem-item').filter({ hasText: target }).waitFor()
  await problems.getByTestId('problem-item').filter({ hasText: other }).waitFor()
  for (const waybill of [target, other]) {
    const item = problems.getByTestId('problem-item').filter({ hasText: waybill })
    await field(item, `处理结果 ${waybill}`).fill('已联系收件人，约定今日再次派送。')
    await action(operator, `${waybill} problem resolved`, resolvePath,
      () => button(item, '记录处理结果').click())
  }
  await problems.getByTestId('problems-empty').waitFor()
  await capture(operator, '03-operator-problems-390', problems)

  // 调度详情：在站待领新文案，追溯含交回与受阻节点，问题回库不结算。
  await dispatcher.setViewportSize({ width: 1366, height: 768 })
  await assertPending(0)
  await field(overview, '完整运单号').fill(target)
  await button(overview, '查件').click()
  const detail = overview.getByTestId('staff-parcel-detail')
  await detail.getByText('在站待领', { exact: false }).waitFor()
  for (const event of ['配送员已回交网点', '本次派送未成功']) {
    const node = overview.locator('.v-node').filter({ hasText: event })
    assert.match(await node.locator('time').getAttribute('datetime'), /\+08:00$/)
  }
  const trace = overview.getByRole('region', { name: '保管与异常追溯' })
  await trace.getByRole('heading', { name: '交接记录' }).waitFor()
  await trace.getByText('第 1 次 · 联系不上收件人', { exact: true }).waitFor()
  await assertNoLedger(dispatcher, target)
  await capture(dispatcher, '04-dispatch-returned-1366')

  // 收件人：受阻时派送异常，交回后已回库；保管方业务联系入口保留。
  await recipient.goto('/recipient.html')
  await button(recipient, '以张先生登录').click()
  await button(recipient, new RegExp(target)).click()
  await recipient.locator('.hero-status').getByText('已回库').waitFor()
  await checkRecipient(recipient, '05-recipient-returned-390')

  // 配送员已处理列表显示已回库；无待处理包裹。
  await courier.getByTestId('refresh-btn').click()
  await courier.getByTestId('processed-section').evaluate(el => { el.open = true })
  await row(courier, target).getByText('已回库').waitFor()
  await row(courier, other).getByText('已回库').waitFor()
  await capture(courier, '06-courier-processed-390', courier.getByTestId('processed-section'))

  assert.match(snapshot('after-resolved'), /000726080003\tIN_STATION\tNETWORK\tJIANGAN-DEMO\t-\t\d+\t1\t1/)
  assert.deepEqual(pageErrors, [])
  checks.ready = true
  console.log('E browser regression passed: self-scan problem return, two-role problem handling, foreign courier, 390px / 1366×768 / 1440×900')
} finally {
  writeFileSync(resolve(output, 'results.json'), JSON.stringify({ ...checks, pageErrors }, null, 2))
  await browser.close()
}