import assert from 'node:assert/strict'
import { existsSync, readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'
import { compileScript, parse } from 'vue/compiler-sfc'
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

function loadCourierPanel(api, props = {}) {
  const filename = 'CourierWorkbenchPanel.vue'
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  const { descriptor, errors } = parse(source, { filename })
  assert.deepEqual(errors, [])
  const { content } = compileScript(descriptor, { id: 'batch2-courier' })
  const { outputText } = ts.transpileModule(content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const dependencies = {
    vue: { ...vue, onMounted: () => {}, onUnmounted: () => {} },
    './api': { ApiError: MockApiError, ...api },
    './stationTime': stationTime,
    './TripStopOrderPanel.vue': { default: {} },
    './TripPositionReport.vue': { default: {} },
    './OfflineSyncPanel.vue': { default: {} },
  }
  for (const mod of ['batchScanApi', 'courierDeliveryApi', 'courierWorkbenchHelpers']) {
    const modSrc = readFileSync(new URL(`../src/${mod}.ts`, import.meta.url), 'utf8')
    const transpiled = ts.transpileModule(modSrc, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
    const modExports = {}
    new Function('require', 'exports', transpiled.outputText)(name => dependencies[name], modExports)
    dependencies[`./${mod}`] = modExports
  }
  const exports = {}
  new Function('require', 'exports', outputText)(name => {
    assert.ok(Object.hasOwn(dependencies, name), 'unexpected import: ' + name)
    return dependencies[name]
  }, exports)
  return exports.default.setup(props, { emit: () => {}, expose: () => {} })
}

async function flush() {
  for (let i = 0; i < 8; i++) await new Promise(resolve => setTimeout(resolve, 0))
}

function makeTripItem(id, waybillNo, overrides = {}) {
  return {
    tripId: '88',
    tripParcelId: String(1000 + Number(id)),
    parcelId: String(id),
    waybillNo,
    area: { id: '2', name: '东片区' },
    deliveryMethod: 'HOME',
    homeAddress: `江岸路 ${id} 号`,
    stage: 'OUT_FOR_DELIVERY',
    pickedUpAt: '2026-12-25T08:15:00+08:00',
    receivedEventId: String(2000 + Number(id)),
    attemptCount: 0,
    outcome: null,
    signType: null,
    ...overrides,
  }
}

test('2.1 取消常驻批量和离线一级入口，删除无引用 BatchOpsPanel', () => {
  assert.equal(existsSync(new URL('../src/BatchOpsPanel.vue', import.meta.url)), false)
  const appSource = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
  assert.doesNotMatch(appSource, /BatchOpsPanel|cu-batch|cu-offline|courierTab/)
  assert.match(appSource, /<CourierWorkbenchPanel[\s\S]*:account-scope=/)

  const offlineSource = readFileSync(new URL('../src/OfflineSyncPanel.vue', import.meta.url), 'utf8')
  assert.match(offlineSource, /v-show="expanded \|\| !props\.collapsible"/, '折叠区域须用 v-show 保留在线监听不卸载')
})

test('2.2 单一趟次数据源：单票领件后切批量、部分失败回单票、离线同步与换趟均不串单', async () => {
  let tripRequests = 0
  let tripState = {
    tripId: '88',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-12-25T08:10:00+08:00',
    version: '1',
    pickedUpCount: 3,
    items: [
      makeTripItem(1, '0008001'),
      makeTripItem(2, '0008002'),
      makeTripItem(3, '0008003', { stage: 'PENDING_STATION_RETURN' }),
    ],
    processedItems: [],
  }
  const batchPosts = []

  const panel = loadCourierPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: [], page: 1, pageSize: 100, total: 0 }
      }
      if (path === '/staff/me/delivery-trips/current') {
        tripRequests++
        return { trip: structuredClone(tripState) }
      }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body) {
      if (path === '/staff/delivery-signoffs/batch') {
        batchPosts.push(body)
        // Parcel 1 succeeds, Parcel 2 fails with business conflict
        const item1 = body.items.find(i => i.parcelId === '1')
        const item2 = body.items.find(i => i.parcelId === '2')
        tripState = {
          ...tripState,
          items: tripState.items.filter(i => i.parcelId !== '1'),
          processedItems: [
            makeTripItem(1, '0008001', { stage: 'DELIVERED', outcome: 'DELIVERED_TO_RECIPIENT', signType: 'SELF' }),
          ],
        }
        return {
          succeeded: [item1.clientEventId],
          failed: [{ clientEventId: item2.clientEventId, code: 'PARCEL_STATE_CONFLICT', message: '包裹状态已变更' }],
        }
      }
      throw new Error('unexpected POST ' + path)
    },
  }, { accountScope: '1:7:3' })

  await panel.loadAll(1)
  assert.equal(tripRequests, 1, '同屏仅发起一次当前趟次请求')

  // Switch to batch mode
  panel.toggleBatchMode()
  assert.equal(panel.batchMode.value, true)

  // Ineligible item (PENDING_STATION_RETURN) cannot be selected
  panel.toggleBatchItem(tripState.items[2])
  assert.equal(panel.selectedBatchIds.value.has('3'), false)

  // Select eligible items 1 & 2
  panel.toggleSelectAllVisible()
  assert.deepEqual([...panel.selectedBatchIds.value].sort(), ['1', '2'])

  // Submit batch signoffs -> 1 succeeds (exits selection), 2 fails (shows concrete reason)
  await panel.submitBatch('signoffs')
  await flush()
  assert.equal(batchPosts.length, 1)
  assert.equal(batchPosts[0].items.every(i => i.signType === 'SELF'), true)
  assert.equal(panel.selectedBatchIds.value.has('1'), false, '成功项应退出选择')
  assert.equal(panel.selectedBatchIds.value.has('2'), true, '失败项保留可见并展示原因')
  assert.equal(panel.batchFailedByParcel.value['2'], '包裹状态已变更')
  assert.equal(panel.visibleEligibleItems.value.some(i => i.parcelId === '1'), false)

  // Return to single mode -> state matches refreshed server trip
  panel.toggleBatchMode()
  assert.equal(panel.batchMode.value, false)
  assert.equal(panel.tripGroups.value[0].items.map(i => i.parcelId).join(','), '2')
  assert.equal(panel.tripGroups.value[2].items.map(i => i.parcelId).join(','), '1')

  // Re-enter batch mode, select 2, then trip switches to a new trip -> old selection cleared
  panel.toggleBatchMode()
  panel.toggleBatchItem(tripState.items[0])
  assert.equal(panel.selectedBatchIds.value.size, 1)
  tripState = { ...tripState, tripId: '89', items: [makeTripItem(9, '0008009', { tripId: '89' })], processedItems: [] }
  await panel.loadAll(1)
  await flush()
  assert.equal(panel.selectedBatchIds.value.size, 0, '切换趟次后必须清空旧选择')
  assert.equal(panel.batchMode.value, false)
})

test('切换筛选后，批量签收和登记失败都只提交可见的选中件，清空筛选不恢复隐藏选择', async () => {
  const items = [makeTripItem(1, '0008001'), makeTripItem(2, '0008002')]
  const posts = []
  const panel = loadCourierPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], total: 0 }
      return { trip: { tripId: '88', items, processedItems: [] } }
    },
    async postJson(path, body) {
      posts.push([path, body.items.map(item => item.parcelId)])
      return { succeeded: body.items.map(item => item.clientEventId), failed: [] }
    },
  })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  for (const operation of ['signoffs', 'failures']) {
    panel.toggleBatchItem(items[0])
    panel.deliveryFilter.value = '0008002'
    panel.toggleBatchItem(items[1])
    await panel.submitBatch(operation)
    assert.deepEqual(posts.at(-1), [`/staff/delivery-${operation}/batch`, ['2']])
    panel.deliveryFilter.value = ''
    assert.equal(panel.selectedBatchIds.value.size, 0)
  }
  panel.toggleSelectAllVisible()
  panel.deliveryFilter.value = '不存在的运单'
  await panel.submitBatch('signoffs')
  assert.equal(posts.length, 2)
})

test('2.3 批量上限 100 条可见且超限时明确提示不静默截断，4xx 业务拒绝不入离线队列', async () => {
  const manyItems = Array.from({ length: 105 }, (_, i) =>
    makeTripItem(i + 1, String(900000 + i).padStart(12, '0')))
  const tripState = {
    tripId: '90',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-12-25T08:10:00+08:00',
    version: '1',
    pickedUpCount: 105,
    items: manyItems,
    processedItems: [],
  }
  const panel = loadCourierPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path === '/staff/me/delivery-trips/current') return { trip: tripState }
      throw new Error('unexpected GET ' + path)
    },
    async postJson() {
      throw new MockApiError('当前批次包含不允许签收的运单', 400, 'req-400', 'INVALID_REQUEST')
    },
  }, { accountScope: '1:7:3' })

  await panel.loadAll(1)
  panel.toggleBatchMode()
  panel.toggleSelectAllVisible()
  assert.equal(panel.selectedBatchIds.value.size, 100)
  assert.match(panel.batchLimitWarning.value, /105.*100/, '超限时必须明确提示分批，禁止静默截断')

  // Attempting to check 101st item shows warning
  panel.toggleBatchItem(manyItems[100])
  assert.equal(panel.selectedBatchIds.value.size, 100)
  assert.match(panel.batchLimitWarning.value, /上限 100/)

  // 4xx business rejection displays error directly and does not retain retryable submission
  await panel.submitBatch('signoffs')
  assert.equal(panel.batchSubmission.value, null)
  assert.match(panel.batchError.value, /不允许签收/)
})
