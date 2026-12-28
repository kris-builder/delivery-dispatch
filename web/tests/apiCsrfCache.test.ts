import test from 'node:test'
import assert from 'node:assert/strict'
import { clearCsrfCache, postJson, postMultipart } from '../src/api.ts'

test('api.ts caches and coalesces CSRF GETs, shares with multipart, and prevents late response poisoning', async () => {
  const originalFetch = globalThis.fetch
  let csrfCalls = 0
  let tokenSeq = 0
  let resolveSlowCsrf: ((value: Response) => void) | null = null

  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input)
    if (url === '/api/v1/auth/csrf') {
      csrfCalls += 1
      if (csrfCalls === 2) {
        return await new Promise<Response>((resolve) => {
          resolveSlowCsrf = resolve
        })
      }
      tokenSeq += 1
      return new Response(JSON.stringify({ headerName: 'X-CSRF-TOKEN', token: `tok-${tokenSeq}` }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    }
    const headers = new Headers(init?.headers)
    return new Response(JSON.stringify({ ok: true, usedToken: headers.get('X-CSRF-TOKEN') }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    })
  }) as typeof fetch

  try {
    clearCsrfCache()
    // 1. Concurrent JSON + multipart writes share a single /auth/csrf GET.
    const [r1, r2, r3] = await Promise.all([
      postJson<{ usedToken: string }>('/staff/me/pickups', { waybillNo: '001' }),
      postJson<{ usedToken: string }>('/staff/me/pickups', { waybillNo: '002' }),
      postMultipart<{ usedToken: string }>('/staff/parcels/1/delivery-proof', new FormData()),
    ])
    assert.equal(csrfCalls, 1)
    assert.equal(r1.usedToken, 'tok-1')
    assert.equal(r2.usedToken, 'tok-1')
    assert.equal(r3.usedToken, 'tok-1')

    // 2. Subsequent write reuses cached CSRF token without another GET.
    const r4 = await postJson<{ usedToken: string }>('/staff/me/pickups', { waybillNo: '003' })
    assert.equal(csrfCalls, 1)
    assert.equal(r4.usedToken, 'tok-1')

    // 3. Logout clears cache; late-arriving CSRF response from old epoch must NOT poison new session.
    await postJson('/auth/logout')
    const slowWrite = postJson<{ usedToken: string }>('/staff/me/pickups', { waybillNo: '004' })
    await new Promise((r) => setTimeout(r, 10))
    assert.equal(csrfCalls, 2)
    // Simulate session switch before slow CSRF resolves.
    clearCsrfCache()
    resolveSlowCsrf!(new Response(JSON.stringify({ headerName: 'X-CSRF-TOKEN', token: 'stale-tok' }), {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    }))
    await slowWrite
    // Next call must fetch fresh token (csrfCalls = 3), NOT reuse stale-tok.
    const r5 = await postJson<{ usedToken: string }>('/staff/me/pickups', { waybillNo: '005' })
    assert.equal(csrfCalls, 3)
    assert.equal(r5.usedToken, 'tok-2')
  } finally {
    clearCsrfCache()
    globalThis.fetch = originalFetch
  }
})
