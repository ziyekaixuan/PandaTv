import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { expect, it, vi } from 'vitest'
import { UserStore } from '../src/main/state'
import { DoubanDataSource } from '../src/main/data/douban'
import { sha256Hex } from '../src/shared/hash'
import { restoreFavoriteListings, savedListing } from '../src/shared/user-state'

it('reopens local favorites without a cache or viewing history and forgets removed listings', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'panda-favorites-'))
  const path = join(dir, 'user.json')
  const catalogue = { title: '请记住我的名字', year: 2026 }
  const id = 'vod-' + sha256Hex(catalogue.title + '\n2026').slice(0, 24)
  try {
    const store = new UserStore(path)
    await store.dispatch({ type: 'favorite', id, catalogue })
    await store.dispatch({ type: 'history:clear' })
    const reopened = new UserStore(path)
    const data = new DoubanDataSource({ imageUrl: url => url, historyListing: key => savedListing(reopened.get(), key) })
    expect(await data.byIds(reopened.get().favorites)).toMatchObject([{ id, ...catalogue }])
    await reopened.dispatch({ type: 'favorite:remove', id })
    expect(new UserStore(path).get().favoriteListings).toEqual({})

    await reopened.dispatch({ type: 'favorite', id })
    await restoreFavoriteListings(reopened, async () => ({ ...catalogue, poster: 'discard' }))
    expect(new UserStore(path).get().favoriteListings).toEqual({ [id]: catalogue })
    await reopened.dispatch({ type: 'favorite', id })
    await reopened.dispatch({ type: 'favorite:restore', listings: { [id]: catalogue } })
    expect(reopened.get().favoriteListings).toEqual({})
    await reopened.dispatch({ type: 'favorite', id })
    await reopened.dispatch({ type: 'history:restore', entry: { id, catalogue, episode: 1, position: 2, duration: 30, at: 100 } })
    await reopened.dispatch({ type: 'history:clear' })
    expect(new UserStore(path).get().favoriteListings).toEqual({ [id]: catalogue })
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

it('preserves previously committed history in both snapshots when the clock moves backwards', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'panda-history-'))
  const path = join(dir, 'user.json')
  const now = Date.now(), future = now + 2 * 3600_000
  const clock = vi.spyOn(Date, 'now').mockReturnValue(future)
  const entry = { id: 'db-42', episode: 2, episodeKey: 'a'.repeat(64), position: 45, duration: 180, at: future }
  try {
    await new UserStore(path).dispatch({ type: 'history:record', entry })
    clock.mockReturnValue(now)
    const reopened = new UserStore(path)
    expect(reopened.get().history).toEqual([entry])
    await expect(reopened.dispatch({ type: 'history:record', entry })).rejects.toThrow('INVALID_INPUT')
    await reopened.dispatch({ type: 'favorite', id: 'db-1' })
    expect(new UserStore(path).get().history).toEqual([entry])
    expect(JSON.parse(readFileSync(path + '.bak', 'utf8')).history).toEqual([entry])
    await reopened.dispatch({ type: 'history:remove', id: entry.id })
    expect((await reopened.dispatch({ type: 'history:restore', entry })).history).toEqual([entry])
    const next = { ...entry, at: now, episode: 3, position: 12 }
    await reopened.dispatch({ type: 'history:record', entry: next })
    expect(new UserStore(path).get().history).toEqual([next])
  } finally { clock.mockRestore(); rmSync(dir, { recursive: true, force: true }) }
})

it('keeps the same progress winner and catalogue when a stale save joins a pending desktop write', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'panda-history-'))
  const path = join(dir, 'user.json')
  try {
    const store = new UserStore(path)
    const catalogue = { title: '请记住我的名字', year: 2026 }
    const id = 'vod-' + sha256Hex(catalogue.title + '\n2026').slice(0, 24)
    const entry = { id, episode: 4, position: 17, duration: 30, at: Date.now() }
    const pending = store.dispatch({ type: 'history:record', entry })
    const stale = store.dispatch({ type: 'history:record', entry: { ...entry, position: 0, catalogue } })
    await store.flush()
    await Promise.all([pending, stale])
    expect(new UserStore(path).get().history).toEqual([{ ...entry, catalogue }])
  } finally { rmSync(dir, { recursive: true, force: true }) }
})

it('merges adjacent progress writes and keeps the committed backup across ordered changes', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'panda-history-'))
  const path = join(dir, 'user.json')
  try {
    const store = new UserStore(path)
    await store.dispatch({ type: 'favorite', id: 'db-1' })
    const entry = { id: 'db-42', episode: 2, position: 5, duration: 180, at: Date.now() }
    const first = store.dispatch({ type: 'history:record', entry })
    const second = store.dispatch({ type: 'history:record', entry: { ...entry, position: 8 } })
    await store.flush()
    expect((await first).history[0]?.position).toBe(8)
    expect((await second).history[0]?.position).toBe(8)
    expect(JSON.parse(readFileSync(path + '.bak', 'utf8')).history).toEqual([])
    await store.dispatch({ type: 'favorite:remove', id: 'db-1' })
    expect(new UserStore(path).get()).toMatchObject({ favorites: [], history: [{ position: 8 }] })
    expect(JSON.parse(readFileSync(path + '.bak', 'utf8')).favorites).toEqual(['db-1'])
  } finally { rmSync(dir, { recursive: true, force: true }) }
})
