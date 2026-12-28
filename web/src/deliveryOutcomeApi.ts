import { postJson, requestJson } from './api'

export interface ActualDelivery {
  deliveredAt: string
  kind: string
  destination?: string | null
  proofUrl?: string | null
  proofRegistered?: boolean
  signType?: string | null
}

export interface StaffOutcome {
  parcelStage: string
  actualDelivery: ActualDelivery | null
}

export function batchStaffOutcomes(parcelIds: string[], signal?: AbortSignal) {
  return postJson<{ items: Record<string, StaffOutcome> }>('/staff/delivery-outcomes:batch', { parcelIds }, { signal })
}

export function staffOutcome(parcelId: string, signal?: AbortSignal) {
  return requestJson<StaffOutcome>(`/staff/parcels/${parcelId}/delivery-outcome`, { signal })
}

export function deliveryProofLink(parcelId: string) {
  return `/api/v1/staff/parcels/${parcelId}/proof`
}

/** 签收前轮询实际交付事实；签收后自动停止。组件卸载时必须调用返回的停止函数。 */
export function startOutcomeRefresh(
  load: (signal: AbortSignal) => Promise<unknown>,
  onUnavailable: () => void = () => {},
  intervalMs = 15_000,
) {
  let stopped = false
  let controller: AbortController | null = null
  let timer: ReturnType<typeof setTimeout> | null = null
  const run = async () => {
    if (stopped) return
    controller = new AbortController()
    try {
      await load(controller.signal)
    } catch {
      if (!stopped && !controller.signal.aborted) onUnavailable()
    } finally {
      controller = null
    }
    if (!stopped) timer = setTimeout(run, intervalMs)
  }
  void run()
  return () => {
    stopped = true
    controller?.abort()
    if (timer) clearTimeout(timer)
  }
}