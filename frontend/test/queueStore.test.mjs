import 'fake-indexeddb/auto'
import test from 'node:test'
import assert from 'node:assert/strict'
import { addToQueueOrder, getQueueOrder, removeFromQueueOrder, setQueueOrder, updateQueueOrder } from '../src/mobile/store.js'

test('queue changes made at the same moment do not overwrite each other', async () => {
  await setQueueOrder(['a', 'b'])
  // A drain removing the finished episode while a notification button adds new ones.
  await Promise.all([removeFromQueueOrder('a'), addToQueueOrder('c'), addToQueueOrder('d'), addToQueueOrder('c')])
  assert.deepEqual(await getQueueOrder(), ['b', 'c', 'd'])
})

test('a failed queue change leaves the queue as it was and does not block later ones', async () => {
  await setQueueOrder(['x'])
  await assert.rejects(updateQueueOrder(() => {
    throw new Error('nope')
  }))
  await addToQueueOrder('y')
  assert.deepEqual(await getQueueOrder(), ['x', 'y'])
})
