import { brotliCompressSync } from 'node:zlib'
import { describe, expect, it, vi } from 'vitest'
import { invokeData, type Services } from '../src/main/ipc'
import {
  decodeHtmlEntities,
  normalizeAndThinDanmu,
  parseBilibiliDanmakuBytes,
  parseColorInt,
  parseIqiyiProtoDanmu,
  parseIqiyiXmlDanmu,
  timeToSeconds,
} from '../src/main/danmu/codec'
import {
  convertChineseNumber,
  extractEpisodeNumberFromTitle,
  getExplicitSeasonNumber,
  pickEpisodeLink,
  scoreCandidate,
  titleMatches,
} from '../src/main/danmu/matcher'
import { DanmuService } from '../src/main/danmu/service'
import { segmentIndices } from '../src/main/danmu/segments'
import * as danmuHttp from '../src/main/danmu/http'
import { buildIqiyiSegmentUrl, getIqiyiEpisodes, parseIqiyiSegmentBuffer, searchIqiyi } from '../src/main/danmu/sources/iqiyi'
import { getMangoEpisodes, parseMangoItems } from '../src/main/danmu/sources/mango'
import { extractTencentVid, fetchTencentComments, getTencentEpisodes, parseTencentBarrageList } from '../src/main/danmu/sources/tencent'
import { extractYoukuVideoId, getYoukuEpisodes, parseYoukuDanmuList } from '../src/main/danmu/sources/youku'
import type { DanmuCandidate, RawDanmuComment } from '../src/main/danmu/types'

function encodeVarint(value: number): number[] {
  const bytes: number[] = []
  let v = BigInt(value)
  while (v >= 0x80n) {
    bytes.push(Number((v & 0x7fn) | 0x80n))
    v >>= 7n
  }
  bytes.push(Number(v))
  return bytes
}

function encodeStringField(fieldNo: number, text: string): number[] {
  const buf = Buffer.from(text, 'utf8')
  return [...encodeVarint((fieldNo << 3) | 2), ...encodeVarint(buf.length), ...buf]
}

function encodeVarintField(fieldNo: number, val: number): number[] {
  return [...encodeVarint((fieldNo << 3) | 0), ...encodeVarint(val)]
}

function encodeBytesField(fieldNo: number, payload: number[]): number[] {
  return [...encodeVarint((fieldNo << 3) | 2), ...encodeVarint(payload.length), ...payload]
}

describe('danmu core parsers & codecs (adapted from huangxd-/danmu_api)', () => {
  it('decodes Bilibili seg.so protobuf comments', () => {
    const elem1 = [
      ...encodeVarintField(2, 12500),
      ...encodeVarintField(3, 5),
      ...encodeVarintField(5, 0xff6600),
      ...encodeStringField(7, '前方高能！'),
      ...encodeVarintField(15, 42),
    ]
    const elem2 = [
      ...encodeVarintField(2, 30000),
      ...encodeVarintField(3, 1),
      ...encodeVarintField(5, 0xffffff),
      ...encodeStringField(7, '神作留名'),
    ]
    const reply = Uint8Array.from([...encodeBytesField(1, elem1), ...encodeBytesField(1, elem2)])
    const parsed = parseBilibiliDanmakuBytes(reply)
    expect(parsed).toEqual([
      { time: 12.5, mode: 5, color: 0xff6600, text: '前方高能！', likes: 42 },
      { time: 30, mode: 1, color: 0xffffff, text: '神作留名', likes: 0 },
    ])
  })

  it('uses numeric iQiyi playback and episode IDs when the page ID decoder is unavailable', async () => {
    const albumInfo = {
      title: '两京十五日', channel: '电视剧', pageUrl: 'https://www.iqiyi.com/v_encoded.html',
      qipuId: '100', playQipuId: '123',
    }
    const video = { content_type: 1, album_order: 1, qipu_id: '456', page_url: 'https://www.iqiyi.com/v_other.html' }
    const blocks = [{ bk_type: 'album_episodes', data: { data: [{ videos: { feature_paged: { first: [video] } } }] } }]
    const request = vi.spyOn(danmuHttp, 'danmuGetJson').mockRejectedValue(new Error('unavailable'))
    try {
      request.mockResolvedValueOnce({ status: 200, headers: {}, data: { data: { templates: [{ template: 101, albumInfo }] } } })
      request.mockResolvedValueOnce({ status: 200, headers: {}, data: { status_code: 0, data: { template: { tabs: [{ blocks }] } } } })
      const [match] = await searchIqiyi(albumInfo.title)
      expect(await getIqiyiEpisodes(match!)).toEqual([{ number: 1, title: '第1集', url: 'https://www.iqiyi.com/v_456.html' }])
      expect(request).toHaveBeenCalledTimes(2)
      expect(new URL(request.mock.calls[1]![0]).searchParams.get('entity_id')).toBe('123')
    } finally {
      request.mockRestore()
    }
  })

  it('decodes iQiyi Brotli XML and Protobuf segments and builds signed URLs', () => {
    const xml = '<danmu><bulletInfo><content>名场面 &amp; 好看</content><showTime>45.5</showTime><color>ffaa00</color><likeCount>18</likeCount></bulletInfo></danmu>'
    const compressedXml = brotliCompressSync(Buffer.from(xml, 'utf8'))
    expect(parseIqiyiSegmentBuffer(compressedXml)).toEqual([
      { time: 45.5, mode: 1, color: 0xffaa00, text: '名场面 & 好看', likes: 18 },
    ])

    const item = [
      ...encodeStringField(2, '反转太绝了'),
      ...encodeStringField(6, '102.25'),
      ...encodeStringField(8, '00ffcc'),
      ...encodeStringField(14, '9'),
    ]
    const block = [...encodeStringField(1, '100'), ...encodeBytesField(2, item)]
    const proto = Uint8Array.from(encodeBytesField(6, block))
    expect(parseIqiyiProtoDanmu(proto)).toEqual([
      { time: 102.25, mode: 1, color: 0x00ffcc, text: '反转太绝了', likes: 9 },
    ])
    expect(parseIqiyiXmlDanmu(xml)).toHaveLength(1)
    expect(buildIqiyiSegmentUrl('123456', 1)).toMatch(/^https:\/\/cmts\.iqiyi\.com\/bullet\/34\/56\/123456_60_1_[0-9a-f]{8}\.br$/)
  })

  it('parses Tencent, Youku, and Mango comment payloads', () => {
    expect(extractTencentVid('https://v.qq.com/x/cover/mzc00200/abc123.html')).toBe('abc123')
    expect(parseTencentBarrageList([
      { time_offset: 8400, content: '腾讯弹幕', content_style: JSON.stringify({ color: '#79d4a1', position: 2 }), up_count: 15 },
    ])).toEqual([{ time: 8.4, mode: 5, color: 0x79d4a1, text: '腾讯弹幕', likes: 15 }])

    expect(extractYoukuVideoId('https://v.youku.com/v_show/id_XNjQ4MTIwOTE2NA==.html')).toBe('XNjQ4MTIwOTE2NA==')
    expect(parseYoukuDanmuList([
      { playat: 19200, content: '优酷弹幕', propertis: JSON.stringify({ color: 65280, pos: 2 }), extFields: { voteUp: 7 } },
    ])).toEqual([{ time: 19.2, mode: 4, color: 65280, text: '优酷弹幕', likes: 7 }])

    expect(parseMangoItems([
      { time: 5200, content: '芒果弹幕', v2_position: 1, v2_color: { color_left: { r: 255, g: 0, b: 0 }, color_right: { r: 255, g: 0, b: 0 } }, v2_up_count: 3 },
      { time: 6000, content: '芒果渐变', v2_position: 0, v2_color: { color_left: { r: 0, g: 255, b: 0 }, color_right: { r: 255, g: 0, b: 0 } }, v2_up_count: 1 },
    ])).toEqual([
      { time: 5.2, mode: 5, color: 0xff0000, text: '芒果弹幕', likes: 3 },
      { time: 6, mode: 1, color: 0x7f7f00, text: '芒果渐变', likes: 1 },
    ])

    expect(parseColorInt('#ffaa33')).toBe(0xffaa33)
    expect(parseColorInt('#80ffaa33')).toBe(0xffaa33)
    expect(parseColorInt('0x7ce8ff')).toBe(0x7ce8ff)
    expect(parseColorInt('rgb(255, 128, 64)')).toBe(0xff8040)
    expect(parseColorInt('rgba(16, 32, 48, 0.9)')).toBe(0x102030)

    expect(decodeHtmlEntities('A &lt; B &amp; &#x4e2d;')).toBe('A < B & 中')
    expect(timeToSeconds('01:02:03')).toBe(3723)
  })

  it('selects only the overlapping provider segments even beyond the whole-episode limit', async () => {
    const range = { startMs: 7_200_000, endMs: 7_320_000 }
    expect(segmentIndices(347, 30_000)).toHaveLength(180)
    expect(segmentIndices(347, 30_000, range)).toEqual([240, 241, 242, 243])
    expect(segmentIndices(121, 60_000, range)).toEqual([120])
    expect(segmentIndices(Infinity, 360_000, range, 25)).toEqual([20])
    const segment_index = Array.from({ length: 347 }, (_, i) => ({
      segment_name: `part-${i}`, segment_start: String(i * 30_000),
    }))
    const request = vi.spyOn(danmuHttp, 'danmuGetJson')
    try {
      request.mockResolvedValueOnce({ status: 200, headers: {}, data: { segment_span: '30000', segment_index } })
        .mockResolvedValue({ status: 200, headers: {}, data: { barrage_list: [] } })
      await fetchTencentComments('https://v.qq.com/x/cover/movie/vid123.html', undefined, range)
      expect(request.mock.calls.map(([url]) => url.split('/').at(-1))).toEqual([
        'vid123', 'part-240', 'part-241', 'part-242', 'part-243',
      ])
    } finally {
      request.mockRestore()
    }
  })

  it('keeps adjacent TV windows and the full episode separate when one segment spans both windows', async () => {
    const comments = vi.fn(async () => [119.99, 120, 121, 240].map(time => ({
      time, text: String(time), mode: 1 as const, color: 0xffffff,
    })))
    const service = new DanmuService({ adapters: {
      tencent: {
        platform: 'tencent',
        search: async title => [{ id: 'tencent:1', platform: 'tencent', platformLabel: '腾讯视频', title, mediaId: '1' }],
        episodes: async () => [{ number: 1, title: '正片', url: 'movie' }],
        comments,
      },
      iqiyi: { platform: 'iqiyi', search: async () => [], episodes: async () => [], comments: async () => [] },
      youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
      mango: { platform: 'mango', search: async () => [], episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
    } })
    const request = { title: '流浪地球2', episode: 1 }
    const first = { startMs: 0, endMs: 120_000 }
    const second = { startMs: 120_000, endMs: 240_000 }
    expect((await service.fetch(request, first)).comments.map(row => row[0])).toEqual([119.99])
    expect((await service.fetch(request, second)).comments.map(row => row[0])).toEqual([120, 121])
    expect(comments).toHaveBeenLastCalledWith('movie', expect.any(AbortSignal), second)
    expect((await service.fetch(request)).comments).toHaveLength(4)
    expect((await service.fetch(request, first)).comments).toHaveLength(1)
    expect(comments).toHaveBeenCalledTimes(3)
  })

  it('deduplicates within 30s buckets and caps total comments without losing chronological order', () => {
    const raw: RawDanmuComment[] = [
      { time: 12, mode: 1, color: 0xffffff, text: '重复弹幕', likes: 1 },
      { time: 10, mode: 1, color: 0x00ff00, text: '重复弹幕', likes: 50 },
      { time: 45, mode: 1, color: 0xffffff, text: '重复弹幕', likes: 2 },
    ]
    const dedup = normalizeAndThinDanmu(raw, 100)
    expect(dedup.totalRaw).toBe(3)
    expect(dedup.comments).toEqual([
      [10, 1, 0x00ff00, '重复弹幕'],
      [45, 1, 0xffffff, '重复弹幕'],
    ])

    const huge: RawDanmuComment[] = Array.from({ length: 12000 }, (_, i) => ({
      time: i * 0.25,
      mode: 1,
      color: 0xffffff,
      text: `弹幕-${i}`,
    }))
    const capped = normalizeAndThinDanmu(huge, 1000)
    expect(capped.comments).toHaveLength(1000)
    expect(capped.comments[0]![0]).toBe(0)
    expect(capped.comments.at(-1)![0]).toBeGreaterThan(2900)
  })

  it('matches titles, seasons, and episodes accurately', () => {
    expect(convertChineseNumber('十二')).toBe(12)
    expect(getExplicitSeasonNumber('庆余年 第二季')).toBe(2)
    expect(extractEpisodeNumberFromTitle('三体 第08集')).toBe(8)
    expect(titleMatches('庆余年第二季', '庆余年 第二季')).toBe(true)
    expect(titleMatches('庆余年第二季', '庆余年 第一季')).toBe(false)

    const c1: DanmuCandidate = { id: 'tencent:1', platform: 'tencent', platformLabel: '腾讯视频', title: '三体', year: 2023, type: '电视剧', mediaId: '1' }
    const c2: DanmuCandidate = { id: 'iqiyi:2', platform: 'iqiyi', platformLabel: '爱奇艺', title: '三体动画版', year: 2022, type: '动漫', mediaId: '2' }
    expect(scoreCandidate(c1, '三体', [], 2023, 'tv')).toBeGreaterThan(scoreCandidate(c2, '三体', [], 2023, 'tv'))

    const ep = pickEpisodeLink([
      { number: 1, title: '第1集', url: 'https://v.qq.com/1' },
      { number: 5, title: '第5集', url: 'https://v.qq.com/5' },
    ], 5)
    expect(ep?.url).toBe('https://v.qq.com/5')
  })

  it.each([
    ['第2期下', ['先导片', '第2期下 加更版', '第二期（下）：音乐会', '第2期上'], 2],
    ['第０２期（中）', ['第2期上', '第2期下', '第2期·中'], 2],
    ['20250608（下）', ['2025-06-08 第2期上', '2025年6月8日 第二期 下'], 1],
    ['第20250608期上', ['20250608（下）', '2025.06.08 第2期（上）'], 1],
    ['20250608 第2期', ['20250608 第3期', '第2期', '20250608 第2期：出发'], 2],
    ['第2期', ['第2期预告', '第2期加更', '第2期：下乡体验'], 2],
    ['第2期 加更版', ['第二期', '加更：第二期'], 1],
    ['第十二期下', ['第2期下', '第12期（下）'], 1],
    ['第2期下', ['第2期（上篇）', '第2期（下篇）一起出发'], 1],
    ['第2期下', ['第2期下（加更）', '第2期下（正片）'], 1],
    ['20250608第2期下', ['2025-06-08 第2期下 预告', '20250608 第二期 下半场'], 1],
    ['第2期', ['第2期（上）', '第2期（下）'], undefined],
    ['第2期', ['第2期会员加长版', '第2期 海边重聚'], 1],
    ['第2期', ['先导片', '20250601', '20250608'], undefined],
    ['第2期', ['先导片', '精彩开场', '第2集'], 2],
    ['第2期', ['预告片', '第1集', '第3集'], undefined],
    ['第2期', ['第2期下', '第2期上', '20250608'], undefined],
    ['第2期下', ['第2期上', '第2集', '第3期下'], undefined],
    ['第2期下', ['第2期上'], undefined],
    ['20250608', ['20250608（上）', '20250608（下）'], undefined],
    ['20250608 第2期下', ['20250607 第2期下', '20250608 第2期上'], undefined],
    ['第2期下', ['第2期（下）海边', '第2期（下）森林'], undefined],
  ] as const)('matches variety issues by their label, independent of list position: %s', (title, titles, index) => {
    const links = titles.map((title, i) => ({ title, number: i + 1, url: String(i) }))
    const expected = index === undefined ? undefined : links[index]
    expect(pickEpisodeLink(links, 1, title)).toBe(expected)
    expect(pickEpisodeLink([...links].reverse(), 1, title)).toBe(expected)
  })

  it('uses numbered main issues even when previews and the provider order disagree', () => {
    const links = ['第2期加更', '第1期', '第二期', '第3期'].map((title, index) => ({ title, number: index + 1, url: title }))
    expect(pickEpisodeLink(links, 2, undefined, false, true)).toBe(links[2])
    expect(pickEpisodeLink(links, 2, '第2集', false, true)).toBe(links[2])
    expect(pickEpisodeLink(links, 2, '02', false, true)).toBe(links[2])
    expect(pickEpisodeLink(links, 5, undefined, false, true)).toBeUndefined()
  })

  it('keeps movie and drama selection when a title contains a date', () => {
    const links = ['第1集', '第2集'].map((title, index) => ({ title, number: index + 1, url: title }))
    expect(pickEpisodeLink(links, 2, '2025年6月8日的回忆', false, false)).toBe(links[1])
    expect(pickEpisodeLink(links, 2, '第2期下', true)).toBe(links[0])
  })

  it('uses a unique named issue and rejects indistinguishable parts or repeat counters', () => {
    const links = ['第1期：送机篇', '第2期：到达篇'].map((title, i) => ({ title, url: title, number: i + 1 }))
    expect(pickEpisodeLink(links, 2, '送机篇', false, true)).toBe(links[0])
    const split = ['第1期上', '第1期下'].map(title => ({ title, url: title, number: 1 }))
    expect(pickEpisodeLink(split, 1, undefined, false, true)).toBeUndefined()
    const generic = ['第1集', '第2集'].map(title => ({ title, url: title, number: 1 }))
    expect(pickEpisodeLink(generic, 1, '第2期', false, true)).toBe(generic[1])
    expect(pickEpisodeLink(generic, 1, '第2期下', false, true)).toBeUndefined()
    expect(pickEpisodeLink([...generic, { ...generic[1]!, url: 'other' }], 1, '第2期', false, true)).toBeUndefined()
  })

  it('rejects other seasons even when a show alias and year match', () => {
    const candidate: DanmuCandidate = {
      id: 'mango:1', platform: 'mango', platformLabel: '芒果TV', type: '综艺',
      title: '周末旅行 第一季', year: 2025, mediaId: '1',
    }
    expect(scoreCandidate(candidate, '周末旅行 第二季', ['周末旅行'], 2025, 'variety')).toBeLessThan(0)
  })

  it('keeps both the date and the part when sources split them across fields', async () => {
    const title = '周末旅行'
    const date = '20250608'
    const parts = ['第2期（上）', '第2期（下）']
    const videos = parts.map((part, i) => ({
      content_type: 1, album_order: i + 1, qipu_id: String(100 + i), short_display_name: date, title: title + part,
    }))
    const blocks = [{ bk_type: 'album_episodes', data: { data: [{ videos: { feature_paged: { first: videos } } }] } }]
    const item_datas = parts.map((part, i) => ({ item_params: { vid: String(100 + i), play_title: date, union_title: part } }))
    const get = vi.spyOn(danmuHttp, 'danmuGetJson')
      .mockResolvedValueOnce({ status: 200, headers: {}, data: { status_code: 0, data: { template: { tabs: [{ blocks }] } } } })
      .mockResolvedValueOnce({ status: 200, headers: {}, data: { videos: parts.map((part, i) => ({
        id: String(100 + i), displayName: date, title: part, seq: i + 1,
      })) } })
      .mockResolvedValueOnce({ status: 200, headers: {}, data: { data: { list: parts.map((part, i) => ({
        video_id: 100 + i, t1: date, t3: part,
      })) } } })
    const post = vi.spyOn(danmuHttp, 'danmuPostJson').mockResolvedValue({
      status: 200, headers: {}, data: { ret: 0, data: { module_list_datas: [{ module_datas: [{ item_data_lists: { item_datas } }] }] } },
    })
    try {
      const providers = { iqiyi: getIqiyiEpisodes, youku: getYoukuEpisodes, mango: getMangoEpisodes, tencent: getTencentEpisodes }
      for (const platform of ['iqiyi', 'youku', 'mango', 'tencent'] as const) {
        const links = await providers[platform]({ id: platform + ':1', platform, platformLabel: platform, title, type: '综艺', mediaId: '123' })
        expect(pickEpisodeLink(links, 1, '第2期下')?.url, platform).toContain('101')
        expect(pickEpisodeLink(links, 2, '20250608上')?.url, platform).toContain('100')
      }
    } finally {
      get.mockRestore()
      post.mockRestore()
    }
  })

  it.each([undefined, { startMs: 0, endMs: 120_000 }])('tries another source when the variety part is missing (range %o)', async range => {
    const comments = vi.fn(async (url: string) => [{ time: 1, mode: 1 as const, text: url, color: 0xffffff }])
    const service = new DanmuService({ adapters: {
      mango: {
        platform: 'mango',
        search: async title => ['first', 'second'].map(mediaId => ({
          id: 'mango:' + mediaId, platform: 'mango', platformLabel: '芒果TV', title, type: '综艺', mediaId,
        })),
        episodes: async candidate => candidate.mediaId === 'first'
          ? [{ number: 1, title: '第2期上', url: 'wrong' }]
          : [{ number: 8, title: '第二期（下）', url: 'right' }],
        comments,
      },
      tencent: { platform: 'tencent', search: async () => [], episodes: async () => [], comments: async () => [] },
      iqiyi: { platform: 'iqiyi', search: async () => [], episodes: async () => [], comments: async () => [] },
      youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
    } })
    const request = { title: '周末旅行', episode: 1, type: 'variety' as const, episodeTitle: '第2期下' }
    expect((await service.fetch(request, range)).candidateId).toBe('mango:second')
    expect(comments.mock.calls.map(([url]) => url)).toEqual(['right'])
    expect((await service.fetch({ ...request, episodeTitle: '第2期上' }, range)).candidateId).toBe('mango:first')
  })

  it('discards cancelled and superseded desktop requests while they are waiting for metadata', async () => {
    let release!: () => void
    const pending = new Promise<void>(resolve => { release = resolve })
    const fetch = vi.fn(async () => ({ comments: [], candidates: [], totalRaw: 0 }))
    const services = {
      data: { subject: (id: string) => id === 'db-1' ? pending.then(() => ({ title: '过期片名' })) : Promise.resolve({ title: '当前片名' }), getMetadata: () => undefined },
      danmu: { fetch, cancel: vi.fn() },
    } as unknown as Services
    const start = (id: string, requestKey: string) => invokeData('danmu.fetch', [{ id, requestKey, episode: 1 }], services)
    const obsolete = start('db-1', 'player')
    const cancelled = start('db-1', 'other')
    await invokeData('danmu.cancel', ['other'], services)
    await start('db-2', 'player')
    release()
    await expect(obsolete).rejects.toMatchObject({ name: 'AbortError' })
    await expect(cancelled).rejects.toMatchObject({ name: 'AbortError' })
    expect(fetch).toHaveBeenCalledTimes(1)
    expect(fetch).toHaveBeenCalledWith(expect.objectContaining({ workId: 'db-2' }))
  })

  it('tries the next danmu source on a provider failure and lets an explicit retry recover', async () => {
    let failing = true
    const service = new DanmuService({ adapters: {
      tencent: {
        platform: 'tencent',
        search: async title => ['1', '2'].map(mediaId => ({ id: `tencent:${mediaId}`, platform: 'tencent', platformLabel: '腾讯视频', title, mediaId })),
        episodes: async candidate => [{ number: 1, title: '第1集', url: candidate.mediaId }],
        comments: async url => {
          if (failing && url === '1') throw new Error('unavailable')
          return [{ time: 1, mode: 1, text: '成功', color: 0xffffff }]
        },
      },
      iqiyi: { platform: 'iqiyi', search: async () => [], episodes: async () => [], comments: async () => [] },
      youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
      mango: { platform: 'mango', search: async () => [], episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
    } })
    const request = { workId: 'db-41', title: '三体', episode: 1 }
    expect((await service.fetch(request)).candidateId).toBe('tencent:2')
    const manual = { ...request, candidateId: 'tencent:1' }
    expect((await service.fetch(manual)).comments).toEqual([])
    failing = false
    expect((await service.fetch(manual)).candidateId).toBe('tencent:1')
  })

  it('uses an exact TV candidate without waiting for slower platform searches', async () => {
    let slowSignal: AbortSignal | undefined
    const slowSearch = vi.fn(async (_title: string, signal?: AbortSignal) => {
      slowSignal = signal
      if (signal?.aborted) throw new Error('aborted')
      await new Promise<void>((_, reject) => {
        signal?.addEventListener('abort', () => reject(new Error('aborted')), { once: true })
      })
      return []
    })
    const service = new DanmuService({ adapters: {
      tencent: {
        platform: 'tencent',
        search: async title => [{
          id: 'tencent:exact', platform: 'tencent', platformLabel: '腾讯视频',
          title, year: 2023, type: '电视剧', mediaId: 'exact',
        }],
        episodes: async () => [{ number: 1, title: '第1集', url: 'episode' }],
        comments: async () => [{ time: 1, mode: 1, text: '快速弹幕', color: 0xffffff }],
      },
      iqiyi: { platform: 'iqiyi', search: slowSearch, episodes: async () => [], comments: async () => [] },
      youku: { platform: 'youku', search: slowSearch, episodes: async () => [], comments: async () => [] },
      mango: { platform: 'mango', search: slowSearch, episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: slowSearch, episodes: async () => [], comments: async () => [] },
    } })

    const result = await service.fetch(
      { workId: 'db-fast', title: '三体', year: 2023, type: 'tv', episode: 1 },
      { startMs: 0, endMs: 120_000 },
    )
    expect(result.candidateId).toBe('tencent:exact')
    expect(result.comments).toEqual([[1, 1, 0xffffff, '快速弹幕']])
    expect(slowSearch).toHaveBeenCalledTimes(4)
    expect(slowSignal?.aborted).toBe(true)
  })

  it('races similarly ranked TV candidates and keeps the first usable source', async () => {
    let slowCommentSignal: AbortSignal | undefined
    const service = new DanmuService({ adapters: {
      tencent: {
        platform: 'tencent',
        search: async () => ['one', 'two'].map(mediaId => ({
          id: `tencent:${mediaId}`, platform: 'tencent' as const, platformLabel: '腾讯视频',
          title: mediaId === 'one' ? '三体 动画版' : '三体 特别版',
          year: 2023, type: '电视剧', mediaId,
        })),
        episodes: async candidate => [{ number: 1, title: '第1集', url: candidate.mediaId ?? 'missing' }],
        comments: async (url, signal) => {
          if (url === 'one') {
            slowCommentSignal = signal
            await new Promise<void>((_, reject) => {
              if (signal?.aborted) reject(new Error('aborted'))
              else signal?.addEventListener('abort', () => reject(new Error('aborted')), { once: true })
            })
          }
          return [{ time: 2, mode: 1, text: url, color: 0xffffff }]
        },
      },
      iqiyi: { platform: 'iqiyi', search: async () => [], episodes: async () => [], comments: async () => [] },
      youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
      mango: { platform: 'mango', search: async () => [], episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
    } })

    const result = await service.fetch(
      { workId: 'db-race', title: '三体', year: 2023, type: 'tv', episode: 1 },
      { startMs: 0, endMs: 120_000 },
    )
    expect(result.candidateId).toBe('tencent:two')
    expect(result.comments[0]?.[3]).toBe('two')
    expect(slowCommentSignal?.aborted).toBe(true)
  })

  it.each(['empty', 'episodes', 'comments', 'outside range'] as const)('falls back after an exact TV candidate returns %s', async failure => {
    const candidate = (platform: 'tencent' | 'iqiyi'): DanmuCandidate => ({
      id: `${platform}:exact`, platform, platformLabel: platform,
      title: '三体', year: 2023, type: '电视剧', mediaId: 'exact',
    })
    const tencentEpisodes = vi.fn(async () => {
      if (failure === 'episodes') throw new Error('episodes unavailable')
      return [{ number: 1, title: '第1集', url: 'tencent-episode' }]
    })
    const tencentComments = vi.fn(async (): Promise<RawDanmuComment[]> => {
      if (failure === 'comments') throw new Error('comments unavailable')
      return failure === 'outside range' ? [{ time: 180, mode: 1, color: 0xffffff, text: '其他时段' }] : []
    })
    const iqiyiSearch = vi.fn(async (_title: string, signal?: AbortSignal) => {
      await new Promise(resolve => setTimeout(resolve, 10))
      return signal?.aborted ? [] : [candidate('iqiyi')]
    })
    const iqiyiComments = vi.fn(async (): Promise<RawDanmuComment[]> => [{ time: 2, mode: 1, color: 0xffffff, text: '回退弹幕' }])
    const service = new DanmuService({ adapters: {
      tencent: { platform: 'tencent', search: async () => [candidate('tencent')], episodes: tencentEpisodes, comments: tencentComments },
      iqiyi: { platform: 'iqiyi', search: iqiyiSearch, episodes: async () => [{ number: 1, title: '第1集', url: 'iqiyi-episode' }], comments: iqiyiComments },
      youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
      mango: { platform: 'mango', search: async () => [], episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
    } })
    try {
      const result = await service.fetch(
        { workId: 'db-fallback', title: '三体', year: 2023, type: 'tv', episode: 1 },
        { startMs: 0, endMs: 120_000 },
      )
      expect(result.candidateId).toBe('iqiyi:exact')
      expect(result.comments).toEqual([[2, 1, 0xffffff, '回退弹幕']])
      expect(result.candidates.map(value => value.id)).toEqual(['tencent:exact', 'iqiyi:exact'])
      expect(tencentEpisodes).toHaveBeenCalledTimes(1)
      expect(iqiyiComments).toHaveBeenCalledTimes(1)
      expect(iqiyiSearch).toHaveBeenCalledTimes(2)
    } finally { service.clear() }
  })

  it('falls back when a pinned TV candidate has no comments for the current window', async () => {
    const tencentCandidate: DanmuCandidate = {
      id: 'tencent:stale', platform: 'tencent', platformLabel: '腾讯视频',
      title: '三体', year: 2023, type: '电视剧', mediaId: 'stale',
    }
    const iqiyiCandidate: DanmuCandidate = {
      id: 'iqiyi:fallback', platform: 'iqiyi', platformLabel: '爱奇艺',
      title: '三体', year: 2023, type: '电视剧', mediaId: 'fallback',
    }
    const iqiyiComments = vi.fn(async (): Promise<RawDanmuComment[]> => [
      { time: 121, mode: 1, color: 0xffffff, text: '回退弹幕' },
    ])
    const service = new DanmuService({ adapters: {
      tencent: {
        platform: 'tencent', search: async () => [tencentCandidate],
        episodes: async () => [{ number: 1, title: '第1集', url: 'tencent-episode' }],
        comments: async () => [],
      },
      iqiyi: {
        platform: 'iqiyi', search: async () => [iqiyiCandidate],
        episodes: async () => [{ number: 1, title: '第1集', url: 'iqiyi-episode' }],
        comments: iqiyiComments,
      },
      youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
      mango: { platform: 'mango', search: async () => [], episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
    } })
    try {
      await service.searchCandidates('三体', 'tv')
      const result = await service.fetch(
        {
          title: '三体', year: 2023, type: 'tv', episode: 1, candidateId: tencentCandidate.id,
        },
        { startMs: 120_000, endMs: 240_000 },
      )
      expect(result.candidateId).toBe(iqiyiCandidate.id)
      expect(result.comments).toEqual([[121, 1, 0xffffff, '回退弹幕']])
      expect(iqiyiComments).toHaveBeenCalledTimes(1)
    } finally { service.clear() }
  })

  it('cancels the full TV fallback search without starting another candidate', async () => {
    let fallbackStarted!: () => void
    const started = new Promise<void>(resolve => { fallbackStarted = resolve })
    let searches = 0
    let fallbackSignal: AbortSignal | undefined
    const iqiyiComments = vi.fn(async () => [])
    const service = new DanmuService({ adapters: {
      tencent: {
        platform: 'tencent',
        search: async () => [{ id: 'tencent:exact', platform: 'tencent', platformLabel: '腾讯视频', title: '三体', year: 2023, type: '电视剧', mediaId: 'exact' }],
        episodes: async () => [{ number: 1, title: '第1集', url: 'episode' }], comments: async () => [],
      },
      iqiyi: {
        platform: 'iqiyi',
        search: async (_title, signal) => {
          if (++searches === 2) { fallbackSignal = signal; fallbackStarted() }
          return new Promise((_, reject) => {
            const abort = () => reject(new Error('cancelled'))
            if (signal?.aborted) abort()
            else signal?.addEventListener('abort', abort, { once: true })
          })
        },
        episodes: async () => [], comments: iqiyiComments,
      },
      youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
      mango: { platform: 'mango', search: async () => [], episodes: async () => [], comments: async () => [] },
      bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
    } })
    try {
      const pending = service.fetch(
        { title: '三体', year: 2023, type: 'tv', episode: 1, requestKey: 'fallback' },
        { startMs: 0, endMs: 120_000 },
      )
      await Promise.race([started, pending.then(() => { throw new Error('No fallback search was started') })])
      service.cancel('fallback')
      expect((await pending).comments).toEqual([])
      expect(fallbackSignal?.aborted).toBe(true)
      expect(iqiyiComments).not.toHaveBeenCalled()
    } finally { service.clear() }
  })

  it('enforces bounded LRU cache and request cancellation in DanmuService', async () => {
    let fetchCalls = 0
    const service = new DanmuService({
      maxComments: 50,
      adapters: {
        tencent: {
          platform: 'tencent',
          search: async keyword => [{ id: `tencent:${keyword}`, platform: 'tencent', platformLabel: '腾讯视频', title: keyword, year: 2024, type: '电视剧', mediaId: keyword }],
          episodes: async c => [{ number: 1, title: '第1集', url: `https://v.qq.com/x/cover/${c.mediaId}/v1.html` }],
          comments: async () => {
            fetchCalls++
            return Array.from({ length: 120 }, (_, i) => ({ time: i, mode: 1 as const, color: 0xffffff, text: `comment-${i}` }))
          },
        },
        iqiyi: { platform: 'iqiyi', search: async () => [], episodes: async () => [], comments: async () => [] },
        youku: { platform: 'youku', search: async () => [], episodes: async () => [], comments: async () => [] },
        mango: { platform: 'mango', search: async () => [], episodes: async () => [], comments: async () => [] },
        bilibili: { platform: 'bilibili', search: async () => [], episodes: async () => [], comments: async () => [] },
      },
    })

    // Fill past MAX_EPISODE_CACHE (8) to verify bounded memory eviction.
    for (let i = 0; i < 12; i++) {
      const res = await service.fetch({ workId: `db-${i}`, title: `剧集${i}`, year: 2024, type: 'tv', episode: 1 })
      expect(res.comments).toHaveLength(50)
      expect(res.platform).toBe('tencent')
    }
    expect(service.cacheStats().episodes).toBeLessThanOrEqual(8)

    // Repeated fetch of a still-cached item should hit LRU without hitting network.
    const before = fetchCalls
    await service.fetch({ workId: 'db-11', title: '剧集11', year: 2024, type: 'tv', episode: 1 })
    expect(fetchCalls).toBe(before)
  })
})
