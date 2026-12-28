import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import ts from 'typescript'
import { encodeCode128B } from '../src/barcode128.ts'

function transpileLocal(relPath, deps = {}) {
  const source = readFileSync(new URL(relPath, import.meta.url), 'utf8')
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  new Function('require', 'exports', outputText)(name => deps[name], exports)
  return exports
}

const api = transpileLocal('../src/api.ts')
const helpers = transpileLocal('../src/courierWorkbenchHelpers.ts', {
  './api': api,
  './courierDeliveryApi': {},
})

test('Code 128B 编码保留前导零并生成标准静区与总模块宽度', () => {
  const layout = encodeCode128B('000726080003')
  assert.equal(layout.text, '000726080003')
  // Quiet(10) + StartB(11) + 12*11 + Checksum(11) + Stop(13) + Quiet(10) = 187 modules
  assert.equal(layout.totalModules, 187)
  // StartB(3) + 12*3 + Checksum(3) + Stop(4) = 46 bars
  assert.equal(layout.bars.length, 46)
  assert.equal(layout.bars[0].x, 10)
  const last = layout.bars.at(-1)
  assert.equal(last.x + last.width, layout.totalModules - 10)
})

test('Code 128B 拒绝空白与非 ASCII 字符', () => {
  assert.throws(() => encodeCode128B('   '), /不能为空/)
  assert.throws(() => encodeCode128B('运单123'), /ASCII/)
})

test('CourierWorkbenchHelpers 正确区分可重试网络/5xx/CSRF 异常与业务 4xx', () => {
  assert.equal(helpers.isRetryableTransportFailure(new Error('network down')), true)
  assert.equal(helpers.isRetryableTransportFailure(new api.ApiError('busy', 503)), true)
  assert.equal(helpers.isRetryableTransportFailure(new api.ApiError('csrf', 403, null, 'CSRF_INVALID')), true)
  assert.equal(helpers.isRetryableTransportFailure(new api.ApiError('conflict', 409, null, 'PARCEL_STATE_CONFLICT')), false)
  assert.equal(helpers.isRetryableTransportFailure(new api.ApiError('forbidden', 403, null, 'PICKUP_NOT_AUTHORIZED')), false)
})

test('CourierWorkbenchHelpers 正确计算 6h/18h/24h 签收时效预警与分组排序', () => {
  const base = Date.parse('2026-12-24T00:00:00+08:00')
  assert.equal(helpers.computeSignAge('2026-12-24T00:00:00+08:00', base + 5 * 3600_000), null)
  assert.deepEqual(helpers.computeSignAge('2026-12-24T00:00:00+08:00', base + 7 * 3600_000), {
    label: '已派 7h 未签',
    tone: 'orange',
  })
  assert.deepEqual(helpers.computeSignAge('2026-12-24T00:00:00+08:00', base + 20 * 3600_000), {
    label: '距24h红线剩 4h',
    tone: 'red',
  })
  assert.deepEqual(helpers.computeSignAge('2026-12-24T00:00:00+08:00', base + 25 * 3600_000), {
    label: '超24h未签 · 已派 25h',
    tone: 'red',
  })

  const grouped = helpers.groupPendingByArea([
    {
      parcelId: '1', waybillNo: 'WB1', authorizationVersion: '0', releaseId: null,
      shiftId: '1', shiftCode: 'M', area: { id: 'a1', name: '东片区' },
      deliveryMethod: 'HOME', homeAddress: '兴业路 1 号', validUntil: '2026-12-24T12:00:00+08:00',
    },
    {
      parcelId: '2', waybillNo: 'WB2', authorizationVersion: '0', releaseId: null,
      shiftId: '1', shiftCode: 'M', area: { id: 'a1', name: '东片区' },
      deliveryMethod: 'HOME', homeAddress: '兴业路 2 号', validUntil: '2026-12-24T12:00:00+08:00',
    },
  ])
  assert.equal(grouped.length, 1)
  assert.equal(grouped[0].items.length, 2)

  const filtered = helpers.filterVisibleTripGroups([
    {
      key: 'OUT_FOR_DELIVERY',
      label: '派送中',
      items: [
        {
          tripId: '1', tripParcelId: '2', parcelId: '2', waybillNo: 'WB-LATE', area: { id: '1', name: '西片区' },
          deliveryMethod: 'HOME', homeAddress: '兴业路 9 号', stage: 'OUT_FOR_DELIVERY',
          pickedUpAt: '2026-12-24T09:00:00+08:00', receivedEventId: '2', attemptCount: 0, outcome: null, signType: null,
        },
        {
          tripId: '1', tripParcelId: '1', parcelId: '1', waybillNo: 'WB-EARLY', area: { id: '1', name: '东片区' },
          deliveryMethod: 'HOME', homeAddress: '兴业路 1 号', stage: 'OUT_FOR_DELIVERY',
          pickedUpAt: '2026-12-24T08:00:00+08:00', receivedEventId: '1', attemptCount: 0, outcome: null, signType: null,
        },
      ],
    },
  ], '东片区')
  assert.deepEqual(filtered[0].items.map(i => i.waybillNo), ['WB-EARLY'])
  assert.match(helpers.formatPickupOutcome({ status: 'PICKED_UP', tripCreated: true }, true), /已查证生效.*领件成功/)
  assert.match(helpers.formatLoadReturnOutcome({ status: 'ALREADY_LOAD_RETURNED' }), /已回库/)
  assert.equal(helpers.overnightLabel('2026-12-23T15:00:00+08:00', Date.parse('2026-12-24T09:00:00+08:00')), '昨日未处理')
  assert.equal(helpers.overnightLabel('2026-12-24T08:00:00+08:00', Date.parse('2026-12-24T09:00:00+08:00')), null)
})
