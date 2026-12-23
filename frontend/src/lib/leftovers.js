/* Small files next to the downloads that nothing needs any more. Pure, testable in Node.
 *
 *  ep_xxx.mp3.ads    ad times that belong to a download (see HomeDownload.java), left when it is deleted
 *  ep_xxx.mp3*.part  a download that was cut off when the app was killed
 */

const DAY_MS = 24 * 3600 * 1000 // the background worker may be writing one right now

/** files: [{name, mtime}] of the whole folder. Returns the names to delete. */
export function leftoverFiles(files, now = Date.now()) {
  const names = new Set(files.map((f) => f.name))
  return files
    .filter((f) => {
      const m = /^(ep_[0-9a-f]+\.\w+?)(\.ads|(?:\.\d+)?\.part)$/i.exec(f.name)
      if (!m || !(now - f.mtime > DAY_MS)) return false
      return m[2] !== '.ads' || !names.has(m[1])
    })
    .map((f) => f.name)
}
