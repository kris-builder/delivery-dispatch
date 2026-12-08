/** 运单对象工作台纯函数：状态桶归类、计数与过滤。数据源为真实 /staff/parcels 逐票查询。 */
export type BucketKey = 'all' | 'IN_STATION' | 'OUT_FOR_DELIVERY' | 'AWAITING_PICKUP' | 'PENDING_STATION_RETURN' | 'DELIVERED' | 'EXCEPTION'

export interface BoardRow {
  parcelId: string
  waybillNo: string
  bucket: Exclude<BucketKey, 'all'>
  stageLabel: string
  tone: string
  latestTitle: string
  latestAt: string | null
  areaName: string
  inboundLabel: string
  address: string
}

export const BUCKETS: { key: BucketKey; label: string }[] = [
  { key: 'all', label: '全部' },
  { key: 'IN_STATION', label: '待派送' },
  { key: 'OUT_FOR_DELIVERY', label: '派送中' },
  { key: 'AWAITING_PICKUP', label: '待取件' },
  { key: 'PENDING_STATION_RETURN', label: '待返站' },
  { key: 'DELIVERED', label: '已签收' },
  { key: 'EXCEPTION', label: '隔离与退回' },
]

/** 节点标题人话化（与收件人端同一套口径） */
export const EVENT_TITLES: Record<string, string> = {
  INBOUND_RECEIVED: '包裹到达派送网点',
  HOME_PICKUP_AUTHORIZED: '已授权配送员领件派送',
  COURIER_PICKED_UP: '快递员已取件，正在派送',
  DELIVERY_FAILED: '本次派送未成功',
  DELIVERED_TO_RECIPIENT: '收件人已签收',
  STATION_PICKUP_READY: '驿站已备好，待取件',
  STATION_PICKED_UP: '已在驿站领取',
  QUARANTINE_REGISTERED: '异常隔离登记',
  RETURNED_UPSTREAM: '已退回上游',
}

export function eventTitle(type: string | null | undefined): string {
  return (type && EVENT_TITLES[type]) || '暂无可公开的进度'
}

export function bucketOf(inboundStatus: string, lastEventType: string | null | undefined): Exclude<BucketKey, 'all'> {
  if (inboundStatus === 'QUARANTINED' || inboundStatus === 'RETURNED_UPSTREAM') return 'EXCEPTION'
  switch (lastEventType) {
    case 'COURIER_PICKED_UP':
      return 'OUT_FOR_DELIVERY'
    case 'DELIVERY_FAILED':
      return 'PENDING_STATION_RETURN'
    case 'DELIVERED_TO_RECIPIENT':
    case 'STATION_PICKED_UP':
      return 'DELIVERED'
    case 'STATION_PICKUP_READY':
      return 'AWAITING_PICKUP'
    default:
      return 'IN_STATION'
  }
}

export function stageMeta(bucket: Exclude<BucketKey, 'all'>): { label: string; tone: string } {
  switch (bucket) {
    case 'OUT_FOR_DELIVERY':
      return { label: '派送中', tone: 'orange' }
    case 'PENDING_STATION_RETURN':
      return { label: '待返站', tone: 'red' }
    case 'AWAITING_PICKUP':
      return { label: '待取件', tone: 'blue' }
    case 'DELIVERED':
      return { label: '已签收', tone: 'green' }
    case 'EXCEPTION':
      return { label: '隔离与退回', tone: 'red' }
    default:
      return { label: '待派送', tone: 'blue' }
  }
}

export function buildBuckets(rows: BoardRow[]): { key: BucketKey; label: string; count: number }[] {
  return BUCKETS.map(bucket => ({
    ...bucket,
    count: bucket.key === 'all' ? rows.length : rows.filter(row => row.bucket === bucket.key).length,
  }))
}

export function filterRows(rows: BoardRow[], key: BucketKey): BoardRow[] {
  return key === 'all' ? rows : rows.filter(row => row.bucket === key)
}

/** 工作台搜索：运单号子串或收件地址子串（对标 AfterShip 表头搜索框） */
export function searchRows(rows: BoardRow[], query: string): BoardRow[] {
  const needle = query.trim().toLowerCase()
  if (!needle) return rows
  return rows.filter(row =>
    row.waybillNo.toLowerCase().includes(needle) || row.address.toLowerCase().includes(needle))
}

/** 按更新时间排序；无更新时间的票沉底（对标 ShipStation 列排序） */
export function sortRows(rows: BoardRow[], dir: 'asc' | 'desc'): BoardRow[] {
  const factor = dir === 'asc' ? 1 : -1
  return [...rows].sort((a, b) => {
    if (!a.latestAt && !b.latestAt) return 0
    if (!a.latestAt) return 1
    if (!b.latestAt) return -1
    return (Date.parse(a.latestAt) - Date.parse(b.latestAt)) * factor
  })
}