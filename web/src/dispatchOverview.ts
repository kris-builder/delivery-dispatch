import { requestJson } from './api'
import type { DisplayState, Holder, ParcelActivity } from './parcelBoard'

export interface DispatchOverview {
  pendingAreaCount: number
  unassignedCount: number
  onLeaveUncollectedCount: number
  workers: {
    workerId: string; name: string; areas: string | null; onLeave: boolean
    ready: number; carrying: number; blocked: number; signed: number
  }[]
  asOf: string
  businessDate: string
  current: { count: number; filter: { displayState: DisplayState } }[]
  today: { count: number; filter: { activity: ParcelActivity; businessDate: string } }[]
  workQueue: {
    waybillNo: string
    displayState: DisplayState
    queueKind: 'QUARANTINE' | 'DELIVERY_PROBLEM'
    holder: Holder | null
    lastEventType: string | null
    lastEventAt: string | null
  }[]
}

export function getDispatchOverview(signal?: AbortSignal) {
  return requestJson<DispatchOverview>('/staff/dashboard/overview', { signal })
}

export function activityLabel(activity: ParcelActivity) {
  return activity === 'RECEIVED' ? '有效入站' : '实际签收'
}

export function elapsedLabel(lastEventAt: string | null, asOf: string) {
  if (!lastEventAt) return '—'
  const minutes = Math.max(0, Math.floor((Date.parse(asOf) - Date.parse(lastEventAt)) / 60_000))
  if (minutes < 60) return `${minutes} 分钟`
  const hours = Math.floor(minutes / 60)
  return hours < 24 ? `${hours} 小时` : `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`
}
