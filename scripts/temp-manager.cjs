const { hostname } = require('node:os')
const { existsSync, lstatSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } = require('node:fs')
const { join, relative, resolve } = require('node:path')

const root = resolve(__dirname, '..')
const tempRoot = join(root, '.tmp')
const manifestName = '.panda-temp.json'
const machine = hostname()
const defaultAgeMs = 7 * 24 * 60 * 60 * 1000
const staleRunningMs = 10 * 60 * 1000
const managedScopes = ['quality-fixtures/runs', 'quality-live', 'playback-samples', 'device-runs']
const reportScopes = ['e2e-reports', 'playwright-report', 'e2e-results']

// Reject junctions in the path to a scope. Electron fixtures themselves contain
// resource junctions, so never follow links while measuring or pruning a run.
function scopePath(scope, create = false) {
  if (![...managedScopes, ...reportScopes, 'temp-manager-test'].includes(scope)) {
    throw new Error('Unknown temporary scope: ' + scope)
  }
  let path = root
  for (const name of ['.tmp', ...scope.split('/')]) {
    path = join(path, name)
    if (create) mkdirSync(path, { recursive: true })
    const entry = lstatSync(path, { throwIfNoEntry: false })
    if (!entry) return undefined
    if (!entry.isDirectory() || entry.isSymbolicLink()) throw new Error('Unsafe temporary scope: ' + path)
  }
  return path
}

function safeName(value) {
  const name = String(value).trim().replace(/[^a-z0-9._-]+/gi, '-').replace(/^-+|-+$/g, '')
  return name || 'run'
}

function parseManifest(path) {
  try {
    const value = JSON.parse(readFileSync(join(path, manifestName), 'utf8'))
    return value && value.version === 1 ? value : undefined
  } catch {
    return undefined
  }
}

function pidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

function writeManifest(path, manifest) {
  writeFileSync(join(path, manifestName), JSON.stringify(manifest, null, 2) + '\n')
}

function createTempRun(scope, label, options = {}) {
  const scopeDir = scopePath(scope, true)
  const runId = `${safeName(label)}-${Date.now()}-${process.pid}-${Math.random().toString(36).slice(2, 8)}`
  const path = join(scopeDir, runId)
  mkdirSync(path)
  const manifest = {
    version: 1,
    scope,
    runId,
    pid: process.pid,
    host: machine,
    createdAt: new Date().toISOString(),
    keepOnFailure: options.keepOnFailure !== false,
    keep: false,
    status: 'running',
  }
  writeManifest(path, manifest)
  let finalized = false
  return {
    path,
    manifest,
    finalize({ success = true, keep = false } = {}) {
      if (finalized) return
      finalized = true
      const current = { ...manifest, keep, status: success ? 'passed' : 'failed', finishedAt: new Date().toISOString() }
      if (existsSync(path)) writeManifest(path, current)
      const retain = keep || !success && manifest.keepOnFailure || Boolean(process.env.CI) || process.env.PANDA_KEEP_TEST_ARTIFACTS === '1'
      if (!retain) rmSync(path, { recursive: true, force: true, maxRetries: 3, retryDelay: 100 })
    },
  }
}

function retainReason(manifest, age, maxAgeMs) {
  if (manifest?.keep) return 'kept'
  if (manifest?.status === 'running') {
    if (manifest.host !== machine || pidAlive(manifest.pid)) return 'active process'
    return age < staleRunningMs ? 'recent interrupted run' : undefined
  }
  return age < maxAgeMs ? 'recent' : undefined
}

function pruneTemp({ maxAgeMs = defaultAgeMs, dryRun = false, scopes = [...managedScopes, ...reportScopes] } = {}) {
  const removed = []
  const retained = []
  for (const scope of scopes) {
    const dir = scopePath(scope)
    if (!dir) continue
    for (const name of readdirSync(dir)) {
      const path = join(dir, name)
      const entry = lstatSync(path, { throwIfNoEntry: false })
      if (!entry || entry.isSymbolicLink()) continue
      const manifest = entry.isDirectory() && parseManifest(path)
      // Older runs predate the manifest. Only recognize generated names in known scopes.
      const legacy = (scope === 'quality-live' || scope === 'quality-fixtures/runs') && /-\d{13}(?:-\d+-\d+)?$/.test(name)
      const report = reportScopes.includes(scope) && /^(?:desktop-(?:fixture|(?:build|packaged)-live)|combined|mobile|android-(?:tv|mobile|hd)|devices)(?:\.json|-quality\.json)?$/.test(name)
      if (!legacy && !report && !(manifest && manifest.scope === scope && manifest.runId === name)) continue
      const age = Math.max(0, Date.now() - entry.mtimeMs)
      const reason = retainReason(manifest, age, maxAgeMs)
      if (reason) {
        retained.push({ path: relative(root, path), reason })
        continue
      }
      if (!dryRun) rmSync(path, { recursive: true, force: true, maxRetries: 3, retryDelay: 100 })
      removed.push({ path: relative(root, path), ageMs: Math.round(age) })
    }
  }
  return { root: tempRoot, maxAgeMs, dryRun, removed, retained }
}

function directoryBytes(path) {
  const entry = lstatSync(path, { throwIfNoEntry: false })
  if (!entry || entry.isSymbolicLink()) return 0
  if (!entry.isDirectory()) return entry.size
  return readdirSync(path).reduce((total, name) => total + directoryBytes(join(path, name)), 0)
}

function tempStatus() {
  const scopes = [...managedScopes, ...reportScopes].map(scope => {
    const dir = scopePath(scope)
    return { scope, runs: dir ? readdirSync(dir).length : 0, bytes: dir ? directoryBytes(dir) : 0 }
  })
  return { root: tempRoot, scopes }
}

module.exports = { tempRoot, createTempRun, pruneTemp, tempStatus }
