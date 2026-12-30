import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { compileScript, parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'
import * as stationTime from '../src/stationTime.ts'

class MockApiError extends Error {
  constructor(message, status, requestId = null, code = null, conflicts = []) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.requestId = requestId
    this.code = code
    this.conflicts = conflicts
  }
}

function loadPanel(api, filename = 'CourierWorkbenchPanel.vue', onMounted = () => {}, onUnmounted = () => {}) {
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  const { descriptor, errors } = parse(source, { filename })
  assert.deepEqual(errors, [])
  const { content } = compileScript(descriptor, { id: 'courier-workbench-panel' })
  const { outputText } = ts.transpileModule(content, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const dependencies = {
    vue: { ...vue, onMounted, onUnmounted },
    './api': { ApiError: MockApiError, ...api },
    './stationTime': stationTime,
    './OfflineSyncPanel.vue': { default: {} },
  }
  const batchScanSource = readFileSync(new URL('../src/batchScanApi.ts', import.meta.url), 'utf8')
  const batchScanModule = ts.transpileModule(batchScanSource, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const batchScanApi = {}
  new Function('require', 'exports', batchScanModule.outputText)(name => dependencies[name], batchScanApi)
  dependencies['./batchScanApi'] = batchScanApi
  const deliverySource = readFileSync(new URL('../src/courierDeliveryApi.ts', import.meta.url), 'utf8')
  const deliveryModule = ts.transpileModule(deliverySource, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const deliveryApi = {}
  new Function('require', 'exports', deliveryModule.outputText)(name => dependencies[name], deliveryApi)
  dependencies['./courierDeliveryApi'] = deliveryApi
  const helpersSource = readFileSync(new URL('../src/courierWorkbenchHelpers.ts', import.meta.url), 'utf8')
  const helpersModule = ts.transpileModule(helpersSource, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const helpersApi = {}
  new Function('require', 'exports', helpersModule.outputText)(name => dependencies[name], helpersApi)
  dependencies['./courierWorkbenchHelpers'] = helpersApi
  const exports = {}
  new Function('require', 'exports', outputText)((name) => {
    assert.ok(Object.hasOwn(dependencies, name), 'unexpected import: ' + name)
    return dependencies[name]
  }, exports)
  return exports.default.setup({}, { emit: () => {}, expose: () => {} })
}

function loadHelpers() {
  const source = readFileSync(new URL('../src/courierWorkbenchHelpers.ts', import.meta.url), 'utf8')
  const { outputText } = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const exports = {}
  const deps = { './api': { ApiError: MockApiError, requestJson: async () => {} }, './courierDeliveryApi': {} }
  new Function('require', 'exports', outputText)(name => deps[name], exports)
  return exports
}

const AREA = { id: '2', name: '东片区' }
const pendingItem = (id, wb, addr = '江岸东路 1 号') => ({
  parcelId: id, waybillNo: wb, area: AREA, deliveryMethod: 'HOME', homeAddress: addr, parcelVersion: '0',
})
const heldItem = (id, wb, ev, attemptCount = 0, stage = 'OUT_FOR_DELIVERY') => ({
  parcelId: id, waybillNo: wb, area: AREA, deliveryMethod: 'HOME', homeAddress: '江岸东路 1 号',
  stage, pickedUpAt: '2026-12-29T08:15:00+08:00', receivedEventId: ev, attemptCount, lastProblemReason: attemptCount ? 'RECIPIENT_UNREACHABLE' : null, outcome: null, signType: null,
  recipientPhone: '13800000001',
})
const workState = (items, processed = []) => ({
  originUnitId: '1', workerId: '3', pickedUpCount: items.length, items, processedItems: processed,
})
const pickupOk = (item, count, ev) => ({
  status: 'PICKED_UP', originUnitId: '1', workerId: '3', parcelId: item.parcelId, waybillNo: item.waybillNo,
  area: AREA, deliveryMethod: 'HOME', homeAddress: item.homeAddress, pickedUpAt: '2026-12-29T08:15:00+08:00',
  pickedUpBy: '7', receivedEventId: ev, pickedUpCount: count,
})
const loadReturnOk = (wb, opts = {}) => ({
  status: 'LOAD_RETURNED', originUnitId: '1', workerId: '3', parcelId: opts.parcelId ?? '101', waybillNo: wb,
  area: AREA, parcelStage: 'IN_STATION', holderKind: 'NETWORK', holderUnitId: '1', parcelVersion: '1',
  returnedAt: '2026-12-29T18:00:00+08:00', returnedBy: '7', receivedEventId: opts.receivedEventId ?? '301',
  closedEventId: '401', pickedUpCount: 0, reasonCode: opts.reasonCode ?? 'LOAD_RETURN',
  restorable: opts.restorable ?? true, assignedWorkerId: opts.assignedWorkerId ?? '3',
})

test('候领按交接区分组，连续扫码保留前导零并保持输入框焦点', async () => {
  let pendingItems = [pendingItem('101', '000726050001'), pendingItem('102', '000726050002', '江岸东路 2 号')]
  let work = null
  const posts = []
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: pendingItems, page: 1, pageSize: 100, total: pendingItems.length }
      if (path === '/staff/me/current-work') return { work }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/me/pickups')
      assert.equal(Object.hasOwn(body, 'expectedAuthorizationVersion'), false)
      posts.push({ body, key: options.operationKey })
      const picked = pendingItems.find(item => item.waybillNo === body.waybillNo)
      pendingItems = pendingItems.filter(item => item.waybillNo !== body.waybillNo)
      const count = (work?.pickedUpCount ?? 0) + 1
      work = workState([...(work?.items ?? []), heldItem(picked.parcelId, picked.waybillNo, String(300 + count))])
      return pickupOk(picked, count, String(300 + count))
    },
  })
  await panel.loadAll(1)
  assert.equal(panel.groupedPending.value.length, 1)
  assert.equal(panel.groupedPending.value[0].area.name, '东片区')
  assert.equal(panel.work.value, null)

  let focusCount = 0
  panel.scanInput.value = { focus() { focusCount++ } }
  panel.startScanning()
  await vue.nextTick()
  assert.equal(focusCount, 1)
  panel.waybillInput.value = '000726050001\r\n'
  panel.queueScan()
  assert.equal(panel.waybillInput.value, '')
  assert.equal(focusCount, 2)
  panel.waybillInput.value = '000726050002'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 30))
  assert.deepEqual(posts.map(p => p.body.waybillNo), ['000726050001', '000726050002'])
  assert.equal(new Set(posts.map(p => p.key)).size, 2)
  assert.equal(panel.work.value.items.length, 2)
  assert.equal(panel.scanHistory.value.length, 2)
})

test('首件成功后刷新挂起不阻塞后续扫码，过时刷新响应不覆盖最新状态', async () => {
  let pendingItems = [pendingItem('101', '000726050001'), pendingItem('102', '000726050002')]
  let work = null
  let refreshCall = 0
  const posts = []
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) {
        refreshCall++
        if (refreshCall === 2) await new Promise(resolve => setTimeout(resolve, 40))
        return { items: pendingItems, page: 1, pageSize: 100, total: pendingItems.length }
      }
      if (path === '/staff/me/current-work') return { work }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body) {
      posts.push(body.waybillNo)
      const picked = pendingItems.find(item => item.waybillNo === body.waybillNo)
      pendingItems = pendingItems.filter(item => item.waybillNo !== body.waybillNo)
      const count = (work?.pickedUpCount ?? 0) + 1
      work = workState([...(work?.items ?? []), heldItem(picked.parcelId, picked.waybillNo, String(300 + count))])
      return pickupOk(picked, count, String(300 + count))
    },
  })
  await panel.loadAll(1)
  panel.scanInput.value = { focus() {} }
  panel.startScanning()
  panel.waybillInput.value = '000726050001'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 5))
  panel.waybillInput.value = '000726050002'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 80))
  assert.deepEqual(posts, ['000726050001', '000726050002'])
  assert.equal(panel.work.value.items.length, 2)
})

test('装车回库模式复扫保留前导零，回库与重复复扫更新手持件数', async () => {
  let work = workState([heldItem('101', '000726070001', '301'), heldItem('102', '000726070002', '302')])
  const posts = []
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path === '/staff/me/current-work') return { work }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/me/load-returns')
      assert.equal(body.reasonCode, 'LOAD_RETURN')
      posts.push({ body, key: options.operationKey })
      const dup = posts.filter(p => p.body.waybillNo === body.waybillNo).length > 1
      work = workState(work.items.filter(item => item.waybillNo !== body.waybillNo))
      return dup
        ? { ...loadReturnOk(body.waybillNo, { receivedEventId: body.receivedEventId }), status: 'ALREADY_LOAD_RETURNED' }
        : loadReturnOk(body.waybillNo, { receivedEventId: body.receivedEventId })
    },
  })
  await panel.loadAll(1)
  assert.equal(panel.heldCount.value, 2)
  panel.scanInput.value = { focus() {} }
  panel.startLoadReturnScanning()
  await vue.nextTick()
  assert.equal(panel.scanMode.value, 'load_return')
  panel.waybillInput.value = '000726070001\r\n'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 30))
  assert.equal(posts[0].body.receivedEventId, '301')
  assert.equal(panel.heldCount.value, 1)
  // 重复复扫已回库件：中性提示，不新增交接
  panel.waybillInput.value = '000726070001'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 30))
  assert.match(panel.scanHistory.value[0].message, /重复复扫未重复扣减/)
})

test('回库超时后确认结果 COURIER_LOAD_RETURN 未命中再重试，命中则继续队列', async () => {
  let work = workState([heldItem('101', '000726070001', '301')])
  let attempt = 0
  let verifyHit = false
  const posts = []
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path === '/staff/me/current-work') return { work }
      if (path.startsWith('/operations/COURIER_LOAD_RETURN/')) {
        if (!verifyHit) throw new MockApiError('未找到', 404, null, 'OPERATION_NOT_FOUND')
        return { command: 'COURIER_LOAD_RETURN', operationKey: path.split('/').pop(), status: 'SUCCEEDED', result: loadReturnOk('000726070001') }
      }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      posts.push({ body, key: options.operationKey })
      attempt++
      if (attempt === 1) throw new Error('network timeout')
      work = workState([])
      return loadReturnOk(body.waybillNo)
    },
  })
  await panel.loadAll(1)
  panel.scanInput.value = { focus() {} }
  panel.startLoadReturnScanning()
  panel.waybillInput.value = '000726070001'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.ok(panel.pendingConfirmation.value)
  const originalKey = panel.pendingConfirmation.value.scan.key
  await panel.verifyPendingScan()
  assert.ok(panel.pendingConfirmation.value, '未命中应保留待确认')
  verifyHit = true
  await panel.verifyPendingScan()
  assert.equal(panel.pendingConfirmation.value, null)
  assert.match(panel.scanHistory.value[0].message, /已确认/)
  // 命中后重试同键不产生新请求键
  assert.equal(posts.length, 1)
  assert.equal(posts[0].key, originalKey)
})

test('签收成功后移到已处理分组，登记受阻仍手持进入受阻分组', async () => {
  let work = workState([heldItem('101', '000726070001', '301'), heldItem('102', '000726070002', '302')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path === '/staff/me/current-work') return { work }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body) {
      if (path === '/staff/parcels/101/delivery-results') {
        work = workState([heldItem('102', '000726070002', '302')], [{ ...heldItem('101', '000726070001', '301'), outcome: 'DELIVERED_TO_RECIPIENT', signType: 'SELF' }])
        return { waybillNo: '000726070001' }
      }
      if (path === '/staff/parcels/102/delivery-attempts') {
        work = workState([heldItem('102', '000726070002', '302', 1)], [])
        return { waybillNo: '000726070002' }
      }
      throw new Error('unexpected POST ' + path)
    },
  })
  await panel.loadAll(1)
  assert.equal(panel.workGroups.value.find(g => g.key === 'PENDING').items.length, 2)
  await panel.startDelivery(panel.work.value.items[0], null)
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.equal(panel.processedItems.value.length, 1)
  assert.equal(panel.workGroups.value.find(g => g.key === 'PROCESSED').items.length, 1)
  await panel.startDelivery(panel.work.value.items[0], 'NOT_HOME')
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.equal(panel.blockedCount.value, 1)
  assert.equal(panel.workGroups.value.find(g => g.key === 'BLOCKED').items.length, 1)
  assert.equal(panel.heldCount.value, 1, '受阻件仍手持')
})

test('单票交回网点走普通回库 LOAD_RETURN，复用扫码队列幂等键', async () => {
  let work = workState([heldItem('101', '000726070001', '301')])
  const posts = []
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path === '/staff/me/current-work') return { work }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/me/load-returns')
      posts.push({ body, key: options.operationKey })
      work = workState([])
      return loadReturnOk(body.waybillNo)
    },
  })
  await panel.loadAll(1)
  panel.returnToNetwork(panel.work.value.items[0])
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.equal(posts.length, 1)
  assert.equal(posts[0].body.reasonCode, 'LOAD_RETURN')
  assert.equal(posts[0].body.receivedEventId, '301')
  assert.equal(panel.heldCount.value, 0)
})

test('受阻件交回带出最近未解决原因，显式选择原因可按事实纠正（任务书 2.2/2.3）', async () => {
  const blocked = { ...heldItem('101', '000726070001', '301', 1), lastProblemReason: 'RECIPIENT_UNREACHABLE' }
  const normal = heldItem('102', '000726070002', '302')
  let work = workState([blocked, normal])
  const posts = []
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path === '/staff/me/current-work') return { work }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/me/load-returns')
      posts.push({ body, key: options.operationKey })
      work = workState(work.items.filter(item => item.waybillNo !== body.waybillNo))
      return loadReturnOk(body.waybillNo, { reasonCode: body.reasonCode, restorable: false })
    },
  })
  await panel.loadAll(1)
  // 单票交回：受阻件带出最近未解决原因，而非普通 LOAD_RETURN（否则后端 409）。
  panel.returnToNetwork(panel.work.value.items[0])
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.equal(posts[0].body.reasonCode, 'RECIPIENT_UNREACHABLE')
  assert.equal(posts[0].body.receivedEventId, '301')
  // 连续扫码：默认原因下受阻件仍带出；普通件用默认 LOAD_RETURN。
  panel.scanInput.value = { focus() {} }
  panel.startLoadReturnScanning()
  await vue.nextTick()
  assert.equal(panel.returnReason.value, 'LOAD_RETURN')
  panel.waybillInput.value = '000726070002'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.equal(posts[1].body.reasonCode, 'LOAD_RETURN')
  // 显式选择「当日未派完」视为按事实纠正，覆盖默认带出。
  work = workState([{ ...blocked }])
  await panel.loadAll(1)
  panel.startLoadReturnScanning()
  await vue.nextTick()
  panel.returnReason.value = 'UNDELIVERED_TODAY'
  panel.waybillInput.value = '000726070001'
  panel.queueScan()
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.equal(posts[2].body.reasonCode, 'UNDELIVERED_TODAY')
})

test('回库成功与能否再领分离：restorable 才承诺当天可再领，USED/重复/问题件分别口径', () => {
  const helpers = loadHelpers()
  assert.match(helpers.formatLoadReturnOutcome(loadReturnOk('WB', { restorable: true })), /当天可再领/)
  assert.match(helpers.formatLoadReturnOutcome(loadReturnOk('WB', { restorable: false })), /待网点处理/)
  assert.doesNotMatch(helpers.formatLoadReturnOutcome(loadReturnOk('WB', { restorable: false })), /当天可再领/)
  assert.match(helpers.formatLoadReturnOutcome({ ...loadReturnOk('WB'), status: 'ALREADY_LOAD_RETURNED' }), /重复复扫未重复扣减/)
  assert.match(helpers.formatLoadReturnOutcome(loadReturnOk('WB', { reasonCode: 'DAMAGED_PARCEL', restorable: false })), /问题件待网点处理/)
  assert.match(helpers.formatLoadReturnOutcome(loadReturnOk('WB', { restorable: true }), true), /已确认/)
})

test('组件卸载后停止连续扫码队列：领件与回库两模式均不发下一票', async () => {
  for (const mode of ['pickup', 'load_return']) {
    let unmount
    let releaseFirst
    const firstGate = new Promise(resolve => { releaseFirst = resolve })
    const posts = []
    let work = workState([heldItem('101', '000726070001', '301'), heldItem('102', '000726070002', '302')])
    const pendingItems = [pendingItem('101', '000726070001'), pendingItem('102', '000726070002')]
    const panel = loadPanel({
      async requestJson(path) {
        if (path.startsWith('/staff/me/pickup-items')) return { items: pendingItems, page: 1, pageSize: 100, total: 2 }
        if (path === '/staff/me/current-work') return { work }
        throw new Error('unexpected GET ' + path)
      },
      async postJson(path, body) {
        posts.push(body.waybillNo)
        if (posts.length === 1) await firstGate
        return mode === 'pickup' ? pickupOk(pendingItems[0], 1, '301') : loadReturnOk(body.waybillNo)
      },
    }, 'CourierWorkbenchPanel.vue', () => {}, cb => { unmount = cb })
    await panel.loadAll(1)
    panel.scanInput.value = { focus() {} }
    if (mode === 'pickup') panel.startScanning()
    else panel.startLoadReturnScanning()
    panel.waybillInput.value = '000726070001'
    panel.queueScan()
    await new Promise(resolve => setTimeout(resolve, 5))
    panel.waybillInput.value = '000726070002'
    panel.queueScan()
    unmount()
    releaseFirst()
    await new Promise(resolve => setTimeout(resolve, 30))
    assert.deepEqual(posts, ['000726070001'], `${mode} 卸载后不应发第二票`)
  }
})

test('批量签收只提交可见选中件，筛选取消隐藏选择', async () => {
  const work = workState([
    heldItem('101', '000726070001', '301'),
    { ...heldItem('102', '000726070002', '302'), homeAddress: '西片区 9 号', area: { id: '3', name: '西片区' } },
  ])
  const batchPosts = []
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path === '/staff/me/current-work') return { work }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body) {
      if (path === '/staff/delivery-signoffs/batch') {
        batchPosts.push(body.items.map(i => i.parcelId))
        return { succeeded: body.items.map(i => i.clientEventId), failed: [] }
      }
      throw new Error('unexpected POST ' + path)
    },
  })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  panel.toggleSelectAllVisible()
  assert.equal(panel.selectedBatchIds.value.size, 2)
  panel.deliveryFilter.value = '西片区'
  await vue.nextTick()
  assert.equal(panel.selectedBatchIds.value.size, 1, '筛选后隐藏件取消勾选')
  await panel.submitBatch('signoffs')
  await new Promise(resolve => setTimeout(resolve, 20))
  assert.deepEqual(batchPosts[0], ['102'])
})
test('历史失败不影响已解决后重新领取的包裹', () => {
  const item = { ...heldItem('101', '000726070001', '399', 1), lastProblemReason: null }
  const groups = loadHelpers().buildWorkGroups(workState([item]))
  assert.equal(groups.find(g => g.key === 'PENDING').items.length, 1)
  assert.equal(groups.find(g => g.key === 'BLOCKED').items.length, 0)
})
