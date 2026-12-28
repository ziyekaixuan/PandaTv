import { utf8ToBase64 } from '../../../shared/hash'
import { md5, parseColorInt } from '../codec'
import { buildQueryString, danmuGetJson, danmuPostJson, danmuRequest, runPool } from '../http'
import { extractEpisodeNumberFromTitle, varietyEpisodeTitle } from '../matcher'
import { segmentIndices, type DanmuRange } from '../segments'
import {
  PLATFORM_LABELS,
  type DanmuCandidate,
  type DanmuEpisodeLink,
  type RawDanmuComment,
} from '../types'

/**
 * Core Youku danmu provider extracted from huangxd-/danmu_api/danmu_api/sources/youku.js.
 */

const SKIP_KEYWORDS = ['中配版', '抢先看', '非正片', '解读', '揭秘', '赏析', '《']
const YOUKU_SALT = 'MkmC9SoIw6xCkSKHhJ7b5D2r51kBiREr'
const YOUKU_APP_KEY = '24679788'
const YOUKU_CLIENT_ID = '53e6cc67237fc59a'

function generateLocalCna(): string {
  const chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
  const bytes = new Uint8Array(24)
  globalThis.crypto.getRandomValues(bytes)
  let out = ''
  for (const b of bytes) out += chars[b % chars.length]
  return out
}

function mapYoukuType(cats: string, feature: string): string {
  const combined = `${cats} ${feature}`.toLowerCase()
  if (combined.includes('动漫') || combined.includes('anime')) return '动漫'
  if (combined.includes('电影') || combined.includes('movie')) return '电影'
  if (combined.includes('综艺') || combined.includes('variety')) return '综艺'
  return '电视剧'
}

export function extractYoukuVideoId(url: string): string | null {
  const vidParam = url.match(/[?&]vid=([^&#]+)/)
  if (vidParam?.[1]) return vidParam[1]
  const idMatch = url.match(/id_([^.?#/]+)/)
  return idMatch?.[1] ?? null
}

export function parseYoukuDanmuList(list: unknown[]): RawDanmuComment[] {
  const out: RawDanmuComment[] = []
  for (const raw of list) {
    if (!raw || typeof raw !== 'object') continue
    const item = raw as Record<string, unknown>
    const content = typeof item.content === 'string' ? item.content.trim() : ''
    if (!content) continue
    const time = Number(item.playat) / 1000
    if (!Number.isFinite(time) || time < 0) continue
    let color = 0xffffff
    let mode: 1 | 4 | 5 = 1
    if (typeof item.propertis === 'string' && item.propertis) {
      try {
        const prop = JSON.parse(item.propertis) as { color?: string | number; pos?: number }
        if (prop.color !== undefined) color = parseColorInt(prop.color)
        if (prop.pos === 1) mode = 5
        else if (prop.pos === 2) mode = 4
      } catch { /* Keep defaults. */ }
    }
    const extFields = item.extFields as { voteUp?: number } | undefined
    out.push({ time, mode, color, text: content, likes: Number(extFields?.voteUp) || 0 })
  }
  return out
}

export async function searchYouku(keyword: string, signal?: AbortSignal): Promise<DanmuCandidate[]> {
  const ua = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36'
  const url = `https://search.youku.com/api/search?${buildQueryString({
    keyword,
    userAgent: ua,
    site: 1,
    categories: 0,
    ftype: 0,
    ob: 0,
    pg: 1,
  })}`
  try {
    const { data } = await danmuGetJson<{
      pageComponentList?: Array<{
        commonData?: {
          isYouku?: number
          hasYouku?: number
          showId?: string
          titleDTO?: { displayName?: string }
          feature?: string
          cats?: string
          episodeTotal?: number
        }
      }>
    }>(url, { signal, timeoutMs: 6000, headers: { Referer: 'https://www.youku.com/' } })
    if (!Array.isArray(data?.pageComponentList)) return []

    const results: DanmuCandidate[] = []
    const seen = new Set<string>()
    for (const comp of data.pageComponentList) {
      const cd = comp.commonData
      if (!cd?.showId || !cd.titleDTO?.displayName || seen.has(cd.showId)) continue
      if (cd.isYouku !== 1 && cd.hasYouku !== 1) continue
      const rawTitle = cd.titleDTO.displayName
      if (SKIP_KEYWORDS.some(k => rawTitle.includes(k))) continue
      const title = rawTitle.replace(/<[^>]+>/g, '').replace(/【.+?】/g, '').trim().replace(/:/g, '：')
      if (!title) continue
      const yearMatch = String(cd.feature ?? '').match(/[12][890][0-9][0-9]/)
      seen.add(cd.showId)
      results.push({
        id: `youku:${cd.showId}`,
        platform: 'youku',
        platformLabel: PLATFORM_LABELS.youku,
        title,
        year: yearMatch ? parseInt(yearMatch[0], 10) : undefined,
        type: mapYoukuType(cd.cats ?? '', cd.feature ?? ''),
        episodeCount: Number(cd.episodeTotal) || undefined,
        mediaId: cd.showId,
      })
    }
    return results
  } catch {
    return []
  }
}

export async function getYoukuEpisodes(candidate: DanmuCandidate, signal?: AbortSignal): Promise<DanmuEpisodeLink[]> {
  const fetchPage = async (page: number) => {
    const url = `https://openapi.youku.com/v2/shows/videos.json?client_id=${YOUKU_CLIENT_ID}&package=com.huawei.hwvplayer.youku&ext=show&show_id=${encodeURIComponent(candidate.mediaId)}&page=${page}&count=100`
    const { data } = await danmuGetJson<{
      total?: number
      videos?: Array<{ id?: string; seq?: string | number; displayName?: string; title?: string; link?: string }>
    }>(url, { signal, timeoutMs: 6000 })
    return data
  }

  try {
    const first = await fetchPage(1)
    if (!first?.videos?.length) return []
    const all = [...first.videos]
    const totalPages = Math.min(4, Math.ceil((first.total ?? all.length) / 100))
    if (totalPages > 1) {
      const rest = await runPool(Array.from({ length: totalPages - 1 }, (_, i) => i + 2), 3, fetchPage, signal)
      for (const page of rest) if (page?.videos) all.push(...page.videos)
    }
    return all
      .filter(v => Boolean(v.id))
      .map((v, idx) => {
        const label = candidate.type === '综艺' ? varietyEpisodeTitle(v.displayName, v.title) : v.displayName || v.title
        const title = String(label || `第${idx + 1}集`).trim()
        const seq = /^\d+$/.test(String(v.seq ?? '')) ? Number(v.seq) : null
        return {
          number: (seq && seq > 0 ? seq : null) ?? extractEpisodeNumberFromTitle(title) ?? idx + 1,
          title,
          url: v.link || `https://v.youku.com/v_show/id_${v.id}.html`,
        }
      })
  } catch {
    return []
  }
}

export async function fetchYoukuComments(episodeUrl: string, signal?: AbortSignal, range?: DanmuRange): Promise<RawDanmuComment[]> {
  const videoId = extractYoukuVideoId(episodeUrl)
  if (!videoId) return []
  try {
    const infoRes = await danmuGetJson<{ duration?: number | string }>(
      `https://openapi.youku.com/v2/videos/show.json?client_id=${YOUKU_CLIENT_ID}&video_id=${encodeURIComponent(videoId)}&package=com.huawei.hwvplayer.youku&ext=show`,
      { signal, timeoutMs: 5000, followRedirects: false },
    )
    const duration = Number(infoRes.data?.duration)
    if (!Number.isFinite(duration) || duration <= 0) return []

    const tkRes = await danmuRequest(
      `https://acs.youku.com/h5/mtop.com.youku.aplatform.weakget/1.0/?jsv=2.5.1&appKey=${YOUKU_APP_KEY}`,
      { signal, timeoutMs: 5000, followRedirects: false },
    )
    const cookieHeader = tkRes.headers['set-cookie'] ?? ''
    const tk = cookieHeader.match(/_m_h5_tk=([^;]+)/)?.[1]
    const tkEnc = cookieHeader.match(/_m_h5_tk_enc=([^;]+)/)?.[1]
    if (!tk || !tkEnc) return []

    const cna = generateLocalCna()
    const step = 60
    const mats = segmentIndices(Math.floor(duration / step) + 1, step * 1000, range)

    const chunks = await runPool(mats, 5, async mat => {
      try {
        const msg: Record<string, unknown> = {
          ctime: Date.now(),
          ctype: 10004,
          cver: 'v1.0',
          guid: cna,
          mat,
          mcount: 1,
          pid: 0,
          sver: '3.1.0',
          type: 1,
          vid: videoId,
        }
        const msgBase64 = utf8ToBase64(JSON.stringify(msg))
        msg.msg = msgBase64
        msg.sign = md5(`${msgBase64}${YOUKU_SALT}`)
        const payloadStr = JSON.stringify(msg)
        const t = Date.now()
        const sign = md5([tk.slice(0, 32), t, YOUKU_APP_KEY, payloadStr].join('&'))
        const qs = buildQueryString({
          jsv: '2.5.6',
          appKey: YOUKU_APP_KEY,
          t,
          sign,
          api: 'mopen.youku.danmu.list',
          v: '1.0',
          type: 'originaljson',
          dataType: 'jsonp',
          timeout: '20000',
          jsonpIncPrefix: 'utility',
        })
        const { data } = await danmuPostJson<{ data?: { result?: string } }>(
          `https://acs.youku.com/h5/mopen.youku.danmu.list/1.0/?${qs}`,
          buildQueryString({ data: payloadStr }),
          {
            signal,
            timeoutMs: 5000,
            followRedirects: false,
            headers: {
              'Cookie': `_m_h5_tk=${tk};_m_h5_tk_enc=${tkEnc};`,
              'Referer': 'https://v.youku.com',
              'Content-Type': 'application/x-www-form-urlencoded',
            },
          },
        )
        if (!data?.data?.result) return []
        const inner = JSON.parse(data.data.result) as { code?: string; data?: { result?: unknown[] } }
        if (inner.code === '-1' || !Array.isArray(inner.data?.result)) return []
        return parseYoukuDanmuList(inner.data.result)
      } catch {
        return []
      }
    }, signal)

    const out: RawDanmuComment[] = []
    for (const chunk of chunks) {
      if (Array.isArray(chunk)) out.push(...chunk)
    }
    return out
  } catch {
    return []
  }
}
