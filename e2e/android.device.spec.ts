import { chromium, expect, test, type Page, type TestInfo } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { createTempRun } from '../scripts/temp-manager.cjs'
import { initialUserState } from '../src/shared/user-state'
import { mobileFixture, primary } from './mobile-fixture'
import { recordPerformance } from './quality-performance'

const profile = process.env.PANDA_QA_PROFILE!
const tv = profile === 'tv'
const application = tv ? 'app.panda.tv.qa' : 'app.panda.mobile.qa'
const activity = tv ? 'app.panda.tv.ui.MainActivity' : 'app.panda.mobile.MainActivity'

function adb(...args: string[]) {
  return execFileSync(process.env.PANDA_QA_ADB!, ['-s', process.env.PANDA_QA_SERIAL!, ...args], {
    windowsHide: true, timeout: 15_000, maxBuffer: 12 * 1024 * 1024,
  })
}

function shell(...args: string[]) {
  return adb('shell', ...args).toString().trim()
}

type Orientations = Record<string, string | null>
type VideoFrames = Record<string, { seconds: number; total: number; dropped: number }>

async function checkTvFocus() {
  const hierarchy = '/data/local/tmp/panda-tv-qa-' + process.pid + '.xml'
  const focusedControl = () => {
    // Some Android versions write a valid XML file but fail during uiautomator teardown.
    adb('exec-out', 'uiautomator', 'dump', hierarchy)
    const xml = shell('cat', hierarchy)
    shell('rm', '-f', hierarchy)
    const node = xml.match(/<node [^>]*focused="true"[^>]*>/)?.[0]
    if (!node?.includes('package="' + application + '"')) return undefined
    return node.match(/text="([^"]+)"/)?.[1] ?? node.match(/bounds="([^"]+)"/)?.[1]
  }
  try {
    shell('input', 'keyevent', 'KEYCODE_DPAD_UP', 'KEYCODE_DPAD_UP')
    await expect.poll(focusedControl, { timeout: 15_000 }).toBe('首页')
    shell('input', 'keyevent', 'KEYCODE_DPAD_LEFT')
    const settings = focusedControl()
    expect(settings).toBeTruthy()
    expect(settings).not.toBe('首页')
    shell('input', 'keyevent', 'KEYCODE_DPAD_RIGHT')
    await expect.poll(focusedControl, { timeout: 15_000 }).toBe('首页')
  } finally {
    shell('rm', '-f', hierarchy)
  }
}

async function touchControls(page: Page, scope: string) {
  const input = await page.context().newCDPSession(page)
  const target = (selector: string) => page.evaluate(selector => {
    const element = document.querySelector(selector)
    if (!element) return null
    const box = element.getBoundingClientRect()
    const x = box.left + box.width / 2, y = box.top + box.height / 2
    return box.width && box.height && element.contains(document.elementFromPoint(x, y)) ? { x, y } : null
  }, scope + ' ' + selector)
  const tap = async (selector: string) => {
    await expect.poll(() => target(selector), { message: 'Tappable ' + selector }).toBeTruthy()
    const point = await target(selector)
    if (!point) throw new Error('Control disappeared before tap ' + selector)
    await input.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [point] })
    await input.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] })
  }
  return { target, tap, detach: () => input.detach() }
}

async function checkTabletFilters(page: Page) {
  const base = new URL(page.url()).origin
  await mobileFixture(page, 'android', base, true)
  await page.goto(base + '/index.html?qa=1#/channel/movie')
  const { tap, detach } = await touchControls(page, '.app[data-form-factor="tablet"]')
  const gridTop = () => page.evaluate(() => document.querySelector('.grid .card__link')?.getBoundingClientRect().top)
  try {
    await expect.poll(gridTop, { timeout: 15_000 }).toBeGreaterThan(100)
    const top = (await gridTop())!
    for (let i = 0; i < 5; i++) {
      await tap('.filters__toggle[aria-expanded="true"]')
      await expect.poll(gridTop).toBeLessThan(top - 100)
      await tap('.filters__toggle[aria-expanded="false"]')
      await expect.poll(gridTop).toBeCloseTo(top, 0)
    }
  } finally {
    await detach()
  }
}

async function checkFullscreen(page: Page, orientations: Orientations, videoFrames: VideoFrames) {
  const base = new URL(page.url()).origin
  const { files, sources } = await mobileFixture(page, 'android', base, true)
  sources.splice(1)
  const user = initialUserState()
  // alignment.mp4 has no audio track. Keep the real playback defaults.
  user.history = [{ id: 'db-1001', episode: 12, position: 2, duration: 30, at: Date.now() }]
  files.set(primary, JSON.stringify(user))
  // Exercise the phone's scrollable strip and HD's episode grid under the playing video.
  const entries = Array.from({ length: 36 }, (_, i) => '第' + (i + 1) + '集$https://media.fixture.example.org/' + (i + 1) + '.mp4')
  await page.route(base + '/__panda/fetch', route => {
    const upstream = new URL(route.request().postDataJSON().url)
    if (/\/(tv|movie)\/1001$/.test(upstream.pathname)) {
      return route.fulfill({ json: { id: '1001', title: '回归剧集', type: 'tv', episodes_count: entries.length, year: '2023' } })
    }
    if (upstream.hostname === 'a.fixture.example.org') return route.fulfill({ json: { list: [{
      vod_id: '10', vod_name: '回归剧集', type_name: '国产剧', vod_year: '2023', vod_play_from: 'fixture', vod_play_url: entries.join('#'),
    }] } })
    return route.fallback()
  })
  // The casting fixture has too few frames to distinguish a rotation from normal playback.
  const media = readFileSync(join('e2e', 'fixtures', 'alignment.mp4'))
  await page.route(base + '/__panda/seg/**', route => {
    const range = /^bytes=(\d+)-(\d*)$/.exec(route.request().headers().range ?? '')
    const start = range ? Number(range[1]) : 0
    const end = range?.[2] ? Math.min(Number(range[2]), media.length - 1) : media.length - 1
    return route.fulfill({
      status: range ? 206 : 200, body: media.subarray(start, end + 1), contentType: 'video/mp4',
      headers: { 'Accept-Ranges': 'bytes', ...(range ? { 'Content-Range': `bytes ${start}-${end}/${media.length}` } : {}) },
    })
  })
  const checkDock = async () => {
    await expect.poll(() => page.evaluate(() => {
      const nav = document.querySelector('.bottom-nav')
      if (!nav) return false
      const inset = parseFloat(document.documentElement.style.getPropertyValue('--android-sab')) || 0
      const visible = window.visualViewport
      const rect = nav.getBoundingClientRect()
      const items = [...nav.querySelectorAll('a')]
      return rect.left >= 0 && rect.right <= (visible?.width ?? innerWidth) + 1 &&
        rect.bottom + inset <= (visible?.height ?? innerHeight) + 1 &&
        items.length === 4 && items.every(item => {
          const label = item.querySelector('.bottom-nav__label')?.getBoundingClientRect()
          return label && label.height > 0 && label.bottom <= rect.bottom &&
            item.contains(document.elementFromPoint(label.left + label.width / 2, label.bottom - 1))
        })
    }), { message: 'All four dock labels must be tappable above the Android navigation bar' }).toBe(true)
  }
  if (profile === 'mobile') {
    await page.goto(base + '/index.html?qa=1#/me/history')
    await checkDock()
  }
  await page.goto(base + '/index.html?qa=1#/detail/db-1001')
  const formFactor = profile === 'hd' ? 'tablet' : 'phone'
  // Older Huawei WebViews lack Element.checkVisibility used by Playwright's locator assertions.
  await expect.poll(() => page.evaluate(() => document.querySelector<HTMLElement>('.app')?.dataset.formFactor),
    { timeout: 15_000, message: 'Android ' + profile + ' requires the ' + formFactor + ' layout' }).toBe(formFactor)
  const time = () => page.evaluate(() => document.querySelector<HTMLVideoElement>('.mobile-watch video')?.currentTime ?? 0)
  await expect.poll(time, { timeout: 20_000 }).toBeGreaterThan(2.5)
  const original = await page.evaluateHandle(() => document.querySelector<HTMLVideoElement>('.mobile-watch video')!)
  const soundEnabled = () => original.evaluate(video => !video.muted && video.volume > 0)
  expect(await soundEnabled()).toBe(true)
  const before = await time()
  const sample = () => original.evaluate(video => {
    const quality = video.getVideoPlaybackQuality?.()
    return quality && { seconds: video.currentTime, total: quality.totalVideoFrames, dropped: quality.droppedVideoFrames }
  })
  let previous = await sample()
  const recordFrames = async (phase: string) => {
    const next = await sample()
    if (previous && next && next.total >= previous.total && next.dropped >= previous.dropped && next.seconds >= previous.seconds) {
      videoFrames[phase] = {
        seconds: next.seconds - previous.seconds, total: next.total - previous.total, dropped: next.dropped - previous.dropped,
      }
    }
    previous = next
  }
  const readOrientation = (step: string) => {
    // A virtual display can precede the display hosting the QA activity.
    const displays = shell('dumpsys', 'window', 'displays').split(/Display: mDisplayId=/)
    const active = displays.find(display => display.split('\n').some(line => line.includes('mCurrentFocus=') && line.includes(application + '/')))
    const value = active?.match(/mCurrentAppOrientation=(\S+)/)?.[1] ?? null
    orientations[step] = value
    return value
  }
  const initial = readOrientation('inline')
  const inPage = formFactor === 'phone' && await page.evaluate(() => window.panda.window.rotatePlayerInPage === true)
  const landscape = inPage ? initial ?? '' : /SENSOR_LANDSCAPE|^6$/
  const checkOrientation = async (step: string, expected: RegExp | string) => {
    if (!initial) {
      readOrientation(step)
      return
    }
    const actual = expect.poll(() => readOrientation(step))
    if (typeof expected === 'string') await actual.toBe(expected)
    else await actual.toMatch(expected)
  }
  const { tap, target, detach } = await touchControls(page, '.mobile-watch')
  const fullscreen = () => page.evaluate(() => document.querySelector('.mobile-watch')?.hasAttribute('data-fullscreen'))
  const selected = () => page.evaluate(() => document.querySelector('.watch-eps [data-current]')?.textContent)
  await expect.poll(selected).toBe('12')
  const inlineEpisode = await target('.watch-eps [data-current]')
  expect(inlineEpisode).toBeTruthy()
  await recordFrames('inline')
  await tap('.player__fullscreen')
  await expect.poll(fullscreen).toBe(true)
  await expect.poll(() => page.evaluate(local => {
    const player = document.querySelector<HTMLElement>('.mobile-watch__player')!
    const bounds = player.getBoundingClientRect()
    return player.offsetWidth > player.offsetHeight && (innerWidth < innerHeight) === local &&
      Math.abs(bounds.width - innerWidth) < 1 && Math.abs(bounds.height - innerHeight) < 1
  }, inPage)).toBe(true)
  await checkOrientation('fullscreen', landscape)
  await recordFrames('enterFullscreen')
  await tap('.player__lock')
  await expect.poll(() => target('.player__lock-shield')).toBeTruthy()
  await checkOrientation('locked', inPage ? initial ?? '' : /(?:^|_)LOCKED$|^14$/)
  await recordFrames('lock')
  await tap('.player__lock-shield')
  await expect.poll(() => target('.player__unlock')).toBeTruthy()
  expect(await target('.player__play')).toBeNull()
  await expect.poll(() => target('.player__unlock')).toBeNull()
  await recordFrames('lockedPlayback')
  shell('input', 'keyevent', 'KEYCODE_BACK')
  await tap('.player__unlock')
  await expect.poll(() => target('.player__lock')).toBeTruthy()
  await expect.poll(fullscreen).toBe(true)
  await checkOrientation('unlocked', landscape)
  await recordFrames('unlock')
  shell('input', 'keyevent', 'KEYCODE_BACK')
  await expect.poll(fullscreen).toBe(false)
  await checkOrientation('restored', initial ?? '')
  await expect.poll(() => page.evaluate(() => document.querySelector('.mobile-watch')?.hasAttribute('data-fullscreen-view'))).toBe(false)
  await recordFrames('exitFullscreen')
  await expect.poll(selected).toBe('12')
  await expect.poll(() => target('.watch-eps [data-current]')).toBeTruthy()
  if (inPage) expect((await target('.watch-eps [data-current]'))!.x).toBeCloseTo(inlineEpisode!.x, 0)
  await expect.poll(time).toBeGreaterThan(before)
  expect(await original.evaluate(video => video === document.querySelector('.mobile-watch video') && !video.paused)).toBe(true)
  expect(await soundEnabled()).toBe(true)
  await detach()
  if (profile === 'mobile') {
    shell('input', 'keyevent', 'KEYCODE_BACK')
    await checkDock()
  }
}

async function checkWebView(info: TestInfo, check: (page: Page) => Promise<void>) {
  const pid = shell('pidof', application).split(' ')[0]
  expect(pid).toMatch(/^\d+$/)
  const port = adb('forward', 'tcp:0', 'localabstract:webview_devtools_remote_' + pid).toString().trim()
  try {
    const endpoint = 'http://127.0.0.1:' + port
    await expect.poll(async () => {
      try {
        const response = await fetch(endpoint + '/json/list', { signal: AbortSignal.timeout(1000) })
        const targets = await response.json() as Array<{ url: string }>
        return targets.some(target => target.url.startsWith('http://127.0.0.1:'))
      } catch { return false }
    }, { timeout: 20_000 }).toBe(true)
    const browser = await chromium.connectOverCDP(endpoint, { noDefaults: true })
    try {
      const page = browser.contexts().flatMap(context => context.pages()).find(page => page.url().startsWith('http://127.0.0.1:'))
      if (!page) throw new Error('Panda WebView unavailable')
      await check(page)
      await recordPerformance(page, info)
    } finally {
      await browser.close()
    }
  } finally {
    adb('forward', '--remove', 'tcp:' + port)
  }
}

async function runDevice(info: TestInfo, check: (orientations: Orientations, videoFrames: VideoFrames) => Promise<void>) {
  const orientations: Orientations = {}
  const videoFrames: VideoFrames = {}
  let launch = ''
  try {
    launch = shell('am', 'start', '-W', '-S', '-n', application + '/' + activity)
    expect(launch).toContain('Status: ok')
    const focused = () => shell('dumpsys', 'window').split('\n').some(line => line.includes('mCurrentFocus=') && line.includes(application + '/'))
    await expect.poll(focused, { timeout: 15_000 }).toBe(true)
    await check(orientations, videoFrames)
    expect(focused()).toBe(true)
  } catch (error) {
    const run = createTempRun('device-runs', profile)
    try {
      const screen = join(run.path, 'failure.png')
      writeFileSync(screen, adb('exec-out', 'screencap', '-p'))
      await info.attach('device-screen', { path: screen, contentType: 'image/png' })
    } catch { /* A disconnected device cannot provide a screenshot. */ }
    writeFileSync(join(run.path, 'orientations.json'), JSON.stringify(orientations, null, 2))
    run.finalize({ success: false })
    await info.attach('fixture-evidence', { body: run.path, contentType: 'text/plain' })
    throw error
  } finally {
    try {
      await recordAndroidMetrics(info, launch, orientations, videoFrames)
    } finally {
      shell('am', 'force-stop', application)
    }
  }
}

if (tv) {
  test('TV remote focus wraps between Home and Settings', async ({}, info) => runDevice(info, checkTvFocus))
} else {
  test('Android playback handles fullscreen lock, rotation and native Back', async ({}, info) =>
    runDevice(info, (orientations, frames) => checkWebView(info, page => checkFullscreen(page, orientations, frames))))
  if (profile === 'hd') {
    test('Android tablet channels repeatedly collapse and restore the filter panel', async ({}, info) =>
      runDevice(info, () => checkWebView(info, checkTabletFilters)))
  }
}

async function recordAndroidMetrics(info: TestInfo, launch: string, orientations: Orientations, videoFrames: VideoFrames) {
  const graphics = shell('dumpsys', 'gfxinfo', application)
  const memory = shell('dumpsys', 'meminfo', application)
  const stats = {
    profile, android: shell('getprop', 'ro.build.version.release'), orientations: tv ? undefined : orientations,
    videoFrames: Object.keys(videoFrames).length ? videoFrames : undefined,
    size: shell('wm', 'size'), density: shell('wm', 'density'),
    startupMs: Number(launch.match(/TotalTime:\s*(\d+)/)?.[1]),
    frames: Number(graphics.match(/Total frames rendered:\s*(\d+)/)?.[1]),
    jankyFrames: Number(graphics.match(/Janky frames:\s*(\d+)/)?.[1]),
    totalPssKB: Number(memory.match(/TOTAL PSS:\s*(\d+)/)?.[1]),
  }
  await info.attach('android-metrics', { body: JSON.stringify(stats), contentType: 'application/json' })
}
