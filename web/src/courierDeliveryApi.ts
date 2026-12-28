import { ApiError, postJson, postMultipart } from './api'

export const failureReasons = [
  { code: 'RECIPIENT_UNREACHABLE', label: '到场后联系不上收件人' },
  { code: 'ACCESS_BLOCKED', label: '到场后门禁阻拦' },
  { code: 'RECIPIENT_REFUSED', label: '收件人拒收' },
  { code: 'WRONG_PHONE', label: '电话错误，无法联系' },
  { code: 'WRONG_ADDRESS', label: '地址错误，无法投递' },
  { code: 'RECIPIENT_REQUESTED_STATION', label: '收件人口头要求驿站自取' },
] as const

export type FailureReason = typeof failureReasons[number]['code']
export type SignType = 'SELF' | 'FAMILY' | 'GUARD'

interface DeliveryResponse {
  waybillNo: string
}

export interface UploadedProof {
  id: string
  parcelId: string
  objectKey: string
  contentType: string
  sizeBytes: number
  sha256: string
  uploadedAt: string
  expiresAt: string
}

export function uploadDeliveryProof(parcelId: string, file: File) {
  const form = new FormData()
  form.append('file', file)
  return postMultipart<UploadedProof>(
    `/staff/parcels/${encodeURIComponent(parcelId)}/proof`,
    form,
    { signal: AbortSignal.timeout(15_000) },
  )
}

export function recordDelivery(
  parcelId: string,
  reason: FailureReason | null,
  operationKey: string,
  signType: SignType = 'SELF',
  proofUrl?: string | null,
) {
  const action = reason ? 'delivery-attempts' : 'delivery-results'
  let payload: Record<string, string> | undefined
  if (reason) {
    payload = { reasonCode: reason }
  } else {
    const body: Record<string, string> = {}
    if (signType !== 'SELF') body.signType = signType
    if (proofUrl) body.proofUrl = proofUrl
    payload = Object.keys(body).length > 0 ? body : undefined
  }
  return postJson<DeliveryResponse>(`/staff/parcels/${encodeURIComponent(parcelId)}/${action}`,
    payload,
    { operationKey, signal: AbortSignal.timeout(8000) })
}

export function scanStationReturn(waybillNo: string, operationKey: string) {
  return postJson<DeliveryResponse>('/staff/station-returns', { waybillNo },
    { operationKey, signal: AbortSignal.timeout(8000) })
}

export function needsDeliveryRetry(error: unknown) {
  return !(error instanceof ApiError) || error.status >= 500 || error.code === 'CSRF_INVALID'
}
