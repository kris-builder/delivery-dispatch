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

const recipientApi = loadModule('recipientApi', { './api': api })
const { getRecipientPickupCode, putRecipientPreference } = recipientApi
const { batchStaffEstimates, deliveryProofLink } = loadModule('etaApi', { './api': api })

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

test('运单视图为状态桶 + 主表 + 侧滑详情结构', () => {
  const template = templateOf('ParcelBoardPanel.vue')
  assert.match(template, /v-for="item in buckets"/)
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

test('收件人详情首屏含横向四步进度', () => {
  const template = templateOf('RecipientPage.vue')
  assert.match(template, /class="h-stepper"/)
  assert.match(template, /aria-label="履约进度"/)
  assert.match(template, /:aria-current="step\.state === 'current' \|\| step\.state === 'failed' \? 'step' : undefined"/)
})

test('运单工作台使用服务端分页并显示真实字段', () => {
  const source = readFileSync(new URL('../src/ParcelBoardPanel.vue', import.meta.url), 'utf8')
  const template = templateOf('ParcelBoardPanel.vue')
  assert.match(source, /listStaffParcels/)
  assert.doesNotMatch(source, /inbound-batches|DEMO_ROWS|demoRows/)
  for (const field of ['recipientName', 'maskedPhone', 'address', 'actorName', 'actorRole']) {
    assert.ok(template.includes(field), field)
  }
  assert.match(template, /上一页/)
  assert.match(template, /下一页/)
})

test('员工分页、精确查件及批量估时使用不同的请求契约', async t => {
  const parcel = {
    parcelId: '7', waybillNo: '000007', status: 'RECEIVED',
    recipientName: '测试收件人', maskedPhone: '100****0037', address: '测试路 12 号',
    events: [{ type: 'COURIER_PICKED_UP', actorName: '陈**', actorRole: 'NETWORK_COURIER' }],
    estimate: { availabilityStatus: 'AVAILABLE', etaFrom: '2026-12-08T18:00:00+08:00',
      etaUntil: '2026-12-08T18:30:00+08:00' },
  }
  const page = { items: [parcel], page: 2, pageSize: 20, total: 21 }
  const batch = { items: { '7': { ...parcel.estimate, parcelStage: 'OUT_FOR_DELIVERY', actualDelivery: null } } }
  const fetch = t.mock.method(globalThis, 'fetch', async (path, options) => {
    const url = new URL(path, 'http://test.local')
    assert.equal(options.credentials, 'same-origin')
    if (url.pathname.endsWith('/auth/csrf')) return json({ headerName: 'X-XSRF-TOKEN', token: 'csrf' })
    if (url.pathname.endsWith('route-estimates:batch')) {
      assert.equal(url.pathname, '/api/v1/staff/route-estimates:batch')
      assert.equal(options.method, 'POST')
      assert.equal(options.headers.get('X-XSRF-TOKEN'), 'csrf')
      assert.deepEqual(JSON.parse(options.body), { parcelIds: ['7'] })
      return json(batch)
    }
    assert.equal(url.pathname, '/api/v1/staff/parcels')
    const params = Object.fromEntries(url.searchParams)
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
  assert.deepEqual(await getStaffParcel('000007'), parcel)
  assert.deepEqual(await batchStaffEstimates(['7']), batch)
  assert.equal(fetch.mock.callCount(), 4)
})

test('收件人取件码保留前导零，409 和结构化偏好经现有 HTTP/CSRF 契约处理', async t => {
  const pickup = { parcelId: '7', waybillNo: '000007', pickupCode: '000031',
    stationName: '东驿站', stationAddress: '测试路 12 号', readyAt: '2026-12-08T18:00:00+08:00' }
  const preference = { parcelId: '7', homeOnly: false, timeWindow: '18:00-21:00',
    leaveAtDoor: true, contactPreference: 'SMS_ONLY' }
  let ready = true
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    assert.equal(options.credentials, 'same-origin')
    if (path === '/api/v1/auth/csrf') return json({ headerName: 'X-XSRF-TOKEN', token: 'csrf' })
    if (path === '/api/v1/me/parcels/7/pickup-code') {
      return ready ? json(pickup) : json({ code: 'PICKUP_CODE_UNAVAILABLE' }, 409)
    }
    assert.equal(path, '/api/v1/recipient/preferences')
    assert.equal(options.method, 'PUT')
    assert.equal(options.headers.get('X-XSRF-TOKEN'), 'csrf')
    const body = JSON.parse(options.body)
    assert.deepEqual(body, preference)
    return json(body)
  })
  assert.deepEqual(await getRecipientPickupCode('7'), pickup)
  ready = false
  await assert.rejects(getRecipientPickupCode('7'), { status: 409, code: 'PICKUP_CODE_UNAVAILABLE' })
  assert.deepEqual(await putRecipientPreference(preference), preference)
})

test('包裹详情渲染已授权的真实信息、取件码及人工核验分支', async () => {
  const readyAt = '2026-12-08T18:00:00+08:00'
  const pickupFact = { eventType: 'STATION_PICKUP_READY', label: '驿站已备好',
    occurredAt: readyAt, actorName: '徐**', actorRole: 'PICKUP_STATION_SORTER' }
  const state = {
    recipientSubtitle: '我的包裹', loading: false, busy: false, chatOpen: false, error: '',
    savingPreference: false, homeOnly: true, leaveAtDoor: true, customTimeWindow: '',
    timeWindow: '18:00-21:00', contactPreference: 'SMS_ONLY', etaFailed: false,
    closeParcel() {}, savePreference() {},
    session: { type: 'RECIPIENT' }, detail: { parcelId: '7', waybillNo: '000007',
      recipientName: '测试收件人', maskedPhone: '100****0037', address: '测试路 12 号',
      timeline: [pickupFact] },
    heroEvent: pickupFact, stepper: [], pickupFact, pickupLoading: false,
    visiblePickup: { pickupCode: '000031', stationName: '东驿站', readyAt },
    timelineDesc: [pickupFact], actorLabel, timeWindows: [{ value: '18:00-21:00', label: '晚间' }],
    classifyFromEventType: () => ({ tone: 'blue', label: '待取件' }),
    nodeTitle: event => event.label, formatBeijingTime: value => value,
  }
  const Shell = { inheritAttrs: false, render() { return this.$slots.default() } }
  const Empty = { render: () => null }
  const components = { PhoneShell: Shell, EtaPanel: Empty, ToastHost: Empty, TechDetails: Shell, AiChatPanel: Empty }
  const readyHtml = await renderTemplate('RecipientPage.vue', state, components)
  for (const expected of ['000031', '复制取件码', '测试收件人', '100****0037', '测试路 12 号', '驿站分拣员 徐**']) {
    assert.ok(readyHtml.includes(expected), expected)
  }
  assert.match(readyHtml, /<option value="SMS_ONLY">短信通知<\/option>/)
  assert.match(readyHtml, /<option value="18:00-21:00">晚间<\/option>/)
  assert.match(readyHtml, /<input[^>]*type="checkbox"[^>]*checked/)
  const fallbackHtml = await renderTemplate('RecipientPage.vue', { ...state, visiblePickup: null }, components)
  assert.match(fallbackHtml, /出示运单号与收件手机号/)
  assert.match(fallbackHtml, /复制运单号/)
  assert.doesNotMatch(fallbackHtml, /000031|复制取件码/)
})

test('收件页按履约状态加载取件码并用服务端保存结果回显偏好', async t => {
  const parcelBoard = loadModule('parcelBoard', { './api': api })
  const scope = vue.effectScope()
  t.after(() => scope.stop())
  const panel = scope.run(() => setupPanel('RecipientPage.vue', {
    vue: { ...vue, onMounted: () => {} }, './api': api, './parcelBoard': parcelBoard,
    './etaApi': { startEtaRefresh: () => () => {} }, './demoData': {}, './toast': { notify() {} },
    './EtaPanel.vue': {}, './ToastHost.vue': {}, './PhoneShell.vue': {}, './AiChatPanel.vue': {},
    './TechDetails.vue': {}, './recipientApi': recipientApi,
  }))
  const readyEvent = { eventType: 'STATION_PICKUP_READY', occurredAt: '2026-12-08T18:00:00+08:00' }
  const parcel = {
    parcelId: '7', waybillNo: '000007', timeline: [readyEvent], homeOnly: false,
    preferenceTimeWindow: '09:00-12:00', preferenceContactMode: 'CALL_BEFORE', preferenceLeaveAtDoor: false,
  }
  const write = { parcelId: '7', homeOnly: true, timeWindow: '18:00-21:00',
    leaveAtDoor: true, contactPreference: 'SMS_ONLY' }
  let pickupRequests = 0
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    if (path === '/api/v1/me/parcels/7/pickup-code') {
      pickupRequests++
      return json({ code: 'PICKUP_CODE_UNAVAILABLE' }, 409)
    }
    if (path === '/api/v1/auth/csrf') return json({ headerName: 'X-XSRF-TOKEN', token: 'csrf' })
    if (path === '/api/v1/recipient/preferences') {
      assert.deepEqual(JSON.parse(options.body), write)
      return json({ ...write, timeWindow: '14:00-18:00' })
    }
    assert.equal(path, '/api/v1/me/parcels/7')
    return json(parcel)
  })
  await panel.openParcel('7')
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(pickupRequests, 1)
  assert.equal(panel.pickupLoading.value, false)
  assert.equal(panel.visiblePickup.value, null)
  assert.equal(panel.timeWindow.value, '09:00-12:00')
  assert.equal(panel.contactPreference.value, 'CALL_BEFORE')
  panel.homeOnly.value = true
  panel.timeWindow.value = '18:00-21:00'
  panel.leaveAtDoor.value = true
  panel.contactPreference.value = 'SMS_ONLY'
  await panel.savePreference()
  assert.equal(panel.detail.value.preferenceLeaveAtDoor, true)
  assert.equal(panel.detail.value.preferenceContactMode, 'SMS_ONLY')
  assert.equal(panel.timeWindow.value, '14:00-18:00')
  assert.equal(pickupRequests, 1)
  parcel.timeline = [{ ...readyEvent, eventType: 'STATION_PICKED_UP' }]
  await panel.openParcel('7')
  assert.equal(pickupRequests, 1)
})

test('签收凭证使用实际交付字段，只渲染可导航的 HTTP 链接', async () => {
  const actual = { deliveredAt: '2026-12-08T18:00:00+08:00', kind: 'DELIVERED_TO_RECIPIENT',
    destination: null, proofUrl: '/demo-proof/signoff-sample' }
  const state = { actual, proofLink: deliveryProofLink(actual.proofUrl), format: value => value }
  assert.match(await renderTemplate('EtaPanel.vue', state), /href="\/demo-proof\/signoff-sample"[^>]*>查看签收凭证/)
  for (const value of [null, 'javascript:alert(1)', '//example.com/proof', '/\\example.com/proof', '/\t/example.com/proof']) {
    assert.equal(deliveryProofLink(value), null)
    assert.doesNotMatch(await renderTemplate('EtaPanel.vue', { ...state, proofLink: deliveryProofLink(value) }), /查看签收凭证/)
  }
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

test('运单台请求翻页并防止过期筛选响应覆盖内嵌 ETA', async t => {
  const { createStationTime } = loadModule('stationTime')
  const parcelBoard = loadModule('parcelBoard', { './api': api })
  const panel = setupPanel('ParcelBoardPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': api, './EtaPanel.vue': {}, './TripPositionPanel.vue': {}, './SettlementLedgerPanel.vue': {}, './ParcelTracePanel.vue': {},
    './etaApi': { batchStaffEstimates },
    './stationTime': { createStationTime }, './parcelBoard': parcelBoard,
  })
  const latestAt = '2026-12-08T18:00:00+08:00'
  const parcel = {
    parcelId: '7', waybillNo: '000007', status: 'RECEIVED',
    displayState: 'OUT_FOR_DELIVERY', holder: { kind: 'WORKER', name: '当前配送员' },
    recipientName: '测试收件人', maskedPhone: '100****0037', address: '测试路 12 号',
    events: [{ type: 'SOMETHING_NEW', occurredAt: latestAt, actorName: '陈**', actorRole: 'NETWORK_COURIER' }],
    estimate: { availabilityStatus: 'AVAILABLE', etaFrom: latestAt,
      etaUntil: '2026-12-08T18:30:00+08:00' },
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
  assert.match(panel.etaLabel(row), /18:00.*18:30/)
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

test('概览每次刷新只发一次请求并保留最近成功的结果', async t => {
  const overviewData = {
    asOf: '2026-12-12T11:30:00+08:00', businessDate: '2026-12-12',
    current: [{ count: 2, filter: { displayState: 'PENDING_STATION_RETURN' } }],
    today: [{ count: 0, filter: { activity: 'DELIVERED', businessDate: '2026-12-12' } }],
    workQueue: [{ waybillNo: '0007', displayState: 'PENDING_STATION_RETURN', holder: { kind: 'WORKER', name: '陈立' },
      lastEventType: 'DELIVERY_FAILED', lastEventAt: '2026-12-11T09:30:00+08:00' }],
  }
  const panel = setupPanel('DispatchOverviewPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} }, './api': api,
    './SettlementLedgerPanel.vue': {}, './ParcelTracePanel.vue': {},
    './dispatchOverview': loadModule('dispatchOverview', { './api': api }),
    './EtaPanel.vue': {}, './TripPositionPanel.vue': {},
    './parcelBoard': loadModule('parcelBoard', { './api': api }), './stationTime': loadModule('stationTime'),
  })
  let response = json({ detail: '服务暂不可用' }, 503)
  const fetch = t.mock.method(globalThis, 'fetch', async path => {
    assert.equal(path, '/api/v1/staff/dashboard/overview')
    return response
  })
  await panel.loadOverview()
  const detailPanels = { EtaPanel: {}, TripPositionPanel: {} }
  const initialFailure = await renderTemplate('DispatchOverviewPanel.vue', panel, detailPanels)
  assert.match(initialFailure, /role="alert"[^>]*>刷新概览失败。/)
  assert.doesNotMatch(initialFailure, /今日发生量|暂无返站或隔离待办/)
  response = json(overviewData)
  await panel.loadOverview()
  const success = await renderTemplate('DispatchOverviewPanel.vue', panel, detailPanels)
  assert.match(success, /待返站\s*<strong>2<\/strong>/)
  assert.match(success, /实际签收\s*<strong>0<\/strong>/)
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
    './SettlementLedgerPanel.vue': {}, './ParcelTracePanel.vue': {}, './EtaPanel.vue': {}, './TripPositionPanel.vue': {},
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
    SettlementLedgerPanel: { props: ['waybillNo'], template: '<p>结算 {{ waybillNo }}</p>' },
    EtaPanel: { template: '<p>估时子面板</p>' },
    TripPositionPanel: { template: '<p>配送进度子面板</p>' },
  })

  // 从已有详情开始，避开首次点击定位焦点所需的浏览器 DOM。
  panel.selectedWaybill.value = '0007'
  panel.detail.value = parcel('0007', 'OUT_FOR_DELIVERY')
  panel.showSettlement.value = true
  const opened = await render()
  assert.match(opened, /结算 0007/)
  assert.match(opened, /配送进度子面板/)
  const refresh = panel.refreshOverview()
  assert.match(requests[0].path, /waybillNo=0007$/)
  const loading = await render()
  assert.match(loading, /正在查件/)
  assert.doesNotMatch(loading, /结算 0007|估时子面板|配送进度子面板/)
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
  assert.match(recovered, /结算 0007/)
  assert.match(recovered, /估时子面板/)
  assert.doesNotMatch(recovered, /查件超时|配送进度子面板/)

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
    './api': api, './EtaPanel.vue': {}, './TripPositionPanel.vue': {}, './SettlementLedgerPanel.vue': {}, './ParcelTracePanel.vue': {},
    './etaApi': { batchStaffEstimates },
    './stationTime': loadModule('stationTime'), './parcelBoard': loadModule('parcelBoard', { './api': api }),
  }, { initialFilter: { activity: 'DELIVERED', businessDate: '2026-12-11' } })
  const fetch = t.mock.method(globalThis, 'fetch', async () => json({ detail: '运单查询超时' }, 503))
  await panel.load()
  assert.equal(fetch.mock.callCount(), 1)
  const url = new URL(fetch.mock.calls[0].arguments[0], 'http://test.local')
  assert.deepEqual(Object.fromEntries(url.searchParams), {
    page: '1', pageSize: '20', activity: 'DELIVERED', businessDate: '2026-12-11',
  })
  const html = await renderTemplate('ParcelBoardPanel.vue', panel, { EtaPanel: {}, TripPositionPanel: {} })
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
  assert.doesNotMatch(side ?? '', /客服工单/)
  assert.match(template, /<SettlementLedgerPanel[^>]+@session-expired="sessionExpired"/)
  assert.doesNotMatch(side ?? '', /<a href="#console-/)
})
