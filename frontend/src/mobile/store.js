/* On-device storage for the Capacitor build: localForage over IndexedDB.
 *
 * Why IndexedDB (via localForage) and not @capacitor-community/sqlite:
 *   - Zero native build risk: no extra native plugin, no SQLite NDK /
 *     Gradle wiring, nothing that can fail the user's Windows APK build.
 *   - It persists on the device (WebView IndexedDB survives app restarts)
 *     and holds everything this app needs: a few dozen shows, a few
 *     thousand small episode records, positions and a queue list.
 *   - It also works in a plain desktop browser, so this whole layer is
 *     testable in Node (with fake-indexeddb) and in `vite dev` without
 *     a device or an emulator.
 * The sqlite plugin would only win at tens of thousands of rows or
 * complex queries; this app does key lookups and small full scans.
 *
 * IDs are deterministic hashes of the natural key (feed URL for shows,
 * show + guid for episodes), so a re-fetch or a re-subscribe finds the
 * same rows and saved positions / queue entries survive a refresh.
 */

import localforage from 'localforage'

function hash(str) {
  // FNV-1a, hex. Deterministic across runs; collisions are negligible
  // at this scale (and a collision would only merge two episodes).
  let h = 0x811c9dc5
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i)
    h = Math.imul(h, 0x01000193)
  }
  return (h >>> 0).toString(16).padStart(8, '0')
}

export function showIdFor(feedUrl) {
  return `show_${hash(feedUrl)}`
}

export function episodeIdFor(showId, guid) {
  return `ep_${hash(`${showId}|${guid}`)}`
}

const stores = {
  shows: localforage.createInstance({ name: 'podcast-app', storeName: 'shows' }),
  episodes: localforage.createInstance({ name: 'podcast-app', storeName: 'episodes' }),
  positions: localforage.createInstance({ name: 'podcast-app', storeName: 'positions' }),
  queue: localforage.createInstance({ name: 'podcast-app', storeName: 'queue' }),
  downloads: localforage.createInstance({ name: 'podcast-app', storeName: 'downloads' }),
  settings: localforage.createInstance({ name: 'podcast-app', storeName: 'settings' }),
  listening: localforage.createInstance({ name: 'podcast-app', storeName: 'listening' }),
}

// --- listening stats ---------------------------------------------------------
// One row per local day and show: {date: 'YYYY-MM-DD', showId, ms}.

export function localDate(d = new Date()) {
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

export async function addListening(showId, ms, date = localDate()) {
  if (!showId || !(ms > 0)) return
  const key = `${date}|${showId}`
  const row = (await stores.listening.getItem(key)) || { date, showId, ms: 0 }
  row.ms += ms
  await stores.listening.setItem(key, row)
}

export async function listListening() {
  const out = []
  await stores.listening.iterate((value) => {
    out.push(value)
  })
  return out
}

// --- settings --------------------------------------------------------------
// Small app settings that must survive the process being killed (unlike
// localStorage, IndexedDB writes are durable).

export async function getSetting(key, fallback = null) {
  const v = await stores.settings.getItem(key)
  return v === null || v === undefined ? fallback : v
}

export async function setSetting(key, value) {
  await stores.settings.setItem(key, value)
}

const QUEUE_KEY = 'order' // queue store holds one key: the ordered id list

async function all(store) {
  const out = []
  await store.iterate((value) => {
    out.push(value)
  })
  return out
}

// --- shows ---------------------------------------------------------------

export async function putShow(show) {
  await stores.shows.setItem(show.id, show)
  return show
}

export async function getShow(showId) {
  return stores.shows.getItem(showId)
}

export async function listShows() {
  const shows = await all(stores.shows)
  shows.sort((a, b) => (a.title || '').localeCompare(b.title || ''))
  return shows
}

export async function deleteShowAndEpisodes(showId) {
  await stores.shows.removeItem(showId)
  const episodes = [...(await episodeMap()).values()]
  for (const ep of episodes) {
    if (ep.show_id === showId) {
      await stores.episodes.removeItem(ep.id)
      ;(await episodeMap()).delete(ep.id)
      await stores.positions.removeItem(ep.id)
      await stores.downloads.removeItem(ep.id)
    }
  }
  const order = (await stores.queue.getItem(QUEUE_KEY)) || []
  await stores.queue.setItem(
    QUEUE_KEY,
    order.filter((id) => !episodes.some((ep) => ep.id === id && ep.show_id === showId)),
  )
}

// --- episodes ------------------------------------------------------------
// localForage has no indexes, so finding a show's episodes means reading every episode (thousands of
// records, megabytes of descriptions). Read them once, keep them in memory, and keep that copy in step
// on every write below. Every write to the episodes store must go through this module.

let episodeCache = null // Promise<Map<id, episode>>

function episodeMap() {
  if (!episodeCache) {
    const loading = (async () => {
      const map = new Map()
      await stores.episodes.iterate((value, key) => {
        map.set(key, value)
      })
      return map
    })()
    episodeCache = loading
    loading.catch(() => {
      if (episodeCache === loading) episodeCache = null // try again next time
    })
  }
  return episodeCache
}

export async function putEpisodes(episodes) {
  for (const ep of episodes) {
    await stores.episodes.setItem(ep.id, ep)
    // After the write, and after any first read in flight has finished, so the copy ends up current.
    if (episodeCache) (await episodeMap()).set(ep.id, ep)
  }
}

export async function getEpisode(episodeId) {
  return (await episodeMap()).get(episodeId) || null
}

export async function listEpisodesForShow(showId) {
  const episodes = []
  for (const ep of (await episodeMap()).values()) if (ep.show_id === showId) episodes.push(ep)
  episodes.sort((a, b) => {
    const da = a.pub_date || ''
    const db = b.pub_date || ''
    if (db !== da) return db < da ? -1 : 1
    return a.id < b.id ? 1 : -1
  })
  return episodes
}

export async function countEpisodesForShow(showId) {
  return (await listEpisodesForShow(showId)).length
}

// --- positions -----------------------------------------------------------

export async function getPosition(episodeId) {
  return (await stores.positions.getItem(episodeId)) || null
}

export async function savePosition(episodeId, positionSeconds, completed, durationSeconds = 0) {
  await stores.positions.setItem(episodeId, {
    position_seconds: positionSeconds,
    completed,
    // The player's length: truer than the feed's, which often leaves out inserted ads.
    ...(durationSeconds > 0 && { duration_seconds: durationSeconds }),
    updated_at: Date.now(),
  })
}

export async function putPositionRaw(episodeId, record) {
  await stores.positions.setItem(episodeId, record)
}

/** All saved positions as [{episodeId, ...position}]. */
export async function listPositions() {
  const out = []
  await stores.positions.iterate((value, key) => {
    out.push({ episodeId: key, ...value })
  })
  return out
}

/** Saved positions by episode id, read in one pass (for lists of many episodes). */
export async function positionMap() {
  const map = new Map()
  await stores.positions.iterate((value, key) => {
    map.set(key, value)
  })
  return map
}

/** Every stored episode (used by the Home tab's "new" list). */
export async function listAllEpisodes() {
  return [...(await episodeMap()).values()]
}

// --- queue ---------------------------------------------------------------

export async function getQueueOrder() {
  return (await stores.queue.getItem(QUEUE_KEY)) || []
}

// Every change to the queue is a read-modify-write. Run them one after another, or two at once
// (a drain removing a finished episode while a notification adds one) overwrite each other.
let queueChain = Promise.resolve()

/** Apply fn(order) -> new order to the queue, after any change already in flight. */
export function updateQueueOrder(fn) {
  const run = queueChain.then(async () => {
    const before = await getQueueOrder()
    const after = await fn([...before])
    if (after) await stores.queue.setItem(QUEUE_KEY, after)
    return after || before
  })
  queueChain = run.catch(() => {})
  return run
}

export async function setQueueOrder(ids) {
  await updateQueueOrder(() => ids)
}

export async function addToQueueOrder(episodeId) {
  await updateQueueOrder((order) => (order.includes(episodeId) ? null : [...order, episodeId]))
}

export async function removeFromQueueOrder(episodeId) {
  await updateQueueOrder((order) => (order.includes(episodeId) ? order.filter((id) => id !== episodeId) : null))
}

// --- downloads -----------------------------------------------------------

export async function getDownload(episodeId) {
  return stores.downloads.getItem(episodeId)
}

export async function putDownload(episodeId, record) {
  await stores.downloads.setItem(episodeId, record)
}

export async function removeDownload(episodeId) {
  await stores.downloads.removeItem(episodeId)
}

export async function listDownloadIds() {
  const ids = []
  await stores.downloads.iterate((_value, key) => {
    ids.push(key)
  })
  return ids
}

// Test/maintenance hook: wipe everything (used by the Node verify script).
export async function clearAll() {
  for (const store of Object.values(stores)) await store.clear()
  episodeCache = null
}
