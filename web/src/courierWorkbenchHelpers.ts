import { ApiError, requestJson } from './api'
import { type FailureReason } from './courierDeliveryApi'

export interface Area {
  id: string
  name: string
}

/** 待领件：片区自动分配后落在本人名下的在站件，不再携带授权/班次/日期锁。 */
export interface PickupItem {
  parcelId: string
  waybillNo: string
  area: Area
  deliveryMethod: string
  homeAddress: string | null
  parcelVersion: string
}

export interface PickupItemPage {
  items: PickupItem[]
  page: number
  pageSize: number
  total: number
}

/** 手持件（含受阻）与今日已处理件共用同一形状。outcome 仅已处理件有值。 */
export interface HeldParcelItem {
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
  /** 受阻件最近未解决问题原因；交回时带出，允许按事实纠正（任务书 2.2）。 */
  lastProblemReason?: string | null
}

export interface CurrentWorkDetail {
  originUnitId: string
  workerId: string
  pickedUpCount: number
  items: HeldParcelItem[]
  processedItems: HeldParcelItem[]
}

export interface CurrentWorkResponse {
  work: CurrentWorkDetail | null
}

export interface PickupResult {
  status: 'PICKED_UP' | 'ALREADY_PICKED_UP'
  originUnitId: string
  workerId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  deliveryMethod: string | null
  homeAddress: string | null
  pickedUpAt: string
  pickedUpBy: string
  receivedEventId: string
  pickedUpCount: number
}

export interface PickupOperation {
  status: number
  result: PickupResult
}

/** 回库结果：restorable 表示是否恢复本人当天再领资格；problem 原因交网点处理。 */
export interface LoadReturnResult {
  status: 'LOAD_RETURNED' | 'ALREADY_LOAD_RETURNED'
  originUnitId: string
  workerId: string
  parcelId: string
  waybillNo: string
  area: Area | null
  parcelStage: string
  holderKind: string
  holderUnitId: string | null
  parcelVersion: string
  returnedAt: string
  returnedBy: string
  receivedEventId: string
  closedEventId: string
  pickedUpCount: number
  reasonCode: string
  restorable: boolean
  assignedWorkerId: string | null
}

export interface LoadReturnOperation {
  status: number
  result: LoadReturnResult
}

export type ScanMode = 'idle' | 'pickup' | 'load_return'

export interface QueuedScan {
  mode: 'pickup' | 'load_return'
  waybillNo: string
  receivedEventId?: string | null
  reasonCode?: string | null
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
  receivedEventId: string
  parcelId: string
  waybillNo: string
  reason: FailureReason | null
  key: string
  signType: 'SELF' | 'FAMILY' | 'GUARD'
  proofUrl?: string | null
}

export const INTERCEPT_ERROR_CODES = new Set(['PARCEL_INTERCEPTED', 'INTERCEPT_ACTIVE'])
export const INTERCEPT_TASKS_PATH = '/staff/me/intercept-tasks'

/** 普通回库原因（恢复本人资格判定）；其余 6 个失败原因为问题回库，交网点两岗处理。 */
export const NORMAL_LOAD_RETURN_REASONS = new Set(['LOAD_RETURN', 'UNDELIVERED_TODAY', 'RECIPIENT_RESCHEDULE'])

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
  const duplicate = result.status === 'ALREADY_LOAD_RETURNED'
  if (duplicate) {
    // 重复回执无法确认本人资格（可能已改派他人），一律中性提示，不承诺当天可再领。
    return `${prefix}已回库（重复复扫未重复扣减）`
  }
  const problem = !NORMAL_LOAD_RETURN_REASONS.has(result.reasonCode)
  if (problem) {
    return `${prefix}已交回网点 · 问题件待网点处理`
  }
  // 普通回库仅在确认恢复本人资格（restorable）时承诺当天可再领，否则待网点处理。
  if (result.restorable === true) {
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

/** 受阻是手持的子集：仅看当前未结问题，历史尝试次数只用于展示。 */
export function isBlocked(item: HeldParcelItem): boolean {
  return item.stage === 'OUT_FOR_DELIVERY' && !!item.lastProblemReason
}

export function requiresReview(item: HeldParcelItem): boolean {
  return !!item.lastProblemReason && !['RECIPIENT_UNREACHABLE', 'ACCESS_BLOCKED'].includes(item.lastProblemReason)
}

export function buildWorkGroups(work: CurrentWorkDetail | null) {
  const held = work?.items ?? []
  return [
    { key: 'PENDING', label: '待配送', items: held.filter(item => item.stage === 'OUT_FOR_DELIVERY' && !isBlocked(item)) },
    { key: 'BLOCKED', label: '受阻', items: held.filter(isBlocked) },
    { key: 'PROCESSED', label: '今日已处理', items: work?.processedItems ?? [] },
  ]
}

export function filterVisibleWorkGroups(groups: ReturnType<typeof buildWorkGroups>, rawKeyword: string) {
  const keyword = rawKeyword.trim().toLowerCase()
  return groups.map(group => {
    if (group.key === 'PROCESSED') return group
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