import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'
import { compileScript, compileTemplate, parse } from 'vue/compiler-sfc'
import * as vue from 'vue'
import * as serverRenderer from 'vue/server-renderer'
import { createStationTime } from '../src/stationTime.ts'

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
const batchScanApi = loadModule('batchScanApi')
const stationTimeModule = loadModule('stationTime')

test('1.1 在岗时间：按当前北京时间初始化并处理跨日，支持历史查询且不含 fixtures 引用', async () => {
  const st = createStationTime()
  // UTC 16:30 equals Beijing next-day 00:30 regardless of host/browser timezone
  assert.equal(st.nowInput(new Date('2026-12-25T16:30:00Z')), '2026-12-26T00:30')
  assert.equal(st.nowInput(new Date('2026-12-25T15:59:00Z')), '2026-12-25T23:59')

  const source = readFileSync(new URL('../src/StationQueryPanel.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(source, /fixtures\/station-01-query/)

  const requested = []
  let mountedHook = null
  const panel = setupPanel('StationQueryPanel.vue', {
    vue: { ...vue, onMounted: fn => { mountedHook = fn }, onBeforeUnmount: () => {} },
    './api': {
      ApiError: api.ApiError,
      requestJson: async path => {
        requested.push(path)
        return { items: [], page: 1, pageSize: 20, total: 0 }
      },
    },
    './StationSchedulingPanel.vue': { default: {} },
    './stationTime': stationTimeModule,
  }, { dispatcher: true })

  // Default input should be current Beijing business date (YYYY-MM-DD), never hardcoded 2026-11-25
  assert.notEqual(panel.dateInput.value, '2026-11-25')
  assert.match(panel.dateInput.value, /^\d{4}-\d{2}-\d{2}$/)

  mountedHook()
  await new Promise(resolve => setImmediate(resolve))
  const firstWorkersCall = requested.find(p => p.startsWith('/staff/workers?'))
  assert.ok(firstWorkersCall)
  assert.match(decodeURIComponent(firstWorkersCall), /date=\d{4}-\d{2}-\d{2}/)

  // Explicit historical date query still works and updates currentDate shared with StationSchedulingPanel
  panel.dateInput.value = '2026-11-25'
  panel.queryWorkers()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(panel.currentDate.value, '2026-11-25')
  assert.ok(requested.some(p => decodeURIComponent(p).includes('date=2026-11-25')))
})

test('固定负责人编辑只对调度开放，读取当前版本并按相同操作键重试', async () => {
  const area = { id: '9', code: 'EAST', name: '东片区', regularWorker: { id: '10', displayName: '小陈' } }
  const requested = []
  const writes = []
  const deps = {
    vue: { ...vue, onMounted: () => {}, onBeforeUnmount: () => {} },
    './api': {
      ApiError: api.ApiError,
      requestJson: async path => {
        requested.push(path)
        if (path === '/staff/areas/9/fixed-owner') return { areaId: '9', workerId: '10', version: 'v1' }
        if (path === '/staff/shift-couriers?page=1&pageSize=100') return { items: [{ id: '10', displayName: '小陈' }], page: 1, pageSize: 100, total: 101 }
        if (path === '/staff/shift-couriers?page=2&pageSize=100') return { items: [{ id: '11', displayName: '小刘' }], page: 2, pageSize: 100, total: 101 }
        if (path === '/staff/areas?page=1') return { items: [{ ...area, regularWorker: { id: '11', displayName: '小刘' } }], page: 1, pageSize: 20, total: 1 }
        assert.fail(path)
      },
      postJson: async (path, body, options) => {
        writes.push({ path, body, key: options.operationKey })
        if (writes.length === 1) throw new api.ApiError('暂时失败', 500, null)
        return { areaId: '9', workerId: '11', version: 'v2' }
      },
    },
    './StationSchedulingPanel.vue': { default: {} },
  }
  const operator = setupPanel('StationQueryPanel.vue', deps, { dispatcher: false })
  await operator.editOwner(area)
  await operator.saveOwner()
  assert.equal(requested.length, 0)
  assert.equal(writes.length, 0)
  const dispatcher = setupPanel('StationQueryPanel.vue', deps, { dispatcher: true })
  await dispatcher.editOwner(area)
  assert.equal(dispatcher.proposedWorker.value, '10')
  assert.equal(dispatcher.ownerChoices.value.length, 2)
  assert.ok(requested.includes('/staff/shift-couriers?page=2&pageSize=100'))
  dispatcher.proposedWorker.value = '11'
  await dispatcher.saveOwner()
  assert.equal(dispatcher.ownerError.value, '暂时失败')
  await dispatcher.saveOwner()
  assert.equal(writes.length, 2)
  assert.equal(writes[0].path, '/staff/areas/9/fixed-owner')
  assert.deepEqual(writes[0].body, { workerId: '11', expectedVersion: 'v1' })
  assert.ok(writes[0].key)
  assert.deepEqual(writes[0], writes[1])
  assert.equal(dispatcher.editing.value, null)
  assert.equal(dispatcher.areas.value.items[0].regularWorker.id, '11')
  assert.match(dispatcher.ownerStatus.value, /仅影响后续新自动分配件/)
  assert.match(templateOf('StationQueryPanel.vue'), /v-if="dispatcher && editing"/)
})

test('1.1 扫码入口：普通模式隐藏模拟扫码，演示模式可用且去掉投屏提示', () => {
  const appSource = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(appSource, /投屏演示就绪/)
  assert.match(appSource, /<CourierWorkbenchPanel[^>]*:showcase="showcase"/)

  const workbenchTemplate = templateOf('CourierWorkbenchPanel.vue')
  assert.match(workbenchTemplate, /v-if="props\.showcase && simulatedScanOptions\.length"/)

  const dockerfile = readFileSync(new URL('../Dockerfile', import.meta.url), 'utf8')
  assert.doesNotMatch(dockerfile, /COPY fixtures\//)
  const viteConfig = readFileSync(new URL('../vite.config.ts', import.meta.url), 'utf8')
  assert.doesNotMatch(viteConfig, /fixtures/)
})

test('1.2 离线签收保留代收类型，旧缺类型记录不静默按本人提交，已发待查证先查服务端回执', async t => {
  const storage = new Map()
  const mockLocalStorage = {
    getItem: key => storage.has(key) ? storage.get(key) : null,
    setItem: (key, value) => storage.set(key, String(value)),
    removeItem: key => storage.delete(key),
  }
  const prevWindow = globalThis.window
  const prevNav = globalThis.navigator
  const prevStorageDesc = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  Object.defineProperty(globalThis, 'localStorage', { value: mockLocalStorage, configurable: true })
  Object.defineProperty(globalThis, 'navigator', {
    value: {
      onLine: true,
      locks: { request: async (_name, fn) => await fn() },
    },
    configurable: true,
  })
  globalThis.window = {
    addEventListener() {},
    removeEventListener() {},
  }
  t.after(() => {
    globalThis.window = prevWindow
    if (prevStorageDesc) Object.defineProperty(globalThis, 'localStorage', prevStorageDesc)
    Object.defineProperty(globalThis, 'navigator', { value: prevNav, configurable: true })
  })

  const syncedBatches = []
  const receiptChecks = []
  let failNextSync = false
  let committedReceipts = new Map()
  let syncedEmits = 0
  let unmount
  let onLookup

  const mountOffline = (accountScope = '1:7:3') => {
    let onMountedCb = null
    const panel = setupPanel('OfflineSyncPanel.vue', {
      vue: { ...vue, onMounted: fn => { onMountedCb = fn }, onUnmounted: fn => { unmount = fn } },
      './api': {
        ApiError: api.ApiError,
        postJson: async (path, body, options) => {
          await options?.beforeSend?.()
          assert.equal(path, '/staff/scan-events/batch-sync')
          syncedBatches.push(JSON.parse(JSON.stringify(body.events)))
          if (failNextSync) {
            failNextSync = false
            throw new Error('network timeout')
          }
          return {
            accepted: body.events.map(e => e.clientEventId),
            rejected: [],
          }
        },
        requestJson: async path => {
          if (path === '/auth/session') {
            return { type: 'EMPLOYEE', role: 'NETWORK_COURIER', unitId: '1', employeeId: '7', workerId: '3' }
          }
          onLookup?.()
          receiptChecks.push(path)
          const id = decodeURIComponent(path.split('/').pop())
          if (committedReceipts.has(id)) return committedReceipts.get(id)
          throw new api.ApiError('未查到', 404, null, 'OPERATION_NOT_FOUND')
        },
      },
      './batchScanApi': batchScanApi,
    }, { accountScope, heldItems: [{waybillNo:'000FAMILY01', receivedEventId:'531'}] }, event => { if (event === 'synced') syncedEmits++ })
    onMountedCb()
    return panel
  }

  // Seed a legacy SIGNOFF record missing signType
  const scopeKey = 'courier-scan-queue:1:7:3'
  storage.set(scopeKey, JSON.stringify([
    {
      event: {
        clientEventId: 'legacy-sign-1',
        waybillNo: '000LEGACY01',
        action: 'SIGNOFF',
        occurredAt: '2026-12-05T10:00:00+08:00',
        payload: {},
      },
      status: 'pending',
    },
  ]))

  const panel = mountOffline('1:7:3')
  // Enqueue a FAMILY signoff
  panel.action.value = 'SIGNOFF'
  panel.signType.value = 'FAMILY'
  panel.waybill.value = '000FAMILY01'
  await panel.enqueue()

  // Simulate reload: remount from localStorage
  const reloaded = mountOffline('1:7:3')
  assert.equal(reloaded.queue.value.length, 2)
  assert.equal(reloaded.syncablePending.value[0].event.payload.receivedEventId, '531')
  assert.equal(reloaded.legacyPending.value.length, 1)
  assert.equal(reloaded.syncablePending.value.length, 1)
  assert.equal(reloaded.syncablePending.value[0].event.payload.signType, 'FAMILY')

  // First sync fails after sending (response lost) -> only FAMILY item is submitted, NEVER legacy missing signType
  failNextSync = true
  await reloaded.sync()
  assert.equal(syncedBatches.length, 1)
  assert.equal(syncedBatches[0].length, 1)
  assert.equal(syncedBatches[0][0].waybillNo, '000FAMILY01')
  assert.equal(syncedBatches[0][0].payload.signType, 'FAMILY')
  const familyId = syncedBatches[0][0].clientEventId
  assert.equal(reloaded.unknownPending.value.length, 1)

  // Server actually committed the FAMILY event before timeout -> next sync checks receipt first and marks accepted WITHOUT resending!
  committedReceipts.set(familyId, {
    clientEventId: familyId,
    committed: true,
    waybillNo: '000FAMILY01',
    eventType: 'DELIVERED_TO_RECIPIENT',
    signType: 'FAMILY',
    reasonCode: null,
  })
  await reloaded.sync()
  assert.ok(receiptChecks.some(p => p.includes(familyId)))
  assert.equal(syncedBatches.length, 1, '已查证服务端提交的记录不应重复提交')
  assert.equal(reloaded.queue.value.find(i => i.event.clientEventId === familyId).status, 'accepted')
  assert.equal(syncedEmits, 1)

  // Legacy missing signType record still pending and NOT submitted silently
  const legacyRow = reloaded.queue.value.find(i => i.event.clientEventId === 'legacy-sign-1')
  assert.equal(legacyRow.status, 'pending')
  assert.equal(legacyRow.event.payload.signType, undefined)

  // Verify legacy item against server (404 -> not committed), then explicitly confirm GUARD and sync
  reloaded.legacyChoices.value['legacy-sign-1'] = 'GUARD'
  await reloaded.confirmLegacySignType(legacyRow)
  assert.ok(receiptChecks.some(p => p.includes('legacy-sign-1')))
  await reloaded.sync()
  assert.equal(syncedBatches.length, 2)
  assert.equal(syncedBatches[1][0].clientEventId, 'legacy-sign-1')
  assert.equal(syncedBatches[1][0].payload.signType, 'GUARD')

  // 旧版本可能丢过响应，断网时不得将未查询的记录标记成“确认未提交”。
  const lost = { ...legacyRow, event: { ...legacyRow.event, clientEventId: 'lost-receipt' } }
  storage.set(scopeKey, JSON.stringify([lost]))
  committedReceipts.set('lost-receipt', {
    clientEventId: 'lost-receipt', committed: true, waybillNo: lost.event.waybillNo, signType: 'SELF',
  })
  const offline = mountOffline()
  offline.online.value = false
  offline.legacyChoices.value['lost-receipt'] = 'GUARD'
  await offline.confirmLegacySignType(lost)
  assert.equal(offline.queue.value[0].event.payload.signType, undefined)
  assert.ok(!offline.queue.value[0].verifiedUncommitted)
  offline.online.value = true
  await offline.confirmLegacySignType(offline.queue.value[0])
  await offline.sync()
  assert.equal(offline.queue.value[0].status, 'accepted')
  assert.equal(offline.queue.value[0].event.payload.signType, 'SELF')
  assert.equal(syncedBatches.length, 2, '已有回执的旧记录不能再次提交')

  // 兼容修复前已经被离线补录并误标记为未提交的数据。
  storage.set(scopeKey, JSON.stringify([{
    ...lost, verifiedUncommitted: true, event: { ...lost.event, payload: { signType: 'GUARD' } },
  }]))
  const migrated = mountOffline()
  await migrated.sync()
  assert.equal(migrated.queue.value[0].event.payload.signType, 'SELF')
  assert.equal(syncedBatches.length, 2)

  // 旧页面在回执返回前卸载，即便请求未能及时取消也不能继续写入。
  const interrupted = { ...lost, submittedUnknown: true,
    event: { ...lost.event, clientEventId: 'interrupted', payload: { signType: 'FAMILY' } } }
  storage.set(scopeKey, JSON.stringify([interrupted]))
  const leaving = mountOffline()
  onLookup = () => unmount()
  await leaving.sync()
  assert.equal(syncedBatches.length, 2)
  assert.deepEqual(JSON.parse(storage.get(scopeKey)), [interrupted])

  // Different account has isolated empty queue
  const other = mountOffline('1:8:4')
  assert.equal(other.queue.value.length, 0)
})

test('1.3 批次统计：2 签收 1 网点已收回展示正确，STATION_RETURNED 不计入待领件，待返站与隔离分开，无重复进度条', async () => {
  const emitted = []
  const component = { render: () => null }
  const panel = setupPanel('InboundBatchPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': api,
    './inboundAreaReasons': { pendingAreaReasons: {} },
    './AreaAssignmentPanel.vue': { default: component },
    './WaybillLookupPanel.vue': { default: component },
    './SortCreditsPanel.vue': { default: component },
    './QuarantineReviewPanel.vue': { default: component },
    './WaybillBarcodeModal.vue': { default: component },
    './stationTime': stationTimeModule,
    './parcelBoard': {},
  }, { dispatcher: true, showcase: true }, (event, payload) => emitted.push({ event, payload }))

  panel.detail.value = {
    id: '10',
    sourceBatchNo: 'LIVE-2026122501',
    expectedCount: 3,
    receivedCount: 3,
    assignedCount: 3,
    pendingAreaCount: 0,
    sortCreditCount: 3,
    expected: [
      { waybillNo: 'WB001', street: '江岸路', community: '东苑', progress: 'DELIVERED' },
      { waybillNo: 'WB002', street: '江岸路', community: '东苑', progress: 'DELIVERED' },
      { waybillNo: 'WB003', street: '江岸路', community: '东苑', progress: 'STATION_RETURNED' },
    ],
    quarantines: [],
    quarantineReviews: [],
  }

  const segMap = Object.fromEntries(panel.stageSegments.value.map(s => [s.key, s.count]))
  assert.equal(segMap.delivered, 2)
  assert.equal(segMap.ready, 0, 'STATION_RETURNED 不得计入待领件')
  assert.equal(segMap.delivering, 0)
  assert.equal(segMap.pendingReturn, 0)
  assert.equal(segMap.stationReturned, 1)
  assert.equal(segMap.quarantined, 0)

  const html = await renderTemplate('InboundBatchPanel.vue', {
    ...panel,
    dispatcher: true,
    mobile: false,
    showcase: true,
  }, {
    WaybillLookupPanel: component,
    WaybillBarcodeModal: component,
    QuarantineReviewPanel: component,
    AreaAssignmentPanel: component,
    SortCreditsPanel: component,
  })
  assert.match(html, /已签收 2 \/ 3/)
  assert.match(html, /待领件 0/)
  assert.doesNotMatch(html, /历史待返站 0/, '历史状态零值不显示')
  assert.match(html, /网点已收回 1/)
  assert.doesNotMatch(html, /<progress\b/, '应删除重复的 progress 元素')

  panel.detail.value.pendingAreaCount = 2
  panel.detail.value.expected[0].progress = 'PENDING_AREA'
  panel.detail.value.expected[1].progress = 'PENDING_AREA'
  panel.jumpToAnomaly('pendingArea')
  assert.deepEqual(emitted.pop(), { event: 'openParcels', payload: {
    batchId: '10', status: 'PENDING_AREA', scopeLabel: 'LIVE-2026122501 · 待补分',
  } })

  // Verify PENDING_STATION_RETURN and QUARANTINED are strictly separate & clickable
  panel.detail.value.expected[2].progress = 'PENDING_STATION_RETURN'
  panel.jumpToAnomaly('pendingReturn')
  assert.deepEqual(emitted, [{ event: 'openParcels', payload: { displayState: 'PENDING_STATION_RETURN' } }])
})

test('1.3 入库扫码命中其他批次自动定位并重试，免手工选批次', async () => {
  const component = { render: () => null }
  const line = (waybillNo) => ({ waybillNo, street: null, community: null, progress: 'EXPECTED' })
  const detail10 = { id: '10', sourceBatchNo: 'B-10', expectedCount: 1, receivedCount: 0, assignedCount: 0,
    pendingAreaCount: 0, sortCreditCount: 0, expected: [line('WB-A')], quarantines: [], quarantineReviews: [] }
  const detail20 = { ...detail10, id: '20', sourceBatchNo: 'B-20', expected: [line('WB-X')] }
  const summaries = [{ id: '10', sourceBatchNo: 'B-10', expectedCount: 1, receivedCount: 0 },
    { id: '20', sourceBatchNo: 'B-20', expectedCount: 1, receivedCount: 0 }]
  const posts = []
  const panel = setupPanel('InboundBatchPanel.vue', {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': {
      ApiError: api.ApiError,
      requestJson: async (path) => {
        if (path === '/staff/inbound-batches') return summaries
        if (path.startsWith('/staff/inbound-batches/locate?waybillNo=')) {
          return { id: '20', sourceBatchNo: 'B-20', expectedCount: 1, receivedCount: 0 }
        }
        if (path === '/staff/inbound-batches/10') return detail10
        if (path === '/staff/inbound-batches/20') return detail20
        throw new Error('unexpected read ' + path)
      },
      postJson: async (path, body) => {
        posts.push(path)
        if (path === '/staff/inbound-batches/10/receipts') {
          throw new api.ApiError('此运单在本网点另一批次的应到清单', 409, null, 'INBOUND_BATCH_MISMATCH')
        }
        if (path === '/staff/inbound-batches/20/receipts') {
          return { status: 'RECEIVED', waybillNo: body.waybillNo, area: { id: '1', name: '东片区' }, pendingAreaReason: null }
        }
        throw new Error('unexpected post ' + path)
      },
    },
    './inboundAreaReasons': { pendingAreaReasons: {} },
    './AreaAssignmentPanel.vue': { default: component },
    './WaybillLookupPanel.vue': { default: component },
    './SortCreditsPanel.vue': { default: component },
    './QuarantineReviewPanel.vue': { default: component },
    './WaybillBarcodeModal.vue': { default: component },
    './stationTime': stationTimeModule,
    './parcelBoard': {},
  }, { dispatcher: false })
  panel.batches.value = summaries
  panel.selected.value = '10'
  panel.detail.value = detail10
  panel.scanning.value = true
  panel.waybill.value = 'WB-X'
  panel.queueScan()
  for (let i = 0; i < 50 && panel.queue.value.length; i++) await new Promise(r => setTimeout(r, 5))
  assert.equal(panel.selected.value, '20', '应自动切换到应到批次')
  assert.deepEqual(posts, ['/staff/inbound-batches/10/receipts', '/staff/inbound-batches/20/receipts'])
  assert.equal(panel.queue.value.length, 0)
  assert.match(panel.history.value[0].message, /东片区/)
})

test('1.3 演练文案：统一本实例 Outbox 投递措辞并基于实际查询刷新剩余积压', async () => {
  const source = readFileSync(new URL('../src/ObservabilityPanel.vue', import.meta.url), 'utf8')
  assert.match(source, /暂停本实例 Outbox 投递/)
  assert.match(source, /恢复投递/)
  assert.doesNotMatch(source, /已恢复消息消费并立即排空|暂停消息消费|恢复消费并排空积压/)
})
