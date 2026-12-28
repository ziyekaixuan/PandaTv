import './console-pipes'
import { app, BrowserWindow, dialog, ipcMain, Menu, screen, session, shell, type IpcMainEvent, type IpcMainInvokeEvent } from 'electron'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { randomUUID } from 'node:crypto'
import { mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { t } from '../contract/copy'
import { extra } from '../copy.extra'
import { DoubanDataSource } from './data/douban'
import { createTransport } from './data/transport'
import { DanmuService } from './danmu/service'
import { MediaProxy } from './playback/proxy'
import { PlaybackService } from './playback/service'
import { desktopCustomRoutes } from './playback/custom-routes'
import { desktopDrpyRoutes } from './playback/drpy-routes'
import { desktopSourceRules } from './playback/sources'
import { CombinedPlaybackRoutes } from '../shared/playback-routes'
import { loadRuleCalibration } from './health/config'
import { SourceHealthStore } from './health/store'
import { OffsetCache } from './playback/offset-cache'
import { UserStore } from './state'
import { LanHistory } from './lan-history'
import { historyExchange } from '../shared/lan-history'
import { restoreFavoriteListings, savedListing } from '../shared/user-state'
import { invokeData, rpc, type Services } from './ipc'
import { checkUpdate, cleanupUpdateCache, downloadUpdate, launchUpdateInstaller, RELEASE_PAGE, type UpdateAsset } from './updates'
import type { DesktopPlatform } from '../shared/api'

if (process.env.PANDA_USER_DATA_DIR) app.setPath('userData', resolve(process.env.PANDA_USER_DATA_DIR))
app.setName('Panda')
// Development must not resolve taskbar icons through an installed app's shortcut.
if (process.platform === 'win32') app.setAppUserModelId(app.isPackaged ? 'com.panda.desktop' : 'com.panda.desktop.dev')

const desktopPlatform: DesktopPlatform = process.platform === 'darwin' ? 'darwin' : process.platform === 'linux' ? 'linux' : 'win32'
const minimumWindowSize = desktopPlatform === 'win32' ? { minWidth: 720, minHeight: 480 } : { minWidth: 1080, minHeight: 640 }
const rendererPath = join(__dirname, '../renderer/index.html')
const devUrl = !app.isPackaged ? process.env.ELECTRON_RENDERER_URL : undefined
let mainWindow: BrowserWindow | undefined
let data: DoubanDataSource | undefined
let proxy: MediaProxy | undefined
let health: SourceHealthStore | undefined
let danmu: DanmuService | undefined
let user: UserStore | undefined
let closingNonce: string | undefined
let closeTimer: ReturnType<typeof setTimeout> | undefined
let boundsTimer: ReturnType<typeof setTimeout> | undefined
let savedWindowBounds: Electron.Rectangle | undefined
let canClose = false
let checkedUpdateAsset: UpdateAsset | undefined
let downloadedUpdate: { asset: UpdateAsset; filePath: string } | undefined
let downloadingUpdate = false
let installingUpdate = false
// Automated UI replay must not take focus away from the person using the machine.
// This only changes how the test window is shown; normal launches still focus it.
const showInactive = process.env.PANDA_E2E_SHOW_INACTIVE === '1'
const keepWindowHidden = process.env.PANDA_E2E_HIDE_WINDOW === '1'

function trustedUrl(raw: string): boolean {
  try {
    const url = new URL(raw)
    return devUrl ? url.origin === new URL(devUrl).origin : url.protocol === 'file:' && fileURLToPath(url) === rendererPath
  } catch { return false }
}
function trusted(event: IpcMainEvent | IpcMainInvokeEvent): boolean {
  return Boolean(mainWindow && event.sender === mainWindow.webContents && event.senderFrame === mainWindow.webContents.mainFrame && trustedUrl(event.senderFrame.url))
}
function windowState() { return { maximized: mainWindow?.isMaximized() ?? false, fullscreen: mainWindow?.isFullScreen() ?? false } }
function emitWindowState() { if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send('panda:window', windowState()) }
interface SavedWindowState {
  bounds?: Electron.Rectangle
  maximized: boolean
}
function readBounds(): SavedWindowState {
  try {
    const value = JSON.parse(readFileSync(join(app.getPath('userData'), 'window.json'), 'utf8'))
    const { x, y, width, height } = value
    const minSavedWidth = Math.min(1000, minimumWindowSize.minWidth)
    const minSavedHeight = Math.min(600, minimumWindowSize.minHeight)
    if (![x, y, width, height].every(Number.isFinite) || width < minSavedWidth || height < minSavedHeight || width > 10000 || height > 10000) return { maximized: false }
    const visible = screen.getAllDisplays().some(({ workArea: a }) => x + width > a.x + 100 && x < a.x + a.width - 100 && y >= a.y && y < a.y + a.height - 100)
    return { bounds: visible ? { x, y, width, height } : undefined, maximized: value.maximized === true }
  } catch { return { maximized: false } }
}
function windowOptions(saved?: Electron.Rectangle) {
  const { workArea } = saved ? screen.getDisplayMatching(saved) : screen.getPrimaryDisplay()
  const minWidth = Math.min(workArea.width, minimumWindowSize.minWidth)
  const minHeight = Math.min(workArea.height, minimumWindowSize.minHeight)
  const width = Math.min(workArea.width, Math.max(minWidth, saved?.width ?? 1440))
  const height = Math.min(workArea.height, Math.max(minHeight, saved?.height ?? 900))
  const size = { minWidth, minHeight, width, height }
  if (!saved) return size
  const x = Math.max(workArea.x, Math.min(saved.x, workArea.x + workArea.width - width))
  const y = Math.max(workArea.y, Math.min(saved.y, workArea.y + workArea.height - height))
  return { ...size, x, y }
}
function saveBounds() {
  clearTimeout(boundsTimer)
  boundsTimer = undefined
  if (!mainWindow || mainWindow.isDestroyed() || mainWindow.isFullScreen()) return
  const normal = mainWindow.getNormalBounds()
  const previous = savedWindowBounds
  // Windows can round a restored frameless window by one DIP at fractional display scales.
  const bounds = desktopPlatform === 'win32' && previous &&
    (['x', 'y', 'width', 'height'] as const).every(key => Math.abs(previous[key] - normal[key]) <= 1) ? previous : normal
  const path = join(app.getPath('userData'), 'window.json')
  try {
    mkdirSync(app.getPath('userData'), { recursive: true })
    writeFileSync(path + '.tmp', JSON.stringify({ ...bounds, maximized: mainWindow.isMaximized() }))
    renameSync(path + '.tmp', path)
    savedWindowBounds = bounds
  } catch { /* Geometry is optional. User data writes use the error-reporting store. */ }
}
function scheduleSaveBounds() {
  clearTimeout(boundsTimer)
  boundsTimer = setTimeout(saveBounds, 250)
  boundsTimer.unref?.()
}
async function finishClose() {
  if (canClose) return
  canClose = true
  clearTimeout(closeTimer)
  saveBounds()
  await data?.flush()
  await health?.close()
  await user?.flush()
  mainWindow?.close()
}
async function loadRenderer(window: BrowserWindow) {
  const contents = window.webContents
  const closing = () => Boolean(closingNonce || canClose || window.isDestroyed() || contents.isDestroyed())
  const load = () => devUrl ? window.loadURL(devUrl) : window.loadFile(rendererPath)
  let finished = false
  const didFinish = () => { finished = trustedUrl(contents.getURL()) }
  contents.on('did-finish-load', didFinish)
  try {
    await load()
  } catch (error) {
    if (closing()) return
    if ((error as { code?: string }).code !== 'ERR_ABORTED') throw error
    // A renderer reload replaces the first navigation. Await its result rather
    // than treating the cancelled loadFile promise as an application failure.
    if (contents.isLoadingMainFrame() && trustedUrl(contents.getURL())) {
      await new Promise<void>((resolve, reject) => {
        const cleanup = () => {
          clearTimeout(timer)
          contents.removeListener('did-finish-load', complete)
          contents.removeListener('did-fail-load', failed)
          contents.removeListener('destroyed', closed)
        }
        const complete = () => { cleanup(); trustedUrl(contents.getURL()) ? resolve() : reject(error) }
        const failed = (_event: Electron.Event, code: number, description: string, _url: string, mainFrame: boolean) => {
          if (!mainFrame || code === -3) return
          cleanup(); closing() ? resolve() : reject(Object.assign(new Error(description), { code: description, errno: code }))
        }
        const closed = () => { cleanup(); resolve() }
        const timer = setTimeout(() => { cleanup(); reject(new Error('Renderer navigation timed out')) }, 30000)
        contents.on('did-finish-load', complete)
        contents.on('did-fail-load', failed)
        contents.once('destroyed', closed)
      })
    } else if (!finished || !trustedUrl(contents.getURL())) {
      await load()
    }
  } finally {
    if (!contents.isDestroyed()) contents.removeListener('did-finish-load', didFinish)
  }
}
async function createWindow() {
  const updatesDir = join(app.getPath('userData'), 'updates')
  void cleanupUpdateCache(updatesDir)
  const restoredWindow = readBounds()
  const geometry = windowOptions(restoredWindow.bounds)
  if ('x' in geometry) {
    const { x, y, width, height } = geometry
    savedWindowBounds = { x, y, width, height }
  } else savedWindowBounds = undefined
  const sourceRules = desktopSourceRules(app.getPath('userData'),
    join(app.getAppPath(), 'resources/play-sources.json'), () => services.playback.refreshDefaultCatalogues())
  proxy = new MediaProxy({ imageDir: join(app.getPath('userData'), 'images'), onSlowImage: report => console.info('[image]', JSON.stringify(report)), onDiagnostic: (source, result) => {
    if (result.removedSegments || ['safety-limit', 'ad-block-too-long', 'encrypted-implicit-iv', 'unclosed-ad-break'].includes(result.reason)) console.info('[media]', source, JSON.stringify(result))
  } })
  await proxy.start()
  const calibration = loadRuleCalibration(join(app.getAppPath(), 'resources/rule-calibration.json'))
  health = calibration
    ? new SourceHealthStore(join(app.getPath('userData'), 'source-health-v1.json'), calibration.health, calibration.budget)
    : undefined
  const offsets = calibration
    ? new OffsetCache(join(app.getPath('userData'), 'align-offsets-v1.json'), calibration.alignment.offsetTtlDays, calibration.alignment.ratioTolerance)
    : undefined
  const noticeTimes = new Map<string, number>()
  data = new DoubanDataSource({
    historyListing: id => savedListing(getUser().get(), id),
    findCredits: (query, signal) => services.playback.findCredits(query, signal),
    imageUrl: url => proxy!.registerImage(url),
    cacheDir: join(app.getPath('userData'), 'cache'),
    searchTitlesDir: join(app.getAppPath(), 'resources'),
    onSearchDiagnostic: event => console.info('[search]', JSON.stringify(event)),
    fetch: createTransport(),
    onHome: feed => mainWindow?.webContents.send('panda:home', feed),
    onWarning: warning => {
      const now = Date.now(), key = warning.code
      console.info('[metadata]', warning.operation, warning.code)
      if (now - (noticeTimes.get(key) ?? 0) < 60000) return
      noticeTimes.set(key, now)
      mainWindow?.webContents.send('panda:notice', { code: key, message: key === 'CACHED' ? extra.cachedMetadata : key === 'STORAGE' ? extra.saveError : extra.partialMetadata })
    }
  })
  // The home page is what the window opens on: read it while the window is still being built.
  void data.home().catch(() => { /* The page's own request reports the failure. */ })
  const userPath = join(app.getPath('userData'), 'user-v1.json')
  const openUser = (store: UserStore) => {
    void restoreFavoriteListings(store, id => data!.cachedListing(id)).catch(() => console.info('[metadata] Could not restore favorites'))
    return store
  }
  const getUser = () => user ??= openUser(new UserStore(userPath))
  const historyLan = new LanHistory(historyExchange(() => getUser().get(), async action => {
    const next = await getUser().dispatch(action)
    mainWindow?.webContents.send('panda:user', next)
    return next
  }, id => data!.cachedListing(id)))
  let sharing = false
  const updateSharing = (enabled = false) => {
    if (sharing === enabled) return
    sharing = enabled
    if (enabled) void historyLan.start().catch(() => { sharing = false })
    else historyLan.stop()
  }
  try { updateSharing(getUser().get().settings.lanHistory) } catch { /* user recovery is shown by the renderer */ }
  const customRoutes = desktopCustomRoutes(join(app.getPath('userData'), 'custom-routes-v1.json'))
  const drpy = desktopDrpyRoutes(join(app.getPath('userData'), 'drpy-routes-v1.json'))
  const routes = new CombinedPlaybackRoutes(customRoutes, drpy)
  const routeSettings: Omit<import('../shared/custom-routes').CustomRoutesApi, 'builtInSources'> = {
    get: () => customRoutes.get(),
    setEnabled: (id, enabled) => id === null
      ? customRoutes.setEnabled(null, enabled)
      : Promise.reject(new Error(extra.customRouteUnsupportedDevice)),
  }
  danmu = new DanmuService()
  const services: Services = {
    data,
    routes: routeSettings,
    drpy,
    playback: new PlaybackService({ proxy, loadDefaultRules: () => sourceRules.load(), health, routes,
      loadSuggestionRules: () => sourceRules.loadForSuggestions(),
      onSourceFailure: (source, reason, ms) => console.info('[source]', source, reason, ms + 'ms'),
      onCatalogueUpdate: id => mainWindow?.webContents.send('panda:catalogue', id),
    }),
    danmu,
    health,
    offsets,
    alignment: calibration?.alignment,
    buffer: calibration?.buffer,
    budget: calibration?.budget,
    user: getUser,
    searchPreview: (request, results) => mainWindow?.webContents.send('panda:search-preview', { request, results }),
    changed: () => {
      const state = getUser().get()
      updateSharing(state.settings.lanHistory)
      mainWindow?.webContents.send('panda:user', state)
    },
    recovery: () => UserStore.recovery(userPath),
    recover: restoreBackup => { user = openUser(UserStore.recover(userPath, restoreBackup)); return user.get() }
  }
  const isMac = process.platform === 'darwin'
  mainWindow = new BrowserWindow({
    ...geometry,
    ...(isMac
      ? { frame: true, titleBarStyle: 'hiddenInset' as const, trafficLightPosition: { x: 16, y: 22 } }
      : { frame: false }),
    show: false, backgroundColor: '#0e0d0b',
    autoHideMenuBar: true, title: t.app.name,
    icon: join(app.getAppPath(), 'resources/app-icon.png'),
    webPreferences: {
      preload: join(__dirname, '../preload/index.js'),
      contextIsolation: true, sandbox: true, nodeIntegration: false,
      // Automated inactive windows still need a real frame clock for the
      // performance probe. Electron otherwise throttles requestAnimationFrame
      // to roughly 1 Hz as soon as the test window is shown without focus.
      webSecurity: true, spellcheck: false, backgroundThrottling: !keepWindowHidden && !showInactive,
    }
  })
  if (desktopPlatform === 'win32' && savedWindowBounds) mainWindow.setBounds(savedWindowBounds)
  if (restoredWindow.maximized) mainWindow.maximize()
  if (isMac) {
    Menu.setApplicationMenu(Menu.buildFromTemplate([
      { role: 'appMenu' },
      { role: 'editMenu' },
      { role: 'windowMenu' },
    ]))
  } else {
    mainWindow.setMenu(null)
  }
  session.defaultSession.setPermissionRequestHandler((_contents, _permission, callback) => callback(false))
  session.defaultSession.setPermissionCheckHandler(() => false)
  mainWindow.webContents.setWindowOpenHandler(() => ({ action: 'deny' }))
  mainWindow.webContents.on('will-navigate', (event, url) => { if (!trustedUrl(url)) event.preventDefault() })
  mainWindow.webContents.on('will-attach-webview', event => event.preventDefault())
  ipcMain.handle('panda:invoke', async (event, method: unknown, args: unknown) => {
    if (!trusted(event) || typeof method !== 'string' || method.length > 40 || !Array.isArray(args) || args.length > 4) return { ok: false, error: { code: 'INVALID_INPUT', message: extra.invalidInput } }
    return rpc(async () => {
      switch (method) {
        case 'history.sync':
          if (!getUser().get().settings.lanHistory) throw new Error('INVALID_INPUT')
          updateSharing(true)
          return historyLan.sync()
        case 'window.state': return windowState()
        case 'window.minimize': mainWindow!.minimize(); return
        case 'window.maximize': mainWindow!.isMaximized() ? mainWindow!.unmaximize() : mainWindow!.maximize(); return
        case 'window.close': setImmediate(() => mainWindow?.close()); return
        case 'window.fullscreen':
          if (typeof args[0] !== 'boolean') throw new Error('INVALID_INPUT')
          mainWindow!.setFullScreen(args[0]); return
        case 'app.info': return { version: app.getVersion(), platform: desktopPlatform, arch: process.arch }
        case 'app.checkUpdate': {
          checkedUpdateAsset = undefined
          const { asset, ...result } = await checkUpdate(app.getVersion())
          checkedUpdateAsset = asset
          if (!asset || downloadedUpdate?.asset.sha256 !== asset.sha256 || downloadedUpdate.asset.name !== asset.name) {
            downloadedUpdate = undefined
          }
          return result
        }
        case 'app.downloadUpdate': {
          const asset = checkedUpdateAsset
          if (!asset || downloadingUpdate || installingUpdate) throw new Error(extra.updateDownloadFailed)
          downloadingUpdate = true
          try {
            const destination = join(updatesDir, asset.name)
            await cleanupUpdateCache(updatesDir, asset.name)
            await downloadUpdate(asset, destination, progress => {
              if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send('panda:update-progress', progress)
            })
            downloadedUpdate = { asset, filePath: destination }
            return true
          } finally {
            downloadingUpdate = false
          }
        }
        case 'app.installUpdate': {
          const ready = downloadedUpdate
          if (!ready || downloadingUpdate || installingUpdate) throw new Error(extra.updateInstallFailed)
          installingUpdate = true
          const installDir = app.isPackaged ? dirname(app.getPath('exe')) : undefined
          try {
            await launchUpdateInstaller(ready.filePath, ready.asset, installDir)
          } catch (error) {
            installingUpdate = false
            throw error
          }
          if (process.platform === 'win32' || (process.platform === 'linux' && ready.asset.name.endsWith('.AppImage'))) {
            setImmediate(() => mainWindow?.close())
          } else {
            installingUpdate = false
          }
          return
        }
        case 'app.openReleases': return shell.openExternal(RELEASE_PAGE)
        case 'user.exportRecovery': {
          const contents = UserStore.recoveryExport(userPath)
          const result = await dialog.showSaveDialog(mainWindow!, {
            title: extra.exportRecovery, defaultPath: join(app.getPath('documents'), 'Panda-recovery.json'),
            filters: [{ name: 'JSON', extensions: ['json'] }], properties: ['dontAddToRecent'],
          })
          if (result.canceled || !result.filePath) return { status: 'cancelled' }
          if ([userPath, `${userPath}.bak`].some(path => resolve(path).toLowerCase() === resolve(result.filePath).toLowerCase())) throw new Error('INVALID_INPUT')
          try { writeFileSync(result.filePath, contents, { mode: 0o600, flush: true }) }
          catch (cause) { throw new Error('STATE_WRITE_FAILED', { cause }) }
          return { status: 'saved' }
        }
        default: return invokeData(method, args, services)
      }
    }, method === 'data.playback' || method === 'data.retryPlayback' || method === 'data.playbackFrom' || method === 'playback.prepareSwitch' || method === 'data.availability')
  })
  ipcMain.on('panda:close-ready', (event, nonce: unknown) => {
    if (trusted(event) && typeof nonce === 'string' && nonce === closingNonce) void finishClose()
  })
  mainWindow.on('maximize', emitWindowState)
  mainWindow.on('unmaximize', emitWindowState)
  mainWindow.on('resize', scheduleSaveBounds)
  mainWindow.on('move', scheduleSaveBounds)
  mainWindow.on('maximize', scheduleSaveBounds)
  mainWindow.on('unmaximize', scheduleSaveBounds)
  mainWindow.on('enter-full-screen', emitWindowState)
  mainWindow.on('leave-full-screen', emitWindowState)
  if (!keepWindowHidden) mainWindow.once('ready-to-show', () => showInactive ? mainWindow?.showInactive() : mainWindow?.show())
  mainWindow.on('close', event => {
    if (canClose) return
    event.preventDefault()
    if (closingNonce) return
    closingNonce = randomUUID()
    mainWindow!.webContents.send('panda:closing', closingNonce)
    closeTimer = setTimeout(() => void finishClose(), 2000)
  })
  mainWindow.on('closed', () => {
    historyLan.stop()
    services.libraryRequests?.forEach(controller => controller.abort())
    services.danmuStarts?.forEach(controller => controller.abort())
    danmu?.clear()
    danmu = undefined
    mainWindow = undefined
    void proxy?.close()
  })
  await loadRenderer(mainWindow)
}

if (!app.requestSingleInstanceLock()) app.quit()
else {
  app.on('second-instance', () => {
    if (keepWindowHidden) return
    if (mainWindow?.isMinimized()) mainWindow.restore()
    if (showInactive) { mainWindow?.showInactive(); return }
    mainWindow?.show(); mainWindow?.focus()
  })
  app.on('activate', () => {
    if (keepWindowHidden) return
    if (mainWindow && !mainWindow.isDestroyed()) {
      if (mainWindow.isMinimized()) mainWindow.restore()
      mainWindow.show()
      mainWindow.focus()
    }
  })
  app.whenReady().then(createWindow).catch(async error => {
    if (closingNonce || canClose) { await proxy?.close(); return }
    const failure = { at: new Date().toISOString(), version: app.getVersion(), code: error?.code, errno: error?.errno, message: error instanceof Error ? error.message.slice(0, 1000) : 'Unknown startup error' }
    console.error('[startup]', JSON.stringify(failure))
    try { mkdirSync(app.getPath('userData'), { recursive: true }); writeFileSync(join(app.getPath('userData'), 'startup-error.json'), JSON.stringify(failure, null, 2)) } catch { /* Keep the visible startup failure when diagnostic storage is unavailable. */ }
    if (!keepWindowHidden) dialog.showErrorBox(t.app.name, extra.startFailed)
    await proxy?.close()
    app.exit(1)
  })
  app.on('window-all-closed', () => app.quit())
}
