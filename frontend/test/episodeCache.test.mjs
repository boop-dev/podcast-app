import 'fake-indexeddb/auto'
import test from 'node:test'
import assert from 'node:assert/strict'
import * as store from '../src/mobile/store.js'

const ep = (id, show, date, extra = {}) => ({ id, show_id: show, guid: id, title: id, pub_date: date, ...extra })

test('episodes are listed per show, newest first, and follow every write', async () => {
  await store.clearAll()
  await store.putShow({ id: 's1', title: 'One' })
  await store.putEpisodes([ep('a', 's1', '2026-01-01'), ep('b', 's1', '2026-03-01'), ep('c', 's2', '2026-02-01')])
  assert.deepEqual((await store.listEpisodesForShow('s1')).map((e) => e.id), ['b', 'a'])

  // Written after the first read: the in-memory copy follows.
  await store.putEpisodes([ep('d', 's1', '2026-04-01'), { ...ep('a', 's1', '2026-01-01'), is_new: true }])
  assert.deepEqual((await store.listEpisodesForShow('s1')).map((e) => e.id), ['d', 'b', 'a'])
  assert.equal((await store.getEpisode('a')).is_new, true)
  assert.equal(await store.getEpisode('nope'), null)
  assert.equal((await store.listAllEpisodes()).length, 4)

  await store.deleteShowAndEpisodes('s1')
  assert.deepEqual(await store.listEpisodesForShow('s1'), [])
  assert.equal(await store.getEpisode('a'), null)
  assert.equal((await store.listAllEpisodes()).length, 1)
})

test('a write made while the first read is still running is not lost', async () => {
  await store.clearAll()
  await store.putEpisodes([ep('x', 's', '2026-01-01')])
  await store.clearAll() // forget the in-memory copy, keep nothing on disk either
  await store.putEpisodes([ep('y', 's', '2026-01-01')])
  const reading = store.listAllEpisodes() // first read starts
  await store.putEpisodes([ep('z', 's', '2026-02-01')]) // written meanwhile
  await reading
  assert.deepEqual((await store.listEpisodesForShow('s')).map((e) => e.id), ['z', 'y'])
})

test('positionMap returns every saved position by episode id', async () => {
  await store.clearAll()
  await store.savePosition('a', 42, false, 3000)
  await store.savePosition('b', 0, true)
  const map = await store.positionMap()
  assert.equal(map.get('a').position_seconds, 42)
  assert.equal(map.get('a').duration_seconds, 3000) // the player's length is kept
  assert.equal(map.get('b').completed, true)
  assert.equal('duration_seconds' in map.get('b'), false) // unknown: the feed's length stays in charge
  assert.equal(map.size, 2)
})
