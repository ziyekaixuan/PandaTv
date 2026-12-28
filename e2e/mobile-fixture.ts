import type { Page } from '@playwright/test'
import type { NativeHostConfig } from '../src/mobile/native-bridge'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import bundledRules from '../resources/play-sources.json'
import drpyRules from '../resources/drpy/official-routes.json'
import { installPerformanceProbe } from './quality-performance'

export const origin = 'http://127.0.0.1:29693'
export const primary = 'user-state'
export const mobileBundle = process.env.PANDA_E2E_MOBILE_BUNDLE || 'dist-mobile'

export async function mobileFixture(page: Page, platform: 'android' | 'ios' | 'ipados', fixtureOrigin = origin, native = false) {
  const origin = fixtureOrigin
  // The WebView can flush history and volume after Playwright disconnects.
  // Give the fixture an unprivileged token so late saves cannot reach the QA profile.
  const device = native ? await page.evaluate(async (): Promise<NativeHostConfig> => {
    const response = await fetch('/__panda/config.json', { cache: 'no-store' })
    if (!response.ok) throw new Error('Failed to load device configuration')
    return response.json()
  }) : undefined
  if (native && (!device?.token || device.origin !== origin || device.platform !== platform)) {
    throw new Error('Unexpected device configuration')
  }
  const files = new Map<string, string>()
  const failures = { read: false, write: false, sourceManifest: false, bundledManifest: false }
  const customCatalogue = { empty: false }
  const writes: string[] = []
  const sources = ['a', 'b', 'c'].map((key, i) => ({
    key, name: key, api: 'https://' + key + '.fixture.example.org/vod', enabled: true, priority: i + 1,
    adPaths: [], fingerprints: [],
  }))
  const playlist = { beforeRead: async () => {}, contents: '', manifests: new Map<string, string>() }
  const registeredPlaylists = new Map<string, string>()
  const subject = { beforeRead: async () => {} }
  const requests: string[] = []
  const contentRequests: string[] = []
  await page.route('**/*', async route => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.origin !== origin) return route.abort()
    // WebKit can route same-origin blob URLs here. The browser owns their data.
    if (url.protocol === 'blob:') return route.continue()
    const path = url.pathname
    // Only the fullscreen action needs to reach the real Android shell.
    if (device && path === '/__panda/native/fullscreen' && request.method() === 'POST') {
      return route.continue({ headers: { ...request.headers(), 'x-panda-token': device.token } })
    }
    if (path === '/resources/play-sources.json' && failures.bundledManifest) return route.fulfill({ status: 404 })
    if (path === '/__panda/config.json') {
      return route.fulfill({ json: { platform, origin, version: '1.2.5', ...device, token: 'test-token' } })
    }
    if (path.startsWith('/__panda/storage/')) {
      const key = decodeURIComponent(path.substring('/__panda/storage/'.length))
      if (request.method() === 'GET') {
        if (key === primary && failures.read) return route.fulfill({ status: 500 })
        const body = files.get(key)
        return body === undefined ? route.fulfill({ status: 404 }) : route.fulfill({ body })
      }
      const body = request.postData()
      if (body === null) throw new Error('Missing file contents')
      if (key === primary && failures.write) return route.fulfill({ status: 500 })
      writes.push(key)
      files.set(key, body)
      return route.fulfill({ status: 204 })
    }
    if (path === '/__panda/fetch') {
      const payload = request.postDataJSON() as { url: string; publicOnly?: boolean; followRedirects?: boolean; headers?: Record<string, string> }
      const upstream = new URL(payload.url)
      requests.push(upstream.host)
      if (upstream.href === 'https://cdn.jsdelivr.net/gh/7788dev/PandaTv@master/resources/drpy/official-routes.json') {
        if (!payload.publicOnly || payload.followRedirects !== false) return route.fulfill({ status: 403 })
        if (failures.sourceManifest) return route.fulfill({ status: 503 })
        return route.fulfill({ json: { ...drpyRules, version: drpyRules.version + 1 } })
      }
      if (upstream.href === 'https://cdn.jsdelivr.net/gh/7788dev/PandaTv@master/resources/play-sources.json') {
        if (!payload.publicOnly || payload.followRedirects !== false) return route.fulfill({ status: 403 })
        if (failures.sourceManifest) return route.fulfill({ status: 503 })
        return route.fulfill({ json: { version: bundledRules.version + 1, verifiedAt: '2026-11-24', maxDropRatio: 0.15, foreignBlockMaxSeconds: 60, sources } })
      }
      contentRequests.push(upstream.host)
      if (upstream.hostname === 'top.baidu.com') {
        const board = upstream.searchParams.get('tab') === 'teleplay' ? 'teleplay' : 'movie'
        return route.fulfill({ json: { success: true, data: { cards: [{ component: 'tabImgInfoList', content: [{ content: Array.from({ length: 6 }, (_, i) => ({
          title: `热搜${i + 1}`, hotScore: { value: 1000 - i, desc: '热搜指数' }, Sa: 'fyb_' + board,
        })) }] }] } } })
      }
      if (upstream.pathname.includes('/search/movie')) {
        return route.fulfill({ json: { items: [
          { id: '1001', title: '回归影片', type: 'movie', genres: ['剧情'], card_subtitle: '2023 / 中国大陆 / 剧情', pic: { normal: 'https://img1.doubanio.com/view/photo/s_ratio_poster/public/p1001.jpg' }, rating: { value: 8.2 }, year: 2023 },
          { id: '1002', title: '回归影片 第二部', type: 'movie', genres: ['剧情'], card_subtitle: '2024 / 中国大陆 / 剧情', pic: { normal: 'https://img1.doubanio.com/view/photo/s_ratio_poster/public/p1002.jpg' }, rating: { value: 8.0 }, year: 2024 },
        ] } })
      }
      if (upstream.pathname.endsWith('/movie/1001')) {
        await subject.beforeRead()
        return route.fulfill({ json: {
          id: '1001', type: 'movie', title: '回归影片', year: '2023', durations: ['40分钟'],
        } })
      }
      if (upstream.pathname.endsWith('/movie/recommend')) {
        const items = Array.from({ length: 36 }, (_, i) => ({
          id: String(i + 1100), title: '频道影片 ' + (i + 1), type: 'movie',
          genres: ['剧情'], card_subtitle: '2023 / 中国大陆 / 剧情', rating: { value: 8 }, year: 2023,
        }))
        return route.fulfill({ json: { items, total: items.length, count: items.length } })
      }
      const source = sources.find(entry => new URL(entry.api).host === upstream.host)
      if (source && upstream.pathname === '/vod') {
        return route.fulfill({ json: { list: [{
          vod_id: '1', vod_name: '回归影片', vod_year: '2023', type_name: '电影', vod_play_from: 'fixture',
          vod_play_url: '正片$https://media.fixture.example.org/' + source.key + (source.key === 'b' ? '.m3u8' : '.mp4'),
        }] } })
      }
      const manifest = playlist.manifests.get(upstream.href)
      if (manifest !== undefined) return route.fulfill({ body: manifest })
      if (upstream.pathname === '/b.m3u8') {
        await playlist.beforeRead()
        return route.fulfill({ body: '#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nsegment.ts\n#EXT-X-ENDLIST\n' })
      }
      if (upstream.hostname === 'portal.example.org') {
        const link = upstream.pathname === '/index.php/help.html'
          ? '<a href="https://xml.example.org/api.php/seaxml/vod/at/xml/">XML 接口</a>'
          : '<a href="/index.php/help.html">采集帮助</a>'
        return route.fulfill({ body: '<!doctype html>' + link })
      }
      if (upstream.hostname === 'xml.example.org' && payload.publicOnly) {
        const path = upstream.pathname
        if (path === '/api.php/seaxml/vod/at/xml/') {
          return route.fulfill({ contentType: 'application/xml', body: `<rss version="5.1"><list pagecount="1">
            <video><id>1</id><name>回归影片</name><year>2023</year><type>电影</type>
            <dl><dd flag="stream"><![CDATA[正片$https://xml.example.org/stream.m3u8$player]]></dd></dl></video></list></rss>` })
        }
        if (path === '/stream.m3u8') {
          return route.fulfill({ body: '#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nvideo.ts\n#EXT-X-ENDLIST\n' })
        }
      }
      if (upstream.hostname === 'custom.catalog.example.org') {
        if (!payload.publicOnly) return route.fulfill({ status: 403 })
        if (upstream.pathname === '/drpy.js') {
          return route.fulfill({ contentType: 'text/javascript', body: "var rule = { title: '远程测试线路', host: 'https://video.example.org' };" })
        }
        if (upstream.pathname === '/repo.json') {
          return route.fulfill({ json: { sites: [{ name: '仓库 HTTP 片源', type: 4, api: '/vod' }], lives: [{ url: '/live.m3u' }] } })
        }
        if (upstream.searchParams.has('play')) {
          const file = upstream.searchParams.get('play') === 'split-11' ? 'master.m3u8' : 'index.m3u8'
          return route.fulfill({ json: { url: 'https://custom.catalog.example.org/stream/' + file, header: {
            Referer: 'https://player.example.org/', 'User-Agent': 'PandaFixture/2.0', Accept: 'video/*',
          } } })
        }
        if (upstream.pathname.startsWith('/stream/')) {
          if (payload.headers?.referer !== 'https://player.example.org/' || payload.headers['user-agent'] !== 'PandaFixture/2.0' ||
              payload.headers.accept !== 'video/*') return route.fulfill({ status: 403 })
          const media = (segment: string) => ['#EXTM3U', '#EXT-X-TARGETDURATION:10', '#EXTINF:10,', segment, '#EXT-X-ENDLIST'].join('\n')
          switch (upstream.pathname) {
            case '/stream/index.m3u8':
              return route.fulfill({ body: '#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXT-X-KEY:METHOD=AES-128,URI="key"\n#EXTINF:10,\nvideo.ts\n#EXT-X-ENDLIST\n' })
            case '/stream/master.m3u8':
              return route.fulfill({ body: [
                '#EXTM3U',
                '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="普通话, 立体声",DEFAULT=YES,URI="audio/list.m3u8"',
                '#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="中文字幕",URI="subtitles.m3u8"',
                '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="other",NAME="其他",URI="other.m3u8"',
                '#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1920x1080,AUDIO="a",SUBTITLES="s"',
                'video/list.m3u8',
              ].join('\n') })
            case '/stream/video/list.m3u8': return route.fulfill({ body: media('video.m4s') })
            case '/stream/audio/list.m3u8': return route.fulfill({ body: media('audio.aac') })
            case '/stream/subtitles.m3u8': return route.fulfill({ body: media('captions.vtt') })
            default: return route.fulfill({ status: 404 })
          }
        }
        if (customCatalogue.empty) return route.fulfill({ json: { list: [] } })
        const row = { vod_id: '11', vod_name: '回归影片' }
        return route.fulfill({ json: { list: [upstream.searchParams.has('ids') ? {
          ...row, vod_year: '2023', type_name: '电影', vod_play_from: 'fixture',
          vod_play_url: upstream.pathname === '/split-vod' ? '正片$split-11' : '正片$play-11',
        } : row] } })
      }
      return route.fulfill({ status: 404 })
    }
    if (path === '/__panda/playlist') {
      playlist.contents = request.postData() ?? ''
      const id = String(registeredPlaylists.size + 1)
      registeredPlaylists.set(id, playlist.contents)
      return route.fulfill({ json: { id } })
    }
    const registered = /^\/__panda\/playlist\/test-token\/(\d+)\.m3u8$/.exec(path)
    if (registered) {
      const body = registeredPlaylists.get(registered[1]!)
      return body === undefined ? route.fulfill({ status: 404 }) : route.fulfill({ body, contentType: 'application/vnd.apple.mpegurl' })
    }
    if (path.startsWith('/__panda/native/')) return route.fulfill({ status: 204 })
    if (path.startsWith('/__panda/img/')) return route.fulfill({ status: 404 })
    if (path.startsWith('/__panda/seg/')) return route.fulfill({ body: castVideo, contentType: 'video/mp4' })
    if (native) return route.continue()
    const file = path === '/' ? 'index.html' : path.substring(1)
    return route.fulfill({ path: join(mobileBundle, file) })
  })
  await installPerformanceProbe(page)
  return { files, failures, writes, playlist, subject, requests, contentRequests, sources, customCatalogue }
}

// A generated, silent 30-second clip for exercising real media loads and seeks.
export const castVideo = readFileSync(join('e2e', 'fixtures', 'cast.mp4'))
