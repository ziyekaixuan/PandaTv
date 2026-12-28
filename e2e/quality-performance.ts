import type { Page, TestInfo } from '@playwright/test'
import { randomUUID } from 'node:crypto'

type AnimationTiming = PerformanceEntry & {
  blockingDuration: number
  scripts: Array<PerformanceEntry & {
    sourceURL: string; sourceFunctionName: string; sourceCharPosition: number; forcedStyleAndLayoutDuration: number
  }>
}

type Interval = { atMs: number; duration: number }

type ProbeState = {
  startedAt: number
  firstInputAt?: number
  firstContentfulPaintMs?: number
  resources: { count: number; transferSize: number; durationMs: number }
  worstFrame?: Interval
  frames: number[]
  beforeInput: number[]
  inputs: number[]
  longTasks?: Interval[]
  longestAnimation?: Interval & {
    blockingMs: number
    slowestScript?: { file?: string; functionName: string; offset: number; durationMs: number; forcedLayoutMs: number }
  }
  events: { atMs: number; type: string; control?: string; inputToFrameMs?: number }[]
}

type QualityWindow = Window & { __pandaQualityPerformance?: () => ProbeState }

export async function installPerformanceProbe(page: Page) {
  const key = 'panda-quality-' + randomUUID()
  const install = (key: string) => {
    const host = window as QualityWindow
    if (host.__pandaQualityPerformance || window !== window.top) return
    let storage: Storage | undefined
    try { storage = window.sessionStorage } catch { /* The initial about:blank can have an opaque origin. */ }
    const saved = storage?.getItem(key)
    const state: ProbeState = saved ? JSON.parse(saved) : {
      startedAt: performance.timeOrigin + performance.now(), frames: [], beforeInput: [], inputs: [], events: [],
      resources: { count: 0, transferSize: 0, durationMs: 0 },
    }
    if (saved) storage?.removeItem(key)
    // Use one timeline across documents, but never measure a frame across navigation.
    const offset = performance.timeOrigin - state.startedAt
    let previous: number | undefined
    document.addEventListener('visibilitychange', () => {
      previous = undefined
      state.events.push({ atMs: offset + performance.now(), type: 'visibilitychange', control: document.visibilityState })
    })
    const onInput = (event: Event) => {
      if (!event.isTrusted || document.hidden) return
      const atMs = offset + performance.now()
      state.firstInputAt ??= atMs
      const element = event.target instanceof Element ? event.target : undefined
      const control = element?.closest('button, a, input, [role="button"]') ?? element
      const selector = control ? [control.localName, ...control.classList].join('.') : 'document'
      const input: ProbeState['events'][number] = { atMs, type: event.type, control: selector }
      state.events.push(input)
      const start = event.timeStamp
      requestAnimationFrame(() => {
        input.inputToFrameMs = performance.now() - start
        state.inputs.push(input.inputToFrameMs)
      })
    }
    for (const type of ['pointerdown', 'keydown', 'wheel']) document.addEventListener(type, onInput, true)
    // Keep route, viewport and media milestones near a stall without recording URLs or input text.
    const milestone = (event: Event) => {
      if (event.target !== window && !(event.target instanceof HTMLVideoElement)) return
      state.events.push({ atMs: offset + performance.now(), type: event.type })
    }
    for (const type of ['resize', 'panda:routechange', 'loadstart', 'loadedmetadata', 'playing', 'waiting', 'seeking', 'seeked']) {
      window.addEventListener(type, milestone, true)
    }
    const frame = (now: number) => {
      if (previous !== undefined && now > previous && !document.hidden) {
        // Classify a frame by when it started. A frame already in progress
        // before the first input belongs to startup, while input latency is
        // measured separately by the rAF scheduled from the input handler.
        const durationMs = now - previous
        if (offset + previous <= (state.firstInputAt ?? Infinity)) state.beforeInput.push(durationMs)
        else {
          state.frames.push(durationMs)
          if (durationMs > (state.worstFrame?.duration ?? 0)) {
            state.worstFrame = { atMs: offset + previous, duration: durationMs }
          }
        }
      }
      previous = now
      requestAnimationFrame(frame)
    }
    requestAnimationFrame(frame)
    const flushObservers: Array<() => void> = []
    const observe = (type: string, collect: (entries: PerformanceEntry[]) => void) => {
      if (!window.PerformanceObserver?.supportedEntryTypes?.includes(type)) return
      const observer = new PerformanceObserver(entries => collect(entries.getEntries()))
      observer.observe({ type, buffered: true })
      flushObservers.push(() => collect(observer.takeRecords()))
    }
    observe('longtask', entries => {
      state.longTasks ??= []
      for (const { startTime, duration } of entries) state.longTasks.push({ atMs: offset + startTime, duration })
    })
    observe('long-animation-frame', entries => {
      for (const frame of entries as AnimationTiming[]) {
        const atMs = offset + frame.startTime
        if (atMs < (state.firstInputAt ?? Infinity) || frame.duration <= (state.longestAnimation?.duration ?? 0)) continue
        const script = frame.scripts.slice().sort((a, b) => b.duration - a.duration)[0]
        state.longestAnimation = {
          atMs, duration: frame.duration, blockingMs: frame.blockingDuration,
          slowestScript: script && {
            file: script.sourceURL.split(/[?#]/)[0].split('/').at(-1), functionName: script.sourceFunctionName,
            offset: script.sourceCharPosition, durationMs: script.duration, forcedLayoutMs: script.forcedStyleAndLayoutDuration,
          },
        }
      }
    })
    const snapshot = () => {
      for (const flush of flushObservers) flush()
      const resources = { ...state.resources }
      for (const entry of performance.getEntriesByType('resource') as PerformanceResourceTiming[]) {
        resources.count++
        resources.transferSize += entry.transferSize || 0
        resources.durationMs += entry.duration
      }
      return {
        ...state, resources,
        firstContentfulPaintMs: state.firstContentfulPaintMs ?? performance.getEntriesByName('first-contentful-paint')[0]?.startTime,
      }
    }
    host.__pandaQualityPerformance = snapshot
    window.addEventListener('pagehide', event => {
      if (!event.isTrusted) return
      state.events.push({ atMs: offset + performance.now(), type: event.type })
      storage?.setItem(key, JSON.stringify(snapshot()))
    })
  }
  await page.addInitScript(install, key)
  await page.evaluate(install, key)
}

export async function readPerformanceReport(page: Page) {
  return page.evaluate(() => {
    const state = (window as QualityWindow).__pandaQualityPerformance?.()
    if (!state) return undefined
    const memory = (performance as Performance & { memory?: { usedJSHeapSize: number; jsHeapSizeLimit: number } }).memory
    const p95 = (values: number[]) => {
      const sorted = [...values].sort((a, b) => a - b)
      return sorted[Math.ceil(sorted.length * .95) - 1] ?? 0
    }
    const frames = (values: number[]) => ({
      samples: values.length, p95Ms: p95(values), maxMs: values.length ? Math.max(...values) : 0,
      jankOver50Ms: values.filter(value => value > 50).length,
    })
    const describe = ({ atMs, duration }: Interval) => {
      // An input received during a long frame didn't initiate that frame.
      const input = state.events.filter(event => event.control && event.type !== 'visibilitychange' && event.atMs <= atMs).pop()
      return {
        atMs, durationMs: duration,
        lastInput: input && input.type + ' ' + input.control,
        sinceInputMs: input && atMs - input.atMs,
        nearbyEvents: state.events.filter(event => event.atMs >= atMs - 100 && event.atMs <= atMs + duration + 100),
      }
    }
    const tasks = (beforeInput: boolean) => {
      const firstInputAt = state.firstInputAt ?? Infinity
      const values = state.longTasks?.filter(task => (task.atMs + task.duration <= firstInputAt) === beforeInput)
      if (!values) return undefined
      const longest = values.length ? values.reduce((a, b) => a.duration >= b.duration ? a : b) : undefined
      return {
        count: values.length, totalMs: values.reduce((sum, task) => sum + task.duration, 0),
        maxMs: longest?.duration ?? 0, longest: longest && describe(longest),
      }
    }
    const { worstFrame, longestAnimation } = state
    return {
      capturedAt: new Date().toISOString(), durationMs: performance.timeOrigin + performance.now() - state.startedAt,
      firstContentfulPaintMs: state.firstContentfulPaintMs,
      beforeInput: { frames: frames(state.beforeInput), longTasks: tasks(true) },
      inputToFrame: { samples: state.inputs.length, p95Ms: p95(state.inputs) },
      frames: frames(state.frames), longTasks: tasks(false),
      events: state.events,
      worstFrame: worstFrame && describe(worstFrame),
      longestAnimation: longestAnimation && {
        ...describe(longestAnimation), blockingMs: longestAnimation.blockingMs, slowestScript: longestAnimation.slowestScript,
      },
      resources: state.resources,
      memory: memory && { usedJSHeapSize: memory.usedJSHeapSize, jsHeapSizeLimit: memory.jsHeapSizeLimit },
    }
  })
}

export type PerformanceReport = NonNullable<Awaited<ReturnType<typeof readPerformanceReport>>> & { issues: string[] }

export async function recordPerformance(page: Page, info: TestInfo) {
  if (info.status === 'skipped') return
  const enforce = process.env.PANDA_ENFORCE_PERF === '1' && info.status === 'passed'
  const report = await readPerformanceReport(page).catch(() => undefined)
  if (!report) {
    if (enforce) throw new Error('Performance probe unavailable')
    return
  }
  const { frames, inputToFrame, longTasks } = report
  const issues = []
  if (inputToFrame.p95Ms > 150) issues.push(`输入到下一帧 p95 ${inputToFrame.p95Ms.toFixed(1)}ms 超过 150ms`)
  if (frames.samples >= 30 && frames.p95Ms > 25) issues.push(`交互后帧间隔 p95 ${frames.p95Ms.toFixed(1)}ms 超过 25ms`)
  if (frames.maxMs > 80) issues.push(`交互后最长帧间隔 ${frames.maxMs.toFixed(1)}ms`)
  if (longTasks?.count) issues.push(`交互后 ${longTasks.count} 个长任务，累计 ${longTasks.totalMs.toFixed(1)}ms`)
  await info.attach('quality-performance', { body: JSON.stringify({ ...report, issues }), contentType: 'application/json' })
  if (enforce && issues.length) throw new Error(`Performance budget exceeded\n${issues.join('\n')}`)
}
