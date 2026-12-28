import test from 'node:test'
import assert from 'node:assert/strict'
import { parseGitStatus, selectPlan } from './test-smart.mjs'

const unit = ['vitest', 'run', '--pool=threads', '--maxWorkers=1']
const desktop = '--project=desktop-fixture'
const mobile = '--config=playwright.mobile.config.ts'
const fullscreenTest = 'tests/mobile-fullscreen.test.ts'

function titleFilter(command) {
  const index = command.indexOf('-g')
  assert.ok(index >= 0, 'expected a title filter on ' + command.join(' '))
  return new RegExp(command[index + 1])
}

test('empty and documentation-only changes select nothing', () => {
  for (const paths of [[], ['docs/testing.md']]) {
    const plan = selectPlan(['--changed'], paths)
    assert.deepEqual(plan.commands, [])
    assert.deepEqual(plan.profiles, [])
  }
})

test('test-only changes run the changed files directly and Vitest config selects only the full unit suite', () => {
  const tests = [fullscreenTest, 'src/renderer/router.test.ts', 'src/shared/rules/example.test.ts']
  const plan = selectPlan([], [...tests, fullscreenTest])
  assert.deepEqual(plan.commands, [[...unit, ...tests]])
  assert.deepEqual(plan.profiles, [])
  const config = selectPlan([], ['vitest.config.ts', ...tests])
  assert.deepEqual(config.commands, [unit])
  assert.deepEqual(config.profiles, [])
})

test('mobile CSS and native changes each select their own layer', () => {
  const web = selectPlan([], ['src/renderer/styles/mobile.css'])
  assert.deepEqual(web.profiles, [])
  assert.deepEqual(web.commands, [['playwright', 'test', mobile]])
  assert.deepEqual(selectPlan([], ['e2e/mobile-fixture.ts']).commands, web.commands)
  for (const path of ['e2e/global-setup.ts', 'e2e/quality-reporter.ts', 'e2e/quality-performance.ts']) {
    assert.deepEqual(selectPlan([], [path]).commands.map(command => command[2]), [desktop, mobile], path)
  }
  assert.deepEqual(selectPlan([], ['android/app/src/main/MainActivity.kt']).profiles, ['mobile', 'hd'])
  assert.deepEqual(selectPlan([], ['tv/app/build.gradle.kts']).profiles, ['tv'])
})

test('staged and unstaged deletions run the remaining suite without stale paths', () => {
  for (const status of ['D ', ' D', 'MD']) {
    const deleted = parseGitStatus(status + ' ' + fullscreenTest + '\0')
    assert.deepEqual(selectPlan([], deleted).commands, [unit])
    const mixed = selectPlan([], [...deleted, 'src/renderer/Player.tsx', 'tests/new.test.ts'])
    assert.deepEqual(mixed.commands[0], unit)
    assert.equal(mixed.commands.length, 3)
  }
  const changed = parseGitStatus('?? tests/new file.test.ts\0M  tests/已暂存.test.ts\0 M src/foo.test.ts\0')
  assert.deepEqual(selectPlan([], changed).commands, [[...unit, 'tests/new file.test.ts', 'tests/已暂存.test.ts', 'src/foo.test.ts']])
})

test('shared rules check TV parity once before smoke tests, even without a device', () => {
  const checks = [
    ['node', 'scripts/export-tv-vectors.mjs', '--check'],
    ['npm', 'run', 'build:tvbox'],
    ['tv/gradlew', '-p', 'tv', 'testDebugUnitTest', 'lintRelease', 'assembleRelease'],
  ]
  const only = selectPlan(['--scope', 'tv-parity'])
  assert.deepEqual(only.commands, checks)
  assert.deepEqual(only.profiles, [])
  const plan = selectPlan([], ['src/shared/rules/buffer.ts', 'src/shared/rules/health.ts', 'tv/app/build.gradle.kts'])
  assert.deepEqual(plan.profiles, ['tv'])
  for (const { commands } of [plan, selectPlan(['--all'])]) {
    assert.deepEqual(commands.filter(([tool, , script]) =>
      tool === 'node' || tool === 'tv/gradlew' || script === 'build:tvbox'), checks)
  }
  assert.throws(() => selectPlan(['--quick', '--scope', 'tv-parity']), /--quick/)
})

test('each TV vector input selects parity checks and mixed changes run them once', () => {
  const paths = [
    'src/contract/rules.ts', 'src/shared/playback-rules.ts', 'src/shared/source-rules.ts',
    'src/main/data/normalize.ts', 'src/main/playback/delivery.ts', 'src/shared/title-search.ts',
    'resources/rule-calibration.json', 'resources/play-sources.json', 'resources/search-titles.tsv',
    'scripts/local-source-rules.ts', 'scripts/export-tv-vectors.ts', 'scripts/export-tv-vectors.mjs',
    'docs/evidence/manifest-example.m3u8', 'tv/app/src/test/resources/media-heads.json',
    'tv/app/src/test/resources/golden-vectors.json', 'tv/app/src/main/assets/rule-calibration.json',
  ]
  const checks = selectPlan(['--scope=tv-parity']).commands
  for (const input of [...paths.map(path => [path]), paths]) {
    const { commands } = selectPlan(['--changed'], input)
    assert.deepEqual(commands.filter(([tool, , script]) =>
      tool === 'node' || tool === 'tv/gradlew' || script === 'build:tvbox'), checks, input.join(', '))
  }
})

test('script tests and the desktop performance entry keep their existing commands', () => {
  const release = selectPlan([], ['scripts/test-smart.test.mjs'])
  assert.deepEqual(release.commands, [['npm', 'run', 'test:release']])
  assert.deepEqual(release.profiles, [])
  const plan = selectPlan(['--scope', 'desktop', '--perf', '--list'])
  assert.equal(plan.list, true)
  assert.equal(plan.perf, true)
  assert.deepEqual(plan.commands, [['playwright', 'test', desktop]])
  assert.ok(selectPlan(['--scope', 'search', '--perf']).commands.some(command => command.includes(mobile)))
  assert.throws(() => selectPlan(['--scope', 'unit', '--perf']), /--perf requires/)
  assert.throws(() => selectPlan(['--profile', 'tv', '--perf']), /--perf requires/)
})

test('router changes and search scope match search words in both suites', () => {
  for (const plan of [selectPlan([], ['src/renderer/router.ts']), selectPlan(['--scope', 'search'])]) {
    assert.ok(plan.commands[0].includes('tests/mobile-back-navigation.test.ts'))
    assert.deepEqual(plan.commands.slice(1).map(command => command[2]), [desktop, mobile])
    for (const command of plan.commands.slice(1)) {
      const filter = titleFilter(command)
      assert.match('partial search crosses the desktop bridge', filter)
      assert.match('Search suggestions', filter)
      assert.match('title and actor searches recover a listed series', filter)
      assert.doesNotMatch('changing channel sort loads the new query without URLSearchParams.size', filter)
    }
    assert.deepEqual(plan.profiles, [])
  }
})

test('mobile window changes select only fullscreen regressions and both mobile devices', () => {
  const plan = selectPlan([], ['src/mobile/window.ts'])
  assert.deepEqual(plan.commands[0], [...unit, fullscreenTest])
  assert.deepEqual(plan.commands.slice(1).map(command => command[2]), [mobile])
  const filter = titleFilter(plan.commands[1])
  assert.match('a rejected native fullscreen request rolls back state', filter)
  assert.match('tablet keeps playing through fullscreen rotation', filter)
  assert.doesNotMatch('tablet home keeps the anime ranking and its scores available across rotation', filter)
  assert.doesNotMatch('mobile playback keeps a valid catalogue record', filter)
  assert.deepEqual(plan.profiles, ['mobile', 'hd'])
})

test('manual platforms narrow business scopes without expanding to a full suite', () => {
  const plan = selectPlan(['--scope', 'player', '--platform=desktop'])
  assert.deepEqual(plan.commands[0], [...unit, 'tests/video-frame.test.ts'])
  assert.deepEqual(plan.commands.slice(1).map(command => command[2]), [desktop])
  assert.match('the player adds late lines', titleFilter(plan.commands[1]))
  assert.deepEqual(plan.profiles, [])
  const phone = selectPlan(['--scope=mobile', '--scope=search'])
  assert.deepEqual(phone.commands.slice(1).map(command => command[2]), [mobile])
  assert.match('actor searches', titleFilter(phone.commands[1]))
  const both = selectPlan(['--scope=desktop', '--scope=mobile', '--scope=search'])
  assert.deepEqual(both.commands, selectPlan(['--scope=search']).commands)
})

test('automatic changes union filters per platform and a full suite subsumes only its own filters', () => {
  const paths = ['src/renderer/router.ts', 'src/mobile/window.ts', fullscreenTest]
  for (const input of [paths, paths.toReversed()]) {
    const plan = selectPlan([], input)
    assert.equal(plan.commands[0][1], 'related')
    assert.equal(plan.commands[0].filter(arg => arg === fullscreenTest).length, 1)
    assert.deepEqual(plan.commands.slice(1).map(command => command[2]), [desktop, mobile])
    assert.match('actor searches', titleFilter(plan.commands[1]))
    assert.doesNotMatch('fullscreen lock', titleFilter(plan.commands[1]))
    assert.match('actor searches', titleFilter(plan.commands[2]))
    assert.match('fullscreen lock', titleFilter(plan.commands[2]))
    assert.deepEqual(plan.profiles, ['mobile', 'hd'])
  }
  const mixed = selectPlan([], [...paths, 'src/renderer/styles/mobile.css'])
  assert.match('search suggestions', titleFilter(mixed.commands[1]))
  assert.deepEqual(mixed.commands[2], ['playwright', 'test', mobile])
  const fixture = selectPlan([], ['vitest.config.ts', 'e2e/quality.fixture.spec.ts', 'src/mobile/window.ts'])
  assert.deepEqual(fixture.commands[0], unit)
  assert.deepEqual(fixture.commands[1], ['playwright', 'test', desktop])
  assert.match('fullscreen lock', titleFilter(fixture.commands[2]))
})

test('a full player regression already covers mobile fullscreen cases', () => {
  const player = selectPlan([], ['src/renderer/Player.tsx'])
  const combined = selectPlan([], ['src/renderer/Player.tsx', 'src/mobile/window.ts'])
  assert.deepEqual(combined.commands, player.commands)
  assert.deepEqual(combined.profiles, ['mobile', 'hd'])
})

test('explicit scopes combine once, keep regular expressions literal, and reject invalid profiles', () => {
  const plan = selectPlan(['--scope=search', '--scope', 'player', '--profile', 'phone', '--device=mobile'])
  assert.deepEqual(plan.profiles, ['mobile'])
  assert.equal(plan.commands.length, 3)
  assert.match('actor searches', titleFilter(plan.commands[1]))
  assert.match('fullscreen lock', titleFilter(plan.commands[1]))
  assert.throws(() => selectPlan(['--profile', 'typo']), /Unknown device profile/)
  assert.throws(() => selectPlan(['--scope']), /Unknown test scope/)
})

test('quick runs are local and broad inputs do not limit unit coverage to one changed file', () => {
  assert.deepEqual(selectPlan(['--quick']).commands, [unit])
  const small = selectPlan(['--quick', '--scope', 'search'])
  assert.equal(small.commands.length, 1)
  assert.equal(small.commands[0][0], 'vitest')
  const broad = selectPlan([], ['package-lock.json', 'tests/mobile-fullscreen.test.ts'])
  assert.equal(broad.commands[0][1], 'run')
  assert.ok(!broad.commands[0].includes('tests/mobile-fullscreen.test.ts'))
  assert.deepEqual(selectPlan(['--all']).profiles, ['tv', 'mobile', 'hd'])
  assert.deepEqual(selectPlan(['--scope', 'device', '--profile', 'hd']).profiles, ['hd'])
})

test('quick rejects conflicting modes, browser and device requests in either order', () => {
  for (const args of [
    ['--all'], ['--changed'], ['--scope=desktop'], ['--platform', 'mobile'], ['--scope=live'],
    ['--scope=device'], ['--profile', 'phone'], ['--device=hd'], ['--perf'], ['-g', 'search'],
  ]) {
    assert.throws(() => selectPlan(['--quick', ...args]), /--quick/)
    assert.throws(() => selectPlan([...args, '--quick']), /--quick/)
  }
  assert.throws(() => selectPlan(['--quick', '--', '--headed']), /--quick/)
})

test('grep requires a value even when forwarded after the separator', () => {
  for (const args of [['-g'], ['--grep', ''], ['-g', '--list'], ['--grep='], ['--', '-g'], ['--', '--grep', '--headed']]) {
    assert.throws(() => selectPlan(['--scope=search', ...args]), /Missing value.*-g/)
  }
})

test('extra options preserve the area filter unless an explicit grep overrides it', () => {
  const scope = ['--scope=search', '--platform=desktop']
  const extras = ['--workers=1', '--grep-invert', 'slow']
  const defaults = selectPlan(scope).commands[1]
  assert.match('actor searches', titleFilter(defaults))
  assert.deepEqual(selectPlan([...scope, '--', ...extras]).commands[1], [...defaults, ...extras])
  const grep = ['-g', 'a (literal|pattern)$']
  const custom = selectPlan([...scope, ...grep, '--', ...extras])
  assert.deepEqual(custom.commands[1], ['playwright', 'test', desktop, ...grep, ...extras])
  for (const forwarded of [['--grep=custom'], ['--grep', 'custom'], ['-g', 'custom']]) {
    const plan = selectPlan([...scope, '--', ...forwarded])
    assert.deepEqual(plan.commands[1], ['playwright', 'test', desktop, ...forwarded])
  }
})
