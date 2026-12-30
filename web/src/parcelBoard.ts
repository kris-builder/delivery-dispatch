import { postJson, requestJson } from './api'
import type { PendingAreaReason } from './inboundAreaReasons'
import type { Page } from './stationApi'

export interface ParcelRecipient {
  recipientName?: string | null
  maskedPhone?: string | null
  address?: string | null
}

export interface TimelineActor {
  actorName?: string | null
  actorRole?: string | null
}

interface InboundBatch {
  id: string
  sourceBatchNo: string
}

export interface ParcelAssignee {
  workerId: string
  workerName: string | null
  onLeave?: boolean
}

export interface StaffParcel extends ParcelRecipient {
  parcelId: string
  waybillNo: string
  parcelVersion?: string | null
  assignee?: ParcelAssignee | null
  status: 'EXPECTED' | 'PENDING_AREA' | 'RECEIVED' | 'QUARANTINED' | 'RETURNED_UPSTREAM' | 'DAMAGED_CLOSED'
  displayState: DisplayState
  holder: Holder | null
  firstReceivedAt: string | null
  receivedBatch: InboundBatch | null
  area: { id: string; name: string } | null
  pendingAreaReason: PendingAreaReason | null
  expectedBatches: InboundBatch[]
  events: ({ type: string; occurredAt: string } & TimelineActor)[]
}

const ACTOR_ROLES: Record<string, string> = {
  NETWORK_OPERATOR: '操作员',
  NETWORK_DISPATCHER: '调度员',
  NETWORK_COURIER: '配送员',
  PICKUP_STATION_LEADER: '驿站站长',
  PICKUP_STATION_SORTER: '驿站分拣员',
}

export function actorLabel(actorName?: string | null, actorRole?: string | null) {
  const role = actorRole ? ACTOR_ROLES[actorRole] ?? actorRole : ''
  return [role, actorName].filter(Boolean).join(' ')
}

export type ParcelActivity = 'RECEIVED' | 'DELIVERED'
export type Workload = 'READY' | 'CARRYING' | 'BLOCKED' | 'SIGNED'
export type ParcelFilter = {
  displayState?: DisplayState | null
  q?: string | null
  status?: BucketKey
  batchId?: string
  workload?: Workload
  workerId?: string
  scopeLabel?: string
  onLeaveUncollected?: boolean
} & (
  { activity: ParcelActivity; businessDate: string } | { activity?: null; businessDate?: null }
)

export function listStaffParcels(
  { status = 'all', area = '', q = '', page = 1, pageSize = 20, displayState, activity, businessDate, assigneeWorkerId, onLeaveUncollected, batchId, workload, workerId }:
    Omit<ParcelFilter, 'q'> & {
      area?: string
      q?: string | null
      page?: number
      pageSize?: number
      assigneeWorkerId?: string | null
    } = {},
  signal?: AbortSignal,
) {
  const query = new URLSearchParams({ page: String(page), pageSize: String(pageSize) })
  if (batchId) query.set('batchId', batchId)
  if (workload && workerId) {
    query.set('workload', workload)
    query.set('workerId', workerId)
  }
  if (status !== 'all') query.set('status', status)
  if (displayState) query.set('displayState', displayState)
  if (activity && businessDate) {
    query.set('activity', activity)
    query.set('businessDate', businessDate)
  }
  if (area.trim()) query.set('area', area.trim())
  const trimmedQ = q?.trim()
  if (trimmedQ) query.set('q', trimmedQ)
  if (assigneeWorkerId?.trim()) query.set('assigneeWorkerId', assigneeWorkerId.trim())
  if (onLeaveUncollected) query.set('onLeaveUncollected', 'true')
  return requestJson<Page<StaffParcel>>(`/staff/parcels?${query}`, { signal })
}

export interface ReassignParcelItemInput {
  parcelId: string
  expectedParcelVersion?: string | null
}

export interface ReassignResult {
  unitId: string
  targetWorkerId: string
  targetWorkerName: string
  reason: string
  reassignedCount: number
  failedCount: number
  reassigned: { parcelId: string; waybillNo: string; previousWorkerId: string | null; newWorkerId: string; newWorkerName: string; parcelVersion: string; eventId: string }[]
  failed: { parcelId: string; waybillNo: string | null; code: string; message: string }[]
}

export function reassignHomeParcels(
  targetWorkerId: string,
  reason: string,
  items: ReassignParcelItemInput[],
  operationKey: string,
) {
  return postJson<ReassignResult>('/staff/parcels/reassignments', { targetWorkerId, reason, items }, { operationKey })
}

export function getStaffParcel(waybillNo: string, signal?: AbortSignal) {
  const query = new URLSearchParams({ waybillNo })
  return requestJson<StaffParcel>(`/staff/parcels?${query}`, { signal })
}
export type BucketKey = 'all' | 'PENDING_AREA' | 'UNASSIGNED' | 'IN_STATION' | 'OUT_FOR_DELIVERY' | 'AWAITING_PICKUP' | 'PENDING_STATION_RETURN' | 'DELIVERED' | 'EXCEPTION'

const STATES = {
  EXPECTED: { label: '待入站', tone: 'blue' },
  IN_STATION: { label: '在网点', tone: 'blue' },
  OUT_FOR_DELIVERY: { label: '派送中', tone: 'orange' },
  PENDING_STATION_RETURN: { label: '待返站', tone: 'red' },
  STATION_RETURNED: { label: '已收回', tone: 'blue' },
  IN_TRANSFER: { label: '转运中', tone: 'orange' },
  AT_PICKUP_STATION: { label: '驿站已接收', tone: 'blue' },
  AWAITING_PICKUP: { label: '驿站已备好', tone: 'blue' },
  QUARANTINED: { label: '隔离中', tone: 'red' },
  DELIVERED: { label: '已签收', tone: 'green' },
  RETURNED_UPSTREAM: { label: '已退回上游', tone: 'red' },
  DAMAGED_CLOSED: { label: '已报损结案', tone: 'red' },
  UNKNOWN: { label: '未知状态', tone: 'red' },
}
export type DisplayState = keyof typeof STATES
export const DISPLAY_STATES = Object.entries(STATES).map(([key, meta]) => ({
  key: key as DisplayState, label: meta.label,
}))

export function displayMeta(state: DisplayState | null | undefined) {
  return state && Object.hasOwn(STATES, state) ? STATES[state] : STATES.UNKNOWN
}

export interface Holder {
  kind: string
  name: string | null
}

export function holderLabel(holder: Holder | null) {
  switch (holder?.kind) {
    case 'NETWORK': return holder.name ?? '网点'
    case 'WORKER': return holder.name ?? '员工'
    case 'PICKUP_STATION': return holder.name ?? '驿站'
    case 'RECIPIENT': return '收件人'
    default: return '—'
  }
}

export interface BoardRow {
  parcelId: string
  waybillNo: string
  bucket: DisplayState
  stageLabel: string
  tone: string
  latestTitle: string
  latestAt: string | null
  areaName: string
  inboundLabel: string
  address: string
  parcel: StaffParcel
}

/** 节点标题人话化（与收件人端同一套口径） */
export const EVENT_TITLES: Record<string, string> = {
  INBOUND_RECEIVED: '包裹到达派送网点',
  MANUAL_AREA_ASSIGNED: '已人工补分',
  INBOUND_QUARANTINED: '破损实收隔离',
  HOME_PICKUP_AUTHORIZED: '已授权配送员领件派送',
  HOME_PICKUP_REASSIGNED: '调度已改派配送员',
  COURIER_PICKED_UP: '快递员已取件，正在派送',
  DELIVERY_FAILED: '本次派送未成功',
  DELIVERED_TO_RECIPIENT: '已签收',
  COURIER_LOAD_RETURNED: '配送员已回交网点',
  STATION_RETURN_RECEIVED: '网点已收回问题件',
  STATION_TRANSFER_SENT: '已发往驿站',
  STATION_TRANSFER_RECEIVED: '驿站已接收',
  TRANSFER_RETURN_RECEIVED: '网点已收回转运件',
  STATION_PICKUP_READY: '驿站已备好，待取件',
  STATION_PICKED_UP: '已在驿站领取',
  QUARANTINE_REGISTERED: '异常隔离登记',
  RETURNED_UPSTREAM: '已退回上游',
  INBOUND_RETURNED_UPSTREAM: '已退回上游',
  INBOUND_DAMAGE_CLOSED: '破损报损结案',
  INBOUND_VOIDED: '入站实收已作废',
}

export function eventTitle(type: string | null | undefined): string {
  if (!type) return '暂无履约事件'
  return Object.hasOwn(EVENT_TITLES, type) ? EVENT_TITLES[type] : type
}

/** 按当前页更新时间排序，无更新时间的票沉底。 */
export function sortRows(rows: BoardRow[], dir: 'asc' | 'desc'): BoardRow[] {
  const factor = dir === 'asc' ? 1 : -1
  return [...rows].sort((a, b) => {
    if (!a.latestAt && !b.latestAt) return 0
    if (!a.latestAt) return 1
    if (!b.latestAt) return -1
    return (Date.parse(a.latestAt) - Date.parse(b.latestAt)) * factor
  })
}
