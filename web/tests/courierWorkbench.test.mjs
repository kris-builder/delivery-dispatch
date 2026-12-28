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

test('第 2 页扫掉最后 1 条后自动修正到第 1 页并加载有效候领', async () => {
  const allItems = Array.from({ length: 101 }, (_, idx) => ({
    parcelId: String(idx + 1),
    waybillNo: String(idx + 1).padStart(12, '0'),
    authorizationVersion: '0',
    releaseId: '5',
    shiftId: '9',
    shiftCode: 'MORNING',
    area: { id: '2', name: '东片区' },
    deliveryMethod: 'HOME',
    homeAddress: `江岸东路 ${idx + 1} 号`,
    validUntil: '2026-11-25T12:00:00+08:00',
  }))
  let remaining = [...allItems]
  const requestedPages = []

  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) {
        const match = path.match(/page=(\d+)/)
        const requested = Number(match[1])
        requestedPages.push(requested)
        const start = (requested - 1) * 100
        return {
          items: remaining.slice(start, start + 100),
          page: requested,
          pageSize: 100,
          total: remaining.length,
        }
      }
      return { trip: null }
    },
    async postJson(path, body) {
      assert.equal(path, '/staff/me/pickups')
      remaining = remaining.filter(item => item.waybillNo !== body.waybillNo)
      return {
        status: 'PICKED_UP',
        tripCreated: true,
        tripId: '95',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        tripParcelId: '295',
        parcelId: '101',
        waybillNo: body.waybillNo,
        area: { id: '2', name: '东片区' },
        deliveryMethod: 'HOME',
        homeAddress: '江岸东路 101 号',
        pickedUpAt: '2026-11-25T08:30:00+08:00',
        pickedUpBy: '7',
        receivedEventId: '395',
        authorizationVersion: '1',
        pickedUpCount: 1,
      }
    },
  })

  await panel.loadAll(2)
  assert.equal(panel.page.value, 2)
  assert.equal(panel.pickupPage.value.items.length, 1)
  assert.equal(panel.pickupPage.value.items[0].waybillNo, '000000000101')

  panel.startScanning()
  panel.waybillInput.value = '000000000101'
  panel.queueScan()
  await flushAsync()

  assert.equal(panel.pickupPage.value.total, 100)
  assert.equal(panel.page.value, 1)
  assert.equal(panel.pickupPage.value.items.length, 100)
  assert.equal(panel.pickupPage.value.items[0].waybillNo, '000000000001')
  assert.deepEqual(requestedPages, [2, 2, 1])
})

test('首件成功后刷新挂起不阻塞后续扫码，且过时刷新响应不覆盖最新状态', async () => {
  const posts = []
  let firstRefreshResolveItems
  let firstRefreshResolveTrip
  let firstRefreshSignal
  let refreshCall = 0

  const makeItem = (id, waybillNo) => ({
    parcelId: id,
    waybillNo,
    authorizationVersion: '0',
    releaseId: '5',
    shiftId: '9',
    shiftCode: 'MORNING',
    area: { id: '2', name: '东片区' },
    deliveryMethod: 'HOME',
    homeAddress: '江岸东路',
    validUntil: '2026-11-25T12:00:00+08:00',
  })

  const panel = loadPanel({
    async requestJson(path, options) {
      if (path.startsWith('/staff/me/pickup-items')) {
        refreshCall++
        if (refreshCall === 1) {
          return {
            items: [makeItem('1', '000726050081'), makeItem('2', '000726050082')],
            page: 1,
            pageSize: 100,
            total: 2,
          }
        }
        if (refreshCall === 2) {
          // Hang first post-scan refresh without settling!
          firstRefreshSignal = options?.signal
          return new Promise(resolve => { firstRefreshResolveItems = resolve })
        }
        return { items: [], page: 1, pageSize: 100, total: 0 }
      }
      if (path === '/staff/me/delivery-trips/current') {
        if (refreshCall === 1) return { trip: null }
        if (refreshCall === 2) {
          return new Promise(resolve => { firstRefreshResolveTrip = resolve })
        }
        return {
          trip: {
            tripId: '99',
            originUnitId: '1',
            workerId: '3',
            shiftId: '9',
            shiftCode: 'MORNING',
            status: 'OPEN',
            openedAt: '2026-11-25T08:30:00+08:00',
            version: '0',
            pickedUpCount: 2,
            items: [
              {
                tripParcelId: '1', parcelId: '1', waybillNo: '000726050081',
                area: { id: '2', name: '东片区' }, deliveryMethod: 'HOME', homeAddress: '江岸东路',
                stage: 'OUT_FOR_DELIVERY', pickedUpAt: '2026-11-25T08:30:00+08:00', receivedEventId: '1',
              },
              {
                tripParcelId: '2', parcelId: '2', waybillNo: '000726050082',
                area: { id: '2', name: '东片区' }, deliveryMethod: 'HOME', homeAddress: '江岸东路',
                stage: 'OUT_FOR_DELIVERY', pickedUpAt: '2026-11-25T08:30:01+08:00', receivedEventId: '2',
              },
            ],
          },
        }
      }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/me/pickups')
      posts.push({ body, key: options.operationKey })
      const count = posts.length
      return {
        status: 'PICKED_UP',
        tripCreated: count === 1,
        tripId: '99',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        tripParcelId: String(count),
        parcelId: String(count),
        waybillNo: body.waybillNo,
        area: { id: '2', name: '东片区' },
        deliveryMethod: 'HOME',
        homeAddress: '江岸东路',
        pickedUpAt: '2026-11-25T08:30:00+08:00',
        pickedUpBy: '7',
        receivedEventId: String(count),
        authorizationVersion: '1',
        pickedUpCount: count,
      }
    },
  })

  await panel.loadAll(1)
  panel.startScanning()

  // Scan 1 succeeds, triggers refresh #2 which hangs indefinitely.
  panel.waybillInput.value = '000726050081'
  panel.queueScan()
  await flushAsync()

  assert.equal(posts.length, 1)
  assert.equal(panel.sending.value, false)
  assert.ok(firstRefreshSignal instanceof AbortSignal)
  assert.equal(firstRefreshSignal.aborted, false)

  // While refresh #2 is still hung, Scan 2 proceeds immediately without blocking!
  panel.waybillInput.value = '000726050082'
  panel.queueScan()
  await flushAsync()

  assert.equal(posts.length, 2)
  assert.equal(posts[1].body.waybillNo, '000726050082')
  // Newer refresh aborted the hung one and applied latest state (total=0, pickedUpCount=2).
  assert.equal(firstRefreshSignal.aborted, true)
  assert.equal(panel.pickupPage.value.total, 0)
  assert.equal(panel.trip.value.pickedUpCount, 2)

  // Even if the stale hung refresh resolves late with old data, it is ignored!
  firstRefreshResolveItems({ items: [makeItem('2', '000726050082')], page: 1, pageSize: 100, total: 1 })
  firstRefreshResolveTrip({
    trip: {
      tripId: '99', originUnitId: '1', workerId: '3', shiftId: '9', shiftCode: 'MORNING',
      status: 'OPEN', openedAt: '2026-11-25T08:30:00+08:00', version: '0', pickedUpCount: 1, items: [],
    },
  })
  await flushAsync()

  assert.equal(panel.pickupPage.value.total, 0)
  assert.equal(panel.trip.value.pickedUpCount, 2)
})

test('进入装车回库模式复扫保留前导零并保持焦点，回库与重复复扫更新实领与候领件数', async () => {
  let pendingItems = [
    {
      parcelId: '103',
      waybillNo: '000726050003',
      authorizationVersion: '0',
      releaseId: '5',
      shiftId: '9',
      shiftCode: 'MORNING',
      area: { id: '2', name: '东片区' },
      deliveryMethod: 'HOME',
      homeAddress: '江岸东路 3 号',
      validUntil: '2026-11-25T12:00:00+08:00',
    },
  ]
  let tripState = {
    tripId: '88',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-11-25T08:15:00+08:00',
    version: '0',
    pickedUpCount: 2,
    items: [
      {
        tripParcelId: '201', parcelId: '101', waybillNo: '000726050001',
        area: { id: '2', name: '东片区' }, deliveryMethod: 'HOME', homeAddress: '江岸东路 1 号',
        stage: 'OUT_FOR_DELIVERY', pickedUpAt: '2026-11-25T08:15:00+08:00', receivedEventId: '301',
      },
      {
        tripParcelId: '202', parcelId: '102', waybillNo: '000726050002',
        area: { id: '2', name: '东片区' }, deliveryMethod: 'HOME', homeAddress: '江岸东路 2 号',
        stage: 'OUT_FOR_DELIVERY', pickedUpAt: '2026-11-25T08:15:05+08:00', receivedEventId: '302',
      },
    ],
  }
  const posts = []
  let returnedOnce = false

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
      assert.equal(path, '/staff/delivery-trips/88/load-returns')
      posts.push({ path, body, key: options.operationKey })
      if (!returnedOnce) {
        returnedOnce = true
        tripState = {
          ...tripState,
          pickedUpCount: 1,
          items: tripState.items.filter(item => item.waybillNo !== body.waybillNo),
        }
        pendingItems = [
          {
            parcelId: '102',
            waybillNo: '000726050002',
            authorizationVersion: '2',
            releaseId: '5',
            shiftId: '9',
            shiftCode: 'MORNING',
            area: { id: '2', name: '东片区' },
            deliveryMethod: 'HOME',
            homeAddress: '江岸东路 2 号',
            validUntil: '2026-11-25T12:00:00+08:00',
          },
          ...pendingItems,
        ]
        return {
          status: 'LOAD_RETURNED',
          tripId: '88',
          originUnitId: '1',
          workerId: '3',
          shiftId: '9',
          tripParcelId: '202',
          parcelId: '102',
          waybillNo: '000726050002',
          area: { id: '2', name: '东片区' },
          parcelStage: 'IN_STATION',
          holderKind: 'NETWORK',
          holderUnitId: '1',
          parcelVersion: '3',
          authorizationStatus: 'ACTIVE',
          authorizationVersion: '2',
          authorizationRestored: true,
          returnedAt: '2026-11-25T08:18:00+08:00',
          returnedBy: '7',
          receivedEventId: '302',
          closedEventId: '402',
          pickedUpCount: 1,
        }
      }
      return {
        status: 'ALREADY_LOAD_RETURNED',
        tripId: '88',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        tripParcelId: '202',
        parcelId: '102',
        waybillNo: '000726050002',
        area: { id: '2', name: '东片区' },
        parcelStage: 'IN_STATION',
        holderKind: 'NETWORK',
        holderUnitId: '1',
        parcelVersion: '3',
        authorizationStatus: 'ACTIVE',
        authorizationVersion: '2',
        authorizationRestored: false,
        returnedAt: '2026-11-25T08:18:00+08:00',
        returnedBy: '7',
        receivedEventId: '302',
        closedEventId: '402',
        pickedUpCount: 1,
      }
    },
  })

  await panel.loadAll(1)
  let focusCount = 0
  panel.scanInput.value = { focus() { focusCount++ } }
  panel.startLoadReturnScanning()
  await vue.nextTick()
  assert.equal(panel.scanMode.value, 'load_return')
  assert.equal(focusCount, 1)

  panel.waybillInput.value = '000726050002\r\n'
  panel.queueScan()
  assert.equal(panel.waybillInput.value, '')
  assert.equal(focusCount, 2)
  await flushAsync()

  assert.equal(posts.length, 1)
  assert.deepEqual(posts[0].body, { waybillNo: '000726050002' })
  assert.equal(panel.trip.value.pickedUpCount, 1)
  assert.equal(panel.pickupPage.value.total, 2)
  assert.match(panel.scanHistory.value[0].message, /未出库/)

  // Duplicate load-return scan with a new key does not change counts.
  panel.waybillInput.value = '000726050002'
  panel.queueScan()
  await flushAsync()
  assert.equal(posts.length, 2)
  assert.notEqual(posts[0].key, posts[1].key)
  assert.equal(panel.trip.value.pickedUpCount, 1)
  assert.equal(panel.pickupPage.value.total, 2)
  assert.match(panel.scanHistory.value[0].message, /重复/)
})

test('回库超时后查证回执 COURIER_LOAD_RETURN 未命中再用原操作标识重试，查证命中则继续队列', async () => {
  const posts = []
  const verifiedPaths = []
  let failOnce = true
  let verifiedHit = false

  const tripState = {
    tripId: '89',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-11-25T08:15:00+08:00',
    version: '0',
    pickedUpCount: 2,
    items: [],
  }

  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/operations/COURIER_LOAD_RETURN/')) {
        verifiedPaths.push(path)
        if (!verifiedHit) {
          throw new MockApiError('未查到这次操作的已提交结果。', 404, 'req-404', 'OPERATION_NOT_FOUND')
        }
        return {
          status: 200,
          result: {
            status: 'LOAD_RETURNED',
            tripId: '89',
            originUnitId: '1',
            workerId: '3',
            shiftId: '9',
            tripParcelId: '205',
            parcelId: '105',
            waybillNo: '000726050005',
            area: { id: '2', name: '东片区' },
            parcelStage: 'IN_STATION',
            holderKind: 'NETWORK',
            holderUnitId: '1',
            parcelVersion: '3',
            authorizationStatus: 'ACTIVE',
            authorizationVersion: '2',
            authorizationRestored: true,
            returnedAt: '2026-11-25T08:22:00+08:00',
            returnedBy: '7',
            receivedEventId: '305',
            closedEventId: '405',
            pickedUpCount: 0,
          },
        }
      }
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: [], page: 1, pageSize: 100, total: 0 }
      }
      return { trip: tripState }
    },
    async postJson(path, body, options) {
      posts.push({ path, body, key: options.operationKey })
      if (body.waybillNo === '000726050004' && failOnce) {
        failOnce = false
        throw new Error('timeout')
      }
      if (body.waybillNo === '000726050005') {
        throw new Error('timeout after commit')
      }
      return {
        status: 'LOAD_RETURNED',
        tripId: '89',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        tripParcelId: '204',
        parcelId: '104',
        waybillNo: '000726050004',
        area: { id: '2', name: '东片区' },
        parcelStage: 'IN_STATION',
        holderKind: 'NETWORK',
        holderUnitId: '1',
        parcelVersion: '3',
        authorizationStatus: 'ACTIVE',
        authorizationVersion: '2',
        authorizationRestored: true,
        returnedAt: '2026-11-25T08:21:00+08:00',
        returnedBy: '7',
        receivedEventId: '304',
        closedEventId: '404',
        pickedUpCount: 1,
      }
    },
  })

  // Before trip loads, load-return mode cannot be entered.
  panel.startLoadReturnScanning()
  assert.equal(panel.scanMode.value, 'idle')

  await panel.loadAll(1)
  panel.startLoadReturnScanning()
  assert.equal(panel.scanMode.value, 'load_return')

  panel.waybillInput.value = '000726050004'
  panel.queueScan()
  await flushAsync()

  assert.ok(panel.pendingConfirmation.value)
  const key1 = panel.pendingConfirmation.value.scan.key
  await panel.verifyPendingScan()
  assert.equal(verifiedPaths[0], '/operations/COURIER_LOAD_RETURN/' + encodeURIComponent(key1))
  assert.ok(panel.pendingConfirmation.value)

  panel.retryPendingScan()
  await flushAsync()
  assert.equal(panel.pendingConfirmation.value, null)
  assert.equal(posts.length, 2)
  assert.equal(posts[0].key, key1)
  assert.equal(posts[1].key, key1)
  assert.equal(posts[1].path, '/staff/delivery-trips/89/load-returns')

  // Second timeout where receipt IS committed: verifyPendingScan resolves it directly.
  verifiedHit = true
  panel.waybillInput.value = '000726050005'
  panel.queueScan()
  await flushAsync()
  assert.ok(panel.pendingConfirmation.value)
  await panel.verifyPendingScan()
  await flushAsync()
  assert.equal(panel.pendingConfirmation.value, null)
  assert.match(panel.scanHistory.value[0].message, /已查证生效/)
})

test('部分回库缩减阻断名单，全部回库清除提示', () => checkClosureRefresh(true))
test('候领第 2 页关趟后不将首页授权归因为本趟回库', () => checkClosureRefresh(false))

async function checkClosureRefresh(checkBlockingRefresh) {
  let closed = false
  const posts = []
  const restoredItem = {
    parcelId: '101',
    waybillNo: '000726070001',
    authorizationVersion: '2',
    releaseId: '5',
    shiftId: '9',
    shiftCode: 'MORNING',
    area: { id: '2', name: '东片区' },
    deliveryMethod: 'HOME',
    homeAddress: '江岸关趟路 1 号',
    validUntil: '2026-12-01T18:00:00+08:00',
  }
  const existingCandidate = {
    parcelId: '102',
    waybillNo: '000726070002',
    authorizationVersion: '0',
    releaseId: '5',
    shiftId: '9',
    shiftCode: 'MORNING',
    area: { id: '2', name: '东片区' },
    deliveryMethod: 'HOME',
    homeAddress: '江岸关趟路 2 号',
    validUntil: '2026-12-01T18:00:00+08:00',
  }
  let tripState = {
    tripId: '95',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-12-01T08:15:00+08:00',
    version: '0',
    pickedUpCount: 1,
    items: [
      {
        tripParcelId: '201',
        parcelId: '101',
        waybillNo: '000726070001',
        area: { id: '2', name: '东片区' },
        deliveryMethod: 'HOME',
        homeAddress: '江岸关趟路 1 号',
        stage: 'OUT_FOR_DELIVERY',
        pickedUpAt: '2026-12-01T08:15:00+08:00',
        receivedEventId: '301',
      },
    ],
  }

  let settled = false
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) {
        const items = closed ? [restoredItem, existingCandidate] : [existingCandidate]
        if (path.includes('page=2')) {
          const pageTwoCandidate = { ...existingCandidate, parcelId: '202', waybillNo: '000726070102' }
          return { items: [pageTwoCandidate], page: 2, pageSize: 100, total: 101 }
        }
        return { items, page: 1, pageSize: 100, total: items.length }
      }
      if (path === '/staff/me/delivery-trips/current') {
        return { trip: closed ? null : tripState }
      }
      throw new Error('unexpected GET ' + path)
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/delivery-trips/95/closures')
      posts.push({ path, body, key: options.operationKey })
      if (!settled) {
        throw new MockApiError(
          '本趟仍有未结清包裹，请先结清后再关趟。',
          409,
          'req-unsettled',
          'TRIP_UNSETTLED_PARCELS',
          [
            { parcelId: '101', waybillNo: '000726070001', reason: 'UNSETTLED_IN_TRIP' },
            { parcelId: '103', waybillNo: '000726070003', reason: 'UNSETTLED_IN_TRIP' },
          ],
        )
      }
      closed = true
      return {
        status: 'CLOSED',
        tripId: '95',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        shiftCode: 'MORNING',
        openedAt: '2026-12-01T08:15:00+08:00',
        closedAt: '2026-12-01T09:30:00+08:00',
        closedBy: '7',
        version: '1',
        settledParcelCount: 1,
        loadReturnedCount: 1,
      }
    },
  })

  const [first] = tripState.items
  tripState = { ...tripState, pickedUpCount: 2, items: [
    first, { ...first, tripParcelId: '203', parcelId: '103', waybillNo: '000726070003' },
  ] }
  await panel.loadAll(2)
  if (checkBlockingRefresh) {
    await panel.closeCurrentTrip()
    await flushAsync()
    assert.equal(posts.length, 1)
    assert.deepEqual(posts[0].body, { expectedVersion: '0' })
    assert.equal(panel.closureFeedback.value.kind, 'blocked')
    assert.deepEqual(panel.closureFeedback.value.blockingConflicts.map(item => item.waybillNo),
      ['000726070001', '000726070003'])
    assert.ok(panel.trip.value)

    tripState = { ...tripState, pickedUpCount: 1, items: [first] }
    await panel.loadAll(2)
    assert.deepEqual(panel.closureFeedback.value.blockingConflicts.map(item => item.parcelId), ['101'])
  }

  settled = true
  tripState = { ...tripState, pickedUpCount: 0, items: [] }
  await panel.loadAll(2)
  assert.equal(panel.closureFeedback.value, null)
  await panel.closeCurrentTrip()
  await flushAsync()

  assert.equal(posts.length, checkBlockingRefresh ? 2 : 1)
  if (checkBlockingRefresh) assert.notEqual(posts[0].key, posts[1].key)
  assert.equal(panel.trip.value, null)
  assert.equal(panel.pickupPage.value.total, 2)
  assert.equal(panel.closureFeedback.value.kind, 'closed')
  assert.equal(panel.closureFeedback.value.closedAt, '2026-12-01T09:30:00+08:00')
  assert.equal(panel.pickupPage.value.page, 1)
  assert.equal(panel.closureFeedback.value.restoredWaybills, undefined)
}

test('刷新后清除另一会话已结束或已换趟的阻断提示', async () => {
  for (const replacement of [null, { tripId: '98', pickedUpCount: 1, items: [{ parcelId: '101' }] }]) {
    let trip = { tripId: '97', version: '0', pickedUpCount: 1, items: [{ parcelId: '101' }] }
    const panel = loadPanel({
      async requestJson(path) {
        return path.startsWith('/staff/me/pickup-items')
          ? { items: [], page: 1, pageSize: 100, total: 0 }
          : { trip }
      },
      async postJson() {
        throw new MockApiError('仍有未结清包裹', 409, 'req-blocked', 'TRIP_UNSETTLED_PARCELS',
          [{ parcelId: '101', waybillNo: '000726070001', reason: 'UNSETTLED_IN_TRIP' }])
      },
    })
    await panel.loadAll(1)
    await panel.closeCurrentTrip()
    await flushAsync()
    assert.equal(panel.closureFeedback.value.kind, 'blocked')
    trip = replacement
    await panel.loadAll(1)
    assert.equal(panel.closureFeedback.value, null)
  }
})

for (const refreshFails of [false, true]) {
  test(`查证关趟回执后立即移除旧趟次，后续刷新${refreshFails ? '失败' : '延迟'}`, async () => {
    const refresh = Promise.withResolvers()
    let confirmed = false
    let posts = 0
    const trip = { tripId: '96', version: '0', pickedUpCount: 0, items: [] }
    const panel = loadPanel({
      async requestJson(path) {
        if (path.startsWith('/operations/COURIER_TRIP_CLOSURE/')) {
          confirmed = true
          return { result: { status: 'CLOSED', tripId: '96', settledParcelCount: 1, loadReturnedCount: 1 } }
        }
        if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, total: 0 }
        return confirmed ? refresh.promise : { trip }
      },
      async postJson() {
        posts++
        throw new Error('response lost')
      },
    })
    await panel.loadAll(1)
    panel.scanMode.value = 'load_return'
    await panel.closeCurrentTrip()
    const verification = panel.verifyPendingClosure()
    await flushAsync()
    const immediateTrip = panel.trip.value
    const immediateFeedback = panel.closureFeedback.value
    await panel.closeCurrentTrip()
    if (refreshFails) refresh.reject(new Error('refresh failed'))
    else refresh.resolve({ trip: null })
    await verification
    assert.equal(immediateTrip, null)
    assert.equal(immediateFeedback.kind, 'closed')
    assert.equal(panel.trip.value, null)
    assert.equal(panel.scanMode.value, 'idle')
    assert.equal(panel.pendingClosure.value, null)
    assert.equal(panel.closureFeedback.value.kind, 'closed')
    assert.equal(posts, 1)
  })
}

test('关趟超时提示结果待确认，支持查证 COURIER_TRIP_CLOSURE 回执未命中后原键重试与命中直接完成', async () => {
  const posts = []
  const verifiedPaths = []
  let attempt = 0
  let closed = false
  let verifyHit = false

  const tripState = {
    tripId: '96',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-12-01T08:15:00+08:00',
    version: '0',
    pickedUpCount: 0,
    items: [],
  }

  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/operations/COURIER_TRIP_CLOSURE/')) {
        verifiedPaths.push(path)
        if (!verifyHit) {
          throw new MockApiError('未查到这次操作的已提交结果。', 404, 'req-404', 'OPERATION_NOT_FOUND')
        }
        closed = true
        return {
          status: 200,
          result: {
            status: 'CLOSED',
            tripId: '96',
            originUnitId: '1',
            workerId: '3',
            shiftId: '9',
            shiftCode: 'MORNING',
            openedAt: '2026-12-01T08:15:00+08:00',
            closedAt: '2026-12-01T10:00:00+08:00',
            closedBy: '7',
            version: '1',
            settledParcelCount: 1,
            loadReturnedCount: 1,
          },
        }
      }
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: [], page: 1, pageSize: 100, total: 0 }
      }
      return { trip: closed ? null : tripState }
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/delivery-trips/96/closures')
      posts.push({ body, key: options.operationKey })
      attempt++
      if (attempt <= 2) {
        throw new Error('The operation was aborted due to timeout')
      }
      closed = true
      return {
        status: 'CLOSED',
        tripId: '96',
        originUnitId: '1',
        workerId: '3',
        shiftId: '9',
        shiftCode: 'MORNING',
        openedAt: '2026-12-01T08:15:00+08:00',
        closedAt: '2026-12-01T10:00:00+08:00',
        closedBy: '7',
        version: '1',
        settledParcelCount: 1,
        loadReturnedCount: 1,
      }
    },
  })

  await panel.loadAll(1)
  await panel.closeCurrentTrip()
  await flushAsync()

  assert.ok(panel.pendingClosure.value)
  assert.match(panel.pendingClosure.value.note, /结果待确认/)
  const originalKey = panel.pendingClosure.value.key

  // Receipt query misses -> stays pending with guidance.
  await panel.verifyPendingClosure()
  assert.equal(verifiedPaths.length, 1)
  assert.equal(verifiedPaths[0], '/operations/COURIER_TRIP_CLOSURE/' + encodeURIComponent(originalKey))
  assert.ok(panel.pendingClosure.value)
  assert.match(panel.pendingClosure.value.note, /未查到已提交关趟回执/)

  // Retry reuses exact original Idempotency-Key (attempt 2 also times out).
  await panel.retryPendingClosure()
  await flushAsync()
  assert.equal(posts.length, 2)
  assert.equal(posts[1].key, originalKey)
  assert.ok(panel.pendingClosure.value)

  // Now server committed; verifyPendingClosure resolves directly without another POST.
  verifyHit = true
  await panel.verifyPendingClosure()
  await flushAsync()
  assert.equal(panel.pendingClosure.value, null)
  assert.equal(posts.length, 2)
  assert.equal(panel.trip.value, null)
  assert.equal(panel.closureFeedback.value.kind, 'closed')
  assert.match(panel.closureFeedback.value.message, /已查证生效/)
})

for (const reason of [null, 'ACCESS_BLOCKED']) {
  test(reason ? '登记失败后移到待返站分组' : '签收成功后移到已处理分组', async () => {
    const item = { parcelId: '101', waybillNo: '000726070091', stage: 'OUT_FOR_DELIVERY' }
    const updated = { ...item, stage: reason ? 'PENDING_STATION_RETURN' : 'DELIVERED_TO_RECIPIENT' }
    let trip = { tripId: '95', pickedUpCount: 1, items: [item], processedItems: [] }
    const posts = []
    const panel = loadPanel({
      async requestJson(path) {
        return path.startsWith('/staff/me/pickup-items')
          ? { items: [], page: 1, total: 0 }
          : { trip }
      },
      async postJson(path, body, options) {
        posts.push({ path, body, key: options.operationKey })
        trip = { ...trip, items: reason ? [updated] : [], processedItems: reason ? [] : [updated] }
        return { waybillNo: item.waybillNo }
      },
    })

    await panel.loadAll()
    if (reason) panel.failureDraft.value = { parcelId: item.parcelId, reason }
    panel.startDelivery(item, reason)
    await flushAsync()

    assert.equal(posts.length, 1)
    assert.equal(posts[0].path, '/staff/parcels/101/' + (reason ? 'delivery-attempts' : 'delivery-results'))
    assert.deepEqual(posts[0].body, reason ? { reasonCode: reason } : undefined)
    assert.ok(posts[0].key)
    assert.equal(panel.failureDraft.value, null)
    assert.deepEqual(panel.tripGroups.value[0].items, [])
    assert.deepEqual(panel.tripGroups.value[reason ? 1 : 2].items, [updated])
    assert.match(panel.deliveryFeedback.value, reason ? /待返站/ : /已交给收件人/)
  })
}

test('签收选择门卫代收时携带签收类型', async () => {
  const item = { parcelId: '101', waybillNo: '000726070091', stage: 'OUT_FOR_DELIVERY' }
  const posts = []
  const panel = loadPanel({
    async requestJson(path) {
      return path.startsWith('/staff/me/pickup-items')
        ? { items: [], page: 1, total: 0 }
        : { trip: { tripId: '95', pickedUpCount: 1, items: [item], processedItems: [] } }
    },
    async postJson(path, body, options) {
      posts.push({ path, body, key: options.operationKey })
      return { waybillNo: item.waybillNo }
    },
  })
  await panel.loadAll()
  panel.signTypes.value[item.parcelId] = 'GUARD'
  panel.startDelivery(item, null)
  await flushAsync()
  assert.deepEqual(posts[0].body, { signType: 'GUARD' })
})

test('投递登记冲突后收起表单并在后台刷新当前趟次', async () => {
  const item = { parcelId: '101', waybillNo: '000726070091', stage: 'OUT_FOR_DELIVERY' }
  const trip = { tripId: '95', pickedUpCount: 1, items: [item], processedItems: [] }
  const refresh = Promise.withResolvers()
  let tripReads = 0
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, total: 0 }
      return ++tripReads === 1 ? { trip } : refresh.promise
    },
    async postJson() {
      throw new MockApiError('包裹状态已变化。', 409)
    },
  })

  await panel.loadAll()
  panel.failureDraft.value = { parcelId: item.parcelId, reason: 'ACCESS_BLOCKED' }
  panel.startDelivery(item, 'ACCESS_BLOCKED')
  await flushAsync()
  assert.equal(panel.failureDraft.value, null)
  assert.equal(panel.pendingDelivery.value, null)
  assert.equal(panel.loading.value, false)
  assert.equal(tripReads, 2)

  const updated = { ...item, stage: 'PENDING_STATION_RETURN' }
  refresh.resolve({ trip: { ...trip, items: [updated] } })
  await flushAsync()
  assert.deepEqual(panel.tripGroups.value[1].items, [updated])
  assert.equal(panel.deliveryFeedback.value, '包裹状态已变化。')
})

test('返站扫码挂载时不抢焦，超时后原键重试并恢复扫码', async () => {
  const posts = []
  const mounted = []
  const panel = loadPanel({
    async postJson(path, body, options) {
      posts.push({ path, body, key: options.operationKey })
      if (posts.length === 1) throw new Error('timeout')
      return { waybillNo: body.waybillNo }
    },
  }, 'StationReturnPanel.vue', callback => mounted.push(callback))
  let focused = 0
  let selected = 0
  panel.input.value = { focus() { focused++ }, select() { selected++ } }
  for (const callback of mounted) callback()
  assert.equal(focused, 0)

  panel.waybill.value = '000726070092\r\n'
  await panel.receive()
  assert.equal(focused, 1)
  assert.equal(selected, 0)
  assert.equal(panel.pending.value.waybill, '000726070092')
  assert.match(panel.feedback.value, /结果待确认/)

  await panel.receive()
  assert.equal(posts.length, 2)
  assert.equal(posts[0].path, '/staff/station-returns')
  assert.deepEqual(posts[0].body, { waybillNo: '000726070092' })
  assert.ok(posts[0].key)
  assert.deepEqual(posts[1], posts[0])
  assert.equal(panel.pending.value, null)
  assert.equal(panel.waybill.value, '')
  assert.equal(focused, 2)
  assert.equal(selected, 1)
  assert.match(panel.feedback.value, /已返站收回/)
})

test('拦截信号重载待办，过期响应无法恢复旧强警，确认不写业务', async () => {
  const mounted = []
  const unmounted = []
  const reads = []
  let stream
  const original = globalThis.EventSource
  globalThis.EventSource = class extends EventTarget {
    constructor(url) {
      super()
      assert.equal(url, '/api/v1/staff/me/intercept-events')
      stream = this
    }
    close() { this.closed = true }
  }
  try {
    const panel = loadPanel({
      async requestJson(path, options) {
        if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, total: 0 }
        if (path === '/staff/me/delivery-trips/current') return { trip: null }
        assert.equal(path, '/staff/me/intercept-tasks')
        const read = Promise.withResolvers()
        reads.push({ ...read, signal: options.signal })
        return read.promise
      },
      async postJson() { assert.fail('确认拦截提示不应写入业务') },
    }, 'CourierWorkbenchPanel.vue', callback => mounted.push(callback), callback => unmounted.push(callback))
    mounted.forEach(callback => callback())
    await flushAsync()
    stream.onopen()
    stream.dispatchEvent(new Event('refresh'))
    const current = reads.at(-1)
    const stale = reads.at(-2)
    assert.equal(stale.signal.aborted, true)
    const reroute = { exceptionId: '2', waybillNo: '0002', kind: 'REROUTE_REQUEST' }
    const refund = { exceptionId: '3', waybillNo: '0003', kind: 'INTERCEPT_REFUND' }
    current.resolve([reroute, refund])
    stale.resolve([{ ...refund, exceptionId: '1' }])
    await flushAsync()
    assert.equal(panel.interceptAlert.value.title, '上游改址 · 暂停派送')
    panel.confirmInterceptAlert()
    assert.equal(panel.interceptAlert.value.title, '退款拦截 · 暂停派送')
    panel.confirmInterceptAlert()
    assert.equal(panel.interceptAlert.value, null)

    stream.onopen()
    reads.at(-1).resolve([refund])
    await flushAsync()
    assert.equal(panel.interceptAlert.value, null)
    stream.dispatchEvent(new Event('refresh'))
    unmounted.forEach(callback => callback())
    assert.equal(stream.closed, true)
    assert.equal(reads.at(-1).signal.aborted, true)
  } finally {
    unmounted.forEach(callback => callback())
    globalThis.EventSource = original
  }
})

test('关趟前分类统计未结件，单票留仓次日派按 item.tripId 携带 DEFER_NEXT_DAY，拒绝待返站件且支持超时查证后关趟', async () => {
  const posts = []
  const verifiedPaths = []
  const outItem = {
    tripId: '77',
    tripParcelId: '501',
    parcelId: '101',
    waybillNo: '000726070081',
    area: { id: '2', name: '东片区' },
    deliveryMethod: 'HOME',
    homeAddress: '江岸关趟街 81 号',
    stage: 'OUT_FOR_DELIVERY',
    pickedUpAt: '2026-12-01T08:15:00+08:00',
    receivedEventId: '301',
    attemptCount: 0,
    outcome: null,
    signType: null,
  }
  const failedItem = {
    ...outItem,
    tripId: '95',
    tripParcelId: '502',
    parcelId: '102',
    waybillNo: '000726070082',
    stage: 'PENDING_STATION_RETURN',
    attemptCount: 1,
  }
  let tripState = {
    tripId: '95',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-12-01T08:15:00+08:00',
    version: '0',
    pickedUpCount: 2,
    items: [outItem, failedItem],
    processedItems: [],
  }
  let deferAttempt = 0
  let verifyHit = false
  let closed = false

  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/operations/COURIER_LOAD_RETURN/')) {
        verifiedPaths.push(path)
        if (!verifyHit) {
          throw new MockApiError('未查到这次操作的已提交结果。', 404, 'req-404', 'OPERATION_NOT_FOUND')
        }
        tripState = { ...tripState, pickedUpCount: 0, items: [] }
        return {
          status: 200,
          result: {
            status: 'LOAD_RETURNED',
            reasonCode: 'DEFER_NEXT_DAY',
            tripId: '77',
            originUnitId: '1',
            workerId: '3',
            shiftId: '8',
            tripParcelId: '501',
            parcelId: '101',
            waybillNo: '000726070081',
            area: { id: '2', name: '东片区' },
            parcelStage: 'IN_STATION',
            holderKind: 'NETWORK',
            holderUnitId: '1',
            parcelVersion: '3',
            authorizationStatus: 'REVOKED',
            authorizationVersion: '2',
            authorizationRestored: false,
            returnedAt: '2026-12-01T18:00:00+08:00',
            returnedBy: '7',
            receivedEventId: '301',
            closedEventId: '399',
            pickedUpCount: 0,
          },
        }
      }
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: [], page: 1, pageSize: 100, total: 0 }
      }
      return { trip: closed ? null : tripState }
    },
    async postJson(path, body, options) {
      posts.push({ path, body, key: options.operationKey })
      if (path.endsWith('/load-returns')) {
        deferAttempt++
        if (deferAttempt <= 2) {
          throw new Error('The operation was aborted due to timeout')
        }
      }
      if (path === '/staff/delivery-trips/95/closures') {
        closed = true
        return {
          status: 'CLOSED',
          tripId: '95',
          originUnitId: '1',
          workerId: '3',
          shiftId: '9',
          shiftCode: 'MORNING',
          openedAt: '2026-12-01T08:15:00+08:00',
          closedAt: '2026-12-01T18:05:00+08:00',
          closedBy: '7',
          version: '1',
          settledParcelCount: 2,
          loadReturnedCount: 1,
        }
      }
      throw new Error('unexpected POST ' + path)
    },
  })

  await panel.loadAll(1)
  assert.equal(panel.unsettledOutForDeliveryCount.value, 1)
  assert.equal(panel.unsettledPendingReturnCount.value, 1)
  assert.equal(panel.hasRolledOverItems.value, true)

  // PENDING_STATION_RETURN item cannot be deferred by courier.
  await panel.deferNextDay(failedItem)
  assert.equal(posts.length, 0)

  // OUT_FOR_DELIVERY item posts to its own item.tripId (77) with DEFER_NEXT_DAY and Idempotency-Key.
  await panel.deferNextDay(outItem)
  await flushAsync()
  assert.equal(posts.length, 1)
  assert.equal(posts[0].path, '/staff/delivery-trips/77/load-returns')
  assert.deepEqual(posts[0].body, { waybillNo: '000726070081', reasonCode: 'DEFER_NEXT_DAY' })
  assert.ok(posts[0].key)
  assert.ok(panel.pendingDefer.value)
  const originalKey = panel.pendingDefer.value.key

  // Miss on receipt lookup keeps pendingDefer; retry reuses exact Idempotency-Key.
  await panel.verifyPendingDefer()
  assert.equal(verifiedPaths[0], '/operations/COURIER_LOAD_RETURN/' + encodeURIComponent(originalKey))
  assert.ok(panel.pendingDefer.value)
  await panel.retryPendingDefer()
  await flushAsync()
  assert.equal(posts.length, 2)
  assert.equal(posts[1].key, originalKey)

  // Once receipt is found, pendingDefer clears and subsequent trip closure succeeds.
  verifyHit = true
  await panel.verifyPendingDefer()
  await flushAsync()
  assert.equal(panel.pendingDefer.value, null)
  assert.match(panel.deliveryFeedback.value, /已留仓次日派/)
  assert.equal(panel.unsettledOutForDeliveryCount.value, 0)

  await panel.closeCurrentTrip()
  await flushAsync()
  assert.equal(panel.trip.value, null)
  assert.equal(panel.closureFeedback.value.kind, 'closed')
})

async function flushAsync() {
  for (let i = 0; i < 12; i++) {
    await new Promise(resolve => setTimeout(resolve, 0))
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
    './TripStopOrderPanel.vue': { default: {} },
    './TripPositionReport.vue': { default: {} },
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
