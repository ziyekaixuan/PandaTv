import { execFileSync, spawnSync } from 'node:child_process'
import { existsSync, lstatSync, mkdirSync, readdirSync, readFileSync, renameSync, rmdirSync, unlinkSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'

const root = resolve(fileURLToPath(new URL('..', import.meta.url)))
const defaultTimeoutMs = 90_000
const maxQaInstances = 3
const tempDir = join(root, '.tmp')
const lockPath = join(tempDir, 'mumu-create.lock')
const configPath = join(root, 'configs', 'test-devices.json')
const localConfigPath = process.env.PANDA_DEVICE_CONFIG || join(root, 'configs', 'test-devices.local.json')

export function mergeDeviceConfig(base, override) {
  const profiles = {}
  const names = new Map()
  const indexes = new Set()
  for (const [key, value] of Object.entries(base.profiles)) {
    const local = override?.profiles?.[key] ?? {}
    const profile = {
      ...value, ...local,
      resolution: { ...value.resolution, ...local.resolution },
      settings: { ...value.settings, ...local.settings },
    }
    if (profile.androidVersion !== 'auto' && value.androidVersion != null && !/^[1-9][0-9]*$/.test(profile.androidVersion)) {
      throw new Error('无效的 MuMu Android 版本: ' + key)
    }
    if (local.aliases != null && !Array.isArray(local.aliases)) throw new Error('无效的 MuMu 别名: ' + key)
    for (const [field, number] of Object.entries({ ...profile.resolution, ...profile.settings })) {
      if (['width', 'height', 'dpi', 'vm_cpu', 'vm_mem', 'max_frame_rate'].includes(field) &&
          (!Number.isInteger(number) || number <= 0)) throw new Error('无效的 MuMu 配置: ' + key + '.' + field)
    }
    const aliases = new Set([...(value.aliases ?? []), ...(local.aliases ?? [])])
    if (value.name !== profile.name) aliases.add(value.name)
    profile.aliases = [...aliases]
    for (const name of [profile.name, ...aliases]) {
      if (typeof name !== 'string' || !name.trim()) throw new Error('Invalid MuMu name: ' + key)
      const normalized = name.trim().toLowerCase()
      if (names.has(normalized) && names.get(normalized) !== key) throw new Error('MuMu 实例名称冲突: ' + name)
      names.set(normalized, key)
    }
    if (profile.instanceIndex != null) {
      const index = String(profile.instanceIndex)
      if (!/^[0-9]+$/.test(index) || indexes.has(index)) throw new Error('无效或重复的 MuMu 实例索引: ' + index)
      indexes.add(index)
    }
    profiles[key] = profile
  }
  const limit = Number(process.env.PANDA_MUMU_MAX_INSTANCES ?? override?.maxInstances ?? base.maxInstances)
  if (!Number.isInteger(limit) || limit < 0) throw new Error('Invalid MuMu instance limit')
  return { profiles, maxInstances: Math.min(limit, base.maxInstances, maxQaInstances), maxPerProfile: 1 }
}

const baseDeviceConfig = JSON.parse(readFileSync(configPath, 'utf8'))
const localDeviceConfig = existsSync(localConfigPath) ? JSON.parse(readFileSync(localConfigPath, 'utf8')) : undefined
const deviceConfig = mergeDeviceConfig(baseDeviceConfig, localDeviceConfig)

export const deviceProfiles = Object.fromEntries(Object.entries(deviceConfig.profiles).map(([key, value]) => [key, {
  ...value,
  key,
  aliases: value.aliases ?? [],
}]))

export function normalizeProfile(value) {
  const text = String(value ?? '').trim().toLowerCase()
  if (text === 'tv' || text === 'panda tv qa') return 'tv'
  if (text === 'mobile' || text === 'phone' || text === 'android' || text === 'panda mobile qa') return 'mobile'
  if (text === 'hd' || text === 'tablet' || text === 'panda hd qa') return 'hd'
  return undefined
}

function output(command, args, options = {}) {
  try {
    return { ok: true, value: execFileSync(command, args, { encoding: 'utf8', windowsHide: true, timeout: options.timeoutMs ?? 15_000 }).trim() }
  } catch (error) {
    return { ok: false, value: String(error?.stdout || error?.stderr || error?.message || '').trim() }
  }
}

function existsCommand(name) {
  const result = spawnSync(process.platform === 'win32' ? 'where.exe' : 'which', [name], { encoding: 'utf8', windowsHide: true })
  return result.status === 0 ? result.stdout.trim().split(/\r?\n/)[0] : undefined
}

function firstExisting(paths) {
  return paths.find(path => path && existsSync(path))
}

function registryHome() {
  const key = 'HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\MuMuPlayer'
  const result = spawnSync('reg.exe', ['query', key, '/v', 'UninstallString'], { encoding: 'utf8', windowsHide: true })
  return result.stdout?.match(/REG_SZ\s+"?(.+)\\uninstall\.exe/i)?.[1]
}

function findMumu() {
  if (process.platform !== 'win32') return undefined
  const homes = [
    process.env.PANDA_MUMU_HOME,
    process.env.MUMU_HOME,
    registryHome(),
    'D:\\Program Files\\Netease\\MuMu',
    'D:\\Program Files\\Netease\\MuMu Player 12',
    'C:\\Program Files\\Netease\\MuMu',
    'C:\\Program Files\\Netease\\MuMu Player 12',
    'C:\\Program Files (x86)\\Netease\\MuMu',
    'C:\\Program Files (x86)\\Netease\\MuMu Player 12',
  ]
  for (const home of homes.filter(Boolean)) {
    const cli = firstExisting([join(home, 'nx_main', 'mumu-cli.exe'), join(home, 'nx_main', 'MuMuManager.exe')])
    const adb = firstExisting([join(home, 'nx_main', 'adb.exe'), join(home, 'nx_main', 'adb')])
    if (cli) return { home, cli, adb }
  }
  return undefined
}

function findAdb(mumu) {
  return firstExisting([
    process.env.PANDA_ADB,
    process.env.ADB,
    mumu?.adb,
    process.env.ANDROID_HOME && join(process.env.ANDROID_HOME, 'platform-tools', process.platform === 'win32' ? 'adb.exe' : 'adb'),
    process.env.ANDROID_SDK_ROOT && join(process.env.ANDROID_SDK_ROOT, 'platform-tools', process.platform === 'win32' ? 'adb.exe' : 'adb'),
    existsCommand('adb'),
  ])
}

function parseDevices(text) {
  return text.split(/\r?\n/).slice(1).map(line => {
    const match = line.match(/^(\S+)\s+(device|offline|unauthorized)(?:\s+(.*))?$/)
    if (!match) return undefined
    const details = match[3] ?? ''
    return { serial: match[1], state: match[2], details, online: match[2] === 'device' }
  }).filter(Boolean)
}

function listDevices(adb) {
  if (!adb) return []
  const result = output(adb, ['devices', '-l'])
  return result.ok ? parseDevices(result.value) : undefined
}

export function parseInstances(text) {
  const data = parseResult(text, 'info')
  if (!data || typeof data !== 'object') throw new Error('Invalid MuMu instance list')
  const rows = 'index' in data ? [data] : Object.values(data)
  return rows.map(value => {
    checkResult(value, 'info')
    if (!/^\d+$/.test(String(value?.index))) throw new Error('Invalid MuMu instance list')
    const launchError = Number(value.launch_err_code) || /^(start|launch)_(failed|error)$/.test(value.player_state)
    // The launcher reports changing temporary PIDs through every starting* state.
    // Only the ready VM PID can prove ownership for cleanup and replacement checks.
    const launching = String(value.player_state ?? '').startsWith('starting')
    return {
      index: String(value.index), name: value.name, androidVersion: value.android_version,
      running: value.is_process_started === true,
      ready: value.is_android_started === true && value.player_state === 'start_finished',
      serial: value.adb_host_ip && value.adb_port ? value.adb_host_ip + ':' + value.adb_port : undefined,
      ...(launchError && { launchError: value.launch_err_msg || value.launch_err_code || value.player_state }),
      ...(!launching && Number(value.pid) > 0 && { pid: Number(value.pid) }),
      ...(value.created_timestamp && { createdAt: value.created_timestamp }),
    }
  })
}

function matches(instance, definition) {
  return [definition.name, ...definition.aliases].some(name => name.trim().toLowerCase() === instance.name?.trim().toLowerCase())
}

export function matchProfileInstance(instances, profile) {
  const definition = deviceProfiles[normalizeProfile(profile)]
  if (!definition) return undefined
  return instances.find(instance => instance.name?.trim().toLowerCase() === definition.name.trim().toLowerCase())
    ?? instances.find(instance => matches(instance, definition))
}

function boundTo(instance, definition) {
  return matches(instance, definition) || String(definition.instanceIndex) === instance.index
}

const creationPath = profile => join(tempDir, 'mumu-create-' + profile + '.json')

function readCreation(path) {
  try {
    return JSON.parse(readFileSync(path, 'utf8'))
  } catch (error) {
    if (error.code !== 'ENOENT') throw error
  }
}

// A successful create consumes a slot even if the following rename failed.
// Never claim an unrelated VM that has since reused the same index.
function pendingOwners(instances) {
  const owners = new Map()
  for (const definition of Object.values(deviceProfiles)) {
    const record = readCreation(creationPath(definition.key))
    if (record?.index == null) continue
    const vm = instances.find(item => item.index === record.index)
    if (vm && vm.name === record.name && vm.createdAt === record.createdAt) {
      if (owners.has(vm)) throw new Error('MuMu 创建记录冲突: ' + vm.index)
      owners.set(vm, definition)
    }
  }
  return owners
}

export function planInstance(instances, profile, { index, autoCreate, maxInstances = deviceConfig.maxInstances } = {}) {
  const definition = deviceProfiles[normalizeProfile(profile)]
  if (!definition) throw new Error('Unknown device profile: ' + profile)
  const selected = index ?? definition.instanceIndex
  const named = matchProfileInstance(instances, profile)
  const instance = selected == null ? named : instances.find(item => item.index === String(selected))
  if (selected != null && !instance) return { reason: '指定的 MuMu 实例不存在: ' + selected }
  if (named && named !== instance) throw new Error(definition.name + ' 已绑定到其他实例')
  const owners = pendingOwners(instances)
  if (instance) {
    const bound = Object.values(deviceProfiles).some(other => other !== definition && boundTo(instance, other))
    if (bound || (owners.has(instance) && owners.get(instance) !== definition)) throw new Error('实例已用于其他测试类型: ' + instance.name)
    return { instance }
  }
  const pending = instances.find(item => owners.get(item) === definition)
  if (pending) {
    if (pending.running || Object.values(deviceProfiles).some(other => other !== definition && boundTo(pending, other))) {
      throw new Error(definition.name + ' 创建结果不明确，请核对实例并用 --index 指定')
    }
    return { instance: pending }
  }
  if (!autoCreate) return { reason: definition.name + ' 缺失，已关闭自动创建' }
  const managed = instances.filter(item => owners.has(item) || Object.values(deviceProfiles).some(def => boundTo(item, def)))
  const limit = Math.min(maxInstances, maxQaInstances)
  if (managed.length >= limit) return { reason: '已达到 MuMu QA 实例上限 ' + limit }
  return { create: true }
}

function checkResult(data, action) {
  if (action === 'launch' && Number(data?.launch_err_code)) {
    throw new Error('MuMu 启动失败: ' + (data.launch_err_msg || data.launch_err_code))
  }
  const code = data?.error_code ?? data?.errcode ?? data?.code
  if (data?.success === false || (code != null && Number(code) !== 0)) {
    const reason = data.error_msg || data.errmsg || data.message || data.msg || (code == null ? '命令失败' : '错误码 ' + code)
    throw new Error('MuMu ' + action + ': ' + reason)
  }
}

function parseResult(text, action) {
  let data
  try {
    data = JSON.parse(text)
  } catch (cause) {
    throw new Error('MuMu ' + action + ' 返回无效 JSON', { cause })
  }
  checkResult(data, action)
  return data
}

function mumuCommand(cli, ...args) {
  const result = output(cli, args, { timeoutMs: 30_000 })
  const action = args[0] === 'control' ? args.at(-1) : args[0]
  if (!result.ok) throw new Error('MuMu ' + action + ': ' + result.value)
  if (action === 'info' || args.at(-1) === '--all') return result.value
  if (result.value.startsWith('{')) {
    const data = parseResult(result.value, action)
    checkResult(data[args[2]], action)
  }
}

function instancesFor(cli, index = 'all') {
  return parseInstances(mumuCommand(cli, 'info', '--vmindex', index))
}

const sleep = ms => Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms)

function waitFor(check, description) {
  const deadline = Date.now() + defaultTimeoutMs
  do {
    const result = check()
    if (result) return result
    sleep(1000)
  } while (Date.now() < deadline)
  throw new Error('等待超时: ' + description)
}

function settingsFor(cli, index) {
  const settings = parseResult(mumuCommand(cli, 'setting', '--vmindex', index, '--all'), 'setting')
  const required = ['vm_cpu', 'vm_mem', 'resolution_width', 'resolution_height', 'resolution_dpi']
  if (!required.every(key => Number(settings?.[key]) > 0)) {
    throw new Error('MuMu 实例 ' + index + ' 的配置读取不完整')
  }
  return settings
}

export function settingsChanges(settings, definition) {
  const { width, height, dpi } = definition.resolution
  const { vm_cpu, vm_mem, ...desired } = definition.settings
  const modes = []
  if (Number(settings.vm_cpu) !== vm_cpu || Number(settings.vm_mem) !== vm_mem) {
    desired['performance_cpu.custom'] = vm_cpu
    desired['performance_mem.custom'] = vm_mem
    modes.push(['performance_mode', 'custom'])
  }
  if (Number(settings.resolution_width) !== width || Number(settings.resolution_height) !== height || Number(settings.resolution_dpi) !== dpi) {
    desired['resolution_width.custom'] = width
    desired['resolution_height.custom'] = height
    desired['resolution_dpi.custom'] = dpi
    modes.push(['resolution_mode', 'custom'])
  }
  const changes = Object.entries(desired).filter(([key, value]) =>
    typeof value === 'number' ? Number(settings[key]) !== value : String(settings[key]) !== String(value))
  // Stored custom values alone do not prove that MuMu applied them.
  return [...changes, ...modes]
}

function configure(cli, instance, definition) {
  const { index } = instance
  if (definition.androidVersion !== 'auto' && String(instance.androidVersion).split('.')[0] !== String(definition.androidVersion)) {
    throw new Error(definition.name + ' Android ' + instance.androidVersion + '，请在本机配置中匹配 Android 版本 ' + definition.androidVersion)
  }
  const changes = settingsChanges(settingsFor(cli, index), definition)
  if (instance.running && changes.length) throw new Error(definition.name + ' 配置有变化，请先关闭该实例以应用配置')
  for (const [key, value] of changes) {
    try {
      mumuCommand(cli, 'setting', '--vmindex', index, '--key', key, '--value', String(value))
    } catch (cause) {
      throw new Error(definition.name + ' 设置 ' + key + ' 失败: ' + cause.message, { cause })
    }
  }
  if (changes.length && settingsChanges(settingsFor(cli, index), definition).length) {
    throw new Error(definition.name + ' 设置回读与配置不一致')
  }
  if (!instance.running && instance.name !== definition.name) {
    mumuCommand(cli, 'rename', '--vmindex', index, '--name', definition.name)
  }
}

function ownerExited(pid) {
  try {
    process.kill(pid, 0)
    return false
  } catch (error) {
    return error.code === 'ESRCH'
  }
}

// An owner-specific marker prevents two stale-lock contenders from unlinking a successor's lock.
function removeLock(owner, directory = lockPath) {
  try {
    if (owner) unlinkSync(join(directory, owner))
    rmdirSync(directory)
  } catch (error) {
    if (!['ENOENT', 'ENOTEMPTY', 'ENOTDIR'].includes(error.code)) throw error
  }
}

function recoverLock() {
  const stat = lstatSync(lockPath)
  const stale = Date.now() - stat.mtimeMs > 30_000
  if (stat.isFile()) {
    // Earlier versions used a plain PID file. Allow time for an interrupted/partial write.
    const text = readFileSync(lockPath, 'utf8').trim()
    const pid = Number(text)
    const valid = /^[1-9][0-9]*$/.test(text) && pid <= 0x7fffffff
    const abandoned = valid ? ownerExited(pid) : stale
    if (!abandoned) return false
    unlinkSync(lockPath)
    return true
  }
  if (!stat.isDirectory()) throw new Error('无效的 MuMu 创建锁')
  const files = readdirSync(lockPath)
  if (files.length === 0) {
    if (!stale) return false
    removeLock()
    return true
  }
  const match = files[0].match(/^([1-9][0-9]*)-[0-9]+$/)
  if (files.length !== 1 || !match || !ownerExited(Number(match[1]))) return false
  removeLock(files[0])
  return true
}

function acquireLock() {
  mkdirSync(tempDir, { recursive: true })
  const owner = process.pid + '-' + process.hrtime.bigint()
  const claim = lockPath + '.' + owner
  return waitFor(() => {
    try {
      if (existsSync(lockPath) && !recoverLock()) return false
      // Publish the owner and directory together, so a contender never sees half a lock.
      mkdirSync(claim)
      writeFileSync(join(claim, owner), '', { flag: 'wx' })
      renameSync(claim, lockPath)
      return () => removeLock(owner)
    } catch (error) {
      if (existsSync(claim)) removeLock(owner, claim)
      if (['EEXIST', 'ENOENT', 'EISDIR', 'ENOTDIR', 'ENOTEMPTY'].includes(error.code)) return false
      if (error.code === 'EPERM' && existsSync(lockPath)) return false
      throw error
    }
  }, 'MuMu 创建锁')
}

function recordCreation(pending, record) {
  const draft = pending + '.tmp'
  writeFileSync(draft, JSON.stringify(record))
  renameSync(draft, pending)
}

function createInstance(cli, before, definition, pending) {
  // A process can exit between create and rename. Only resume a confirmed addition.
  const previous = readCreation(pending)
  const ambiguous = new Error(definition.name + ' 创建结果不明确，请核对实例并用 --index 指定')
  let instance = before.find(item => item.index === previous?.index)
  if (instance) {
    if (instance.name !== previous.name || instance.createdAt !== previous.createdAt) throw ambiguous
  } else {
    if (previous?.indexes && before.some(item => !previous.indexes.includes(item.index) &&
      !Object.values(deviceProfiles).some(profile => matches(item, profile)))) throw ambiguous
    const indexes = before.map(item => item.index)
    recordCreation(pending, { indexes })
    const version = definition.androidVersion === 'auto' ? [] : ['--version', String(definition.androidVersion)]
    mumuCommand(cli, 'create', '--number', '1', ...version)
    const added = instancesFor(cli).filter(item => !indexes.includes(item.index))
    if (added.length !== 1) throw ambiguous
    instance = added[0]
    const { index, name, createdAt } = instance
    recordCreation(pending, { index, name, createdAt })
  }
  if (instance.running || Object.values(deviceProfiles).some(other => other !== definition && boundTo(instance, other))) {
    throw ambiguous
  }
  mumuCommand(cli, 'rename', '--vmindex', instance.index, '--name', definition.name)
  const renamed = currentInstance(cli, instance.index)
  if (renamed.name !== definition.name) throw new Error(definition.name + ' 实例名称回读不一致')
  return renamed
}

export function classifyDevice(features, size, density) {
  if (features.includes('feature:android.software.leanback') || features.includes('feature:android.hardware.type.television')) return 'tv'
  const dimensions = [...size.matchAll(/(\d+)x(\d+)/g)].at(-1)
  const dpi = Number(density.match(/\d+/g)?.at(-1))
  if (!dimensions || !dpi) return undefined
  return Math.min(Number(dimensions[1]), Number(dimensions[2])) * 160 / dpi >= 600 ? 'hd' : 'mobile'
}

function directDevices(adb, instances, devices) {
  const localEmulator = /^(?:emulator-[0-9]+$|(?:localhost|127\.0\.0\.1|\[::1\]):)/i
  return devices.filter(device => device.online && !localEmulator.test(device.serial) &&
    !instances.some(item => item.serial === device.serial))
    .map(({ serial }) => {
      const shell = (...args) => {
        const result = output(adb, ['-s', serial, 'shell', ...args])
        return result.ok ? result.value : undefined
      }
      const features = shell('pm', 'list', 'features')
      const profile = features == null ? undefined : classifyDevice(features, shell('wm', 'size') ?? '', shell('wm', 'density') ?? '')
      return { serial, profile }
    })
}

function currentInstance(cli, index) {
  const current = instancesFor(cli, index).find(item => item.index === index)
  if (!current) throw new Error('找不到 MuMu 实例 ' + index)
  return current
}

function startInstance(session, plan, selection) {
  const { profile, cli } = session
  const definition = deviceProfiles[profile]
  const pending = creationPath(profile)
  const unlock = plan.instance?.running ? undefined : acquireLock()
  try {
    // A concurrent run may have created or started this profile while we waited.
    if (unlock) {
      const before = instancesFor(cli)
      plan = planInstance(before, profile, selection)
      if (plan.create) plan = { instance: createInstance(cli, before, definition, pending), created: true }
    }
    if (!plan.instance) return plan
    const instance = plan.instance
    session.index = instance.index
    configure(cli, instance, definition)
    if (!instance.running) {
      const current = currentInstance(cli, instance.index)
      if (current.name !== definition.name) throw new Error(definition.name + ' 实例名称回读不一致')
      if (existsSync(pending)) unlinkSync(pending)
      if (!current.running) {
        mumuCommand(cli, 'control', '--vmindex', instance.index, 'launch')
        session.startedByTest = true
        if (current.createdAt) session.createdAt = current.createdAt
      }
    }
    const expectedName = instance.running ? instance.name : definition.name
    const ready = waitFor(() => {
      const current = currentInstance(cli, instance.index)
      if (current.name !== expectedName || (instance.createdAt && instance.createdAt !== current.createdAt)) {
        throw new Error(definition.name + ' 启动过程中实例已更换')
      }
      if (session.startedByTest && current.pid) {
        session.pid ??= current.pid
        if (session.pid !== current.pid) throw new Error(definition.name + ' 启动过程中进程已更换')
      }
      if (current.launchError) throw new Error(definition.name + ' 启动失败: ' + current.launchError)
      return current.running && current.ready && current.serial ? current : undefined
    }, definition.name + ' 启动')
    return { ready, created: plan.created }
  } finally {
    unlock?.()
  }
}

export function prepareDevice(options = {}) {
  const profile = normalizeProfile(options.profile ?? process.env.PANDA_DEVICE_PROFILE ?? 'mobile')
  if (!profile) throw new Error('Unknown device profile: ' + options.profile)
  const definition = deviceProfiles[profile]
  const mumu = findMumu()
  const adb = findAdb(mumu)
  const skipped = reason => ({ profile, status: 'skipped', reason })
  if (!adb) return skipped('未找到 ADB')
  const { serial, index } = [
    options,
    { serial: process.env.PANDA_DEVICE_SERIAL, index: process.env.PANDA_MUMU_INDEX },
    { serial: definition.serial, index: definition.instanceIndex },
  ].find(target => target.serial || target.index != null) ?? {}
  const instances = mumu && !serial ? instancesFor(mumu.cli) : []
  if (serial || (index == null && !matchProfileInstance(instances, profile))) {
    const devices = listDevices(adb)
    if (!devices) return skipped('无法获取 ADB 设备列表')
    if (serial) {
      if (!devices.some(item => item.online && item.serial === serial)) return skipped('指定的 ADB 设备未在线')
      return { status: 'ready', profile, serial, source: 'requested-adb', adb }
    }
    const direct = directDevices(adb, instances, devices).find(item => item.profile === profile)
    if (direct) return { ...direct, status: 'ready', source: 'existing-adb', adb }
  }
  if (!mumu) return skipped('没有匹配的在线设备或 MuMu')
  const autoStart = options.autoStart ?? (definition.autoStart !== false && process.env.PANDA_MUMU_AUTO_START !== '0')
  const autoCreate = options.autoCreate ?? (definition.autoCreate !== false && process.env.PANDA_MUMU_AUTO_CREATE !== '0')
  const selection = { index, autoCreate: autoCreate && autoStart }
  const plan = planInstance(instances, profile, selection)
  if (plan.reason) return skipped(plan.reason)
  if (!plan.instance?.running && !autoStart) return skipped(definition.name + ' 未开机，已禁用自动启动')
  const session = { profile, adb, cli: mumu.cli, startedByTest: false }
  try {
    const { ready, created, reason } = startInstance(session, plan, selection)
    if (!ready) return skipped(reason)
    session.serial = ready.serial
    waitFor(() => {
      output(adb, ['connect', ready.serial])
      const boot = output(adb, ['-s', ready.serial, 'shell', 'getprop', 'sys.boot_completed'])
      return boot.ok && boot.value === '1'
    }, definition.name + ' ADB')
    const source = created ? 'mumu-created' : session.startedByTest ? 'mumu-started' : 'mumu-reused'
    return { ...session, status: 'ready', source }
  } catch (error) {
    if (session.startedByTest && !releaseDevice(session).released) {
      throw new Error(error.message + '，清理 MuMu 实例 ' + session.index + ' 失败', { cause: error })
    }
    throw error
  }
}

export function releaseDevice(session) {
  if (!session?.startedByTest || !/^[0-9]+$/.test(String(session.index))) return { released: false }
  try {
    const current = currentInstance(session.cli, String(session.index))
    if (session.createdAt && session.createdAt !== current.createdAt) return { released: false }
    if (current.running) {
      if (session.pid && current.pid !== session.pid) return { released: false }
      if (session.serial && current.serial !== session.serial) return { released: false }
      if (session.profile && current.name !== deviceProfiles[session.profile].name) return { released: false }
      mumuCommand(session.cli, 'control', '--vmindex', current.index, 'shutdown')
    }
    session.startedByTest = false
    return { released: true }
  } catch {
    return { released: false }
  }
}

export function runDeviceCommand([command, ...args]) {
  if (!['list', 'prepare'].includes(command)) throw new Error('Expected list or prepare')
  const { values, tokens } = parseArgs({
    args, tokens: true,
    options: command === 'list' ? {} : {
      profile: { type: 'string' }, serial: { type: 'string' }, index: { type: 'string' },
      'no-start': { type: 'boolean' }, 'auto-create': { type: 'boolean' },
    },
  })
  const seen = new Set()
  for (const token of tokens) {
    if (token.kind !== 'option') continue
    if (seen.has(token.name)) throw new Error('Specify ' + token.rawName + ' only once')
    seen.add(token.name)
    if (token.value !== undefined && !token.value.trim()) throw new Error('Missing value for ' + token.rawName)
  }
  if (values.index !== undefined && !/^\d+$/.test(values.index)) throw new Error('Invalid MuMu --index: ' + values.index)
  if (command === 'list') {
    const mumu = findMumu()
    const instances = mumu ? instancesFor(mumu.cli) : []
    const adb = findAdb(mumu)
    const devices = directDevices(adb, instances, listDevices(adb) ?? [])
    return { config: deviceConfig, instances, devices }
  }
  return prepareDevice({
    profile: values.profile, serial: values.serial, index: values.index,
    autoStart: values['no-start'] ? false : undefined,
    autoCreate: values['auto-create'],
  })
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try {
    console.log(JSON.stringify(runDeviceCommand(process.argv.slice(2)), null, 2))
  } catch (error) {
    console.error('[device]', error.message)
    process.exitCode = 1
  }
}
