/* Light / dark / system theme preference, stored on the device. */

import { SystemBars, SystemBarsStyle } from '@capacitor/core'

const KEY = 'theme'
export const THEMES = ['system', 'light', 'dark']

export function getTheme() {
  try {
    const v = localStorage.getItem(KEY)
    return THEMES.includes(v) ? v : 'system'
  } catch {
    return 'system'
  }
}

/** Sets data-theme on <html>; "system" removes it so the media query decides. The status and
 *  navigation bar icons follow it, or a forced theme gets icons meant for the phone's own theme. */
export function applyTheme(theme = getTheme()) {
  const root = document.documentElement
  if (theme === 'light' || theme === 'dark') root.setAttribute('data-theme', theme)
  else root.removeAttribute('data-theme')
  const style = theme === 'light' ? SystemBarsStyle.Light : theme === 'dark' ? SystemBarsStyle.Dark : SystemBarsStyle.Default
  SystemBars.setStyle({ style }).catch(() => {}) // not available on the web: nothing to colour there
}

export function setTheme(theme) {
  try {
    if (theme === 'system') localStorage.removeItem(KEY)
    else localStorage.setItem(KEY, theme)
  } catch {
    // storage unavailable: still apply for this session
  }
  applyTheme(theme)
}
