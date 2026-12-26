import type { MediaItem } from '../../contract/types'
import { t } from '../../contract/copy'
import { extra } from '../../copy.extra'
import type { PersonInfo, SearchResults } from '../../shared/api'
import { DataError } from './errors'
import { normalize, positive, requiredArray, type Normalized, type Row } from './normalize'

// Keep the original billing only for this query. The card's short cast is not a full detail cast.
export type SearchRows = { values: Normalized[]; cards?: unknown[]; warning?: unknown; people?: PersonInfo[] }

/** Only the primary page can trigger a fallback. Keep usable pages in relevance order. */
export async function searchPages(first: Row, count: number, readMore?: (start: number) => Promise<Row>, maxPages = 4): Promise<SearchRows> {
  const pages = [first]
  const total = positive(first.total) ?? 0
  let warning: unknown
  if (readMore && total > count) {
    const offsets = Array.from({ length: Math.max(0, maxPages - 1) }, (_, index) => (index + 1) * count)
      .filter(start => start < total)
    const replies = await Promise.allSettled(offsets.map(start => readMore(start)))
    for (const reply of replies) {
      if (reply.status === 'fulfilled') pages.push(reply.value)
      else warning ??= reply.reason
    }
  }
  const cards = pages.flatMap(page => requiredArray(page, 'items'))
  return { values: cards.flatMap(value => normalize(value) ?? []), cards, warning }
}

export function uniqueTitles(values: Normalized[]): Normalized[] {
  const seen = new Set<string>()
  return values.filter(({ item }) => {
    if (seen.has(item.id)) return false
    seen.add(item.id)
    return true
  })
}

export function searchResponse(items: MediaItem[], problem?: unknown): SearchResults {
  if (problem === undefined) return { items }
  const code = problem instanceof DataError ? problem.code : 'UPSTREAM'
  const message = code === 'NETWORK' ? t.state.offline : code === 'RATE_LIMITED' ? extra.rateLimited
    : code === 'TIMEOUT' ? extra.timeout : extra.unavailable
  if (!items.length) throw new DataError(code, message, true)
  return { items, warning: { code, message } }
}
