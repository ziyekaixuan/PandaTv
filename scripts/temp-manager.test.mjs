import { afterEach, test } from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, readFileSync, rmSync, utimesSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { createTempRun, pruneTemp, tempRoot } from './temp-manager.cjs'
import { parseTempArgs } from './temp-manager.mjs'

const scopes = ['temp-manager-test']

test('accepts both age syntaxes and rejects invalid cleanup options before pruning', () => {
  for (const command of ['clean', 'prune']) {
    for (const args of [['--older-than=12h'], ['--older-than', '12h']]) {
      assert.deepEqual(parseTempArgs([command, ...args, '--dry-run']), { command, maxAgeMs: 43_200_000, dryRun: true })
    }
    for (const args of [
      ['--dryrun'], ['--older-than'], ['--older-than='], ['--older-than', '--dry-run'],
      ['--older-than=12h', '--older-than=0h'], ['--older-than=invalid'], ['12h'],
    ]) assert.throws(() => parseTempArgs([command, ...args]))
  }
  assert.equal(parseTempArgs(['clean']).maxAgeMs, 0)
  assert.equal(parseTempArgs(['prune']).maxAgeMs, undefined)
})

const created = []
afterEach(() => { for (const path of created.splice(0)) rmSync(path, { recursive: true, force: true }) })

test('removes passed managed runs while keeping failed evidence', () => {
  const passed = createTempRun('temp-manager-test', 'passed')
  const failed = createTempRun('temp-manager-test', 'failed')
  created.push(passed.path, failed.path)
  writeFileSync(join(passed.path, 'result.json'), '{}')
  writeFileSync(join(failed.path, 'failure.png'), 'evidence')
  passed.finalize({ success: true })
  failed.finalize({ success: false })
  assert.equal(existsSync(passed.path), Boolean(process.env.CI) || process.env.PANDA_KEEP_TEST_ARTIFACTS === '1')
  assert.equal(existsSync(failed.path), true)
  assert.throws(() => createTempRun('../', 'escape'), /Unknown temporary scope/)
})

test('prunes stale managed runs and never leaves the temporary root', () => {
  const run = createTempRun('temp-manager-test', 'old')
  created.push(run.path)
  run.finalize({ success: false })
  const manifestPath = join(run.path, '.panda-temp.json')
  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
  manifest.pid = 999999
  writeFileSync(manifestPath, JSON.stringify(manifest))
  const old = new Date(Date.now() - 10 * 24 * 60 * 60 * 1000)
  utimesSync(run.path, old, old)
  const result = pruneTemp({ scopes, maxAgeMs: 24 * 60 * 60 * 1000 })
  assert.equal(result.removed.some(entry => entry.path.includes('temp-manager-test\\old-') || entry.path.includes('temp-manager-test/old-')), true)
  assert.equal(existsSync(run.path), false)
  assert.equal(existsSync(tempRoot), true)
})

test('does not remove an active process run', () => {
  const run = createTempRun('temp-manager-test', 'active')
  created.push(run.path)
  const result = pruneTemp({ scopes, maxAgeMs: 0 })
  assert.equal(result.retained.some(entry => entry.path.includes('temp-manager-test\\active-') || entry.path.includes('temp-manager-test/active-')), true)
  assert.equal(existsSync(run.path), true)
})

test('removes an interrupted run after its grace period', () => {
  const run = createTempRun('temp-manager-test', 'interrupted')
  created.push(run.path)
  const manifestPath = join(run.path, '.panda-temp.json')
  const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'))
  manifest.pid = 999999
  writeFileSync(manifestPath, JSON.stringify(manifest))
  const old = new Date(Date.now() - 11 * 60 * 1000)
  utimesSync(run.path, old, old)
  const result = pruneTemp({ scopes })
  assert.equal(result.removed.some(entry => entry.path.includes('temp-manager-test\\interrupted-') || entry.path.includes('temp-manager-test/interrupted-')), true)
  assert.equal(existsSync(run.path), false)
})
