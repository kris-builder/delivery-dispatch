import { ApiError, postJson, requestJson } from './api'
import { parseSseChunk } from './supportStream'

/** Stage 8 收件人 AI 客服契约（与 RecipientAiSupportController / AiSupportGateway 对齐）。 */
export type SupportFacts = {
  parcelId: string
  waybillNo: string
  stage: string
  holderKind: string
  agreedMethod: string | null
  pickupStatus: string | null
  openExceptions: string[]
  latestEvent: { eventType: string; label: string; occurredAt: string } | null
  eta: { etaFrom: string; etaUntil: string; availabilityStatus: string } | null
  actualDelivery: { deliveredAt: string; kind: string; pickupPointName: string | null } | null
  businessContact: { contactName: string; businessPhone: string } | null
  statusSummary: string
}

export type ManualSupport = {
  contactName: string
  contactPhone: string
  verificationSummary: string
}

export type SupportReply = {
  answer: string
  degraded: boolean
  fallbackReason: string | null
  facts: SupportFacts
  manualSupport: ManualSupport | null
}

export type StreamMeta = { parcelId: string; traceId: string }

export interface StreamHandlers {
  onMeta?: (meta: StreamMeta) => void
  onDelta?: (text: string) => void
  onDone?: (reply: SupportReply) => void
}

/** 普通问答（非流式），复用 postJson 自动携带 CSRF。 */
export function askSupport(parcelId: string, question: string, signal?: AbortSignal) {
  return postJson<SupportReply>(
    `/me/parcels/${encodeURIComponent(parcelId)}/support-messages`,
    { question },
    { signal },
  )
}

async function problemFrom(response: Response): Promise<ApiError> {
  let detail = `接口返回 HTTP ${response.status}`
  let code: string | null = null
  try {
    const body = await response.json() as { detail?: string; code?: string }
    if (typeof body.detail === 'string') detail = body.detail
    if (typeof body.code === 'string') code = body.code
  } catch { /* 非 JSON 错误体 */ }
  return new ApiError(detail, response.status, response.headers.get('X-Request-Id'), code)
}

/** 流式问答：POST SSE（meta/delta/done）。手动携带 CSRF，保持同源 Cookie 会话。 */
export async function streamSupport(
  parcelId: string,
  question: string,
  handlers: StreamHandlers,
  signal?: AbortSignal,
): Promise<void> {
  const csrf = await requestJson<{ headerName: string; token: string }>('/auth/csrf', { signal })
  const response = await fetch(`/api/v1/me/parcels/${encodeURIComponent(parcelId)}/support-messages/stream`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: {
      'Content-Type': 'application/json',
      Accept: 'text/event-stream',
      [csrf.headerName]: csrf.token,
    },
    body: JSON.stringify({ question }),
    signal,
  })
  if (!response.ok || !response.body) throw await problemFrom(response)

  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    buffer += decoder.decode(value, { stream: true })
    const { events, rest } = parseSseChunk(buffer)
    buffer = rest
    for (const item of events) {
      if (item.event === 'meta') handlers.onMeta?.(JSON.parse(item.data) as StreamMeta)
      else if (item.event === 'delta') handlers.onDelta?.((JSON.parse(item.data) as { text: string }).text)
      else if (item.event === 'done') handlers.onDone?.(JSON.parse(item.data) as SupportReply)
    }
  }
  const tail = parseSseChunk(buffer + '\n\n')
  for (const item of tail.events) {
    if (item.event === 'done') handlers.onDone?.(JSON.parse(item.data) as SupportReply)
  }
}