import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import * as fc from 'fast-check'

function installBrowserGlobals(initialHash = '#/') {
  let hash = initialHash
  const listeners = new Map<string, Set<() => void>>()
  let state: Record<string, unknown> | null = null
  const historyMock = {
    get state() {
      return state
    },
    replaceState(nextState: Record<string, unknown>, _title: string, url?: string) {
      state = nextState
      if (typeof url === 'string' && url.startsWith('#')) {
        hash = url
      }
    },
    pushState(nextState: Record<string, unknown>, _title: string, url?: string) {
      state = nextState
      if (typeof url === 'string' && url.startsWith('#')) {
        hash = url
      }
    },
    back: vi.fn(),
  }
  const locationMock = {
    get href() { return 'https://panda.example.org/' + hash },
    get hash() {
      return hash
    },
    set hash(value: string) {
      hash = value
      state = null
      listeners.get('hashchange')?.forEach(fn => fn())
    },
  }
  const addEventListenerMock = (type: string, fn: () => void) => {
    const set = listeners.get(type) ?? new Set()
    set.add(fn)
    listeners.set(type, set)
  }
  vi.stubGlobal('history', historyMock)
  vi.stubGlobal('location', locationMock)
  vi.stubGlobal('addEventListener', addEventListenerMock)
  const restoreSource = () => {
    hash = initialHash
    state = { pandaIndex: 0 }
    listeners.get('popstate')?.forEach(fn => fn())
  }
  return { historyMock, locationMock, restoreSource, setHash: (next: string) => { hash = next } }
}

describe('mobile back navigation handler', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.resetModules()
  })

  it('unwinds overlays in LIFO order before navigating back or exiting on home', async () => {
    const { historyMock, setHash } = installBrowserGlobals('#/detail/123')
    const router = await import('../src/renderer/router')

    const closed: string[] = []
    const offFullscreen = router.registerBackHandler(() => {
      closed.push('fullscreen')
      return true
    })
    const offDrawer = router.registerBackHandler(() => {
      closed.push('drawer')
      return true
    })

    expect(router.handleBack()).toBe('handled')
    expect(closed).toEqual(['drawer'])
    offDrawer()

    expect(router.handleBack()).toBe('handled')
    expect(closed).toEqual(['drawer', 'fullscreen'])
    offFullscreen()

    // Non-root route with index 0 falls back to replacing with '/'
    expect(router.handleBack()).toBe('back')
    expect(location.hash).toBe('#/')
    expect(historyMock.back).not.toHaveBeenCalled()

    // Root route returns 'exit' so Android can show double-back exit confirmation
    expect(router.handleBack()).toBe('exit')

    // Navigating deeper increments index so Back steps through browser history
    router.go('/channel/tv')
    expect(location.hash).toBe('#/channel/tv')
    expect(router.handleBack()).toBe('back')
    expect(historyMock.back).toHaveBeenCalledTimes(1)

    // Root with query or empty hash still resolves to exit
    setHash('#/')
    expect(router.handleBack()).toBe('exit')
  })

  it('enables Android predictive back callback and never bypasses handleBackNavigation on API 33+', () => {
    const manifest = readFileSync(resolve('android/app/src/main/AndroidManifest.xml'), 'utf8')
    const mainActivity = readFileSync(resolve('android/app/src/main/java/app/panda/mobile/MainActivity.kt'), 'utf8')

    expect(manifest).toContain('android:enableOnBackInvokedCallback="true"')
    expect(mainActivity).toContain('registerOnBackInvokedCallback')
    expect(mainActivity).toContain('unregisterOnBackInvokedCallback')
    expect(mainActivity).toMatch(/override fun onBackPressed\(\)\s*\{\s*handleBackNavigation\(\)\s*\}/)
    expect(mainActivity).toContain('再按一次返回退出')
  })

  it('search returns to the right layer after arbitrary queries, dismissals and repeats', async () => {
    const source = '#/channel/movie'
    const { historyMock, restoreSource } = installBrowserGlobals(source)
    const router = await import('../src/renderer/router')
    historyMock.back.mockImplementation(restoreSource)
    const actions = fc.array(fc.constantFrom('功夫', ' 喜剧 ', 'A&B', ' ', 'back', 'dismiss'), { maxLength: 30 })
    fc.assert(fc.property(fc.boolean(), actions, (phone, steps) => {
      restoreSource()
      let expected = source
      for (const action of [...steps, '功夫', 'back', 'back']) {
        if (action === 'dismiss') {
          const off = router.registerBackHandler(() => true)
          try { expect(router.handleBack({ searchLanding: phone })).toBe('handled') } finally { off() }
        } else if (action === 'back') {
          if (expected === source) continue
          router.handleBack({ searchLanding: phone })
          expected = phone && expected !== '#/search' ? '#/search' : source
        } else {
          router.submitSearch(action)
          if (action.trim()) expected = '#/search?q=' + encodeURIComponent(action.trim())
        }
        expect(location.hash).toBe(expected)
        expect(history.state.pandaIndex).toBe(expected === source ? 0 : 1)
      }
    }))
  })

  it('keeps the phone search landing layer between results and the previous page', async () => {
    const { historyMock } = installBrowserGlobals('#/')
    const replaceState = vi.spyOn(historyMock, 'replaceState')
    const router = await import('../src/renderer/router')

    router.go('/channel/movie')
    router.submitSearch('周星驰')
    router.submitSearch('功夫')
    expect(location.hash).toBe('#/search?q=' + encodeURIComponent('功夫'))

    historyMock.back.mockClear()
    const replaced = replaceState.mock.calls.length
    expect(router.handleBack({ searchLanding: true })).toBe('back')
    expect(historyMock.back).not.toHaveBeenCalled()
    expect(replaceState).toHaveBeenCalledTimes(replaced + 1)
    expect(replaceState).toHaveBeenLastCalledWith({ pandaIndex: 2 }, '', '#/search')

    expect(router.handleBack({ searchLanding: true })).toBe('back')
    expect(historyMock.back).toHaveBeenCalledTimes(1)
  })

  it('returns desktop and tablet search results to the previous page after consecutive queries', async () => {
    const { historyMock } = installBrowserGlobals('#/')
    const replaceState = vi.spyOn(historyMock, 'replaceState')
    const router = await import('../src/renderer/router')

    router.go('/channel/movie')
    router.submitSearch('周星驰')
    router.submitSearch('功夫')
    expect(location.hash).toBe('#/search?q=' + encodeURIComponent('功夫'))

    historyMock.back.mockClear()
    const replaced = replaceState.mock.calls.length
    expect(router.handleBack()).toBe('back')
    expect(historyMock.back).toHaveBeenCalledTimes(1)
    expect(replaceState).toHaveBeenCalledTimes(replaced)
    expect(location.hash).toBe('#/search?q=' + encodeURIComponent('功夫'))
  })

  it('falls back home when a desktop search result is the first history entry', async () => {
    const { historyMock } = installBrowserGlobals('#/search?q=' + encodeURIComponent('周星驰'))
    const router = await import('../src/renderer/router')

    expect(router.handleBack()).toBe('back')
    expect(location.hash).toBe('#/')
    expect(historyMock.back).not.toHaveBeenCalled()
  })

  it('forwards a direct phone search result through the landing page before home', async () => {
    const { historyMock } = installBrowserGlobals('#/search?q=' + encodeURIComponent('周星驰'))
    const router = await import('../src/renderer/router')

    expect(router.handleBack({ searchLanding: true })).toBe('back')
    expect(location.hash).toBe('#/search')
    expect(historyMock.back).not.toHaveBeenCalled()

    expect(router.handleBack({ searchLanding: true })).toBe('back')
    expect(location.hash).toBe('#/')
    expect(historyMock.back).not.toHaveBeenCalled()
  })
})
