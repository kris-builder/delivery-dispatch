import { postJson, requestJson } from './api'

interface Page<T> {
  items: T[]
  page: number
  pageSize: number
  total: number
}

export interface ReconcileRunResult {
  businessDate: string
  detected: number
  compensated: number
  autoCompensate: boolean
}

export interface LedgerFilters {
  waybillNo?: string
  workerId?: string
  startDate?: string
  endDate?: string
}

interface LedgerEntry {
  id: string
  waybillNo: string
  accountId: string
  bizType: string
  amount: string
  currency: string
  businessDate: string
  refLedgerId: string | null
  sourceEventId: string | null
  remark: string | null
}

interface LedgerSummary {
  netAmount: string
  currency: string
  totals: { bizType: string; amount: string; entries: number }[]
}

interface ReconcileDiff {
  id: string
  waybillNo: string
  accountId: string
  businessDate: string
  diffType: string
  expectedAmount: string
  actualAmount: string
  currency: string
  status: string
  compensatedLedgerId: string | null
}

function query(path: string, parameters: Record<string, string | number | undefined>) {
  const query = new URLSearchParams()
  for (const [key, value] of Object.entries(parameters)) {
    if (value !== undefined && value !== '') query.set(key, String(value))
  }
  return query.size ? `/staff/settlement/${path}?${query}` : `/staff/settlement/${path}`
}

function ledgerParams({ waybillNo, workerId, startDate, endDate }: LedgerFilters) {
  return { waybillNo, workerId, startDate, endDate }
}

export function getLedger(filters: LedgerFilters, page: number, pageSize: number, signal: AbortSignal) {
  return requestJson<Page<LedgerEntry>>(query('ledger', { ...ledgerParams(filters), page, pageSize }), { signal })
}

export function getLedgerSummary(filters: LedgerFilters, signal: AbortSignal) {
  return requestJson<LedgerSummary>(query('summary', ledgerParams(filters)), { signal })
}

export function getReconcileDiffs(businessDate: string, page: number, pageSize: number, signal: AbortSignal) {
  return requestJson<Page<ReconcileDiff>>(query('reconcile/diffs', { businessDate, page, pageSize }), { signal })
}

export function runSettlementReconcile(input: { businessDate: string; autoCompensate: boolean; allowToday: boolean }) {
  return postJson<ReconcileRunResult>('/staff/settlement/reconcile/run', input)
}
