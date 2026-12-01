import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { compileScript, parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'
import * as stationTime from '../src/stationTime.ts'

class MockApiError extends Error {
  constructor(message, status, requestId = null, code = null) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.requestId = requestId
    this.code = code
  }
}

test('候领按交接区分组，连续扫码保留前导零并保持输入框焦点', async () => {
  let pendingItems = [
    {
      parcelId: '101',
      waybillNo: '000726050001',
      authorizationVersion: '0',
      releaseId: '5',
      shiftId: '9',
      shiftCode: 'MORNING',
      area: { id: '2', name: '东片区' },
      deliveryMethod: 'HOME',
      homeAddress: '江岸东路 1 号',
      validUntil: '2026-11-25T12:00:00+08:00',
    },
    {
      parcelId: '102',
      waybillNo: '000726050002',
      authorizationVersion: '1',
      releaseId: '5',
      shiftId: '9',
      shiftCode: 'MORNING',
      area: { id: '2', name: '东片区' },
      deliveryMethod: 'HOME',
      homeAddress: '江岸东路 2 号',
      validUntil: '2026-11-25T12:00:00+08:00',
    },
  ]
  let tripState = null
  const posts = []

  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: pendingItems, page: 1, pageSize: 100, total: pendingItems.length }
      }
      if (path === '/staff/me/delivery-trips/current') {
        return { trip: tripState }
      }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/me/pickups')
      posts.push({ body, key: options.operationKey })
      const picked = pendingItems.find(item => item.waybillNo === body.waybillNo)
      pendingItems = pendingItems.filter(item => item.waybillNo !== body.waybillNo)
      const created = !tripState
      const pickedCount = (tripState?.pickedUpCount ?? 0) + 1
      tripState = {
        tripId: '88',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        shiftCode: 'MORNING',
        status: 'OPEN',
        openedAt: '2026-11-25T08:15:00+08:00',
        version: '0',
        pickedUpCount: pickedCount,
        items: [
          ...(tripState?.items ?? []),
          {
            tripParcelId: String(200 + pickedCount),
            parcelId: picked.parcelId,
            waybillNo: picked.waybillNo,
            area: picked.area,
            deliveryMethod: 'HOME',
            homeAddress: picked.homeAddress,
            stage: 'OUT_FOR_DELIVERY',
            pickedUpAt: '2026-11-25T08:15:00+08:00',
            receivedEventId: String(300 + pickedCount),
          },
        ],
      }
      return {
        status: 'PICKED_UP',
        tripCreated: created,
        tripId: '88',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        tripParcelId: String(200 + pickedCount),
        parcelId: picked.parcelId,
        waybillNo: picked.waybillNo,
        area: picked.area,
        deliveryMethod: 'HOME',
        homeAddress: picked.homeAddress,
        pickedUpAt: '2026-11-25T08:15:00+08:00',
        pickedUpBy: '7',
        receivedEventId: String(300 + pickedCount),
        authorizationVersion: String(Number(picked.authorizationVersion) + 1),
        pickedUpCount: pickedCount,
      }
    },
  })

  await panel.loadAll(1)
  assert.equal(panel.groupedPending.value.length, 1)
  assert.equal(panel.groupedPending.value[0].area.name, '东片区')
  assert.equal(panel.trip.value, null)

  let focusCount = 0
  panel.scanInput.value = { focus() { focusCount++ } }
  panel.startScanning()
  await vue.nextTick()
  assert.equal(focusCount, 1)

  panel.waybillInput.value = '000726050001\r\n'
  panel.queueScan()
  assert.equal(panel.waybillInput.value, '')
  assert.equal(focusCount, 2)

  // Queue second scan while first is still processing.
  panel.waybillInput.value = '000726050002'
  panel.queueScan()
  assert.equal(focusCount, 3)

  await flushAsync()
  assert.equal(posts.length, 2)
  assert.deepEqual(posts[0].body, { waybillNo: '000726050001', expectedAuthorizationVersion: '0' })
  assert.deepEqual(posts[1].body, { waybillNo: '000726050002', expectedAuthorizationVersion: '1' })
  assert.notEqual(posts[0].key, posts[1].key)
  assert.equal(panel.trip.value.pickedUpCount, 2)
  assert.equal(panel.pickupPage.value.total, 0)
  assert.equal(panel.scanHistory.value[0].waybillNo, '000726050002')
  assert.equal(panel.scanHistory.value[1].waybillNo, '000726050001')
  assert.match(panel.scanHistory.value[1].message, /已建立本趟/)
})

test('领件超时后展示结果待确认，先查证回执未命中再用原操作标识重试', async () => {
  const posts = []
  const verifiedKeys = []
  let failOnce = true

  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/operations/COURIER_PICKUP/')) {
        verifiedKeys.push(path)
        throw new MockApiError('未查到这次操作的已提交结果。', 404, 'req-404', 'OPERATION_NOT_FOUND')
      }
      if (path.startsWith('/staff/me/pickup-items')) {
        return {
          items: failOnce ? [{
            parcelId: '101',
            waybillNo: '000726050009',
            authorizationVersion: '3',
            releaseId: '5',
            shiftId: '9',
            shiftCode: 'MORNING',
            area: { id: '2', name: '东片区' },
            deliveryMethod: 'HOME',
            homeAddress: '江岸东路 9 号',
            validUntil: '2026-11-25T12:00:00+08:00',
          }] : [],
          page: 1,
          pageSize: 100,
          total: failOnce ? 1 : 0,
        }
      }
      return { trip: null }
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/me/pickups')
      posts.push({ body, key: options.operationKey })
      if (failOnce) {
        failOnce = false
        throw new Error('The operation was aborted due to timeout')
      }
      return {
        status: 'PICKED_UP',
        tripCreated: true,
        tripId: '90',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        tripParcelId: '210',
        parcelId: '101',
        waybillNo: '000726050009',
        area: { id: '2', name: '东片区' },
        deliveryMethod: 'HOME',
        homeAddress: '江岸东路 9 号',
        pickedUpAt: '2026-11-25T08:20:00+08:00',
        pickedUpBy: '7',
        receivedEventId: '310',
        authorizationVersion: '4',
        pickedUpCount: 1,
      }
    },
  })

  await panel.loadAll(1)
  panel.startScanning()
  panel.waybillInput.value = '000726050009'
  panel.queueScan()
  await flushAsync()

  assert.ok(panel.pendingConfirmation.value)
  assert.match(panel.pendingConfirmation.value.note, /结果待确认/)
  const originalKey = panel.pendingConfirmation.value.scan.key

  await panel.verifyPendingScan()
  assert.equal(verifiedKeys.length, 1)
  assert.equal(verifiedKeys[0], '/operations/COURIER_PICKUP/' + encodeURIComponent(originalKey))
  assert.ok(panel.pendingConfirmation.value)
  assert.match(panel.pendingConfirmation.value.note, /未查到已提交回执/)

  panel.retryPendingScan()
  await flushAsync()

  assert.equal(panel.pendingConfirmation.value, null)
  assert.equal(posts.length, 2)
  assert.equal(posts[0].key, originalKey)
  assert.equal(posts[1].key, originalKey)
  assert.deepEqual(posts[1].body, posts[0].body)
  assert.equal(panel.scanHistory.value[0].waybillNo, '000726050009')
  assert.match(panel.scanHistory.value[0].message, /领件成功/)
})

test('领件超时但服务端已提交时，查证回执直接确认并继续后续队列', async () => {
  const posts = []

  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/operations/COURIER_PICKUP/')) {
        return {
          status: 201,
          result: {
            status: 'PICKED_UP',
            tripCreated: true,
            tripId: '91',
            originUnitId: '1',
            workerId: '3',
            shiftId: '9',
            tripParcelId: '211',
            parcelId: '101',
            waybillNo: '000726050010',
            area: { id: '2', name: '东片区' },
            deliveryMethod: 'HOME',
            homeAddress: '江岸东路 10 号',
            pickedUpAt: '2026-11-25T08:25:00+08:00',
            pickedUpBy: '7',
            receivedEventId: '311',
            authorizationVersion: '1',
            pickedUpCount: 1,
          },
        }
      }
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: [], page: 1, pageSize: 100, total: 0 }
      }
      return { trip: null }
    },
    async postJson(path, body, options) {
      posts.push({ body, key: options.operationKey })
      if (body.waybillNo === '000726050010') {
        throw new Error('network timeout')
      }
      throw new MockApiError('当前无该运单的有效直派领件授权。', 403, 'req-403', 'PICKUP_NOT_AUTHORIZED')
    },
  })

  panel.startScanning()
  panel.waybillInput.value = '000726050010'
  panel.queueScan()
  panel.waybillInput.value = '000999999999'
  panel.queueScan()
  await flushAsync()

  assert.ok(panel.pendingConfirmation.value)
  assert.equal(panel.pendingConfirmation.value.scan.waybillNo, '000726050010')
  assert.equal(posts.length, 1)

  await panel.verifyPendingScan()
  await flushAsync()

  assert.equal(panel.pendingConfirmation.value, null)
  // First parcel confirmed via receipt without re-POST; second parcel processed and rejected cleanly.
  assert.equal(posts.length, 2)
  assert.equal(posts[1].body.waybillNo, '000999999999')
  assert.equal(panel.scanHistory.value[0].waybillNo, '000999999999')
  assert.equal(panel.scanHistory.value[0].errorCode, 'PICKUP_NOT_AUTHORIZED')
  assert.equal(panel.scanHistory.value[1].waybillNo, '000726050010')
  assert.match(panel.scanHistory.value[1].message, /已查证生效/)
})

async function flushAsync() {
  for (let i = 0; i < 12; i++) {
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}

function loadPanel(api) {
  const filename = 'CourierWorkbenchPanel.vue'
  const source = readFileSync(new URL('../src/' + filename, import.meta.url), 'utf8')
  const { descriptor, errors } = parse(source, { filename })
  assert.deepEqual(errors, [])
  const { content } = compileScript(descriptor, { id: 'courier-workbench-panel' })
  const { outputText } = ts.transpileModule(content, { compilerOptions: { module: ts.ModuleKind.CommonJS } })
  const dependencies = {
    vue: { ...vue, onMounted: () => {} },
    './api': { ApiError: MockApiError, ...api },
    './stationTime': stationTime,
  }
  const exports = {}
  new Function('require', 'exports', outputText)((name) => {
    assert.ok(Object.hasOwn(dependencies, name), 'unexpected import: ' + name)
    return dependencies[name]
  }, exports)
  return exports.default.setup({}, { emit: () => {}, expose: () => {} })
}
