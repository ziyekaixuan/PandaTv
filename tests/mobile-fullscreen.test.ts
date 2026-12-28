import * as fc from 'fast-check'
import { expect, it } from 'vitest'
import { createMobileWindow } from '../src/mobile/window'
import { viewportOrientation } from '../src/renderer/fullscreen-layout'

it('waits for both rotation signals on entry and exit, whichever arrives first', () => {
  expect(viewportOrientation(true, 390, 844)).toBeUndefined()
  expect(viewportOrientation(false, 844, 390)).toBeUndefined()
  expect(viewportOrientation(true, 844, 390)).toBe('landscape')
  expect(viewportOrientation(false, 390, 844)).toBe('portrait')
})

it('serializes rapid fullscreen and lock changes and never carries a lock into the next session', async () => {
  const actions = fc.array(fc.constantFrom('enter', 'exit', 'lock', 'unlock'), { minLength: 1, maxLength: 40 })
  await fc.assert(fc.property(fc.constantFrom('android', 'ios', 'ipados'), actions, async (platform, steps) => {
    let inFlight = false
    const requests: string[] = []
    const player = createMobileWindow(platform, async payload => {
      expect(inFlight).toBe(false)
      inFlight = true
      await Promise.resolve()
      requests.push(payload.locked ? 'locked' : payload.enabled ? 'fullscreen' : 'inline')
      inFlight = false
    })
    const observed: string[] = []
    player.subscribe(state => {
      if (state.fullscreenLocked) expect(state.fullscreen).toBe(true)
      observed.push(state.fullscreenLocked ? 'locked' : state.fullscreen ? 'fullscreen' : 'inline')
    })
    const expected: string[] = []
    const native: string[] = []
    let mode = 'inline'
    // Dispatch without waiting for native acknowledgements, including duplicate taps.
    const pending = steps.map(step => {
      const previous = mode
      if (step === 'enter' && mode === 'inline') mode = 'fullscreen'
      if (step === 'exit') mode = 'inline'
      if (step === 'lock' && mode === 'fullscreen') mode = 'locked'
      if (step === 'unlock' && mode === 'locked') mode = 'fullscreen'
      if (previous !== mode) {
        expected.push(mode)
        if (platform === 'android' || previous === 'inline' || mode === 'inline') native.push(mode)
      }
      return step === 'enter' || step === 'exit'
        ? player.fullscreen(step === 'enter')
        : player.setFullscreenLocked!(step === 'lock')
    })
    expect(observed).toEqual(expected)
    await Promise.all(pending)
    expect(requests).toEqual(native)
    expect(await player.getState()).toMatchObject({ fullscreen: mode !== 'inline', fullscreenLocked: mode === 'locked' })
  }), { numRuns: 200 })
})

it('ignores stale failures and retries only the current native release request', async () => {
  let failures = 0
  let calls = 0
  const player = createMobileWindow('android', async () => {
    calls++
    if (failures > 0) {
      failures--
      throw new Error('rotation failed')
    }
  })
  await player.fullscreen(true)
  failures = 1
  const first = player.setFullscreenLocked!(true)
  const exit = player.fullscreen(false)
  await expect(first).rejects.toThrow('rotation failed')
  await exit
  expect(await player.getState()).toMatchObject({ fullscreen: false, fullscreenLocked: false })
  await player.fullscreen(true)
  await player.setFullscreenLocked!(true)
  failures = 2
  await expect(player.setFullscreenLocked!(false)).rejects.toThrow('rotation failed')
  expect(await player.getState()).toMatchObject({ fullscreen: true, fullscreenLocked: false })
  const beforeRetry = calls
  await player.setFullscreenLocked!(false)
  expect(calls).toBe(beforeRetry + 1)
  failures = 1
  await player.fullscreen(false)
  expect(calls).toBe(beforeRetry + 3)
  expect((await player.getState()).fullscreen).toBe(false)
})
