import { describe, expect, it, vi } from 'vitest'
import { extra } from '../src/copy.extra'
import { compareVersions, createMobileUpdater, matchMobileAssetVersion, RELEASES_PAGE } from '../src/mobile/updates'
import type { NativeHostConfig, ProxyFetchResult } from '../src/mobile/native-bridge'
import { pagedEpisodeRanges } from '../src/renderer/episode-ranges'
import type { AppNotice, MobilePlatform, UpdateDownloadProgress } from '../src/shared/api'

const SHA_A = 'a'.repeat(64)
const SHA_B = 'b'.repeat(64)

function jsonUpstream(data: unknown, url = 'https://api.github.com/repos/ziyekaixuan/PandaTv/releases?per_page=30&page=1', status = 200): ProxyFetchResult {
  const text = JSON.stringify(data)
  return {
    status,
    url,
    headers: { 'content-type': 'application/json' },
    bytes: new TextEncoder().encode(text),
    text,
  }
}

function makeConfig(platform: MobilePlatform, version = '1.2.1'): NativeHostConfig {
  return {
    token: 'unit-test-token',
    platform,
    version,
    arch: 'arm64',
    origin: 'http://127.0.0.1:45678',
  }
}

describe('pagedEpisodeRanges', () => {
  it('splits 26 numbered episodes into 1-20 and 21-26', () => {
    expect(pagedEpisodeRanges(26, 20)).toEqual([
      { from: 1, to: 20, label: '1-20' },
      { from: 21, to: 26, label: '21-26' },
    ])
  })

  it('keeps single range when episode count fits on one page', () => {
    expect(pagedEpisodeRanges(12, 20)).toEqual([
      { from: 1, to: 12, label: '1-12' },
    ])
  })

  it('skips empty ranges when episodeNumbers are sparse', () => {
    expect(pagedEpisodeRanges(55, 20, [1, 2, 42, 43])).toEqual([
      { from: 1, to: 20, label: '1-20' },
      { from: 41, to: 55, label: '41-55' },
    ])
  })

  it('paginates named episodes in batches of 10', () => {
    expect(pagedEpisodeRanges(25, 10).map(r => r.label)).toEqual(['1-10', '11-20', '21-25'])
  })

  it('returns empty for non-positive inputs', () => {
    expect(pagedEpisodeRanges(0, 20)).toEqual([])
    expect(pagedEpisodeRanges(20, 0)).toEqual([])
  })
})

describe('mobile update helpers', () => {
  it('compares semantic versions numerically', () => {
    expect(compareVersions('1.2.10', '1.2.2')).toBeGreaterThan(0)
    expect(compareVersions('v1.2.2', '1.2.2')).toBe(0)
    expect(compareVersions('1.1.9', '1.2.0')).toBeLessThan(0)
  })

  it('matches platform-specific release artifact names', () => {
    expect(matchMobileAssetVersion('Panda-Android-1.2.2.apk', 'android')).toBe('1.2.2')
    expect(matchMobileAssetVersion('Panda-TV-1.2.2.apk', 'android')).toBeUndefined()
    expect(matchMobileAssetVersion('Panda-iOS-1.2.2-unsigned.ipa', 'ios')).toBe('1.2.2')
    expect(matchMobileAssetVersion('Panda-iOS-1.2.2-unsigned.ipa', 'ipados')).toBe('1.2.2')
    expect(matchMobileAssetVersion('Panda-iPad-1.1.3-unsigned.ipa', 'ipados')).toBeUndefined()
  })
})

describe('createMobileUpdater', () => {
  it('detects, downloads with progress, and launches system installer on Android', async () => {
    const fetchUpstream = vi.fn().mockResolvedValue(jsonUpstream([
      {
        tag_name: 'v1.2.3-rc1',
        draft: false,
        prerelease: true,
        html_url: 'https://github.com/ziyekaixuan/PandaTv/releases/tag/v1.2.3-rc1',
        assets: [{
          name: 'Panda-Android-1.2.3.apk',
          state: 'uploaded',
          size: 5_000_000,
          digest: `sha256:${SHA_B}`,
          browser_download_url: 'https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.3-rc1/Panda-Android-1.2.3.apk',
        }],
      },
      {
        tag_name: 'v1.2.2',
        draft: false,
        prerelease: false,
        html_url: 'https://github.com/ziyekaixuan/PandaTv/releases/tag/v1.2.2',
        assets: [
          {
            name: 'Panda-Android-1.2.2.apk',
            state: 'uploaded',
            size: 4_000_000,
            digest: `sha256:${SHA_A}`,
            browser_download_url: 'https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-Android-1.2.2.apk',
          },
          {
            name: 'Panda-iOS-1.2.2-unsigned.ipa',
            state: 'uploaded',
            size: 3_000_000,
            digest: `sha256:${SHA_B}`,
            browser_download_url: 'https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-iOS-1.2.2-unsigned.ipa',
          },
        ],
      },
    ]))

    let pollCount = 0
    const localFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url.endsWith('/__panda/update/download')) {
        const body = JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>
        expect(body).toEqual({
          name: 'Panda-Android-1.2.2.apk',
          url: 'https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-Android-1.2.2.apk',
          size: 4_000_000,
          sha256: SHA_A,
        })
        return new Response(JSON.stringify({ status: 'downloading', transferred: 0, total: 4_000_000 }), { status: 200 })
      }
      if (url.endsWith('/__panda/update/status')) {
        pollCount += 1
        if (pollCount === 1) {
          return new Response(JSON.stringify({ status: 'downloading', transferred: 2_000_000, total: 4_000_000 }), { status: 200 })
        }
        return new Response(JSON.stringify({ status: 'ready', transferred: 4_000_000, total: 4_000_000 }), { status: 200 })
      }
      if (url.endsWith('/__panda/update/install')) {
        return new Response(JSON.stringify({ status: 'launched' }), { status: 200 })
      }
      return new Response('Not Found', { status: 404 })
    }) as unknown as typeof fetch

    const openUrl = vi.fn().mockResolvedValue(undefined)
    const updater = createMobileUpdater({
      getConfig: () => makeConfig('android', '1.2.1'),
      fetchUpstream,
      localFetch,
      openUrl,
      pollIntervalMs: 1,
      sleep: async () => {},
    })

    const checked = await updater.checkUpdate()
    expect(checked).toEqual({
      status: 'available',
      version: '1.2.2',
      canOpenReleases: true,
      canDownload: true,
    })

    const progress: UpdateDownloadProgress[] = []
    const ready = await updater.downloadUpdate(p => progress.push(p))
    expect(ready).toBe(true)
    expect(progress).toEqual([
      { transferred: 0, total: 4_000_000 },
      { transferred: 2_000_000, total: 4_000_000 },
      { transferred: 4_000_000, total: 4_000_000 },
    ])

    const notices: AppNotice[] = []
    await updater.installUpdate(n => notices.push(n))
    expect(notices).toEqual([])

    await updater.openReleases()
    expect(openUrl).toHaveBeenCalledWith('https://github.com/ziyekaixuan/PandaTv/releases/tag/v1.2.2')
  })

  it('emits permission guidance notice when Android requires unknown-source approval', async () => {
    const fetchUpstream = vi.fn().mockResolvedValue(jsonUpstream([
      {
        tag_name: 'v1.2.2',
        draft: false,
        prerelease: false,
        html_url: 'https://github.com/ziyekaixuan/PandaTv/releases/tag/v1.2.2',
        assets: [{
          name: 'Panda-Android-1.2.2.apk',
          state: 'uploaded',
          size: 1_000_000,
          digest: `sha256:${SHA_A}`,
          browser_download_url: 'https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-Android-1.2.2.apk',
        }],
      },
    ]))
    const localFetch = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url.endsWith('/__panda/update/download')) {
        return new Response(JSON.stringify({ status: 'ready', transferred: 1_000_000, total: 1_000_000 }), { status: 200 })
      }
      if (url.endsWith('/__panda/update/install')) {
        return new Response(JSON.stringify({ status: 'permission' }), { status: 200 })
      }
      return new Response('Not Found', { status: 404 })
    }) as unknown as typeof fetch

    const updater = createMobileUpdater({
      getConfig: () => makeConfig('android', '1.2.1'),
      fetchUpstream,
      localFetch,
      sleep: async () => {},
    })

    await updater.checkUpdate()
    expect(await updater.downloadUpdate()).toBe(true)

    const notices: AppNotice[] = []
    await updater.installUpdate(n => notices.push(n))
    expect(notices).toEqual([
      { code: 'UPDATE_INSTALL_PERMISSION', message: extra.updateInstallPermissionHint },
    ])
  })

  it.each<MobilePlatform>(['ios', 'ipados'])('opens verified IPA URL directly in browser on %s', async platform => {
    const fetchUpstream = vi.fn().mockResolvedValue(jsonUpstream([
      {
        tag_name: 'v1.2.2',
        draft: false,
        prerelease: false,
        html_url: 'https://github.com/ziyekaixuan/PandaTv/releases/tag/v1.2.2',
        assets: [{
          name: 'Panda-iOS-1.2.2-unsigned.ipa',
          state: 'uploaded',
          size: 3_500_000,
          digest: `sha256:${SHA_B}`,
          browser_download_url: 'https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-iOS-1.2.2-unsigned.ipa',
        }],
      },
    ]))
    const openUrl = vi.fn().mockResolvedValue(undefined)
    const localFetch = vi.fn() as unknown as typeof fetch

    const updater = createMobileUpdater({
      getConfig: () => makeConfig(platform, '1.2.1'),
      fetchUpstream,
      localFetch,
      openUrl,
      sleep: async () => {},
    })

    const checked = await updater.checkUpdate()
    expect(checked).toEqual({
      status: 'available',
      version: '1.2.2',
      canOpenReleases: true,
      canDownload: true,
    })

    const ready = await updater.downloadUpdate()
    expect(ready).toBe(false)
    expect(openUrl).toHaveBeenCalledWith(
      'https://github.com/ziyekaixuan/PandaTv/releases/download/v1.2.2/Panda-iOS-1.2.2-unsigned.ipa',
    )
    expect(localFetch).not.toHaveBeenCalled()
  })

  it('rejects tampered asset URLs, reports current version, and throws updateFailed on network errors', async () => {
    const tampered = jsonUpstream([
      {
        tag_name: 'v1.2.2',
        draft: false,
        prerelease: false,
        html_url: 'https://github.com/ziyekaixuan/PandaTv/releases/tag/v1.2.2',
        assets: [{
          name: 'Panda-Android-1.2.2.apk',
          state: 'uploaded',
          size: 4_000_000,
          digest: `sha256:${SHA_A}`,
          browser_download_url: 'https://evil.example.com/Panda-Android-1.2.2.apk',
        }],
      },
    ])
    const openUrl = vi.fn().mockResolvedValue(undefined)
    const updater = createMobileUpdater({
      getConfig: () => makeConfig('android', '1.2.1'),
      fetchUpstream: vi.fn().mockResolvedValue(tampered),
      openUrl,
      sleep: async () => {},
    })
    expect(await updater.checkUpdate()).toEqual({ status: 'unpublished' })
    await updater.openReleases()
    expect(openUrl).toHaveBeenCalledWith(RELEASES_PAGE)

    const failing = createMobileUpdater({
      getConfig: () => makeConfig('android', '1.2.1'),
      fetchUpstream: vi.fn().mockRejectedValue(new Error('offline')),
      sleep: async () => {},
    })
    await expect(failing.checkUpdate()).rejects.toThrow(extra.updateFailed)
  })
})
