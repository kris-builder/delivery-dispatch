import { ApiError, postJson } from './api'

export const failureReasons = [
  { code: 'RECIPIENT_UNREACHABLE', label: '到场后联系不上收件人' },
  { code: 'ACCESS_BLOCKED', label: '到场后门禁阻拦' },
] as const

export type FailureReason = typeof failureReasons[number]['code']
export type SignType = 'SELF' | 'FAMILY' | 'GUARD'

interface DeliveryResponse {
  waybillNo: string
}

export function recordDelivery(parcelId: string, reason: FailureReason | null, operationKey: string, signType: SignType = 'SELF') {
  const action = reason ? 'delivery-attempts' : 'delivery-results'
  return postJson<DeliveryResponse>(`/staff/parcels/${encodeURIComponent(parcelId)}/${action}`,
    reason ? { reasonCode: reason } : signType === 'SELF' ? undefined : { signType },
    { operationKey, signal: AbortSignal.timeout(8000) })
}

export function scanStationReturn(waybillNo: string, operationKey: string) {
  return postJson<DeliveryResponse>('/staff/station-returns', { waybillNo },
    { operationKey, signal: AbortSignal.timeout(8000) })
}

export function needsDeliveryRetry(error: unknown) {
  return !(error instanceof ApiError) || error.status >= 500 || error.code === 'CSRF_INVALID'
}
