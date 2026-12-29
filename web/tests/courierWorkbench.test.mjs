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
  assert.match(panel.scanHistory.value[1].message, /领件成功/)
})

test('领件超时后展示结果待确认，先确认结果未命中再重试', async () => {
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
  assert.match(panel.pendingConfirmation.value.note, /未查到已提交结果/)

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

test('领件超时但服务端已提交时，确认结果直接确认并继续后续队列', async () => {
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
  assert.match(panel.scanHistory.value[1].message, /已确认/)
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
  assert.deepEqual(posts[0].body, {
    waybillNo: '000726050002',
    tripParcelId: '202',
    receivedEventId: '302',
  })
  assert.equal(panel.trip.value.pickedUpCount, 1)
  assert.equal(panel.pickupPage.value.total, 2)
  assert.match(panel.scanHistory.value[0].message, /当天可再领/)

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

test('回库超时后确认结果 COURIER_LOAD_RETURN 未命中再重试，确认命中则继续队列', async () => {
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
  assert.match(panel.scanHistory.value[0].message, /已确认/)
})

test('派送中多选「已交回，明日再派」逐票展示成功、失败与待确认，并仅对未确认票用原键查证或重试', async () => {
  const posts = []
  const verifiedPaths = []
  let verifyHit = false
  const makeItem = (id, wb, tpId, evId) => ({
    tripId: '95',
    tripParcelId: tpId,
    parcelId: id,
    waybillNo: wb,
    area: { id: '2', name: '东片区' },
    deliveryMethod: 'HOME',
    homeAddress: '江岸路 1 号',
    stage: 'OUT_FOR_DELIVERY',
    pickedUpAt: '2026-12-01T08:15:00+08:00',
    receivedEventId: evId,
    attemptCount: 0,
    outcome: null,
    signType: null,
  })
  let tripState = {
    tripId: '95',
    originUnitId: '1',
    workerId: '3',
    shiftId: '9',
    shiftCode: 'MORNING',
    status: 'OPEN',
    openedAt: '2026-12-01T08:15:00+08:00',
    version: '0',
    pickedUpCount: 3,
    items: [
      makeItem('101', '000726070001', '201', '301'),
      makeItem('102', '000726070002', '202', '302'),
      makeItem('103', '000726070003', '203', '303'),
    ],
    processedItems: [],
  }
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/operations/COURIER_LOAD_RETURN/')) {
        verifiedPaths.push(path)
        if (!verifyHit) {
          throw new MockApiError('未查到这次操作的已提交结果。', 404, 'req-404', 'OPERATION_NOT_FOUND')
        }
        tripState = { ...tripState, tripId: null, pickedUpCount: 0, items: [] }
        return {
          status: 200,
          result: {
            status: 'LOAD_RETURNED',
            reasonCode: 'DEFER_NEXT_DAY',
            tripId: '95',
            waybillNo: '000726070003',
            earliestPickupDate: '2026-12-02',
          },
        }
      }
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: [], page: 1, pageSize: 100, total: 0, deferredTotal: 2, deferredItems: [] }
      }
      return { trip: tripState }
    },
    async postJson(path, body, options) {
      assert.equal(path, '/staff/delivery-trips/95/load-returns')
      posts.push({ path, body, key: options.operationKey })
      if (body.waybillNo === '000726070001') {
        return {
          status: 'LOAD_RETURNED',
          reasonCode: 'DEFER_NEXT_DAY',
          tripId: '95',
          waybillNo: '000726070001',
          earliestPickupDate: '2026-12-02',
        }
      }
      if (body.waybillNo === '000726070002') {
        throw new MockApiError('该运单当前状态不满足装车回库条件', 409, 'req-409', 'PARCEL_STATE_CONFLICT')
      }
      throw new Error('The operation was aborted due to timeout')
    },
  })

  await panel.loadAll(1)
  panel.toggleBatchMode()
  panel.toggleSelectAllVisible()
  assert.equal(panel.selectedBatchIds.value.size, 3)

  panel.requestBatchDeferConfirm()
  assert.equal(panel.batchDeferConfirming.value, true)
  await panel.confirmBatchDefer()
  await flushAsync()

  assert.equal(posts.length, 3)
  assert.deepEqual(posts[0].body, {
    waybillNo: '000726070001',
    reasonCode: 'DEFER_NEXT_DAY',
    tripParcelId: '201',
    receivedEventId: '301',
  })
  assert.equal(panel.batchDeferResults.value.length, 3)
  assert.equal(panel.batchDeferResults.value[0].status, 'succeeded')
  assert.equal(panel.batchDeferResults.value[1].status, 'failed')
  assert.equal(panel.batchDeferResults.value[2].status, 'unconfirmed')

  const unconfirmed = panel.batchDeferResults.value[2]
  const originalKey = unconfirmed.key
  await panel.verifyBatchDeferEntry(unconfirmed)
  assert.equal(verifiedPaths[0], '/operations/COURIER_LOAD_RETURN/' + encodeURIComponent(originalKey))
  assert.equal(unconfirmed.status, 'unconfirmed')

  // Retry unconfirmed item reuses exact original key & tripParcelId/receivedEventId.
  await panel.retryBatchDeferEntry(unconfirmed)
  assert.equal(posts.length, 4)
  assert.equal(posts[3].key, originalKey)
  assert.equal(posts[3].body.tripParcelId, '203')
  assert.equal(posts[3].body.receivedEventId, '303')

  // Verify hit resolves entry to succeeded without extra POST.
  verifyHit = true
  await panel.verifyBatchDeferEntry(unconfirmed)
  await flushAsync()
  assert.equal(unconfirmed.status, 'succeeded')
  assert.equal(posts.length, 4)
})

test('在手包裹清空后无当前路线但今日已处理仍可查，全程零次 /closures 请求', async () => {
  const seenPaths = []
  const panel = loadPanel({
    async requestJson(path) {
      seenPaths.push(path)
      if (path.startsWith('/staff/me/pickup-items')) {
        return { items: [], page: 1, pageSize: 100, total: 0, deferredTotal: 0, deferredItems: [] }
      }
      return {
        trip: {
          tripId: null,
          originUnitId: '1',
          workerId: '3',
          shiftId: null,
          shiftCode: null,
          status: null,
          openedAt: null,
          version: null,
          pickedUpCount: 0,
          items: [],
          processedItems: [
            {
              tripId: '95',
              tripParcelId: '201',
              parcelId: '101',
              waybillNo: '000726070001',
              area: { id: '2', name: '东片区' },
              deliveryMethod: 'HOME',
              homeAddress: '江岸路 1 号',
              stage: 'DELIVERED',
              pickedUpAt: '2026-12-01T08:15:00+08:00',
              receivedEventId: '301',
              attemptCount: 0,
              outcome: 'DELIVERED_TO_RECIPIENT',
              signType: 'FAMILY',
            },
          ],
        },
      }
    },
    async postJson(path) {
      seenPaths.push(path)
      throw new Error('unexpected POST ' + path)
    },
  })

  await panel.loadAll(1)
  assert.equal(panel.totalUnsettledCount.value, 0)
  assert.equal(panel.processedItems.value.length, 1)
  assert.equal(panel.processedItems.value[0].signType, 'FAMILY')
  assert.ok(seenPaths.every(p => !p.includes('/closures')))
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

test('返站扫码挂载时不抢焦，超时后重试并恢复扫码', async () => {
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

test('分类统计派送中与待返站件，单票明日再派按 item.tripId 携带 DEFER_NEXT_DAY 与领件明细，拒绝待返站件且支持超时查证', async () => {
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
            authorizationStatus: 'ACTIVE',
            authorizationVersion: '2',
            authorizationRestored: false,
            earliestPickupDate: '2026-12-02',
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
      return { trip: tripState }
    },
    async postJson(path, body, options) {
      posts.push({ path, body, key: options.operationKey })
      if (path.endsWith('/load-returns')) {
        deferAttempt++
        if (deferAttempt <= 2) {
          throw new Error('The operation was aborted due to timeout')
        }
      }
      throw new Error('unexpected POST ' + path)
    },
  })

  await panel.loadAll(1)
  assert.equal(panel.unsettledOutForDeliveryCount.value, 1)
  assert.equal(panel.unsettledPendingReturnCount.value, 1)

  // PENDING_STATION_RETURN item cannot be deferred by courier.
  await panel.deferNextDay(failedItem)
  assert.equal(posts.length, 0)

  // OUT_FOR_DELIVERY item posts to its own item.tripId (77) with DEFER_NEXT_DAY, tripParcelId, receivedEventId and Idempotency-Key.
  await panel.deferNextDay(outItem)
  await flushAsync()
  assert.equal(posts.length, 1)
  assert.equal(posts[0].path, '/staff/delivery-trips/77/load-returns')
  assert.deepEqual(posts[0].body, {
    waybillNo: '000726070081',
    reasonCode: 'DEFER_NEXT_DAY',
    tripParcelId: '501',
    receivedEventId: '301',
  })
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

  // Once receipt is found, pendingDefer clears without requiring any manual trip closure.
  verifyHit = true
  await panel.verifyPendingDefer()
  await flushAsync()
  assert.equal(panel.pendingDefer.value, null)
  assert.match(panel.deliveryFeedback.value, /已交回，明日再派/)
  assert.equal(panel.unsettledOutForDeliveryCount.value, 0)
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

const deferItem = (id, wb, tp, ev) => ({
  tripId: '95', tripParcelId: tp, parcelId: id, waybillNo: wb,
  area: { id: '2', name: '东片区' }, deliveryMethod: 'HOME', homeAddress: '江岸路 1 号',
  stage: 'OUT_FOR_DELIVERY', pickedUpAt: '2026-12-01T08:15:00+08:00', receivedEventId: ev,
  attemptCount: 0, outcome: null, signType: null,
})
const deferTrip = items => ({
  tripId: '95', originUnitId: '1', workerId: '3', shiftId: '9', shiftCode: 'MORNING',
  status: 'OPEN', openedAt: '2026-12-01T08:15:00+08:00', version: '0',
  pickedUpCount: items.length, items, processedItems: [],
})
const deferOk = wb => ({ status: 'LOAD_RETURNED', reasonCode: 'DEFER_NEXT_DAY', tripId: '95', waybillNo: wb, authorizationStatus: 'ACTIVE', authorizationRestored: false, earliestPickupDate: '2026-12-02' })

test('批量留仓第二批保留第一批未确认记录，不被覆盖丢失', async () => {
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301'), deferItem('102', '000726070002', '202', '302'), deferItem('103', '000726070003', '203', '303')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      return { trip: tripState }
    },
    async postJson(path, body) {
      if (body.waybillNo === '000726070001') throw new Error('The operation was aborted due to timeout')
      return deferOk(body.waybillNo)
    },
  })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  panel.selectedBatchIds.value = new Set(['101', '102'])
  await panel.confirmBatchDefer()
  await flushAsync()
  assert.equal(panel.batchDeferResults.value.find(e => e.parcelId === '101').status, 'unconfirmed')
  assert.equal(panel.batchDeferResults.value.find(e => e.parcelId === '102').status, 'succeeded')

  panel.selectedBatchIds.value = new Set(['103'])
  await panel.confirmBatchDefer()
  await flushAsync()
  assert.ok(panel.batchDeferResults.value.some(e => e.parcelId === '101' && e.status === 'unconfirmed'), '第一批未确认记录应保留')
  assert.ok(panel.batchDeferResults.value.some(e => e.parcelId === '103' && e.status === 'succeeded'))
  assert.ok(!panel.batchDeferResults.value.some(e => e.parcelId === '102'), '已成功记录无需重复保留')
})

test('批量留仓中途卸载页面停止提交后续包裹', async () => {
  const posts = []
  let unmountCb = () => {}
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301'), deferItem('102', '000726070002', '202', '302'), deferItem('103', '000726070003', '203', '303')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      return { trip: tripState }
    },
    async postJson(path, body) {
      posts.push(body.waybillNo)
      if (body.waybillNo === '000726070001') unmountCb()
      return deferOk(body.waybillNo)
    },
  }, 'CourierWorkbenchPanel.vue', () => {}, cb => { unmountCb = cb })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  panel.selectedBatchIds.value = new Set(['101', '102', '103'])
  await panel.confirmBatchDefer()
  await flushAsync()
  assert.equal(posts.length, 1, '卸载后不应继续提交后续包裹')
})

test('签收超时自动重试前卸载页面不再发第二次签收请求', async () => {
  const posts = []
  let unmountCb = () => {}
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      return { trip: tripState }
    },
    async postJson(path) {
      posts.push(path)
      throw new Error('The operation was aborted due to timeout')
    },
  }, 'CourierWorkbenchPanel.vue', () => {}, cb => { unmountCb = cb })
  await panel.loadAll(1)
  const promise = panel.submitDelivery({ parcelId: '101', waybillNo: '000726070001', reason: null, key: 'sign-key-1', signType: 'SELF' })
  await new Promise(resolve => setTimeout(resolve, 50))
  assert.equal(posts.length, 1)
  unmountCb()
  await new Promise(resolve => setTimeout(resolve, 650))
  await promise
  assert.equal(posts.length, 1, '卸载后不应再发第二次签收请求')
})

test('回库成功与能否再领分离：USED/未恢复不承诺当天可再领，留仓须 ACTIVE+最早再领日', () => {
  const { formatLoadReturnOutcome } = loadHelpers()
  const revokedNormal = { status: 'LOAD_RETURNED', reasonCode: 'LOAD_RETURN', authorizationStatus: 'REVOKED', authorizationRestored: false }
  assert.match(formatLoadReturnOutcome(revokedNormal), /授权已撤销/)
  assert.ok(!formatLoadReturnOutcome(revokedNormal).includes('当天可再领'))
  const revokedDefer = { status: 'LOAD_RETURNED', reasonCode: 'DEFER_NEXT_DAY', authorizationStatus: 'REVOKED' }
  assert.match(formatLoadReturnOutcome(revokedDefer), /授权已撤销/)
  assert.ok(!formatLoadReturnOutcome(revokedDefer).includes('明日再派'))
  // 普通回库：ACTIVE 且确认恢复本人资格才承诺当天可再领。
  const activeNormal = { status: 'LOAD_RETURNED', reasonCode: 'LOAD_RETURN', authorizationStatus: 'ACTIVE', authorizationRestored: true }
  assert.match(formatLoadReturnOutcome(activeNormal), /当天可再领/)
  // 普通回库 USED 且未恢复（非排班日/请假）：不得承诺当天可再领。
  const usedNormal = { status: 'LOAD_RETURNED', reasonCode: 'LOAD_RETURN', authorizationStatus: 'USED', authorizationRestored: false }
  assert.match(formatLoadReturnOutcome(usedNormal), /待网点处理/)
  assert.ok(!formatLoadReturnOutcome(usedNormal).includes('当天可再领'))
  // 留仓 authorizationRestored 恒 false，须 ACTIVE+最早再领日才承诺明日再派。
  const activeDefer = { status: 'LOAD_RETURNED', reasonCode: 'DEFER_NEXT_DAY', authorizationStatus: 'ACTIVE', authorizationRestored: false, earliestPickupDate: '2026-12-02' }
  assert.match(formatLoadReturnOutcome(activeDefer), /明日再派/)
  assert.match(formatLoadReturnOutcome(activeDefer), /2026-12-02/)
  // 留仓缺有效授权或缺最早再领日：只显示已交回待网点处理。
  const usedDefer = { status: 'LOAD_RETURNED', reasonCode: 'DEFER_NEXT_DAY', authorizationStatus: 'USED', authorizationRestored: false }
  assert.match(formatLoadReturnOutcome(usedDefer), /待网点处理/)
  assert.ok(!formatLoadReturnOutcome(usedDefer).includes('明日再派'))
  const activeDeferNoDate = { status: 'LOAD_RETURNED', reasonCode: 'DEFER_NEXT_DAY', authorizationStatus: 'ACTIVE', authorizationRestored: false }
  assert.ok(!formatLoadReturnOutcome(activeDeferNoDate).includes('明日再派'))
  // R7-1：重复回执 restored 恒 false，ACTIVE 可能已改派他人，缺本人资格依据一律中性，不承诺再领。
  const dupNormal = { status: 'ALREADY_LOAD_RETURNED', reasonCode: 'LOAD_RETURN', authorizationStatus: 'USED', authorizationRestored: false }
  assert.match(formatLoadReturnOutcome(dupNormal), /已回库/)
  assert.ok(!formatLoadReturnOutcome(dupNormal).includes('当天可再领'))
  // 改派后的重复扫码：授权 ACTIVE 但已属他人（restored=false），不得承诺本人当天可再领。
  const reassignedDupNormal = { status: 'ALREADY_LOAD_RETURNED', reasonCode: 'LOAD_RETURN', authorizationStatus: 'ACTIVE', authorizationRestored: false }
  assert.match(formatLoadReturnOutcome(reassignedDupNormal), /已回库/)
  assert.ok(!formatLoadReturnOutcome(reassignedDupNormal).includes('当天可再领'))
  // 改派后的首次回库同样 restored=false，不承诺当天可再领。
  const reassignedNormal = { status: 'LOAD_RETURNED', reasonCode: 'LOAD_RETURN', authorizationStatus: 'ACTIVE', authorizationRestored: false }
  assert.match(formatLoadReturnOutcome(reassignedNormal), /待网点处理/)
  assert.ok(!formatLoadReturnOutcome(reassignedNormal).includes('当天可再领'))
  // 重复留仓即使 ACTIVE+最早再领日，也无法确认本人资格，中性提示不承诺明日再派。
  const dupDefer = { status: 'ALREADY_LOAD_RETURNED', reasonCode: 'DEFER_NEXT_DAY', authorizationStatus: 'ACTIVE', authorizationRestored: false, earliestPickupDate: '2026-12-02' }
  assert.match(formatLoadReturnOutcome(dupDefer), /待网点处理/)
  assert.ok(!formatLoadReturnOutcome(dupDefer).includes('明日再派'))
})

test('批量留仓绿色徽标随资格区分，撤销/未恢复不再写明日再派', () => {
  const panel = loadPanel({ async requestJson() { return { trip: null } }, async postJson() { return {} } })
  assert.equal(panel.deferBadgeLabel({ status: 'succeeded', message: '已交回，明日再派 · 最早 2026-12-02 可领' }), '已交回明日再派')
  assert.equal(panel.deferBadgeLabel({ status: 'succeeded', message: '已回交网点 · 授权已撤销，需网点处理后才能再领' }), '已交回网点')
  assert.equal(panel.deferBadgeLabel({ status: 'succeeded', message: '已交回网点 · 待网点处理' }), '已交回网点')
  assert.equal(panel.deferBadgeLabel({ status: 'succeeded', message: '装车回库成功 · 当天可再领' }), '已回库可再领')
  assert.equal(panel.deferBadgeLabel({ status: 'unconfirmed', message: 'x' }), '结果待确认')
  assert.equal(panel.deferBadgeLabel({ status: 'failed', message: 'x' }), '失败')
})

test('R7-1 改派后重复扫码回库：ACTIVE 但非本人，扫码历史不承诺当天可再领', async () => {
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      return { trip: tripState }
    },
    async postJson(path) {
      if (path.endsWith('/load-returns')) {
        return { status: 'ALREADY_LOAD_RETURNED', reasonCode: 'LOAD_RETURN', authorizationStatus: 'ACTIVE', authorizationRestored: false, tripId: '95', parcelId: '101', waybillNo: '000726070001', tripParcelId: '201', receivedEventId: '301', operationKey: 'k', closedEventId: '401', returnedAt: '2026-12-01T10:00:00+08:00' }
      }
      throw new Error('unexpected ' + path)
    },
  })
  await panel.loadAll(1)
  panel.scanInput.value = { focus() {} }
  panel.startLoadReturnScanning()
  await vue.nextTick()
  panel.waybillInput.value = '000726070001'
  panel.queueScan()
  await flushAsync()
  assert.equal(panel.scanHistory.value.length, 1)
  assert.match(panel.scanHistory.value[0].message, /已回库/)
  assert.ok(!panel.scanHistory.value[0].message.includes('当天可再领'), '改派后 ACTIVE 不得承诺本人当天可再领')
})

test('R7-2 存在锁定项时连续两次全选：先选未锁定再取消，计数不含锁定项', async () => {
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301'), deferItem('102', '000726070002', '202', '302'), deferItem('103', '000726070003', '203', '303')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      return { trip: tripState }
    },
    async postJson() { throw new Error('The operation was aborted due to timeout') },
  })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  // 仅选 A 后确认留仓超时 → A 锁定并退出勾选。
  panel.toggleBatchItem(tripState.items[0])
  await panel.confirmBatchDefer()
  await flushAsync()
  assert.ok(panel.isDeferPending(tripState.items[0]))
  assert.equal(panel.selectableItems.value.length, 2, '可选列表排除锁定项 A')
  // 第一次全选：只选 B、C，且达到「已全选」状态。
  panel.toggleSelectAllVisible()
  assert.equal(panel.selectedBatchIds.value.size, 2)
  assert.ok(!panel.selectedBatchIds.value.has('101'))
  assert.ok(panel.allVisibleSelected.value, '未锁定项全选后应为已全选状态')
  // 第二次全选：取消全部，回到空选。
  panel.toggleSelectAllVisible()
  assert.equal(panel.selectedBatchIds.value.size, 0)
  assert.ok(!panel.allVisibleSelected.value)
})

test('R7-2 全部锁定时全选禁用且不选中任何项', async () => {
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      return { trip: tripState }
    },
    async postJson() { throw new Error('The operation was aborted due to timeout') },
  })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  panel.toggleBatchItem(tripState.items[0])
  await panel.confirmBatchDefer()
  await flushAsync()
  assert.ok(panel.isDeferPending(tripState.items[0]))
  assert.equal(panel.selectableItems.value.length, 0, '唯一项锁定后无可选项')
  assert.ok(!panel.allVisibleSelected.value, '无可选项时不应处于已全选状态')
  panel.toggleSelectAllVisible()
  assert.equal(panel.selectedBatchIds.value.size, 0, '全部锁定时全选不选中任何项')
})

test('留仓超时项退出勾选并锁定，再勾他票确认只发新票，原票仍可原键查证', async () => {
  const posts = []
  let receipt = null
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301'), deferItem('102', '000726070002', '202', '302')])
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (path.startsWith('/operations/COURIER_LOAD_RETURN/')) {
        assert.ok(receipt, '查证应返回已提交回执')
        return receipt
      }
      return { trip: tripState }
    },
    async postJson(path, body, opts) {
      posts.push({ waybillNo: body.waybillNo, key: opts && opts.operationKey })
      if (body.waybillNo === '000726070001') throw new Error('The operation was aborted due to timeout')
      return deferOk(body.waybillNo)
    },
  })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  const [itemA, itemB] = tripState.items
  panel.toggleBatchItem(itemA)
  assert.ok(panel.selectedBatchIds.value.has('101'))
  await panel.confirmBatchDefer()
  await flushAsync()
  const entryA = panel.batchDeferResults.value.find(e => e.parcelId === '101')
  assert.equal(entryA.status, 'unconfirmed')
  assert.ok(!panel.selectedBatchIds.value.has('101'), '待确认项应退出普通勾选')
  assert.ok(panel.isDeferPending(itemA), '待确认项应锁定')
  panel.toggleBatchItem(itemA)
  assert.ok(!panel.selectedBatchIds.value.has('101'), '锁定项不能重新勾选')
  panel.toggleBatchItem(itemB)
  assert.ok(panel.selectedBatchIds.value.has('102'))
  await panel.confirmBatchDefer()
  await flushAsync()
  assert.equal(posts.filter(p => p.waybillNo === '000726070001').length, 1, 'A 只发一次，不被新键重发')
  assert.equal(posts.filter(p => p.waybillNo === '000726070002').length, 1, 'B 只发一次')
  receipt = { status: 200, result: deferOk('000726070001') }
  await panel.verifyBatchDeferEntry(entryA)
  await flushAsync()
  assert.equal(entryA.status, 'succeeded', '原票仍能查证')
  assert.equal(entryA.key, posts[0].key, '查证复用原操作键')
  assert.ok(!panel.isDeferPending(itemA), '查证成功后解锁')
  assert.match(panel.batchStatus.value, /成功 2 件/, '查证后汇总及时更新（A 查证成功 + B 成功）')
  assert.ok(!panel.batchStatus.value.includes('待确认'), '查证后不再有待确认项')
})

test('全选跳过留仓待确认项，同键重试复用原键不产生新请求键', async () => {
  const posts = []
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301'), deferItem('102', '000726070002', '202', '302')])
  let firstA = true
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      return { trip: tripState }
    },
    async postJson(path, body, opts) {
      posts.push({ waybillNo: body.waybillNo, key: opts && opts.operationKey })
      if (body.waybillNo === '000726070001' && firstA) { firstA = false; throw new Error('The operation was aborted due to timeout') }
      return deferOk(body.waybillNo)
    },
  })
  await panel.loadAll(1)
  panel.toggleBatchMode()
  const [itemA] = tripState.items
  panel.toggleBatchItem(itemA)
  await panel.confirmBatchDefer()
  await flushAsync()
  const entryA = panel.batchDeferResults.value.find(e => e.parcelId === '101')
  assert.equal(entryA.status, 'unconfirmed')
  panel.toggleSelectAllVisible()
  assert.ok(!panel.selectedBatchIds.value.has('101'), '全选应跳过待确认项')
  assert.ok(panel.selectedBatchIds.value.has('102'))
  const originalKey = entryA.key
  await panel.retryBatchDeferEntry(entryA)
  await flushAsync()
  assert.equal(entryA.status, 'succeeded')
  const aPosts = posts.filter(p => p.waybillNo === '000726070001')
  assert.equal(aPosts.length, 2, '重试是第二次请求')
  assert.ok(aPosts.every(p => p.key === originalKey), '同键重试复用原键，服务端幂等保证最多一条实际交接')
})

test('领件扫码队列卸载后停止：迟到响应不发下一票也不刷新新页面', async () => {
  const posts = []
  let refreshAfterUnmount = 0
  let unmounted = false
  let releaseA
  const aDone = new Promise(resolve => { releaseA = resolve })
  let unmountCb = null
  const pickupOk = wb => ({ status: 'PICKED_UP', waybillNo: wb, area: null, pickedUpAt: '2026-12-01T08:00:00+08:00' })
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (unmounted) refreshAfterUnmount += 1
      return { trip: null }
    },
    async postJson(path, body) {
      posts.push(body.waybillNo)
      if (body.waybillNo === 'WB-A') { await aDone; return pickupOk('WB-A') }
      return pickupOk(body.waybillNo)
    },
  }, 'CourierWorkbenchPanel.vue', () => {}, cb => { unmountCb = cb })
  panel.scanMode.value = 'pickup'
  panel.waybillInput.value = 'WB-A'
  panel.queueScan()
  await flushAsync()
  panel.waybillInput.value = 'WB-B'
  panel.queueScan()
  await flushAsync()
  assert.deepEqual(posts, ['WB-A'], 'A 未返回前 B 排队不发送')
  unmounted = true
  unmountCb()
  releaseA()
  await flushAsync()
  assert.deepEqual(posts, ['WB-A'], '卸载后不发下一票 B')
  assert.equal(refreshAfterUnmount, 0, '迟到响应不刷新新页面')
})

test('回库扫码队列卸载后停止：迟到响应不发下一票也不刷新新页面', async () => {
  const posts = []
  let refreshAfterUnmount = 0
  let unmounted = false
  let releaseA
  const aDone = new Promise(resolve => { releaseA = resolve })
  let unmountCb = null
  const tripState = deferTrip([deferItem('101', '000726070001', '201', '301'), deferItem('102', '000726070002', '202', '302')])
  const returnOk = wb => ({ status: 'LOAD_RETURNED', waybillNo: wb, area: null, returnedAt: '2026-12-01T18:00:00+08:00', reasonCode: 'LOAD_RETURN', authorizationStatus: 'ACTIVE', authorizationRestored: true })
  const panel = loadPanel({
    async requestJson(path) {
      if (path.startsWith('/staff/me/pickup-items')) return { items: [], page: 1, pageSize: 100, total: 0 }
      if (unmounted) refreshAfterUnmount += 1
      return { trip: tripState }
    },
    async postJson(path, body) {
      posts.push(body.waybillNo)
      if (body.waybillNo === '000726070001') { await aDone; return returnOk('000726070001') }
      return returnOk(body.waybillNo)
    },
  }, 'CourierWorkbenchPanel.vue', () => {}, cb => { unmountCb = cb })
  await panel.loadAll(1)
  panel.scanMode.value = 'load_return'
  panel.waybillInput.value = '000726070001'
  panel.queueScan()
  await flushAsync()
  panel.waybillInput.value = '000726070002'
  panel.queueScan()
  await flushAsync()
  assert.deepEqual(posts, ['000726070001'], 'A 未返回前 B 排队不发送')
  unmounted = true
  unmountCb()
  releaseA()
  await flushAsync()
  assert.deepEqual(posts, ['000726070001'], '卸载后不发下一票 B')
  assert.equal(refreshAfterUnmount, 0, '迟到响应不刷新新页面')
})
