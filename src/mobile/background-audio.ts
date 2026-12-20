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
/**
 * Set when the native shell reports the activity backgrounding (or the page
 * really hides), cleared on foreground. First-background failure mode: the
 * Chromium pause can land before document.hidden flips, so checking only
 * pageHidden() misclassifies it as a user pause and clears desiredPlaying.
 * While this flag is set the user cannot reach the player UI, so any pause
 * with desiredPlaying still true is a system suspension (notification
 * pause clears desiredPlaying first).
 */
let backgrounded = false
let lastForceReport = 0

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

/**
 * Register desired-playing from observed playback, not just play events.
 * Autoplay startup can lose the registration: source attach/retry fires
 * emptied or a visible pause that clears desiredPlaying, and the resumed
 * play/playing event may not re-fire (or its report is deduped / missed
 * natively), so backgrounding then looks like "not desired" and nothing
 * resumes it. A manual pause+play re-registers, which is why that worked.
 * Adoption only happens from a video that is actually playing while the
 * page is visible (or at the backgrounding signal, before Chromium's
 * pause lands); explicit pause leaves the video paused, so adoption can
 * never fight user/notification pause.
 */
function adoptPlaying(video: HTMLVideoElement) {
  currentVideo = video
  if (!desiredPlaying) {
    desiredPlaying = true
    lastReport = '' // force re-report: native may have missed the first one
  }
  report('playing')
}

function clearResumeTimers() {
  for (const timer of resumeTimers) window.clearTimeout(timer)
  resumeTimers = []
}

/** Chromium pauses media when the page hides; push play() back a few times. */
function scheduleResume() {
  clearResumeTimers()
  for (const delay of [50, 300, 1000, 2500, 5000, 8000]) {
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
    if (pageHidden()) {
      backgrounded = true
    } else {
      backgrounded = false
    }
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
    adoptPlaying(event.target)
  }, true)
  document.addEventListener('playing', event => {
    if (!isVideo(event.target)) return
    clearResumeTimers()
    adoptPlaying(event.target)
  }, true)
  // State reconciliation: timeupdate fires ~4x/s during real playback.
  // If desiredPlaying was lost during autoplay startup, re-register it
  // (and re-report so the native service/notification start) while the
  // page is still visible. Guarded to visible only: in background a
  // notification pause must never be adopted back.
  document.addEventListener('timeupdate', event => {
    if (!isVideo(event.target)) return
    const video = event.target
    if (backgrounded || pageHidden() || video.paused || video.ended) return
    if (!desiredPlaying || currentVideo !== video) adoptPlaying(video)
  }, true)
  document.addEventListener('pause', event => {
    if (!isVideo(event.target) || event.target !== currentVideo) return
    if (event.target.ended) {
      desiredPlaying = false
      report('stopped')
      return
    }
    if (desiredPlaying && (pageHidden() || backgrounded)) {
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
    // Source switch / auto-next while backgrounded: keep desiredPlaying
    // and the service alive; the next source's play event (or the native
    // watchdog) resumes it. Visible emptied means leaving/clearing the
    // player, which does clear desired state.
    if (backgrounded && desiredPlaying) return
    stopSession()
  }, true)

  // Leaving the player unmounts the <video> element. Its cleanup calls
  // pause()/removeAttribute('src')/load(), but those pause/emptied events
  // are queued async and, once the element is detached, never bubble to
  // the document listeners above -- so 'stopped' was never reported and
  // the notification/foreground service lingered until the app exited.
  // Detect detachment directly instead of relying on those events.
  function stopSession() {
    currentVideo = null
    desiredPlaying = false
    clearResumeTimers()
    report('stopped')
  }
  function checkDetached() {
    if (currentVideo && !document.contains(currentVideo)) stopSession()
  }
  if (typeof MutationObserver !== 'undefined') {
    new MutationObserver(checkDetached).observe(document.documentElement, {
      childList: true,
      subtree: true,
    })
  }

  function control(action: string) {
    if (action === 'background') backgrounded = true
    if (action === 'foreground') backgrounded = false
    const video = (currentVideo && document.contains(currentVideo) ? currentVideo : null)
      ?? document.querySelector('video')
    if (!video) return
    if (action === 'play') {
      desiredPlaying = true
      currentVideo = video
      void video.play().catch(() => {})
      // If the first play() lands while the renderer is still waking
      // from a background pause, retry on the resume schedule instead
      // of depending on the user returning to the app. desiredPlaying
      // is true here by explicit command; a later explicit pause
      // clears it and the retries stand down.
      scheduleResume()
    } else if (action === 'pause') {
      desiredPlaying = false
      clearResumeTimers()
      video.pause()
    } else if (action === 'stop') {
      desiredPlaying = false
      clearResumeTimers()
      video.pause()
      report('stopped')
    } else if (action === 'background') {
      // Native shell is backgrounding: mark it before Chromium's pause
      // lands (it can precede document.hidden flipping) and pre-arm the
      // auto-resume timers. If the video is still playing right now,
      // playback is by definition desired -- adopt it even if autoplay
      // startup lost the registration; an explicit pause would have
      // left the video paused, so this cannot override user intent.
      backgrounded = true
      if (!video.paused && !video.ended) adoptPlaying(video)
      if (desiredPlaying && !video.ended) scheduleResume()
    } else if (action === 'foreground') {
      backgrounded = false
      clearResumeTimers()
    } else if (action === 'resume') {
      // Native shell saw the activity pause/stop; re-assert playback if
      // it is supposed to be running.
      backgrounded = true
      if (desiredPlaying && video.paused && !video.ended) scheduleResume()
      // Periodically re-sync native state (service may have restarted and
      // missed the original report; report() dedupe would block it).
      if (desiredPlaying && Date.now() - lastForceReport > 15000) {
        lastForceReport = Date.now()
        lastReport = ''
        report('playing')
      }
    }
  }

  // Watchdog: while playback is desired and the page is backgrounded, keep
  // re-asserting play() if the video is paused. Hidden-page timers can be
  // throttled/frozen, so the native shell drives the same check on its own
  // handler; whichever runs, explicit pause/stop clears desiredPlaying and
  // the watchdog stands down.
  window.setInterval(() => {
    checkDetached()
    if (!backgrounded && !pageHidden()) {
      // Visible reconciliation backstop (in case timeupdate is sparse):
      // a playing video on a visible page is desired playback.
      const playing = document.querySelector('video')
      if (playing && !playing.paused && !playing.ended
        && (!desiredPlaying || currentVideo !== playing)) adoptPlaying(playing)
      return
    }
    const video = currentVideo
    if (!desiredPlaying || !backgrounded || !video || video.ended) return
    if (video.paused) void video.play().catch(() => {})
  }, 2000)

  const host = window as unknown as Record<string, unknown>
  host.__pandaBackgroundAudioControl = control
}
