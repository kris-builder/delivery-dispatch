import { ref } from 'vue'
import { ApiError, postJson } from './api'

export const batchesPath = '/staff/transfer-batches'
export const driverBatchesPath = '/staff/transfer-driver/batches'
export const stationsPath = '/staff/pickup-stations'

export interface Page<T> { items: T[]; total: number; page: number; pageSize: number }
export interface Batch {
  id: string
  batchNo: string
  targetName: string
  status: 'PUBLISHED' | 'RECEIVED' | 'CLOSED'
  version: string
}
export interface Item {
  id: string
  waybillNo: string
  status: 'PENDING_SEND' | 'SENT' | 'RECEIVED' | 'REJECTED' | 'RETURNED'
  sentEventId: string | null
  approvalId: string | null
  priorEvidence: string | null
}
export interface Difference {
  id: string
  waybillNo: string | null
  observedWaybillNo: string | null
  type: 'DAMAGED' | 'MISSING' | 'WRONG'
  returnStatus: 'MISSING' | 'RETURNED' | 'CARRIED' | 'PENDING_CARRY'
  evidence: string | null
}
export interface Handover { batch: Batch; items: Item[]; differences: Difference[] }
export interface Candidate { parcelId: string; waybillNo: string; expectedParcelVersion: string }

// Each workbench owns its pending keys. An identical retry after a lost response
// or server failure reuses the original key, including when a read is refreshed.
export function useStationActions(sessionExpired: () => void) {
  const busy = ref(false)
  const error = ref('')
  const status = ref('')
  const pending = new Map<string, string>()

  async function write<T>(path: string, body: unknown) {
    const signature = JSON.stringify([path, body])
    const key = pending.get(signature) ?? crypto.randomUUID()
    pending.set(signature, key)
    try {
      const result = await postJson<T>(path, body, { operationKey: key })
      pending.delete(signature)
      return result
    } catch (reason) {
      if (reason instanceof ApiError && reason.status < 500) pending.delete(signature)
      throw reason
    }
  }

  async function run(action: () => Promise<void>) {
    if (busy.value) return
    busy.value = true
    error.value = ''
    status.value = ''
    try {
      await action()
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) sessionExpired()
      else error.value = reason instanceof ApiError
        ? [reason.message, reason.requestId && `请求号 ${reason.requestId}`].filter(Boolean).join(' · ')
        : '连接失败，请重试当前操作。'
    } finally {
      busy.value = false
    }
  }

  return { busy, error, status, write, run }
}
