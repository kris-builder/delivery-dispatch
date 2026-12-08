import { putJson, requestJson } from './api'
import type { ActualDelivery, EtaEstimate } from './etaApi'

import type { ParcelRecipient, TimelineActor } from './parcelBoard'

export type TrackingEvent = TimelineActor & {
  eventType: string
  label: string
  occurredAt: string
  stationName?: string
  stationAddress?: string
}

export type RecipientParcel = ParcelRecipient & {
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

export type ContactPreference = 'CALL_BEFORE' | 'SMS_ONLY' | 'DO_NOT_CALL'

export type RecipientParcelDetail = ParcelRecipient & {
  homeOnly: boolean
  parcelId: string
  waybillNo: string
  agreedMethod: 'HOME' | 'PICKUP' | null
  timeline: TrackingEvent[]
  eta: EtaEstimate | null
  actualDelivery: ActualDelivery | null
  preferenceTimeWindow?: string | null
  preferenceLeaveAtDoor?: boolean
  preferenceContactMode?: ContactPreference | null
}

export type RecipientPickupCode = {
  parcelId: string
  waybillNo: string
  pickupCode: string
  stationName: string | null
  stationAddress: string | null
  readyAt: string
}

export type RecipientPreference = {
  parcelId: string
  homeOnly: boolean
  timeWindow: string | null
  leaveAtDoor: boolean
  contactPreference: ContactPreference | null
}

export function getRecipientPickupCode(parcelId: string, signal?: AbortSignal) {
  return requestJson<RecipientPickupCode>(`/me/parcels/${encodeURIComponent(parcelId)}/pickup-code`, { signal })
}

export function putRecipientPreference(preference: RecipientPreference) {
  return putJson<RecipientPreference>('/recipient/preferences', preference)
}

export function listRecipientParcels(page: number) {
  return requestJson<RecipientParcelPage>(`/me/parcels?page=${page}`)
}

export function getRecipientParcel(parcelId: string, signal?: AbortSignal) {
  return requestJson<RecipientParcelDetail>(`/me/parcels/${encodeURIComponent(parcelId)}`, { signal })
}
