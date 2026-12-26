import { expect, it, vi } from 'vitest'
import { DoubanDataSource } from '../src/main/data/douban'
import { filmographySearch, type ReadFilmography } from '../src/main/data/filmography'
import { catalogueCredits, type PlaySource } from '../src/shared/playback-rules'

const person = (id: string) => ({ id, title: '同名演员', type: 'celebrity', url: 'https://movie.douban.com/celebrity/' + id + '/?suggest=1' })
const series = { id: '42', title: '在途', type: 'tv', actors: [{ name: '同名演员' }] }
const source = (fetch: typeof globalThis.fetch) => new DoubanDataSource({ imageUrl: url => url, fetch, onWarning: () => {} })

it('recovers empty filmographies from the matching film collection and exact cast billing, including later pages', async () => {
  const profile = { id: '27260298', subtype: 'person', title: '成龙' }
  const hint = { ...person('1054531'), title: profile.title }
  const film = (id: string, title: string, role = '演员') => ({ roles: [role], subject: {
    id, title, subtype: 'movie', type: 'subject', extra: { short_info: '1985 / 中国香港 / 喜剧 动作 / 成龙 / 成龙 林青霞',
      rating_group: { rating: { value: 8.3 } } }, cover: { large: { url: 'https://img3.doubanio.com/view/poster.jpg' } },
  } })
  const card = (id: string, title: string, line: string) => ({ target_type: 'movie', target: { id, title, card_subtitle: line } })
  const primary = [
    card('1', '警察故事', '中国香港 / 动作 / 成龙 / 成龙 林青霞'),
    card('2', '望夫成龙', '中国香港 / 喜剧 / 梁家树 / 周星驰 吴君如'),
    card('3', '仅导演', '中国大陆 / 动作 / 成龙 / 甲 乙'),
    card('4', '同名片段', '中国大陆 / 剧情 / 导演 / 李成龙'),
    card('5', '角色冲突', '中国大陆 / 动作 / 导演 / 成龙'),
    card('6', '缺少一栏', '中国大陆 / 动作 / 成龙'),
    { id: '7', title: '不同演员', actors: [{ name: '成龙', id: '11' }] },
    { id: '8', title: '确切人物', actors: [{ name: 'Jackie Chan', id: '1054531' }] },
    ...Array.from({ length: 28 }, (_, i) => card(String(100 + i), '影片' + i, '1990 / 中国香港 / 动作 / 导演 / 成龙')),
  ]
  const requests: string[] = []
  const data = source(async input => {
    const url = new URL(String(input))
    const path = url.pathname
    requests.push(path + url.search)
    if (path.endsWith('/search/movie')) return Response.json({ items: primary })
    if (path.endsWith('/subject_suggest')) return Response.json([hint])
    if (path.endsWith('/celebrity/1054531/works')) return Response.json({ works: [], total: 0 })
    if (path.endsWith('/celebrity/1054531')) return Response.json(profile)
    if (path.endsWith('/elessar/subject/27260298/')) return Response.json({ ...profile, modules: [
      { type: 'work_collections', payload: { collections: [
        { title: '音乐', works: [film('90', '非影视')] },
        { title: '影视', total: 327, works: [film('1', '警察故事'), film('9', '功夫熊猫', '演员 - 配音'),
          film('5', '角色冲突', '导演'), film('invalid', '无效编号'),
          { roles: ['演员'], subject: { id: '99', subtype: 'book', title: '图书' } },
          { roles: ['演员'], subject: { id: '98', subtype: 'tv', title: '过滤', genres: ['情色'] } },
        ] },
      ] } },
    ] })
    throw new Error('Unexpected request ' + path)
  })
  const found = await data.searchResults('成龙')
  expect(found.warning).toBeUndefined()
  const ids = found.actors![0].workIds
  expect(ids.slice(0, 3)).toEqual(['db-1', 'db-9', 'db-8'])
  expect(ids).toHaveLength(31)
  expect(found.items.filter(item => !ids.includes(item.id)).map(item => item.id)).toEqual(['db-2', 'db-3', 'db-4', 'db-5', 'db-6', 'db-7'])
  expect(found.items[0]).toMatchObject({ year: 1985, score: 8.3, poster: 'https://img3.doubanio.com/view/poster.jpg' })
  const first = await data.personWorks(hint.id)
  expect(first.items).toHaveLength(30)
  expect(first.next).toBeTruthy()
  const more = await data.personWorks(hint.id, first.next!)
  expect(more.next).toBeNull()
  const all = [...first.items, ...more.items].map(it => it.id)
  expect(all).toHaveLength(32)
  expect(new Set(all)).toEqual(new Set([...ids, 'db-5']))
  expect(requests.filter(path => path.includes('/works?'))).toHaveLength(1)
  await expect(data.personWorks(hint.id, 'f2')).rejects.toMatchObject({ code: 'INVALID_INPUT' })
})

it('does not assign name-only credits to namesakes and retries a mismatched person collection', async () => {
  let mismatch = true
  const data = source(async input => {
    const { pathname } = new URL(String(input))
    if (pathname.endsWith('/search/movie')) return Response.json({ items: [series, { ...series, id: '43', actors: [{ id: '22', name: '同名演员' }] }] })
    if (pathname.endsWith('/subject_suggest')) return Response.json([person('21'), person('22')])
    if (pathname.endsWith('/works')) return Response.json({ works: [], total: 0 })
    const profile = { title: '同名演员', subtype: 'person', id: '321' }
    if (pathname.endsWith('/celebrity/21')) return Response.json(profile)
    if (pathname.endsWith('/celebrity/22')) return Response.json({ title: profile.title })
    return Response.json({ ...profile, id: mismatch ? '322' : '321', modules: [{ type: 'work_collections', payload: {
      collections: [{ title: '影视', works: [{ roles: ['主演'], subject: { ...series, subtype: 'tv' } }] }],
    } }] })
  })
  const result = await data.searchResults('同名演员')
  expect(result.warning?.code).toBe('INVALID_RESPONSE')
  expect(result.actors?.map(actor => actor.workIds)).toEqual([[], ['db-43']])
  mismatch = false
  const retry = await data.searchResults('同名演员')
  expect(retry.warning).toBeUndefined()
  expect(retry.actors?.map(actor => actor.workIds)).toEqual([['db-42'], ['db-43']])
  expect((await data.personWorks('22')).items.map(it => it.id)).toEqual(['db-43'])
})

it('groups same-name people by verified id, preserves other hits and keeps acting credits distinct from directing', async () => {
  const data = source(async input => {
    const { pathname } = new URL(String(input))
    if (pathname.endsWith('/search/movie')) return Response.json({ items: [series, { ...series, id: '47', title: '同名演员' }] })
    if (pathname.endsWith('/subject_suggest')) return Response.json([
      { ...person('99'), id: '100' }, { ...person('96'), title: '同名演员乙' }, person('21'), person('22'),
    ])
    if (pathname.endsWith('/21/works')) return Response.json({ works: [
      { roles: ['导演'], work: { ...series, id: '41' } }, { work: series }, { roles: ['演员'], work: series },
      { roles: ['演员'], work: { ...series, id: '43', genres: ['情色'] } },
    ] })
    if (pathname.endsWith('/22/works')) return Response.json({ works: [{ roles: ['配音'], work: { ...series, id: '44' } }] })
    return new Response('{}', { status: 404 })
  })
  const credits = vi.fn(async () => [])
  const found = await data.searchResults('同名演员', credits)
  expect(found.actors).toEqual([
    { id: '21', name: '同名演员', workIds: ['db-42'] }, { id: '22', name: '同名演员', workIds: ['db-44'] },
  ])
  expect(found.items.map(item => item.id)).toEqual(['db-42', 'db-44', 'db-47'])
  expect(credits).not.toHaveBeenCalled()
})

it('uses the catalogue for discovery only after an empty submitted search and checks both the title and the work id', async () => {
  const data = source(async input => {
    const url = new URL(String(input))
    if (url.pathname.endsWith('/search/movie')) return Response.json({ items: [] })
    if (url.pathname.endsWith('/subject_suggest')) return Response.json(url.searchParams.get('q') === '同名演员' ? [person('21')] : [])
    return Response.json({ works: [{ roles: ['演员'], work: series }] })
  })
  const find = vi.fn(async () => [{ id: 'db-43', name: '同名演员' }])
  expect(await data.suggest(series.title)).toEqual([])
  expect((await data.searchResults(series.title, find)).items).toEqual([])
  find.mockResolvedValue([{ id: 'db-42', name: '同名演员' }])
  expect((await data.searchResults('其他剧集', find)).items).toEqual([])
  expect((await data.searchResults(series.title, find)).items).toMatchObject([{ id: 'db-42' }])
  expect((await data.searchResults(series.title, find)).items).toMatchObject([{ id: 'db-42' }])
  expect(find).toHaveBeenCalledTimes(3)
})

it('matches a language suffix against the same work id without merging seasons', async () => {
  const data = source(async input => {
    const url = new URL(String(input))
    if (url.pathname.endsWith('/search/movie')) return Response.json({ items: [] })
    if (url.pathname.endsWith('/subject_suggest')) return Response.json(url.searchParams.get('q') === '同名演员' ? [person('21')] : [])
    return Response.json({ works: [{ roles: ['演员'], work: series }] })
  })
  const find = vi.fn(async () => [{ id: 'db-42', name: '同名演员' }])
  expect((await data.searchResults('在途第二季泰语', find)).items).toEqual([])
  expect((await data.searchResults('在途泰语', find)).items).toMatchObject([{ id: 'db-42' }])
  expect((await data.searchResults('在途（国语版）')).items).toMatchObject([{ id: 'db-42' }])
})

it('reports failed actor lookups and retries malformed works without losing valid results', async () => {
  let broken = true
  const data = source(async input => {
    const { pathname } = new URL(String(input))
    if (pathname.endsWith('/search/movie')) return Response.json({ items: [] })
    if (pathname.endsWith('/subject_suggest')) return Response.json([person('21'), person('22')])
    if (pathname.endsWith('/21/works') && broken) return Response.json({ total: 1 })
    return Response.json({ works: [{ roles: ['演员'], work: { ...series, id: pathname.endsWith('/21/works') ? '41' : '42' } }] })
  })
  const partial = await data.searchResults('同名演员')
  expect(partial.items.map(item => item.id)).toEqual(['db-42'])
  expect(partial.warning?.code).toBe('INVALID_RESPONSE')
  broken = false
  const recovered = await data.searchResults('同名演员')
  expect(recovered.warning).toBeUndefined()
  expect(recovered.items.map(item => item.id)).toEqual(['db-41', 'db-42'])
})

it('offers a retry when the only matching actor has an unavailable works page', async () => {
  const data = source(async input => {
    const { pathname } = new URL(String(input))
    if (pathname.endsWith('/search/movie')) return Response.json({ items: [] })
    if (pathname.endsWith('/subject_suggest')) return Response.json([person('21')])
    return new Response('{}', { status: 403 })
  })
  await expect(data.searchResults('同名演员')).rejects.toMatchObject({ code: 'UPSTREAM', retryable: true })
})

it.each([false, true])('keeps verified credits during a title outage (broken title hint: %s)', async brokenTitle => {
  const hints = [person('21')]
  if (brokenTitle) hints.push({ ...person('99'), type: 'movie', url: 'https://movie.douban.com/subject/99/' })
  let lookups = 0
  const data = source(async input => {
    const { pathname } = new URL(String(input))
    if (pathname === '/j/subject_suggest') {
      lookups++
      return Response.json(hints)
    }
    if (pathname.endsWith('/21/works')) return Response.json({ works: [{ roles: ['演员'], work: series }] })
    return new Response('{}', { status: 403 })
  })
  const find = vi.fn(async () => [])
  const found = await data.searchResults('同名演员', find)
  expect(found.items.map(item => item.id)).toEqual(['db-42'])
  expect(found.actors).toEqual([{ id: '21', name: '同名演员', workIds: ['db-42'] }])
  expect(found.warning?.code).toBe('UPSTREAM')
  expect(lookups).toBe(1)
  expect(find).not.toHaveBeenCalled()
})

it('uses only enabled sources and eligible title rows for credit discovery', async () => {
  const base: PlaySource = { key: 'test', name: 'test', enabled: true, api: 'https://fixture.example.org/vod',
    priority: 1, adPaths: [], fingerprints: [], excludedRecordIds: ['bad'] }
  const raw = { vod_id: 'good', vod_name: '在途泰语', vod_actor: '甲甲 / 乙乙', vod_douban_id: 42 }
  const read = vi.fn(async () => JSON.stringify({ list: [raw, { ...raw, vod_id: 'bad' }, { ...raw, type_name: '伦理' },
    { ...raw, vod_name: '在途第二季' }, { ...raw, vod_douban_id: 0 }] }))
  expect(await catalogueCredits([{ ...base, enabled: false }, base], series.title, read)).toEqual([
    { name: '甲甲', id: 'db-42' }, { name: '乙乙', id: 'db-42' },
  ])
  expect(read).toHaveBeenCalledOnce()
})

it.each([403, 404, 503])('keeps the known listing on HTTP %i but never invents an unknown title', async status => {
  const data = source(async input => String(input).includes('/works?')
    ? Response.json({ total: 1, works: [{ work: series }] }) : new Response('{}', { status }))
  await data.personWorks('21')
  expect(await data.subject('db-42')).toMatchObject({ title: series.title, type: 'tv' })
  await expect(data.subject('db-43')).rejects.toMatchObject({ status })
})

it('does not turn a refused query, a cancelled read or a rejected detail payload into stale search success', async () => {
  const data = source(async input => {
    if (String(input).includes('/works?')) return Response.json({ total: 1, works: [{ work: series }] })
    if (String(input).includes('/search/movie')) return Response.json({ banned: 'restricted', items: [] })
    return Response.json({ ...series, genres: ['情色'] })
  })
  await data.personWorks('21')
  const find = vi.fn(async () => [])
  await expect(data.searchResults(series.title, find)).rejects.toMatchObject({ code: 'UPSTREAM' })
  expect(find).not.toHaveBeenCalled()
  await expect(data.subject('db-42', AbortSignal.abort())).rejects.toMatchObject({ name: 'AbortError' })
  await expect(data.detail('db-42')).rejects.toMatchObject({ code: 'NOT_FOUND' })
})

it('stops actor billing fallback when the shared five second deadline expires', async () => {
  vi.useFakeTimers()
  try {
    const requests: string[] = []
    const read: ReadFilmography = async (url, signal, validate) => {
      requests.push(url)
      signal?.throwIfAborted()
      if (url.includes('/works?')) return validate({ works: [] })
      if (url.endsWith('/celebrity/21')) return validate({ id: '21', subtype: 'person', title: '同名演员' })
      if (url.includes('/elessar/subject/')) return validate({ id: '321', subtype: 'person', title: '同名演员', modules: [] })
      throw new Error('Unexpected request ' + url)
    }
    const searchMore = vi.fn(async (_name: string, signal: AbortSignal) => {
      await new Promise<void>((_resolve, reject) => {
        signal.addEventListener('abort', () => reject(signal.reason), { once: true })
        if (signal.aborted) reject(signal.reason)
      })
      return { values: [], cards: [] }
    })
    const existing = { item: { id: 'db-47', title: '同名演员', type: 'movie' as const, genres: [], poster: null, backdrop: null }, kind: 'movie' as const }
    const searching = filmographySearch('同名演员', { values: [existing], people: [{ id: '21', name: '同名演员' }] }, [], read, undefined, searchMore)
    await vi.advanceTimersByTimeAsync(5000)
    const result = await searching
    expect(searchMore).toHaveBeenCalledOnce()
    expect(result.values.map(entry => entry.item.id)).toEqual(['db-47'])
    expect(result.warning).toMatchObject({ code: 'TIMEOUT' })
    expect(requests.some(url => url.endsWith('/celebrity/21'))).toBe(false)
    expect(requests.some(url => url.includes('/elessar/subject/'))).toBe(false)
  } finally {
    vi.useRealTimers()
  }
})
