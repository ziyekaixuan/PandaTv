import type { MediaType } from '../../contract/types'
import type { DanmuCandidate, DanmuEpisodeLink } from './types'

/**
 * Core title normalization, season/episode parsing, and candidate ranking
 * adapted from huangxd-/danmu_api (utils/common-util.js).
 */

const DIGITS: Record<string, number> = {
  零: 0, 一: 1, 二: 2, 两: 2, 三: 3, 四: 4, 五: 5, 六: 6, 七: 7, 八: 8, 九: 9,
  壹: 1, 貳: 2, 參: 3, 肆: 4, 伍: 5, 陸: 6, 柒: 7, 捌: 8, 玖: 9,
}
const UNITS: Record<string, number> = { 十: 10, 百: 100, 千: 1000, 拾: 10, 佰: 100, 仟: 1000 }

export function convertChineseNumber(raw: string): number {
  if (/^\d+$/.test(raw)) return Number(raw)
  let result = 0
  let current = 0
  let lastUnit = 1
  for (const char of raw) {
    if (DIGITS[char] !== undefined) {
      current = DIGITS[char]!
    } else if (UNITS[char] !== undefined) {
      const unit = UNITS[char]!
      if (current === 0) current = 1
      if (unit >= lastUnit) result = current * unit
      else result += current * unit
      lastUnit = unit
      current = 0
    }
  }
  if (current > 0) result += current
  return result
}

export function sanitizeSearchKeyword(str: string): string {
  return String(str || '').replace(/[\u200B-\u200F\uFEFF]/g, '').trim()
}

export function stripNonTitleChars(str: string): string {
  if (!str) return ''
  return str
    .normalize('NFKC')
    .replace(/[^\u4e00-\u9fa5\u3400-\u4DBF\u3040-\u30ff\uAC00-\uD7AFa-zA-Z0-9]/g, '')
    .toLowerCase()
}

export function getExplicitSeasonNumber(text: string): number | null {
  if (!text) return null
  const match = text.match(/(?:第\s*([0-9一二两三四五六七八九十百千万]+)\s*[季期部])|(?:S(?:eason)?\s*(\d+))|(?:Part\s*(\d+))/i)
  if (!match) return null
  const token = match[1] || match[2] || match[3]
  if (!token) return null
  const num = convertChineseNumber(token)
  return num > 0 ? num : null
}

export function stripSeasonSuffix(text: string): string {
  return text.replace(/(?:season|s|第)\s*[0-9一二两三四五六七八九十]+\s*(?:季|期|部(?!分))?/gi, '').trim()
}

export function extractEpisodeNumberFromTitle(title: string): number | null {
  if (!title) return null
  const clean = title.trim()
  if (/^\d{1,4}$/.test(clean)) return parseInt(clean, 10)
  const cn = clean.match(/第\s*0*(\d{1,4})\s*[集话回期]/)
  if (cn) return parseInt(cn[1]!, 10)
  const en = clean.match(/(?:^|\b)(?:EP|E)\s*0*(\d{1,4})(?:\b|$)/i)
  if (en) return parseInt(en[1]!, 10)
  const trailing = clean.match(/_0*(\d{1,4})$/)
  if (trailing) return parseInt(trailing[1]!, 10)
  return null
}

/**
 * Matches a platform result title against a query title using containment + ordered character similarity
 * and season guard, adapted from huangxd-/danmu_api utils/common-util.js titleMatches.
 */
export function titleMatches(title: string, query: string, parsedSeason: number | null = null, threshold = 0.8): boolean {
  if (!title || !query) return false
  const t = stripNonTitleChars(title)
  const q = stripNonTitleChars(query)
  if (!t || !q) return false

  const querySeason = parsedSeason !== null ? parsedSeason : getExplicitSeasonNumber(query)
  if (querySeason !== null) {
    const titleSeason = getExplicitSeasonNumber(title)
    if (querySeason > 1 && titleSeason !== null && titleSeason !== querySeason) return false
    if (querySeason === 1 && titleSeason !== null && titleSeason !== 1) return false
  }

  const qList = [q]
  if (querySeason !== null && parsedSeason === null) {
    const stripped = stripNonTitleChars(stripSeasonSuffix(query))
    if (stripped && stripped !== q) qList.push(stripped)
  }

  if (qList.some(kw => t.includes(kw) || kw.includes(t))) return true

  return qList.some(kw => {
    if (Math.abs(t.length - kw.length) > Math.max(t.length, kw.length) * 0.7 || /^[a-z0-9]+$/.test(kw)) {
      return false
    }
    let matched = 0
    let idx = 0
    for (const ch of kw) {
      const found = t.indexOf(ch, idx)
      if (found !== -1) {
        matched++
        idx = found + 1
      }
    }
    return matched / kw.length >= threshold
  })
}

export function mapMediaTypeToChinese(type?: MediaType): string | undefined {
  switch (type) {
    case 'movie': return '电影'
    case 'tv': return '电视剧'
    case 'anime': return '动漫'
    case 'variety': return '综艺'
    case 'doc': return '纪录片'
    default: return undefined
  }
}

export function scoreCandidate(
  candidate: DanmuCandidate,
  queryTitle: string,
  aliases: string[],
  year?: number,
  type?: MediaType,
  preferredPlatform?: string,
): number {
  const normCand = stripNonTitleChars(candidate.title)
  const normQuery = stripNonTitleChars(queryTitle)
  let score = 0

  if (normCand === normQuery) score += 100
  else if (normCand.startsWith(normQuery) || normQuery.startsWith(normCand)) score += 75
  else if (titleMatches(candidate.title, queryTitle)) score += 55
  else if (aliases.some(a => titleMatches(candidate.title, a))) score += 45
  else if (candidate.aliases?.some(a => titleMatches(a, queryTitle))) score += 45
  else return -1

  const querySeason = getExplicitSeasonNumber(queryTitle)
  const candSeason = getExplicitSeasonNumber(candidate.title)
  if (querySeason !== null) {
    if (candSeason === querySeason) score += 25
    else if (querySeason === 1 && candSeason === null) score += 15
    else if (candSeason !== null && candSeason !== querySeason) {
      if (type === 'variety') return -1
      score -= 60
    }
  } else if (candSeason !== null && candSeason > 1) {
    score -= 20
  }

  if (year && candidate.year) {
    const diff = Math.abs(year - candidate.year)
    if (diff === 0) score += 30
    else if (diff === 1) score += 10
    else score -= Math.min(40, diff * 10)
  }

  const wantedType = mapMediaTypeToChinese(type)
  if (wantedType && candidate.type) {
    if (candidate.type.includes(wantedType)) score += 20
    else if (type === 'movie' && !candidate.type.includes('电影')) score -= 35
    else if (type !== 'movie' && candidate.type.includes('电影')) score -= 35
  }

  if (preferredPlatform && candidate.platform === preferredPlatform) score += 12
  return score
}

// A short label can carry the air date while only the long title identifies the part.
export function varietyEpisodeTitle(...fields: unknown[]): string {
  const titles = fields.map(value => String(value ?? '').trim()).filter(Boolean)
  return [...new Set(titles)].join(' ')
}

// A provider's sequence number often counts previews and both halves separately.
// Read the issue label before considering that number or the playlist position.
function issueLabel(title: string) {
  const text = sanitizeSearchKeyword(title).normalize('NFKC')
    .replace(/(20\d{2})[-./年](\d{1,2})[-./月](\d{1,2})日?/, (_, year, month, day) =>
      year + month.padStart(2, '0') + day.padStart(2, '0'))
  const date = /(?:^|\D)(20\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01]))(?!\d)/.exec(text)?.[1]
  const issue = /(?:^|\D)(\d{1,4}|[零一二两三四五六七八九十百]+)\s*期/.exec(text)?.[1]
  const edition = /先导|加更|预告|花絮|纯享|番外|特辑|特别篇|彩蛋|抢先|衍生|幕后|未播|加长|会员专享|精编|速看/.exec(text)?.[0]
  // Require a boundary after a bare part so “第2期：下乡体验” stays a whole episode.
  const part = /[(【\[]\s*([上中下])(?:半[场集部]|篇|集|部)?\s*[)】\]]/.exec(text)?.[1]
    ?? /(?:^|期|集|先导片?|加更版?|20\d{6})[\s·:_.-]*([上中下])(?=$|[\s:·,。!_.(【\[-]|半[场集部]|篇|集|部|加更)/.exec(text)?.[1]
  return { date, number: issue ? convertChineseNumber(issue) : undefined, part, edition, title: stripNonTitleChars(text) }
}

function matchIssue(links: DanmuEpisodeLink[], episode: number, wanted: ReturnType<typeof issueLabel>): DanmuEpisodeLink | undefined {
  const counter = /^(?:第|ep?)?(\d{1,4})集?$/.exec(wanted.title)
  const number = !wanted.title ? episode : counter ? Number(counter[1]) : wanted.number
  const candidates = links.map(link => ({ link, label: issueLabel(link.title) }))
  // Generic episode counters are useful only if the source has no actual issue numbers.
  const wholeIssue = number !== undefined && !wanted.date && !wanted.part && !wanted.edition
  if (wholeIssue && !candidates.some(({ label }) => label.number !== undefined)) {
    const main = candidates.filter(({ label }) => !label.edition && !label.part)
    const explicit = main.filter(({ link }) => extractEpisodeNumberFromTitle(link.title) === number)
    if (explicit.length) return explicit.length === 1 ? explicit[0]!.link : undefined
    // In a mixed list the provider's sequence also counts previews, extras and split parts.
    if (main.length !== links.length || main.some(({ link }) => extractEpisodeNumberFromTitle(link.title) !== null)) return undefined
    const numbered = main.filter(({ link }) => link.number === number)
    if (numbered.length) return numbered.length === 1 ? numbered[0]!.link : undefined
    return links.every(link => link.number === null) ? links[number - 1] : undefined
  }

  let best: DanmuEpisodeLink | undefined
  let bestScore = 0
  for (const { link, label } of candidates) {
    if (wanted.part !== label.part || wanted.edition !== label.edition) continue
    if (wanted.date && label.date && wanted.date !== label.date) continue
    if (number !== undefined && label.number !== undefined && number !== label.number) continue

    // Prefer an exact title, then matching date + issue, then a single shared identifier.
    const sameDate = wanted.date && wanted.date === label.date
    const sameIssue = number !== undefined && number === label.number
    const exact = wanted.title.length > 0 && wanted.title === label.title
    const named = !wanted.date && number === undefined && wanted.title.length >= 3 && label.title.includes(wanted.title)
    const score = exact ? 4 : (sameDate ? 2 : 0) + (sameIssue || named ? 1 : 0)
    if (score > bestScore) {
      bestScore = score
      best = link
    } else if (score === bestScore && best?.url !== link.url) {
      // A tie is safer to resolve by trying the next provider than by guessing a part.
      best = undefined
    }
  }
  return best
}

export function pickEpisodeLink(
  links: DanmuEpisodeLink[],
  episode: number,
  episodeTitle?: string,
  isMovie = false,
  isVariety?: boolean,
): DanmuEpisodeLink | undefined {
  if (!links.length) return undefined
  if (isMovie) return links[0]

  if (isVariety !== false) {
    const wanted = issueLabel(episodeTitle ?? '')
    if (isVariety || wanted.number !== undefined || wanted.date) return matchIssue(links, episode, wanted)
  }
  if (episode === 1 && links.length === 1) return links[0]

  if (episodeTitle) {
    const cleanTarget = stripNonTitleChars(episodeTitle)
    const dateMatch = episodeTitle.match(/(20\d{2}[-./]?\d{2}[-./]?\d{2})/)
    if (dateMatch) {
      const compactDate = dateMatch[1]!.replace(/[-./]/g, '')
      const byDate = links.find(l => l.title.replace(/[-./]/g, '').includes(compactDate))
      if (byDate) return byDate
    }
    if (cleanTarget.length >= 3) {
      const byTitle = links.find(l => {
        const norm = stripNonTitleChars(l.title)
        return norm === cleanTarget || norm.includes(cleanTarget) || cleanTarget.includes(norm)
      })
      if (byTitle) return byTitle
    }
  }

  const byExplicitNumber = links.find(l => l.number === episode)
  if (byExplicitNumber) return byExplicitNumber

  const byParsedTitle = links.find(l => extractEpisodeNumberFromTitle(l.title) === episode)
  if (byParsedTitle) return byParsedTitle

  return links[episode - 1]
}
