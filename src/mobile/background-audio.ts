import { nativeAction } from './native-bridge'

type PlaybackState = 'playing' | 'paused' | 'stopped'

let currentVideo: HTMLVideoElement | null = null
let lastReport = ''
/**
 * Whether playback is supposed to be running. Set on play, cleared only by
 * an explicit pause/stop (player UI while visible, notification, media
 * session) or by ended/emptied. A pause that arrives while the page is
 * hidden and this is still true is Chromium suspending media for a hidden
 * page, not user intent, and gets auto-resumed.
 */
let desiredPlaying = false
let resumeTimers: number[] = []

// Capture the real visibility getters before spoofing them below.
const realHidden = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden')?.get
const realVisibilityState = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState')?.get
function pageHidden(): boolean {
  return realHidden ? Boolean(realHidden.call(document)) : document.hidden
}

function currentTitle(): string {
  const heading = document.querySelector('.player__title')?.textContent?.trim()
  return heading || document.title.trim() || 'PandaTv'
}

function currentCover(): string {
  // video poster is item.backdrop; fall back to ambient/error artwork imgs.
  const poster = currentVideo?.poster?.trim()
  if (poster) return poster
  const img = document.querySelector<HTMLImageElement>('.mobile-watch__ambient, .player__error-art')
  return img?.src?.trim() || ''
}

function report(state: PlaybackState) {
  const title = state === 'stopped' ? '' : currentTitle()
  const cover = state === 'stopped' ? '' : currentCover()
  const key = `${state}\n${title}\n${cover}`
  if (key === lastReport) return
  lastReport = key
  void nativeAction('background-audio', { state, title, cover })
  syncMediaSession(state, title, cover)
}

/**
 * Register a web MediaSession: Chromium keeps media playing in a hidden
 * page when it has an active media session, and this also gives system
 * media controls a second path besides the native session.
 */
function syncMediaSession(state: PlaybackState, title: string, cover: string) {
  const session = navigator.mediaSession
  if (!session) return
  try {
    session.playbackState = state === 'playing' ? 'playing' : state === 'paused' ? 'paused' : 'none'
    if (state !== 'stopped' && typeof MediaMetadata !== 'undefined') {
      session.metadata = new MediaMetadata({
        title,
        artist: 'PandaTv',
        artwork: cover ? [{ src: cover }] : [],
      })
    }
  } catch {
    // MediaSession is best-effort; native notification still works.
  }
}

function clearResumeTimers() {
  for (const timer of resumeTimers) window.clearTimeout(timer)
  resumeTimers = []
}

/** Chromium pauses media when the page hides; push play() back a few times. */
function scheduleResume() {
  clearResumeTimers()
  for (const delay of [50, 300, 1000, 2500]) {
    resumeTimers.push(window.setTimeout(() => {
      const video = currentVideo
      if (!desiredPlaying || !video || video.ended) return
      if (video.paused) void video.play().catch(() => {})
    }, delay))
  }
}

function isVideo(target: EventTarget | null): target is HTMLVideoElement {
  return target instanceof HTMLVideoElement
}

/**
 * Android background audio: report web player state to the native shell so it
 * can keep a foreground media service + notification alive while the app is
 * backgrounded or the screen is off, and expose a control hook the native
 * notification / media session buttons call back into.
 *
 * The web player itself never pauses on visibilitychange (checked: only
 * danmu overlays and state flushing listen), so a background pause comes
 * from Chromium suspending media in a hidden page. Countermeasures, in
 * order: spoof document.hidden/visibilityState while playback is desired,
 * swallow visibilitychange so nothing treats the page as hidden, register
 * a web MediaSession, and auto-resume any pause that still lands while
 * hidden. Explicit pauses (visible player UI, notification, session)
 * clear desiredPlaying first and are never fought.
 */
export function installBackgroundAudio() {
  // Spoof visibility while playback is desired so page code (and any
  // visibility-driven media handling) sees a visible page.
  try {
    Object.defineProperty(document, 'hidden', {
      configurable: true,
      get: () => (desiredPlaying ? false : pageHidden()),
    })
    Object.defineProperty(document, 'visibilityState', {
      configurable: true,
      get: () => (desiredPlaying
        ? 'visible'
        : realVisibilityState ? String(realVisibilityState.call(document)) : 'visible'),
    })
  } catch {
    // Non-configurable in some WebViews; auto-resume below still applies.
  }
  window.addEventListener('visibilitychange', event => {
    if (!desiredPlaying) return
    event.stopPropagation()
    if (pageHidden()) scheduleResume()
  }, true)

  const session = navigator.mediaSession
  if (session) {
    try {
      session.setActionHandler('play', () => control('play'))
      session.setActionHandler('pause', () => control('pause'))
      session.setActionHandler('stop', () => control('stop'))
    } catch {
      // Unsupported action in this WebView; ignore.
    }
  }

  document.addEventListener('play', event => {
    if (!isVideo(event.target)) return
    currentVideo = event.target
    desiredPlaying = true
    report('playing')
  }, true)
  document.addEventListener('playing', event => {
    if (!isVideo(event.target)) return
    currentVideo = event.target
    desiredPlaying = true
    clearResumeTimers()
    report('playing')
  }, true)
  document.addEventListener('pause', event => {
    if (!isVideo(event.target) || event.target !== currentVideo) return
    if (event.target.ended) {
      desiredPlaying = false
      report('stopped')
      return
    }
    if (desiredPlaying && pageHidden()) {
      // Hidden-page suspension, not user intent: keep the notification in
      // playing state and push playback back.
      scheduleResume()
      return
    }
    desiredPlaying = false
    report('paused')
  }, true)
  document.addEventListener('ended', event => {
    if (!isVideo(event.target) || event.target !== currentVideo) return
    desiredPlaying = false
    clearResumeTimers()
    report('stopped')
  }, true)
  document.addEventListener('emptied', event => {
    if (!isVideo(event.target) || event.target !== currentVideo) return
    currentVideo = null
    desiredPlaying = false
    clearResumeTimers()
    report('stopped')
  }, true)

  function control(action: string) {
    const video = currentVideo ?? document.querySelector('video')
    if (!video) return
    if (action === 'play') {
      desiredPlaying = true
      currentVideo = video
      void video.play().catch(() => {})
    } else if (action === 'pause') {
      desiredPlaying = false
      clearResumeTimers()
      video.pause()
    } else if (action === 'stop') {
      desiredPlaying = false
      clearResumeTimers()
      video.pause()
      report('stopped')
    } else if (action === 'resume') {
      // Native shell saw the activity pause/stop; re-assert playback if
      // it is supposed to be running.
      if (desiredPlaying && video.paused && !video.ended) scheduleResume()
    }
  }

  const host = window as unknown as Record<string, unknown>
  host.__pandaBackgroundAudioControl = control
}
