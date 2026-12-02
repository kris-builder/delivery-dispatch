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
}

export type StaffEstimate = EtaEstimate & {
  parcelStage: string
  actualDelivery: ActualDelivery | null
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
