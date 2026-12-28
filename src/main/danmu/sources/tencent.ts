import { parseColorInt } from '../codec'
import { danmuGetJson, danmuPostJson, runPool } from '../http'
import { extractEpisodeNumberFromTitle, varietyEpisodeTitle } from '../matcher'
import type { DanmuRange } from '../segments'
import {
  MAX_SEGMENTS_PER_EPISODE,
  PLATFORM_LABELS,
  type DanmuCandidate,
  type DanmuEpisodeLink,
  type RawDanmuComment,
} from '../types'

/**
 * Core Tencent Video danmu provider extracted from huangxd-/danmu_api/danmu_api/sources/tencent.js.
 */

const ALLOWED_TYPES = new Set(['电视剧', '动漫', '电影', '纪录片', '综艺', '综艺节目'])
const MOVIE_NOISE = ['花絮', '彩蛋', '幕后', '独家', '解说', '特辑', '探班', '拍摄', '制作', '导演', '记录', '回顾', '盘点', '混剪', '解析', '抢先']

interface TencentEpisodeMeta {
  vid: string
  title: string
  playTitle: string
  unionTitle: string
  subtitle: string
}

function extractAliases(hintWords?: string): string[] {
  if (!hintWords || typeof hintWords !== 'string') return []
  const m = hintWords.match(/(?:又名|别名)\s*[：:]\s*(.+)$/)
  if (!m?.[1]) return []
  return m[1]
    .split(/[、,，/|]+/)
    .map(v => v.replace(/<\/?em>/g, '').trim())
    .filter(Boolean)
}

function buildEpisodeTitle(ep: TencentEpisodeMeta, fallbackIndex: number): string {
  let base = ep.playTitle.trim()
  if (!base && ep.unionTitle) {
    const m = ep.unionTitle.trim().match(/^(.*?)_0*(\d+)$/)
    base = m?.[1] ? `${m[1]} 第${m[2]}集` : ep.unionTitle.trim()
  }
  if (!base && ep.title) {
    base = /^\d+$/.test(ep.title.trim()) ? `第${parseInt(ep.title.trim(), 10)}集` : ep.title.trim()
  }
  if (!base) base = `第${fallbackIndex}集`
  base = base.replace(/第0+(\d+)([集话回期])/g, '第$1$2')
  if (ep.subtitle && !base.includes(ep.subtitle)) base = `${base} ${ep.subtitle}`
  return base
}

export function extractTencentVid(input: string): string {
  const queryMatch = input.match(/[?&]vid=([^&#]+)/)
  if (queryMatch?.[1]) return queryMatch[1]
  const last = input.split('/').pop() ?? input
  return last.split('.')[0]?.split('?')[0] ?? input
}

export function parseTencentBarrageList(list: unknown[]): RawDanmuComment[] {
  const out: RawDanmuComment[] = []
  for (const raw of list) {
    if (!raw || typeof raw !== 'object') continue
    const item = raw as Record<string, unknown>
    const content = typeof item.content === 'string' ? item.content.trim() : ''
    if (!content) continue
    const timeOffset = Number(item.time_offset)
    if (!Number.isFinite(timeOffset) || timeOffset < 0) continue
    let color = 0xffffff
    let mode: 1 | 4 | 5 = 1
    if (typeof item.content_style === 'string' && item.content_style) {
      try {
        const style = JSON.parse(item.content_style) as {
          gradient_colors?: Array<string | number>
          color?: string | number
          position?: number
        }
        if (Array.isArray(style.gradient_colors) && style.gradient_colors[0] !== undefined) {
          color = parseColorInt(style.gradient_colors[0])
        } else if (style.color !== undefined) {
          const parsed = parseColorInt(style.color)
          if (parsed !== 0xffffff) color = parsed
        }
        if (style.position === 2) mode = 5
        else if (style.position === 3) mode = 4
      } catch { /* Keep defaults. */ }
    }
    out.push({
      time: timeOffset / 1000,
      mode,
      color,
      text: content,
      likes: parseInt(String(item.up_count ?? 0), 10) || 0,
    })
  }
  return out
}

export async function searchTencent(keyword: string, signal?: AbortSignal): Promise<DanmuCandidate[]> {
  const searchUrl = 'https://pbaccess.video.qq.com/trpc.videosearch.mobile_search.MultiTerminalSearch/MbSearch?vplatform=2'
  const payload = {
    version: '25071701',
    clientType: 1,
    filterValue: '',
    uuid: '0379274D-05A0-4EB6-A89C-878C9A460426',
    query: keyword,
    retry: 0,
    pagenum: 0,
    isPrefetch: true,
    pagesize: 20,
    queryFrom: 0,
    searchDatakey: '',
    transInfo: '',
    isneedQc: true,
    preQid: '',
    adClientInfo: '',
    extraInfo: { multi_terminal_pc: '1', themeType: '1', sugRelatedIds: '{}', appVersion: '' },
  }
  try {
    const { data } = await danmuPostJson<{
      ret?: number
      data?: {
        areaBoxList?: Array<{ boxId?: string; itemList?: unknown[] }>
        normalList?: { itemList?: unknown[] }
      }
    }>(searchUrl, JSON.stringify(payload), {
      signal,
      timeoutMs: 6000,
      headers: {
        'Content-Type': 'application/json',
        'Origin': 'https://v.qq.com',
        'Referer': `https://v.qq.com/x/search/?q=${encodeURIComponent(keyword)}`,
        'Cookie': 'tvfe_boss_uuid=ee8f05103d59226f; pgv_pvid=3155633511; video_platform=2; ptag=v_qq_com; main_login=qq',
      },
    })
    if (!data || data.ret !== 0 || !data.data) return []
    let items: unknown[] = []
    for (const box of data.data.areaBoxList ?? []) {
      if (box.boxId === 'MainNeed' && Array.isArray(box.itemList)) {
        items = box.itemList
        break
      }
    }
    if (!items.length && Array.isArray(data.data.normalList?.itemList)) {
      items = data.data.normalList.itemList
    }

    const results: DanmuCandidate[] = []
    const seen = new Set<string>()
    for (const raw of items) {
      const row = raw as {
        doc?: { id?: string }
        videoInfo?: {
          title?: string
          year?: number
          subTitle?: string
          playFlag?: number
          typeName?: string
          hintWords?: string
          playSites?: Array<{ enName?: string }>
          episodeSites?: Array<{ enName?: string }>
          subjectDoc?: { videoNum?: number }
        }
      }
      const mediaId = row?.doc?.id
      const info = row?.videoInfo
      if (!mediaId || !info || seen.has(mediaId)) continue
      if (!info.year || info.subTitle === '全网搜' || info.playFlag === 2) continue
      const title = String(info.title ?? '').replace(/<\/?em>/g, '').trim()
      const typeName = String(info.typeName ?? '')
      if (!title || !ALLOWED_TYPES.has(typeName) || typeName.includes('短剧')) continue
      const allSites = [...(info.playSites ?? []), ...(info.episodeSites ?? [])]
      if (allSites.length > 0 && !allSites.some(s => s.enName === 'qq')) continue
      if (typeName === '电影' && MOVIE_NOISE.some(k => title.includes(k))) continue

      seen.add(mediaId)
      results.push({
        id: `tencent:${mediaId}`,
        platform: 'tencent',
        platformLabel: PLATFORM_LABELS.tencent,
        title,
        year: Number(info.year) || undefined,
        type: typeName,
        episodeCount: typeName === '电影' ? 1 : (Number(info.subjectDoc?.videoNum) || undefined),
        mediaId,
        aliases: extractAliases(info.hintWords).filter(a => a !== title),
      })
    }
    return results
  } catch {
    return []
  }
}

export async function getTencentEpisodes(candidate: DanmuCandidate, signal?: AbortSignal): Promise<DanmuEpisodeLink[]> {
  const cid = candidate.mediaId
  const episodesUrl = 'https://pbaccess.video.qq.com/trpc.universal_backend_service.page_server_rpc.PageServer/GetPageData?video_appid=3000010&vversion_name=8.2.96&vversion_platform=2'
  const headers = {
    'Content-Type': 'application/json',
    'Origin': 'https://v.qq.com',
    'Referer': `https://v.qq.com/x/cover/${cid}.html`,
    'User-Agent': 'Mozilla/5.0 (iPhone; CPU iPhone OS 16_6 like Mac OS X) AppleWebKit/537.36 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1',
  }
  const fetchPage = async (pageContext: string) => {
    const payload = {
      has_cache: 1,
      page_params: {
        req_from: 'web_vsite',
        page_id: 'vsite_episode_list',
        page_type: 'detail_operation',
        id_type: '1',
        page_size: '',
        cid,
        vid: '',
        lid: '',
        page_num: '',
        page_context: pageContext,
        detail_page_type: '1',
      },
    }
    const { data } = await danmuPostJson<{
      ret?: number
      data?: {
        module_list_datas?: Array<{
          module_datas?: Array<{
            module_params?: { tabs?: string }
            item_data_lists?: {
              item_datas?: Array<{
                item_params?: {
                  vid?: string
                  title?: string
                  union_title?: string
                  play_title?: string
                  video_subtitle?: string
                  is_trailer?: string
                }
              }>
            }
          }>
        }>
      }
    }>(episodesUrl, JSON.stringify(payload), { signal, timeoutMs: 6000, headers })
    return data?.ret === 0 ? data.data : null
  }

  const extractFromModules = (root: Awaited<ReturnType<typeof fetchPage>>, target: TencentEpisodeMeta[], seen: Set<string>) => {
    for (const mList of root?.module_list_datas ?? []) {
      for (const mData of mList.module_datas ?? []) {
        for (const item of mData.item_data_lists?.item_datas ?? []) {
          const p = item.item_params
          if (!p?.vid || p.is_trailer === '1' || seen.has(p.vid)) continue
          seen.add(p.vid)
          target.push({
            vid: p.vid,
            title: p.title ?? '',
            playTitle: p.play_title ?? '',
            unionTitle: p.union_title ?? p.title ?? '',
            subtitle: p.video_subtitle ?? '',
          })
        }
      }
    }
  }

  try {
    const initial = await fetchPage(`cid=${cid}&detail_page_type=1&req_from=web_vsite&req_from_second_type=&req_type=0`)
    if (!initial) return []

    let tabs: Array<{ page_context?: string }> = []
    outer: for (const mList of initial.module_list_datas ?? []) {
      for (const mData of mList.module_datas ?? []) {
        if (mData.module_params?.tabs) {
          try {
            const parsed = JSON.parse(mData.module_params.tabs)
            if (Array.isArray(parsed) && parsed.length) { tabs = parsed; break outer }
          } catch { /* Ignore malformed tab json. */ }
        }
      }
    }

    const collected: TencentEpisodeMeta[] = []
    const seen = new Set<string>()
    if (!tabs.length) {
      extractFromModules(initial, collected, seen)
    } else {
      const contexts = tabs.map(t => t.page_context).filter((v): v is string => Boolean(v)).slice(0, 12)
      const pages = await runPool(contexts, 4, ctx => fetchPage(ctx), signal)
      for (const page of pages) extractFromModules(page, collected, seen)
    }

    return collected.map((ep, idx) => {
      const label = candidate.type?.includes('综艺') && varietyEpisodeTitle(ep.playTitle, ep.title, ep.unionTitle, ep.subtitle)
      const title = label || buildEpisodeTitle(ep, idx + 1)
      return {
        number: extractEpisodeNumberFromTitle(title) ?? idx + 1,
        title,
        url: `https://v.qq.com/x/cover/${cid}/${ep.vid}.html`,
      }
    })
  } catch {
    return []
  }
}

export async function fetchTencentComments(episodeUrl: string, signal?: AbortSignal, range?: DanmuRange): Promise<RawDanmuComment[]> {
  const vid = extractTencentVid(episodeUrl)
  if (!vid) return []
  try {
    const { data } = await danmuGetJson<{
      segment_span?: string | number
      segment_index?: Record<string, { segment_name?: string; segment_start?: string | number }>
    }>(`https://dm.video.qq.com/barrage/base/${encodeURIComponent(vid)}`, {
      signal,
      timeoutMs: 6000,
    })
    const spanMs = Number(data?.segment_span) || 30_000
    const entries = Object.values(data?.segment_index ?? {})
      .filter((entry, i) => {
        if (!range) return true
        const start = Number(entry?.segment_start ?? i * spanMs)
        return start < range.endMs && start + spanMs > range.startMs
      })
      .filter(s => typeof s?.segment_name === 'string' && s.segment_name)
      .slice(0, MAX_SEGMENTS_PER_EPISODE)
    if (!entries.length) return []

    const chunks = await runPool(entries, 6, async entry => {
      try {
        const seg = await danmuGetJson<{ barrage_list?: unknown[] }>(
          `https://dm.video.qq.com/barrage/segment/${encodeURIComponent(vid)}/${entry.segment_name}`,
          { signal, timeoutMs: 5000 },
        )
        return Array.isArray(seg.data?.barrage_list) ? parseTencentBarrageList(seg.data.barrage_list) : []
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
