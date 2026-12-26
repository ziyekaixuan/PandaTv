import { useLayoutEffect, useRef, useState } from 'react'
import { isMobilePlatform } from './device'

const isLandscape = () => window.matchMedia('(orientation: landscape)').matches

/**
 * Keeps the fullscreen layout in place until the native orientation switch matches.
 * Android phones can show the CSS-rotated player until the native window turns.
 * On exit keep the player fullscreen until the previous inline orientation returns.
 */
export function useFullscreenLayout(desired: boolean, inherited?: boolean): boolean {
  const mobile = isMobilePlatform(window.panda?.app.platform)
  const rotatedPhone = mobile && window.panda?.app.platform === 'android' && Math.min(window.innerWidth, window.innerHeight) < 600
  const managed = mobile && inherited === undefined
  const [view, setView] = useState(() => desired && (!managed || rotatedPhone || isLandscape()))
  const returnLandscape = useRef(managed && isLandscape())

  // Remember the inline orientation only while the inline layout is actually shown;
  // during the exit rotation `desired` already flipped, so it must not be overwritten.
  useLayoutEffect(() => {
    if (!managed || desired || view) return
    const sync = () => { returnLandscape.current = isLandscape() }
    sync()
    window.addEventListener('resize', sync)
    window.addEventListener('orientationchange', sync)
    return () => {
      window.removeEventListener('resize', sync)
      window.removeEventListener('orientationchange', sync)
    }
  }, [managed, desired, view])

  useLayoutEffect(() => {
    if (!managed) return
    const targetLandscape = desired ? true : returnLandscape.current
    const orientation = window.matchMedia('(orientation: landscape)')
    let settle: ReturnType<typeof setTimeout> | undefined
    let frame = 0
    let done = false
    const finish = () => {
      if (done) return
      done = true
      clearTimeout(settle)
      cancelAnimationFrame(frame)
      window.removeEventListener('resize', check)
      window.removeEventListener('orientationchange', check)
      orientation.removeEventListener?.('change', check)
      setView(desired)
    }
    const check = () => {
      if (done) return
      if (isLandscape() === targetLandscape) finish()
      else if (!frame) frame = requestAnimationFrame(() => {
        frame = 0
        if (!done && isLandscape() === targetLandscape) finish()
      })
    }
    if ((desired && rotatedPhone) || orientation.matches === targetLandscape) finish()
    else {
      window.addEventListener('resize', check)
      window.addEventListener('orientationchange', check)
      // WebKit can update the media query after its resize event. Recheck at
      // that update and before painting instead of waiting for the fallback.
      orientation.addEventListener?.('change', check)
      // Native rotation can take close to a second on slower phones. Keep the
      // previous layout for the whole transition; the timeout only recovers when
      // no orientation change is going to arrive.
      settle = setTimeout(finish, 2000)
    }
    return () => {
      done = true
      clearTimeout(settle)
      cancelAnimationFrame(frame)
      window.removeEventListener('resize', check)
      window.removeEventListener('orientationchange', check)
      orientation.removeEventListener?.('change', check)
    }
  }, [managed, desired, rotatedPhone])

  return inherited ?? (mobile ? view : desired)
}
