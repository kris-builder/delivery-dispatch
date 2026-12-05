import assert from 'node:assert/strict'
import test from 'node:test'
import { beijingScanTime } from '../src/batchScanApi.ts'

test('离线扫码时间跨日时保留同一时刻并使用北京时间', () => {
  const scanned = new Date('2026-12-04T16:00:00.123Z')
  const queued = beijingScanTime(scanned)
  assert.equal(queued, '2026-12-05T00:00:00.123+08:00')
  assert.equal(Date.parse(queued), scanned.getTime())
})
