import test, { after, beforeEach, mock } from 'node:test'
import assert from 'node:assert/strict'
import childProcess from 'node:child_process'
import fs from 'node:fs'
import { syncBuiltinESMExports } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'

// Run the unmodified module with its own config and lock root. Stub discovery and
// every subprocess before importing it, even on hosts with MuMu and ADB installed.
const root = fs.mkdtempSync(join(tmpdir(), 'panda-device-test-'))
const script = join(root, 'scripts', 'device-manager.mjs')
const lock = join(root, '.tmp', 'mumu-create.lock')
const adb = join(root, 'adb.exe')
const cli = join(root, 'nx_main', 'mumu-cli.exe')
const originalEnv = process.env
const platform = Object.getOwnPropertyDescriptor(process, 'platform')
const exists = fs.existsSync
const env = { PANDA_MUMU_HOME: root, PANDA_ADB: adb }
let device

after(() => {
  mock.restoreAll()
  syncBuiltinESMExports()
  process.env = originalEnv
  Object.defineProperty(process, 'platform', platform)
  fs.rmSync(root, { recursive: true, force: true })
})

for (const folder of ['scripts', 'configs', '.tmp']) fs.mkdirSync(join(root, folder))
fs.copyFileSync(new URL('./device-manager.mjs', import.meta.url), script)
fs.copyFileSync(new URL('../configs/test-devices.json', import.meta.url), join(root, 'configs', 'test-devices.json'))
process.env = { ...env }
Object.defineProperty(process, 'platform', { value: 'win32' })
mock.method(childProcess, 'spawnSync', () => ({ status: 1, stdout: '' }))
mock.method(childProcess, 'execFileSync', (command, args) => {
  assert.ok(command === adb || command === cli)
  device.calls.push(args.join(' '))
  const reply = device.override?.(args)
  if (reply !== undefined) return reply
  return command === adb ? adbResponse(args) : mumuResponse(args)
})
mock.method(fs, 'existsSync', path => {
  if (path === adb || path === cli) return device.tools.has(path)
  return path.startsWith(root) && exists(path)
})
mock.method(process, 'kill', (pid, signal) => {
  assert.equal(signal, 0)
  if (pid === 1234) throw Object.assign(new Error('exited'), { code: 'ESRCH' })
  if (pid === 5678) throw Object.assign(new Error('denied'), { code: 'EPERM' })
  return true
})
syncBuiltinESMExports()

const {
  classifyDevice, deviceProfiles, matchProfileInstance, mergeDeviceConfig, normalizeProfile,
  parseInstances, planInstance, prepareDevice, releaseDevice, runDeviceCommand, settingsChanges,
} = await import(pathToFileURL(script))

function mobile(running = false) {
  return {
    index: '7', name: 'Panda Mobile QA', android_version: '15.0', is_process_started: running,
    is_android_started: running, player_state: running ? 'start_finished' : 'stopped',
    adb_host_ip: '127.0.0.1', adb_port: 16384, pid: running ? 222 : undefined,
  }
}

function adbResponse(args) {
  if (args[0] === 'devices') return 'List of devices attached\n' + device.devices
  if (args[0] === 'connect') return 'connected'
  if (args[3] === 'getprop') return '1'
  if (args[3] === 'pm') return 'feature:android.hardware.touchscreen'
  if (args[4] === 'size') return 'Physical size: 1080x1920'
  if (args[4] === 'density') return 'Physical density: 480'
  assert.fail('Unexpected ADB call ' + args.join(' '))
}

function mumuResponse(args) {
  const [action, , index, operation, key, , value] = args
  const row = device.instances.find(item => item.index === index)
  if (action === 'info') return JSON.stringify(index === 'all' ? device.instances : row ?? {})
  if (action === 'create') device.instances.push({ ...mobile(), name: 'New instance' })
  else if (action === 'rename') row.name = key
  else if (action === 'setting' && operation === '--all') return JSON.stringify(device.settings)
  else if (action === 'setting') device.settings[key] = value
  else if (operation === 'launch') Object.assign(row, mobile(true), { name: row.name, index: row.index })
  else if (operation === 'shutdown') row.is_process_started = false
  else assert.fail('Unexpected MuMu call ' + args.join(' '))
  return ''
}

beforeEach(t => {
  process.env = { ...env }
  device = {
    calls: [], instances: [], devices: '', tools: new Set([cli, adb]),
    settings: { vm_cpu: 4, vm_mem: 6, max_frame_rate: 60, resolution_width: 1080, resolution_height: 1920, resolution_dpi: 480 },
  }
  let now = Date.now()
  t.mock.method(Date, 'now', () => now)
  t.mock.method(Atomics, 'wait', (_view, _index, _value, ms) => { now += ms })
  t.after(() => {
    for (const file of fs.readdirSync(join(root, '.tmp'))) {
      fs.rmSync(join(root, '.tmp', file), { recursive: true, force: true })
    }
  })
})

function mutations() {
  return device.calls.filter(call => /^(create|rename|control) |^setting .* --key /.test(call))
}

test('normalizes the three supported Panda QA profiles', () => {
  assert.equal(normalizeProfile('tv'), 'tv')
  assert.equal(normalizeProfile('Panda Mobile QA'), 'mobile')
  assert.equal(normalizeProfile('tablet'), 'hd')
  assert.equal(normalizeProfile('unknown'), undefined)
})

test('invalid device arguments fail before discovery or automatic selection', () => {
  device.devices = 'other-phone device'
  const discovery = childProcess.spawnSync.mock.callCount()
  for (const args of [
    ['--serial'], ['--serial='], ['--serial', '  '], ['--serial', '--no-start'],
    ['--index'], ['--index='], ['--index=-1'], ['--index', '1.5'], ['--index', 'abc'],
    ['--profile'], ['--profile='], ['--profile=unknown'], ['--serail=usb'], ['usb'],
    ['--serial=usb', '--serial', 'other-phone'], ['--index=0', '--index=1'],
    ['--profile=phone', '--profile=tv'], ['--no-start=false'],
  ]) {
    assert.throws(() => runDeviceCommand(['prepare', ...args]), args.join(' '))
  }
  assert.throws(() => runDeviceCommand(['list', '--serial=usb']))
  assert.equal(childProcess.spawnSync.mock.callCount(), discovery)
  assert.deepEqual(device.calls, [])
})

test('device CLI honors both value formats, target precedence, aliases and startup flags', () => {
  device.devices = 'other-phone device\nmy-tablet device'
  process.env.PANDA_DEVICE_PROFILE = 'phone'
  process.env.PANDA_DEVICE_SERIAL = 'other-phone'
  const tablet = runDeviceCommand(['prepare', '--profile=tablet', '--index', '7', '--serial=my-tablet'])
  assert.equal(tablet.profile, 'hd')
  assert.equal(tablet.serial, 'my-tablet')
  assert.equal(tablet.source, 'requested-adb')
  assert.equal(runDeviceCommand(['prepare', '--profile', 'hd', '--serial', 'offline']).status, 'skipped')
  assert.equal(runDeviceCommand(['prepare']).serial, 'other-phone')
  device.instances.push({ ...mobile(), index: '0' })
  const stopped = runDeviceCommand(['prepare', '--index=0', '--no-start', '--auto-create'])
  assert.equal(stopped.profile, 'mobile')
  assert.match(stopped.reason, /已禁用自动启动/)
  assert.deepEqual(mutations(), [])
})

test('matches standard and legacy instance names without mixing profiles', () => {
  const instances = [
    { index: '6', name: 'Panda TV Replay QA' },
    { index: '7', name: 'Panda Mobile QA' },
    { index: '8', name: 'Panda Audit 01a27454' },
  ]
  assert.equal(matchProfileInstance(instances, 'tv')?.index, '6')
  assert.equal(matchProfileInstance(instances, 'mobile')?.index, '7')
  assert.equal(matchProfileInstance(instances, 'hd'), undefined)
  assert.equal(deviceProfiles.tv.name, 'Panda TV QA')
})

test('reads both the single-instance boot response and the inventory without exposing device identifiers', () => {
  const row = {
    index: 0, name: 'Panda TV QA', is_process_started: true, is_android_started: true,
    player_state: 'start_finished', adb_host_ip: '127.0.0.1', adb_port: 16384, imei: 'private',
  }
  const [instance] = parseInstances(JSON.stringify(row))
  assert.deepEqual(parseInstances(JSON.stringify({ 0: row })), [instance])
  assert.equal(instance.ready, true)
  assert.equal(instance.serial, '127.0.0.1:16384')
  assert.equal(instance.imei, undefined)
  assert.throws(() => parseInstances('invalid output'))
})

test('reuses a stopped profile, respects zero and total limits, and never adopts a different profile', () => {
  const tv = { name: 'Panda TV QA', index: '0', running: false }
  const create = { autoCreate: true, maxInstances: 1 }
  assert.equal(planInstance([tv], 'tv', create).instance, tv)
  assert.equal(planInstance([tv], 'hd', create).create, undefined)
  assert.equal(planInstance([], 'mobile', { ...create, maxInstances: 0 }).create, undefined)
  assert.equal(planInstance([], 'mobile', create).create, true)
  assert.equal(planInstance([], 'mobile', { ...create, index: '2' }).create, undefined)
  assert.throws(() => planInstance([tv], 'mobile', { index: '0' }))
})

test('selects physical devices by Android features and effective smallest width', () => {
  assert.equal(classifyDevice('feature:android.software.leanback', '', ''), 'tv')
  assert.equal(classifyDevice('', 'Physical size: 1080x1920', 'Physical density: 480'), 'mobile')
  assert.equal(classifyDevice('', '1080x1920\nOverride size: 2560x1440', '480\nOverride density: 360'), 'hd')
  assert.equal(classifyDevice('', 'unavailable', ''), undefined)
})

test('only changes writable custom settings and leaves matching defaults alone', () => {
  const definition = { resolution: { width: 1080, height: 1920, dpi: 480 }, settings: { vm_cpu: 4, vm_mem: 6 } }
  const current = { resolution_width: '1080.000', resolution_height: 1920, resolution_dpi: 480, vm_cpu: 4, vm_mem: 6 }
  assert.deepEqual(settingsChanges(current, definition), [])
  const changes = Object.fromEntries(settingsChanges({ ...current, vm_cpu: 2, resolution_width: 720 }, definition))
  assert.equal(changes['performance_cpu.custom'], 4)
  assert.equal(changes['resolution_width.custom'], 1080)
  assert.equal(changes.resolution_mode, 'custom')
  assert.equal(changes.vm_cpu, undefined)
})

test('keeps the hard QA limits and rejects ambiguous profile bindings and invalid settings', () => {
  const base = { profiles: deviceProfiles, maxInstances: 10, maxPerProfile: 5 }
  const config = mergeDeviceConfig(base, { maxInstances: 8, profiles: { mobile: { name: 'Local phone' } } })
  assert.equal(config.maxInstances, 3)
  assert.equal(config.maxPerProfile, 1)
  assert.ok(config.profiles.mobile.aliases.includes('Panda Mobile QA'))
  assert.ok(config.profiles.mobile.aliases.includes('Panda Phone QA'))
  assert.throws(() => mergeDeviceConfig(base, { profiles: { tv: { aliases: ['Panda Phone QA'] } } }), /名称冲突/)
  assert.throws(() => mergeDeviceConfig(base, { profiles: { mobile: { resolution: { dpi: 0 } } } }), /dpi/)
  assert.throws(() => mergeDeviceConfig(base, { profiles: { tv: { instanceIndex: 0 }, hd: { instanceIndex: '0' } } }), /索引/)
  const managed = ['Panda TV QA', 'Panda TV Replay QA', 'Panda Tablet QA'].map((name, i) => ({ name, index: String(i) }))
  assert.match(planInstance(managed, 'mobile', { autoCreate: true, maxInstances: 10 }).reason, /上限 3/)
})

test('explicit serial and index override defaults and never silently fall back', async () => {
  device.devices = 'usb device\nbusy offline'
  device.instances.push({ ...mobile(true), name: 'Local' })
  process.env.PANDA_DEVICE_CONFIG = join(root, 'configs', 'local.json')
  fs.writeFileSync(process.env.PANDA_DEVICE_CONFIG, JSON.stringify({ profiles: { mobile: { instanceIndex: 7 } } }))
  const local = await import(pathToFileURL(script).href + '?local')
  assert.equal(local.prepareDevice().index, '7')
  assert.ok(!device.calls.includes('devices -l'))
  device.calls = []
  assert.equal(local.prepareDevice({ serial: 'usb' }).source, 'requested-adb')
  assert.equal(local.prepareDevice({ serial: 'busy' }).status, 'skipped')
  assert.deepEqual(device.calls, ['devices -l', 'devices -l'])
  process.env.PANDA_DEVICE_SERIAL = 'usb'
  assert.equal(prepareDevice({ index: '7' }).index, '7')
  assert.equal(prepareDevice({ index: '8' }).status, 'skipped')
  assert.deepEqual(mutations(), [])
})

test('prefers standard and then legacy MuMu over a matching phone, leaving running instances alone', () => {
  device.devices = 'usb device'
  device.instances.push({ ...mobile(true), index: '8', name: 'Panda Phone QA' }, mobile(true))
  assert.equal(prepareDevice().index, '7')
  device.instances.pop()
  const reused = prepareDevice()
  assert.equal(reused.index, '8')
  assert.equal(reused.source, 'mumu-reused')
  assert.equal(releaseDevice(reused).released, false)
  assert.ok(!device.calls.includes('devices -l'))
  assert.deepEqual(mutations(), [])
})

test('uses a matching online phone only when MuMu lacks the profile and skips missing prerequisites', () => {
  device.instances.push({ ...mobile(true), name: 'Other VM' })
  device.devices = '127.0.0.1:16384 device\nlocked unauthorized\nusb device'
  const phone = prepareDevice()
  assert.equal(phone.source, 'existing-adb')
  assert.equal(phone.serial, 'usb')
  assert.equal(releaseDevice(phone).released, false)
  assert.equal(prepareDevice({ profile: 'hd', autoCreate: false }).status, 'skipped')
  device.tools.delete(cli)
  device.devices = 'emulator-5554 device\n127.0.0.1:16384 device\nusb device'
  const standalone = prepareDevice()
  assert.equal(standalone.source, 'existing-adb')
  assert.equal(standalone.serial, 'usb')
  assert.equal(prepareDevice({ profile: 'hd' }).status, 'skipped')
  assert.equal(prepareDevice({ index: 7 }).status, 'skipped')
  device.tools.delete(adb)
  assert.match(prepareDevice().reason, /ADB/)
  assert.deepEqual(mutations(), [])
})

test('no-start suppresses creation and leaves a stopped legacy instance untouched', () => {
  assert.equal(prepareDevice({ autoStart: false, autoCreate: true }).status, 'skipped')
  device.instances.push({ ...mobile(), name: 'Panda Android QA' })
  assert.equal(prepareDevice({ autoStart: false }).status, 'skipped')
  assert.deepEqual(mutations(), [])
})

test('an unavailable ADB inventory does not trigger automatic creation', () => {
  device.override = args => {
    if (args[0] === 'devices') throw new Error('ADB unavailable')
  }
  assert.equal(prepareDevice().status, 'skipped')
  assert.equal(prepareDevice({ serial: 'usb' }).status, 'skipped')
  assert.deepEqual(mutations(), [])
})

test('recovers a dead legacy creator, creates once, and releases only the process it started', () => {
  fs.writeFileSync(lock, '1234')
  const session = prepareDevice()
  assert.equal(session.source, 'mumu-created')
  assert.equal(exists(lock), false)
  assert.equal(prepareDevice().source, 'mumu-reused')
  assert.equal(releaseDevice(session).released, true)
  assert.equal(releaseDevice(session).released, false)
  assert.deepEqual(mutations(), [
    'create --number 1 --version 15', 'rename --vmindex 7 --name Panda Mobile QA',
    'control --vmindex 7 launch', 'control --vmindex 7 shutdown',
  ])
})

test('recovers an abandoned owner marker and rechecks inventory before creating or starting', () => {
  fs.mkdirSync(lock)
  fs.writeFileSync(join(lock, '1234-987'), '')
  device.override = ([action, , index]) => {
    if (action === 'info' && index === 'all' && exists(lock) && !exists(join(lock, '1234-987'))) {
      device.instances.push(mobile(true))
    }
  }
  assert.equal(prepareDevice().source, 'mumu-reused')
  assert.equal(exists(lock), false)
  assert.deepEqual(mutations(), [])
})

test('waits for incomplete locks and leaves live or inaccessible owners intact', () => {
  for (const pid of ['4321', '5678']) {
    fs.writeFileSync(lock, pid)
    fs.utimesSync(lock, 1, 1)
    assert.throws(() => prepareDevice(), /等待超时.*创建锁/)
    assert.equal(fs.readFileSync(lock, 'utf8'), pid)
  }
  assert.deepEqual(mutations(), [])
  fs.writeFileSync(lock, '')
  const session = prepareDevice()
  assert.equal(session.source, 'mumu-created')
  assert.equal(releaseDevice(session).released, true)
  assert.equal(exists(lock), false)
})

test('failed creation releases its own lock and cannot remove a replacement owner', () => {
  device.override = ([action]) => {
    if (action === 'create') throw new Error('create rejected')
  }
  assert.throws(() => prepareDevice(), /create rejected/)
  assert.equal(exists(lock), false)
  device.override = ([action]) => {
    if (action !== 'create') return
    const [marker] = fs.readdirSync(lock)
    fs.unlinkSync(join(lock, marker))
    fs.writeFileSync(join(lock, '4321-123'), '')
    return JSON.stringify({ error_code: 8, error_msg: 'disk full' })
  }
  assert.throws(() => prepareDevice(), /disk full/)
  assert.deepEqual(fs.readdirSync(lock), ['4321-123'])
})

test('retries a failed rename on the same confirmed addition without creating another instance', () => {
  device.override = args => {
    if (args[0] === 'rename') throw new Error('rename failed')
  }
  assert.throws(() => prepareDevice(), /rename failed/)
  assert.equal(exists(lock), false)
  assert.equal(device.instances.length, 1)
  device.override = undefined
  const session = prepareDevice()
  assert.equal(session.index, '7')
  assert.equal(device.instances.length, 1)
  assert.equal(releaseDevice(session).released, true)
  assert.deepEqual(fs.readdirSync(join(root, '.tmp')), [])
})

test('a failed post-create inventory cannot cause a duplicate or adoption of an unknown VM', () => {
  device.override = args => {
    if (args[0] === 'info' && device.instances.length) throw new Error('inventory unavailable')
  }
  assert.throws(() => prepareDevice(), /inventory unavailable/)
  device.override = undefined
  assert.throws(() => prepareDevice(), /创建结果不明确/)
  assert.deepEqual(mutations(), ['create --number 1 --version 15'])
  assert.equal(exists(lock), false)
  const selected = prepareDevice({ index: 7 })
  assert.equal(selected.source, 'mumu-started')
  assert.equal(releaseDevice(selected).released, true)
  assert.deepEqual(fs.readdirSync(join(root, '.tmp')), [])
})

test('refuses to rename, reconfigure or stop a running legacy instance on configuration failure', () => {
  device.instances.push({ ...mobile(true), name: 'Panda Android QA' })
  device.settings.vm_cpu = 2
  assert.throws(() => prepareDevice(), /请先关闭/)
  device.settings = {}
  assert.throws(() => prepareDevice(), /配置读取不完整/)
  device.instances[0].android_version = '12'
  assert.throws(() => prepareDevice(), /Android 12/)
  assert.deepEqual(mutations(), [])
})

test('checks write errors and effective settings before launch, and retries the same created profile', () => {
  device.settings.vm_cpu = 2
  device.override = args => {
    if (args[3] === '--key') return JSON.stringify({ code: 2, message: 'denied' })
  }
  assert.throws(() => prepareDevice(), /performance_cpu.custom.*denied/)
  assert.equal(exists(lock), false)
  device.override = undefined
  assert.throws(() => prepareDevice(), /回读/)
  assert.ok(!mutations().some(call => call.startsWith('control')))
  assert.equal(exists(lock), false)
  device.settings.vm_cpu = 4
  const session = prepareDevice()
  assert.equal(session.source, 'mumu-started')
  assert.equal(releaseDevice(session).released, true)
  assert.equal(device.instances.length, 1)
})

test('validates the effective configuration after a write and before starting a legacy instance', () => {
  device.instances.push({ ...mobile(), name: 'Panda Phone QA' })
  device.settings.max_frame_rate = 30
  const session = prepareDevice()
  assert.equal(session.source, 'mumu-started')
  assert.equal(device.calls.filter(call => call === 'setting --vmindex 7 --all').length, 2)
  assert.equal(releaseDevice(session).released, true)
  assert.deepEqual(mutations(), [
    'setting --vmindex 7 --key max_frame_rate --value 60', 'rename --vmindex 7 --name Panda Mobile QA',
    'control --vmindex 7 launch', 'control --vmindex 7 shutdown',
  ])
})

test('recognizes a process started by someone else during configuration', () => {
  device.instances.push(mobile())
  device.override = args => {
    if (args[0] === 'setting') device.instances[0] = mobile(true)
  }
  const session = prepareDevice()
  assert.equal(session.source, 'mumu-reused')
  assert.equal(session.startedByTest, false)
  assert.equal(releaseDevice(session).released, false)
  assert.deepEqual(mutations(), [])
})

test('pins the VM process after MuMu hands off from its temporary renderer', () => {
  device.instances.push(mobile())
  const startup = ['starting', 'starting_renderer', 'starting_vm', 'starting_rom']
  device.override = args => {
    if (args[0] === 'info' && device.instances[0].is_process_started && startup.length) {
      const state = startup.shift()
      return JSON.stringify({ ...mobile(true), player_state: state, is_android_started: false, pid: state === 'starting_vm' ? 222 : 54 })
    }
  }
  const session = prepareDevice()
  assert.equal(session.pid, 222)
  assert.equal(session.source, 'mumu-started')
  assert.equal(releaseDevice(session).released, true)
  assert.deepEqual(mutations(), ['control --vmindex 7 launch', 'control --vmindex 7 shutdown'])
})

test('a rejected launch does not imply ownership', () => {
  device.instances.push(mobile())
  device.override = args => {
    if (args[3] === 'launch') return JSON.stringify({ errcode: 9, errmsg: 'launch denied' })
  }
  assert.throws(() => prepareDevice(), /launch denied/)
  assert.deepEqual(mutations(), ['control --vmindex 7 launch'])
  assert.equal(exists(lock), false)
})

test('times out a stuck boot and shuts down only the confirmed process', () => {
  device.instances.push(mobile())
  device.override = args => {
    if (args[3] === 'launch') {
      device.instances[0] = { ...mobile(true), is_android_started: false, player_state: 'starting_rom' }
      return ''
    }
  }
  assert.throws(() => prepareDevice(), /等待超时.*启动/)
  assert.deepEqual(mutations(), ['control --vmindex 7 launch', 'control --vmindex 7 shutdown'])
  assert.equal(exists(lock), false)
})

test('reports a boot failure immediately and preserves both startup and cleanup errors', () => {
  device.instances.push({ ...mobile(), launch_err_code: 16, launch_err_msg: 'boot failed' })
  device.override = args => {
    if (args[3] === 'shutdown') return JSON.stringify({ error_code: 3 })
  }
  assert.throws(() => prepareDevice(), /boot failed.*清理.*失败/)
  assert.deepEqual(mutations(), ['control --vmindex 7 launch', 'control --vmindex 7 shutdown'])
  assert.equal(exists(lock), false)
})

test('a failed ADB command cannot report readiness and timeout cleanup only stops this run', () => {
  device.override = args => {
    if (args[3] === 'getprop') throw Object.assign(new Error('offline'), { stdout: '1' })
  }
  device.instances = [mobile(true)]
  assert.throws(() => prepareDevice(), /等待超时.*ADB/)
  assert.deepEqual(mutations(), [])
  device.instances = [mobile()]
  assert.throws(() => prepareDevice(), /等待超时.*ADB/)
  assert.deepEqual(mutations(), ['control --vmindex 7 launch', 'control --vmindex 7 shutdown'])
})

test('does not stop a replacement process at the same index', () => {
  device.instances.push(mobile())
  const session = prepareDevice()
  device.instances[0].pid = 333
  assert.equal(releaseDevice(session).released, false)
  assert.deepEqual(mutations(), ['control --vmindex 7 launch'])
})
