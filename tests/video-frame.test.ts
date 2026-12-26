import { describe, expect, it } from 'vitest'
import { clampVideoZoom, coverZoomFor, MAX_VIDEO_ZOOM, MIN_VIDEO_ZOOM, resolvePinchScale, videoFrameStyle } from '../src/renderer/video-frame'

describe('video frame sizing & pinch zoom helpers', () => {
  it('clamps zoom within [1, 2] and guards invalid values', () => {
    expect(clampVideoZoom(0.5)).toBe(MIN_VIDEO_ZOOM)
    expect(clampVideoZoom(1.45)).toBe(1.45)
    expect(clampVideoZoom(3.5)).toBe(MAX_VIDEO_ZOOM)
    expect(clampVideoZoom(Number.NaN)).toBe(MIN_VIDEO_ZOOM)
  })

  it('computes cover zoom for both wide phones and tall tablets', () => {
    // 20:9 phone playing 16:9 video -> needs ~1.25x to fill width
    expect(coverZoomFor(2400, 1080, 1920, 1080)).toBeCloseTo(1.25, 2)
    // 4:3 iPad playing 16:9 video -> needs ~1.333x to fill height
    expect(coverZoomFor(1024, 768, 1920, 1080)).toBeCloseTo(1.333, 2)
    // 16:9 screen playing 16:9 video -> already fills
    expect(coverZoomFor(1920, 1080, 1280, 720)).toBeCloseTo(1, 2)
    // Unknown dimensions fall back to 1
    expect(coverZoomFor(0, 1080, 1920, 1080)).toBe(1)
  })

  it('snaps pinch scale near 1x to contain and near cover scale to cover', () => {
    const coverScale = 1.25
    expect(resolvePinchScale(1, 1.04, coverScale)).toEqual({ scale: 1, snapped: 'contain' })
    expect(resolvePinchScale(1, 1.22, coverScale)).toEqual({ scale: 1.25, snapped: 'cover' })
    expect(resolvePinchScale(1, 1.52, coverScale)).toEqual({ scale: 1.52, snapped: null })
    // When coverScale is ~1 (same aspect ratio), pinching out scales freely instead of snapping to cover
    expect(resolvePinchScale(1, 1.15, 1)).toEqual({ scale: 1.15, snapped: null })
  })

  it('produces matching inline styles only while fullscreen is active', () => {
    expect(videoFrameStyle('cover', 1, false)).toBeUndefined()
    expect(videoFrameStyle('contain', 1, true)).toBeUndefined()
    expect(videoFrameStyle('cover', 1, true)).toEqual({ objectFit: 'cover' })
    expect(videoFrameStyle('fill', 1, true)).toEqual({ objectFit: 'fill' })
    expect(videoFrameStyle('cover', 1.4, true)).toEqual({ objectFit: 'contain', transform: 'scale(1.4)' })
  })
})
