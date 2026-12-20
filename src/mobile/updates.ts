import { extra } from '../copy.extra'
import type { AppNotice, MobilePlatform, UpdateDownloadProgress, UpdateResult } from '../shared/api'
import { getNativeConfigSync, nativeAction, proxyFetch, type NativeHostConfig, type ProxyFetchOptions, type ProxyFetchResult } from './native-bridge'

export const RELEASES_PAGE = 'https://github.com/ziyekaixuan/PandaTv/releases/latest'
const REPOSITORY = 'https://github.com/ziyekaixuan/PandaTv'
const RELEASES_API = 'https://api.github.com/repos/ziyekaixuan/PandaTv/releases'
const RELEASES_API_ORIGIN = 'https://api.github.com'
const PAGE_SIZE = 30
const MAX_PAGES = 5
const RELEASE_TAG = /^[a-z0-9][a-z0-9._-]{0,127}$/i
const ANDROID_APK = /^Panda-Android-(\d{1,6}\.\d{1,6}\.\d{1,6})\.apk$/
const IOS_IPA = /^Panda-iOS-(\d{1,6}\.\d{1,6}\.\d{1,6})-unsigned\.ipa$/
const ASSET_DIGEST = /^sha256:([0-9a-f]{64})$/
const POLL_INTERVAL_MS = 150
const MAX_DOWNLOAD_POLL_MS = 10 * 60 * 1000
const MAX_POLL_ERRORS = 5

interface GitHubReleaseAsset {
  name?: string
  state?: string
  size?: number
  digest?: string | null
  browser_download_url?: string
}

interface GitHubRelease {
  tag_name?: string
  draft?: boolean
  prerelease?: boolean
  html_url?: string
  assets?: GitHubReleaseAsset[]
}

export interface MobileUpdateAsset {
  version: string
  name: string
  url: string
  size: number
  sha256?: string
  releaseUrl: string
}

interface NativeUpdateStatus {
  status?: string
  name?: string
  transferred?: number
  total?: number
  error?: string
}

export interface MobileUpdaterDeps {
  getConfig?: () => NativeHostConfig
  fetchUpstream?: (url: string, options?: ProxyFetchOptions) => Promise<ProxyFetchResult>
  localFetch?: typeof fetch
  openUrl?: (url: string) => Promise<void>
  pollIntervalMs?: number
  sleep?: (ms: number) => Promise<void>
}

export interface MobileUpdaterController {
  checkUpdate: () => Promise<UpdateResult>
  downloadUpdate: (onProgress?: (progress: UpdateDownloadProgress) => void) => Promise<boolean>
  installUpdate: (emitNotice?: (notice: AppNotice) => void) => Promise<void>
  openReleases: () => Promise<void>
}

export function compareVersions(a: string, b: string): number {
  const pa = a.replace(/^v/i, '').split('.').map(n => Number.parseInt(n, 10) || 0)
  const pb = b.replace(/^v/i, '').split('.').map(n => Number.parseInt(n, 10) || 0)
  for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
    const diff = (pa[i] ?? 0) - (pb[i] ?? 0)
    if (diff !== 0) return diff
  }
  return 0
}

export function matchMobileAssetVersion(name: string, platform: MobilePlatform): string | undefined {
  const pattern = platform === 'android' ? ANDROID_APK : IOS_IPA
  return name.match(pattern)?.[1]
}

function isReleaseTag(tag: string | undefined): tag is string {
  return typeof tag === 'string' && RELEASE_TAG.test(tag)
}

function releasePageUrl(release: GitHubRelease, tag: string): string {
  const prefix = `${REPOSITORY}/releases/tag/`
  if (typeof release.html_url === 'string' && release.html_url.startsWith(prefix)) {
    return release.html_url
  }
  return `${prefix}${encodeURIComponent(tag)}`
}

function selectHighestAsset(releases: readonly GitHubRelease[], platform: MobilePlatform, current?: MobileUpdateAsset): MobileUpdateAsset | undefined {
  let best = current
  for (const release of releases) {
    if (release.draft !== false || release.prerelease !== false) continue
    if (!isReleaseTag(release.tag_name)) continue
    const tag = release.tag_name
    const assets = Array.isArray(release.assets) ? release.assets : []
    for (const asset of assets) {
      if (asset.state !== 'uploaded') continue
      if (typeof asset.name !== 'string') continue
      if (typeof asset.size !== 'number' || !Number.isSafeInteger(asset.size) || asset.size <= 0) continue
      const version = matchMobileAssetVersion(asset.name, platform)
      if (!version) continue
      const expectedUrl = `${REPOSITORY}/releases/download/${tag}/${asset.name}`
      if (asset.browser_download_url !== expectedUrl) continue
      const sha256 = typeof asset.digest === 'string' ? asset.digest.match(ASSET_DIGEST)?.[1] : undefined
      if (best && compareVersions(version, best.version) <= 0) continue
      best = {
        version,
        name: asset.name,
        url: expectedUrl,
        size: asset.size,
        sha256,
        releaseUrl: releasePageUrl(release, tag),
      }
    }
  }
  return best
}

const defaultSleep = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms))

export function createMobileUpdater(deps: MobileUpdaterDeps = {}): MobileUpdaterController {
  const getConfig = deps.getConfig ?? getNativeConfigSync
  const fetchUpstream = deps.fetchUpstream ?? proxyFetch
  const localFetch = deps.localFetch ?? ((input: RequestInfo | URL, init?: RequestInit) => fetch(input, init))
  const openUrl = deps.openUrl ?? (async (url: string) => { await nativeAction('open-url', { url }) })
  const pollIntervalMs = deps.pollIntervalMs ?? POLL_INTERVAL_MS
  const sleep = deps.sleep ?? defaultSleep

  let pendingAsset: MobileUpdateAsset | undefined
  let latestReleaseUrl: string | undefined

  const fetchReleasesPage = async (page: number, version: string): Promise<GitHubRelease[]> => {
    const url = `${RELEASES_API}?per_page=${PAGE_SIZE}&page=${page}`
    const headers = {
      Accept: 'application/vnd.github+json',
      'User-Agent': `PandaMobile/${version}`,
    }
    let lastError: unknown
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        const res = await fetchUpstream(url, { headers, timeoutMs: 8500 })
        if (res.status < 200 || res.status >= 300) throw new Error(`HTTP ${res.status}`)
        if (new URL(res.url).origin !== RELEASES_API_ORIGIN) throw new Error('Unexpected release API origin')
        const parsed = JSON.parse(res.text) as unknown
        if (!Array.isArray(parsed)) throw new Error('Invalid release payload')
        return parsed as GitHubRelease[]
      } catch (err) {
        lastError = err
        if (attempt === 0) await sleep(300)
      }
    }
    throw lastError instanceof Error ? lastError : new Error(extra.updateFailed)
  }

  const checkUpdate = async (): Promise<UpdateResult> => {
    const cfg = getConfig()
    let latest: MobileUpdateAsset | undefined
    try {
      for (let page = 1; page <= MAX_PAGES; page++) {
        const releases = await fetchReleasesPage(page, cfg.version)
        latest = selectHighestAsset(releases, cfg.platform, latest)
        if (releases.length < PAGE_SIZE) break
      }
    } catch {
      throw new Error(extra.updateFailed)
    }

    if (!latest) {
      pendingAsset = undefined
      latestReleaseUrl = undefined
      return { status: 'unpublished' }
    }

    latestReleaseUrl = latest.releaseUrl
    if (compareVersions(latest.version, cfg.version) > 0) {
      pendingAsset = latest
      const canDownload = cfg.platform === 'android' ? Boolean(latest.sha256) : true
      return { status: 'available', version: latest.version, canOpenReleases: true, canDownload }
    }

    pendingAsset = undefined
    return { status: 'current', version: cfg.version, canOpenReleases: true }
  }

  const downloadUpdate = async (onProgress?: (progress: UpdateDownloadProgress) => void): Promise<boolean> => {
    const cfg = getConfig()
    const asset = pendingAsset
    if (!asset) return false

    if (cfg.platform === 'ios' || cfg.platform === 'ipados') {
      await openUrl(asset.url)
      return false
    }

    if (!asset.sha256 || !cfg.token) {
      throw new Error(extra.updateDownloadFailed)
    }

    const startRes = await localFetch(`${cfg.origin}/__panda/update/download`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json; charset=utf-8',
        'X-Panda-Token': cfg.token,
      },
      body: JSON.stringify({
        name: asset.name,
        url: asset.url,
        size: asset.size,
        sha256: asset.sha256,
      }),
    })
    if (!startRes.ok) throw new Error(extra.updateDownloadFailed)

    const initial = (await startRes.json()) as NativeUpdateStatus
    const emitProgress = (snapshot: NativeUpdateStatus) => {
      const total = typeof snapshot.total === 'number' && snapshot.total > 0 ? snapshot.total : asset.size
      const transferred = typeof snapshot.transferred === 'number' && snapshot.transferred >= 0 ? Math.min(snapshot.transferred, total) : 0
      onProgress?.({ transferred, total })
    }

    if (initial.status === 'ready') {
      emitProgress({ transferred: asset.size, total: asset.size })
      return true
    }
    if (initial.status === 'error') {
      throw new Error(extra.updateDownloadFailed)
    }
    emitProgress(initial)

    const deadline = Date.now() + MAX_DOWNLOAD_POLL_MS
    let lastTransferred = initial.transferred ?? -1
    let consecutiveErrors = 0

    while (Date.now() < deadline) {
      await sleep(pollIntervalMs)
      let snapshot: NativeUpdateStatus
      try {
        const res = await localFetch(`${cfg.origin}/__panda/update/status`, {
          headers: { 'X-Panda-Token': cfg.token },
          cache: 'no-store',
        })
        if (!res.ok) throw new Error(`HTTP ${res.status}`)
        snapshot = (await res.json()) as NativeUpdateStatus
        consecutiveErrors = 0
      } catch {
        consecutiveErrors += 1
        if (consecutiveErrors >= MAX_POLL_ERRORS) throw new Error(extra.updateDownloadFailed)
        continue
      }

      if (snapshot.status === 'ready') {
        emitProgress({ transferred: asset.size, total: asset.size })
        return true
      }
      if (snapshot.status === 'error' || snapshot.status === 'idle') {
        throw new Error(extra.updateDownloadFailed)
      }
      const transferred = snapshot.transferred ?? 0
      if (transferred !== lastTransferred) {
        lastTransferred = transferred
        emitProgress(snapshot)
      }
    }

    throw new Error(extra.updateDownloadFailed)
  }

  const installUpdate = async (emitNotice?: (notice: AppNotice) => void): Promise<void> => {
    const cfg = getConfig()
    if (cfg.platform !== 'android') {
      if (pendingAsset?.url) await openUrl(pendingAsset.url)
      return
    }
    if (!cfg.token) throw new Error(extra.updateInstallFailed)

    const res = await localFetch(`${cfg.origin}/__panda/update/install`, {
      method: 'POST',
      headers: {
        'X-Panda-Token': cfg.token,
      },
    })
    let body: { status?: string } = {}
    try {
      body = (await res.json()) as { status?: string }
    } catch {
      /* ignore */
    }
    if (res.ok && body.status === 'launched') return
    if (res.ok && body.status === 'permission') {
      emitNotice?.({ code: 'UPDATE_INSTALL_PERMISSION', message: extra.updateInstallPermissionHint })
      return
    }
    throw new Error(extra.updateInstallFailed)
  }

  const openReleases = async (): Promise<void> => {
    await openUrl(latestReleaseUrl ?? RELEASES_PAGE)
  }

  return { checkUpdate, downloadUpdate, installUpdate, openReleases }
}
