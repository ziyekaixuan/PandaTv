import { useEffect, useRef, useState, type PointerEvent, type RefObject } from 'react'
import { SPEEDS } from '../contract/constants'
import { isPlayerRotated } from './player-coordinates'
import { clampVideoZoom, coverZoomFor, MIN_VIDEO_ZOOM, resolvePinchScale, type PinchTarget } from './video-frame'

const HOLD_MS = 400
const MOVE_THRESHOLD = 12
const DOUBLE_TAP_MS = 280
const HOLD_RATE = SPEEDS[SPEEDS.length - 1]
const MIN_PINCH_DISTANCE = 20
const PINCH_ACTIVATION_DELTA = 8

export function isDoubleTap(previous: { time: number; x: number; y: number }, x: number, y: number, now: number) {
  return now - previous.time < DOUBLE_TAP_MS && Math.hypot(previous.x - x, previous.y - y) < 44
}

type Contact = {
  pointer: number
  element: HTMLVideoElement
  bounds: DOMRect
  rotated: boolean
  startedPaused: boolean
  x: number
  y: number
  start: number
  time: number
  hold?: ReturnType<typeof setTimeout>
  restoreRate?: number
  restoreDefaultRate?: number
  target?: number
  adjust?: 'volume' | 'brightness'
  startValue?: number
}

type PinchState = {
  element: HTMLVideoElement
  pointerA: number
  pointerB: number
  initialDistance: number
  baseScale: number
  coverScale: number
  active: boolean
  latest: PinchTarget
}

export type SwipePreview = { position: number; delta: number }

type Options = {
  video: RefObject<HTMLVideoElement | null>
  enabled: boolean
  idle: boolean
  zoomEnabled?: boolean
  currentZoom?: () => number
  onReveal(): void
  onHide(): void
  onToggle(): void
  onPreview(preview: SwipePreview | undefined): void
  onSeek(position: number): void
  onPinchChange?(target: PinchTarget): void
  onPinchEnd?(target: PinchTarget): void
  /** Fullscreen only: left-half vertical swipe = brightness, right = volume. */
  vertical?: boolean
  volume?: number
  brightness?: number
  onVolume?(value: number): void
  onBrightness?(value: number): void
}

export function usePlayerGestures({
  video,
  enabled,
  idle,
  zoomEnabled = false,
  currentZoom,
  onReveal,
  onHide,
  onToggle,
  onPreview,
  onSeek,
  onPinchChange,
  onPinchEnd,
  vertical,
  volume,
  brightness,
  onVolume,
  onBrightness,
}: Options) {
  const contact = useRef<Contact>(undefined)
  const lastTap = useRef<{ time: number; x: number; y: number }>(undefined)
  const previewFrame = useRef(0)
  const pointers = useRef(new Map<number, { x: number; y: number }>())
  const pinch = useRef<PinchState>(undefined)
  const pinchSuppressUntil = useRef(0)
  const [boosting, setBoosting] = useState(false)
  const [preview, setPreview] = useState<{ adjust: 'volume' | 'brightness'; value: number }>()
  const [zooming, setZooming] = useState<PinchTarget>()

  const cancelPreview = () => {
    if (previewFrame.current) cancelAnimationFrame(previewFrame.current)
    previewFrame.current = 0
  }

  const cancelSingleContact = () => {
    lastTap.current = undefined
    cancelPreview()
    const current = contact.current
    if (!current) return
    contact.current = undefined
    clearTimeout(current.hold)
    if (current.restoreRate !== undefined) {
      current.element.defaultPlaybackRate = current.restoreDefaultRate ?? current.restoreRate
      current.element.playbackRate = current.restoreRate
      setBoosting(false)
    }
    if (current.target !== undefined) onPreview(undefined)
    if (current.adjust !== undefined) setPreview(undefined)
  }

  const endPinch = (commit: boolean) => {
    const current = pinch.current
    if (!current) return
    cancelPreview()
    pinch.current = undefined
    setZooming(undefined)
    if (current.active) {
      pinchSuppressUntil.current = Date.now() + 260
      if (commit) onPinchEnd?.(current.latest)
    }
  }

  const cancel = () => {
    cancelSingleContact()
    endPinch(false)
    pointers.current.clear()
  }

  useEffect(() => {
    const element = video.current
    if (!enabled || !element) return
    const interrupt = (event: globalThis.PointerEvent) => {
      if (event.target !== element) cancel()
    }
    const onPause = () => {
      // pause() updates the flag before the queued event. Keep a swipe begun in between.
      if (element.paused && !contact.current?.startedPaused) cancel()
    }
    const onResize = () => {
      // System bars can resize the WebView without ending a captured touch.
      if (contact.current?.restoreRate === undefined) cancel()
    }
    const onRateChange = () => {
      if (contact.current?.restoreRate !== undefined && !element.paused && !element.ended && element.playbackRate !== HOLD_RATE) {
        element.playbackRate = HOLD_RATE
      }
    }
    const suppressCallout = (event: TouchEvent) => {
      if ((contact.current || pinch.current || event.touches.length >= 2) && event.cancelable) event.preventDefault()
    }
    document.addEventListener('pointerdown', interrupt, true)
    document.addEventListener('visibilitychange', cancel)
    window.addEventListener('pagehide', cancel)
    window.addEventListener('blur', cancel)
    window.addEventListener('resize', onResize)
    element.addEventListener('touchstart', suppressCallout, { passive: false })
    element.addEventListener('ratechange', onRateChange)
    element.addEventListener('pause', onPause)
    element.addEventListener('emptied', cancel)
    return () => {
      cancel()
      document.removeEventListener('pointerdown', interrupt, true)
      document.removeEventListener('visibilitychange', cancel)
      window.removeEventListener('pagehide', cancel)
      window.removeEventListener('blur', cancel)
      window.removeEventListener('resize', onResize)
      element.removeEventListener('touchstart', suppressCallout)
      element.removeEventListener('ratechange', onRateChange)
      element.removeEventListener('pause', onPause)
      element.removeEventListener('emptied', cancel)
    }
  }, [enabled, video])

  const onPointerDown = (event: PointerEvent<HTMLVideoElement>) => {
    if (!enabled || (event.pointerType === 'mouse' && event.button !== 0)) return
    const element = event.currentTarget
    pointers.current.set(event.pointerId, { x: event.clientX, y: event.clientY })
    if (zoomEnabled && pointers.current.size === 2) {
      cancelSingleContact()
      const entries = Array.from(pointers.current.entries())
      const [[pointerA, pointA], [pointerB, pointB]] = entries
      const initialDistance = Math.hypot(pointA.x - pointB.x, pointA.y - pointB.y)
      if (initialDistance >= MIN_PINCH_DISTANCE) {
        const bounds = element.getBoundingClientRect()
        const rotated = isPlayerRotated(element)
        const containerWidth = rotated ? bounds.height : bounds.width
        const containerHeight = rotated ? bounds.width : bounds.height
        const coverScale = coverZoomFor(containerWidth, containerHeight, element.videoWidth, element.videoHeight)
        const baseScale = clampVideoZoom(currentZoom?.() ?? MIN_VIDEO_ZOOM)
        pinch.current = {
          element,
          pointerA,
          pointerB,
          initialDistance,
          baseScale,
          coverScale,
          active: false,
          latest: { scale: baseScale, snapped: null },
        }
        try { element.setPointerCapture(event.pointerId) } catch { /* ignore unsupported capture */ }
      }
      return
    }
    if (pointers.current.size > 2 || pinch.current) return
    if (!event.isPrimary) return
    const current: Contact = {
      element, pointer: event.pointerId, bounds: element.getBoundingClientRect(),
      rotated: isPlayerRotated(element), startedPaused: element.paused,
      x: event.clientX, y: event.clientY, start: element.currentTime, time: Date.now(),
    }
    contact.current = current
    element.setPointerCapture(event.pointerId)
    if (element.paused || element.playbackRate >= HOLD_RATE) return
    current.hold = setTimeout(() => {
      if (contact.current !== current || element.paused || element.ended || element.seeking || element.readyState < 2) return
      lastTap.current = undefined
      // Only override the live element. Saved speed and adaptive speed stay independent.
      current.restoreRate = element.playbackRate
      current.restoreDefaultRate = element.defaultPlaybackRate
      element.defaultPlaybackRate = HOLD_RATE
      element.playbackRate = HOLD_RATE
      setBoosting(true)
    }, HOLD_MS)
  }

  const onPointerMove = (event: PointerEvent<HTMLVideoElement>) => {
    if (pointers.current.has(event.pointerId)) {
      pointers.current.set(event.pointerId, { x: event.clientX, y: event.clientY })
    }
    const activePinch = pinch.current
    if (activePinch) {
      const pointA = pointers.current.get(activePinch.pointerA)
      const pointB = pointers.current.get(activePinch.pointerB)
      if (!pointA || !pointB) return
      const distance = Math.hypot(pointA.x - pointB.x, pointA.y - pointB.y)
      if (!activePinch.active && Math.abs(distance - activePinch.initialDistance) < PINCH_ACTIVATION_DELTA) return
      activePinch.active = true
      const next = resolvePinchScale(
        activePinch.baseScale,
        distance / activePinch.initialDistance,
        activePinch.coverScale,
      )
      activePinch.latest = next
      if (!previewFrame.current) previewFrame.current = requestAnimationFrame(() => {
        previewFrame.current = 0
        setZooming(activePinch.latest)
        onPinchChange?.(activePinch.latest)
      })
      return
    }
    const current = contact.current
    if (!current || current.pointer !== event.pointerId) return
    const { bounds, element } = current
    const { clientX: x, clientY: y } = event
    if (x < bounds.left || x > bounds.right || y < bounds.top || y > bounds.bottom) return cancel()
    if (current.restoreRate !== undefined) return
    const dx = current.rotated ? y - current.y : x - current.x
    const dy = current.rotated ? current.x - x : y - current.y
    if (current.adjust !== undefined) {
      const height = current.rotated ? bounds.width : bounds.height
      const value = Math.max(0, Math.min(1, (current.startValue ?? 0) - dy / height))
      if (current.adjust === 'volume') onVolume?.(value)
      else onBrightness?.(value)
      setPreview({ adjust: current.adjust, value })
      return
    }
    if (current.target === undefined) {
      if (Math.max(Math.abs(dx), Math.abs(dy)) < MOVE_THRESHOLD) return
      if (Math.abs(dx) < Math.abs(dy) * 1.4 || !Number.isFinite(element.duration) || element.duration <= 0) {
        // Vertical-dominant swipe: fullscreen brightness/volume adjust.
        // (Fullscreen video needs touch-action:none or the browser claims
        // the vertical pan and pointercancel kills this.)
        if (vertical && Math.abs(dy) > Math.abs(dx)) {
          clearTimeout(current.hold)
          lastTap.current = undefined
          const startAlong = current.rotated ? current.y : current.x
          const center = current.rotated
            ? bounds.top + bounds.height / 2
            : bounds.left + bounds.width / 2
          current.adjust = startAlong < center ? 'brightness' : 'volume'
          current.startValue = current.adjust === 'volume' ? (volume ?? 0) : (brightness ?? 0)
          return
        }
        return cancel()
      }
      clearTimeout(current.hold)
      lastTap.current = undefined
    }
    // A full swipe covers at most two minutes, and never more than the clip itself.
    const width = current.rotated ? bounds.height : bounds.width
    const offset = Math.round(dx / width * Math.min(120, element.duration))
    const position = Math.max(0, Math.min(current.start + offset, element.duration - 0.1))
    if (position === current.target) return
    current.target = position
    if (!previewFrame.current) previewFrame.current = requestAnimationFrame(() => {
      previewFrame.current = 0
      const target = current.target!
      onPreview({ position: target, delta: Math.round(target - current.start) })
    })
  }

  const onPointerUp = (event: PointerEvent<HTMLVideoElement>) => {
    pointers.current.delete(event.pointerId)
    if (pinch.current && (event.pointerId === pinch.current.pointerA || event.pointerId === pinch.current.pointerB)) {
      endPinch(true)
      return
    }
    const current = contact.current
    if (!current || current.pointer !== event.pointerId) return
    const previous = lastTap.current
    cancelSingleContact()
    if (Date.now() < pinchSuppressUntil.current) return
    if (!enabled || current.restoreRate !== undefined) return
    if (current.adjust !== undefined) return
    if (current.target !== undefined) {
      if (current.target !== current.start) onSeek(current.target)
      return
    }
    const now = Date.now()
    if (now - current.time >= HOLD_MS) return
    if (previous && isDoubleTap(previous, current.x, current.y, now)) {
      onToggle()
      return
    }
    // Give the first tap immediate feedback. A second tap toggles playback and wakes the controls.
    if (idle) onReveal()
    else onHide()
    lastTap.current = { time: now, x: current.x, y: current.y }
  }

  return {
    boosting, preview,
    zooming, holdRate: HOLD_RATE,
    handlers: {
      onPointerDown, onPointerMove, onPointerUp, onPointerCancel: cancel,
      onLostPointerCapture: () => { if (contact.current && !pinch.current) cancelSingleContact() },
    },
  }
}
