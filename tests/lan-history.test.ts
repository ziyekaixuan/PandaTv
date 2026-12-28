import { createConnection, createServer } from 'node:net'
import { once } from 'node:events'
import { describe, expect, it } from 'vitest'
import { exchangeHistory, onLink } from '../src/main/lan-history'
import { historyExchange } from '../src/shared/lan-history'
import { initialUserState, parseUserState, reduceUser } from '../src/shared/user-state'
import type { HistoryEntry } from '../src/contract/types'
import { DoubanDataSource } from '../src/main/data/douban'
import { sha256Hex } from '../src/shared/hash'
import { catalogueHint } from '../src/renderer/player-model'
import { catalogueCredits, normalizedTitle } from '../src/shared/playback-rules'

const episode = (id: string, at: number, number = 1): HistoryEntry =>
  ({ id, at, episode: number, duration: 30, position: 2.5, episodeKey: 'b'.repeat(64) })

function device(...history: HistoryEntry[]) {
  let state = initialUserState()
  state.settings.lanHistory = true
  state.searches = ['private']
  state.history = history
  const get = () => state
  const exchange = historyExchange(get, async action => state = reduceUser(state, action))
  return { exchange, get }
}

describe('LAN viewing history', () => {
  it('sends the valid rows from a clock-corrected snapshot in requests and replies', async () => {
    const valid = episode('db-1', Date.now())
    const future = episode('db-2', valid.at + 7_200_000)
    const fractional = episode('db-3', 10.5)
    const local = device(future, valid, fractional)
    const remote = device()
    await remote.exchange(await local.exchange())
    expect(remote.get().history).toEqual([valid])
    expect(JSON.parse(await local.exchange('[]'))).toEqual([valid])
    expect(local.get().history).toEqual([future, valid, fractional])
  })

  it('rechecks a synced db- fallback against independent listings before restoring the series', async () => {
    const id = 'db-42', title = '在途'
    const sources = ['one', 'two'].map((key, priority) => ({
      key, name: key, priority, enabled: true, api: 'https://' + key + '.example.org/vod', adPaths: [], fingerprints: [],
    }))
    let listedId = 42
    const findCredits = (query: string) => catalogueCredits(sources, query, async () => JSON.stringify({ list: [{
      vod_name: title, vod_year: '2026', vod_douban_id: listedId, type_name: '国产剧', vod_class: '剧情,同性', vod_actor: '甲甲',
    }] }))
    let filtered = false
    const options = { imageUrl: (url: string) => url, findCredits, onWarning: () => {}, fetch: async (input: unknown) => {
      const path = new URL(String(input)).pathname
      if (path.endsWith('/search/movie')) return Response.json({ items: [] })
      if (path.endsWith('/subject_suggest')) return Response.json([])
      if (filtered && path.endsWith('/tv/42')) return Response.json({ id: '42', title, type: 'tv', genres: ['情色'] })
      return new Response('{}', { status: 403 })
    } }
    const sender = new DoubanDataSource(options)
    const [item] = (await sender.searchResults(title, findCredits)).items
    const catalogue = catalogueHint(item)
    expect(catalogue).toEqual({ title, year: 2026, catalogueFallback: true, hideFromRecommendations: true })
    const remote = device()
    await remote.exchange(await device({ ...episode(id, 100), catalogue }).exchange())
    const state = parseUserState(JSON.stringify(remote.get()))
    const cold = () => new DoubanDataSource({ ...options, historyListing: () => state.history[0]?.catalogue })
    const data = cold()
    expect(await data.byIds([id])).toMatchObject([{ id, title, year: 2026, hideFromRecommendations: true }])
    expect(await data.detail(id)).toMatchObject({ id, title })
    listedId = 43
    await expect(cold().subject(id)).rejects.toThrow()
    listedId = 42
    filtered = true
    await expect(cold().subject(id)).rejects.toThrow()
  })

  it('repairs a newer ID-only row from a legacy sender and resolves it after a cold restart', async () => {
    const catalogue = { title: '请记住我的名字', year: 2026 }
    const id = 'vod-' + sha256Hex(catalogue.title + '\n2026').slice(0, 24)
    const sender = device(episode(id, 100))
    const legacy = historyExchange(sender.get, async () => sender.get(), async () => ({
      ...catalogue, url: 'private', poster: 'private', cast: ['private'],
    }))
    const current = episode(id, 300, 4)
    const receiver = device(current)
    receiver.get().favorites = [id]
    const reply = await receiver.exchange(await legacy())
    expect(JSON.parse(reply)).toEqual([{ ...current, catalogue }])
    await receiver.exchange(JSON.stringify([episode(id, 400, 5)]))
    const state = parseUserState(JSON.stringify(receiver.get()))
    expect(state.history[0]).toEqual({ ...episode(id, 400, 5), catalogue })
    const cold = new DoubanDataSource({ imageUrl: url => url,
      historyListing: id => state.history.find(row => row.id === id)?.catalogue,
      fetch: async () => { throw Error('Unexpected request') } })
    expect(await cold.byIds([id])).toMatchObject([{ id, type: 'tv', ...catalogue }])
    expect(await cold.detail(id)).toMatchObject(catalogue)
    const cleared = reduceUser(receiver.get(), { type: 'history:clear' })
    expect(cleared.favoriteListings).toEqual({ [id]: catalogue })
    await sender.exchange(reply)
    expect(sender.get().favorites).toEqual([])
    const wrong = device()
    for (const bad of [{ ...catalogue, year: 2025 }, { ...catalogue, title: '别的片名' }]) {
      const data = await wrong.exchange(JSON.stringify([{ ...current, catalogue: bad }]))
      expect(JSON.parse(data)).toEqual([current])
    }
  })

  it('ignores an old queued save after a sync but allows a later rewind and explicit undo', async () => {
    const old = episode('db-1', 100)
    const remote = { ...old, position: 17, at: 200 }
    const local = device(old)
    await local.exchange(JSON.stringify([remote]))
    const synced = local.get()
    expect(reduceUser(synced, { type: 'history:record', entry: old })).toBe(synced)
    expect(reduceUser(synced, { type: 'history:record', entry: { ...old, at: remote.at } })).toBe(synced)
    expect(reduceUser(synced, { type: 'history:record', entry: { ...old, at: 300 } }).history[0].position).toBe(2.5)
    expect(reduceUser(synced, { type: 'history:restore', entry: old }).history).toEqual([old])
  })

  it('sends a missing history title from favorites before checking the cache, without sharing favorites', async () => {
    const catalogue = { title: '请记住我的名字', year: 2026, hideFromRecommendations: true as const }
    const id = 'vod-' + sha256Hex(catalogue.title + '\n2026').slice(0, 24)
    const sender = device(episode(id, 100))
    const other = 'db-77'
    sender.get().favorites = [id, other]
    sender.get().favoriteListings = { [id]: catalogue, [other]: { title: '仅收藏', year: 2026, catalogueFallback: true } }
    const reopened = parseUserState(JSON.stringify(sender.get()))
    const reads: string[] = []
    const exchange = historyExchange(() => reopened, async action => reduceUser(reopened, action), async key => { reads.push(key) })
    const receiver = device()
    await receiver.exchange(await exchange())
    expect(JSON.parse(await exchange('[]'))).toEqual([{ ...episode(id, 100), catalogue }])
    expect(reads).toEqual([])
    expect(receiver.get().favorites).toEqual([])
    expect(receiver.get().history).toEqual([{ ...episode(id, 100), catalogue }])
    expect(reopened.history[0].catalogue).toBeUndefined()
    const cold = new DoubanDataSource({ imageUrl: url => url,
      historyListing: key => receiver.get().history.find(row => row.id === key)?.catalogue,
      fetch: async () => { throw Error('Unexpected request') } })
    expect(await cold.byIds([id])).toMatchObject([{ id, ...catalogue }])
  })

  it('fits merged snapshots to the UTF-8 limit while keeping all progress and prioritizing unknown listings', async () => {
    const limit = 3 * 1024 * 1024
    const rows = (start: number) => Array.from({ length: 2000 }, (_, i) => {
      const n = start - i
      const title = '中文剧名'.repeat(55) + '"' + n
      const id = 'vod-' + sha256Hex(normalizedTitle(title) + '\n2026').slice(0, 24)
      return { ...episode(id, n), catalogue: { title, year: 2026 } }
    })
    const newer = rows(4000), older = rows(2000)
    const client = device(...newer), server = device(...older)
    const request = await client.exchange()
    const reply = await server.exchange(request)
    expect(Buffer.byteLength(reply)).toBeLessThanOrEqual(limit)
    await client.exchange(reply)
    expect(client.get().history).toEqual([...newer, ...older])
    expect(server.get().history).toEqual(client.get().history)
    const packet = await server.exchange()
    expect(Buffer.byteLength(packet)).toBeLessThanOrEqual(limit)
    const cold = device()
    await cold.exchange(packet)
    expect(cold.get().history).toHaveLength(4000)
    expect(cold.get().history[0]).toEqual(newer[0])
    expect(cold.get().history.at(-1)).toEqual(episode(older.at(-1)!.id, 1))
    expect(server.get().history.at(-1)).toEqual(older.at(-1))
    const oversized = JSON.stringify(server.get().history)
    expect(oversized.length).toBeLessThan(limit)
    await expect(device().exchange(oversized)).rejects.toThrow('INVALID_INPUT')
  })

  it('requires opt-in, including when opening a legacy file, and ignores other user data', async () => {
    const state = parseUserState(JSON.stringify(initialUserState()))
    expect(state.settings.lanHistory).toBeFalsy()
    expect(() => reduceUser(state, { type: 'history:merge', entries: [] })).toThrow()
    const local = device()
    const item = episode('db-12', 20)
    const copy = await local.exchange(JSON.stringify([{ ...item, url: 'private', settings: {} }]))
    expect(JSON.parse(copy)).toEqual([item])
    expect(local.get().history).toEqual([item])
    expect(parseUserState(JSON.stringify(local.get())).settings.lanHistory).toBe(true)
    local.get().settings.lanHistory = false
    await expect(local.exchange()).rejects.toThrow()
    await expect(local.exchange('[]')).rejects.toThrow()
  })

  it('rejects invalid batches atomically and ignores stale or repeated progress', async () => {
    const valid = episode('db-1', 10)
    const local = device(valid)
    const before = local.get()
    for (const invalid of [{ at: Date.now() + 120000 }, { episode: 1.5 }, { id: 'bogus' },
      { episodeKey: 'url' }, { position: 31 }, { at: 10.5 }]) {
      await expect(local.exchange(JSON.stringify([episode('db-2', 12), { ...valid, ...invalid }]))).rejects.toThrow()
    }
    await expect(local.exchange(JSON.stringify(Array(10001).fill(valid)))).rejects.toThrow()
    await local.exchange(JSON.stringify([valid, episode('db-1', 1, 5)]))
    expect(local.get()).toBe(before)
    expect(local.get().history).toEqual([valid])
    for (const host of ['127.0.0.1', '169.254.0.1', '8.8.8.8', 'example.org', '::1']) expect(onLink(host)).toBe(false)
  })

  it('resolves equal timestamps identically regardless of arrival order', async () => {
    const a = episode('vod-' + '1'.repeat(24), 10)
    const b = { ...a, episodeKey: 'c'.repeat(64) }
    const local = device(a)
    const other = device(b)
    await Promise.all([local.exchange(JSON.stringify([b])), other.exchange(JSON.stringify([a]))])
    expect(local.get().history).toEqual([b])
    expect(other.get().history).toEqual([b])
  })

  it('merges both ways over a TCP connection and keeps a more recent rewatch', async () => {
    const rewatch = episode('db-1', 300)
    const another = episode('db-2', 200)
    const tv = device(episode('db-1', 100, 12), another)
    const phone = device(rewatch)
    const server = createServer()
    server.listen(0, '127.0.0.1')
    await once(server, 'listening')
    try {
      const address = server.address()
      if (!address || typeof address === 'string') throw new Error('Expected TCP address')
      const remote = once(server, 'connection')
      const client = createConnection(address.port, '127.0.0.1')
      const [socket] = await remote
      await Promise.all([
        exchangeHistory(socket, false, tv.exchange),
        exchangeHistory(client, true, phone.exchange),
      ])
      expect(tv.get().history).toEqual([rewatch, another])
      expect(phone.get().history).toEqual(tv.get().history)
    } finally { server.close() }
  })
})
