/** 纯函数：SSE 分块解析与降级原因人话映射（无 DOM/网络依赖，便于单测）。 */

export interface SseEvent {
  event: string
  data: string
}

/** 从缓冲中切出完整 SSE 事件（以空行分隔），返回剩余未完成片段。 */
export function parseSseChunk(buffer: string): { events: SseEvent[]; rest: string } {
  const events: SseEvent[] = []
  let rest = buffer
  let sep: number
  while ((sep = rest.indexOf('\n\n')) >= 0) {
    const raw = rest.slice(0, sep)
    rest = rest.slice(sep + 2)
    let event = 'message'
    const dataLines: string[] = []
    for (const line of raw.split('\n')) {
      if (line.startsWith('event:')) event = line.slice(6).trim()
      else if (line.startsWith('data:')) dataLines.push(line.slice(5).trimStart())
    }
    if (dataLines.length) events.push({ event, data: dataLines.join('\n') })
  }
  return { events, rest }
}

const REASON_TEXT: Record<string, string> = {
  TIMEOUT: 'AI 响应超时，已切换人工核实口径',
  EXECUTOR_REJECTED: 'AI 服务繁忙，已切换人工核实口径',
  DOWNSTREAM_IO: 'AI 服务连接中断，已切换人工核实口径',
  DOWNSTREAM_5XX: 'AI 服务暂不可用，已切换人工核实口径',
  INVALID_REPLY: 'AI 回复未通过安全校验，已切换人工核实口径',
  AGENT_DEGRADED: 'AI 主动降级，已切换人工核实口径',
}

export function fallbackReasonText(reason: string | null | undefined): string {
  if (!reason) return 'AI 暂不可用，已切换人工核实口径'
  return REASON_TEXT[reason] ?? 'AI 暂不可用，已切换人工核实口径'
}

const HOLDER_TEXT: Record<string, string> = {
  NETWORK: '网点',
  WORKER: '配送员',
  COURIER: '配送员',
  PICKUP_POINT: '驿站',
  PICKUP_STATION: '驿站',
  TRANSFER_DRIVER: '转运司机',
}

export function holderText(kind: string | null | undefined): string {
  if (!kind) return '网点'
  return HOLDER_TEXT[kind] ?? kind
}