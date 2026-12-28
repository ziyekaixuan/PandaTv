import { useEffect, useRef, useState } from 'react'
import type { MediaItem } from '../contract/types'
import type { LibraryFailure, LibraryPage } from '../shared/api'
import { pageMemory } from './page-memory'

let nextRequest = 0

/** Read cached rows first, then enrich small groups; only requested pages issue network reads. */
export function usePagedLibrary(ids: string[], cacheKey: string, recovered: string[] = []) {
  const identity = ids.join(',') + '|' + recovered.join(',')
  const [snapshot, setSnapshot] = useState(() => pageMemory.get(cacheKey)?.library)
  const [loading, setLoading] = useState(Boolean(ids.length && !snapshot))
  const [error, setError] = useState<unknown>(null)
  const control = useRef<{ more: () => void; retry: (id?: string) => void }>({ more: () => {}, retry: () => {} })

  useEffect(() => {
    let active = true, busy = false
    const request = `library-${++nextRequest}`
    const records = new Map<string, MediaItem>(snapshot?.items.map(item => [item.id, item]))
    const failed = new Map<string, LibraryFailure>(snapshot?.failures.map(failure => [failure.id, failure]))
    for (const id of recovered) failed.delete(id)
    // Keep the first unrequested ID as an anchor, even when the last visible row is removed and restored.
    const remaining: string[] = []
    let beforeLoaded = 0
    for (const id of ids) {
      if (records.has(id) || failed.has(id)) beforeLoaded = remaining.length
      else remaining.push(id)
    }
    const resume = remaining.length < ids.length
    const boundary = snapshot?.nextId ? remaining.indexOf(snapshot.nextId) : remaining.length
    // Rewatching the anchor can move it ahead of cards that are already visible.
    const inserted = resume ? remaining.splice(0, Math.max(beforeLoaded, boundary)) : []
    let nextId: string | undefined = remaining[0]
    let requestedCount = 0
    let cursor: string | undefined
    const publish = () => {
      if (!active) return
      const items = ids.flatMap(id => records.get(id) ?? [])
      const failures = ids.flatMap(id => failed.get(id) ?? [])
      const next = { items, failures, nextId }
      pageMemory.saveLibrary(cacheKey, next)
      setSnapshot(next)
    }
    const merge = (page: LibraryPage) => {
      for (const item of page.items) { records.set(item.id, item); failed.delete(item.id) }
      for (const failure of page.failures) failed.set(failure.id, failure)
      publish()
    }
    const enrich = async (pending: string[]) => {
      for (let at = 0; active && at < pending.length; at += 6) {
        const group = pending.slice(at, at + 6)
        try { merge(await window.panda.data.libraryPage(group, undefined, request)) }
        catch (problem) {
          if (!active) return
          for (const id of group) failed.set(id, { id, code: String((problem as { code?: string }).code ?? 'UNAVAILABLE') })
          publish()
        }
      }
    }
    const run = async (retryIds?: string[]) => {
      if (!active || busy) return
      busy = true; setLoading(true); setError(null)
      try {
        if (retryIds) await enrich(retryIds)
        else {
          const cached = await window.panda.data.libraryPage(remaining, cursor, request, true)
          if (!active) return
          requestedCount += cached.items.length + cached.failures.length + cached.pending.length
          cursor = cached.next ?? undefined
          nextId = cursor ? remaining[requestedCount] : undefined
          merge(cached)
          await enrich(cached.pending)
        }
      } catch (problem) { if (active) setError(problem) }
      finally { busy = false; if (active) setLoading(false) }
    }
    control.current = { more: () => { void run() }, retry: id => { void run(id ? [id] : [...failed.keys()]) } }
    setError(null)
    if (!resume && remaining.length) {
      if (snapshot) publish()
      void run()
    } else {
      publish()
      if (inserted.length) void run(inserted)
      else setLoading(false)
    }
    return () => { active = false; void window.panda.data.cancelLibrary(request).catch(() => {}) }
  }, [identity, cacheKey])
  const items = snapshot?.items ?? []
  const failures = snapshot?.failures ?? []
  const hasMore = Boolean(snapshot?.nextId)
  return { items, failures, loading, loaded: Boolean(snapshot), error, hasMore, more: () => control.current.more(), retry: (id?: string) => control.current.retry(id) }
}
