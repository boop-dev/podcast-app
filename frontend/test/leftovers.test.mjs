import test from 'node:test'
import assert from 'node:assert/strict'
import { leftoverFiles } from '../src/lib/leftovers.js'

const now = Date.parse('2026-12-23T12:00:00Z')
const old = now - 3 * 24 * 3600 * 1000
const file = (name, mtime = old) => ({ name, mtime })

test('ad times go once their episode is gone, and stay while it is there', () => {
  const files = [file('ep_1a.mp3'), file('ep_1a.mp3.ads'), file('ep_2b.mp3.ads'), file('ep_3c.m4a.ads')]
  assert.deepEqual(leftoverFiles(files, now), ['ep_2b.mp3.ads', 'ep_3c.m4a.ads'])
})

test('half-written downloads go, unless they may still be running', () => {
  const files = [file('ep_1a.mp3.part'), file('ep_1a.mp3.8812345.part'), file('ep_2b.mp3.99.part', now - 60_000), file('ep_3c.mp3.ads', now - 60_000)]
  assert.deepEqual(leftoverFiles(files, now), ['ep_1a.mp3.part', 'ep_1a.mp3.8812345.part'])
})

test('nothing else is touched, nor a file without a date', () => {
  const files = [file('ep_1a.mp3'), file('library.json'), file('staged-backup.json.tmp'), file('notes.part'), { name: 'ep_1a.mp3.part' }]
  assert.deepEqual(leftoverFiles(files, now), [])
})
