// A separate file so the time zone below applies to this test process only.
process.env.TZ = 'America/New_York'

import test from 'node:test'
import assert from 'node:assert/strict'
import { summarize } from '../src/lib/stats.js'

test('the last 7 days are 7 calendar days, also just after a clock change', () => {
  // Clocks went forward on 8 March 2026: a fixed 24 h step from 00:30 on the 9th lands on the 7th.
  const now = new Date(2026, 2, 9, 0, 30)
  assert.equal(now.getHours(), 0, 'time zone override is in effect')
  const { days } = summarize([{ date: '2026-03-08', showId: 'a', ms: 60000 }], now)
  assert.deepEqual(
    days.map((d) => d.date),
    ['2026-03-03', '2026-03-04', '2026-03-05', '2026-03-06', '2026-03-07', '2026-03-08', '2026-03-09'],
  )
  assert.equal(days[5].ms, 60000)
})
