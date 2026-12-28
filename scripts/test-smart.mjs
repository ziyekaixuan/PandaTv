import { execFileSync, spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { changedTargets, isTvParityInput } from './changed-targets.mjs'
import { normalizeProfile, prepareDevice, releaseDevice } from './device-manager.mjs'

const root = fileURLToPath(new URL('..', import.meta.url))
const allProfiles = ['tv', 'mobile', 'hd']
const webProjects = {
  desktop: '--project=desktop-fixture',
  live: '--project=desktop-live',
  mobile: '--config=playwright.mobile.config.ts',
}
const platformScopes = [...Object.keys(webProjects), 'device', 'tv-parity']
const allScopes = ['unit', 'release', ...platformScopes]
const fixturePlatforms = ['desktop', 'mobile']
const fullscreenTest = 'tests/mobile-fullscreen.test.ts'
const areas = {
  search: {
    platforms: fixturePlatforms,
    files: ['tests/mobile-back-navigation.test.ts'],
    patterns: [/\b(?:search|Search)(?:es)?\b/.source],
  },
  player: {
    platforms: fixturePlatforms,
    files: ['tests/video-frame.test.ts'],
    mobileFiles: [fullscreenTest, 'tests/mobile-playback.test.ts'],
    patterns: ['player', 'playback', 'fullscreen', 'danmu', 'seek', 'HLS', 'episode', 'video', 'rotation'],
  },
  mobileFullscreen: { platforms: ['mobile'], files: [fullscreenTest], patterns: ['fullscreen'] },
}

function gitFiles() {
  const output = execFileSync('git', ['status', '--porcelain=v1', '-z', '--untracked-files=all', '--no-renames'], { cwd: root, encoding: 'utf8' })
  return parseGitStatus(output)
}

export function parseGitStatus(output) {
  return output.split('\0').filter(Boolean).map(line => ({ path: line.slice(3), status: line.slice(0, 2) }))
}

function parseArgs(argv) {
  const options = { mode: undefined, scopes: [], profiles: [], list: false, perf: false, extra: [], hasGrep: false }
  let forwarding = false
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]
    const grep = /^(-g|--grep)(?:=(.*))?$/s.exec(arg)
    if (grep) {
      const [, flag, inline] = grep
      const value = inline ?? argv[++i]
      if (!value?.trim() || (inline === undefined && value.startsWith('-'))) {
        throw new Error('Missing value for ' + flag)
      }
      options.hasGrep = true
      if (inline === undefined || flag === '-g') options.extra.push(flag, value)
      else options.extra.push(arg)
    } else if (forwarding) options.extra.push(arg)
    else if (arg === '--') forwarding = true
    else if (['--quick', '--all', '--changed'].includes(arg)) {
      const mode = arg.slice(2)
      if (options.mode && options.mode !== mode) throw new Error('Conflicting modes: --' + options.mode + ' and ' + arg)
      options.mode = mode
    } else if (arg === '--list') options.list = true
    else if (arg === '--perf') options.perf = true
    else {
      const match = /^--(scope|platform|profile|device)(?:=(.*))?$/.exec(arg)
      if (!match) throw new Error('Unknown option: ' + arg)
      const value = match[2] ?? argv[++i]
      if (['profile', 'device'].includes(match[1])) {
        const profile = normalizeProfile(value)
        if (!profile) throw new Error('Unknown device profile: ' + value)
        options.profiles.push(profile)
      } else {
        if (!['search', 'player', ...allScopes].includes(value)) {
          throw new Error('Unknown test scope: ' + value)
        }
        options.scopes.push(value)
      }
    }
  }
  options.mode ??= 'changed'
  if (options.mode === 'quick') {
    const hasPlatform = options.scopes.some(scope => platformScopes.includes(scope))
    if (hasPlatform || options.profiles.length || options.extra.length || options.perf) {
      throw new Error('--quick cannot be combined with browser or device options')
    }
  }
  return options
}

function affected(paths) {
  const scopes = new Set()
  const profiles = []
  const related = []
  const tests = []
  for (const entry of paths) {
    const { path, status = '' } = typeof entry === 'string' ? { path: entry } : entry
    if (/^(?:src|tests)\/.*\.test\.tsx?$/.test(path)) {
      // A removed test has no file to run, and may also be in a feature's fixed file list.
      if (status.includes('D')) scopes.add('unit')
      else tests.push(path)
      continue
    }
    if (path === 'vitest.config.ts' || path.startsWith('tests/fixtures/')) {
      scopes.add('unit')
      continue
    }
    if (path === 'src/mobile/window.ts') {
      scopes.add('mobileFullscreen')
      profiles.push('mobile', 'hd')
      continue
    }
    if (/^(?:src|tests)\/.*\.tsx?$/.test(path)) related.push(path)
    if (/^scripts\/.*\.[mc]js$|^configs\/test-devices/.test(path)) scopes.add('release')
    if (path.startsWith('android/')) profiles.push('mobile', 'hd')
    if (/^(tv\/|src\/tvbox-runtime\/|src\/shared\/rules\/)/.test(path)) profiles.push('tv')
    if (isTvParityInput(path)) scopes.add('tv-parity')
    if (/^src\/mobile\/(?:bridge|native-bridge)\.ts$/.test(path)) profiles.push('mobile')
    const broad = /^(?:package(?:-lock)?\.json$|tsconfig\.json$|versions\.json$|resources\/)/.test(path)
    if (broad) scopes.add('unit')
    if (!broad && !/^(?:src\/|e2e\/|(?:electron\.vite|vite|playwright)\.)/.test(path)) continue
    if (/^src\/renderer\/(?:router|.*[Ss]earch)/.test(path)) scopes.add('search')
    else if (/^src\/renderer\/(?:Player|player-|video-frame|.*[Dd]anmu)/.test(path)) scopes.add('player')
    else if (/^e2e\/.*\.live\./.test(path)) scopes.add('live')
    else if (/^e2e\/android\.device\./.test(path)) profiles.push(...allProfiles)
    else if (/^src\/mobile\/|^e2e\/mobile[.-]|^playwright\.mobile\.|^src\/renderer\/styles\/mobile/.test(path)) scopes.add('mobile')
    else {
      const targets = changedTargets([path])
      if (targets.desktop && !/^src\/tvbox-runtime\//.test(path)) scopes.add('desktop')
      if (targets.android) scopes.add('mobile')
    }
  }
  return { scopes: [...scopes], profiles, related, tests }
}

export function selectPlan(argv, paths) {
  const options = parseArgs(argv)
  let { scopes, profiles } = options
  let related = []
  let tests = []
  if (options.mode === 'all') {
    scopes = allScopes
  } else if (!scopes.length && !profiles.length) {
    if (options.mode === 'quick') scopes = ['unit']
    else ({ scopes, profiles, related, tests } = affected(paths ?? gitFiles()))
  }
  const selectedAreas = Object.entries(areas).filter(([name]) => scopes.includes(name)).map(([, area]) => area)
  const manualPlatforms = options.scopes.filter(scope => fixturePlatforms.includes(scope))
  const includeMobile = !manualPlatforms.length || manualPlatforms.includes('mobile')
  const files = new Set([...related, ...tests])
  for (const area of selectedAreas) {
    if (includeMobile) area.mobileFiles?.forEach(file => files.add(file))
    area.files.forEach(file => files.add(file))
  }
  const commands = []
  const workers = ['--pool=threads', '--maxWorkers=1']
  if (scopes.includes('unit')) commands.push(['vitest', 'run', ...workers])
  else if (related.length) commands.push(['vitest', 'related', '--run', ...workers, '--passWithNoTests', ...files])
  else if (files.size) commands.push(['vitest', 'run', ...workers, ...files])
  if (scopes.includes('release')) commands.push(['npm', 'run', 'test:release'])
  if (scopes.includes('tv-parity')) {
    commands.push(
      ['node', 'scripts/export-tv-vectors.mjs', '--check'],
      ['npm', 'run', 'build:tvbox'],
      ['tv/gradlew', '-p', 'tv', 'testDebugUnitTest', 'lintRelease', 'assembleRelease'],
    )
  }
  if (options.mode !== 'quick') {
    for (const [scope, project] of Object.entries(webProjects)) {
      // Manual platforms narrow an area. A platform inferred from a path needs its full suite.
      const selected = scopes.includes(scope)
      if (manualPlatforms.length && !selected) continue
      const full = selected && !manualPlatforms.length
      const patterns = full ? [] : selectedAreas.filter(area => area.platforms.includes(scope)).flatMap(area => area.patterns)
      if (!selected && !patterns.length) continue
      const grep = patterns.length && !options.hasGrep ? ['-g', [...new Set(patterns)].join('|')] : []
      commands.push(['playwright', 'test', project, ...grep, ...options.extra])
    }
    if (scopes.includes('device') && !profiles.length) profiles = allProfiles
  }
  if (options.perf) {
    const hasPageProbe = commands.some(([tool, ...args]) => tool === 'playwright' && (
      args.includes('--config=playwright.mobile.config.ts') || args.some(arg => arg.startsWith('--project=desktop'))
    )) ||
      profiles.some(profile => profile === 'mobile' || profile === 'hd')
    if (!hasPageProbe) throw new Error('--perf requires desktop, live, mobile, or mobile/hd device tests')
  }
  return { mode: options.mode, list: options.list, perf: options.perf, commands, profiles: [...new Set(profiles)] }
}

function run(command, args, { cwd = root, env = {} } = {}) {
  const result = spawnSync(command, args, { cwd, stdio: 'inherit', env: { ...process.env, ...env }, windowsHide: true })
  if (result.error) throw result.error
  if (result.status !== 0) throw new Error(command + ' failed (' + (result.signal || result.status) + ')')
}

function npmRun(script) {
  if (process.env.npm_execpath) run(process.execPath, [process.env.npm_execpath, 'run', script])
  else if (process.platform === 'win32') run('cmd.exe', ['/d', '/c', 'npm.cmd', 'run', script])
  else run('npm', ['run', script])
}

function ensureMobileBundle() {
  const verified = spawnSync(process.execPath, ['scripts/mobile-bundle.mjs', 'verify'], { cwd: root, windowsHide: true })
  if (verified.status !== 0) npmRun('build:mobile')
}

function gradle(platform, args) {
  const cwd = join(root, platform)
  if (process.platform === 'win32') run('cmd.exe', ['/d', '/c', 'gradlew.bat', ...args], { cwd })
  else run('./gradlew', args, { cwd })
}

function buildApk(platform, tvBoxBuilt) {
  if (platform === 'tv') {
    if (!tvBoxBuilt) npmRun('build:tvbox')
  } else ensureMobileBundle()
  gradle(platform, ['-PpandaQa', 'assembleDebug'])
  const dir = join(root, platform, 'app/build/outputs/apk/debug')
  const metadata = JSON.parse(readFileSync(join(dir, 'output-metadata.json'), 'utf8'))
  const application = platform === 'tv' ? 'app.panda.tv.qa' : 'app.panda.mobile.qa'
  if (metadata.applicationId !== application) throw new Error('Unexpected QA application ID: ' + metadata.applicationId)
  return join(dir, metadata.elements[0].outputFile)
}

function runDevices(profiles, tvBoxBuilt) {
  const artifacts = new Map()
  const results = []
  for (const profile of profiles) {
    let session
    const result = { profile, status: 'failed' }
    results.push(result)
    try {
      session = prepareDevice({ profile })
      if (session.status !== 'ready') {
        result.status = session.status
        result.reason = session.reason
        continue
      }
      result.source = session.source
      result.serial = session.serial
      const platform = profile === 'tv' ? 'tv' : 'android'
      if (!artifacts.has(platform)) artifacts.set(platform, buildApk(platform, tvBoxBuilt))
      run(session.adb, ['-s', session.serial, 'install', '-r', artifacts.get(platform)])
      run(process.execPath, ['node_modules/@playwright/test/cli.js', 'test', '--config=playwright.mobile.config.ts'], {
        env: { PANDA_QA_PROFILE: profile, PANDA_QA_ADB: session.adb, PANDA_QA_SERIAL: session.serial },
      })
      result.status = 'passed'
    } catch (error) {
      result.reason = error.message
    } finally {
      if (session?.startedByTest && !releaseDevice(session).released) {
        result.status = 'failed'
        result.reason = 'MuMu shutdown failed'
      }
      console.log('[device]', profile, result.status, result.reason || session?.serial)
    }
  }
  const dir = join(root, '.tmp/e2e-reports')
  mkdirSync(dir, { recursive: true })
  writeFileSync(join(dir, 'devices.json'), JSON.stringify(results, null, 2) + '\n')
  return results.some(result => result.status === 'failed')
}

function main() {
  const plan = selectPlan(process.argv.slice(2))
  if (plan.list) return console.log(JSON.stringify(plan, null, 2))
  if (!plan.commands.length && !plan.profiles.length) return console.log('[smart-test] 没有命中相关测试')
  if (plan.perf) process.env.PANDA_ENFORCE_PERF = '1'
  let desktopBuilt = false
  for (const [tool, ...args] of plan.commands) {
    console.log('[smart-test]', tool, ...args)
    if (tool === 'node') run(process.execPath, args)
    else if (tool === 'tv/gradlew') gradle('tv', args.slice(2))
    else if (tool === 'npm') npmRun(args[1])
    else if (tool === 'vitest') run(process.execPath, ['node_modules/vitest/vitest.mjs', ...args])
    else {
      if (args.includes('--config=playwright.mobile.config.ts')) {
        if (!process.env.PANDA_E2E_MOBILE_BUNDLE) ensureMobileBundle()
      } else {
        if (!desktopBuilt && !process.env.PANDA_E2E_EXECUTABLE) npmRun('build:bundle')
        desktopBuilt = true
        if (args.includes('--project=desktop-fixture') && !existsSync(join(root, '.tmp/quality-fixtures/media/720/playback.mp4'))) npmRun('test:media')
      }
      const fixture = args.includes('--project=desktop-fixture')
      run(process.execPath, ['node_modules/@playwright/test/cli.js', ...args], {
        env: { npm_lifecycle_event: fixture ? 'test:e2e:fixture' : 'test:e2e' },
      })
    }
  }
  const tvBoxBuilt = plan.commands.some(([tool, , script]) => tool === 'npm' && script === 'build:tvbox')
  if (plan.profiles.length && runDevices(plan.profiles, tvBoxBuilt)) process.exitCode = 1
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { main() } catch (error) {
    console.error('[smart-test]', error.message)
    process.exitCode = 1
  }
}
