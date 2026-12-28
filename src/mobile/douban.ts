import type { CatalogueIdentity, ChannelFilters, ChannelQuery, HomeFeed, MediaItem, MediaType, Page } from '../contract/types'
import { t } from '../contract/copy'
import { SEARCH_QUERY_MAX } from '../contract/constants'
import { dataCopy } from '../copy.extra'
import type { Credit, Detail, LibraryPage, PersonInfo, SearchResults } from '../shared/api'
import { TitleSearchIndex, initialQuery, searchTopics, suggestedSubjectIds, type InitialsDictionary } from '../shared/title-search'
import { DataError } from '../main/data/errors'
import { librarySlice, mergeRecord, optionalRecommendations, parseSubject, readLibrary, readListedSubject, recommendedItems, restoreRecord, type CatalogRecord } from '../main/data/catalog'
import { searchPages, searchResponse, uniqueTitles, type SearchRows } from '../main/data/search'
import { filmographySearch, missingMetadata, personProfile, personWorkPage, recoverSeries, suggestedPeople, worksResponse, type FindCredits, type ReadFilmography } from '../main/data/filmography'
import { hotQueries, loadHotSearches } from '../main/data/hot-search'
import {
  isCatalogueId,
  landscapePhoto,
  list,
  mediaKey,
  normalize,
  personId,
  positive,
  principalCredits,
  requiredArray,
  row,
  subjectId,
  text,
  type DoubanKind,
  type Normalized,
} from '../main/data/normalize'
import { GENRES, LANES, REGIONS, yearChoices } from '../main/data/taxonomy'
import { CHANNEL_FALLBACK_COLLECTIONS, PAGE_SIZE, channelCursor, channelRows, fallbackItems, nextChannelCursor } from '../main/data/channel'
import { proxyFetch, proxyImageUrl, storageRead, storageWrite } from './native-bridge'
import { jsonBytes, MemoryCache } from './memory-cache'
import { checkAbort, consume } from './cancellation'

const BASE = 'https://m.douban.com/rexxar/api/v2'
const LIST_TTL = 10 * 60_000
const DETAIL_TTL = 24 * 60 * 60_000
const SEARCH_TTL = 2 * 60_000
const PAGE_TARGET = 18
const PAGE_ROUNDS = 4
const LEAD_ACTORS = 6
const TYPES: MediaType[] = ['tv', 'movie', 'variety', 'anime', 'doc']
const HOME_LISTS = ['tv', 'movies', 'variety', 'anime', 'doc', 'tvRank', 'movieRank', 'animeRank'] as const
type HomePart = (typeof HOME_LISTS)[number]
type HomeLists = Record<HomePart, MediaItem[]>
const HOME_SHELVES: HomePart[][] = [['tv'], ['tvRank', 'movieRank', 'animeRank'], ['movies'], ['variety'], ['anime'], ['doc']]

const DOUBAN_HEADERS: Record<string, string> = {
  Accept: 'application/json, text/plain, */*',
  Referer: 'https://m.douban.com/movie/',
  'User-Agent':
    'Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1',
}

const endpoint = (path: string, params: Record<string, string | number> = {}) =>
  `${BASE}/${path}${Object.keys(params).length ? `?${new URLSearchParams(Object.entries(params).map(([k, v]) => [k, String(v)]))}` : ''}`

interface Flight {
  task: Promise<unknown>
  controller: AbortController
  readers: number
  done: boolean
}

export class MobileDoubanService {
  private readonly cache = new MemoryCache<unknown>(250, 8 * 1024 * 1024)
  private readonly flights = new Map<string, Flight>()
  private readonly detailFlights = new Map<string, Promise<Detail>>()
  private readonly store = new MemoryCache<CatalogRecord>(600, 4 * 1024 * 1024)
  private readonly homeListeners = new Set<(feed: HomeFeed) => void>()
  private readonly libraryControllers = new Map<string, AbortController>()
  private homeLists?: { at: number; lists: HomeLists }
  private homeFlight?: { top: Promise<void>; all: Promise<void>; shown: () => HomeFeed }
  private titleIndexFlight?: Promise<TitleSearchIndex>
  private storeSaveTimer?: ReturnType<typeof setTimeout>
  private readonly ready: Promise<void>

  constructor(private historyListing?: (id: string) => Promise<CatalogueIdentity | undefined>, private findCredits?: FindCredits) {
    this.ready = this.hydrate()
  }

  private async hydrate(): Promise<void> {
    try {
      const rawMeta = await storageRead('meta-store')
      if (rawMeta) {
        const parsed: unknown = JSON.parse(rawMeta)
        if (Array.isArray(parsed)) {
          for (const raw of parsed.slice(0, 600).reverse()) {
            const rec = restoreRecord(raw)
            if (rec) this.store.set(rec.item.id, rec, jsonBytes(rec))
          }
        }
      }
    } catch {
      /* Ignore unreadable cache. */
    }
    try {
      const rawHome = await storageRead('home-v1')
      if (rawHome) {
        const saved = row(JSON.parse(rawHome))
        const at = positive(saved.at)
        if (saved.version === 1 && at) {
          const lists = {} as HomeLists
          let ok = true
          for (const name of HOME_LISTS) {
            const ids = row(saved.lists)[name]
            if (!Array.isArray(ids)) { ok = false; break }
            const items = ids
              .filter((id): id is string => typeof id === 'string')
              .slice(0, 14)
              .flatMap(id => this.store.get(id)?.item ?? [])
            if (items.length * 2 < ids.length) { ok = false; break }
            lists[name] = items
          }
          if (ok && HOME_LISTS.some(n => lists[n].length)) {
            this.homeLists = { at: at > Date.now() ? 0 : at, lists }
          }
        }
      }
    } catch {
      /* Ignore unreadable home cache. */
    }
  }

  private scheduleStoreSave(): void {
    if (this.storeSaveTimer) return
    this.storeSaveTimer = setTimeout(() => {
      this.storeSaveTimer = undefined
      const items = this.store.values().sort((a, b) => b.updatedAt - a.updatedAt)
      void storageWrite('meta-store', JSON.stringify(items)).catch(() => {})
    }, 1500)
  }

  private async fetchJson<T>(url: string, ttl: number, validate: (value: unknown) => T, signal?: AbortSignal): Promise<T> {
    checkAbort(signal)
    const cached = this.cache.get(url)
    if (cached !== undefined) return cached as T
    let flight = this.flights.get(url)
    if (!flight || flight.controller.signal.aborted) {
      const controller = new AbortController()
      const created: Flight = {
        controller, readers: 0, done: false,
        task: this.requestJson(url, ttl, validate, controller.signal).finally(() => {
          created.done = true
          if (this.flights.get(url) === created) this.flights.delete(url)
        }),
      }
      this.flights.set(url, created)
      flight = created
    }
    flight.readers++
    try { return await consume(flight.task as Promise<T>, signal) }
    finally { if (--flight.readers === 0 && !flight.done) flight.controller.abort() }
  }

  private async requestJson<T>(url: string, ttl: number, validate: (value: unknown) => T, signal: AbortSignal): Promise<T> {
      let lastErr: unknown
      for (let attempt = 0; attempt < 2; attempt++) {
        checkAbort(signal)
        try {
          const res = await proxyFetch(url, {
            method: 'GET',
            headers: DOUBAN_HEADERS,
            timeoutMs: 9500,
            signal,
          })
          if (res.status === 404) throw new DataError('NOT_FOUND', 'Subject not found', false, res.status)
          if (res.status === 429) throw new DataError('RATE_LIMITED', 'Rate limited', true)
          if (res.status >= 500) throw new DataError('UPSTREAM', `Upstream ${res.status}`, true)
          if (res.status < 200 || res.status >= 300) throw new DataError('UPSTREAM', `HTTP ${res.status}`, false, res.status)
          let parsed: unknown
          try {
            parsed = JSON.parse(res.text)
          } catch {
            throw new DataError('INVALID_RESPONSE', 'Invalid JSON from upstream', true)
          }
          const validated = validate(parsed)
          checkAbort(signal)
          if (ttl > 0) this.cache.set(url, validated, jsonBytes(validated), ttl)
          return validated
        } catch (err) {
          lastErr = err
          if (signal.aborted || (err instanceof DataError && !err.retryable)) throw err
          if (attempt === 0) await new Promise(r => setTimeout(r, 450))
        }
      }
      throw lastErr instanceof DataError ? lastErr : new DataError('NETWORK', lastErr instanceof Error ? lastErr.message : 'Network error', true)
  }

  private present(item: MediaItem): MediaItem {
    return {
      ...item,
      poster: proxyImageUrl(item.poster),
      backdrop: proxyImageUrl(item.backdrop),
    }
  }

  private keep(values: Normalized[]): MediaItem[] {
    const kept = values.map(val => {
      const record = mergeRecord(this.store.get(val.item.id), val)
      this.store.set(val.item.id, record, jsonBytes(record))
      return record.item
    })
    if (values.length) this.scheduleStoreSave()
    return kept
  }

  getMetadata(id: string): { kind: DoubanKind; totalEpisodes?: number; aliases?: string[] } | undefined {
    try {
      const rec = this.store.get(mediaKey(id))
      return rec ? { kind: rec.kind, totalEpisodes: rec.totalEpisodes, aliases: rec.aliases } : undefined
    } catch {
      return undefined
    }
  }

  onHome(listener: (feed: HomeFeed) => void): () => void {
    this.homeListeners.add(listener)
    return () => { this.homeListeners.delete(listener) }
  }

  private emitHome(feed: HomeFeed): void {
    for (const listener of this.homeListeners) listener(feed)
  }

  private async readChart(collection: string, count: number): Promise<MediaItem[]> {
    const values = await this.fetchJson(
      endpoint(`subject_collection/${collection}/items`, { start: 0, count }),
      LIST_TTL,
      value => requiredArray(value, 'subject_collection_items'),
    )
    await this.ready
    return this.keep(values.flatMap(value => normalize(value) ?? []))
  }

  private async chartItems(collection: string, count = 10): Promise<MediaItem[]> {
    return recommendedItems(await this.readChart(collection, count), this.store)
  }

  private async enrichHeroBackdrops(items: MediaItem[]): Promise<MediaItem[]> {
    return Promise.all(
      items.map(async (item, index) => {
        if (index >= 2 || item.backdrop) return item
        try {
          const rawId = subjectId(item.id)
          const photos = await this.fetchJson(
            endpoint(`movie/${rawId}/photos`, { count: 8 }),
            DETAIL_TTL,
            value => { requiredArray(value, 'photos'); return value },
          )
          const backdrop = landscapePhoto(photos)
          if (!backdrop) return item
          const updated = { ...item, backdrop }
          const existing = this.store.get(item.id)
          if (existing) {
            const record = { ...existing, item: { ...existing.item, backdrop } }
            this.store.set(item.id, record, jsonBytes(record))
          }
          return updated
        } catch {
          return item
        }
      }),
    )
  }

  private feed(lists: HomeLists, heroMovies: MediaItem[] = lists.movies): HomeFeed {
    const show = (items: MediaItem[]) => recommendedItems(items, this.store).map(item => this.present(item))
    const tv = show(lists.tv)
    const movies = show(lists.movies)
    const featured = heroMovies === lists.movies ? movies : show(heroMovies)
    const hero = [...tv.slice(0, 3), ...featured.slice(0, 2)].filter(it => it.poster || it.backdrop)
    const boards = [
      { title: dataCopy.rankTv, more: '/channel/tv', items: show(lists.tvRank) },
      { title: dataCopy.rankMovie, more: '/channel/movie', items: show(lists.movieRank) },
      { title: dataCopy.rankAnime, more: '/channel/anime', items: show(lists.animeRank) },
    ].filter(board => board.items.length)
    const shelves: HomeFeed['shelves'] = [
      { id: 'continue', kind: 'continue' },
      { id: 'hot-tv', kind: 'poster', title: dataCopy.homeHotTv, more: '/channel/tv', items: tv },
      ...(boards.length ? [{ id: 'rank', kind: 'rank' as const, boards }] : []),
      { id: 'new-movie', kind: 'poster', title: dataCopy.homeNewMovie, more: '/channel/movie', items: movies },
      { id: 'variety', kind: 'wide', title: t.nav.variety, more: '/channel/variety', items: show(lists.variety) },
      { id: 'anime', kind: 'poster', title: t.nav.anime, more: '/channel/anime', items: show(lists.anime) },
      { id: 'doc', kind: 'wide', title: t.nav.doc, more: '/channel/doc', items: show(lists.doc) },
    ]
    return { hero, shelves: shelves.filter(shelf => !('items' in shelf) || shelf.items.length > 0) }
  }

  async home(): Promise<HomeFeed> {
    await this.ready
    const known = this.homeLists
    if (known) {
      if (Date.now() - known.at >= LIST_TTL) this.readHome(known.lists)
      return this.feed(known.lists)
    }
    const read = this.readHome()
    await read.top
    return read.shown()
  }

  private readHome(saved?: HomeLists) {
    if (this.homeFlight) return this.homeFlight
    const hot = (type: MediaType) => this.listChannel(type, { sort: 'hot' }).then(page => page.items.slice(0, 14))
    const top = (collection: string) => this.chartItems(collection).then(items => items.slice(0, 5))

    const reads: Record<HomePart, Promise<MediaItem[]>> = {
      tv: hot('tv'),
      movies: this.chartItems('movie_latest', 20).then(items => this.enrichHeroBackdrops(items.slice(0, 14))),
      tvRank: top('tv_hot'),
      movieRank: top('movie_real_time_hotest'),
      animeRank: top('tv_animation'),
      variety: hot('variety'),
      anime: hot('anime'),
      doc: hot('doc'),
    }

    const lists: Partial<HomeLists> = {}
    const errors = new Map<HomePart, unknown>()
    let revealed = 0
    let answered = false

    const shown = () => {
      const visible = Object.fromEntries(HOME_LISTS.map(name => [name, [] as MediaItem[]])) as HomeLists
      for (const group of HOME_SHELVES.slice(0, revealed)) {
        for (const name of group) visible[name] = lists[name] ?? []
      }
      return this.feed(visible, lists.movies)
    }

    const parts = Object.fromEntries(
      HOME_LISTS.map(name => [
        name,
        reads[name]
          .then(
            items => { lists[name] = items },
            error => { lists[name] = []; errors.set(name, error) },
          )
          .then(() => {
            const before = revealed
            while (revealed < HOME_SHELVES.length && HOME_SHELVES[revealed]!.every(part => part in lists)) revealed++
            if (!saved && answered && revealed > before) this.emitHome(shown())
          }),
      ]),
    ) as Record<HomePart, Promise<void>>

    const topOfPage = Promise.all([parts.tv, parts.movies]).then(() => {
      const error = errors.get('tv') ?? errors.get('movies')
      if (!error || lists.tv?.length || lists.movies?.length) {
        answered = true
        return
      }
      if (this.homeFlight === flight) this.homeFlight = undefined
      throw error
    })
    topOfPage.catch(() => {})

    const all = Promise.all(Object.values(parts))
      .then(() => {
        if (errors.size) return
        const complete = lists as HomeLists
        this.homeLists = { at: Date.now(), lists: complete }
        const body = JSON.stringify({
          version: 1,
          at: this.homeLists.at,
          lists: Object.fromEntries(HOME_LISTS.map(name => [name, complete[name].map(item => item.id)])),
        })
        void storageWrite('home-v1', body).catch(() => {})
        const same = saved && HOME_LISTS.every(name => JSON.stringify(complete[name]) === JSON.stringify(saved[name]))
        if (saved && !same) this.emitHome(this.feed(complete))
      })
      .finally(() => {
        if (this.homeFlight === flight) this.homeFlight = undefined
      })

    const flight = { top: topOfPage, all, shown }
    return (this.homeFlight = flight)
  }

  async filters(type: MediaType): Promise<ChannelFilters> {
    if (!TYPES.includes(type)) throw new DataError('INVALID_INPUT', 'Invalid channel')
    return { genres: [...GENRES[type]], regions: [...REGIONS[type]], years: yearChoices() }
  }

  async channel(type: MediaType, query: ChannelQuery, cursor?: string): Promise<Page<MediaItem>> {
    const page = await this.listChannel(type, query, cursor)
    return { items: page.items.map(item => this.present(item)), next: page.next }
  }

  private async listChannel(type: MediaType, query: ChannelQuery, cursor?: string): Promise<Page<MediaItem>> {
    const state = channelCursor(type, query, cursor)
    const lanes = LANES[type]

    const isDefaultInitial = !cursor && !query.genre && !query.region && !query.year
    const readLane = async (index: number): Promise<Normalized[]> => {
      const lane = lanes[index]!
      const tags = [...new Set([...lane.tags, query.genre, query.region, query.year].filter((x): x is string => Boolean(x)))]
      const response = await this.fetchJson(
        endpoint(`${lane.kind}/recommend`, {
          start: state.offsets[index]!,
          count: PAGE_SIZE,
          sort: { hot: 'U', new: 'R', score: 'S' }[query.sort],
          tags: tags.join(','),
        }),
        LIST_TTL,
        value => { requiredArray(value, 'items'); return row(value) },
      )
      return channelRows(type, query, state, index, response)
    }

    const merged: Normalized[] = []
    const seen = new Set<string>()
    for (let round = 0; round < PAGE_ROUNDS && merged.length < PAGE_TARGET && !state.done.every(Boolean); round++) {
      const open = lanes.map((_, index) => index).filter(index => !state.done[index])
      const results = await Promise.allSettled(open.map(readLane))
      const failed = results.filter(r => r.status === 'rejected')
      const buckets = results.map(r => (r.status === 'fulfilled' ? r.value : []))
      if (failed.length && !merged.length && !buckets.some(b => b.length)) {
        if (isDefaultInitial) {
          for (const collection of CHANNEL_FALLBACK_COLLECTIONS[type][query.sort]) {
            try {
              const rows = await this.readChart(collection, PAGE_SIZE)
              if (rows.length) return { items: recommendedItems(fallbackItems(rows, query.sort), this.store), next: null }
            } catch {
              /* try next fallback */
            }
          }
        }
        throw failed[0]!.reason
      }
      for (let i = 0; i < Math.max(0, ...buckets.map(b => b.length)); i++) {
        for (const bucket of buckets) {
          const value = bucket[i]
          if (value && !seen.has(value.item.id)) { seen.add(value.item.id); merged.push(value) }
        }
      }
      if (failed.length) break
    }

    if (lanes.length > 1 && query.sort === 'score') merged.sort((a, b) => (b.item.score ?? 0) - (a.item.score ?? 0))
    if (lanes.length > 1 && query.sort === 'new') merged.sort((a, b) => (b.item.year ?? 0) - (a.item.year ?? 0))
    await this.ready
    const items = recommendedItems(this.keep(merged), this.store)
    return { items, next: nextChannelCursor(state) }
  }

  private async readSubject(rawId: string, signal?: AbortSignal) {
    await this.ready
    const id = 'db-' + rawId
    const known = this.store.get(id)
    return readListedSubject(known, kind => this.fetchJson(endpoint(`${kind}/${rawId}`), DETAIL_TTL,
      value => parseSubject(value, kind, rawId), signal), signal, async missingTvDetail => {
      const record = await recoverSeries(id, await this.historyListing?.(id), this.findCredits,
        missingTvDetail ? undefined : this.readFilmography, signal)
      if (record) this.keep([record])
      return this.store.get(id)
    })
  }

  async cachedListing(id: string) {
    await this.ready
    return this.store.get(id)?.item
  }

  async subject(id: string, signal?: AbortSignal): Promise<MediaItem> {
    if (isCatalogueId(id)) {
      await this.ready
      checkAbort(signal)
      const record = this.store.get(id)
      if (record) return this.present(record.item)
      const listing = await this.historyListing?.(id)
      checkAbort(signal)
      const restored = listing && normalize({ ...listing, id, type: 'tv' }, 'tv', true)
      if (!restored) throw new DataError('NOT_FOUND', 'Catalogue listing no longer available')
      if (listing.hideFromRecommendations) restored.item.hideFromRecommendations = true
      return this.present(this.keep([restored])[0]!)
    }
    const { record: detail, fromListing } = await this.readSubject(subjectId(id), signal)
    if (fromListing) return this.present(detail.item)
    const item = { ...detail.item, cast: detail.item.cast?.slice(0, LEAD_ACTORS) }
    return this.present(this.keep([{ ...detail, item }])[0]!)
  }

  async detail(id: string): Promise<Detail> {
    if (isCatalogueId(id)) return this.subject(id)
    const rawId = subjectId(id)
    const existing = this.detailFlights.get(rawId)
    if (existing) return existing
    const work = (async () => {
      const { record: detail, portraits = [], fromListing } = await this.readSubject(rawId)
      if (fromListing) return this.present(detail.item)
      const path = `${detail.kind}/${rawId}`
      const [credits, photos] = await Promise.allSettled([
        this.fetchJson(endpoint(`${path}/credits`), DETAIL_TTL, principalCredits),
        this.fetchJson(endpoint(`${path}/photos`, { count: 8 }), DETAIL_TTL, value => { requiredArray(value, 'photos'); return value }),
      ])
      const principal = credits.status === 'fulfilled' ? credits.value : undefined
      const cast = principal?.cast.length ? principal.cast : detail.item.cast?.slice(0, LEAD_ACTORS)
      const enriched = { ...detail.item }
      if (cast?.length) enriched.cast = cast
      if (photos.status === 'fulfilled') enriched.backdrop = landscapePhoto(photos.value)
      const item = this.present(this.keep([{ ...detail, item: enriched }])[0]!)
      if (!principal?.people.length && !portraits.length) return item
      const participants: Credit[] | undefined = principal?.people.length ? principal.people : cast
      const people = participants?.map(person => {
        const actor = portraits.find(entry => person.id ? entry.id === person.id : entry.name === person.name)
        const photo = person.photo ?? actor?.photo
        return {
          ...person,
          id: person.id ?? actor?.id,
          photo: photo ? proxyImageUrl(photo) ?? undefined : undefined,
        }
      })
      return people?.length ? { ...item, people } : item
    })().finally(() => {
      this.detailFlights.delete(rawId)
    })
    this.detailFlights.set(rawId, work)
    return work
  }

  private readonly readFilmography: ReadFilmography = (url, signal, validate) => this.fetchJson(url, SEARCH_TTL, validate, signal)

  async person(id: string): Promise<PersonInfo> {
    const rawId = personId(id)
    const { name, photo } = await this.fetchJson(endpoint(`celebrity/${rawId}`), DETAIL_TTL, personProfile)
    return { id: rawId, name, ...(photo ? { photo: proxyImageUrl(photo) ?? undefined } : {}) }
  }

  async personWorks(id: string, cursor?: string): Promise<Page<MediaItem>> {
    const rawId = personId(id)
    const page = await personWorkPage(rawId, cursor, start =>
      this.fetchJson(endpoint(`celebrity/${rawId}/works`, { start, count: PAGE_SIZE }), LIST_TTL, worksResponse),
      this.readFilmography, (name, signal) => this.searchRows(name, 50, true, 12, signal))
    return { items: this.keep(page.items).map(it => this.present(it)), next: page.next }
  }

  async related(id: string): Promise<MediaItem[]> {
    if (isCatalogueId(id)) return []
    const rawId = subjectId(id)
    await this.ready
    if (!this.store.get(`db-${rawId}`)) await this.subject(rawId)
    const kind = this.store.get(`db-${rawId}`)?.kind ?? 'movie'
    const values = await this.fetchJson(
      endpoint(`${kind}/${rawId}/recommendations`, { count: 14 }),
      LIST_TTL,
      value => requiredArray(value),
    ).catch(optionalRecommendations)
    const items = this.keep(
      values.flatMap(value => normalize(value, kind) ?? []).filter(value => value.item.id !== `db-${rawId}`).slice(0, 14),
    )
    return recommendedItems(items, this.store).map(it => this.present(it))
  }

  async byIds(ids: string[]): Promise<MediaItem[]> {
    return readLibrary(cursor => this.libraryPage(ids, cursor))
  }

  async libraryPage(ids: string[], cursor?: string, request?: string, cachedOnly = false): Promise<LibraryPage> {
    const { chunk, next: nextCursor } = librarySlice(ids, cursor, PAGE_SIZE)
    let controller: AbortController | undefined
    if (request) {
      this.libraryControllers.get(request)?.abort()
      controller = new AbortController()
      this.libraryControllers.set(request, controller)
    }
    const signal = controller?.signal
    const rows = new Array<MediaItem | undefined>(chunk.length)
    const failures: Array<{ id: string; code: string }> = []
    const pending: string[] = []

    let next = 0
    const load = async () => {
      while (next < chunk.length) {
        if (signal?.aborted) return
        const pos = next++
        const id = chunk[pos]!
        const cached = this.store.get(id)
        if (cached) {
          rows[pos] = this.present(cached.item)
        } else if (cachedOnly) {
          pending.push(id)
        } else {
          try {
            rows[pos] = await this.subject(id, signal)
          } catch (error) {
            if (signal?.aborted) return
            failures.push({ id, code: error instanceof DataError ? error.code : 'UPSTREAM' })
          }
        }
      }
    }
    try {
      await this.ready
      await Promise.all(Array.from({ length: Math.min(3, chunk.length) }, load))
    } finally {
      if (request && this.libraryControllers.get(request) === controller) this.libraryControllers.delete(request)
    }
    return {
      items: rows.filter((item): item is MediaItem => Boolean(item)),
      next: nextCursor,
      failures: failures.sort((a, b) => chunk.indexOf(a.id) - chunk.indexOf(b.id)),
      pending,
    }
  }

  cancelLibrary(request: string): void {
    this.libraryControllers.get(request)?.abort()
    this.libraryControllers.delete(request)
  }

  private async loadTitleIndex(): Promise<TitleSearchIndex> {
    if (!this.titleIndexFlight) {
      this.titleIndexFlight = (async () => {
        const [dictRes, titlesRes] = await Promise.all([
          fetch('./resources/search-initials.json'),
          fetch('./resources/search-titles.tsv'),
        ])
        if (!dictRes.ok || !titlesRes.ok) throw new Error('Title search resources unavailable')
        const [dict, titles] = await Promise.all([dictRes.json() as Promise<InitialsDictionary>, titlesRes.text()])
        return new TitleSearchIndex(dict, titles)
      })().catch(err => {
        this.titleIndexFlight = undefined
        throw err
      })
    }
    return this.titleIndexFlight
  }

  private async searchRows(q: string, count: number, paginate: boolean, maxPages = 4, signal?: AbortSignal): Promise<SearchRows> {
    const read = (start: number) => this.fetchJson(endpoint('search/movie', { q, start, count }), SEARCH_TTL, value => {
      requiredArray(value, 'items')
      if (text(row(value).banned)) throw new DataError('UPSTREAM', 'Search query was rejected')
      return row(value)
    }, signal)
    try {
      const first = await read(0)
      return searchPages(first, count, paginate ? read : undefined, maxPages)
    } catch (primaryError) {
      signal?.throwIfAborted()
      if (primaryError instanceof DataError && primaryError.message === 'Search query was rejected') throw primaryError
      const hints = await this.fetchJson(
        `https://movie.douban.com/j/subject_suggest?q=${encodeURIComponent(q)}`,
        SEARCH_TTL,
        value => requiredArray(value),
        signal,
      )
      const people = paginate ? suggestedPeople(hints, q) : []
      const ids = suggestedSubjectIds(hints).slice(0, count)
      const settled = await Promise.allSettled(ids.map(id => this.readSubject(id, signal)))
      const values = settled.flatMap(r => r.status === 'fulfilled' ? [r.value.record] : [])
      const failed = settled.find(r => r.status === 'rejected')
      if (!values.length && failed && !people.length) throw failed.reason
      return { values, warning: failed?.reason ?? primaryError, people }
    }
  }

  async search(query: string): Promise<MediaItem[]> {
    return (await this.searchResults(query)).items
  }

  async searchResults(query: string, suggestions = false, findCredits?: FindCredits, preview?: (results: SearchResults) => void): Promise<SearchResults> {
    const q = query.trim().slice(0, SEARCH_QUERY_MAX)
    if (!q) return { items: [] }
    const index = initialQuery(q) ? await this.loadTitleIndex().catch(() => undefined) : undefined
    const terms = [...new Set([
      q,
      ...(index?.terms(q, suggestions ? 3 : 5) ?? []),
      ...(index?.completeTerms(q, suggestions ? 3 : 5) ?? []),
    ])]
    const count = suggestions ? 8 : 50
    const settled = await Promise.allSettled(terms.map(term => this.searchRows(term, count, !suggestions)))
    const values: Array<{ value: Normalized; score: number }> = []
    let problem: unknown
    for (const [i, result] of settled.entries()) {
      if (result.status === 'rejected') { problem ??= result.reason; continue }
      problem ??= result.value.warning
      const related = searchTopics.has(terms[i])
      for (const value of result.value.values) {
        const score = index?.scoreTitles([value.item.title, value.item.originalTitle, ...(value.aliases ?? [])], q) ?? 0
        if (terms.length === 1 || related || Number.isFinite(score)) values.push({ value, score })
      }
    }
    const ordered = values.sort((a, b) => a.score - b.score).map(entry => entry.value)
    if (suggestions) {
      const items = this.keep(uniqueTitles(ordered).slice(0, 8)).map(it => this.present(it))
      return searchResponse(items, problem)
    }
    if (settled[0]?.status === 'rejected' && !ordered.length && (!findCredits || !missingMetadata(problem))) return searchResponse([], problem)
    await this.ready
    const primary = settled[0]?.status === 'fulfilled' ? settled[0].value : { people: [] }
    const matches = await filmographySearch(q, { ...primary, values: ordered, warning: problem }, this.store.values(),
      this.readFilmography, findCredits, (name, signal) => this.searchRows(name, 50, true, 12, signal),
      preview && (titles => preview(searchResponse(this.keep(titles.slice(0, 200)).map(it => this.present(it)), problem))))
    for (const entry of matches.rejected ?? []) {
      if (this.store.get(entry.item.id) === entry) {
        this.store.delete(entry.item.id)
        this.scheduleStoreSave()
      }
    }
    const items = this.keep(uniqueTitles(matches.values).slice(0, 200)).map(it => this.present(it))
    const result = searchResponse(items, problem ?? matches.warning)
    if (matches.actors) result.actors = matches.actors
    return result
  }

  async suggest(query: string): Promise<MediaItem[]> {
    return (await this.searchResults(query, true)).items
  }

  async titleHints(query: string): Promise<string[]> {
    const q = query.trim()
    if (!initialQuery(q)) return []
    try {
      return (await this.loadTitleIndex()).completeTerms(q)
    } catch {
      return []
    }
  }

  async hotSearches(): Promise<string[]> {
    return loadHotSearches(board =>
      this.fetchJson(`https://top.baidu.com/api/board?platform=wise&tab=${board}`, 15 * 60_000, raw => hotQueries(raw, board)),
    )
  }
}
