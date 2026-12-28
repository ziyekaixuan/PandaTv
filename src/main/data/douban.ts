import type { CatalogueIdentity, ChannelFilters, ChannelQuery, DataSource, HomeFeed, MediaItem, MediaType, Page } from '../../contract/types';
import type { Credit, Detail, LibraryPage, PersonInfo, SearchResults } from '../../shared/api';
import { dataCopy } from '../../copy.extra';
import { t } from '../../contract/copy';
import { SEARCH_QUERY_MAX } from '../../contract/constants';
import { mkdir, readFile, rename, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { DataError, DoubanHttp, type DataWarning } from './http';
import { isCatalogueId, landscapePhoto, list, mediaKey, normalize, personId, positive, principalCredits, requiredArray, row, subjectId, text, type DoubanKind, type Normalized } from './normalize';
import { MetadataStore } from './store';
import { librarySlice, optionalRecommendations, parseSubject, readLibrary, readListedSubject, recommendedItems } from './catalog';
import { searchPages, searchResponse, uniqueTitles, type SearchRows } from './search';
import { filmographySearch, missingMetadata, personProfile, personWorkPage, recoverSeries, suggestedPeople, type FindCredits, type ReadFilmography } from './filmography';
import { GENRES, LANES, REGIONS, yearChoices } from './taxonomy';
import { CHANNEL_FALLBACK_COLLECTIONS, PAGE_SIZE, channelCursor, channelRows, fallbackItems, nextChannelCursor } from './channel';
import { hotQueries, loadHotSearches } from './hot-search';
import { initialQuery, searchTopics, suggestedSubjectIds } from '../../shared/title-search';
import { SearchTitleVocabulary } from './title-search';

const BASE = 'https://m.douban.com/rexxar/api/v2';
const LIST_TTL = 10 * 60_000;
const DETAIL_TTL = 24 * 60 * 60_000;
const SEARCH_TTL = 2 * 60_000;
const HOME_FILE = 'home-v1.json';
const CHANNELS_FILE = 'channels-v1.json';
const HOME_RETRY_MS = [2000, 6000];
const TYPES: MediaType[] = ['tv', 'movie', 'variety', 'anime', 'doc'];
/** A page is filled until it holds this many titles, within a bounded number of upstream pages. */
const PAGE_TARGET = 18;
const PAGE_ROUNDS = 4;
const CHANNEL_FILL_BUDGET_MS = 9000;
const CHANNEL_FAST_ENOUGH_MS = 4500;
const CHANNEL_FAST_ENOUGH_ITEMS = 12;
/**
 * Douban computes a filter combination it has not served recently on demand, and answers in
 * one of two ways: it holds the request until the page is ready, or it returns early with a
 * partial page (the right `total`, fewer than `count` items). Warm pages can also omit 1–7
 * server-filtered or chart items (e.g. 25–29 of 30).
 *
 * Listing requests accept warm near-complete pages immediately, re-read once for short cold
 * pages, and split at most one level (30 → 10) using settled sub-reads while keeping the
 * best partial result instead of discarding valid titles on a timeout or empty slice.
 */
const PARTIAL_REREAD_MS = 800;
const READ_SIZES = [PAGE_SIZE, 10];
/** The field a listing keeps its rows in. */
type Rows = 'items' | 'works';
/** How many of a title's own billing stand in for its leading actors: as many as Douban's principal list holds. */
const LEAD_ACTORS = 6;
class PartialPage extends DataError {
  constructor(readonly rows: number, readonly total: number, readonly response: Record<string, unknown>) {
    super('TIMEOUT', `Listing incomplete: ${rows} of ${total} titles`, true);
  }
}
const wait = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms));
const endpoint = (path: string, params: Record<string, string | number> = {}) => `${BASE}/${path}${Object.keys(params).length ? `?${new URLSearchParams(Object.entries(params).map(([key, value]) => [key, String(value)]))}` : ''}`;

interface SourceOptions {
  historyListing?: (id: string) => CatalogueIdentity | undefined;
  findCredits?: FindCredits;
  imageUrl: (url: string) => string;
  cacheDir?: string;
  fetch?: typeof globalThis.fetch;
  onWarning?: (warning: DataWarning) => void;
  /** Pause before re-reading a partial listing page. */
  partialWaitMs?: number;
  /** Called with a home feed newer than the one `home()` answered with. */
  onHome?: (feed: HomeFeed) => void;
  /** Pauses before reading a failed home shelf again. */
  homeRetryMs?: number[];
  /** Installed resource directory; standalone tools and tests default to the project resources. */
  searchTitlesDir?: string;
  onSearchDiagnostic?: (event: { stage: string; vocabulary?: number; candidates?: number; hints?: number; identities?: number; returned?: number }) => void;
}
const HOME_LISTS = ['tv', 'movies', 'variety', 'anime', 'doc', 'tvRank', 'movieRank', 'animeRank'] as const;
/** The titles the home page is composed from, with upstream image addresses. */
type HomePart = typeof HOME_LISTS[number];
type HomeLists = Record<HomePart, MediaItem[]>;
/** The lists behind each shelf of the home page, in page order. */
const HOME_SHELVES: HomePart[][] = [['tv'], ['tvRank', 'movieRank', 'animeRank'], ['movies'], ['variety'], ['anime'], ['doc']];
const CHANNEL_HOME_PART: Record<MediaType, HomePart> = {
  tv: 'tv', movie: 'movies', variety: 'variety', anime: 'anime', doc: 'doc',
};

export class DoubanDataSource implements Omit<DataSource, 'playback'> {
  private readonly http: DoubanHttp;
  private readonly store: MetadataStore;
  private warnings: DataWarning[] = [];
  private flights = new Map<string, Promise<Detail>>();
  private homeLists?: { at: number; lists: HomeLists };
  private homeFlight?: { top: Promise<void>; all: Promise<void>; shown: () => HomeFeed };
  private homeSave: Promise<void> = Promise.resolve();
  private readonly homeReady: Promise<void>;
  private channelLists = new Map<string, { at: number; items: MediaItem[] }>();
  private channelSave: Promise<void> = Promise.resolve();
  private readonly channelsReady: Promise<void>;
  private readonly searchTitles: SearchTitleVocabulary;
  private readonly fallbackHttp: DoubanHttp;
  private searchFallbackFailure?: { until: number; error: DataError };

  constructor(private options: SourceOptions) {
    this.http = new DoubanHttp({ fetch: options.fetch });
    this.fallbackHttp = new DoubanHttp({ fetch: options.fetch, intervalMs: 1000, burst: 1, maxConcurrent: 2, maxEntries: 64, maxBytes: 2 * 1024 * 1024 });
    this.store = new MetadataStore(options.cacheDir, value => this.warn(value));
    this.searchTitles = new SearchTitleVocabulary(options.searchTitlesDir);
    this.homeReady = this.restoreHome();
    this.channelsReady = this.restoreChannels();
  }

  getWarnings() { return structuredClone(this.warnings); }
  async cachedListing(id: string) {
    await this.store.ready;
    return this.store.get(id)?.item;
  }
  getMetadata(id: string) {
    const record = this.store.get(mediaKey(id));
    return record ? { kind: record.kind, totalEpisodes: record.totalEpisodes, aliases: record.aliases } : undefined;
  }
  async flush() { await Promise.all([this.store.flush(), this.homeSave, this.channelSave]); }
  private warn(value: DataWarning) {
    this.warnings = [...this.warnings.slice(-49), value];
    if (this.options.onWarning) this.options.onWarning(value);
    else console.warn(`[douban] ${value.operation}: ${value.code} (${value.message})`);
  }
  private diagnostic(operation: string, error: unknown) {
    this.warn({ operation, code: error instanceof DataError ? error.code : 'UPSTREAM', message: error instanceof DataError ? error.message : 'Optional metadata unavailable', at: Date.now() });
  }
  private present(it: MediaItem): MediaItem {
    return { ...structuredClone(it), poster: it.poster ? this.options.imageUrl(it.poster) : null, backdrop: it.backdrop ? this.options.imageUrl(it.backdrop) : null };
  }
  /** `count` rows of a listing from `start`; rejects an answer shorter than its own total implies. */
  private page(path: string, params: Record<string, string>, start: number, count: number, field: Rows): Promise<Record<string, unknown>> {
    return this.http.json(endpoint(path, { start, count, ...params }), LIST_TTL, value => {
      const rows = requiredArray(value, field);
      const response = row(value);
      const total = positive(response.total) ?? 0;
      if (rows.length < Math.min(count, total - start)) throw new PartialPage(rows.length, total, response);
      return response;
    }, true);
  }
  /** One page of up to PAGE_SIZE rows from `start`, tolerating Douban warm/cold partial responses. */
  private listing(path: string, params: Record<string, string>, start: number, field: Rows = 'items'): Promise<Record<string, unknown>> {
    const read = async (offset: number, level: number): Promise<Record<string, unknown>> => {
      const size = READ_SIZES[level];
      let firstPartial: PartialPage;
      try { return await this.page(path, params, offset, size, field); } catch (error) {
        if (!(error instanceof PartialPage)) throw error;
        firstPartial = error;
      }
      const expected = Math.min(size, Math.max(0, firstPartial.total - offset));
      // Warm Douban listings regularly omit 1–7 server-filtered/chart cards (e.g. 25–29 of 30);
      // accept near-complete pages immediately without wasting a second request.
      if (firstPartial.rows >= PAGE_TARGET && firstPartial.rows >= Math.ceil(expected * 0.75)) {
        return firstPartial.response;
      }
      // On sub-slices (level > 0), accept any non-empty result directly instead of cascading retries.
      if (level > 0) {
        if (firstPartial.rows > 0) return firstPartial.response;
        throw firstPartial;
      }
      let best = firstPartial;
      await wait(this.options.partialWaitMs ?? PARTIAL_REREAD_MS);
      try { return await this.page(path, params, offset, size, field); } catch (error) {
        if (error instanceof PartialPage) {
          if (error.rows >= best.rows) best = error;
        } else if (best.rows > 0) {
          return best.response;
        } else {
          throw error;
        }
      }
      // Accept usable partial pages (>= 15 of 30 or >= PAGE_TARGET) directly instead of triggering a split storm.
      if (best.rows >= Math.min(expected, PAGE_TARGET) || best.rows >= Math.ceil(expected * 0.5)) {
        return best.response;
      }
      const smaller = READ_SIZES[level + 1];
      if (!smaller) {
        if (best.rows > 0) return best.response;
        throw best;
      }
      const offsets: number[] = [];
      for (let at = offset; at < Math.min(offset + size, best.total); at += smaller) offsets.push(at);
      const settled = await Promise.allSettled(offsets.map(at => read(at, level + 1)));
      const parts = settled.filter((r): r is PromiseFulfilledResult<Record<string, unknown>> => r.status === 'fulfilled').map(r => r.value);
      const mergedRows = parts.flatMap(part => requiredArray(part, field));
      if (mergedRows.length > best.rows && parts.length > 0) {
        return { ...parts[0], count: size, [field]: mergedRows };
      }
      if (best.rows > 0) return best.response;
      const firstErr = settled.find((r): r is PromiseRejectedResult => r.status === 'rejected');
      throw firstErr ? firstErr.reason : best;
    };
    return read(start, 0);
  }
  /** Fetch landscape stills for hero movies whose collection rows only include vertical posters. */
  private async enrichHeroBackdrops(items: MediaItem[]): Promise<MediaItem[]> {
    return Promise.all(items.map(async (item, index) => {
      if (index >= 2 || item.backdrop) return item;
      try {
        const rawId = subjectId(item.id);
        const photos = await this.http.json(
          endpoint(`movie/${rawId}/photos`, { count: 8 }),
          DETAIL_TTL,
          value => { requiredArray(value, 'photos'); return value; },
        );
        const backdrop = landscapePhoto(photos);
        if (!backdrop) return item;
        const updated = { ...item, backdrop };
        const existing = this.store.get(item.id);
        if (existing) this.store.set([{ ...existing, item: { ...existing.item, backdrop } }]);
        return updated;
      } catch {
        return item;
      }
    }));
  }
  /** Stores the records and returns their merged items, image addresses still upstream. */
  private async keep(values: Normalized[]): Promise<MediaItem[]> {
    await this.store.ready;
    this.store.set(values);
    return values.map(value => this.store.get(value.item.id)!.item);
  }
  private async remember(values: Normalized[]) {
    return (await this.keep(values)).map(item => this.present(item));
  }

  /**
   * Ten upstream answers make one home page. Most take 0.2–0.6 s, but any of them takes
   * several seconds now and then (measured 2026-11-16: up to 4 s within three reads, 9 s once),
   * so a page that waits for all ten is as slow as the slowest.
   *
   * A page that was read before is answered from the last read at once: within LIST_TTL as it
   * is, later while a new read runs behind it, which reaches the interface through `onHome` when
   * it differs. The saved page is what Douban answered last time, never a substitute; when the
   * new read fails it stays and the interface is told that it shows saved information.
   *
   * Without a saved page the answer is the top of the page (the featured titles and the first
   * shelf); the shelves below follow through `onHome` in page order as their answers arrive.
   */
  async home(): Promise<HomeFeed> {
    await this.homeReady;
    const known = this.homeLists;
    if (known) {
      if (Date.now() - known.at >= LIST_TTL) this.readHome(known.lists);
      return this.feed(known.lists);
    }
    const read = this.readHome();
    await read.top;
    return read.shown();
  }
  /** One read at a time. `saved` is the page already on screen, which only a complete, different page replaces. */
  private readHome(saved?: HomeLists) {
    if (this.homeFlight) return this.homeFlight;
    const hot = (type: MediaType) => this.listChannel(type, { sort: 'hot' }).then(page => page.items.slice(0, 14));
    const top = (collection: string) => this.chartItems(collection).then(items => items.slice(0, 5));
    // On a first read a shelf below the top whose answer fails is read again, twice at most: a
    // line that drops for a moment would otherwise leave the page without it until it is opened
    // again. The top is not: when it fails the page says so at once and offers to retry, and
    // the shelves stop asking. Behind a saved page nothing is read again either: that page is
    // whole, and the sooner the interface says it shows saved information the better.
    let abandoned = false;
    const again = async (read: () => Promise<MediaItem[]>): Promise<MediaItem[]> => {
      for (const pause of saved ? [] : this.options.homeRetryMs ?? HOME_RETRY_MS) {
        try { return await read(); } catch (error) {
          if (abandoned || !(error instanceof DataError) || !error.retryable) throw error;
          await wait(pause);
          if (abandoned) throw error;
        }
      }
      return read();
    };
    // Asked in the order the page needs them: its top first, the last shelf last.
    const reads: Record<HomePart, Promise<MediaItem[]>> = {
      tv: hot('tv'), movies: this.chartItems('movie_latest', 20).then(items => this.enrichHeroBackdrops(items.slice(0, 14))),
      tvRank: again(() => top('tv_hot')), movieRank: again(() => top('movie_real_time_hotest')), animeRank: again(() => top('tv_animation')),
      variety: again(() => hot('variety')), anime: again(() => hot('anime')), doc: again(() => hot('doc')),
    };
    const lists: Partial<HomeLists> = {};
    const errors = new Map<HomePart, unknown>();
    let revealed = 0, answered = false;
    // Shelves appear from the top down: one whose answer is in waits for those above it, so
    // nothing on screen moves when a shelf arrives.
    const shown = () => {
      const visible = Object.fromEntries(HOME_LISTS.map(name => [name, [] as MediaItem[]])) as HomeLists;
      for (const group of HOME_SHELVES.slice(0, revealed)) for (const name of group) visible[name] = lists[name] ?? [];
      return this.feed(visible, lists.movies);
    };
    const parts = Object.fromEntries(HOME_LISTS.map(name => [name, reads[name].then(items => { lists[name] = items; }, error => { lists[name] = []; errors.set(name, error); }).then(() => {
      const before = revealed;
      while (revealed < HOME_SHELVES.length && HOME_SHELVES[revealed].every(part => part in lists)) revealed++;
      if (!saved && answered && revealed > before) this.options.onHome?.(shown());
    })])) as Record<HomePart, Promise<void>>;
    // Either primary feed can supply the hero while the other shelves arrive.
    const topOfPage = Promise.all([parts.tv, parts.movies]).then(() => {
      const error = errors.get('tv') ?? errors.get('movies');
      if (!error || lists.tv?.length || lists.movies?.length) { answered = true; return; }
      // Asking again starts a new read; this one is not waited for.
      abandoned = true;
      if (this.homeFlight === flight) this.homeFlight = undefined;
      throw error;
    });
    topOfPage.catch(() => { /* Reported to whoever asked for the page. */ });
    const all = Promise.all(Object.values(parts)).then(() => {
      if (errors.size) {
        // A page with a shelf missing is shown as far as it came, but is not the page to keep.
        if (saved) this.warn({ code: 'CACHED', operation: 'home', message: 'Showing the saved home feed; a new one could not be read', at: Date.now() });
        else if (answered) for (const [name, error] of errors) this.diagnostic(`home:${name}`, error);
        return;
      }
      const complete = lists as HomeLists;
      this.homeLists = { at: Date.now(), lists: complete };
      this.saveHome();
      // Compared list by list: the two objects do not hold their lists in the same order.
      const same = saved && HOME_LISTS.every(name => JSON.stringify(complete[name]) === JSON.stringify(saved[name]));
      if (saved && !same) this.options.onHome?.(this.feed(complete));
    }).finally(() => { if (this.homeFlight === flight) this.homeFlight = undefined; });
    const flight = { top: topOfPage, all, shown };
    return this.homeFlight = flight;
  }
  /** `heroMovies` are the films for the featured titles when their own shelf is not shown yet. */
  private feed(lists: HomeLists, heroMovies: MediaItem[] = lists.movies): HomeFeed {
    const show = (items: MediaItem[]) => recommendedItems(items, this.store).map(item => this.present(item));
    const tv = show(lists.tv), movies = show(lists.movies);
    const featured = heroMovies === lists.movies ? movies : show(heroMovies);
    const hero = [...tv.slice(0, 3), ...featured.slice(0, 2)].filter(it => it.poster || it.backdrop);
    const boards = [
      { title: dataCopy.rankTv, more: '/channel/tv', items: show(lists.tvRank) },
      { title: dataCopy.rankMovie, more: '/channel/movie', items: show(lists.movieRank) },
      { title: dataCopy.rankAnime, more: '/channel/anime', items: show(lists.animeRank) },
    ].filter(board => board.items.length);
    const shelves: HomeFeed['shelves'] = [
      { id: 'continue', kind: 'continue' },
      { id: 'hot-tv', kind: 'poster', title: dataCopy.homeHotTv, more: '/channel/tv', items: tv },
      ...(boards.length ? [{ id: 'rank', kind: 'rank' as const, boards }] : []),
      { id: 'new-movie', kind: 'poster', title: dataCopy.homeNewMovie, more: '/channel/movie', items: movies },
      { id: 'variety', kind: 'wide', title: t.nav.variety, more: '/channel/variety', items: show(lists.variety) },
      { id: 'anime', kind: 'poster', title: t.nav.anime, more: '/channel/anime', items: show(lists.anime) },
      { id: 'doc', kind: 'wide', title: t.nav.doc, more: '/channel/doc', items: show(lists.doc) },
    ];
    // A shelf without titles (not read yet, or unreadable) is left out, never shown empty.
    return { hero, shelves: shelves.filter(shelf => !('items' in shelf) || shelf.items.length > 0) };
  }
  /** The saved page names its titles only; their records live in the metadata store. */
  private saveHome() {
    const directory = this.options.cacheDir, known = this.homeLists;
    if (!directory || !known) return;
    const body = JSON.stringify({ version: 1, at: known.at, lists: Object.fromEntries(HOME_LISTS.map(name => [name, known.lists[name].map(item => item.id)])) });
    this.homeSave = this.homeSave.then(async () => {
      await mkdir(directory, { recursive: true });
      const path = join(directory, HOME_FILE);
      await writeFile(`${path}.${process.pid}.tmp`, body, 'utf8');
      await rename(`${path}.${process.pid}.tmp`, path);
    }).catch(() => this.warn({ code: 'STORAGE', operation: 'home:save', message: 'Home feed could not be saved', at: Date.now() }));
  }
  /** A saved page that cannot be read, or most of whose titles are gone, is simply not used. */
  private async restoreHome() {
    if (!this.options.cacheDir) return;
    try {
      const saved = row(JSON.parse(await readFile(join(this.options.cacheDir, HOME_FILE), 'utf8')));
      const at = positive(saved.at);
      if (saved.version !== 1 || !at) return;
      await this.store.ready;
      const lists = {} as HomeLists;
      for (const name of HOME_LISTS) {
        const source = row(saved.lists)[name];
        if (!Array.isArray(source)) return;
        const ids = source.filter((id): id is string => typeof id === 'string').slice(0, 14);
        const items = ids.flatMap(id => this.store.get(id)?.item ?? []);
        if (items.length * 2 < ids.length) return;
        lists[name] = items;
      }
      if (!HOME_LISTS.some(name => lists[name].length)) return;
      // A time ahead of the clock says nothing about age: read anew behind it.
      this.homeLists = { at: at > Date.now() ? 0 : at, lists };
    } catch { /* No saved page: the first read answers. */ }
  }

  private async readChart(collection: string, count: number): Promise<MediaItem[]> {
    const values = await this.http.json(endpoint(`subject_collection/${collection}/items`, { start: 0, count }), LIST_TTL, value => requiredArray(value, 'subject_collection_items'));
    return this.keep(values.flatMap(value => normalize(value) ?? []));
  }
  private async chartItems(collection: string, count = 10): Promise<MediaItem[]> {
    return recommendedItems(await this.readChart(collection, count), this.store);
  }
  private saveChannels() {
    const directory = this.options.cacheDir;
    if (!directory || !this.channelLists.size) return;
    const entries: Record<string, { at: number; ids: string[] }> = {};
    for (const [key, entry] of this.channelLists) entries[key] = { at: entry.at, ids: entry.items.slice(0, PAGE_SIZE).map(item => item.id) };
    const body = JSON.stringify({ version: 1, channels: entries });
    this.channelSave = this.channelSave.then(async () => {
      await mkdir(directory, { recursive: true });
      const path = join(directory, CHANNELS_FILE);
      await writeFile(`${path}.${process.pid}.tmp`, body, 'utf8');
      await rename(`${path}.${process.pid}.tmp`, path);
    }).catch(() => this.warn({ code: 'STORAGE', operation: 'channel:save', message: 'Channel cache could not be saved', at: Date.now() }));
  }
  private async restoreChannels() {
    if (!this.options.cacheDir) return;
    try {
      const saved = row(JSON.parse(await readFile(join(this.options.cacheDir, CHANNELS_FILE), 'utf8')));
      if (saved.version !== 1) return;
      await this.store.ready;
      const raw = row(saved.channels);
      for (const [key, entry] of Object.entries(raw)) {
        const obj = row(entry);
        const at = positive(obj.at) ?? 0;
        const ids = Array.isArray(obj.ids) ? obj.ids.filter((id): id is string => typeof id === 'string').slice(0, PAGE_SIZE) : [];
        const items = ids.flatMap(id => this.store.get(id)?.item ?? []);
        if (items.length && items.length * 2 >= ids.length) this.channelLists.set(key, { at: at > Date.now() ? 0 : at, items });
      }
    } catch { /* No saved channel cache yet. */ }
  }
  private async channelFallback(type: MediaType, sort: ChannelQuery['sort']): Promise<Page<MediaItem> | undefined> {
    const collections = CHANNEL_FALLBACK_COLLECTIONS[type][sort];
    for (const collection of collections) {
      try {
        const rows = await this.readChart(collection, PAGE_SIZE);
        if (rows.length) {
          const items = fallbackItems(rows, sort);
          this.channelLists.set(`${type}:${sort}`, { at: Date.now(), items });
          this.saveChannels();
          this.warn({ code: 'PARTIAL', operation: `channel:${type}:fallback`, message: `Serving ${collection} while recommend endpoint is slow`, at: Date.now() });
          return { items: recommendedItems(items, this.store), next: null };
        }
      } catch { /* Try next fallback collection or cached list. */ }
    }
    await Promise.all([this.channelsReady, this.homeReady]);
    const cached = this.channelLists.get(`${type}:${sort}`)?.items
      ?? (sort === 'hot' ? this.homeLists?.lists[CHANNEL_HOME_PART[type]] : undefined);
    if (cached?.length) {
      this.warn({ code: 'CACHED', operation: `channel:${type}:cached`, message: 'Showing saved channel titles while upstream is slow', at: Date.now() });
      return { items: recommendedItems(cached, this.store), next: null };
    }
    return undefined;
  }

  async filters(type: MediaType): Promise<ChannelFilters> {
    if (!TYPES.includes(type)) throw new DataError('INVALID_INPUT', 'Invalid channel');
    return { genres: [...GENRES[type]], regions: [...REGIONS[type]], years: yearChoices() };
  }

  async channel(type: MediaType, query: ChannelQuery, cursor?: string): Promise<Page<MediaItem>> {
    const page = await this.listChannel(type, query, cursor);
    return { items: page.items.map(item => this.present(item)), next: page.next };
  }
  private async listChannel(type: MediaType, query: ChannelQuery, cursor?: string): Promise<Page<MediaItem>> {
    const state = channelCursor(type, query, cursor);
    const lanes = LANES[type];
    const isDefaultInitial = !cursor && !query.genre && !query.region && !query.year;
    const readLane = async (index: number): Promise<Normalized[]> => {
      const lane = lanes[index];
      const tags = [...new Set([...lane.tags, query.genre, query.region, query.year].filter((x): x is string => Boolean(x)))];
      const response = await this.listing(`${lane.kind}/recommend`, { sort: { hot: 'U', new: 'R', score: 'S' }[query.sort], tags: tags.join(',') }, state.offsets[index]);
      return channelRows(type, query, state, index, response);
    };
    const startedAt = Date.now();
    const merged: Normalized[] = [];
    const seen = new Set<string>();
    for (let round = 0; round < PAGE_ROUNDS && merged.length < PAGE_TARGET && !state.done.every(Boolean); round++) {
      if (round > 0 && merged.length > 0) {
        const elapsed = Date.now() - startedAt;
        if (elapsed >= CHANNEL_FILL_BUDGET_MS || (merged.length >= CHANNEL_FAST_ENOUGH_ITEMS && elapsed >= CHANNEL_FAST_ENOUGH_MS)) break;
      }
      const open = lanes.map((_, index) => index).filter(index => !state.done[index]);
      const results = await Promise.allSettled(open.map(readLane));
      const failed = results.filter(result => result.status === 'rejected');
      const buckets = results.map(result => result.status === 'fulfilled' ? result.value : []);
      // A lane failing with nothing to show is an error, never an empty channel.
      if (failed.length && !merged.length && !buckets.some(bucket => bucket.length)) {
        const reason = failed[0].reason;
        if (isDefaultInitial && reason instanceof DataError && reason.retryable) {
          const fallback = await this.channelFallback(type, query.sort);
          if (fallback) return fallback;
        }
        throw reason;
      }
      results.forEach((result, i) => { if (result.status === 'rejected') this.diagnostic(`channel:${type}:${lanes[open[i]].kind}`, result.reason); });
      for (let i = 0; i < Math.max(0, ...buckets.map(x => x.length)); i++) for (const bucket of buckets) {
        const value = bucket[i];
        if (value && !seen.has(value.item.id)) { seen.add(value.item.id); merged.push(value); }
      }
      if (failed.length) break;
    }
    if (lanes.length > 1 && query.sort === 'score') merged.sort((a, b) => (b.item.score ?? 0) - (a.item.score ?? 0));
    if (lanes.length > 1 && query.sort === 'new') merged.sort((a, b) => (b.item.year ?? 0) - (a.item.year ?? 0));
    const items = await this.keep(merged);
    if (isDefaultInitial && items.length) {
      this.channelLists.set(`${type}:${query.sort}`, { at: Date.now(), items });
      this.saveChannels();
    }
    return { items: recommendedItems(items, this.store), next: nextChannelCursor(state) };
  }

  async detail(id: string): Promise<Detail> {
    if (isCatalogueId(id)) return this.subject(id);
    const rawId = subjectId(id);
    const existing = this.flights.get(rawId);
    if (existing) return existing;
    const work = this.loadDetail(rawId).finally(() => this.flights.delete(rawId));
    this.flights.set(rawId, work);
    return work;
  }
  /**
   * A title names everyone who worked on it: up to 96 people on the 45 titles measured
   * (docs/evidence/people-audit.json), and its full list (`celebrities`) can answer with a
   * different part of itself on the next read. What its page shows is the short list Douban
   * chose for it (`credits`): the same eight people at most on every read, with their photos.
   * The page shows those and nobody else.
   */
  private async readSubject(rawId: string, signal?: AbortSignal) {
    await this.store.ready;
    const id = 'db-' + rawId;
    const known = this.store.get(id);
    const result = await readListedSubject(known, kind => this.http.json(endpoint(`${kind}/${rawId}`), DETAIL_TTL,
      value => parseSubject(value, kind, rawId), false, DETAIL_TTL, signal), signal, async missingTvDetail => {
      const record = await recoverSeries(id, this.options.historyListing?.(id), this.options.findCredits,
        missingTvDetail ? undefined : this.readFilmography, signal);
      if (record) this.store.set([record]);
      return this.store.get(id);
    });
    if (result.fromListing) this.warn({ code: 'CACHED', operation: 'subject:' + rawId, message: 'Showing saved metadata', at: Date.now() });
    return result;
  }
  async subject(id: string, signal?: AbortSignal): Promise<MediaItem> {
    if (isCatalogueId(id)) {
      await this.store.ready;
      signal?.throwIfAborted();
      const record = this.store.get(id);
      if (record) return this.present(record.item);
      const listing = this.options.historyListing?.(id);
      const restored = listing && normalize({ ...listing, id, type: 'tv' }, 'tv', true);
      if (!restored) throw new DataError('NOT_FOUND', 'Catalogue listing no longer available');
      if (listing.hideFromRecommendations) restored.item.hideFromRecommendations = true;
      return (await this.remember([restored]))[0];
    }
    const { record: detail, fromListing } = await this.readSubject(subjectId(id), signal);
    if (fromListing) return this.present(detail.item);
    if (detail.item.cast) detail.item.cast = detail.item.cast.slice(0, LEAD_ACTORS);
    signal?.throwIfAborted();
    return (await this.remember([detail]))[0];
  }
  private async loadDetail(rawId: string): Promise<Detail> {
    const { record: detail, fromListing } = await this.readSubject(rawId);
    if (fromListing) return this.present(detail.item);
    const path = `${detail.kind}/${rawId}`;
    const [credits, photos] = await Promise.allSettled([
      this.http.json(endpoint(`${path}/credits`), DETAIL_TTL, principalCredits),
      this.http.json(endpoint(`${path}/photos`, { count: 8 }), DETAIL_TTL, value => { requiredArray(value, 'photos'); return value; }),
    ]);
    const principal = credits.status === 'fulfilled' ? credits.value : undefined;
    if (credits.status === 'rejected') this.diagnostic(`credits:${rawId}`, credits.reason);
    // The leading actors are Douban's choice; without it, the head of the title's own billing.
    const cast = principal?.cast.length ? principal.cast : detail.item.cast?.slice(0, LEAD_ACTORS);
    if (cast?.length) detail.item.cast = cast;
    if (photos.status === 'fulfilled') detail.item.backdrop = landscapePhoto(photos.value);
    else this.diagnostic(`photos:${rawId}`, photos.reason);
    const item = (await this.remember([detail]))[0];
    // The people are not kept with the title: they come from the answer above on every call.
    const people = principal?.people.map((person): Credit => ({ ...person, ...(person.photo ? { photo: this.options.imageUrl(person.photo) } : {}) }));
    return people?.length ? { ...item, people } : item;
  }

  private readonly readFilmography: ReadFilmography = (url, signal, validate) =>
    this.http.json(url, SEARCH_TTL, validate, false, SEARCH_TTL, signal);

  async person(id: string): Promise<PersonInfo> {
    const rawId = personId(id);
    const { name, photo } = await this.http.json(endpoint(`celebrity/${rawId}`), DETAIL_TTL, personProfile);
    return { id: rawId, name, ...(photo ? { photo: this.options.imageUrl(photo) } : {}) };
  }

  async personWorks(id: string, cursor?: string): Promise<Page<MediaItem>> {
    const rawId = personId(id);
    const page = await personWorkPage(rawId, cursor, start => this.listing(`celebrity/${rawId}/works`, {}, start, 'works'),
      this.readFilmography, (name, signal) => this.searchRows(name, 50, true, 12, signal));
    return { items: await this.remember(page.items), next: page.next };
  }

  async related(id: string): Promise<MediaItem[]> {
    if (isCatalogueId(id)) return [];
    const rawId = subjectId(id);
    await this.store.ready;
    if (!this.store.get(`db-${rawId}`)) await this.subject(rawId);
    const kind = this.store.get(`db-${rawId}`)!.kind;
    const values = await this.http.json(endpoint(`${kind}/${rawId}/recommendations`, { count: 14 }), LIST_TTL, value => requiredArray(value)).catch(optionalRecommendations);
    const items = await this.keep(values.flatMap(value => normalize(value, kind) ?? []).filter(value => value.item.id !== `db-${rawId}`).slice(0, 14));
    return recommendedItems(items, this.store).map(item => this.present(item));
  }

  async byIds(ids: string[]): Promise<MediaItem[]> {
    return readLibrary(cursor => this.libraryPage(ids, cursor));
  }

  async libraryPage(ids: string[], cursor?: string, signal?: AbortSignal, cachedOnly = false): Promise<LibraryPage> {
    const { chunk, next: nextCursor } = librarySlice(ids, cursor, PAGE_SIZE);
    await this.store.ready;
    signal?.throwIfAborted();
    const rows = new Array<MediaItem | undefined>(chunk.length);
    const failures: Array<{ id: string; code: string }> = [];
    const pending: string[] = [];
    let next = 0;
    const load = async () => {
      while (next < chunk.length) {
      signal?.throwIfAborted();
      const position = next++, id = chunk[position]!;
      const cached = this.store.get(id);
      if (cached) {
        if (Date.now() - cached.updatedAt > DETAIL_TTL) this.warn({ code: 'CACHED', operation: `byIds:${id}`, message: 'Showing saved metadata; freshness is not guaranteed', at: Date.now() });
        rows[position] = this.present(cached.item);
      } else if (cachedOnly) {
        pending.push(id);
      } else {
        try { rows[position] = await this.subject(id, signal); }
        catch (error) {
          if (signal?.aborted) throw signal.reason;
          const code = error instanceof DataError ? error.code : 'UPSTREAM';
          failures.push({ id, code });
          this.diagnostic(`byIds:${id}`, error);
        }
      }
      }
    };
    await Promise.all(Array.from({ length: Math.min(3, chunk.length) }, load));
    signal?.throwIfAborted();
    if (failures.length) this.warn({ code: 'PARTIAL', operation: 'library', message: 'Some saved titles could not be read', at: Date.now() });
    return { items: rows.filter((item): item is MediaItem => Boolean(item)), next: nextCursor, failures: failures.sort((a, b) => chunk.indexOf(a.id) - chunk.indexOf(b.id)), pending };
  }

  private async searchPage(q: string, start: number, count: number, signal?: AbortSignal) {
    return this.http.json(endpoint('search/movie', { q, start, count }), SEARCH_TTL, value => {
      requiredArray(value, 'items');
      if (text(row(value).banned)) throw new DataError('UPSTREAM', 'Search query was rejected');
      return row(value);
    }, false, SEARCH_TTL, signal);
  }
  private searchQuery(q: string) {
    if (typeof q !== 'string' || q.length > SEARCH_QUERY_MAX) throw new DataError('INVALID_INPUT', 'Invalid search query');
    return q.trim();
  }
  private async searchRows(q: string, count: number, paginate: boolean, maxPages = 4, signal?: AbortSignal): Promise<SearchRows> {
    const fallbackFailure = this.searchFallbackFailure;
    // Suppress background suggestions during an outage, but let submitted searches retry the primary endpoint.
    if (!paginate && fallbackFailure && fallbackFailure.until > Date.now()) return this.searchFallback(q, count, fallbackFailure.error, false, signal);
    let first: Record<string, unknown>;
    try {
      first = await this.searchPage(q, 0, count, signal);
      this.searchFallbackFailure = undefined;
    }
    catch (error) {
      signal?.throwIfAborted();
      if (!(error instanceof DataError) || error.code === 'INVALID_INPUT' || error.message === 'Search query was rejected') throw error;
      this.searchFallbackFailure = { until: Date.now() + 60_000, error };
      this.diagnostic('search:primary', error);
      return this.searchFallback(q, count, error, paginate, signal);
    }
    const rows = await searchPages(first, count, paginate ? start => this.searchPage(q, start, count, signal) : undefined, maxPages);
    if (rows.warning) this.diagnostic('search:page', rows.warning);
    return rows;
  }
  private async searchFallback(q: string, count: number, primaryError: DataError, submitted = false, signal?: AbortSignal): Promise<SearchRows> {
    try {
      const hints = await this.fallbackHttp.json(`https://movie.douban.com/j/subject_suggest?q=${encodeURIComponent(q)}`, SEARCH_TTL, value => requiredArray(value), false, 1000, signal);
      const people = submitted ? suggestedPeople(hints, q) : [];
      let ids = suggestedSubjectIds(hints).slice(0, count);
      this.options.onSearchDiagnostic?.({ stage: 'fallback', hints: hints.length, identities: ids.length });
      if (!ids.length && !people.length) {
        const cards = await this.fallbackHttp.json(`https://www.douban.com/j/search_suggest?q=${encodeURIComponent(q)}`, SEARCH_TTL, value => requiredArray(value, 'cards'), false, 1000, signal);
        ids = suggestedSubjectIds(cards).slice(0, count);
        this.options.onSearchDiagnostic?.({ stage: 'global-fallback', hints: cards.length, identities: ids.length });
        if (!ids.length) throw primaryError;
      }
      const replies = await Promise.allSettled(ids.map(async id => (await this.readSubject(id, signal)).record));
      const values = replies.flatMap(reply => reply.status === 'fulfilled' ? [reply.value] : []);
      if (!values.length && !people.length) throw (replies[0] as PromiseRejectedResult).reason;
      for (const reply of replies) if (reply.status === 'rejected') this.diagnostic('search:subject', reply.reason);
      return { values, warning: primaryError, people };
    } catch (error) {
      if (this.searchFallbackFailure?.error === primaryError) this.searchFallbackFailure = undefined;
      throw error;
    }
  }
  private async searchTitlesRows(q: string, suggestions: boolean): Promise<SearchRows> {
    const count = suggestions ? 20 : 50;
    if (!initialQuery(q)) return this.searchRows(q, suggestions ? 8 : count, !suggestions);
    const vocabulary = await this.searchTitles.load().catch(error => { this.diagnostic('search:initials', error); return undefined; });
    if (!vocabulary) return this.searchRows(q, suggestions ? 8 : count, !suggestions);
    await this.store.ready;
    const scores = new Map<Normalized, number>();
    const score = (value: Normalized) => {
      const known = scores.get(value);
      if (known !== undefined) return known;
      const next = vocabulary.scoreTitles([value.item.title, value.item.originalTitle, ...(value.aliases ?? [])], q);
      scores.set(value, next);
      return next;
    };
    const saved = this.store.values().filter(value => Number.isFinite(score(value)));
    const terms = [...new Set([
      ...vocabulary.terms(q, suggestions ? 4 : 6),
      ...vocabulary.completeTerms(q, suggestions ? 4 : 6),
    ])];
    this.options.onSearchDiagnostic?.({ stage: 'initials', vocabulary: vocabulary.size, candidates: terms.length });
    const queries = [q, ...terms];
    const responses = await Promise.allSettled(queries.map(term => this.searchRows(term, count, !suggestions)));
    const values = responses.flatMap((response, index) => {
      if (response.status !== 'fulfilled') return [];
      if (!terms.length || searchTopics.has(queries[index])) return response.value.values;
      return response.value.values.filter(value => Number.isFinite(score(value)));
    });
    this.options.onSearchDiagnostic?.({ stage: 'results', returned: values.length });
    let warning: unknown;
    for (const response of responses) warning ??= response.status === 'rejected' ? response.reason : response.value.warning;
    if (saved.length && responses.every(response => response.status === 'rejected')) this.warn({ code: 'CACHED', operation: 'search:initials', message: 'Showing saved title matches while metadata queries are unavailable', at: Date.now() });
    const merged = new Map<string, Normalized>(saved.map(value => [value.item.id, value]));
    for (const value of values) merged.set(value.item.id, value);
    const primary = responses[0]?.status === 'fulfilled' ? responses[0].value : undefined;
    return { ...primary, values: [...merged.values()].sort((a, b) => score(a) - score(b)).slice(0, suggestions ? 8 : 200), warning };
  }
  async search(query: string): Promise<MediaItem[]> {
    return (await this.searchResults(query)).items;
  }
  async searchResults(query: string, findCredits?: FindCredits, preview?: (results: SearchResults) => void): Promise<SearchResults> {
    const q = this.searchQuery(query);
    if (!q) return { items: [] };
    const rows = await this.searchTitlesRows(q, false).catch((warning): SearchRows => {
      if (!findCredits || !missingMetadata(warning)) throw warning;
      return { values: [], people: [], warning };
    });
    await this.store.ready;
    const matches = await filmographySearch(q, rows, this.store.values(), this.readFilmography,
      findCredits, (name, signal) => this.searchRows(name, 50, true, 12, signal),
      preview && (async titles => preview(searchResponse(await this.remember(titles), rows.warning))));
    for (const entry of matches.rejected ?? []) this.store.discard(entry);
    const result = searchResponse(await this.remember(uniqueTitles(matches.values)), rows.warning ?? matches.warning);
    if (matches.actors) result.actors = matches.actors;
    return result;
  }
  async suggest(query: string): Promise<MediaItem[]> {
    const q = this.searchQuery(query);
    if (!q) return [];
    const { values, warning } = await this.searchTitlesRows(q, true);
    return searchResponse(await this.remember(uniqueTitles(values).slice(0, 8)), warning).items;
  }
  async titleHints(query: string): Promise<string[]> {
    const q = this.searchQuery(query);
    if (!initialQuery(q)) return [];
    return (await this.searchTitles.load()).completeTerms(q);
  }
  async hotSearches(): Promise<string[]> {
    return loadHotSearches(board =>
      this.http.json('https://top.baidu.com/api/board?platform=wise&tab=' + board, 15 * 60_000, raw => hotQueries(raw, board))
    );
  }
}
