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
  assert.match(sideNav, /人工调度（配送草案）/)
  assert.match(sideNav, /驿站交接/)
  assert.match(sideNav, /派费结算/)
  assert.match(sideNav, /基础管理/)
  assert.match(sideNav, /员工班次与片区/)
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
    './EtaPanel.vue': { default: stub },
    './ParcelTracePanel.vue': { default: stub },
    './SettlementLedgerPanel.vue': { default: stub },
    './TripPositionPanel.vue': { default: stub },
    './WaybillBarcodeModal.vue': { default: stub },
    './inboundAreaReasons': { pendingAreaReasons: {} },
    './parcelBoard': parcelBoard,
    './stationTime': stationTime,
  }
  const dispatcherDetail = setupPanel('StaffParcelDetail.vue', deps, { parcel, canViewSettlement: true, active: true })
  const dispatcherHtml = await renderTemplate('StaffParcelDetail.vue', {
    ...dispatcherDetail, parcel, canViewSettlement: true, hideSettlementToggle: false, showBarcodeButton: false, active: true,
  }, { EtaPanel: stub, ParcelTracePanel: stub, SettlementLedgerPanel: stub, TripPositionPanel: stub, WaybillBarcodeModal: stub })
  assert.match(dispatcherHtml, /已收回/)
  assert.match(dispatcherHtml, /江岸网点/)
  assert.match(dispatcherHtml, /不会自动重新授权/)
  assert.match(dispatcherHtml, /查看派费流水/)
  // Raw events collapsed by default (<details ...> without open attribute)
  assert.match(dispatcherHtml, /<details class="raw-events" data-testid="raw-events-details">/)

  const operatorDetail = setupPanel('StaffParcelDetail.vue', deps, { parcel, canViewSettlement: false, active: true })
  const operatorHtml = await renderTemplate('StaffParcelDetail.vue', {
    ...operatorDetail, parcel, canViewSettlement: false, hideSettlementToggle: false, showBarcodeButton: false, active: true,
  }, { EtaPanel: stub, ParcelTracePanel: stub, SettlementLedgerPanel: stub, TripPositionPanel: stub, WaybillBarcodeModal: stub })
  assert.doesNotMatch(operatorHtml, /查看派费流水/, '操作员详情不应展示派费入口')
})

test('3.3 TripPositionPanel 仅在派送中且详情可见时请求，换票或关闭后旧响应不得回填', async () => {
  const requests = []
  const scope = vue.effectScope()
  const props = vue.reactive({ parcelId: '101', displayState: 'DELIVERED', visible: true })
  const panel = scope.run(() => setupPanel('TripPositionPanel.vue', {
    vue: { ...vue, onUnmounted: () => {} },
    './api': {
      ApiError: api.ApiError,
      requestJson: (path, { signal }) => new Promise((resolve, reject) => {
        requests.push({ path, signal, resolve, reject })
      }),
    },
    './parcelBoard': parcelBoard,
    './stationTime': stationTime,
  }, props))

  // Terminal state DELIVERED -> must NOT issue any position request!
  assert.equal(requests.length, 0, '终态运单不应请求配送员位置')

  // Switch to OUT_FOR_DELIVERY -> issues request for 102
  props.parcelId = '102'
  props.displayState = 'OUT_FOR_DELIVERY'
  await vue.nextTick()
  assert.equal(requests.length, 1)
  assert.match(requests[0].path, /\/102\/trip-position$/)

  // Switch to another parcel 103 before 102 responds -> 102 aborted and late response ignored!
  props.parcelId = '103'
  await vue.nextTick()
  assert.equal(requests[0].signal.aborted, true)
  assert.equal(requests.length, 2)
  assert.match(requests[1].path, /\/103\/trip-position$/)

  // Late response for 102 must NOT backfill 103
  requests[0].resolve({ status: 'AVAILABLE', courierName: '旧运单配送员', position: null, remainingStops: 5, nearbyAddress: null })
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(panel.view.value, null)

  // Valid response for 103 applies
  requests[1].resolve({ status: 'AVAILABLE', courierName: '陈立', position: null, remainingStops: 1, nearbyAddress: null })
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(panel.view.value.courierName, '陈立')

  // Closing detail (visible=false) clears state and stops further queries
  props.visible = false
  await vue.nextTick()
  assert.equal(panel.view.value, null)
  scope.stop()
})

test('3.4 收件人页默认聚焦查件，偏好折叠且客服仅从具体运单发起', () => {
  const template = templateOf('RecipientPage.vue')
  assert.doesNotMatch(template, /问 AI/, '不应在包裹列表顶栏挂载脱离具体运单的通用 AI 入口')
  assert.match(template, /<details class="panel preference-card"[^>]*>\s*<summary>配送偏好设置<\/summary>/)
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
