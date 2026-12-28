import { createHash } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import { md5Hex, sha256Hex, toBase64Url, utf8ToBase64 } from '../src/shared/hash'
import { resolveFormFactor, isMobilePlatform, isAppleMobile } from '../src/renderer/device'
import { initialUserState, parseUserState, reduceUser } from '../src/shared/user-state'
import * as fc from 'fast-check'

describe('pure hash helpers parity with Node crypto', () => {
  const vectors = ['', 'abc', 'Panda 影视 弹幕 123', 'a'.repeat(55), 'a'.repeat(56), 'a'.repeat(64), 'a'.repeat(128)]

  it('matches node:crypto md5 on ASCII, boundary lengths, and UTF-8', () => {
    for (const input of vectors) {
      const expected = createHash('md5').update(input, 'utf8').digest('hex')
      expect(md5Hex(input)).toBe(expected)
    }
  })

  it('matches node:crypto sha256 on ASCII, boundary lengths, and UTF-8', () => {
    for (const input of vectors) {
      const expected = createHash('sha256').update(input, 'utf8').digest('hex')
      expect(sha256Hex(input)).toBe(expected)
    }
  })

  it('encodes base64 and base64url identically to Buffer', () => {
    const sample = 'https://img9.doubanio.com/view/photo/s_ratio_poster/public/p2912345678.jpg?a=1&b=中文'
    expect(utf8ToBase64(sample)).toBe(Buffer.from(sample, 'utf8').toString('base64'))
    expect(toBase64Url(sample)).toBe(Buffer.from(sample, 'utf8').toString('base64url'))
  })
})

describe('mobile & tablet form-factor detection', () => {
  it('keeps desktop platforms on desktop layout regardless of window width', () => {
    expect(isMobilePlatform('win32')).toBe(false)
    expect(isMobilePlatform('darwin')).toBe(false)
    expect(isMobilePlatform('linux')).toBe(false)
    expect(resolveFormFactor('win32', 1280, 800)).toBe('desktop')
    expect(resolveFormFactor('darwin', 600, 800)).toBe('desktop')
  })

  it('maps iPhone and Android phones (portrait & landscape) to phone form factor', () => {
    expect(isMobilePlatform('ios')).toBe(true)
    expect(isAppleMobile('ios')).toBe(true)
    expect(resolveFormFactor('ios', 390, 844)).toBe('phone')
    expect(resolveFormFactor('ios', 844, 390)).toBe('phone')
    expect(resolveFormFactor('android', 412, 915)).toBe('phone')
    expect(resolveFormFactor('android', 915, 412)).toBe('phone')
  })

  it('maps iPad and Android tablets to tablet form factor', () => {
    expect(isAppleMobile('ipados')).toBe(true)
    expect(resolveFormFactor('ipados', 820, 1180)).toBe('tablet')
    expect(resolveFormFactor('ipados', 1180, 820)).toBe('tablet')
    expect(resolveFormFactor('ipados', 1366, 1024)).toBe('tablet')
    expect(resolveFormFactor('android', 800, 1280)).toBe('tablet')
    expect(resolveFormFactor('android', 1280, 800)).toBe('tablet')
    expect(resolveFormFactor('android', 617, 1097)).toBe('tablet')
    expect(resolveFormFactor('android', 1097, 617)).toBe('tablet')
    expect(resolveFormFactor('android', 600, 960)).toBe('tablet')
    expect(resolveFormFactor('android', 599, 960)).toBe('phone')
  })
})

describe('shared user state reducer', () => {
  it('retains independently changed settings and recent searches across repeated reloads', () => {
    const edits = fc.array(fc.oneof(
      fc.record({ type: fc.constant('settings' as const), patch: fc.record({ muted: fc.boolean() }) }),
      fc.record({ type: fc.constant('settings' as const), patch: fc.record({ volume: fc.integer({ min: 0, max: 100 }).map(n => n / 100) }) }),
      fc.record({ type: fc.constant('search:add' as const), query: fc.constantFrom(' 飞驰 ', '星球', '飞驰', ' ') }),
      fc.constant({ type: 'search:clear' as const }),
    ), { minLength: 1, maxLength: 30 })
    fc.assert(fc.property(edits, actions => {
      let state = initialUserState()
      const settings = { ...state.settings }
      const history = new Set<string>()
      for (const action of actions) {
        if (action.type === 'settings') Object.assign(settings, action.patch)
        else if (action.type === 'search:clear') history.clear()
        else if (action.query.trim()) {
          history.delete(action.query.trim())
          history.add(action.query.trim())
        }
        state = parseUserState(JSON.stringify(reduceUser(state, action)))
      }
      expect(state.settings).toEqual(settings)
      expect(state.searches).toEqual([...history].reverse())
    }))
  })

  it('opens older duplicate records with the latest progress and unique, nonempty searches', () => {
    const entry = { id: 'db-41', episode: 1, position: 20, duration: 100, at: 100 }
    const state = parseUserState(JSON.stringify({
      ...initialUserState(), searches: [' 浮生 ', '', '浮生', '三体', '  '],
      history: [entry, { ...entry, id: 'db-42', at: 200 }, { ...entry, position: 45, at: 300 }],
    }))
    expect(state.history.map(item => [item.id, item.position])).toEqual([['db-41', 45], ['db-42', 20]])
    expect(state.searches).toEqual(['浮生', '三体'])
  })

  it('round-trips favorites, history, searches, and settings cleanly', () => {
    let state = initialUserState()
    state = reduceUser(state, { type: 'favorite', id: 'db-1292052' })
    state = reduceUser(state, { type: 'search:add', query: '繁花' })
    state = reduceUser(state, { type: 'settings', patch: { danmuEnabled: false, speed: 1.5 } })
    const parsed = parseUserState(JSON.stringify(state))
    expect(parsed.favorites).toEqual(['db-1292052'])
    expect(parsed.searches).toEqual(['繁花'])
    expect(parsed.settings.danmuEnabled).toBe(false)
    expect(parsed.settings.speed).toBe(1.5)
  })
})
