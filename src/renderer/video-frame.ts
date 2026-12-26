import type { CSSProperties } from 'react'

export type VideoFitMode = 'contain' | 'cover' | 'fill'

export const VIDEO_FIT_MODES: readonly VideoFitMode[] = ['contain', 'cover', 'fill']
export const MIN_VIDEO_ZOOM = 1
export const MAX_VIDEO_ZOOM = 2
const SNAP_CONTAIN_THRESHOLD = 1.06
const SNAP_COVER_TOLERANCE = 0.06
const COVER_SIGNIFICANT_ZOOM = 1.08

export type PinchTarget = {
  scale: number
  snapped: 'contain' | 'cover' | null
}

export function clampVideoZoom(scale: number): number {
  if (!Number.isFinite(scale)) return MIN_VIDEO_ZOOM
  return Math.min(MAX_VIDEO_ZOOM, Math.max(MIN_VIDEO_ZOOM, scale))
}

/**
 * Scale factor needed to enlarge a `contain` video until it fills the container
 * (equivalent to `object-fit: cover`). Returns 1 when dimensions are unknown or
 * already share the container aspect ratio.
 */
export function coverZoomFor(
  containerWidth: number,
  containerHeight: number,
  videoWidth: number,
  videoHeight: number,
): number {
  if (
    !Number.isFinite(containerWidth) || !Number.isFinite(containerHeight) ||
    !Number.isFinite(videoWidth) || !Number.isFinite(videoHeight) ||
    containerWidth <= 0 || containerHeight <= 0 || videoWidth <= 0 || videoHeight <= 0
  ) {
    return MIN_VIDEO_ZOOM
  }
  const containerAspect = containerWidth / containerHeight
  const videoAspect = videoWidth / videoHeight
  const ratio = containerAspect >= videoAspect
    ? containerAspect / videoAspect
    : videoAspect / containerAspect
  return Math.min(MAX_VIDEO_ZOOM, Math.max(MIN_VIDEO_ZOOM, ratio))
}

export function resolvePinchScale(
  baseScale: number,
  distanceRatio: number,
  coverScale: number,
): PinchTarget {
  const raw = clampVideoZoom(baseScale * distanceRatio)
  if (raw <= SNAP_CONTAIN_THRESHOLD) {
    return { scale: MIN_VIDEO_ZOOM, snapped: 'contain' }
  }
  if (coverScale >= COVER_SIGNIFICANT_ZOOM && Math.abs(raw - coverScale) <= SNAP_COVER_TOLERANCE) {
    return { scale: coverScale, snapped: 'cover' }
  }
  return { scale: Math.round(raw * 100) / 100, snapped: null }
}

export function videoFrameStyle(fitMode: VideoFitMode, zoom: number, active: boolean): CSSProperties | undefined {
  if (!active) return undefined
  const clamped = clampVideoZoom(zoom)
  if (clamped > MIN_VIDEO_ZOOM) {
    return {
      objectFit: 'contain',
      transform: `scale(${clamped})`,
    }
  }
  if (fitMode === 'contain') return undefined
  return { objectFit: fitMode }
}
