import { extra } from '../copy.extra'
import { configRow, routeUrl, validatePublicPort } from './custom-route-address'
import type { SourceRules } from './playback-rules'

export const SOURCE_RULES_BASE = 'https://cdn.jsdelivr.net/gh/7788dev/PandaTv@master/resources/'
export const SOURCE_RULES_URL = SOURCE_RULES_BASE + 'play-sources.json'
export const SOURCE_RULES_CACHE = 'default-sources-v1'
export const SOURCE_RULES_MAX_BYTES = 512 * 1024
export const SOURCE_RULES_TIMEOUT_MS = 4_500
export const EMPTY_SOURCE_RULES: SourceRules = {
  version: 0, verifiedAt: '', sources: [], maxDropRatio: 0.15, foreignBlockMaxSeconds: 60,
}

const KEY = /^[a-z0-9-]{1,32}$/
const RECORD_ID = /^[A-Za-z0-9_-]{1,64}$/
const AD_PATH = /^\/(?:[A-Za-z0-9_-]+\/){2,6}$/

export function validateSourceRules(raw: unknown): SourceRules {
  const { version, verifiedAt, maxDropRatio, foreignBlockMaxSeconds, sources } = configRow(raw)
  if (typeof version !== 'number' || !Number.isInteger(version) || version < 1 || version > 0x7fffffff ||
      typeof verifiedAt !== 'string' || !/^\d{4}-\d{2}-\d{2}/.test(verifiedAt) ||
      typeof maxDropRatio !== 'number' || !Number.isFinite(maxDropRatio) || maxDropRatio <= 0 || maxDropRatio > 0.15 ||
      typeof foreignBlockMaxSeconds !== 'number' || !Number.isFinite(foreignBlockMaxSeconds) ||
      foreignBlockMaxSeconds < 0 || foreignBlockMaxSeconds > 90 || !Array.isArray(sources)) {
    throw new Error('播放源规则版本或安全限制无效')
  }
  if (sources.length > 30) throw new Error('播放源数量过多')
  const keys = new Set<string>()
  const parsed = sources.map(rawSource => {
    const { key, name, api, enabled, priority, adPaths, fingerprints, excludedRecordIds } = configRow(rawSource)
    if (typeof key !== 'string' || !KEY.test(key) || keys.has(key) || typeof name !== 'string' || name.length > 40 ||
        typeof api !== 'string' || typeof enabled !== 'boolean' || typeof priority !== 'number' || !Number.isFinite(priority)) {
      throw new Error('播放源身份无效')
    }
    keys.add(key)
    validatePublicPort(routeUrl(api))
    if (!Array.isArray(adPaths) || adPaths.some(path => typeof path !== 'string' || !AD_PATH.test(path))) {
      throw new Error('广告路径规则无效')
    }
    if (!Array.isArray(fingerprints) || fingerprints.some(fp => !Array.isArray(fp) || fp.length < 4 || fp.length > 16 ||
        fp.some(n => !Number.isFinite(n) || n <= 0 || n > 20))) {
      throw new Error('广告时长指纹无效')
    }
    if (excludedRecordIds !== undefined && (!Array.isArray(excludedRecordIds) || excludedRecordIds.length > 2048 ||
        excludedRecordIds.some(id => typeof id !== 'string' || !RECORD_ID.test(id)))) {
      throw new Error('片源排除记录无效')
    }
    return { key, name, api, enabled, priority, adPaths, fingerprints, excludedRecordIds }
  })
  return { version, verifiedAt, maxDropRatio, foreignBlockMaxSeconds, sources: parsed }
}

export function parseSourceRules(text: string): SourceRules {
  if (new TextEncoder().encode(text).byteLength > SOURCE_RULES_MAX_BYTES) throw new Error('片源清单过大')
  return validateSourceRules(JSON.parse(text.replace(/^\uFEFF/, '')))
}

export interface ManifestStorage {
  download(): Promise<string>
  read(): Promise<string | null>
  bundled?(): Promise<string>
  override?(): Promise<string | null>
  write(text: string): Promise<void>
  report?(error: unknown): void
  updated?(): void
}

export class RemoteManifest<Manifest extends { version: number }> {
  private current?: Manifest
  private flight?: Promise<Manifest>
  private retryAt = 0
  private stale = false

  get usingFallback(): boolean { return this.stale }

  constructor(private readonly io: ManifestStorage, private readonly parse: (text: string) => Manifest,
    private readonly serialize?: (rules: Manifest) => string) {}

  load(retryStale = false): Promise<Manifest> {
    const force = retryStale && (!this.current || this.stale)
    if (!this.flight && (force || Date.now() >= this.retryAt)) {
      this.flight = this.refresh().finally(() => { this.flight = undefined })
    }
    if (this.current && !force) {
      void this.flight?.catch(() => {})
      return Promise.resolve(this.current)
    }
    return this.flight ?? Promise.reject(new Error(extra.defaultSourcesUnavailable))
  }

  latest(): Promise<Manifest> {
    const available = this.load()
    return this.flight ?? available
  }

  private async readRules(read: () => Promise<string | null>) {
    try {
      const text = await read()
      if (text !== null) return { rules: this.parse(text), text }
    } catch (error) {
      this.io.report?.(error)
    }
  }

  private async readManifests(download: boolean) {
    if (this.current) return { local: this.current, remote: download ? await this.readRules(this.io.download) : undefined }
    const bundled = this.io.bundled && this.readRules(this.io.bundled)
    if (this.io.override) {
      const local = (await this.readRules(this.io.override))?.rules
      if (local) {
        const shipped = (await bundled)?.rules
        if (!shipped || local.version >= shipped.version) {
          this.stale = false
          this.retryAt = Infinity
          return { local }
        }
        this.io.report?.(new Error(`rules override v${local.version} is older than bundled v${shipped.version}; ignored`))
      }
    }
    const [cached, shipped, remote] = await Promise.all([
      this.readRules(this.io.read), bundled, download ? this.readRules(this.io.download) : undefined,
    ])
    const local = !cached || (shipped && shipped.rules.version > cached.rules.version) ? shipped?.rules : cached.rules
    return { local, remote }
  }

  async loadLocal(): Promise<Manifest | undefined> {
    if (!this.current) {
      const { local } = await this.readManifests(false)
      this.current ??= local
    }
    return this.current
  }

  private async refresh(): Promise<Manifest> {
    const { local, remote: downloaded } = await this.readManifests(true)
    if (local && this.retryAt === Infinity) return this.current = local
    const remote = downloaded?.rules
    // For equal versions prefer a fresh CDN response, then the active or cached copy.
    let best = remote
    for (const rules of [this.current, local]) {
      if (rules && (!best || rules.version > best.version)) best = rules
    }
    this.stale = !remote || best !== remote
    this.retryAt = Date.now() + (remote ? 15 * 60_000 : 5_000)
    if (!best) throw new Error(extra.defaultSourcesUnavailable)
    const changed = this.current !== undefined && JSON.stringify(this.current) !== JSON.stringify(best)
    if (!this.current || changed) this.current = best
    if (changed) this.io.updated?.()
    if (downloaded && best === remote) await this.io.write(this.serialize?.(best) ?? downloaded.text).catch(error => this.io.report?.(error))
    return this.current
  }
}

export class RemoteSourceRules extends RemoteManifest<SourceRules> {
  constructor(io: ManifestStorage) {
    super(io, parseSourceRules, rules => JSON.stringify(rules))
  }

  async loadForSuggestions(): Promise<SourceRules> {
    // Seed load() with the installed rules so a slow refresh cannot consume the search deadline.
    await this.loadLocal()
    return this.load()
  }
}
