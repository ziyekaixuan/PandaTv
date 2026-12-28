import { _electron, expect, type ElectronApplication, type Page, type TestInfo } from '@playwright/test'
import { mkdirSync, readFileSync, symlinkSync, writeFileSync } from 'node:fs'
import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { fixtureSourceRules, qualityNetwork } from './quality-network'
import { createTempRun } from '../scripts/temp-manager.cjs'
import { installPerformanceProbe } from './quality-performance'

function fixtureLaunchOptions(dir: string, origin: string) {
  const env: Record<string, string> = Object.fromEntries(Object.entries(process.env).filter((entry): entry is [string, string] => entry[1] !== undefined))
  delete env.ELECTRON_RUN_AS_NODE
  delete env.PANDA_SOURCE_CONFIG
  env.PANDA_USER_DATA_DIR = join(dir, 'user-data')
  mkdirSync(env.PANDA_USER_DATA_DIR, { recursive: true })
  writeFileSync(join(env.PANDA_USER_DATA_DIR, 'drpy-routes-v1.json'),
    JSON.stringify({ version: 1, enabled: false, disabledSites: [], groups: [] }))
  env.PANDA_E2E_NETWORK_ORIGIN = origin
  delete env.NODE_OPTIONS
  delete env.ELECTRON_RENDERER_URL
  delete env.PANDA_UPDATE_URL
  const executablePath = process.env.PANDA_E2E_EXECUTABLE ? resolve(process.env.PANDA_E2E_EXECUTABLE) : undefined
  const wrapper = join(dir, 'application')
  if (executablePath) {
    // Supply the same fixture catalogues before startup; inject only the HTTP
    // boundary into the installed app once Playwright connects to its main process.
    env.PANDA_SOURCE_CONFIG = join(dir, 'play-sources.json')
    writeFileSync(env.PANDA_SOURCE_CONFIG, JSON.stringify(fixtureSourceRules))
  } else {
    mkdirSync(wrapper)
    symlinkSync(resolve('resources'), join(wrapper, 'resources'), 'junction')
    writeFileSync(join(wrapper, 'package.json'), JSON.stringify({ name: 'panda-quality-fixture', version: '1.1.4', main: 'bootstrap.cjs' }))
    writeFileSync(join(wrapper, 'bootstrap.cjs'), `require(${JSON.stringify(resolve('e2e/network-boundary.cjs'))}); require(${JSON.stringify(resolve('out/main/index.js'))});`)
  }
  const audioArgs = process.env.PANDA_E2E_SILENT_OUTPUT === '2' ? ['--disable-audio-output'] : process.env.PANDA_E2E_SILENT_OUTPUT === '1' ? ['--mute-audio'] : []
  const extraArgs = (process.env.PANDA_E2E_EXTRA_ARGS ?? '').split(/\s+/).filter(Boolean)
  return { executablePath, args: [...extraArgs, ...audioArgs, ...(executablePath ? [] : [wrapper])], env, cwd: process.cwd(), timeout: 30000 }
}

export async function desktopTestWindow(app: ElectronApplication) {
  const page = await app.firstWindow()
  if (process.platform === 'win32' && process.env.PANDA_E2E_HIDE_WINDOW === '1') {
    // Windows can deliver only one compositor frame per second to a hidden
    // window even with backgroundThrottling off. Keep drawing without taking
    // focus, intercepting desktop clicks or displaying a taskbar button.
    await app.evaluate(({ BrowserWindow }) => {
      const win = BrowserWindow.getAllWindows()[0]
      win.setSkipTaskbar(true)
      win.setIgnoreMouseEvents(true)
      win.setOpacity(0)
      win.showInactive()
    })
  }
  return page
}

async function observeDesktop(app: ElectronApplication, dir: string, { executablePath, args }: ReturnType<typeof fixtureLaunchOptions>) {
  const page = await desktopTestWindow(app)
  const errors: string[] = []
  const logs: Array<{ at: number; process: string; message: string }> = []
  app.on('console', message => logs.push({ at: Date.now(), process: 'main', message: message.text() }))
  page.on('console', message => logs.push({ at: Date.now(), process: 'renderer', message: message.text() }))
  page.on('pageerror', error => errors.push(String(error)))
  await page.evaluate(() => {
    const events: Array<Record<string, unknown>> = []
    ;(window as unknown as { qualityMediaEvents: typeof events }).qualityMediaEvents = events
    for (const name of ['loadedmetadata', 'loadeddata', 'playing', 'play', 'pause', 'waiting', 'stalled', 'error', 'emptied']) document.addEventListener(name, event => {
      const v = event.target
      if (v instanceof HTMLVideoElement) events.push({ at: Date.now(), name, paused: v.paused, time: v.currentTime, readyState: v.readyState, error: v.error?.message })
    }, true)
  })
  await page.locator('.topbar').waitFor()
  await installPerformanceProbe(page)
  const runtime = await app.evaluate(({ app }) => ({ appPath: app.getAppPath(), executable: app.getPath('exe'), packaged: app.isPackaged, versions: process.versions }))
  expect(runtime.packaged).toBe(Boolean(executablePath))
  const applicationPath = executablePath ? runtime.appPath : process.cwd()
  expect(fileURLToPath(page.url())).toBe(join(applicationPath, 'out/renderer/index.html'))
  writeFileSync(join(dir, 'runtime-identity.json'), JSON.stringify({
    ...runtime,
    executableSha256: createHash('sha256').update(readFileSync(runtime.executable)).digest('hex'),
    frontend: page.url(), main: join(applicationPath, 'out/main/index.js'), preload: join(applicationPath, 'out/preload/index.js'),
    resources: join(applicationPath, 'resources'), audioOutput: args.find(arg => ['--disable-audio-output', '--mute-audio'].includes(arg)) ?? 'default',
    input: executablePath ? 'Controlled HTTP responses after startup; installed production main, preload and renderer' : 'Controlled HTTP responses; production main, preload and renderer',
  }, null, 2))
  return { page, errors, logs }
}

export async function fixtureDesktop(info: TestInfo) {
  const run = createTempRun('quality-fixtures/runs', info.title.slice(0, 60))
  const dir = run.path
  // An Electron launch error can end the test before an attachment is sent.
  info.annotations.push({ type: '_fixture-evidence', description: dir })
  let app: ElectronApplication | undefined
  let network: Awaited<ReturnType<typeof qualityNetwork>> | undefined
  async function close(passed: boolean) {
    const results = await Promise.allSettled([app?.close(), network?.close()])
    const failure = results.find(result => result.status === 'rejected')
    const success = passed && !failure
    run.finalize({ success })
    if (failure) throw failure.reason
  }
  try {
    network = await qualityNetwork()
    const options = fixtureLaunchOptions(dir, network.origin)
    app = await _electron.launch(options)
    if (options.executablePath) await app.evaluate((_, boundary) => {
      if (!process.mainModule?.require) throw new Error('Packaged main process does not expose its CommonJS module loader')
      process.mainModule.require(boundary)
    }, resolve('e2e/network-boundary.cjs'))
    if (!await app.evaluate(() => process.env.PANDA_E2E_BOUNDARY_LOADED === 'true')) {
      throw new Error('The required network boundary was not loaded')
    }
    const { page, errors, logs } = await observeDesktop(app, dir, options)
    const { calls } = network
    async function finish(passed: boolean) {
      let success = false
      try {
        writeFileSync(join(dir, 'transport-calls.json'), JSON.stringify(calls, null, 2))
        writeFileSync(join(dir, 'page-errors.json'), JSON.stringify(errors, null, 2))
        writeFileSync(join(dir, 'runtime-logs.json'), JSON.stringify(logs, null, 2))
        const events = await page.evaluate(() => (window as unknown as { qualityMediaEvents?: unknown }).qualityMediaEvents ?? [])
        writeFileSync(join(dir, 'media-events.json'), JSON.stringify(events, null, 2))
        success = passed && errors.length === 0
      } finally {
        await close(success)
      }
    }
    return { app, page, network, dir, errors, info, close: finish }
  } catch (error) {
    await close(false)
    throw error
  }
}

export async function resize(app: ElectronApplication, width: number, height: number, zoom = 1) {
  await app.evaluate(({ BrowserWindow }, values) => { const win = BrowserWindow.getAllWindows()[0]; win.setSize(values.width, values.height); win.webContents.setZoomFactor(values.zoom) }, { width, height, zoom })
}
export async function playing(page: Page, minimum = 1, timeout = 45000) {
  await page.waitForFunction(min => { const v = document.querySelector<HTMLVideoElement>('.player__video'); return Boolean(v && v.videoWidth > 0 && v.readyState >= 2 && !v.paused && v.currentTime >= min) }, minimum, { timeout })
  const before = await page.locator('.player__video').evaluate(v => (v as HTMLVideoElement).currentTime)
  await expect.poll(() => page.locator('.player__video').evaluate(v => (v as HTMLVideoElement).currentTime), { timeout: 10000 }).toBeGreaterThan(before + .2)
}
export async function openFixturePlayer(page: Page, id = 'db-2001', episode = 1) {
  await page.evaluate(id => { location.hash = `#/detail/${id}` }, id)
  await page.locator('.detail__actions').waitFor()
  if (episode > 1) await page.locator(`a[href="#/play/${id}/${episode}"]`).first().click()
  else await page.locator(`.detail__actions a[href="#/play/${id}"]`).click()
  await playing(page)
}
// The player hides its controls while the pointer is stationary. Move the
// pointer onto the control's box first: the resulting pointermove wakes the
// overlay, and waiting for data-idle to clear avoids clicking the video layer
// that sits under the paused overlay.
export async function hoverPlayerLocator(page: Page, control: ReturnType<Page['locator']>) {
  const box = await control.boundingBox()
  if (!box) throw new Error('Player control is not rendered')
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2)
  await page.waitForFunction(() => !document.querySelector('.player')?.hasAttribute('data-idle'))
  await control.hover()
}

export async function clickPlayerLocator(page: Page, control: ReturnType<Page['locator']>) {
  await hoverPlayerLocator(page, control)
  await control.click()
}

export async function clickPlayerControl(page: Page, name: string) {
  await clickPlayerLocator(page, page.getByRole('button', { name, exact: true }))
}

export async function choose(page: Page, label: string, value: string) {
  await clickPlayerControl(page, label)
  await page.getByRole('menuitemradio', { name: value, exact: true }).click()
}
export async function screenshot(page: Page, path: string, app?: ElectronApplication) {
  await page.evaluate(() => document.fonts.ready)
  await page.waitForTimeout(250)
  if (app) {
    // Capture the whole window surface at its native scale. A CSS viewport
    // screenshot can crop the right and bottom edges when Electron is zoomed.
    // Headless Xvfb compositors on Linux can throw UnknownVizError here; fall through to Playwright/CDP.
    try {
      const png = await app.evaluate(async ({ BrowserWindow }) => {
        const view = BrowserWindow.getAllWindows()[0].webContents
        const image = await view.capturePage(undefined, { stayHidden: true })
        if (image.isEmpty()) throw new Error('Empty Electron window capture')
        return image.toPNG().toString('base64')
      })
      writeFileSync(path, Buffer.from(png, 'base64'))
      return
    } catch { /* fall through to page.screenshot / CDP */ }
  }
  try {
    await page.screenshot({ path, timeout: 10000 })
  } catch {
    // An inactive or occluded test window can withhold the compositor surface.
    // Capture without the surface so the replay evidence never blocks the run.
    const cdp = await page.context().newCDPSession(page)
    try {
      const result = await cdp.send('Page.captureScreenshot', { format: 'png', fromSurface: false })
      writeFileSync(path, Buffer.from(result.data, 'base64'))
    } finally { await cdp.detach() }
  }
}

export async function windowScreenshot(app: ElectronApplication, path: string) {
  if (process.platform !== 'darwin') return false
  const bounds = await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].getBounds())
  try {
    execFileSync('/usr/sbin/screencapture', ['-x', `-R${bounds.x},${bounds.y},${bounds.width},${bounds.height}`, path], { stdio: 'pipe' })
    return true
  } catch {
    return false
  }
}

export async function contrast(element: ReturnType<Page['locator']>) {
  return element.evaluate(e => {
    const rgba = (text: string) => { const v = text.match(/[\d.]+/g)!.map(Number); return [v[0], v[1], v[2], v[3] ?? 1] }
    const over = (a: number[], b: number[]) => { const alpha = a[3] + b[3] * (1 - a[3]); return [...a.slice(0, 3).map((v, i) => (v * a[3] + b[i] * b[3] * (1 - a[3])) / alpha), alpha] }
    const luma = (color: number[]) => { const [r, g, b] = color.slice(0, 3).map(v => { const c = v / 255; return c <= .04045 ? c / 12.92 : ((c + .055) / 1.055) ** 2.4 }); return .2126 * r + .7152 * g + .0722 * b }
    const layers: number[][] = []
    for (let node: Element | null = e; node; node = node.parentElement) layers.push(rgba(getComputedStyle(node).backgroundColor))
    const bg = layers.reverse().reduce((base, layer) => over(layer, base), [0, 0, 0, 1])
    const fg = over(rgba(getComputedStyle(e).color), bg)
    return { ratio: (luma(fg) + .05) / (luma(bg) + .05), color: getComputedStyle(e).color, fontSize: getComputedStyle(e).fontSize }
  })
}
