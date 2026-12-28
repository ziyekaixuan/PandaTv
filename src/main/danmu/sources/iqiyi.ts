import { decompressBrotli, md5, parseIqiyiDecompressedPayload } from '../codec'
import { buildQueryString, danmuGetJson, danmuRequest, runPool } from '../http'
import { extractEpisodeNumberFromTitle, varietyEpisodeTitle } from '../matcher'
import { segmentIndices, type DanmuRange } from '../segments'
import {
  PLATFORM_LABELS,
  type DanmuCandidate,
  type DanmuEpisodeLink,
  type RawDanmuComment,
} from '../types'

/**
 * Core iQiyi danmu provider extracted from huangxd-/danmu_api/danmu_api/sources/iqiyi.js.
 */

const IQIYI_SECRET = 'howcuteitis'

function createIqiyiSign(params: Record<string, string>): string {
  const sorted = Object.keys(params)
    .filter(k => k !== 'sign')
    .sort()
    .map(k => `${k}=${params[k] ?? ''}`)
    .join('&')
  return md5(`${sorted}&secret_key=${IQIYI_SECRET}`).toUpperCase()
}

function mapIqiyiChannel(channel: string): string | null {
  if (channel.includes('电影')) return '电影'
  if (channel.includes('动漫')) return '动漫'
  if (channel.includes('综艺')) return '综艺'
  if (channel.includes('纪录片')) return '纪录片'
  if (channel.includes('电视剧')) return '电视剧'
  return null
}

async function decodeIqiyiTvid(rawId: string, signal?: AbortSignal): Promise<string | null> {
  if (/^\d+$/.test(rawId)) return rawId
  try {
    const { data } = await danmuGetJson<{ data?: string | number }>(
      `https://pcw-api.iq.com/api/decode/${encodeURIComponent(rawId)}?platformId=3&modeCode=intl&langCode=sg`,
      { signal, timeoutMs: 5000 },
    )
    const decoded = data?.data !== undefined && data?.data !== null ? String(data.data) : ''
    return /^\d+$/.test(decoded) ? decoded : null
  } catch {
    return null
  }
}

export function buildIqiyiSegmentUrl(tvid: string, pageNo: number, segmentDuration = 60): string {
  const padded = `0000${tvid}`
  const bulletPath = `${padded.slice(-4, -2)}/${padded.slice(-2)}`
  const sign = md5(`${tvid}_${segmentDuration}_${pageNo}cbzuw1259a`).slice(-8)
  return `https://cmts.iqiyi.com/bullet/${bulletPath}/${tvid}_${segmentDuration}_${pageNo}_${sign}.br`
}

export function parseIqiyiSegmentBuffer(compressed: Uint8Array): RawDanmuComment[] {
  if (!compressed.length) return []
  const payload = decompressBrotli(compressed)
  return parseIqiyiDecompressedPayload(payload)
}

export async function searchIqiyi(keyword: string, signal?: AbortSignal): Promise<DanmuCandidate[]> {
  const params = {
    key: keyword,
    current_page: '1',
    mode: '1',
    source: 'input',
    suggest: '',
    pcv: '13.074.22699',
    version: '13.074.22699',
    pageNum: '1',
    pageSize: '20',
    pu: '',
    u: 'f6440fc5d919dca1aea12b6aff56e1c7',
    scale: '200',
    token: '',
    userVip: '0',
    conduit: '',
    vipType: '-1',
    os: '',
    osShortName: 'win10',
    dataType: '',
    appMode: '',
    ad: JSON.stringify({ lm: 3, azd: 1000000000951, azt: 733, position: 'feed' }),
    adExt: JSON.stringify({ r: '2.1.5-ares6-pure' }),
  }
  try {
    const { data } = await danmuGetJson<{
      code?: string | number
      data?: {
        templates?: Array<{
          template?: number
          intentAlbumInfos?: Array<Record<string, unknown>>
          albumInfo?: Record<string, unknown>
        }>
      }
    }>(`https://mesh.if.iqiyi.com/portal/lw/search/homePageV3?${buildQueryString(params)}`, {
      signal,
      timeoutMs: 6000,
      headers: { Origin: 'https://www.iqiyi.com', Referer: 'https://www.iqiyi.com/' },
    })
    if (!data || String(data.code) === '-1' || !Array.isArray(data.data?.templates)) return []

    const results: DanmuCandidate[] = []
    const seen = new Set<string>()
    for (const tpl of data.data.templates) {
      const albums = tpl.template === 112 && Array.isArray(tpl.intentAlbumInfos)
        ? tpl.intentAlbumInfos
        : [101, 102, 103].includes(tpl.template ?? 0) && tpl.albumInfo
          ? [tpl.albumInfo]
          : []
      for (const album of albums) {
        const rawTitle = typeof album.title === 'string' ? album.title : ''
        if (!rawTitle || album.btnText === '外站付费播放') continue
        const mediaType = mapIqiyiChannel(String(album.channel ?? ''))
        if (!mediaType) continue
        const title = rawTitle.replace(/<[^>]+>/g, '').replace(/:/g, '：').trim()
        const yearObj = album.year as { value?: string; name?: string } | undefined
        const yearStr = yearObj?.value || yearObj?.name || (typeof album.superscript === 'string' ? album.superscript : '')
        const year = /^\d{4}$/.test(yearStr) ? parseInt(yearStr, 10) : undefined

        if (mediaType === '电影') {
          const qipuId = String(album.qipuId || album.playQipuId || '')
          if (!qipuId || seen.has(`movie_${qipuId}`)) continue
          seen.add(`movie_${qipuId}`)
          results.push({
            id: `iqiyi:movie_${qipuId}`,
            platform: 'iqiyi',
            platformLabel: PLATFORM_LABELS.iqiyi,
            title,
            year,
            type: mediaType,
            episodeCount: 1,
            mediaId: `movie_${qipuId}`,
          })
        } else {
          const pageUrl = String(album.pageUrl ?? '')
          const m = pageUrl.match(/v_(\w+?)\.html/)
          const linkId = m?.[1]
          if (!linkId || seen.has(linkId)) continue
          seen.add(linkId)
          const videos = Array.isArray(album.videos) ? album.videos : []
          results.push({
            id: `iqiyi:${linkId}`,
            platform: 'iqiyi',
            platformLabel: PLATFORM_LABELS.iqiyi,
            title,
            year,
            type: mediaType,
            episodeCount: videos.length || undefined,
            mediaId: linkId,
            extra: {
              playQipuId: album.playQipuId ? String(album.playQipuId) : undefined,
              qipuId: album.qipuId ? String(album.qipuId) : undefined,
            },
          })
        }
      }
    }
    return results
  } catch {
    return []
  }
}

export async function getIqiyiEpisodes(candidate: DanmuCandidate, signal?: AbortSignal): Promise<DanmuEpisodeLink[]> {
  try {
    if (candidate.mediaId.startsWith('movie_')) {
      const qipuId = candidate.mediaId.slice(6)
      return [{ number: 1, title: '正片', url: `https://www.iqiyi.com/v_${qipuId}.html` }]
    }

    const fetchEpisodesByEntityId = async (entityId: string): Promise<DanmuEpisodeLink[]> => {
      const params: Record<string, string> = {
        entity_id: entityId,
        device_id: 'qd5fwuaj4hunxxdgzwkcqmefeb3ww5hx',
        auth_cookie: '',
        user_id: '0',
        vip_type: '-1',
        vip_status: '0',
        conduit_id: '',
        pcv: '13.082.22866',
        app_version: '13.082.22866',
        ext: '',
        app_mode: 'standard',
        scale: '100',
        timestamp: String(Date.now()),
        src: 'pca_tvg',
        os: '',
        ad_ext: '{"r":"2.2.0-ares6-pure"}',
      }
      params.sign = createIqiyiSign(params)

      const { data } = await danmuGetJson<{
        status_code?: number
        data?: {
          template?: {
            tabs?: Array<{
              blocks?: Array<{
                bk_type?: string
                tag?: string
                data?: { data?: unknown[] }
              }>
            }>
          }
        }
      }>(`https://www.iqiyi.com/prelw/tvg/v2/lw/base_info?${buildQueryString(params)}`, {
        signal,
        timeoutMs: 6000,
        headers: { Referer: 'https://www.iqiyi.com/' },
      })

      if (!data || data.status_code !== 0) return []
      const blocks = data.data?.template?.tabs?.[0]?.blocks ?? []
      const out: DanmuEpisodeLink[] = []
      const seen = new Set<string>()

      const pushEpisode = (epData: Record<string, unknown>) => {
        if (epData.content_type !== 1) return
        const playUrl = String(epData.play_url ?? '')
        const numericId = playUrl.match(/tvid=(\d+)/)?.[1] ?? String(epData.qipu_id ?? '').match(/^\d+$/)?.[0]
        const pageUrl = String(epData.page_url ?? '')
        const id = numericId ?? pageUrl.match(/v_(\w+)/)?.[1]
        if (!id || seen.has(id)) return
        seen.add(id)
        const title = candidate.type === '综艺'
          ? varietyEpisodeTitle(epData.short_display_name, epData.title)
          : String(epData.short_display_name || epData.title || '')
        const orderNum = Number(epData.album_order)
        const num = Number.isInteger(orderNum) && orderNum > 0 ? orderNum : extractEpisodeNumberFromTitle(title)
        out.push({
          number: num,
          title: title || (num ? `第${num}集` : `第${out.length + 1}集`),
          url: numericId ? `https://www.iqiyi.com/v_${numericId}.html` : pageUrl,
        })
      }

      for (const block of blocks) {
        if (block.bk_type === 'video_list' && block.tag?.includes('episodes') && Array.isArray(block.data?.data)) {
          for (const group of block.data.data as Array<{ videos?: Array<{ data?: Array<Record<string, unknown>> }> }>) {
            for (const vg of group.videos ?? []) {
              for (const ep of vg.data ?? []) pushEpisode(ep)
            }
          }
        } else if (block.bk_type === 'album_episodes' && Array.isArray(block.data?.data)) {
          const groups = block.data.data as Array<{ videos?: Record<string, unknown> | string }>
          const inline = groups.find(g => g.videos && typeof g.videos === 'object')
          const videosObj = inline?.videos as Record<string, unknown> | undefined
          if (videosObj?.feature_paged && typeof videosObj.feature_paged === 'object') {
            for (const arr of Object.values(videosObj.feature_paged as Record<string, unknown[]>)) {
              if (Array.isArray(arr)) for (const ep of arr) if (ep && typeof ep === 'object') pushEpisode(ep as Record<string, unknown>)
            }
          }
        }
      }

      return out
    }

    // The play ID points at a video. The album ID can return metadata without an episode list.
    const extra = candidate.extra as { playQipuId?: string; qipuId?: string } | undefined
    const tried = new Set<string>()
    for (const id of [extra?.playQipuId, candidate.mediaId, extra?.qipuId]) {
      if (signal?.aborted) return []
      if (!id) continue
      const entityId = await decodeIqiyiTvid(id, signal)
      if (!entityId || tried.has(entityId)) continue
      tried.add(entityId)
      const episodes = await fetchEpisodesByEntityId(entityId).catch(() => [])
      if (episodes.length > 0) return episodes
    }
    return []
  } catch {
    return []
  }
}

export async function fetchIqiyiComments(episodeUrl: string, signal?: AbortSignal, range?: DanmuRange): Promise<RawDanmuComment[]> {
  const idMatch = episodeUrl.match(/v_(\w+)/)
  if (!idMatch?.[1]) return []
  const originalId = idMatch[1]
  try {
    let tvid = await decodeIqiyiTvid(originalId, signal) ?? originalId
    const fetchInfo = async (id: string) => {
      const { data } = await danmuGetJson<{ data?: { durationSec?: number; displayBarrage?: boolean } }>(
        `https://pcw-api.iqiyi.com/video/video/baseinfo/${encodeURIComponent(id)}`,
        { signal, timeoutMs: 5000 },
      )
      return data?.data
    }

    let info = await fetchInfo(tvid)
    let duration = Number(info?.durationSec) || 0
    if (!duration && originalId !== tvid && /^\d+$/.test(originalId)) {
      info = await fetchInfo(originalId)
      duration = Number(info?.durationSec) || 0
      if (duration > 0) tvid = originalId
    }
    if (!duration || info?.displayBarrage === false) return []

    const segmentDuration = 60
    const pages = segmentIndices(Math.ceil(duration / segmentDuration), segmentDuration * 1000, range)
    const urls = pages.map(i => buildIqiyiSegmentUrl(tvid, i + 1, segmentDuration))

    const chunks = await runPool(urls, 6, async url => {
      try {
        const res = await danmuRequest(url, {
          signal,
          timeoutMs: 5000,
          rawBinary: true,
          decompressBrotli: true,
          headers: { 'Accept-Encoding': 'br', 'Content-Type': 'application/octet-stream' },
        })
        if (res.status !== 200 || !res.body.length) return []
        return parseIqiyiDecompressedPayload(res.body)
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
