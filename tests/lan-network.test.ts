import { expect, it, vi } from 'vitest'
import { LanHistory } from '../src/main/lan-history'

const network = vi.hoisted(() => ({
  ips: ['192.168.1.2'],
  published: [] as string[],
  destroyed: [] as string[],
  scanned: [] as string[],
  queried: [] as string[],
}))
vi.mock('node:os', () => ({
  networkInterfaces: () => ({ wifi: network.ips.map(address => ({ address, internal: false })) }),
}))
vi.mock('node:timers/promises', () => ({ setTimeout: async () => {} }))
vi.mock('bonjour-service', () => ({
  default: class {
    constructor(private options: { interface: string }) {}
    publish() { network.published.push(this.options.interface) }
    unpublishAll(done: () => void) { done() }
    destroy() { network.destroyed.push(this.options.interface) }
    find() {
      network.scanned.push(this.options.interface)
      return { update: () => network.queried.push(this.options.interface), stop() {}, services: [] }
    }
  },
}))

it('refreshes announcements while idle and scans the current network immediately after switching', async () => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  const lan = new LanHistory(async () => '[]')
  try {
    await lan.start()
    network.ips = ['192.168.8.9']
    await lan.sync()
    expect(network.scanned).toEqual(['192.168.8.9'])
    expect(network.queried).toEqual(['192.168.8.9', '192.168.8.9'])
    expect(network.destroyed).toEqual(['192.168.1.2'])
    network.ips = []
    await vi.advanceTimersByTimeAsync(10_000)
    await expect(lan.sync()).rejects.toThrow('SYNC_OFFLINE')
    network.ips = ['10.0.0.3']
    await vi.advanceTimersByTimeAsync(20_000)
    expect(network.published).toEqual(['192.168.1.2', '192.168.8.9', '10.0.0.3'])
    const interrupted = lan.sync()
    await Promise.resolve()
    lan.stop()
    const resumed = lan.sync()
    await expect(interrupted).rejects.toThrow('SYNC_DISABLED')
    await expect(resumed).resolves.toEqual({ synced: 0, failed: 0 })
    lan.stop()
    network.ips = ['10.0.0.4']
    await vi.advanceTimersByTimeAsync(10_000)
    expect(network.destroyed).toEqual(network.published)
  } finally {
    lan.stop()
    vi.useRealTimers()
  }
})
