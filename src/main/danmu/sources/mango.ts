import { md5, rgbToInt, timeToSeconds } from '../codec'
import { danmuGetJson, runPool } from '../http'
import { extractEpisodeNumberFromTitle, varietyEpisodeTitle } from '../matcher'
import { segmentIndices, type DanmuRange } from '../segments'
import {
  PLATFORM_LABELS,
  type DanmuCandidate,
  type DanmuEpisodeLink,
  type RawDanmuComment,
} from '../types'

/**
 * Core MangoTV danmu provider extracted from huangxd-/danmu_api/danmu_api/sources/mango.js.
 */

const MANGO_BLACKLIST = /(抢先(看|版)|加更(版)?|花絮|预告|特辑|(特别|惊喜|纳凉)?企划|彩蛋|专访|幕后(花絮)?|直播|纯享|未播|衍生|番外|会员(专享|加长)|片花|精华|看点|速看|解读|reaction|超前营业|超前(vlog)?|陪看(记)?|影评)/i

function mapMangoType(raw: string): string {
  const lower = raw.toLowerCase()
  if (lower.includes('电影') || lower.includes('movie')) return '电影'
  if (lower.includes('动漫') || lower.includes('动画') || lower.includes('anime')) return '动漫'
  if (lower.includes('综艺') || lower.includes('真人秀') || lower.includes('variety')) return '综艺'
  if (lower.includes('纪录片') || lower.includes('documentary')) return '纪录片'
  return '电视剧'
}

function transformMangoColor(v2Color?: { color_left?: { r?: number; g?: number; b?: number }; color_right?: { r?: number; g?: number; b?: number } }): number {
  if (!v2Color) return 0xffffff
  const left = rgbToInt(v2Color.color_left)
  const right = rgbToInt(v2Color.color_right)
  if (left < 0 && right < 0) return 0xffffff
  if (left < 0) return right
  if (right < 0) return left
  const r = (((left >> 16) & 0xff) + ((right >> 16) & 0xff)) >> 1
  const g = (((left >> 8) & 0xff) + ((right >> 8) & 0xff)) >> 1
  const b = ((left & 0xff) + (right & 0xff)) >> 1
  return ((r << 16) | (g << 8) | b) >>> 0
}

export function parseMangoItems(items: unknown[]): RawDanmuComment[] {
  const out: RawDanmuComment[] = []
  for (const raw of items) {
    if (!raw || typeof raw !== 'object') continue
    const item = raw as {
      time?: number
      content?: string
      v2_color?: { color_left?: { r?: number; g?: number; b?: number }; color_right?: { r?: number; g?: number; b?: number } }
      v2_position?: number
      v2_up_count?: number
    }
    const text = typeof item.content === 'string' ? item.content.trim() : ''
    const time = Number(item.time) / 1000
    if (!text || !Number.isFinite(time) || time < 0) continue
    let mode: 1 | 4 | 5 = 1
    if (item.v2_position === 1) mode = 5
    else if (item.v2_position === 2) mode = 4
    out.push({
      time,
      mode,
      color: transformMangoColor(item.v2_color),
      text,
      likes: Number(item.v2_up_count) || 0,
    })
  }
  return out
}

export async function searchMango(keyword: string, signal?: AbortSignal): Promise<DanmuCandidate[]> {
  const deviceId = md5(`panda-danmu-mango-${Math.floor(Date.now() / 3600_000)}`)
  const seqId = md5(`${deviceId}.${Date.now()}`)
  const url = `https://mobileso.bz.mgtv.com/aphone/search/rebirth/v2?q=${encodeURIComponent(keyword)}&_support=10100001&device=23127PN0CC&osVersion=16&appVersion=9.3.3&did=${deviceId}&mac=${deviceId}&seqId=${seqId}&ticket=&userId=0&osType=android&type=10&abroad=0`
  try {
    const { data } = await danmuGetJson<{
      data?: {
        contents?: Array<{
          type?: string
          data?: Array<{
            source?: string
            clipId?: string | number
            title?: string
            desc?: string[] | string
            videoCount?: number
          }>
        }>
      }
    }>(url, {
      signal,
      timeoutMs: 6000,
      headers: { 'User-Agent': 'Dalvik/2.1.0 (Linux; U; Android 16; 23127PN0CC Build/AP1A.240505.003)' },
    })
    const results: DanmuCandidate[] = []
    const seen = new Set<string>()
    for (const block of data?.data?.contents ?? []) {
      if (block.type !== 'mediaRebirthV2' || !Array.isArray(block.data)) continue
      for (const item of block.data) {
        if (item.source && item.source !== 'imgo') continue
        if (!item.clipId) continue
        const mediaId = String(item.clipId)
        if (seen.has(mediaId)) continue
        const title = String(item.title ?? '').replace(/<[^>]+>/g, '').replace(/:/g, '：').trim()
        if (!title) continue
        const descText = Array.isArray(item.desc) ? (item.desc[0] ?? '') : String(item.desc ?? '')
        const yearMatch = descText.match(/[12][890][0-9][0-9]/)
        const typeStr = descText.split('/')[0]?.replace('类型:', '').trim() ?? ''
        seen.add(mediaId)
        results.push({
          id: `mango:${mediaId}`,
          platform: 'mango',
          platformLabel: PLATFORM_LABELS.mango,
          title,
          year: yearMatch ? parseInt(yearMatch[0], 10) : undefined,
          type: mapMangoType(typeStr),
          episodeCount: Number(item.videoCount) || undefined,
          mediaId,
        })
      }
    }
    return results
  } catch {
    return []
  }
}

export async function getMangoEpisodes(candidate: DanmuCandidate, signal?: AbortSignal): Promise<DanmuEpisodeLink[]> {
  const fetchMonth = async (month: string) => {
    const url = `https://pcweb.api.mgtv.com/variety/showlist?allowedRC=1&collection_id=${encodeURIComponent(candidate.mediaId)}&month=${encodeURIComponent(month)}&page=1&_support=10000000`
    const { data } = await danmuGetJson<{
      data?: {
        list?: Array<{
          src_clip_id?: string | number
          video_id?: string | number
          t1?: string
          t2?: string
          t3?: string
          isnew?: string
          isIntact?: string
        }>
        tab_m?: Array<{ m?: string }>
      }
    }>(url, { signal, timeoutMs: 6000, headers: { Referer: 'https://www.mgtv.com/' } })
    return data?.data
  }

  try {
    const first = await fetchMonth('')
    if (!first?.list?.length) return []

    if (candidate.type === '电影') {
      const main = first.list.find(e => e.isIntact === '1') ?? first.list.find(e => e.isnew !== '2') ?? first.list[0]
      if (!main?.video_id) return []
      return [{
        number: 1,
        title: main.t3 || main.t1 || '正片',
        url: `https://www.mgtv.com/b/${candidate.mediaId}/${main.video_id}.html`,
      }]
    }

    const all = [...first.list.filter(ep => !ep.src_clip_id || String(ep.src_clip_id) === candidate.mediaId)]
    const months = (first.tab_m ?? []).slice(1, 6).map(t => t.m).filter((m): m is string => Boolean(m))
    if (months.length) {
      const rest = await runPool(months, 3, fetchMonth, signal)
      for (const page of rest) {
        if (page?.list) all.push(...page.list.filter(ep => !ep.src_clip_id || String(ep.src_clip_id) === candidate.mediaId))
      }
    }

    const seen = new Set<string>()
    const filtered: DanmuEpisodeLink[] = []
    for (const ep of all) {
      const vid = ep.video_id ? String(ep.video_id) : ''
      if (!vid || seen.has(vid) || ep.isnew === '2') continue
      const fullTitle = candidate.type === '综艺'
        ? varietyEpisodeTitle(ep.t2, ep.t1, ep.t3)
        : `${ep.t2 ?? ''} ${ep.t1 ?? ''}`.trim()
      if (MANGO_BLACKLIST.test(fullTitle)) continue
      seen.add(vid)
      filtered.push({
        number: extractEpisodeNumberFromTitle(fullTitle) ?? filtered.length + 1,
        title: fullTitle || `第${filtered.length + 1}集`,
        url: `https://www.mgtv.com/b/${candidate.mediaId}/${vid}.html`,
      })
    }
    return filtered
  } catch {
    return []
  }
}

export async function fetchMangoComments(episodeUrl: string, signal?: AbortSignal, range?: DanmuRange): Promise<RawDanmuComment[]> {
  const m = episodeUrl.match(/\/b\/(\d+)\/(\d+)\.html/)
  if (!m?.[1] || !m[2]) return []
  const [, cid, vid] = m
  try {
    const infoRes = await danmuGetJson<{ data?: { info?: { time?: string } } }>(
      `https://pcweb.api.mgtv.com/video/info?cid=${cid}&vid=${vid}`,
      { signal, timeoutMs: 5000 },
    )
    const duration = timeToSeconds(infoRes.data?.data?.info?.time ?? '')
    if (duration <= 0) return []

    const ctlRes = await danmuGetJson<{ data?: { cdn_list?: string; cdn_version?: string } }>(
      `https://galaxy.bz.mgtv.com/getctlbarrage?version=8.1.39&abroad=0&uuid=&os=10.15.7&platform=0&mac=&vid=${vid}&pid=&cid=${cid}&ticket=`,
      { signal, timeoutMs: 5000 },
    )
    const segments = segmentIndices(Math.ceil(duration / 60), 60_000, range)
    const cdnHost = ctlRes.data?.data?.cdn_list?.split(',')[0]?.trim()
    const cdnVersion = ctlRes.data?.data?.cdn_version?.trim()

    const urls = segments.map(i =>
      cdnHost && cdnVersion
        ? `https://${cdnHost}/${cdnVersion}/${i}.json`
        : `https://galaxy.bz.mgtv.com/rdbarrage?vid=${vid}&cid=${cid}&time=${i * 60_000}`,
    )

    const chunks = await runPool(urls, 6, async url => {
      try {
        const res = await danmuGetJson<{ data?: { items?: unknown[] } }>(url, { signal, timeoutMs: 5000 })
        return Array.isArray(res.data?.data?.items) ? parseMangoItems(res.data.data.items) : []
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
