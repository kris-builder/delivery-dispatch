import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import ts from 'typescript'
import test from 'node:test'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'
import * as vue from 'vue'
import * as serverRenderer from 'vue/server-renderer'
const api = loadModule('api')
const { DISPLAY_STATES, displayMeta, eventTitle, holderLabel, sortRows,
  listStaffParcels, getStaffParcel, actorLabel } = loadModule('parcelBoard', { './api': api })

const { batchStaffOutcomes } = loadModule('deliveryOutcomeApi', { './api': api })

function loadModule(name, dependencies = {}) {
  return evaluate(readFileSync(new URL(`../src/${name}.ts`, import.meta.url), 'utf8'), dependencies)
}

function evaluate(source, dependencies) {
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  new Function('exports', 'require', outputText)(exports, path => {
    assert.ok(path in dependencies, path)
    return dependencies[path]
  })
  return exports
}

function json(body, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

async function renderTemplate(filename, state, components = {}) {
  const { code, errors } = compileTemplate({
    source: templateOf(filename), filename, id: filename, ssr: true, ssrCssVars: [],
  })
  assert.deepEqual(errors, [])
  const { ssrRender } = evaluate(code, { vue, 'vue/server-renderer': serverRenderer })
  return serverRenderer.renderToString(vue.createSSRApp({ setup: () => ({ ...state }), ssrRender, components }))
}

function setupPanel(filename, deps, props = {}) {
  const source = readFileSync(new URL(`../src/${filename}`, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const { content } = compileScript(descriptor, { id: filename })
  const { default: component } = evaluate(content, deps)
  return component.setup(props, { emit: () => {}, expose: () => {} })
}

function templateOf(filename) {
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  return parse(source, { filename }).descriptor.template.content
}

test('清单外扫码在当前页确认，超时后复用隔离键并刷新批次明细', async () => {
  const filename = 'InboundBatchPanel.vue'
  const item = { id: '5', kind: 'UNLISTED', waybillNo: '00051003', status: 'UPSTREAM_REVIEW' }
  const attempts = []
  const refreshes = []
  const component = { render: () => null }
  const panel = setupPanel(filename, {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': {
      ApiError: api.ApiError,
      postJson: async (path, body, { operationKey }) => {
        attempts.push({ path, body, operationKey })
        if (!body.quarantineIfUnlisted) throw new api.ApiError('清单外', 409, null, 'WAYBILL_NOT_EXPECTED')
        if (attempts.length === 2) throw new Error('连接超时')
        return { status: 'QUARANTINED', quarantine: item }
      },
      requestJson: async path => {
        refreshes.push(path)
        return { id: '7', quarantines: [item], quarantineReviews: [] }
      },
    },
    './inboundAreaReasons': { pendingAreaReasons: {} },
    './AreaAssignmentPanel.vue': { default: component },
    './WaybillLookupPanel.vue': { default: component },
    './SortCreditsPanel.vue': { default: component },
    './QuarantineReviewPanel.vue': { default: component },
    './WaybillBarcodeModal.vue': { default: component },
    './stationTime': { createStationTime: () => ({}) },
    '../../fixtures/mvp.json': { default: {} },
  }, { dispatcher: false })
  const flush = () => new Promise(resolve => setImmediate(resolve))
  panel.selected.value = '7'
  panel.startScanning()
  panel.waybill.value = '00051003'
  panel.queueScan()
  await flush()
  assert.deepEqual(attempts.map(attempt => attempt.body), [{ waybillNo: '00051003' }])
  assert.equal(panel.awaitingQuarantineConfirmation.value, true)
  assert.match(templateOf(filename), /该单号不在预报清单中，是否立即转入异常隔离？/)

  panel.confirmUnlisted()
  await flush()
  assert.deepEqual(attempts[1].body, { waybillNo: '00051003', quarantineIfUnlisted: true })
  assert.notEqual(attempts[1].operationKey, attempts[0].operationKey)
  assert.match(panel.blocked.value, /00051003/)
  panel.retryScan()
  await flush()
  assert.deepEqual(attempts[2], attempts[1])
  assert.deepEqual(refreshes, ['/staff/inbound-batches/7'])
  assert.deepEqual(panel.detail.value.quarantines, [item])
  assert.match(panel.history.value[0].message, /已隔离/)
  assert.equal(panel.scanning.value, true)

  panel.waybill.value = '00051004'
  panel.queueScan()
  await flush()
  panel.skipUnlisted()
  await flush()
  assert.equal(attempts.length, 4)
  assert.equal(panel.queue.value.length, 0)
  assert.equal(panel.history.value[0].errorCode, 'WAYBILL_NOT_EXPECTED')
})

const row = (waybillNo, bucket) => ({
  parcelId: waybillNo,
  waybillNo,
  bucket,
  stageLabel: displayMeta(bucket).label,
  tone: displayMeta(bucket).tone,
  latestTitle: eventTitle(null),
  latestAt: null,
  areaName: '东片区',
  inboundLabel: '已入站',
  address: '万科城8栋501室',
})

test('查询展示显式区分保管、履约状态与历史动作', () => {
  assert.equal(DISPLAY_STATES.length, 13)
  assert.equal(displayMeta('STATION_RETURNED').label, '已收回')
  assert.equal(displayMeta('AT_PICKUP_STATION').label, '驿站已接收')
  assert.equal(displayMeta('AWAITING_PICKUP').label, '驿站已备好')
  assert.deepEqual(displayMeta('DAMAGED_CLOSED'), { label: '已报损结案', tone: 'red' })
  assert.equal(displayMeta('UNFAMILIAR_STATE').label, '未知状态')
  assert.equal(displayMeta(undefined).label, '未知状态')
  assert.equal(holderLabel({ kind: 'WORKER', name: '在途配送员' }), '在途配送员')
  assert.equal(holderLabel(null), '—')
})

test('节点标题人话化且未知类型兜底', () => {
  assert.equal(eventTitle('INBOUND_RECEIVED'), '包裹到达派送网点')
  assert.equal(eventTitle('DELIVERY_FAILED'), '本次派送未成功')
  assert.equal(eventTitle('SOMETHING_NEW'), 'SOMETHING_NEW')
  assert.equal(eventTitle(null), '暂无履约事件')
})

test('运单视图为紧凑状态筛选、主表和侧栏详情结构', () => {
  const template = templateOf('ParcelBoardPanel.vue')
  const source = readFileSync(new URL('../src/ParcelBoardPanel.vue', import.meta.url), 'utf8')
  assert.match(source, /matchMedia\('\(max-width: 920px\)'\)/, '保留窄屏模态阈值')
  assert.match(source, /@media \(min-width: 921px\) and \(max-width: 1250px\) \{[^}]+grid-template-columns: 1fr; \}/, '中屏详情常规文档流堆叠')
  assert.match(template, /:aria-modal="narrow \? 'true' : 'false'"/)
  assert.match(template, /aria-label="运单状态"/)
  assert.match(template, /v-for="item in buckets"/)
  assert.doesNotMatch(template, /class="board-buckets"/)
  assert.match(template, /其他筛选/)
  assert.match(template, /class="board-table"/)
  assert.match(template, /role="dialog"/)
  assert.match(template, /aria-label="关闭详情"/)
  assert.match(template, /class="drawer-overlay"/)
  assert.match(template, /class="board-drawer"/)
  assert.match(template, /skeleton-stack/)
  assert.match(template, /aria-label="搜索运单号或收件地址"/)
  assert.match(template, /with-detail/)
  assert.match(template, /aria-sort/)
  assert.match(template, /@keydown\.enter\.prevent="openDetail\(row\)"/)
})

test('工作台当前页排序时无更新时间沉底', () => {
  const rows = [
    { ...row('000726080001', 'DELIVERED'), latestAt: '2026-12-08T13:51:00+08:00' },
    { ...row('000726080002', 'OUT_FOR_DELIVERY'), latestAt: '2026-12-08T14:51:00+08:00', address: '天地御江苑2栋1601室' },
    { ...row('000726080003', 'IN_STATION'), latestAt: null },
  ]
  assert.deepEqual(sortRows(rows, 'desc').map(item => item.waybillNo),
    ['000726080002', '000726080001', '000726080003'])
  assert.deepEqual(sortRows(rows, 'asc').map(item => item.waybillNo),
    ['000726080001', '000726080002', '000726080003'])
})

test('运单工作台使用服务端分页并显示真实字段', () => {
  const source = readFileSync(new URL('../src/ParcelBoardPanel.vue', import.meta.url), 'utf8')
  const template = templateOf('ParcelBoardPanel.vue')
  const detailTemplate = templateOf('StaffParcelDetail.vue')
  assert.match(source, /listStaffParcels/)
  assert.doesNotMatch(source, /inbound-batches|DEMO_ROWS|demoRows/)
  assert.ok(template.includes('recipientName'))
  assert.doesNotMatch(template, /row\.parcel\.maskedPhone|row\.address|row\.latestTitle/)
  for (const field of ['recipientName', 'maskedPhone', 'address', 'assignee']) {
    assert.ok(detailTemplate.includes(field), field)
  }
  for (const field of ['actorName', 'actorRole']) {
    assert.ok(detailTemplate.includes(field), field)
  }
  assert.match(template, /上一页/)
  assert.match(template, /下一页/)
})

test('员工分页、精确查件及批量实际交付使用不同的请求契约', async t => {
  const parcel = {
    parcelId: '7', waybillNo: '000007', status: 'RECEIVED',
    recipientName: '测试收件人', maskedPhone: '100****0037', address: '测试路 12 号',
    events: [{ type: 'COURIER_PICKED_UP', actorName: '陈**', actorRole: 'NETWORK_COURIER' }],
  }
  const page = { items: [parcel], page: 2, pageSize: 20, total: 21 }
  const batch = { items: { '7': { parcelStage: 'OUT_FOR_DELIVERY', actualDelivery: null } } }
  const fetch = t.mock.method(globalThis, 'fetch', async (path, options) => {
    const url = new URL(path, 'http://test.local')
    assert.equal(options.credentials, 'same-origin')
    if (url.pathname.endsWith('/auth/csrf')) return json({ headerName: 'X-XSRF-TOKEN', token: 'csrf' })
    if (url.pathname.endsWith('delivery-outcomes:batch')) {
      assert.equal(url.pathname, '/api/v1/staff/delivery-outcomes:batch')
      assert.equal(options.method, 'POST')
      assert.equal(options.headers.get('X-XSRF-TOKEN'), 'csrf')
      assert.deepEqual(JSON.parse(options.body), { parcelIds: ['7'] })
      return json(batch)
    }
    assert.equal(url.pathname, '/api/v1/staff/parcels')
    const params = Object.fromEntries(url.searchParams)
    if (params.batchId) {
      assert.deepEqual(params, { page: '1', pageSize: '20', status: 'PENDING_AREA', batchId: '71' })
      return json(page)
    }
    if (params.workerId) {
      assert.deepEqual(params, { page: '1', pageSize: '20', workload: 'BLOCKED', workerId: '9' })
      return json(page)
    }
    if (params.waybillNo) {
      assert.deepEqual(params, { waybillNo: '000007' })
      return json(parcel)
    }
    assert.deepEqual(params, {
      page: '2', pageSize: '20', status: 'AWAITING_PICKUP', area: '东片区', q: '测试路 +0037',
    })
    return json(page)
  })
  const signal = new AbortController().signal
  assert.deepEqual(await listStaffParcels({
    status: 'AWAITING_PICKUP', area: ' 东片区 ', q: ' 测试路 +0037 ', page: 2,
  }, signal), page)
  assert.equal(fetch.mock.calls[0].arguments[1].signal, signal)
  assert.deepEqual(await listStaffParcels({ status: 'PENDING_AREA', batchId: '71' }), page)
  assert.deepEqual(await listStaffParcels({ workload: 'BLOCKED', workerId: '9' }), page)
  assert.deepEqual(await getStaffParcel('000007'), parcel)
  assert.deepEqual(await batchStaffOutcomes(['7']), batch)
  assert.equal(fetch.mock.callCount(), 6)
})

test('签收凭证使用实际交付字段，只渲染可导航的 HTTP 链接', async () => {
  const actual = { deliveredAt: '2026-12-08T18:00:00+08:00', kind: 'DELIVERED_TO_RECIPIENT',
    destination: null, proofUrl: '/demo-proof/signoff-sample' }
  const stationTime = loadModule('stationTime')
  const panel = setupPanel('DeliveryOutcomePanel.vue', {
    vue: { ...vue, onBeforeUnmount: () => {} },
    './deliveryOutcomeApi': {
      staffOutcome: () => new Promise(() => {}),
      startOutcomeRefresh: () => () => {},
      deliveryProofLink: id => `/api/v1/staff/parcels/${id}/proof`,
    },
    './stationTime': stationTime,
  }, { parcelId: '7', actualDelivery: actual })
  const state = { ...panel, parcelId: '7', refreshable: false }
  assert.match(await renderTemplate('DeliveryOutcomePanel.vue', state), /href="\/demo-proof\/signoff-sample"[^>]*>查看签收凭证/)
  for (const value of [null, 'javascript:alert(1)', '//example.com/proof', '/\\example.com/proof', '/\t/example.com/proof']) {
    panel.outcome.value = { ...actual, proofUrl: value }
    assert.doesNotMatch(await renderTemplate('DeliveryOutcomePanel.vue', state), /查看签收凭证/)
  }
})

test('驿站只提供确认可取及核销，确认可取发送纯运单号', async t => {
  const template = templateOf('PickupStationWorkbench.vue')
  assert.doesNotMatch(template, /货架|改上门|homeRequested|shelf/)
  assert.match(template, /本站实物运单/)
  assert.match(template, /<TransferHandoverPanel/)
  assert.match(template, /<details class="panel station-lookup"/)
  assert.ok(template.indexOf('驿站扫码作业') < template.indexOf('按需核对本站包裹'))
  const stationApi = loadModule('stationApi', { './api': api, vue })
  const panel = setupPanel('PickupStationWorkbench.vue', {
    vue: { ...vue, onMounted: () => {} }, './api': api, './stationApi': stationApi,
    './TransferHandoverPanel.vue': {},
  }, { stationId: '9', leader: true })
  const bodies = []
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    if (path === '/api/v1/auth/csrf') return json({ headerName: 'X-XSRF-TOKEN', token: 'csrf' })
    if (path.includes('/inventory?')) return json({ items: [], page: 1, pageSize: 20, total: 0 })
    assert.equal(path, '/api/v1/staff/pickup-stations/9/shelvings')
    assert.equal(options.method, 'POST')
    assert.ok(options.headers.get('Idempotency-Key'))
    bodies.push(JSON.parse(options.body))
    return json({})
  })
  assert.deepEqual(panel.actionLabels, { shelvings: '确认可取', 'pickup-confirmations': '核销自取' })
  panel.waybill.value = '000007'
  await panel.submit()
  assert.deepEqual(bodies, [{ waybillNo: '000007' }])
  assert.match(panel.status.value, /确认可取已登记/)
})

test('驿站核销保留原运单扫码请求，选填取件码时保留前导零及幂等头', async t => {
  const stationApi = loadModule('stationApi', { './api': api, vue })
  const panel = setupPanel('PickupStationWorkbench.vue', {
    vue: { ...vue, onMounted: () => {} }, './api': api, './stationApi': stationApi,
    './TransferHandoverPanel.vue': {},
  }, { stationId: '9', leader: true })
  const bodies = []
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    if (path === '/api/v1/auth/csrf') return json({ headerName: 'X-XSRF-TOKEN', token: 'csrf' })
    if (path.includes('/inventory?')) return json({ items: [], page: 1, pageSize: 20, total: 0 })
    assert.equal(path, '/api/v1/staff/pickup-stations/9/pickup-confirmations')
    assert.equal(options.method, 'POST')
    assert.equal(options.headers.get('X-XSRF-TOKEN'), 'csrf')
    assert.ok(options.headers.get('Idempotency-Key'))
    bodies.push(JSON.parse(options.body))
    return json({})
  })
  panel.action.value = 'pickup-confirmations'
  panel.waybill.value = '000007'
  panel.pickupCode.value = '000031'
  await panel.submit()
  assert.equal(panel.pickupCode.value, '')
  panel.waybill.value = '000008'
  await panel.submit()
  assert.equal(bodies.length, 1)
  panel.manualVerified.value = true
  await panel.submit()
  assert.equal(panel.manualVerified.value, false)
  assert.deepEqual(bodies, [
    { waybillNo: '000007', pickupCode: '000031' }, { waybillNo: '000008', manualVerified: true },
  ])
})

test('运单台请求翻页并防止过期筛选响应覆盖当前结果', async t => {
  const { createStationTime } = loadModule('stationTime')
  const parcelBoard = loadModule('parcelBoard', { './api': api })
  const panel = setupPanel('ParcelBoardPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': api, './StaffParcelDetail.vue': {}, './SettlementLedgerPanel.vue': {},
    './stationTime': { createStationTime }, './parcelBoard': parcelBoard,
  })
  const latestAt = '2026-12-08T18:00:00+08:00'
  const parcel = {
    parcelId: '7', waybillNo: '000007', status: 'RECEIVED',
    displayState: 'OUT_FOR_DELIVERY', holder: { kind: 'WORKER', name: '当前配送员' },
    recipientName: '测试收件人', maskedPhone: '100****0037', address: '测试路 12 号',
    events: [{ type: 'SOMETHING_NEW', occurredAt: latestAt, actorName: '陈**', actorRole: 'NETWORK_COURIER' }],
  }
  let oldRequest
  const fetch = t.mock.method(globalThis, 'fetch', async (path, options) => {
    const url = new URL(path, 'http://test.local')
    assert.equal(url.pathname, '/api/v1/staff/parcels')
    if (url.searchParams.get('page') === '1') {
      return new Promise(resolve => { oldRequest = { resolve, signal: options.signal } })
    }
    assert.equal(url.searchParams.get('page'), '2')
    return json({ items: [parcel], page: 2, pageSize: 20, total: 23 })
  })
  const late = panel.load(1)
  await panel.load(2)
  oldRequest.resolve(json({ items: [], page: 1, pageSize: 20, total: 0 }))
  await late
  assert.equal(oldRequest.signal.aborted, true)
  assert.equal(panel.page.value, 2)
  assert.equal(panel.total.value, 23)
  const [row] = panel.visible.value
  assert.equal(row.parcel.recipientName, '测试收件人')
  assert.equal(row.stageLabel, '派送中')
  assert.equal(row.latestTitle, 'SOMETHING_NEW')
  await panel.openDetail(row)
  assert.equal(panel.detail.value.parcel.events[0].actorName, '陈**')
  assert.equal(panel.detailView.value, 'tracking')
  panel.detailView.value = 'settlement'
  const html = await renderTemplate('ParcelBoardPanel.vue', panel, {
    SettlementLedgerPanel: { props: ['waybillNo'], template: '<p>结算范围 {{ waybillNo }}</p>' },
  })
  assert.match(html, /结算范围 000007/)
  assert.doesNotMatch(html, /物流详情（北京时间）/)
  await panel.openDetail(row)
  assert.equal(panel.detailView.value, 'tracking')
  assert.equal(fetch.mock.callCount(), 2)
})

test('紧凑运单表仍可筛选所有历史状态并选择在站件改派', async () => {
  const panel = setupPanel('ParcelBoardPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': api, './StaffParcelDetail.vue': {}, './SettlementLedgerPanel.vue': {},
    './stationTime': loadModule('stationTime'), './parcelBoard': loadModule('parcelBoard', { './api': api }),
  })
  panel.loading.value = false
  panel.couriers.value = [{ id: '8', displayName: '代班配送员' }]
  panel.rows.value = [{ ...row('0001', 'IN_STATION'), parcel: {
    area: { id: '1', name: '东片区' }, holder: { kind: 'NETWORK', name: '网点' },
    recipientName: '测试收件人', maskedPhone: '100****0037', address: '测试地址',
  } }]
  const render = () => renderTemplate('ParcelBoardPanel.vue', panel)
  const clean = await render()
  assert.doesNotMatch(clean, /option value="PENDING_STATION_RETURN"/, '历史状态不作为普通筛选入口')
  panel.bucket.value = 'PENDING_STATION_RETURN'
  assert.match(await render(), /option value="PENDING_STATION_RETURN"[^>]*>历史待返站/)
  panel.bucket.value = 'all'
  assert.match(clean, /option value="DAMAGED_CLOSED"/)
  assert.match(clean, /<label class="reassign-select">[\s\S]*?选择运单 0001[\s\S]*?<\/label>/)
  assert.doesNotMatch(clean, /data-testid="reassign-bar"|测试地址|100\*\*\*\*0037/)
  panel.toggleSelect('0001')
  assert.match(await render(), /data-testid="reassign-bar"/)
  panel.toggleSelect('0001')
  assert.doesNotMatch(await render(), /data-testid="reassign-bar"/)
})

test('发生日期始终在主筛选栏可见，折叠高级筛选不会隐藏必填输入', async t => {
  const panel = setupPanel('ParcelBoardPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': api, './StaffParcelDetail.vue': {}, './SettlementLedgerPanel.vue': {},
    './stationTime': loadModule('stationTime'), './parcelBoard': loadModule('parcelBoard', { './api': api }),
  })
  const fetch = t.mock.method(globalThis, 'fetch', async () => json({ items: [], page: 1, pageSize: 20, total: 0 }))
  panel.activity.value = 'DELIVERED'
  const html = await renderTemplate('ParcelBoardPanel.vue', panel, { StaffParcelDetail: {}, SettlementLedgerPanel: {} })
  assert.match(html, /实际签收日期/)
  const advanced = html.indexOf('<details class="extra-filters"')
  const date = html.indexOf('aria-label="发生日期（北京时间）"')
  assert.ok(date >= 0 && advanced > date, 'required date is outside the collapsible details')
  assert.doesNotMatch(html.slice(advanced, html.indexOf('</details>', advanced)), /type="date"/)
  panel.businessDate.value = ''
  panel.applyFilters()
  assert.equal(fetch.mock.callCount(), 0)
  assert.match(panel.filterError.value, /请选择发生日期/)
  panel.businessDate.value = '2026-12-31'
  panel.applyFilters()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(fetch.mock.callCount(), 1)
  assert.equal(panel.filterError.value, '')
  const url = new URL(fetch.mock.calls[0].arguments[0], 'http://test.local')
  assert.equal(url.searchParams.get('activity'), 'DELIVERED')
  assert.equal(url.searchParams.get('businessDate'), '2026-12-31')
})

test('概览每次刷新只发一次请求并保留最近成功的结果', async t => {
  const overviewData = {
    asOf: '2026-12-12T11:30:00+08:00', businessDate: '2026-12-12',
    pendingAreaCount: 2, unassignedCount: 0, onLeaveUncollectedCount: 0, workers: [],
    current: [{ count: 2, filter: { displayState: 'PENDING_STATION_RETURN' } }],
    today: [{ count: 0, filter: { activity: 'DELIVERED', businessDate: '2026-12-12' } }],
    workQueue: [
      { waybillNo: '0007', queueKind: 'DELIVERY_PROBLEM', displayState: 'OUT_FOR_DELIVERY', holder: { kind: 'WORKER', name: '陈立' },
        lastEventType: 'DELIVERY_FAILED', lastEventAt: '2026-12-11T09:30:00+08:00' },
      { waybillNo: '0008', queueKind: 'DELIVERY_PROBLEM', displayState: 'IN_STATION', holder: { kind: 'NETWORK', name: '网点' },
        lastEventType: 'COURIER_LOAD_RETURNED', lastEventAt: '2026-12-12T10:30:00+08:00' },
      { waybillNo: '0009', queueKind: 'QUARANTINE', displayState: 'QUARANTINED', holder: { kind: 'NETWORK', name: '网点' },
        lastEventType: 'INBOUND_QUARANTINED', lastEventAt: '2026-12-12T10:40:00+08:00' },
    ],
  }
  const panel = setupPanel('DispatchOverviewPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} }, './api': api,
    './StaffParcelDetail.vue': {},
    './dispatchOverview': loadModule('dispatchOverview', { './api': api }),
    './parcelBoard': loadModule('parcelBoard', { './api': api }), './stationTime': loadModule('stationTime'),
  })
  let response = json({ detail: '服务暂不可用' }, 503)
  const fetch = t.mock.method(globalThis, 'fetch', async path => {
    assert.equal(path, '/api/v1/staff/dashboard/overview')
    return response
  })
  await panel.loadOverview()
  const detailPanels = { StaffParcelDetail: {} }
  const initialFailure = await renderTemplate('DispatchOverviewPanel.vue', panel, detailPanels)
  assert.match(initialFailure, /role="alert"[^>]*>刷新概览失败。/)
  assert.doesNotMatch(initialFailure, /今日发生量|暂无未结配送问题或隔离待办/)
  response = json(overviewData)
  await panel.loadOverview()
  const success = await renderTemplate('DispatchOverviewPanel.vue', panel, detailPanels)
  assert.match(success, /历史待返站\s*<strong>2<\/strong>/)
  assert.match(success, /配送受阻/)
  assert.match(success, /配送员仍保管，联系配送员；回库后由网点核实/)
  assert.match(success, /问题件待核实/)
  assert.match(success, /网点已保管，核实并记录处理结果/)
  assert.equal((success.match(/去问题件处理/g) ?? []).length, 1, '仅实物已回网点的问题件可以进入处理')
  assert.match(success, /去入站核对/)
  assert.match(success, /实际签收\s*<strong>0<\/strong>/)
  assert.match(success, /class="attention"/)
  assert.match(success, /<details class="secondary-metrics">/)
  assert.ok(success.indexOf('异常待办') < success.indexOf('配送安排'))
  assert.match(success, /1 天 2 小时/)
  assert.match(success, /0007/)
  assert.match(success, /陈立/)
  response = json({ detail: '服务暂不可用' }, 503)
  await panel.loadOverview()
  const stale = await renderTemplate('DispatchOverviewPanel.vue', panel, detailPanels)
  assert.match(stale, /刷新概览失败/)
  assert.match(stale, /最近成功读取于/)
  assert.equal(panel.overview.value.current[0].count, 2)
  assert.equal(fetch.mock.callCount(), 3)
})

test('概览刷新重查当前运单，子面板重新加载并保留结算展开，忽略切单和关闭后的响应', async t => {
  const panel = setupPanel('DispatchOverviewPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} }, './api': api,
    './StaffParcelDetail.vue': {},
    './dispatchOverview': loadModule('dispatchOverview', { './api': api }),
    './parcelBoard': loadModule('parcelBoard', { './api': api }), './stationTime': loadModule('stationTime'),
  })
  const overview = { asOf: '2026-12-12T11:30:00+08:00', businessDate: '2026-12-12', current: [], today: [], workQueue: [] }
  const parcel = (waybillNo, displayState) => ({
    parcelId: waybillNo, waybillNo, displayState, status: 'RECEIVED', events: [],
  })
  const requests = []
  t.mock.method(globalThis, 'fetch', (path, { signal }) => {
    if (path === '/api/v1/staff/dashboard/overview') return Promise.resolve(json(overview))
    return new Promise(resolve => requests.push({ path, signal, resolve }))
  })
  const render = () => renderTemplate('DispatchOverviewPanel.vue', panel, {
    StaffParcelDetail: {
      props: ['parcel', 'settlementExpanded'],
      template: '<p>详情 {{ parcel.waybillNo }} {{ parcel.displayState }} 结算:{{ settlementExpanded }}</p>',
    },
  })

  // 从已有详情开始，避开首次点击定位焦点所需的浏览器 DOM。
  panel.selectedWaybill.value = '0007'
  panel.detail.value = parcel('0007', 'OUT_FOR_DELIVERY')
  panel.showSettlement.value = true
  const opened = await render()
  assert.match(opened, /详情 0007 OUT_FOR_DELIVERY 结算:true/)
  const refresh = panel.refreshOverview()
  assert.match(requests[0].path, /waybillNo=0007$/)
  const loading = await render()
  assert.match(loading, /正在查件/)
  assert.doesNotMatch(loading, /详情 0007/)
  requests[0].resolve(json({ detail: '查件超时' }, 503))
  await refresh
  const failed = await render()
  assert.match(failed, /查件超时/)
  assert.match(failed, /重试查件/)
  assert.equal(panel.showSettlement.value, true)

  const retry = panel.loadDetail(panel.selectedWaybill.value)
  requests[1].resolve(json(parcel('0007', 'DELIVERED')))
  await retry
  const recovered = await render()
  assert.match(recovered, /详情 0007 DELIVERED 结算:true/)
  assert.doesNotMatch(recovered, /查件超时/)

  const lateRefresh = panel.refreshOverview()
  const openAnother = panel.openDetail('0008')
  assert.equal(requests[2].signal.aborted, true)
  requests[3].resolve(json(parcel('0008', 'STATION_RETURNED')))
  await openAnother
  requests[2].resolve(json({ detail: '已过期的错误' }, 503))
  await lateRefresh
  assert.equal(panel.detail.value.waybillNo, '0008')
  assert.equal(panel.showSettlement.value, false)
  assert.equal(panel.detailError.value, '')

  const closedRefresh = panel.refreshOverview()
  panel.closeDetail()
  assert.equal(requests[4].signal.aborted, true)
  requests[4].resolve(json(parcel('0008', 'STATION_RETURNED')))
  await closedRefresh
  assert.equal(panel.detail.value, null)
  assert.doesNotMatch(await render(), /关闭详情/)
})

test('指标下钻沿用服务器返回的业务日，查询失败不渲染空列表', async t => {
  const panel = setupPanel('ParcelBoardPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': api, './StaffParcelDetail.vue': {}, './SettlementLedgerPanel.vue': {},
    './stationTime': loadModule('stationTime'), './parcelBoard': loadModule('parcelBoard', { './api': api }),
  }, { initialFilter: { activity: 'DELIVERED', businessDate: '2026-12-11' } })
  const fetch = t.mock.method(globalThis, 'fetch', async () => json({ detail: '运单查询超时' }, 503))
  assert.equal(panel.reassignReason.value, '')
  panel.selectedIds.value = new Set(['previous-page'])
  const loading = panel.load()
  assert.equal(panel.selectedIds.value.size, 0, '切换筛选时立即清空旧票')
  await loading
  await panel.submitReassign()
  assert.equal(fetch.mock.callCount(), 1)
  const url = new URL(fetch.mock.calls[0].arguments[0], 'http://test.local')
  assert.deepEqual(Object.fromEntries(url.searchParams), {
    page: '1', pageSize: '20', activity: 'DELIVERED', businessDate: '2026-12-11',
  })
  const html = await renderTemplate('ParcelBoardPanel.vue', panel, { StaffParcelDetail: {}, SettlementLedgerPanel: {} })
  assert.match(html, /role="alert"/)
  assert.match(html, /运单查询超时/)
  assert.doesNotMatch(html, /共 0 票|暂无符合筛选条件的运单/)
})

test('调度概览透传服务器下钻筛选，演示入口仍受可用性控制', () => {
  const template = templateOf('App.vue')
  const source = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
  assert.match(template, /v-if="consoleView === 'overview'"/)
  assert.match(template, /v-else-if="consoleView === 'parcels'"/)
  assert.match(template, /<DispatchOverviewPanel[^>]*@open-parcels="openParcels"/)
  assert.match(template, /:initial-filter="boardFilter"/)
  assert.match(template, /v-if="showcase" class="panel demo-dock"/)
  assert.match(template, /v-if="showcase" class="demo-banner">合成演示环境/)
  assert.match(source, /gotoConsole\('parcels', filter\)/)
  assert.doesNotMatch(source, /loadOverview|\.slice\(0, 30\)|signRate|stale24/)
  const side = template.split('<nav class="side-nav"')[1]?.split('</nav>')[0]
  assert.match(side ?? '', /<button type="button"[^>]*>运单<\/button>/)
  assert.doesNotMatch(side ?? '', /客服工单|技术监控|故障演练/)
  assert.match(source, /get\('view'\) === 'observability'/)
  assert.match(template, /<SettlementLedgerPanel[^>]+@session-expired="sessionExpired"/)
  assert.doesNotMatch(side ?? '', /<a href="#console-/)
})
