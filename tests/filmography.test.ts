import { expect, it, vi } from 'vitest'
import { DoubanDataSource } from '../src/main/data/douban'
import { filmographySearch, type ReadFilmography } from '../src/main/data/filmography'
import { catalogueCredits, type PlaySource } from '../src/shared/playback-rules'
import { restoreRecord } from '../src/main/data/catalog'
import { normalize } from '../src/main/data/normalize'
import { validId } from '../src/shared/user-state'

const person = (id: string) => ({ id, title: '同名演员', type: 'celebrity', url: 'https://movie.douban.com/celebrity/' + id + '/?suggest=1' })
const series = { id: '42', title: '在途', type: 'tv', actors: [{ name: '同名演员' }] }
const source = (fetch: typeof globalThis.fetch) => new DoubanDataSource({ imageUrl: url => url, fetch, onWarning: () => {} })

it('presents a playable exact movie before awaiting secondary listings, then promotes a confirmed namesake', async () => {
  const film = { title: '逆爱', type: 'movie', id: '30', year: '2016' }
  const data = source(async input => {
    const path = new URL(String(input)).pathname
    if (path.endsWith('/search/movie')) return Response.json({ items: [film] })
    if (path.endsWith('/subject_suggest')) return Response.json([])
    return new Response('{}', { status: 404 })
  })
  const order: string[] = []
  const results = await data.searchResults(film.title, async () => {
    order.push('catalogues')
    return [{ id: 'db-42', name: '甲甲', series: { title: film.title, year: 2025, genres: ['剧情'], cast: ['甲甲'] } }]
  }, preview => order.push(preview.items[0].id))
  expect(order).toEqual(['db-30', 'catalogues'])
  expect(results.items.map(item => item.id)).toEqual(['db-42', 'db-30'])
})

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

const catalogues: PlaySource[] = ['one', 'two'].map((key, priority) => ({
  key, name: key, enabled: true, api: 'https://' + key + '.example.org/vod', priority, adPaths: [], fingerprints: [],
}))
const listing = { vod_name: '在途', vod_actor: '甲甲,乙乙', vod_year: '2026', type_name: '泰国剧', vod_class: '剧情,同性', vod_douban_id: 42 }

it('uses a bounded second round of catalogues only when initial coverage is insufficient', async () => {
  const sources = ['one', 'two', 'three', 'four', 'five', 'six'].map(key =>
    ({ ...catalogues[0]!, key, api: 'https://' + key + '.example.org/vod' }))
  for (const missing of [0, 1, 2, 3]) {
    const read = vi.fn(async (url: URL) => {
      const index = sources.findIndex(source => source.api === url.origin + url.pathname)
      if (missing && index === 0) throw new Error('offline')
      return JSON.stringify({ list: index < missing ? [] : [listing] })
    })
    const result = await catalogueCredits(sources, listing.vod_name, read)
    expect(result.find(credit => credit.series)?.series).toMatchObject({ title: '在途', genres: ['剧情', '同性'] })
    expect(read).toHaveBeenCalledTimes(missing ? 5 : 2)
  }
})

it('reaches later hosts on a complete outage and keeps mismatched years separate', async () => {
  const sources = Array.from({ length: 10 }, (_, i) => ({
    ...catalogues[0]!, key: String(i), api: 'https://s' + i + '.example.org/vod',
  }))
  for (const id of [42, 0]) {
    const read = vi.fn(async (url: URL) => {
      const host = url.hostname.split('.')[0]
      if (host === 's0' || host === 's1') throw new Error('offline')
      const row = { ...listing, vod_douban_id: id }
      if (host === 's2') return JSON.stringify({ list: [{ ...row, vod_year: '2028' }] })
      return JSON.stringify({ list: host === 's6' || host === 's8' ? [row] : [] })
    })
    const found = await catalogueCredits(sources, listing.vod_name, read)
    expect(new Set(found.flatMap(row => row.series ? [row.series.year] : []))).toEqual(new Set([2026]))
    expect(read).toHaveBeenCalledTimes(9)
  }
  const empty = vi.fn(async () => JSON.stringify({ list: [] }))
  expect(await catalogueCredits(sources, listing.vod_name, empty)).toEqual([])
  expect(empty).toHaveBeenCalledTimes(5)
})

it('chooses a corroborated release year by distinct host, then defers to a verified detail', async () => {
  const hosts = ['minor', 'minor', 'other', 'minor', 'alpha', 'beta', 'gamma']
  for (const order of [hosts, [...hosts].reverse()]) {
    const sources = ['down1', 'down2', ...order].map((host, index) => ({
      ...catalogues[0]!, key: String(index), api: 'https://' + host + '.example.org/' + index,
    }))
    const find = (q: string) => catalogueCredits(sources, q, async url => {
      const host = url.hostname.split('.')[0]
      if (host.startsWith('down')) throw new Error('offline')
      const minority = { ...listing, vod_year: 2024, vod_actor: '甲甲,乙乙,丙丙' }
      const majority = { ...listing, vod_actor: '丁丁' }
      return JSON.stringify({ list: ['minor', 'other'].includes(host) ? [minority, minority] : [majority] })
    })
    for (const detailYear of [undefined, 2024]) {
      const data = source(async input => {
        const path = new URL(String(input)).pathname
        if (path.endsWith('/search/movie')) return Response.json({ items: [] })
        if (path.endsWith('/subject_suggest')) return Response.json([])
        return detailYear ? Response.json({ ...series, year: detailYear }) : new Response('{}', { status: 403 })
      })
      const found = await data.searchResults(series.title, find)
      expect(found.items).toMatchObject([{ id: 'db-42', year: detailYear ?? 2026 }])
      if (!detailYear) expect(found.items[0].cast?.map(actor => actor.name)).toEqual(['丁丁'])
    }
  }
})

it('rechecks a cached future year and breaks an equal source vote by the earlier release', async () => {
  const data = source(async input => {
    if (String(input).includes('/search/movie')) return Response.json({ items: [] })
    if (String(input).includes('/subject_suggest')) return Response.json([])
    return new Response('{}', { status: 404 })
  })
  const future = { ...listing, vod_year: new Date().getFullYear() + 2 }
  const cached = await data.searchResults(series.title, q => catalogueCredits(catalogues, q, async () => JSON.stringify({ list: [future] })))
  expect(cached.items[0]?.year).toBe(future.vod_year)
  const sources = ['one', 'two', 'three', 'four'].map(key => ({ ...catalogues[0]!, key, api: 'https://' + key + '.example.org/vod' }))
  const result = await data.searchResults(series.title, q => catalogueCredits(sources, q, async url =>
    JSON.stringify({ list: [/^(one|two)[.]/.test(url.hostname) ? future : listing] })))
  expect(result.items).toMatchObject([{ id: 'db-42', year: 2026 }])
  expect((await data.detail('db-42')).year).toBe(2026)
})

it.each(['filtered', 'mismatched', 'unavailable'])('rechecks a saved series when the detail is %s', async scenario => {
  const year = new Date().getFullYear() + 1
  let missing = true
  const data = source(async input => {
    const path = new URL(String(input)).pathname
    if (path.endsWith('/search/movie')) return Response.json({ items: [{ id: '30', title: series.title, type: 'movie' }] })
    if (path.endsWith('/subject_suggest')) return Response.json([])
    if (missing) return new Response('{}', { status: 404 })
    if (scenario === 'unavailable') return new Response('{}', { status: 503 })
    return Response.json({ ...series, year, ...(scenario === 'filtered' ? { genres: ['情色'] } : { title: '另一部剧' }) })
  })
  const find = async () => [{ id: 'db-42', name: '甲甲', series: { title: series.title, year, genres: ['剧情'], cast: ['甲甲'] } }]
  expect((await data.searchResults(series.title, find)).items[0]?.catalogueFallback).toBe(true)
  missing = false
  const preview = vi.fn()
  const result = await data.searchResults(series.title, find, preview)
  const expected = scenario === 'unavailable' ? ['db-30', 'db-42'] : ['db-30']
  expect(result.items.map(item => item.id)).toEqual(expected)
  expect(preview.mock.calls[0][0].items).toEqual([expect.objectContaining({ id: 'db-30' })])
  expect((await data.searchResults(series.title, async () => [])).items.map(item => item.id)).toEqual(expected)
})

it('never uses backup results to override conflicting or explicitly adult metadata for the same series', async () => {
  const sources = [...catalogues, { ...catalogues[0]!, api: 'https://three.example.org/vod' }]
  for (const change of [{ vod_class: '情色' }, { vod_douban_id: 99 }]) {
    const credits = await catalogueCredits(sources, listing.vod_name, async url =>
      JSON.stringify({ list: [url.hostname.startsWith('one.') ? { ...listing, ...change } : listing] }))
    expect(credits.some(credit => credit.series)).toBe(false)
  }
})

it.each([
  ['逆爱', '37369607', 2025], ['垂涎', '36923520', 2025], ['吾岸', '37388198', 2025],
  ['入戏', '37659239', 2026], ['初三的六一儿童节', '36845892', 2026], ['末誓', '38639992', 2026],
  ['请记住我的名字', '38239678', 2026], ['对家和我', '38446037', 2026],
] as const)('recovers %s ahead of unrelated results and namesakes, preserving a usable detail', async (title, id, year) => {
  const primary = title === '吾岸' ? [] : title === '入戏'
    ? [{ ...series, id: '31', title, year: 2025 }, { ...series, id: '32', title, year: 2023 }]
    : [{ id: '30', title: title === '逆爱' ? title : title + '之岛', type: 'movie' }]
  const data = source(async input => {
    const path = new URL(String(input)).pathname
    if (path.endsWith('/search/movie')) return Response.json({ items: primary })
    if (path.endsWith('/subject_suggest')) return Response.json([])
    return new Response('{}', { status: title === '初三的六一儿童节' ? 403 : 404 })
  })
  const find = vi.fn((query: string) => catalogueCredits(catalogues, query, async url => {
    const first = url.hostname.startsWith('one.')
    const dated = title === '逆爱' ? first : title === '入戏' && !first
    return JSON.stringify({ list: [{ ...listing, vod_name: title + (dated ? year : ''), vod_year: year,
      type_name: first ? '国产剧' : '台湾剧', vod_douban_id: !first && title === '请记住我的名字' ? 0 : id }] })
  }))
  const found = await data.searchResults(title, find)
  expect(found.items[0]).toMatchObject({ id: 'db-' + id, type: 'tv', title, year, genres: ['剧情', '同性'] })
  expect(found.items.slice(1).map(row => row.id)).toEqual(primary.map(row => 'db-' + row.id))
  expect(await data.detail('db-' + id)).toMatchObject({ title, year })
  expect((await data.searchResults(title, find)).items[0]?.id).toBe('db-' + id)
})

it('uses a stable local key for corroborated series without IDs, including after saving and reopening', async () => {
  const title = '请记住我的名字'
  const raw = { ...listing, vod_name: title, vod_douban_id: 0 }
  const read = vi.fn(async () => JSON.stringify({ list: [raw] }))
  const data = source(async input => {
    if (String(input).includes('/search/movie')) return Response.json({ items: [] })
    if (String(input).includes('/subject_suggest')) return Response.json([])
    throw new Error('No metadata lookup for a local listing')
  })
  const result = await data.searchResults(title, q => catalogueCredits(catalogues, q, read))
  const id = 'vod-724d9b13196ca8cb43406f82'
  expect(result.items[0]).toMatchObject({ id, title, type: 'tv', year: 2026 })
  validId(id)
  expect(await data.detail(id)).toMatchObject({ title, year: 2026 })
  expect(await data.byIds([id])).toEqual(result.items)
  expect(await data.related(id)).toEqual([])
  expect(restoreRecord({ kind: 'tv', updatedAt: 1, item: result.items[0] })?.item.id).toBe(id)
  expect(normalize({ id, title, type: 'tv' })).toBeNull()
  expect(() => validId('vod-123')).toThrow()
})

it('uses the first confirmed source for the title and cast and keeps genre order across sources', async () => {
  const find = (q: string) => catalogueCredits(catalogues, q, async url => {
    const first = url.hostname.startsWith('one.')
    return JSON.stringify({ list: [{ ...listing, vod_douban_id: 0, vod_name: first ? '在途' : '在途泰语',
      vod_actor: first ? '甲甲' : '乙乙', vod_class: first ? '剧情' : '喜剧' }] })
  })
  const result = await filmographySearch('在途', { values: [], people: [] }, [], vi.fn(), find)
  expect(result.values.map(row => row.item)).toMatchObject([{
    title: '在途', cast: [{ name: '甲甲' }], genres: ['剧情', '喜剧'],
  }])
})

it('does not treat separators between empty genre fields as evidence for a local series', async () => {
  const raw = { ...listing, vod_douban_id: 0, vod_class: '', vod_tag: '' }
  const found = await catalogueCredits(catalogues, raw.vod_name, async () => JSON.stringify({ list: [raw] }))
  expect(found).toEqual([])
})

it('does not revive rejected titles with local IDs, including previously saved ones', async () => {
  const raw = { ...listing, vod_douban_id: 0 }
  const find = (q: string) => catalogueCredits(catalogues, q, async () => JSON.stringify({ list: [raw] }))
  const card = { ...series, genres: ['情色'] }
  const accepted = await filmographySearch(series.title, { values: [], people: [] }, [], vi.fn(), find)
  expect(accepted.values).toHaveLength(1)
  const result = await filmographySearch(series.title, { values: [], cards: [card], people: [] }, accepted.values, vi.fn(), find)
  expect(result.values).toEqual([])
  for (const change of [{ vod_year: '2025' }, { vod_class: '情色' }, { type_name: '成人剧' }, { vod_name: '在途第二季' }]) {
    const rows = await catalogueCredits(catalogues, series.title, async url =>
      JSON.stringify({ list: [url.hostname.startsWith('one.') ? raw : { ...raw, ...change }] }))
    expect(rows).toEqual([])
  }
})

it('reserves search time for healthy catalogues when a preferred source stalls', async () => {
  vi.useFakeTimers()
  try {
    const pending = catalogueCredits([...catalogues, { ...catalogues[0]!, api: 'https://three.example.org/vod' }],
      listing.vod_name, async (url, signal) => {
        if (url.hostname.startsWith('one.')) return new Promise<string>((_, reject) =>
          signal.addEventListener('abort', () => reject(new Error('aborted'))))
        return JSON.stringify({ list: [listing] })
      })
    await vi.advanceTimersByTimeAsync(1500)
    expect((await pending)[0]?.series?.title).toBe(listing.vod_name)
  } finally { vi.useRealTimers() }
})

it.each([
  { type_name: '伦理片' }, { vod_class: '剧情,情色' }, { vod_tag: '成人' }, { type_name: '预告片' },
  { vod_douban_id: 99 }, { vod_year: '2025' }, { vod_name: '在途第二季' }, { type_name: '爱情片' },
])('does not confirm a series with a conflicting or filtered second listing %j', async change => {
  const credits = await catalogueCredits(catalogues, listing.vod_name, async url => JSON.stringify({
    list: [url.hostname.startsWith('one.') ? listing : { ...listing, ...change }],
  }))
  expect(credits.some(credit => credit.series)).toBe(false)
})

it('does not count duplicate listings or two paths on the same host as independent evidence', async () => {
  const duplicated = catalogues.map(s => ({ ...s, api: 'https://one.example.org/' + s.key }))
  const credits = await catalogueCredits(duplicated, listing.vod_name, async () => JSON.stringify({ list: [listing, listing] }))
  expect(credits.some(credit => credit.series)).toBe(false)
})

it('keeps the warning and requires independent confirmation when both search indexes return HTTP 403', async () => {
  const data = source(async () => new Response('{}', { status: 403 }))
  const read = async () => JSON.stringify({ list: [listing] })
  await expect(data.searchResults(series.title, q => catalogueCredits(catalogues.slice(0, 1), q, read)))
    .rejects.toMatchObject({ code: 'UPSTREAM' })
  const result = await data.searchResults(series.title, q => catalogueCredits(catalogues, q, read))
  expect(result.warning?.code).toBe('UPSTREAM')
  expect(result.items.map(row => row.id)).toEqual(['db-42'])
})

it.each(['樱笋', '刺灯', '猎心计划'])('does not query playback sources for an unambiguous hit on %s', async title => {
  const data = source(async input => String(input).includes('/search/movie')
    ? Response.json({ items: [{ ...series, title, genres: ['剧情', '同性'] }] }) : Response.json([]))
  const find = vi.fn(async () => [])
  expect((await data.searchResults(title, find)).items[0]?.title).toBe(title)
  expect(find).not.toHaveBeenCalled()
})

it.each(['filtered card', 'filtered detail', 'wrong year', 'wrong id', 'wrong name', 'outage'])(
  'keeps the content and identity checks on a confirmed catalogue result with a %s', async scenario => {
    const data = source(async input => {
      const path = new URL(String(input)).pathname
      const rejected = { ...series, genres: ['情色'] }
      if (path.endsWith('/search/movie')) return Response.json({ items: scenario === 'filtered card' ? [{ target: rejected }] : [] })
      if (path.endsWith('/subject_suggest')) return Response.json([])
      if (scenario === 'filtered card') return new Response('{}', { status: 404 })
      if (scenario === 'outage') return new Response('{}', { status: 503 })
      if (scenario === 'wrong year') return Response.json({ ...series, year: 2024 })
      if (scenario === 'wrong id') return Response.json({ ...series, id: '123' })
      if (scenario === 'wrong name') return Response.json({ ...series, title: '在途第二季' })
      return Response.json(rejected)
    })
    const found = await data.searchResults(series.title, q =>
      catalogueCredits(catalogues, q, async () => JSON.stringify({ list: [listing] })))
    expect(found.items).toEqual([])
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
