import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const origin = process.env.PS04_ORIGIN ?? 'http://127.0.0.1:5514'
const mysql = process.env.PS04_MYSQL_CLIENT ?? 'mysql'
const mysqlPort = process.env.PS04_MYSQL_PORT ?? '33349'
const tool = process.env.PS04_PLAYWRIGHT ?? 'logs/ps04-tools/node_modules/playwright/index.mjs'
const { chromium } = await import(pathToFileURL(resolve(tool)).href)
// The isolated MySQL instance must have an empty, migrated ps04 schema.
function sql(input) {
  const container = process.env.PS04_MYSQL_CONTAINER
  const client = container ? ['exec', '-i', '-e', 'MYSQL_PWD', container, 'mysql'] : []
  return execFileSync(container ? 'docker' : mysql, [...client, '--protocol=TCP', '--host=127.0.0.1', `--port=${container ? 3306 : mysqlPort}`,
    '--connect-timeout=5', '--default-character-set=utf8mb4', '-ups04', '-N', '-B', 'ps04'], {
    input, encoding: 'utf8', env: { ...process.env, MYSQL_PWD: 'ps04-local' }, timeout: 15000,
  }).trim().replaceAll('\r\n', '\n')
}
const temporaryPassword = 'Ps04-Temporary-2026!'
const password = 'Ps04-Active-2026!'
const phone = '+8610000000101'
const address = '阶段二验收路 04 号'
const ways = Array.from({ length: 20 }, (_, index) => `000PS04-${String(index + 1).padStart(2, '0')}`)
const [pickup, home] = ways
const [damaged, missing] = ways.slice(-2)

assert.equal(sql("SELECT COUNT(*) FROM parcel;"), '0')
assert.equal(sql("SELECT @@version LIKE '8.4.%', @@time_zone, @@innodb_use_native_aio;"), '1\t+08:00\t0')
const stationId = sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-A';")
const otherStationId = sql("SELECT id FROM org_unit WHERE code='PICKUP-DEMO-B';")
const browser = await chromium.launch({ channel: 'msedge', headless: true })
const pageErrors = []
try {
  async function page() {
    const context = await browser.newContext()
    const tab = await context.newPage()
    tab.setDefaultTimeout(12000)
    tab.on('pageerror', error => pageErrors.push(error.message))
    return tab
  }

  async function operation(tab, suffix, click, expected = 200, method = 'POST') {
    const waiting = tab.waitForResponse(response =>
      response.request().method() === method && new URL(response.url()).pathname.endsWith(suffix))
    await click()
    const response = await waiting
    const payload = await response.json()
    assert.equal(response.status(), expected, `${method} ${suffix}: ${JSON.stringify(payload)}`)
    if (method === 'POST' && new URL(response.url()).pathname.startsWith('/api/v1/staff/')) {
      const headers = await response.request().allHeaders()
      assert.ok(headers['idempotency-key'], suffix)
      assert.ok(headers['x-csrf-token'] || headers['x-xsrf-token'], suffix)
    }
    return payload
  }

  const button = (tab, label) => tab.getByRole('button', { name: label, exact: true })
  const field = (tab, label) => tab.getByLabel(label, { exact: true })
  const select = (tab, label) => tab.locator('label').filter({ hasText: label }).locator('select')
  const shown = locator => locator.waitFor({ state: 'visible' })
  async function staff(account, activate = false) {
    const tab = await page()
    await tab.goto(origin)
    await field(tab, '登录名').fill(account)
    await field(tab, '密码').fill(activate ? temporaryPassword : password)
    await operation(tab, '/employee-auth/login', () => button(tab, '登录').click())
    if (activate) {
      await field(tab, '临时密码').fill(temporaryPassword)
      await field(tab, '新密码').fill(password)
      await operation(tab, '/employee-auth/password-changes', () => button(tab, '保存新密码').click())
    }
    return tab
  }

  const dispatcher = await staff('dispatcher-zhou', true)
  const consoleNav = dispatcher.getByRole('navigation', { name: '控制台模块导航', exact: true })
  await button(consoleNav, '驿站交接').click()
  await dispatcher.getByText(/^下属驿站（/).click()
  await field(dispatcher, '关联已有驿站').check()
  await field(dispatcher, '已有驿站 ID').fill(stationId)
  await select(dispatcher, '所属片区').selectOption({ index: 1 })
  await field(dispatcher, '取件地址').fill(address)
  const site = await operation(dispatcher, '/staff/pickup-stations', () => button(dispatcher, '登记驿站').click(), 201)
  assert.equal(site.id, stationId)

  // Binding the sorter account and creating pre-existing agreements are fixture setup
  // for this acceptance scenario.
  sql(`
    SET @network = (SELECT id FROM org_unit WHERE code='JIANGAN-DEMO');
    INSERT INTO employee (network_id,unit_id,login_name,password_hash,role_code,login_status,must_change_password,session_version)
    SELECT @network,${stationId},'ps04-sorter',password_hash,'PICKUP_STATION_SORTER','ACTIVE',FALSE,0
      FROM employee WHERE login_name='dispatcher-zhou';
    INSERT INTO parcel (network_id,waybill_no,recipient_phone,stage,holder_kind,holder_unit_id,created_at,updated_at)
    VALUES ${ways.map(way => `(@network,'${way}','${phone}','IN_STATION','NETWORK',@network,NOW(6),NOW(6))`).join(',')};
    INSERT INTO parcel_event(parcel_id,event_type,actor_employee_id,actor_unit_id,occurred_at,details,
      task_method,task_station_id,task_source,task_confirmed_employee_id,task_confirmed_at,task_revision,task_network_id)
    SELECT p.id,'TASK_SNAPSHOT_SYNTHETIC',a.id,p.network_id,NOW(6),JSON_OBJECT(),
      'PICKUP',${site.id},'SYNTHETIC',a.id,NOW(6),0,p.network_id
    FROM parcel p JOIN employee a ON a.network_id=p.network_id AND a.login_name='dispatcher-zhou'
    WHERE p.network_id=@network AND p.waybill_no IN (${ways.map(way => `'${way}'`).join(',')});
    UPDATE parcel p JOIN parcel_event e ON e.parcel_id=p.id AND e.event_type='TASK_SNAPSHOT_SYNTHETIC'
    SET p.active_task_event_id=e.id,p.task_revision=e.task_revision,p.task_method=e.task_method,
      p.task_station_id=e.task_station_id,p.task_source=e.task_source,
      p.task_confirmed_employee_id=e.task_confirmed_employee_id,p.task_confirmed_at=e.task_confirmed_at
    WHERE p.network_id=@network AND p.active_task_event_id IS NULL AND p.waybill_no IN (${ways.map(way => `'${way}'`).join(',')});
  `)

  await select(dispatcher, '目标驿站').selectOption(stationId)
  for (const way of ways) {
    await field(dispatcher, '分拨扫码').fill(way)
    const row = await operation(dispatcher, '/transfer-batches/candidates',
      () => field(dispatcher, '分拨扫码').press('Enter'), 200, 'GET')
    assert.equal(row.waybillNo, way)
  }
  await shown(dispatcher.getByText('待发布 20 件', { exact: true }))
  const batch = await operation(dispatcher, '/staff/transfer-batches', () => button(dispatcher, '发布分拨').click(), 201)
  assert.equal(batch.items.length, 20)
  assert.equal(sql("SELECT COUNT(*) FROM parcel WHERE holder_kind='NETWORK' AND stage='IN_STATION';"), '20')
  const label = `${batch.batchNo} · ${site.name}`
  console.log('调度登记甲驿站，扫码发布 20 件，发布时 20 件仍由网点保管')

  const operator = await staff('operator-xu', true)
  const leader = await staff('station-leader-a', true)
  const otherLeader = await staff('station-leader-b', true)
  const sorter = await staff('ps04-sorter')
  async function open(tab) {
    const handover = tab.getByRole('region', { name: '驿站交接' })
    await handover.getByRole('button', { name: '刷新批次' }).click()
    await handover.getByRole('button', { name: label }).click()
  }
  await open(operator)
  await shown(otherLeader.getByText('当前没有待交接批次。'))
  assert.equal(await button(otherLeader, label).count(), 0)
  await shown(sorter.getByText('按需核对本站包裹'))
  await sorter.getByText('按需核对本站包裹').click()
  assert.equal(await sorter.getByRole('region', { name: '驿站交接' }).count(), 0)
  assert.equal(await sorter.getByRole('tablist', { name: '驿站扫码操作' }).count(), 0)

  for (const way of ways) {
    await field(operator, '装车扫码').fill(way)
    await field(operator, '装车扫码').press('Enter')
  }
  await shown(operator.getByText('已选 20 件。请核对实物后勾选或扫码。'))
  const loaded = await operation(operator, '/loads', () => button(operator, '确认装车实发').click())
  assert.equal(loaded.items.filter(item => item.status === 'SENT').length, 20)
  assert.equal(sql("SELECT COUNT(*) FROM parcel WHERE holder_kind='NETWORK' AND stage='IN_TRANSFER';"), '20')
  console.log('网点操作员按回车扫码核对 20 件并一次确认实发，实发事件落库、在途保管仍归网点')

  await open(leader)
  await select(leader, `${damaged} 验收结果`).selectOption('DAMAGED')
  await field(leader, `${damaged} 现场凭证`).fill('外箱破损，现场拒收')
  await select(leader, `${missing} 验收结果`).selectOption('MISSING')
  await field(leader, `${missing} 现场凭证`).fill('现场清点未到')
  await button(leader, '批量标记正常件').click()

  // Use the sorter's actual browser session and CSRF token to check server enforcement too.
  const forbidden = await sorter.evaluate(async ({ batch, missing }) => {
    const csrf = await fetch('/api/v1/auth/csrf').then(response => response.json())
    const response = await fetch(`/api/v1/staff/transfer-batches/${batch}/receipts`, {
      method: 'POST',
      headers: { [csrf.headerName]: csrf.token, 'Content-Type': 'application/json', 'Idempotency-Key': crypto.randomUUID() },
      body: JSON.stringify({ expectedVersion: '1',
        items: [{ outcome: 'MISSING', waybillNo: missing, evidence: '现场清点未到' }] }),
    })
    return response.status
  }, { batch: batch.id, missing })
  assert.equal(forbidden, 403)
  assert.equal(sql('SELECT COUNT(*) FROM transfer_check;'), '0')
  const received = await operation(leader, '/receipts', () => button(leader, '提交驿站验收').click())
  assert.equal(received.items.filter(item => item.status === 'RECEIVED').length, 18)
  assert.deepEqual(received.differences.map(row => row.type).sort(), ['DAMAGED', 'MISSING'])
  await shown(leader.getByText('本站包裹 18 件'))
  console.log('站长一次批签 18 件并逐票登记破损与缺件各 1 件；乙站无批次，分拣员页面无验收入口且后端返回 403')

  const damageId = received.differences.find(row => row.type === 'DAMAGED').id
  async function returnParcel(tab, name, suffix) {
    await open(tab)
    await select(tab, '待回交差异').selectOption(damageId)
    await field(tab, '回交实扫运单').fill(damaged)
    await field(tab, '回交凭证').fill('核对实退运单标签')
    return operation(tab, suffix, () => button(tab, name).click())
  }
  const returned = await returnParcel(operator, '扫码确认收回', '/return-receipts')
  assert.equal(returned.differences.find(row => row.id === damageId).returnStatus, 'RETURNED')
  assert.equal(returned.batch.status, 'CLOSED')
  await shown(operator.getByText('已结清', { exact: true }))
  assert.equal(sql(`
    SELECT b.status,COUNT(*),COUNT(i.sent_event_id),COUNT(i.received_event_id),COUNT(i.returned_event_id)
    FROM transfer_batch b JOIN transfer_item i ON i.batch_id=b.id GROUP BY b.id,b.status;
    SELECT p.holder_kind,ch.to_kind FROM transfer_item i JOIN parcel p ON p.id=i.parcel_id
      JOIN custody_handover ch ON ch.event_id=i.returned_event_id WHERE p.waybill_no='${damaged}';
    SELECT x.status,p.holder_kind,i.returned_event_id IS NULL,x.last_handover_event_id=i.sent_event_id
    FROM transfer_check c JOIN parcel_exception x ON x.id=c.exception_id JOIN transfer_item i ON i.id=c.item_id
      JOIN parcel p ON p.id=i.parcel_id WHERE p.waybill_no='${missing}' AND c.difference_type='MISSING';
    SELECT COUNT(*) FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id
    WHERE p.waybill_no='${missing}' AND e.event_type LIKE 'TRANSFER_RETURN_%';
  `), 'CLOSED\t20\t20\t18\t1\nNETWORK\tNETWORK\nOPEN\tNETWORK\t1\t1\n0')
  console.log('破损实物由网点操作员本人扫码一次收回，批次结清；缺件异常开放、在途保管归网点，回交流水 0')

  await field(sorter, '本站实物运单').fill(pickup)
  assert.equal(await field(sorter, '货架位置（选填）').count(), 0)
  const shelved = await operation(sorter, '/shelvings', () => field(sorter, '本站实物运单').press('Enter'))
  await shown(sorter.getByText(`${pickup} · 可取件`))
  assert.equal(await field(sorter, '本站实物运单').evaluate(input => document.activeElement === input), true)

  // The authorized station workflow issues the code; use it at the leader's pickup desk.
  const codeText = shelved.pickupCode
  assert.match(codeText, /^[0-9]{6}$/, '确认可取应返回六位取件码')
  await leader.getByRole('tab', { name: '核销自取' }).click()
  await field(leader, '本站实物运单').fill(pickup)
  await field(leader, '取件码').fill(codeText)
  await operation(leader, '/pickup-confirmations', () => button(leader, '核销自取').click())
  await shown(leader.getByText('本站包裹 17 件'))
  // 重复核销同一取件码不再产生新交接（包裹已离站，本站库存查无此件返回 404）。
  await field(leader, '本站实物运单').fill(pickup)
  await field(leader, '取件码').fill(codeText)
  await operation(leader, '/pickup-confirmations', () => button(leader, '核销自取').click(), 404)
  assert.equal(sql(`SELECT COUNT(*) FROM custody_handover ch JOIN delivery_action r ON r.event_id=ch.event_id
    JOIN parcel p ON p.id=r.parcel_id WHERE p.waybill_no='${pickup}' AND r.row_kind='RESULT' AND r.action_kind='STATION_PICKED_UP';`), '1')
  assert.equal(sql(`SELECT COUNT(*) FROM transfer_item i JOIN parcel p ON p.id=i.parcel_id
    WHERE p.waybill_no='${pickup}' AND i.authorization_status='RELEASED'
      AND i.ready_action_id IS NOT NULL AND i.pickup_action_id IS NOT NULL AND i.active_code IS NULL;`), '1')
  assert.equal(sql(`
    SELECT p.holder_kind,ch.to_kind,COUNT(*) FROM parcel p JOIN delivery_action r ON r.parcel_id=p.id
    JOIN custody_handover ch ON ch.event_id=r.event_id AND ch.from_station_id=${site.id}
    WHERE p.waybill_no='${pickup}' AND r.row_kind='RESULT' AND r.action_kind='STATION_PICKED_UP' GROUP BY p.holder_kind,ch.to_kind;
    SELECT COUNT(*) FROM transfer_item i JOIN parcel p ON i.active_parcel_id=p.id WHERE p.waybill_no='${pickup}';
  `), 'RECIPIENT\tRECIPIENT\t1\n0')
  console.log('分拣员扫码确认可取取得六位取件码；站长核销后库存减一、保管转收件人并释放授权，重复核销拒绝且仅一条交接')

  // 独立用例：人工核验核销（不依赖取件码），与凭码核销分开验证。
  const manual = ways[2]
  await field(sorter, '本站实物运单').fill(manual)
  await operation(sorter, '/shelvings', () => field(sorter, '本站实物运单').press('Enter'))
  await leader.getByRole('tab', { name: '核销自取' }).click()
  await field(leader, '本站实物运单').fill(manual)
  await leader.getByRole('checkbox', { name: '已当面核验运单和收件人手机号' }).check()
  await operation(leader, '/pickup-confirmations', () => button(leader, '核销自取').click())
  await shown(leader.getByText('本站包裹 16 件'))
  assert.equal(sql(`SELECT verificationMethod FROM (SELECT details->>'$.verificationMethod' AS verificationMethod
    FROM parcel_event e JOIN parcel p ON p.id=e.parcel_id WHERE p.waybill_no='${manual}' AND e.event_type='STATION_PICKED_UP'
    ORDER BY e.id DESC LIMIT 1) t;`), 'MANUAL_WAYBILL_PHONE')
  console.log('人工核验独立用例：不填取件码、勾选当面核验后核销成功，库存再减一，核验方式记为人工运单手机号')

  await leader.getByRole('tab', { name: '确认可取' }).click()
  await field(leader, '本站实物运单').fill(home)
  await operation(leader, '/shelvings', () => button(leader, '确认可取').click())
  const snapshot = `
    SELECT p.active_task_event_id,p.task_method,p.task_station_id,p.version,p.stage,p.holder_kind,
      COALESCE(CAST(p.holder_unit_id AS CHAR),'NULL'),COALESCE(CAST(p.holder_employee_id AS CHAR),'NULL'),p.holder_station_id,
      'STATION_TRANSFER',i.authorization_status,i.authorization_version,i.network_id,NULL,i.target_station_id,i.id
    FROM parcel p
      JOIN transfer_item i ON i.active_parcel_id=p.id WHERE p.waybill_no='${home}';
  `
  const before = sql(snapshot)
  assert.match(before, /\tPICKUP\t/)
  assert.match(before, /\tPICKUP_STATION\t/)
  assert.equal(await leader.getByRole('tab', { name: '改上门诉求' }).count(), 0)
  const csrf = await leader.request.get(origin + '/api/v1/auth/csrf')
  const token = await csrf.json()
  const removed = await leader.request.post(origin + '/api/v1/staff/pickup-stations/' + stationId + '/home-delivery-requests', {
    data: { waybillNo: home, reason: '旧接口回归验证' },
    headers: { [token.headerName]: token.token, 'Idempotency-Key': 'ps04-retired-home-request' },
  })
  assert.ok([403, 404].includes(removed.status()), '已退役的接口应拒绝写入')
  assert.equal(sql(snapshot), before)
  assert.equal(sql(`SELECT COUNT(*) FROM parcel_exception x JOIN parcel p ON p.id=x.parcel_id
    WHERE p.waybill_no='${home}' AND x.kind='HOME_DELIVERY_REQUESTED';`), '0')
  console.log('旧改上门入口不可达，未改变约定、保管、授权或创建异常待办')

  assert.equal(sql(`SELECT COUNT(*) FROM org_unit WHERE id=${otherStationId} AND code='PICKUP-DEMO-B';`), '1')
  assert.deepEqual(pageErrors, [])
  console.log('PASS ROADMAP 阶段 2 · Playwright Microsoft Edge、真实 Vite 代理、Spring Boot、MySQL 8.4')
} finally {
  await browser.close()
}
