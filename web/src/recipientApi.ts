import { requestJson } from './api'
import type { ActualDelivery, EtaEstimate } from './etaApi'

export type TrackingEvent = {
  eventType: string
  label: string
  occurredAt: string
  stationName?: string
  stationAddress?: string
}

export type RecipientParcel = {
  parcelId: string
  waybillNo: string
  latestEvent: TrackingEvent | null
}

export type RecipientParcelPage = {
  items: RecipientParcel[]
  page: number
  pageSize: number
  total: number
}

export type RecipientParcelDetail = {
  homeOnly: boolean
  parcelId: string
  waybillNo: string
  agreedMethod: 'HOME' | 'PICKUP' | null
  timeline: TrackingEvent[]
  eta: EtaEstimate | null
  actualDelivery: ActualDelivery | null
}

export function listRecipientParcels(page: number) {
  return requestJson<RecipientParcelPage>(`/me/parcels?page=${page}`)
}

export function getRecipientParcel(parcelId: string, signal?: AbortSignal) {
  return requestJson<RecipientParcelDetail>(`/me/parcels/${encodeURIComponent(parcelId)}`, { signal })
}
