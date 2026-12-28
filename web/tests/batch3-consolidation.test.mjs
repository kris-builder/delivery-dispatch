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
