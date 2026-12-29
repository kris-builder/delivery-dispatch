import { ApiError, requestJson } from './api'
import { type FailureReason } from './courierDeliveryApi'

export interface Area {
  id: string
  name: string
}

export interface PickupItem {
  parcelId: string
  waybillNo: string
  authorizationVersion: string
  releaseId: string | null
  shiftId: string
  shiftCode: string
  area: Area
  deliveryMethod: string
  homeAddress: string | null
  validUntil: string
}

export interface DeferredItem {
  parcelId: string
  waybillNo: string
  area: Area | null
  homeAddress: string | null
  earliestPickupDate: string | null
}

export interface PickupItemPage {
  items: PickupItem[]
  page: number
  pageSize: number
  total: number
  deferredTotal?: number
  deferredItems?: DeferredItem[]
}

export interface TripParcelItem {
  tripId: string
  tripParcelId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  deliveryMethod: string | null
  homeAddress: string | null
  stage: string
  pickedUpAt: string
  receivedEventId: string
  attemptCount: number
  outcome: string | null
  signType: 'SELF' | 'FAMILY' | 'GUARD' | null
  recipientPhone?: string | null
}

export interface TripDetail {
  tripId: string | null
  originUnitId: string
  workerId: string
  shiftId: string | null
  shiftCode: string | null
  status: string | null
  openedAt: string | null
  version: string | null
  pickedUpCount: number
  items: TripParcelItem[]
  processedItems: TripParcelItem[]
}

export interface CurrentTripResponse {
  trip: TripDetail | null
}

export interface PickupResult {
  status: 'PICKED_UP' | 'ALREADY_PICKED_UP'
  tripCreated: boolean
  tripId: string
  originUnitId: string
  workerId: string
  shiftId: string
  tripParcelId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  deliveryMethod: string | null
  homeAddress: string | null
  pickedUpAt: string
  pickedUpBy: string
  receivedEventId: string
  authorizationVersion: string
  pickedUpCount: number
}

export interface PickupOperation {
  status: number
  result: PickupResult
}

export interface LoadReturnResult {
  status: 'LOAD_RETURNED' | 'ALREADY_LOAD_RETURNED'
  tripId: string
  originUnitId: string
  workerId: string
  shiftId: string
  tripParcelId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  parcelStage: string
  holderKind: string
  holderUnitId: string | null
  parcelVersion: string
  authorizationStatus: string | null
  authorizationVersion: string | null
  authorizationRestored: boolean
  returnedAt: string
  returnedBy: string
  receivedEventId: string
  closedEventId: string
  pickedUpCount: number
  reasonCode?: 'LOAD_RETURN' | 'DEFER_NEXT_DAY' | string
  earliestPickupDate?: string | null
}

export interface PendingDeferConfirmation {
  tripId: string
  parcelId: string
  waybillNo: string
  tripParcelId?: string | null
  receivedEventId?: string | null
  key: string
  note: string
  verifying: boolean
}

export interface BatchDeferResultEntry {
  tripId: string
  parcelId: string
  waybillNo: string
  tripParcelId: string
  receivedEventId: string
  key: string
  status: 'succeeded' | 'failed' | 'unconfirmed'
  message: string
  verifying?: boolean
}

export interface LoadReturnOperation {
  status: number
  result: LoadReturnResult
}

export type ScanMode = 'idle' | 'pickup' | 'load_return'

export interface QueuedScan {
  mode: 'pickup' | 'load_return'
  tripId: string | null
  waybillNo: string
  tripParcelId?: string | null
  receivedEventId?: string | null
  expectedAuthorizationVersion: string | null
  key: string
}

export interface PendingConfirmation {
  scan: QueuedScan
  note: string
  verifying: boolean
}

export interface ScanHistoryEntry {
  key: string
  mode: 'pickup' | 'load_return'
  waybillNo: string
  message: string
  areaName: string | null
  pickedUpAt: string | null
  errorCode?: string | null
}

export interface InterceptTask {
  exceptionId: string
  waybillNo: string
  kind: 'INTERCEPT_REFUND' | 'REROUTE_REQUEST'
}

export type DeliverySubmission = {
  parcelId: string
  waybillNo: string
  reason: FailureReason | null
  key: string
  signType: 'SELF' | 'FAMILY' | 'GUARD'
  proofUrl?: string | null
}

export const INTERCEPT_ERROR_CODES = new Set(['PARCEL_INTERCEPTED', 'INTERCEPT_ACTIVE'])
export const INTERCEPT_TASKS_PATH = '/staff/me/intercept-tasks'

const SIGN_WARN_MS = 6 * 3600 * 1000
const SIGN_RED_MS = 24 * 3600 * 1000

export function isRetryableTransportFailure(reason: unknown): boolean {
  return !(reason instanceof ApiError) || reason.status >= 500 || reason.code === 'CSRF_INVALID'
}

export function isNonRetryableApiError(reason: unknown): reason is ApiError {
  return reason instanceof ApiError && reason.status < 500 && reason.code !== 'CSRF_INVALID'
}

export function retryableFailureNote(reason: unknown): string {
  return reason instanceof ApiError ? reason.message : '请求超时或网络中断，结果待确认。'
}

export type VerifyReceiptOutcome<T> =
  | { kind: 'committed'; operation: T }
  | { kind: 'unauthorized' }
  | { kind: 'unverified'; note: string }

export async function verifyOperationReceipt<T>(
  command: 'COURIER_PICKUP' | 'COURIER_LOAD_RETURN',
  key: string,
  notFoundNote: string,
  networkNote: string,
  signal?: AbortSignal,
): Promise<VerifyReceiptOutcome<T>> {
  // 网络抖动时自动重试查证（同一操作键幂等），避免让配送员手工反复点「查证」。
  for (let attempt = 0; ; attempt += 1) {
    if (signal?.aborted) return { kind: 'unverified', note: networkNote }
    try {
      const operation = await requestJson<T>(
        `/operations/${command}/${encodeURIComponent(key)}`,
        { signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(8000)]) : AbortSignal.timeout(8000) },
      )
      return { kind: 'committed', operation }
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) {
        return { kind: 'unauthorized' }
      }
      if (reason instanceof ApiError && reason.status === 404) {
        return { kind: 'unverified', note: notFoundNote }
      }
      if (reason instanceof ApiError) {
        return { kind: 'unverified', note: reason.message }
      }
      if (signal?.aborted) return { kind: 'unverified', note: networkNote }
      if (attempt < 2) {
        await new Promise(resolve => setTimeout(resolve, 700 * (attempt + 1)))
        continue
      }
      return { kind: 'unverified', note: networkNote }
    }
  }
}

export function formatPickupOutcome(result: PickupResult, verified = false): string {
  const prefix = verified ? '已确认 · ' : ''
  if (result.status === 'ALREADY_PICKED_UP') {
    return `${prefix}已在派送清单（重复扫码未重复计件）`
  }
  return `${prefix}领件成功`
}

export function formatLoadReturnOutcome(result: LoadReturnResult, verified = false): string {
  const prefix = verified ? '已确认 · ' : ''
  // 授权已撤销（如拦截/退款）时不能再承诺复领或明日再派，统一交由网点处理。
  if (result.authorizationStatus === 'REVOKED') {
    return `${prefix}已回交网点 · 授权已撤销，需网点处理后才能再领`
  }
  const duplicate = result.status === 'ALREADY_LOAD_RETURNED'
  if (result.reasonCode === 'DEFER_NEXT_DAY') {
    // 留仓的 authorizationRestored 恒为 false，须以有效授权（ACTIVE）且给出最早再领日为准；
    // 重复回执无法确认本人资格（ACTIVE 可能已改派他人），一律中性提示，不承诺明日再派。
    if (!duplicate && result.authorizationStatus === 'ACTIVE' && result.earliestPickupDate) {
      return `${prefix}已交回，明日再派 · 最早 ${result.earliestPickupDate} 可领`
    }
    return `${prefix}已交回网点 · 待网点处理${duplicate ? '（重复提交未重复扣减）' : ''}`
  }
  if (duplicate) {
    // 重复回库 restored 恒 false，ACTIVE 可能已改派他人，缺本人资格依据时不承诺当天可再领。
    return `${prefix}已回库（未出库 · 重复复扫未重复扣减）`
  }
  // 普通回库仅在确认恢复本人资格（authorizationRestored）时承诺当天可再领，USED/未恢复一律待网点处理。
  if (result.authorizationRestored === true) {
    return `${prefix}装车回库成功 · 当天可再领`
  }
  return `${prefix}已交回网点 · 待网点处理`
}

export function beijingDateKey(isoOrMs: string | number): string {
  const ms = typeof isoOrMs === 'number' ? isoOrMs : Date.parse(isoOrMs)
  if (!Number.isFinite(ms)) return ''
  return new Date(ms + 8 * 3600 * 1000).toISOString().slice(0, 10)
}

export function overnightLabel(pickedUpAt: string, nowMs: number): string | null {
  const pickupDay = beijingDateKey(pickedUpAt)
  const today = beijingDateKey(nowMs)
  if (!pickupDay || !today || pickupDay >= today) return null
  const yesterday = beijingDateKey(nowMs - 24 * 3600 * 1000)
  return pickupDay === yesterday ? '昨日未处理' : `原领件 ${pickupDay}`
}

export function computeSignAge(pickedUpAt: string, nowMs: number): { label: string; tone: 'orange' | 'red' } | null {
  const elapsed = nowMs - Date.parse(pickedUpAt)
  if (!Number.isFinite(elapsed) || elapsed < SIGN_WARN_MS) return null
  if (elapsed >= SIGN_RED_MS) return { label: `超24h未签 · 已派 ${Math.floor(elapsed / 3600000)}h`, tone: 'red' }
  if (elapsed >= 18 * 3600 * 1000) {
    return { label: `距24h红线剩 ${Math.ceil((SIGN_RED_MS - elapsed) / 3600000)}h`, tone: 'red' }
  }
  return { label: `已派 ${Math.floor(elapsed / 3600000)}h 未签`, tone: 'orange' }
}

export function groupPendingByArea(items: PickupItem[]): { area: Area; items: PickupItem[] }[] {
  const groups = new Map<string, { area: Area; items: PickupItem[] }>()
  for (const item of items) {
    const existing = groups.get(item.area.id)
    if (existing) existing.items.push(item)
    else groups.set(item.area.id, { area: item.area, items: [item] })
  }
  return Array.from(groups.values())
}

export function buildTripGroups(trip: TripDetail | null) {
  return [
    { key: 'OUT_FOR_DELIVERY', label: '派送中', items: (trip?.items ?? []).filter(item => item.stage === 'OUT_FOR_DELIVERY') },
    { key: 'PENDING_STATION_RETURN', label: '待返站', items: (trip?.items ?? []).filter(item => item.stage === 'PENDING_STATION_RETURN') },
    { key: 'PROCESSED', label: '今日已处理', items: trip?.processedItems ?? [] },
  ]
}

export function filterVisibleTripGroups(groups: ReturnType<typeof buildTripGroups>, rawKeyword: string) {
  const keyword = rawKeyword.trim().toLowerCase()
  return groups.map(group => {
    if (group.key !== 'OUT_FOR_DELIVERY') return group
    const sorted = [...group.items].sort((a, b) => Date.parse(a.pickedUpAt) - Date.parse(b.pickedUpAt))
    if (!keyword) return { ...group, items: sorted }
    return {
      ...group,
      items: sorted.filter(item =>
        item.waybillNo.toLowerCase().includes(keyword)
        || (item.homeAddress ?? '').toLowerCase().includes(keyword)
        || (item.area?.name ?? '').toLowerCase().includes(keyword)),
    }
  })
}
