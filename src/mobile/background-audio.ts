import { nativeAction } from './native-bridge'

type PlaybackState = 'playing' | 'paused' | 'stopped'

let currentVideo: HTMLVideoElement | null = null
let lastReport = ''

function currentTitle(): string {
  const heading = document.querySelector('.player__title')?.textContent?.trim()
  return heading || document.title.trim() || 'PandaTv'
}

function report(state: PlaybackState) {
  const title = state === 'stopped' ? '' : currentTitle()
  const key = `${state}\n${title}`
  if (key === lastReport) return
  lastReport = key
  void nativeAction('background-audio', { state, title })
}

function isVideo(target: EventTarget | null): target is HTMLVideoElement {
  return target instanceof HTMLVideoElement
}

/**
 * Android background audio: report web player state to the native shell so it
 * can keep a foreground media service + notification alive while the app is
 * backgrounded or the screen is off, and expose a control hook the native
 * notification / media session buttons call back into.
 */
export function installBackgroundAudio() {
  document.addEventListener('play', event => {
    if (!isVideo(event.target)) return
    currentVideo = event.target
    report('playing')
  }, true)
  document.addEventListener('playing', event => {
    if (!isVideo(event.target)) return
    currentVideo = event.target
    report('playing')
  }, true)
  document.addEventListener('pause', event => {
    if (!isVideo(event.target) || event.target !== currentVideo) return
    // A pause right before the element is torn down (leaving the player)
    // is followed by 'emptied'; the native side keeps the notification
    // for a plain pause so playback can resume from it.
    report(event.target.ended ? 'stopped' : 'paused')
  }, true)
  document.addEventListener('ended', event => {
    if (!isVideo(event.target) || event.target !== currentVideo) return
    report('stopped')
  }, true)
  document.addEventListener('emptied', event => {
    if (!isVideo(event.target) || event.target !== currentVideo) return
    currentVideo = null
    report('stopped')
  }, true)

  const host = window as unknown as Record<string, unknown>
  host.__pandaBackgroundAudioControl = (action: string) => {
    const video = currentVideo ?? document.querySelector('video')
    if (!video) return
    if (action === 'play') void video.play().catch(() => {})
    else if (action === 'pause') video.pause()
    else if (action === 'stop') {
      video.pause()
      report('stopped')
    }
  }
}
