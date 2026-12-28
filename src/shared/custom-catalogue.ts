import { extra } from '../copy.extra'
import type { MediaItem } from '../contract/types'
import { apiHeaders, cmsEndpoint, configRow, headersForTarget, routeUrl } from './custom-route-address'
import type { CustomSource, RouteRead } from './custom-routes'
import type { LocalSpiders } from './local-spiders'
import { nativeMediaUrl } from './tvbox-service'
import { tvBoxMediaFormat } from './tvbox-media-format'
import { parseLines, titleKey, type Episode, type PlayEntry, type RawVod } from './playback-rules'
import { cloudLineAllowed, cloudOnlySource } from './cloud-drives'

type CustomVod = RawVod & { playbackBase?: string }
interface CataloguePayload { type: 0 | 1; list: CustomVod[]; pagecount: number; identified: boolean; empty: boolean }

const fields = ['vod_name', 'vod_play_from', 'vod_play_url', 'type_name', 'vod_area', 'vod_class', 'vod_tag'] as const

function rows(values: unknown[]): RawVod[] {
  return values.slice(0, 250).flatMap(value => {
    const row = configRow(value)
    const id = row.vod_id
    const year = row.vod_year
    if ((typeof id !== 'number' && typeof id !== 'string') || !String(id).trim() || String(id).length > 4096) return []
    const result: RawVod = { vod_id: id }
    if (typeof year === 'string' || typeof year === 'number') result.vod_year = year
    const subject = row.vod_douban_id
    if (typeof subject === 'number') result.vod_douban_id = subject
    if (typeof subject === 'string' && subject.trim()) result.vod_douban_id = subject.trim()
    for (const field of fields) if (typeof row[field] === 'string') result[field] = row[field]
    return [result]
  })
}

async function xmlCatalogue(input: string): Promise<CataloguePayload> {
  if (/<!DOCTYPE/i.test(input)) throw new Error(extra.customRouteFormat)
  const { DOMParser } = await import('@xmldom/xmldom')
  const document = new DOMParser({ onError: () => { throw new Error(extra.customRouteFormat) } }).parseFromString(input, 'application/xml')
  const root = document.documentElement
  const list = root?.getElementsByTagName('list').item(0)
  if (root?.tagName.toLowerCase() !== 'rss' || !list || list.parentNode !== root) throw new Error(extra.customRouteFormat)
  const videos = list.getElementsByTagName('video')
  const entries: RawVod[] = []
  for (let index = 0; index < Math.min(videos.length, 250); index++) {
    const video = videos.item(index)!
    const field = (name: string) => video.getElementsByTagName(name).item(0)?.textContent?.trim() ?? ''
    const lines = Array.from(video.getElementsByTagName('dd')).slice(0, 64)
    entries.push({
      vod_id: field('id'), vod_name: field('name'), vod_year: field('year'), vod_area: field('area'), type_name: field('type'),
      vod_play_from: lines.map(line => line.getAttribute('flag') ?? '').join('$$$'),
      vod_play_url: lines.map(line => line.textContent ?? '').join('$$$'),
    })
  }
  const listRows = entries.filter(row => Boolean(row.vod_id))
  const empty = !list.getElementsByTagName('*').length
  return { type: 0, list: listRows, pagecount: Number(list.getAttribute('pagecount')) || 1, empty,
    identified: empty ? ['page', 'pagecount', 'recordcount'].some(name => list.hasAttribute(name)) : listRows.some(row => Boolean(row.vod_name)) }
}

export async function parseCustomCatalogue(text: string): Promise<CataloguePayload> {
  const input = text.trim()
  if (/^(?:<\?xml\b|<rss\b)/i.test(input)) return xmlCatalogue(input)
  const raw = configRow(JSON.parse(input))
  if (!Array.isArray(raw.list)) throw new Error(extra.customRouteFormat)
  const list = rows(raw.list)
  const identified = raw.list.length ? list.some(row => Boolean(row.vod_name?.trim()))
    : raw.pagecount === 0 || raw.pagecount === '0' ||
      ((raw.total === 0 || raw.total === '0') && (raw.page != null || Array.isArray(raw.class)))
  return { type: 1, list, pagecount: Number(raw.pagecount) || 1, identified, empty: raw.list.length === 0 }
}

export function catalogueRequest(api: string, type: CustomSource['custom']['type'], params: Record<string, string>): URL {
  const address = routeUrl(api)
  const url = type === 4 ? address : cmsEndpoint(address)
  if (type !== 4 || 'ids' in params) url.searchParams.set('ac', type === 0 ? 'videolist' : 'detail')
  for (const [key, value] of Object.entries(params)) url.searchParams.set(key, value)
  return url
}

export async function readCustomCatalogue(
  source: CustomSource, read: RouteRead, params: { wd: string; pg: string } | { ids: string }, signal?: AbortSignal, spiders?: LocalSpiders,
): Promise<CataloguePayload> {
  const response = source.custom.type === 3
    ? await (() => {
      if (!spiders) throw new Error('该线路需要 TVBox 爬虫执行服务')
      return spiders.run(source, 'ids' in params ? { action: 'detail', id: params.ids } : { action: 'search', keyword: params.wd, page: params.pg }, signal)
    })()
    : await read(catalogueRequest(source.api, source.custom.type, params), { signal, headers: source.custom.headers })
  const catalogue = await parseCustomCatalogue(response.text)
  return {
    ...catalogue,
    list: catalogue.list.map(row => row.vod_play_url?.trim() ? { ...row, playbackBase: response.url.href } : row),
  }
}

export function needsCustomDetail(item: MediaItem, row: RawVod, aliases: string[] = []) {
  if (!row.vod_name || (row.vod_play_url && (row.vod_year || row.type_name))) return false
  const name = titleKey(row.vod_name)
  return [item.title, ...aliases].some(title => {
    const wanted = titleKey(title)
    return name.base && name.base === wanted.base && name.season === wanted.season
  })
}

export async function readCustomDetail(source: CustomSource, read: RouteRead, row: CustomVod, signal?: AbortSignal, spiders?: LocalSpiders): Promise<CustomVod | undefined> {
  const ids = String(row.vod_id)
  const { list } = await readCustomCatalogue(source, read, { ids }, signal, spiders)
  const exact = list.find(value => String(value.vod_id) === ids) ?? (source.custom.type === 3 && list.length === 1 &&
    titleKey(list[0]!.vod_name ?? '').base === titleKey(row.vod_name ?? '').base ? { ...list[0]!, vod_id: row.vod_id } : undefined)
  if (!exact) return undefined
  if (exact.vod_play_url?.trim()) return { ...row, ...exact }
  return { ...row, ...exact, vod_play_from: row.vod_play_from, vod_play_url: row.vod_play_url }
}

function directMedia(raw: string, base?: string, hint?: unknown, native = false): PlayEntry | undefined {
  try {
    const address = raw.replace(/^Ksvideo-/, '').replace(/^webview:\/\//, '')
    const url = native && base ? nativeMediaUrl(address, base) : routeUrl(address, base)
    const format = tvBoxMediaFormat(url, typeof hint === 'string' ? hint : undefined)
    return format ? { url: url.href, format } : undefined
  } catch { return undefined }
}

export function customLines(source: CustomSource, row: CustomVod) {
  const base = row.playbackBase ?? (source.custom.type === 3 ? undefined : source.api)
  const lines = parseLines(row.vod_play_from ?? '', row.vod_play_url ?? '', (raw, flag) => {
    // Some SeaCMS feeds use name$url$player. Only strip the final player token when it exposes a direct URL.
    const suffix = source.custom.type === 3 || source.custom.type === 4 ? undefined : /\$[\w.-]+$/.exec(raw)
    const full = directMedia(raw, base)
    const direct = suffix && (source.custom.type === 0 || !full || suffix[0].slice(1) === flag)
      ? directMedia(raw.slice(0, suffix.index), base) ?? full : full
    if (source.custom.type !== 3 && source.custom.type !== 4 && !source.custom.parses?.length) return direct
    if (!raw || raw.length > 65536 || flag.length > 120) return undefined
    return { url: direct?.url ?? raw, format: direct?.format ?? 'hls', routePlay: { flag, entry: raw } }
  })
  return source.custom.cloudLoggedIn === undefined ? lines
    : lines.filter(line => cloudLineAllowed(line, source.custom.cloudLoggedIn!, cloudOnlySource(source)))
}

export async function resolveCustomEpisode(
  source: CustomSource, episode: Episode, read: RouteRead, signal?: AbortSignal, spiders?: LocalSpiders,
): Promise<Episode & { headers: Record<string, string>; nativeMedia?: boolean }> {
  if (source.custom.cloudLoggedIn !== undefined && !cloudLineAllowed({ name: episode.routePlay?.flag ?? '', episodes: [episode] },
    source.custom.cloudLoggedIn, cloudOnlySource(source))) throw new Error('请先登录此线路对应的网盘')
  const siteHeaders = (target: string | URL) => headersForTarget(source.api, target, source.custom.headers)
  if (!episode.routePlay) return { ...episode, headers: siteHeaders(episode.url) }
  const payloadHeaders = (payload: Record<string, unknown>) => {
    let value = payload.header ?? payload.headers
    if (typeof value === 'string') { try { value = JSON.parse(value) } catch { value = {} } }
    return apiHeaders(value)
  }
  const extract = (payload: Record<string, unknown>, base: string, native = false) => {
    const addresses = Array.isArray(payload.url) ? payload.url : [payload.url]
    for (const value of addresses.slice(0, 16)) {
      const direct = typeof value === 'string' ? directMedia(value, base, payload.format ?? payload.type, native) : undefined
      if (direct) return direct
    }
    return undefined
  }
  try {
    const response = source.custom.type === 3
      ? await (() => {
        if (!spiders) throw new Error('该线路需要 TVBox 爬虫执行服务')
        return spiders.run(source, { action: 'player', flag: episode.routePlay!.flag, id: episode.routePlay!.entry, flags: source.custom.flags }, signal)
      })()
      : source.custom.type === 4
        ? await (() => {
          const url = routeUrl(source.api)
          url.searchParams.set('flag', episode.routePlay!.flag)
          url.searchParams.set('play', episode.routePlay!.entry)
          return read(url, { signal, headers: source.custom.headers })
        })()
        : { text: JSON.stringify({ url: episode.routePlay.entry, parse: 1 }), url: routeUrl(source.api) }
    const result = configRow(JSON.parse(response.text))
    const resultHeaders = (target: string | URL) => apiHeaders({ ...siteHeaders(target), ...payloadHeaders(result) })
    const direct = extract(result, response.url.href, 'nativeMedia' in response && response.nativeMedia === true)
    if (direct) return { ...episode, ...direct, headers: resultHeaders(direct.url), ...('nativeMedia' in response && response.nativeMedia ? { nativeMedia: true } : {}) }
    const shouldParse = [1, '1', true].includes(result.parse as string | number | boolean) || [1, '1', true].includes(result.jx as string | number | boolean)
    if (!shouldParse && typeof result.url === 'string' && !('nativeMedia' in response && response.nativeMedia)) {
      const address = routeUrl(result.url.replace(/^Ksvideo-/, ''), response.url.href)
      const headers = resultHeaders(address)
      try {
        const media = await read(address, { signal, headers: { ...headers, Range: 'bytes=0-2047' } })
        const type = Object.entries(media.headers ?? {}).find(([key]) => key.toLowerCase() === 'content-type')?.[1]
        const format = tvBoxMediaFormat(media.url, type, media.text.slice(0, 2048))
        if (format) return { ...episode, url: media.url.href, format, headers: headersForTarget(address, media.url, headers) }
      } catch (error) { if (signal?.aborted) throw error }
    }
    if (shouldParse && typeof result.url === 'string' && source.custom.parses?.length) {
      const page = routeUrl(result.url, response.url.href)
      for (const [parserIndex, parser] of source.custom.parses.entries()) {
        if (parser.type === 0) continue
        try {
          const resolved = parser.type === 2 || parser.type === 3
            ? await (() => {
              if (!spiders?.parse) throw new Error('该解析器需要 TVBox Android 插件服务')
              return spiders.parse(source, page.href, episode.routePlay!.flag, parserIndex, signal)
            })()
            : await (() => {
              const endpoint = routeUrl(parser.url)
              endpoint.searchParams.set('url', page.href)
              return read(endpoint, { signal, headers: parser.headers })
            })()
          const playback = configRow(JSON.parse(resolved.text))
          const nativeMedia = 'nativeMedia' in resolved && resolved.nativeMedia === true
          const media = extract(playback, resolved.url.href, nativeMedia)
          if (media) return { ...episode, ...media,
            headers: apiHeaders({ ...headersForTarget(page, media.url, resultHeaders(page)), ...payloadHeaders(playback) }),
            ...(nativeMedia ? { nativeMedia: true } : {}) }
        } catch (error) {
          if (signal?.aborted) throw error
        }
      }
    }
    if (typeof result.url === 'string' && spiders?.sniff) {
      const page = routeUrl(result.url.replace(/^webview:\/\//, ''), response.url.href)
      const headers = resultHeaders(page)
      const parsers = shouldParse ? source.custom.parses?.filter(parser => parser.type === 0).slice(0, 1) ?? [] : []
      const pages = parsers.map(parser => {
        const address = routeUrl(parser.url); address.searchParams.set('url', page.href)
        return { address, headers: apiHeaders({ ...headersForTarget(page, address, headers), ...parser.headers }) }
      })
      pages.push({ address: page, headers })
      const sniff = spiders.sniff.bind(spiders)
      const resolvePage = async ({ address, headers: pageHeaders }: typeof pages[number], pageSignal?: AbortSignal) => {
        if (pageSignal?.aborted) throw new DOMException('Playback cancelled', 'AbortError')
        const response = await sniff(address, pageHeaders, pageSignal)
        const payload = configRow(JSON.parse(response.text))
        const direct = extract(payload, response.url.href)
        if (!direct) throw new Error(extra.sourceUnavailable)
        return { ...episode, ...direct,
          headers: apiHeaders({ ...headersForTarget(address, direct.url, pageHeaders), ...payloadHeaders(payload) }) }
      }
      if (pages.length === 2 && spiders.sniffFallbackDelayMs !== undefined) {
        const scope = new AbortController()
        let startFallback!: () => void
        const fallbackReady = new Promise<void>(resolve => { startFallback = resolve })
        const abort = () => { scope.abort(); startFallback() }
        signal?.addEventListener('abort', abort, { once: true })
        if (signal?.aborted) abort()
        const timer = setTimeout(startFallback, spiders.sniffFallbackDelayMs)
        try {
          const preferred = resolvePage(pages[0]!, scope.signal).catch(error => {
            startFallback()
            throw error
          })
          const fallback = fallbackReady.then(() => resolvePage(pages[1]!, scope.signal))
          return await Promise.any([preferred, fallback])
        } catch (error) {
          if (signal?.aborted) throw error
          throw new Error(extra.sourceUnavailable)
        } finally {
          clearTimeout(timer)
          abort()
          signal?.removeEventListener('abort', abort)
        }
      }
      for (const { address, headers: pageHeaders } of pages) {
        try {
          return await resolvePage({ address, headers: pageHeaders }, signal)
        } catch (error) { if (signal?.aborted) throw error }
      }
    }
  } catch (error) {
    if (signal?.aborted) throw error
    if (source.custom.type === 3 && !directMedia(episode.url)) throw error
    // Some HTTP sources already provide the playable URL in the catalogue.
  }
  const direct = directMedia(episode.url)
  if (!direct) throw new Error(extra.sourceUnavailable)
  return { ...episode, ...direct, headers: siteHeaders(direct.url) }
}
