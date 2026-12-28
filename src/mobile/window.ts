import type { PandaBridge, WindowState } from '../shared/api'

type FullscreenRequest = { enabled: boolean; locked?: boolean }

declare global {
  interface Window {
    __pandaApplyInsets?: (landscape: boolean, apply: () => void) => void
  }
}

// Some WebViews receive the new cutout and navigation bar sizes before the
// viewport turns. Applying them to the old viewport restyles the whole page.
export function installAndroidInsets() {
  const viewport = window.matchMedia('(orientation: landscape)')
  let appliedLandscape = viewport.matches
  let cancelPending: (() => void) | undefined
  window.__pandaApplyInsets = (landscape, apply) => {
    cancelPending?.()
    const commit = () => {
      cancelPending?.()
      appliedLandscape = landscape
      apply()
    }
    // Apply keyboard and system bar changes immediately in the same orientation.
    if (landscape === appliedLandscape || landscape === viewport.matches) return commit()
    // Android can correct a transient keyboard inset in the resize task.
    // Allow that newer measurement to supersede this one before applying it.
    const resized = () => {
      if (viewport.matches !== landscape) return
      clearTimeout(timeout)
      timeout = window.setTimeout(commit, 0)
    }
    // Multi-window mode can keep the same viewport despite a configuration change.
    let timeout = window.setTimeout(commit, 400)
    window.addEventListener('resize', resized)
    cancelPending = () => {
      clearTimeout(timeout)
      window.removeEventListener('resize', resized)
      cancelPending = undefined
    }
  }
}

export function createMobileWindow(
  platform: PandaBridge['app']['platform'],
  apply: (payload: FullscreenRequest) => Promise<void>,
): PandaBridge['window'] {
  const listeners = new Set<(state: WindowState) => void>()
  let state: WindowState = { maximized: false, fullscreen: false, fullscreenLocked: false }
  let applied = state
  const idle = Promise.resolve()
  let pending = idle
  const emit = () => {
    for (const listener of listeners) listener({ ...state })
  }

  // Publish layout changes synchronously, but keep native rotation requests in order.
  function change(fullscreen: boolean, fullscreenLocked: boolean) {
    const next = { maximized: false, fullscreen, fullscreenLocked }
    state = next
    pending = pending.catch(() => {}).then(async () => {
      // Apple shells already allow both landscapes. Only Android needs lock updates.
      if (platform === 'android' || fullscreen !== applied.fullscreen) {
        const payload = fullscreenLocked && platform === 'android' ? { enabled: true, locked: true } : { enabled: fullscreen }
        try {
          await apply(payload)
        } catch (error) {
          // A page that has just unmounted cannot retry releasing the native orientation.
          const releasing = !fullscreen || (applied.fullscreenLocked && !fullscreenLocked)
          if (!releasing || state !== next) throw error
          await apply(payload)
        }
      }
      applied = next
      if (state === next) pending = idle
    }).catch(error => {
      if (state === next) {
        // Keep the exit controls reachable even when a native unlock fails.
        state = { ...applied, fullscreenLocked: false }
        pending = idle
        emit()
      }
      throw error
    })
    emit()
    return pending
  }

  return {
    minimize: async () => {},
    maximize: async () => {},
    close: async () => {},
    fullscreen: enabled => state.fullscreen === enabled ? pending : change(enabled, false),
    setFullscreenLocked: locked => {
      if (!state.fullscreen) return pending
      if (state.fullscreenLocked === locked && (pending !== idle || applied.fullscreenLocked === locked)) return pending
      return change(true, locked)
    },
    getState: async () => ({ ...state }),
    subscribe: listener => {
      listeners.add(listener)
      return () => { listeners.delete(listener) }
    },
  }
}
