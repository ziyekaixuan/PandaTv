import { createCipheriv, createDecipheriv, createECDH, hkdfSync, randomBytes } from 'node:crypto'
import { createConnection, createServer, isIPv4, type Server, type Socket } from 'node:net'
import { networkInterfaces } from 'node:os'
import { setTimeout as delay } from 'node:timers/promises'
import Bonjour from 'bonjour-service'
import { HISTORY_MAX_BYTES as limit, type HistoryExchange, type SyncResult } from '../shared/lan-history'

const type = 'panda-watch'
const magic = Buffer.from('PWH1')

function privateAddress(ip: string) {
  return isIPv4(ip) && /^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(ip)
}

export function onLink(ip: string) {
  if (!privateAddress(ip)) return false
  const octets = ip.split('.').map(Number)
  return Object.values(networkInterfaces()).some(addrs => addrs?.some(local => {
    if (local.internal || !privateAddress(local.address)) return false
    const parts = local.address.split('.').map(Number)
    return local.netmask.split('.').every((mask, i) => !((parts[i] ^ octets[i]) & Number(mask)))
  }))
}

// Both endpoints use one ephemeral key pair per connection. Encryption protects against
// passive observers. Every nearby client on the trusted LAN is allowed to participate.
export async function exchangeHistory(socket: Socket, client: boolean, exchange: HistoryExchange) {
  const timeout = setTimeout(() => socket.destroy(), 12_000)
  const stream = socket[Symbol.asyncIterator]()
  let pending: Buffer = Buffer.alloc(0)
  async function read(size: number) {
    const result = Buffer.allocUnsafe(size)
    for (let offset = 0; offset < size;) {
      if (!pending.length) {
        const next = await stream.next()
        if (next.done) throw new Error('SYNC_CLOSED')
        pending = next.value as Buffer
      }
      const copied = pending.copy(result, offset, 0, size - offset)
      offset += copied
      pending = pending.subarray(copied)
    }
    return result
  }
  try {
    const pair = createECDH('prime256v1')
    const mine = pair.generateKeys()
    const hello = Buffer.concat([magic, mine])
    if (client) socket.write(hello)
    if (!(await read(4)).equals(magic)) throw new Error('SYNC_VERSION')
    const peer = await read(65)
    if (peer[0] !== 4 || peer.equals(mine)) throw new Error('SYNC_KEY')
    const transcript = Buffer.concat(client ? [mine, peer] : [peer, mine])
    const key = Buffer.from(hkdfSync('sha256', pair.computeSecret(peer), magic, transcript, 32))
    if (!client) socket.write(hello)
    const send = (json: string) => {
      const iv = randomBytes(12)
      const cipher = createCipheriv('aes-256-gcm', key, iv)
      cipher.setAAD(Buffer.from([client ? 1 : 2]))
      const body = Buffer.concat([iv, cipher.update(json, 'utf8'), cipher.final(), cipher.getAuthTag()])
      if (body.length > limit + 28) throw new Error('SYNC_SIZE')
      const size = Buffer.alloc(4)
      size.writeUInt32BE(body.length)
      socket.write(Buffer.concat([size, body]))
    }
    if (client) send(await exchange())
    const length = (await read(4)).readUInt32BE()
    if (length < 30 || length > limit + 28) throw new Error('SYNC_SIZE')
    const body = await read(length)
    const decipher = createDecipheriv('aes-256-gcm', key, body.subarray(0, 12))
    decipher.setAAD(Buffer.from([client ? 2 : 1]))
    decipher.setAuthTag(body.subarray(-16))
    const raw = Buffer.concat([decipher.update(body.subarray(12, -16)), decipher.final()])
    const result = await exchange(raw.toString('utf8'))
    if (!client) send(result)
    socket.end()
  } catch (error) {
    socket.destroy()
    throw error
  } finally { clearTimeout(timeout) }
}

export class LanHistory {
  private readonly name = 'Panda-' + randomBytes(8).toString('hex')
  private readonly sockets = new Set<Socket>()
  private server?: Server
  private mdns?: Bonjour[]
  private addresses?: string
  private refreshTimer?: NodeJS.Timeout
  private starting?: Promise<void>
  private syncing?: Promise<SyncResult>
  constructor(private readonly exchange: HistoryExchange) {}

  private async connect(socket: Socket, client: boolean) {
    this.sockets.add(socket)
    socket.on('error', () => socket.destroy())
    socket.once('close', () => this.sockets.delete(socket))
    await exchangeHistory(socket, client, async raw => {
      if (!this.sockets.has(socket)) throw new Error('SYNC_DISABLED')
      return this.exchange(raw)
    })
  }

  private refreshInterfaces() {
    const address = this.server?.address()
    if (!address || typeof address === 'string') throw new Error('SYNC_DISABLED')
    // A VPN or virtual adapter may own the default multicast route. The TCP
    // listener accepts all interfaces, but multicast memberships are per IP.
    const ips = [...new Set(Object.values(networkInterfaces()).flatMap(entries => entries ?? [])
      .filter(entry => !entry.internal && privateAddress(entry.address)).map(entry => entry.address))].sort()
    const key = ips.join(',')
    if (key === this.addresses) return
    const clients: Bonjour[] = []
    try {
      for (const ip of ips) {
        const options = { interface: ip, bind: '0.0.0.0', disableIPv6: true }
        const mdns = new Bonjour(options, () => {})
        clients.push(mdns)
        mdns.publish({ name: this.name, host: this.name + '.local', type, port: address.port, disableIPv6: true, probe: false })
      }
    } catch (error) {
      for (const client of clients) client.unpublishAll(() => client.destroy())
      throw error
    }
    for (const client of this.mdns ?? []) client.unpublishAll(() => client.destroy())
    this.mdns = clients
    this.addresses = key
  }

  start(): Promise<void> {
    if (this.starting) return this.starting
    const server = this.server = createServer(socket => {
      if (this.server !== server || this.sockets.size >= 8 || !onLink(socket.remoteAddress ?? '')) return socket.destroy()
      void this.connect(socket, false).catch(() => socket.destroy())
    })
    this.starting = new Promise<void>((resolve, reject) => {
      server.on('error', reject)
      server.listen(0, '0.0.0.0', () => {
        try {
          if (this.server !== server) return reject(new Error('SYNC_DISABLED'))
          this.refreshInterfaces()
          this.refreshTimer = setInterval(() => {
            if (this.syncing) return
            try { this.refreshInterfaces() } catch { /* Retry transient adapter errors on the next tick. */ }
          }, 5000).unref()
          resolve()
        } catch (error) { reject(error) }
      })
    }).catch(error => {
      if (this.server === server) this.stop()
      throw error
    })
    return this.starting
  }

  stop() {
    clearInterval(this.refreshTimer)
    this.addresses = undefined
    this.starting = undefined
    this.syncing = undefined
    this.server?.close()
    this.server = undefined
    for (const socket of this.sockets) socket.destroy()
    this.sockets.clear()
    const mdns = this.mdns
    this.mdns = undefined
    for (const client of mdns ?? []) client.unpublishAll(() => client.destroy())
  }

  sync(): Promise<SyncResult> {
    if (this.syncing) return this.syncing
    const task = this.discover().finally(() => {
      if (this.syncing === task) this.syncing = undefined
    })
    this.syncing = task
    return task
  }

  private async discover(): Promise<SyncResult> {
    await this.start()
    this.refreshInterfaces()
    const mdns = this.mdns!
    if (!mdns.length) throw new Error('SYNC_OFFLINE')
    const browsers = mdns.map(client => client.find({ type }))
    try {
      // Android can miss the first multicast query while re-registering.
      // Re-query in the same discovery window without extending the wait.
      for (const ms of [1100, 1200]) {
        await delay(ms)
        if (mdns !== this.mdns) throw new Error('SYNC_DISABLED')
        for (const browser of browsers) browser.update()
      }
      await delay(900)
    } finally { for (const browser of browsers) browser.stop() }
    const peers = new Map<string, { host: string; port: number }>()
    for (const service of browsers.flatMap(browser => browser.services)) {
      if (peers.size >= 12 || !/^Panda-[a-f0-9]{16}$/.test(service.name) || service.name === this.name) continue
      const host = service.addresses?.find(onLink)
      if (host && service.port >= 1024 && service.port <= 65535) peers.set(service.name, { host, port: service.port })
    }
    // A second pass distributes all peers' updates, including those seen after the first reply.
    const run = async (targets: string[]) => {
      if (mdns !== this.mdns) throw new Error('SYNC_DISABLED')
      const results = await Promise.allSettled(targets.map(name => this.connect(createConnection(peers.get(name)!), true)))
      return targets.filter((_, index) => results[index].status === 'fulfilled')
    }
    let ok = await run([...peers.keys()])
    if (ok.length > 1) ok = await run(ok)
    return { synced: ok.length, failed: peers.size - ok.length }
  }
}
