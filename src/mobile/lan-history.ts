import type { PandaBridge } from '../shared/api'
import { historyExchange, type SyncResult } from '../shared/lan-history'
import type { NativeHostConfig } from './native-bridge'

declare global {
  interface Window { __pandaHistory?: (id: string) => void }
}

// The native listener only moves frames. The WebView remains the sole writer of
// user-state, so a progress save and a remote merge use the same serialized queue.
export function mobileHistorySync(cfg: NativeHostConfig, user: PandaBridge['user'], cachedListing?: (id: string) => Promise<unknown>) {
  const exchange = historyExchange(user.get, user.dispatch, cachedListing)
  const call = async (action: string, fields: { id?: string; data?: string } = {}) => {
    const controller = new AbortController()
    const timeout = setTimeout(() => controller.abort(), action === 'sync' ? 45_000 : 8000)
    try {
      const response = await fetch(cfg.origin + '/__panda/history-sync', {
        method: 'POST', signal: controller.signal,
        headers: { 'Content-Type': 'application/json', 'X-Panda-Token': cfg.token },
        body: JSON.stringify({ action, ...fields }),
      })
      if (!response.ok) throw new Error('SYNC_FAILED')
      return await response.json()
    } finally { clearTimeout(timeout) }
  }

  window.__pandaHistory = async id => {
    if (!/^[a-f0-9-]{36}$/i.test(id)) return
    try {
      const { data } = await call('read', { id })
      const result = await exchange(data ?? undefined)
      await call('reply', { id, data: result })
    } catch { await call('reply', { id }).catch(() => {}) }
  }

  let active = false
  let restart = false
  let enabled = false
  let pending = Promise.resolve()
  function update() {
    const wanted = enabled && !document.hidden
    if (wanted === active && !(wanted && restart)) return pending
    restart = false
    active = wanted
    pending = pending.catch(() => {}).then(async () => {
      try { await call(wanted ? 'start' : 'stop') }
      catch (error) {
        if (wanted === active) active = !wanted
        throw error
      }
    })
    return pending
  }
  const refresh = () => { void update().catch(() => {}) }
  const change = (state: Awaited<ReturnType<typeof user.get>>) => {
    enabled = !!state.settings.lanHistory
    refresh()
  }
  user.subscribe(change)
  void user.get().then(change, () => {})
  document.addEventListener('visibilitychange', refresh)
  return async (): Promise<SyncResult> => {
    if (!enabled || document.hidden) throw new Error('SYNC_DISABLED')
    await update()
    if (!active || !enabled || document.hidden) throw new Error('SYNC_DISABLED')
    const session = pending
    try {
      const result: SyncResult = await call('sync')
      if (!Number.isInteger(result.synced) || !Number.isInteger(result.failed)) throw new Error('SYNC_FAILED')
      return result
    } catch (error) {
      // Registration can fail after start has returned. Keep stop armed even
      // when only the request failed and the native listener is still alive.
      if (session === pending) restart = true
      throw error
    }
  }
}
