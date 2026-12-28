import { startTransition, useLayoutEffect, useRef, useState } from 'react'
import type { WindowState } from '../shared/api'
import { isMobilePlatform } from './device'

// Android can publish the new orientation media query before it has resized
// the WebView. Reading that query alone hides the details under a portrait
// sized player for a frame or two. A disagreement is transitional in either direction.
export function viewportOrientation(mediaLandscape: boolean, width: number, height: number) {
  if (mediaLandscape !== (width > height)) return undefined
  return mediaLandscape ? 'landscape' : 'portrait'
}

const currentOrientation = (media = window.matchMedia('(orientation: landscape)')) => {
  const root = document.documentElement
  const width = root.clientWidth || window.innerWidth
  const height = root.clientHeight || window.innerHeight
  return viewportOrientation(media.matches, width, height)
}

// Schedule the app transform and the player controls at the same priority.
// A native orientation change still needs to follow the viewport immediately.
export function subscribeWindowState(update: (state: WindowState) => void) {
  const bridge = window.panda.window
  // Defer the large React tree update on the in-page path. Native fullscreen
  // state is still published synchronously by the bridge, while the player
  // commit can yield on older WebViews instead of blocking the tap handler.
  return bridge.subscribe(bridge.rotatePlayerInPage ? state => startTransition(() => update(state)) : update)
}

/**
 * Keeps the fullscreen layout in place until the native orientation switch matches.
 * Phones using in-page rotation inherit the requested state immediately.
 * Native rotation also falls back to CSS if landscape never arrives.
 * On exit keep the player fullscreen until the previous inline orientation returns.
 */
export function useFullscreenLayout(desired: boolean, inherited?: boolean): boolean {
  const mobile = isMobilePlatform(window.panda?.app.platform)
  const managed = mobile && inherited === undefined
  const [view, setView] = useState(() => desired && (!managed || currentOrientation() === 'landscape'))
  const returnOrientation = useRef<'landscape' | 'portrait'>(view ? 'landscape' : 'portrait')

  // Remember the inline orientation only while the inline layout is actually shown;
  // during the exit rotation `desired` already flipped, so it must not be overwritten.
  useLayoutEffect(() => {
    if (!managed || desired || view) return
    const orientation = window.matchMedia('(orientation: landscape)')
    const sync = () => { returnOrientation.current = currentOrientation(orientation) ?? returnOrientation.current }
    sync()
    window.addEventListener('resize', sync)
    window.addEventListener('orientationchange', sync)
    orientation.addEventListener?.('change', sync)
    return () => {
      window.removeEventListener('resize', sync)
      window.removeEventListener('orientationchange', sync)
      orientation.removeEventListener?.('change', sync)
    }
  }, [managed, desired, view])

  useLayoutEffect(() => {
    if (!managed) return
    const target = desired ? 'landscape' : returnOrientation.current
    const orientation = window.matchMedia('(orientation: landscape)')
    const matches = () => currentOrientation(orientation) === target
    let settle: ReturnType<typeof setTimeout> | undefined
    let frame = 0
    let done = false
    const cleanup = () => {
      done = true
      clearTimeout(settle)
      cancelAnimationFrame(frame)
      window.removeEventListener('resize', check)
      window.removeEventListener('orientationchange', check)
      orientation.removeEventListener?.('change', check)
    }
    const finish = () => {
      if (done) return
      cleanup()
      setView(desired)
    }
    const check = () => {
      if (done) return
      if (matches()) finish()
      else if (!frame) frame = requestAnimationFrame(() => {
        frame = 0
        if (!done && matches()) finish()
      })
    }
    window.addEventListener('resize', check)
    window.addEventListener('orientationchange', check)
    // WebKit can update the media query after its resize event. Recheck at
    // that update and before painting instead of waiting for the fallback.
    orientation.addEventListener?.('change', check)
    // Keep the previous layout through native rotation, with a fallback for multi-window.
    settle = setTimeout(finish, 2000)
    check()
    return cleanup
  }, [managed, desired])

  return inherited ?? (mobile ? view : desired)
}
