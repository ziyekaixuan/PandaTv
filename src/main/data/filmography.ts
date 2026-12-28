import type { CatalogueIdentity, Page } from '../../contract/types'
import type { ActorMatch, PersonInfo } from '../../shared/api'
import { normalizedTitle, type CatalogueCredit } from '../../shared/playback-rules'
import { deadline } from '../../shared/request-deadline'
import { initialQuery, searchTopics, titleCharacters } from '../../shared/title-search'
import { parseSubject } from './catalog'
import { PAGE_SIZE } from './channel'
import { DataError } from './errors'
import { isCatalogueId, list, normalize, portraitUrl, positive, requiredArray, row, text, type Normalized, type Row } from './normalize'
import { uniqueTitles, type SearchRows } from './search'

export type FindCredits = (query: string, signal: AbortSignal) => Promise<CatalogueCredit[]>
export type ReadFilmography = <T>(url: string, signal: AbortSignal | undefined, validate: (raw: unknown) => T) => Promise<T>

const BASE = 'https://m.douban.com/rexxar/api/v2/'
const key = (value: string) => titleCharacters(value).join('').toLowerCase()

export function suggestedPeople(hints: unknown[], name: string): PersonInfo[] {
  const wanted = key(name)
  const found = new Map<string, PersonInfo>()
  for (const hint of hints) {
    const entry = row(hint)
    const title = text(entry.title)
    if (entry.type !== 'celebrity' || !title || title.length > 100 || !wanted) continue
    if (key(title) !== wanted && key(text(entry.sub_title) ?? '') !== wanted) continue
    const id = /^https:\/\/movie\.douban\.com\/celebrity\/(\d{1,16})\/?(?:[?#]|$)/.exec(text(entry.url) ?? '')?.[1]
    if (!id || (entry.id != null && String(entry.id) !== id)) continue
    found.set(id, { id, name: title })
    if (found.size === 2) break
  }
  return [...found.values()]
}

async function lookup(name: string, read: ReadFilmography, signal?: AbortSignal) {
  const hints = await read('https://movie.douban.com/j/subject_suggest?q=' + encodeURIComponent(name), signal, requiredArray)
  return suggestedPeople(hints, name)
}

// Mobile caches the validated response by URL. Both callers must use the same profile shape.
export function personProfile(value: unknown) {
  const source = row(value)
  const name = text(source.title)
  if (!name || name.length > 100) throw new DataError('INVALID_RESPONSE', 'Missing name in person response')
  const cover = row(source.cover)
  const photo = portraitUrl(row(cover.normal).url) ?? portraitUrl(row(cover.large).url)
  const id = String(source.id ?? '')
  const subject = source.subtype === 'person' && /^\d{1,16}$/.test(id) ? id : undefined
  return { name, photo, subject }
}

export function worksResponse(value: unknown) {
  requiredArray(value, 'works')
  return row(value)
}

function credits(rows: unknown[], actor?: PersonInfo): Normalized[] {
  return rows.flatMap(entry => {
    const { work, roles } = row(entry)
    const record = normalize(work)
    if (!record) return []
    if (!actor) return [record]
    const jobs = list(roles)
    const acting = jobs.length
      ? jobs.some(role => typeof role === 'string' && /^(演员|配音|出演|主演|客串)(?:[ (（]|$)/.test(role.trim()))
      : record.item.cast?.some(person => key(person.name) === key(actor.name))
    return acting ? [record] : []
  })
}

/** A person subject has its own ID and can include books and music alongside film credits. */
async function collection(profile: ReturnType<typeof personProfile>, read: ReadFilmography, signal?: AbortSignal) {
  if (!profile.subject) return []
  return read(BASE + 'elessar/subject/' + profile.subject + '/', signal, value => {
    const subject = row(value)
    if (subject.subtype !== 'person' || String(subject.id) !== profile.subject || text(subject.title) !== profile.name) {
      throw new DataError('INVALID_RESPONSE', 'Mismatched person subject')
    }
    const module = requiredArray(subject, 'modules').map(row).find(m => m.type === 'work_collections')
    if (!module) return []
    const films = requiredArray(module.payload, 'collections').map(row).find(c => c.title === '影视')
    if (!films) return []
    return requiredArray(films, 'works').flatMap(entry => {
      const source = row(row(entry).subject)
      if (source.subtype !== 'movie' && source.subtype !== 'tv') return []
      const extra = row(source.extra)
      const cover = row(source.cover)
      return [{ roles: row(entry).roles, work: {
        id: source.id, type: source.subtype, title: source.title, genres: source.genres,
        year: extra.year, card_subtitle: extra.short_info, rating: row(extra.rating_group).rating,
        pic: { large: row(cover.large).url, normal: row(cover.normal).url },
      } }]
    })
  })
}

function billedTitles(cards: unknown[], actor: PersonInfo, uniqueName: boolean): Normalized[] {
  return cards.flatMap(card => {
    const source = row(row(card).target ?? card)
    const cast = list(source.actors)
    if (cast.length) {
      const found = cast.map(row).some(p => p.id != null ? String(p.id) === actor.id : uniqueName && text(p.name) === actor.name)
      if (!found) return []
    } else {
      // Only a complete region / genres / directors / cast line identifies the cast column.
      const fields = text(source.card_subtitle)?.split('/').map(part => part.trim()) ?? []
      if (/^\d{4}$/.test(fields[0])) fields.shift()
      if (!uniqueName || fields.length !== 4 || fields.some(part => !part) || !fields[3].split(/\s+/).includes(actor.name)) return []
    }
    return normalize(card) ?? []
  })
}

// The collection is a preview. Supplement it with billing, but let explicit roles win on conflicts.
function mergeCredits(entries: unknown[], billed: Normalized[], actor?: PersonInfo) {
  const listed = new Set(entries.map(entry => 'db-' + row(row(entry).work).id))
  return uniqueTitles([...credits(entries, actor), ...billed.filter(record => !listed.has(record.item.id))])
}

export async function personWorkPage(id: string, cursor: string | undefined, listing: (start: number) => Promise<Row>,
  read: ReadFilmography, search: (name: string, signal: AbortSignal) => Promise<SearchRows>): Promise<Page<Normalized>> {
  const token = cursor ?? '0'
  const fallback = token.startsWith('f')
  const offset = fallback ? token.slice(1) : token
  const start = Number(offset)
  if (!/^\d{1,5}$/.test(offset) || start % PAGE_SIZE !== 0 || fallback && !start) {
    throw new DataError('INVALID_INPUT', 'Invalid works cursor')
  }
  const next = start + PAGE_SIZE
  if (!fallback) {
    const page = await listing(start)
    const works = requiredArray(page, 'works')
    if (start || works.length) return { items: credits(works), next: next < (positive(page.total) ?? 0) ? String(next) : null }
  }
  const profile = await read(BASE + 'celebrity/' + id, undefined, personProfile)
  const byName = async () => {
    const people = await lookup(profile.name, read)
    const actor = people.find(person => person.id === id)
    if (!actor) return []
    const bounds = deadline(undefined, 5000)
    let rows: SearchRows
    try { rows = await search(profile.name, bounds.signal) }
    finally { bounds.dispose() }
    return billedTitles(rows.cards ?? [], actor, people.length === 1)
  }
  const [films, billed] = await Promise.allSettled([collection(profile, read), byName()])
  const values = mergeCredits(films.status === 'fulfilled' ? films.value : [], billed.status === 'fulfilled' ? billed.value : [])
  if (!values.length && films.status === 'rejected') throw films.reason
  if (!values.length && billed.status === 'rejected') throw billed.reason
  // Keep the cursor on this list. The advertised collection total includes unavailable rows.
  return { items: values.slice(start, next), next: next < values.length ? 'f' + next : null }
}

// A refused HTTP request has a status. A rejected query or a filtered response never does.
export function missingMetadata(error: unknown): boolean {
  return error instanceof DataError && (error.status === 403 || error.status === 404)
}

// A temporary failure can leave an existing search hit in place. A rejected detail cannot.
type SeriesCheck = { record?: Normalized; rejectedId?: string }

async function checkSeries(id: string, credits: CatalogueCredit[], query: string, read: ReadFilmography | undefined, signal: AbortSignal): Promise<SeriesCheck> {
  if (signal.aborted) return {}
  const wanted = normalizedTitle(query)
  const listings = credits.flatMap(credit => credit.id === id && credit.series && normalizedTitle(credit.series.title) === wanted
    ? [credit.series] : [])
  // A detail can confirm any corroborated year. For missing details, prefer the
  // most independent hosts, then the earlier release. Keep source order within a year.
  const series = listings.sort((a, b) => (b.hostCount ?? 0) - (a.hostCount ?? 0) || a.year - b.year)[0]
  if (!series) return {}
  const local = isCatalogueId(id)
  const rawId = local ? id : id.slice(3)
  const listing = (): SeriesCheck => {
    const record = normalize({ id: rawId, type: 'tv', title: series.title, year: series.year,
      genres: series.genres, actors: series.cast.map(name => ({ name })) }, 'tv', local)
    if (record && !local) record.item.catalogueFallback = true
    return record ? { record } : { rejectedId: id }
  }
  // Recovery may already have received a 403/404 from the TV detail endpoint.
  if (local || !read) return listing()
  try {
    const { record } = await read(BASE + 'tv/' + rawId, signal, value => parseSubject(value, 'tv', rawId))
    return record.kind === 'tv' && (!record.item.year || listings.some(entry => entry.year === record.item.year)) &&
      normalizedTitle(record.item.title) === wanted ? { record } : { rejectedId: id }
  } catch (error) {
    if (signal.aborted) return {}
    if (missingMetadata(error)) return listing()
    return error instanceof DataError && error.code === 'NOT_FOUND' ? { rejectedId: id } : {}
  }
}

/** A peer's title is only a query. Never synthesize a db- card from a sync packet. */
export async function recoverSeries(id: string, hint: CatalogueIdentity | undefined, find: FindCredits | undefined,
  read: ReadFilmography | undefined, signal?: AbortSignal) {
  if (!hint?.catalogueFallback || !find || signal?.aborted) return
  const budget = deadline(signal, 5000)
  try {
    const credits = await find(hint.title, budget.signal)
    const { record } = await checkSeries(id, credits, hint.title, read, budget.signal)
    if (!record || budget.signal.aborted) return
    if (hint.hideFromRecommendations && record.item.type !== 'anime') {
      return { ...record, item: { ...record.item, hideFromRecommendations: true } }
    }
    return record
  } finally { budget.dispose() }
}

export async function filmographySearch(query: string, { values: primary, people, cards, warning }: SearchRows, saved: Normalized[],
  read: ReadFilmography, findCredits?: FindCredits, searchMore?: (name: string, signal: AbortSignal) => Promise<SearchRows>,
  preview?: (titles: Normalized[]) => Promise<void> | void): Promise<{ values: Normalized[]; actors?: ActorMatch[]; warning?: unknown; rejected?: Normalized[] }> {
  const wanted = key(query)
  if (wanted.length < 2) return { values: primary }
  const plain = key(normalizedTitle(query)) || wanted
  const exact = (entry: Normalized) => {
    const title = key(entry.item.title)
    return title === wanted || title === plain
  }
  // Keep the raw IDs, including cards rejected by the content filter, out of secondary results.
  const seen = new Set((cards ?? []).map(card => 'db-' + row(row(card).target ?? card).id))
  // A local key cannot be compared to a rejected card by ID. Match its title
  // instead, including on subsequent searches that would reuse a saved listing.
  const allowLocal = !primary.some(entry => exact(entry) && entry.kind === 'tv') && !(cards ?? []).some(card => {
    const title = text(row(row(card).target ?? card).title)
    return title && normalizedTitle(title) === normalizedTitle(query) && !normalize(card)
  })
  const cached = saved.filter(entry => !seen.has(entry.item.id) && (allowLocal || !isCatalogueId(entry.item.id)) && (exact(entry) ||
    entry.aliases?.some(alias => key(alias) === wanted) || entry.item.originalTitle && key(entry.item.originalTitle) === wanted))
  const titles = uniqueTitles([...primary.filter(exact), ...cached, ...primary])
  const matching = titles.filter(exact)
  const currentYear = new Date().getFullYear()
  const recheck = new Set(matching.filter(entry => entry.kind === 'tv' && (entry.item.year ?? 0) > currentYear &&
    cached.includes(entry) && !isCatalogueId(entry.item.id)).map(entry => entry.item.id))
  // Let the user open a known film while the independent catalogues check
  // for a namesake series. Only accepted, already filtered rows are visible.
  if (findCredits && !people?.length && matching.some(row => row.kind === 'movie')) {
    await preview?.(titles.filter(entry => !recheck.has(entry.item.id)))
  }
  const budget = deadline(undefined, 5000)
  const works = async (actor: PersonInfo, uniqueName?: boolean) => {
    const url = BASE + 'celebrity/' + actor.id + '/works?start=0&count=' + PAGE_SIZE
    const page = await read(url, budget.signal, worksResponse)
    const entries = list(page.works).slice(0, PAGE_SIZE)
    if (entries.length) return { actor, rows: uniqueTitles(credits(entries, actor)) }
    const expanded = uniqueName && searchMore ? await searchMore(actor.name, budget.signal).catch(() => undefined) : undefined
    if (budget.signal.aborted) return { actor, rows: [], warning: new DataError('TIMEOUT', 'Actor filmography search timed out') }
    const billed = budget.signal.aborted ? [] : uniqueName === undefined ? [] : billedTitles(expanded?.cards ?? cards ?? [], actor, uniqueName)
    try {
      const profile = await read(BASE + 'celebrity/' + actor.id, budget.signal, personProfile)
      if (profile.name !== actor.name) throw new DataError('INVALID_RESPONSE', 'Mismatched celebrity name')
      const films = await collection(profile, read, budget.signal)
      return { actor, rows: mergeCredits(films, billed, actor) }
    } catch (warning) {
      return { actor, rows: uniqueTitles(billed), warning }
    }
  }
  try {
    // A slow secondary index must not hold up an otherwise complete title search.
    const hints = deadline(budget.signal, titles.length ? 1200 : 1800)
    const matches = people ?? await lookup(query, read, hints.signal).catch(() => [])
    hints.dispose()
    if (matches.length) {
      const replies = await Promise.allSettled(matches.map(actor => works(actor, matches.length === 1)))
      const groups = replies.flatMap(reply => reply.status === 'fulfilled' ? [reply.value] : [])
      const warning = replies.find(reply => reply.status === 'rejected')?.reason ?? groups.find(group => group.warning)?.warning
      const actors = groups.map(({ actor, rows }) => ({ ...actor, workIds: rows.map(value => value.item.id) }))
      return { actors, values: uniqueTitles([...groups.flatMap(group => group.rows), ...titles]), warning }
    }
    // Several unrelated series can share a short title. One unambiguous series is enough.
    const complete = matching.length === 1 && matching[0].kind === 'tv' && !recheck.size
    if (complete || !findCredits || budget.signal.aborted || searchTopics.has(query) || (titles.length && initialQuery(query)) ||
        (warning && !missingMetadata(warning))) {
      return { values: titles }
    }
    // Keep catalogue lookups inside the existing five-second budget.
    const discovery = deadline(budget.signal, 3400)
    for (const entry of titles) if (!recheck.has(entry.item.id)) seen.add(entry.item.id)
    const found = await findCredits(query, discovery.signal).catch(() => []).finally(discovery.dispose)
    // Previously saved hits still need to outrank unrelated series with the same name.
    const confirmed = matching.filter(entry => entry.kind === 'tv' && !recheck.has(entry.item.id) && found.some(credit =>
      credit.series && credit.id === entry.item.id && (!entry.item.year || entry.item.year === credit.series.year)))
    if (confirmed.length) return { values: uniqueTitles([...confirmed, ...titles]) }
    const credits = found.filter(credit => !seen.has(credit.id) && (allowLocal || !isCatalogueId(credit.id)))
    const ids = [...new Set(credits.filter(credit => credit.series).map(credit => credit.id))].slice(0, 2)
    if (ids.length) {
      const checks = await Promise.all(ids.map(id => checkSeries(id, credits, query, read, budget.signal)))
      const verified = checks.flatMap(check => check.record ?? [])
      const rejectedIds = new Set(checks.flatMap(check => check.rejectedId ?? []))
      const rejected = cached.filter(entry => rejectedIds.has(entry.item.id))
      return { values: uniqueTitles([...verified, ...titles.filter(entry => !rejectedIds.has(entry.item.id))]), rejected }
    }
    if (titles.length || warning) return { values: titles }
    const names = [...new Set(credits.map(credit => credit.name))].slice(0, 2)
    const verified = await Promise.all(names.map(async name => {
      const persons = await lookup(name, read, budget.signal).catch(() => [])
      for (const person of persons) {
        const rows = await works(person).then(group => group.rows).catch(() => [])
        const verified = rows.filter(entry => exact(entry) && credits.some(credit => credit.name === name && credit.id === entry.item.id))
        if (verified.length) return verified
      }
      return []
    }))
    return { values: uniqueTitles(verified.flat()) }
  } finally { budget.dispose() }
}
