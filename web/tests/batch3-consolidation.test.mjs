import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'
import * as vue from 'vue'
import * as serverRenderer from 'vue/server-renderer'

function evaluate(source, dependencies) {
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  new Function('exports', 'require', outputText)(exports, path => {
    assert.ok(path in dependencies, `Missing dependency: ${path}`)
    return dependencies[path]
  })
  return exports
}

function loadModule(name, dependencies = {}) {
  return evaluate(readFileSync(new URL(`../src/${name}.ts`, import.meta.url), 'utf8'), dependencies)
}

function templateOf(filename) {
  const source = readFileSync(new URL(`../src/${filename}`, import.meta.url), 'utf8')
  return parse(source, { filename }).descriptor.template.content
}

function setupPanel(filename, deps, props = {}, emit = () => {}) {
  const source = readFileSync(new URL(`../src/${filename}`, import.meta.url), 'utf8')
  const { descriptor } = parse(source, { filename })
  const { content } = compileScript(descriptor, { id: filename })
  const { default: component } = evaluate(content, deps)
  return component.setup(props, { emit, expose: () => {} })
}

async function renderTemplate(filename, state, components = {}) {
  const { code, errors } = compileTemplate({
    source: templateOf(filename), filename, id: filename, ssr: true, ssrCssVars: [],
  })
  assert.deepEqual(errors, [])
  const { ssrRender } = evaluate(code, { vue, 'vue/server-renderer': serverRenderer })
  return serverRenderer.renderToString(vue.createSSRApp({ setup: () => ({ ...state }), ssrRender, components }))
}

const api = loadModule('api')
const parcelBoard = loadModule('parcelBoard', { './api': api })
const stationTime = loadModule('stationTime')

test('3.1 调度导航去除重复规划/分拨入口，按核心履约、更多业务与基础管理收敛', () => {
  const template = templateOf('App.vue')
  const topNav = template.split('<nav class="top-nav">')[1]?.split('</nav>')[0] ?? ''
  assert.doesNotMatch(topNav, /planning-draft\.html/, '顶栏不应重复放置配送草案入口')
  assert.doesNotMatch(topNav, /驿站分拨/, '顶栏不应重复放置驿站分拨入口')

  const sideNav = template.split('<nav class="side-nav"')[1]?.split('</nav>')[0] ?? ''
  assert.match(sideNav, /调度概览/)
  assert.match(sideNav, /入站批次/)
  assert.match(sideNav, /运单/)
  assert.match(sideNav, /更多业务/)
  assert.doesNotMatch(sideNav, /人工调度（配送草案）/, '配送草案已退役')
  assert.match(sideNav, /驿站交接/)
  assert.match(sideNav, /派费结算/)
  assert.match(sideNav, /基础管理/)
  assert.match(sideNav, /片区负责人与请假/)
})

test('3.2 三个员工入口统一复用 StaffParcelDetail，默认折叠原始事件并按权限展示派费', async () => {
  for (const file of ['DispatchOverviewPanel.vue', 'ParcelBoardPanel.vue', 'WaybillLookupPanel.vue']) {
    const src = readFileSync(new URL(`../src/${file}`, import.meta.url), 'utf8')
    assert.match(src, /import StaffParcelDetail from '\.\/StaffParcelDetail\.vue'/, `${file} 应复用 StaffParcelDetail`)
  }

  const parcel = {
    parcelId: '77',
    waybillNo: '000726080077',
    status: 'RECEIVED',
    displayState: 'STATION_RETURNED',
    holder: { kind: 'NETWORK', name: '江岸网点' },
    firstReceivedAt: '2026-12-25T08:00:00+08:00',
    receivedBatch: { id: '1', sourceBatchNo: 'LIVE-01' },
    area: { id: '2', name: '东片区' },
    pendingAreaReason: null,
    expectedBatches: [],
    recipientName: '张先生',
    maskedPhone: '100****0101',
    address: '江岸东路 1 号',
    events: [{ type: 'STATION_RETURN_RECEIVED', occurredAt: '2026-12-25T10:00:00+08:00', actorName: '徐**', actorRole: 'NETWORK_OPERATOR' }],
  }
  const stub = { render: () => null }
  const deps = {
    vue,
    './DeliveryOutcomePanel.vue': { default: stub },
    './ParcelTracePanel.vue': { default: stub },
    './SettlementLedgerPanel.vue': { default: stub },
    './WaybillBarcodeModal.vue': { default: stub },
    './inboundAreaReasons': { pendingAreaReasons: {} },
    './parcelBoard': parcelBoard,
    './stationTime': stationTime,
  }
  const dispatcherDetail = setupPanel('StaffParcelDetail.vue', deps, { parcel, canViewSettlement: true, active: true })
  const dispatcherHtml = await renderTemplate('StaffParcelDetail.vue', {
    ...dispatcherDetail, parcel, canViewSettlement: true, hideSettlementToggle: false, showBarcodeButton: false, active: true,
  }, { DeliveryOutcomePanel: stub, ParcelTracePanel: stub, SettlementLedgerPanel: stub, WaybillBarcodeModal: stub })
  assert.match(dispatcherHtml, /已收回/)
  assert.match(dispatcherHtml, /江岸网点/)
  assert.match(dispatcherHtml, /不会自动重新授权/)
  assert.match(dispatcherHtml, /查看派费流水/)
  // Raw events collapsed by default (<details ...> without open attribute)
  assert.match(dispatcherHtml, /<details class="raw-events" data-testid="raw-events-details">/)

  const operatorDetail = setupPanel('StaffParcelDetail.vue', deps, { parcel, canViewSettlement: false, active: true })
  const operatorHtml = await renderTemplate('StaffParcelDetail.vue', {
    ...operatorDetail, parcel, canViewSettlement: false, hideSettlementToggle: false, showBarcodeButton: false, active: true,
  }, { DeliveryOutcomePanel: stub, ParcelTracePanel: stub, SettlementLedgerPanel: stub, WaybillBarcodeModal: stub })
  assert.doesNotMatch(operatorHtml, /查看派费流水/, '操作员详情不应展示派费入口')
})

test('3.3 DeliveryOutcomePanel 按运单请求实际交付，签收后停止轮询', async () => {
  const requests = []
  const scope = vue.effectScope()
  const props = vue.reactive({ parcelId: '101' })
  const panel = scope.run(() => setupPanel('DeliveryOutcomePanel.vue', {
    vue: { ...vue, onBeforeUnmount: () => {} },
    './deliveryOutcomeApi': {
      staffOutcome: (parcelId, signal) => new Promise((resolve, reject) => {
        requests.push({ parcelId, signal, resolve, reject })
      }),
      startOutcomeRefresh: load => { void load(new AbortController().signal); return () => {} },
      deliveryProofLink: id => `/api/v1/staff/parcels/${id}/proof`,
    },
    './stationTime': stationTime,
  }, props))

  assert.equal(requests.length, 1)
  assert.equal(requests[0].parcelId, '101')
  requests[0].resolve({ parcelStage: 'DELIVERED', actualDelivery: { deliveredAt: '2026-12-25T11:28:00+08:00', kind: 'DELIVERED_TO_RECIPIENT' } })
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(panel.outcome.value.kind, 'DELIVERED_TO_RECIPIENT')
  scope.stop()
})

test('3.4 收件人页默认聚焦查件，送货要求只读折叠且无 AI 客服入口', () => {
  const template = templateOf('RecipientPage.vue')
  assert.doesNotMatch(template, /问 AI|AI 客服/, '收件人页不应挂载 AI 客服入口')
  assert.match(template, /<details class="panel preference-card"[^>]*>\s*<summary>送货要求<\/summary>/)
  assert.doesNotMatch(template, /保存送货要求|savePreference|允许驿站或柜自取/, '送货要求只读，不再提供主动修改表单')
  assert.doesNotMatch(template, /\/staff\//, '收件人页不得暴露任何员工专用接口')
})

test('3.5 统一使用“每票派费”“派费流水”“有效分拣件数”文案', () => {
  const ledgerSrc = readFileSync(new URL('../src/SettlementLedgerPanel.vue', import.meta.url), 'utf8')
  const creditsSrc = readFileSync(new URL('../src/SortCreditsPanel.vue', import.meta.url), 'utf8')
  const inboundSrc = readFileSync(new URL('../src/InboundBatchPanel.vue', import.meta.url), 'utf8')
  assert.match(ledgerSrc, /DELIVERY_FEE: '每票派费'/)
  assert.match(ledgerSrc, /派费流水/)
  assert.match(ledgerSrc, /不代表实发工资/)
  assert.match(creditsSrc, /有效分拣件数/)
  assert.match(creditsSrc, /不代表实发工资/)
  assert.match(inboundSrc, /有效分拣件数/)
})

function recipientDeps(recipientApi) {
  const stub = { default: { render: () => null } }
  return {
    vue,
    './DeliveryOutcomePanel.vue': stub,
    './ToastHost.vue': stub,
    './PhoneShell.vue': stub,
    './deliveryOutcomeApi': { startOutcomeRefresh: () => () => {} },
    './api': api,
    './demoData': loadModule('demoData'),
    './parcelBoard': parcelBoard,
    './toast': { notify: () => {} },
    './recipientApi': recipientApi,
  }
}
const flushRecipient = async () => { await new Promise(r => setImmediate(r)); await new Promise(r => setImmediate(r)) }
const readyDetail = () => ({
  parcelId: '101', waybillNo: '000726070001', agreedMethod: 'PICKUP', actualDelivery: null, businessContact: null,
  timeline: [{ eventType: 'STATION_PICKUP_READY', occurredAt: '2026-12-01T09:00:00+08:00', stationName: '江岸驿站', stationAddress: '江岸路 1 号' }],
})

test('3.6 取件码保留前导零，停留跨过截止时间自动清码，同票刷新不复活旧码', async () => {
  const scope = vue.effectScope()
  let codeCalls = 0
  const panel = scope.run(() => setupPanel('RecipientPage.vue', recipientDeps({
    getRecipientParcel: async () => readyDetail(),
    listRecipientParcels: async () => ({ items: [], page: 1, total: 0 }),
    getRecipientPickupCode: async () => {
      codeCalls += 1
      return { parcelId: '101', waybillNo: '000726070001', pickupCode: '000123', stationName: '江岸驿站', stationAddress: '江岸路 1 号', readyAt: '2026-12-01T09:00:00+08:00', expiresAt: new Date(Date.now() + 50).toISOString() }
    },
  })))
  panel.detail.value = readyDetail()
  await flushRecipient()
  assert.equal(codeCalls, 1)
  assert.equal(panel.visiblePickup.value?.pickupCode, '000123', '六位码保留前导零')
  // 页面停留跨过截止时间：后端给出的 expiresAt 到期，定时器清码并降级人工核验。
  await new Promise(r => setTimeout(r, 120))
  assert.equal(panel.pickup.value, null, '过期后旧码清除')
  assert.equal(panel.visiblePickup.value, null, '过期后不再展示取件码与复制入口')
  // 同票刷新（备货时间未变）不会复活已清除的旧码，也不重复请求。
  panel.detail.value = readyDetail()
  await flushRecipient()
  assert.equal(panel.visiblePickup.value, null)
  assert.equal(codeCalls, 1, '同票刷新不复活旧码')
  scope.stop()
})

test('3.7 查码返回 409（过期/核销/查证失效）清除旧码降级人工核验，重新备货后重查', async () => {
  const scope = vue.effectScope()
  let codeCalls = 0
  const panel = scope.run(() => setupPanel('RecipientPage.vue', recipientDeps({
    getRecipientParcel: async () => readyDetail(),
    listRecipientParcels: async () => ({ items: [], page: 1, total: 0 }),
    getRecipientPickupCode: async () => {
      codeCalls += 1
      if (codeCalls === 1) throw new api.ApiError('当前运单没有可用的取件码。', 409, 'req-409', 'PICKUP_CODE_UNAVAILABLE')
      return { parcelId: '101', waybillNo: '000726070001', pickupCode: '000456', stationName: '江岸驿站', stationAddress: '江岸路 1 号', readyAt: '2026-12-02T09:00:00+08:00', expiresAt: new Date(Date.now() + 3600_000).toISOString() }
    },
  })))
  panel.detail.value = readyDetail()
  await flushRecipient()
  assert.equal(codeCalls, 1)
  assert.equal(panel.pickup.value, null, '409 时清除旧码')
  assert.equal(panel.visiblePickup.value, null, '409 时降级人工核验')
  // 重新备货（备货时间变化）触发重查，恢复有效取件码。
  const reshelf = readyDetail()
  reshelf.timeline = [{ eventType: 'STATION_PICKUP_READY', occurredAt: '2026-12-02T09:00:00+08:00', stationName: '江岸驿站', stationAddress: '江岸路 1 号' }]
  panel.detail.value = reshelf
  await flushRecipient()
  assert.equal(codeCalls, 2)
  assert.equal(panel.visiblePickup.value?.pickupCode, '000456')
  scope.stop()
})
