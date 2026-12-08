import { describe, expect, it } from 'vitest'
import { bucketOf, buildBuckets, eventTitle, filterRows, searchRows, sortRows, stageMeta } from '../../src/parcelBoard'

const row = (waybillNo: string, bucket: ReturnType<typeof bucketOf>, latestAt: string | null,
  address = '武汉市江汉区演示路 1 号') => ({
  parcelId: waybillNo, waybillNo, bucket, stageLabel: stageMeta(bucket).label, tone: stageMeta(bucket).tone,
  latestTitle: '', latestAt, areaName: '江汉片区', inboundLabel: '已入站', address, parcel: {} as never,
})

describe('parcelBoard 纯逻辑', () => {
  it('状态桶归并以最新事件为准，异常入站状态优先', () => {
    expect(bucketOf('RECEIVED', 'COURIER_PICKED_UP')).toBe('OUT_FOR_DELIVERY')
    expect(bucketOf('RECEIVED', 'DELIVERY_FAILED')).toBe('PENDING_STATION_RETURN')
    expect(bucketOf('RECEIVED', 'STATION_PICKUP_READY')).toBe('AWAITING_PICKUP')
    expect(bucketOf('RECEIVED', 'STATION_PICKED_UP')).toBe('DELIVERED')
    expect(bucketOf('QUARANTINED', 'COURIER_PICKED_UP')).toBe('EXCEPTION')
    expect(bucketOf('RETURNED_UPSTREAM', null)).toBe('EXCEPTION')
    expect(bucketOf('EXPECTED', null)).toBe('IN_STATION')
  })

  it('计数与过滤口径一致：all 为总数，其余按桶', () => {
    const rows = [row('a', 'IN_STATION', null), row('b', 'OUT_FOR_DELIVERY', '2026-12-08T10:00:00+08:00'),
      row('c', 'OUT_FOR_DELIVERY', '2026-12-08T11:00:00+08:00')]
    const counts = Object.fromEntries(buildBuckets(rows).map(bucket => [bucket.key, bucket.count]))
    expect(counts.all).toBe(3)
    expect(counts.OUT_FOR_DELIVERY).toBe(2)
    expect(filterRows(rows, 'OUT_FOR_DELIVERY')).toHaveLength(2)
    expect(filterRows(rows, 'all')).toHaveLength(3)
  })

  it('排序：无更新时间的票沉底，方向可翻转', () => {
    const rows = [row('old', 'DELIVERED', '2026-12-07T18:00:00+08:00'), row('none', 'IN_STATION', null),
      row('new', 'OUT_FOR_DELIVERY', '2026-12-08T10:00:00+08:00')]
    expect(sortRows(rows, 'desc').map(item => item.waybillNo)).toEqual(['new', 'old', 'none'])
    expect(sortRows(rows, 'asc').map(item => item.waybillNo)).toEqual(['old', 'new', 'none'])
  })

  it('搜索命中运单号或地址子串，大小写不敏感', () => {
    const rows = [row('SF1234', 'IN_STATION', null), row('JD9999', 'IN_STATION', null, '上海市浦东大道 2 号')]
    expect(searchRows(rows, 'sf12').map(item => item.waybillNo)).toEqual(['SF1234'])
    expect(searchRows(rows, '浦东').map(item => item.waybillNo)).toEqual(['JD9999'])
    expect(searchRows(rows, '  ')).toHaveLength(2)
  })

  it('节点标题人话化，未知类型回落占位文案', () => {
    expect(eventTitle('STATION_PICKUP_READY')).toBe('驿站已备好，待取件')
    expect(eventTitle('SOMETHING_NEW')).toBe('暂无可公开的进度')
    expect(eventTitle(null)).toBe('暂无可公开的进度')
  })
})