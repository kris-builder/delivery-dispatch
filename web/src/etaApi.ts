import { postJson } from './api'

export type EtaEstimate = {
  remainingStops: number | null
  calculatedAt: string | null
  routeVersion: string | null
  etaFrom: string | null
  etaUntil: string | null
  availabilityStatus: 'AVAILABLE' | 'UNAVAILABLE'
  fallbackLevel: 'NARROW' | 'WIDE' | 'UNAVAILABLE' | null
  basis?: {
    stopNo: number
    narrowSampleCount: number
    wideSampleCount: number
  }
}

export type ActualDelivery = {
  deliveredAt: string
  kind: string
  destination: string | null
  proofUrl?: string | null
}

export type StaffEstimate = EtaEstimate & {
  parcelStage: string
  actualDelivery: ActualDelivery | null
}

export function batchStaffEstimates(parcelIds: string[], signal?: AbortSignal) {
  return postJson<{ items: Record<string, StaffEstimate> }>('/staff/route-estimates:batch', { parcelIds }, { signal })
}

export function deliveryProofLink(proofUrl?: string | null) {
  const value = proofUrl?.trim()
  if (!value) return null
  // 故意匹配控制字符以拒绝注入型凭证键，非笔误。
  // eslint-disable-next-line no-control-regex
  if (/[\\\u0000-\u0020\u007f]/.test(value)) return null
  if (value.startsWith('/') && !value.startsWith('//')) return value
  if (!/^https?:\/\//i.test(value)) return null
  return URL.canParse(value) ? value : null
}

export function startEtaRefresh(refresh: () => void) {
  let lastInteraction = Date.now()
  const markInteraction = () => { lastInteraction = Date.now() }
  window.addEventListener('pointerdown', markInteraction)
  window.addEventListener('keydown', markInteraction)
  const timer = window.setInterval(() => {
    // Stop automatic requests in unattended views so they cannot keep a session alive indefinitely.
    if (document.visibilityState === 'visible' && Date.now() - lastInteraction < 60_000) refresh()
  }, 15_000)
  return () => {
    window.clearInterval(timer)
    window.removeEventListener('pointerdown', markInteraction)
    window.removeEventListener('keydown', markInteraction)
  }
}
