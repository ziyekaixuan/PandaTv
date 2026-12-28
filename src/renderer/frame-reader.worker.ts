// Only the 9 x 8 luminance grid is needed on the UI thread. Keep the full
// resolution decoder surface here until the downscale and readback finish.
const context = new OffscreenCanvas(9, 8).getContext('2d', { willReadFrequently: true })
if (context) context.imageSmoothingQuality = 'high'

self.onmessage = ({ data: frame }: MessageEvent<VideoFrame>) => {
  try {
    context?.drawImage(frame, 0, 0, 9, 8)
    self.postMessage(context?.getImageData(0, 0, 9, 8).data)
  } catch {
    self.postMessage(undefined)
  } finally {
    frame.close()
  }
}

export {}
