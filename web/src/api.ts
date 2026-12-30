export interface ApiConflict {
  parcelId: string
  waybillNo?: string
  reason: string
}

export class ApiError extends Error {
  readonly status: number
  readonly requestId: string | null
  readonly code: string | null
  readonly conflicts: ApiConflict[]

  constructor(
    message: string,
    status: number,
    requestId: string | null,
    code: string | null = null,
    conflicts: ApiConflict[] = [],
  ) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.requestId = requestId
    this.code = code
    this.conflicts = conflicts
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

type WriteOptions = { operationKey?: string; signal?: AbortSignal; beforeSend?: () => Promise<void> }

export async function showcaseAvailable(): Promise<boolean> {
  try {
    return (await requestJson<{ enabled: boolean }>('/demo/availability', { cache: 'no-store' })).enabled === true
  } catch {
    return false
  }
}

export const sessionChangeKey = 'delivery-session-change'

type CsrfToken = { headerName: string; token: string }
let cachedCsrf: CsrfToken | null = null
let csrfInFlight: Promise<CsrfToken> | null = null
let csrfEpoch = 0

export function clearCsrfCache() {
  csrfEpoch += 1
  cachedCsrf = null
  csrfInFlight = null
}

if (typeof window !== 'undefined') {
  window.addEventListener('storage', (event) => {
    if (event.key === sessionChangeKey) clearCsrfCache()
  })
}

async function getCsrfToken(signal?: AbortSignal): Promise<CsrfToken> {
  signal?.throwIfAborted()
  if (cachedCsrf) return cachedCsrf
  if (!csrfInFlight) {
    const epoch = csrfEpoch
    const request = requestJson<CsrfToken>('/auth/csrf')
      .then((token) => {
        if (epoch === csrfEpoch) cachedCsrf = token
        return token
      })
      .finally(() => {
        if (csrfInFlight === request) csrfInFlight = null
      })
    csrfInFlight = request
  }
  const token = await csrfInFlight
  signal?.throwIfAborted()
  return token
}

const SESSION_MUTATION_PATHS = new Set([
  '/auth/logout',
  '/employee-auth/login',
  '/recipient-auth/login',
  '/employee-auth/password-changes',
])

export async function postJson<T>(
  path: string,
  data?: unknown,
  options: WriteOptions = {},
): Promise<T> {
  const result = await writeJson<T>('POST', path, data, options)
  if (SESSION_MUTATION_PATHS.has(path)) {
    clearCsrfCache()
    // 通知同源旧标签页关闭配送队列，不在共享存储中写入账号或令牌。
    try { localStorage.setItem(sessionChangeKey, crypto.randomUUID()) } catch {
      // 存储被禁用时，提交前仍会向服务端核对会话。
    }
  }
  return result
}

export async function patchJson<T>(path: string, data: Record<string, string | boolean>): Promise<T> {
  return writeJson<T>('PATCH', path, data, {})
}

export async function putJson<T>(path: string, data: unknown): Promise<T> {
  return writeJson<T>('PUT', path, data, {})
}

export async function deleteJson<T>(path: string): Promise<T> {
  return writeJson<T>('DELETE', path, undefined, {})
}

export async function postMultipart<T>(
  path: string,
  formData: FormData,
  options: { signal?: AbortSignal } = {},
): Promise<T> {
  const csrf = await getCsrfToken(options.signal)
  const headers = new Headers({ [csrf.headerName]: csrf.token })
  try {
    return await requestJson<T>(path, {
      method: 'POST',
      headers,
      body: formData,
      signal: options.signal,
    })
  } catch (reason) {
    if (reason instanceof ApiError && (reason.status === 401 || reason.code === 'CSRF_INVALID')) {
      clearCsrfCache()
    }
    throw reason
  }
}

async function writeJson<T>(method: 'POST' | 'PATCH' | 'PUT' | 'DELETE', path: string, data: unknown, options: WriteOptions): Promise<T> {
  const csrf = await getCsrfToken(options.signal)
  if (options.beforeSend) await options.beforeSend()
  const headers = new Headers({ [csrf.headerName]: csrf.token })
  // Always send JSON Content-Type (including empty bodies) so Spring Security MVC matchers do not reject with 403.
  headers.set('Content-Type', 'application/json')
  if (options.operationKey) headers.set('Idempotency-Key', options.operationKey)
  try {
    return await requestJson<T>(path, {
      method,
      headers,
      body: data ? JSON.stringify(data) : undefined,
      signal: options.signal,
    })
  } catch (reason) {
    if (reason instanceof ApiError && (reason.status === 401 || reason.code === 'CSRF_INVALID')) {
      clearCsrfCache()
    }
    throw reason
  }
}
