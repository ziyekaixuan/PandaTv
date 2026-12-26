import type { Page } from '../../contract/types'
import type { ActorMatch, PersonInfo } from '../../shared/api'
import { normalizedTitle } from '../../shared/playback-rules'
import { deadline } from '../../shared/request-deadline'
import { titleCharacters } from '../../shared/title-search'
import { PAGE_SIZE } from './channel'
import { DataError } from './errors'
import { list, normalize, portraitUrl, positive, requiredArray, row, text, type Normalized, type Row } from './normalize'
import { uniqueTitles, type SearchRows } from './search'

export type CatalogueCredit = { id: string; name: string }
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

/** Only public metadata may supply a result. A catalogue credit is a lookup hint, never a card. */
export async function filmographySearch(query: string, { values: primary, people, cards }: SearchRows, saved: Normalized[],
  read: ReadFilmography, findCredits?: FindCredits, searchMore?: (name: string, signal: AbortSignal) => Promise<SearchRows>): Promise<{ values: Normalized[]; actors?: ActorMatch[]; warning?: unknown }> {
  const wanted = key(query)
  if (wanted.length < 2) return { values: primary }
  const plain = key(normalizedTitle(query)) || wanted
  const exact = (entry: Normalized) => {
    const title = key(entry.item.title)
    return title === wanted || title === plain
  }
  const cached = saved.filter(entry => exact(entry) || entry.aliases?.some(alias => key(alias) === wanted) ||
    entry.item.originalTitle && key(entry.item.originalTitle) === wanted)
  const titles = uniqueTitles([...primary.filter(exact), ...cached, ...primary])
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
    if (titles.length || !findCredits || budget.signal.aborted) return { values: titles }
    const discovery = deadline(budget.signal, 2200)
    const credits = await findCredits(query, discovery.signal).catch(() => []).finally(discovery.dispose)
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
