export interface ApiConflict {
  parcelId: string
  waybillNo?: string
  reason: string
}

export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly requestId: string | null,
    readonly code: string | null = null,
    readonly conflicts: ApiConflict[] = [],
  ) {
    super(message)
    this.name = 'ApiError'
  }
}

export async function requestJson<T>(path: string, options: RequestInit = {}): Promise<T> {
  const headers = new Headers(options.headers)
  headers.set('Accept', 'application/json, application/problem+json')

  const response = await fetch(`/api/v1${path}`, {
    ...options,
    credentials: 'same-origin',
    headers,
  })
  if (response.status === 204) return undefined as T

  const isJson = (response.headers.get('Content-Type') ?? '').includes('json')
  const body = isJson ? await response.json() : undefined

  if (!response.ok || !isJson) {
    const detail = typeof body?.detail === 'string' ? body.detail : `接口返回 HTTP ${response.status}`
    const requestId = response.headers.get('X-Request-Id')
    const conflicts: ApiConflict[] = Array.isArray(body?.conflicts)
      ? body.conflicts.filter(
          (item: unknown): item is ApiConflict =>
            !!item
            && typeof item === 'object'
            && typeof (item as Record<string, unknown>).parcelId === 'string'
            && typeof (item as Record<string, unknown>).reason === 'string',
        )
      : []
    throw new ApiError(detail, response.status, requestId, typeof body?.code === 'string' ? body.code : null, conflicts)
  }

  return body as T
}

type WriteOptions = { operationKey?: string; signal?: AbortSignal }

export async function postJson<T>(
  path: string,
  data?: unknown,
  options: WriteOptions = {},
): Promise<T> {
  return writeJson<T>('POST', path, data, options)
}

export async function patchJson<T>(path: string, data: Record<string, string | boolean>): Promise<T> {
  return writeJson<T>('PATCH', path, data, {})
}

export async function putJson<T>(path: string, data: unknown): Promise<T> {
  return writeJson<T>('PUT', path, data, {})
}

async function writeJson<T>(method: 'POST' | 'PATCH' | 'PUT', path: string, data: unknown, options: WriteOptions): Promise<T> {
  const csrf = await requestJson<{ headerName: string; token: string }>('/auth/csrf', { signal: options.signal })
  const headers = new Headers({ [csrf.headerName]: csrf.token })
  // 写请求一律带 JSON Content-Type（含空 body）：无 Content-Type 的 POST 会被
  // Spring Security 的 MVC 匹配器落入 denyAll（403），见 seed 脚本同口径注释。
  headers.set('Content-Type', 'application/json')
  if (options.operationKey) headers.set('Idempotency-Key', options.operationKey)
  return requestJson<T>(path, {
    method,
    headers,
    body: data ? JSON.stringify(data) : undefined,
    signal: options.signal,
  })
}
