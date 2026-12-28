import { expect, it, vi } from 'vitest'
import { adultShelf } from '../src/main/adult'
import { searchTerms as desktopTerms } from '../src/main/playback/service'
import { searchTerms as mobileTerms } from '../src/shared/playback-rules'
import { installMobileCompat } from '../src/mobile/compat'

it('installs cancellation before mobile services start even if Request already has a signal property', async () => {
  const request = vi.fn((_url: string, _init?: RequestInit) => new Promise<Response>(() => {}))
  try {
    vi.stubGlobal('AbortController', undefined)
    vi.stubGlobal('AbortSignal', undefined)
    vi.stubGlobal('__pandaAbortFetchPatched', undefined)
    vi.stubGlobal('fetch', request)
    installMobileCompat()
    const controller = new AbortController()
    const pending = fetch('/metadata', { signal: controller.signal })
    expect(request.mock.calls[0]?.[1]?.signal).toBeUndefined()
    controller.abort()
    await expect(pending).rejects.toMatchObject({ name: 'AbortError' })
    expect(() => controller.signal.throwIfAborted()).toThrow()
    await expect(fetch('/metadata', { signal: controller.signal })).rejects.toMatchObject({ name: 'AbortError' })
    expect(request).toHaveBeenCalledOnce()
  } finally {
    vi.unstubAllGlobals()
  }
})

it.each([
  ['AV', true], ['ＡＶ', true], ['电影 AV', true], ['av专区', true],
  ['HAVEN', false], ['brave', false], ['avatar', false], ['普通电影', false], ['伦理片', true],
])('preserves shelf filtering for %s', (name, rejected) => {
  expect(adultShelf(name as string)).toBe(rejected)
})

it.each([
  ['测试剧集 第二季', '测试剧集'], ['Series season 12', 'Series'], ['Series23', 'Series'],
  ['Series 23', 'Series'], ['Series123', 'Series123'], ['2026', '2026'], ['23', '23'],
])('preserves desktop and mobile search terms for %s', (title, expected) => {
  expect(mobileTerms(title)).toEqual(desktopTerms(title))
  expect(mobileTerms(title)).toContain(expected)
})

it('polyfills Safari 15.0-15.3 collection and object helpers in mobile compat', () => {
  const saved = {
    hasOwn: Object.getOwnPropertyDescriptor(Object, 'hasOwn'),
    arrayAt: Object.getOwnPropertyDescriptor(Array.prototype, 'at'),
    stringAt: Object.getOwnPropertyDescriptor(String.prototype, 'at'),
    findLast: Object.getOwnPropertyDescriptor(Array.prototype, 'findLast'),
    findLastIndex: Object.getOwnPropertyDescriptor(Array.prototype, 'findLastIndex'),
  }
  try {
    Reflect.deleteProperty(Object, 'hasOwn')
    Reflect.deleteProperty(Array.prototype, 'at')
    Reflect.deleteProperty(String.prototype, 'at')
    Reflect.deleteProperty(Array.prototype, 'findLast')
    Reflect.deleteProperty(Array.prototype, 'findLastIndex')
    installMobileCompat()
    expect(Object.hasOwn({ ok: true }, 'ok')).toBe(true)
    expect(Object.hasOwn(Object.create({ inherited: 1 }), 'inherited')).toBe(false)
    expect([10, 20, 30].at(-1)).toBe(30)
    expect([10, 20, 30].at(5)).toBeUndefined()
    expect('panda'.at(-1)).toBe('a')
    expect('panda'.at(9)).toBeUndefined()
    expect([1, 2, 3, 2].findLast(value => value === 2)).toBe(2)
    expect([1, 2, 3, 2].findLastIndex(value => value === 2)).toBe(3)
    expect([1, 2, 3].findLastIndex(value => value === 9)).toBe(-1)
  } finally {
    if (saved.hasOwn) Object.defineProperty(Object, 'hasOwn', saved.hasOwn)
    if (saved.arrayAt) Object.defineProperty(Array.prototype, 'at', saved.arrayAt)
    if (saved.stringAt) Object.defineProperty(String.prototype, 'at', saved.stringAt)
    if (saved.findLast) Object.defineProperty(Array.prototype, 'findLast', saved.findLast)
    if (saved.findLastIndex) Object.defineProperty(Array.prototype, 'findLastIndex', saved.findLastIndex)
  }
})
