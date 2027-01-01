import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { reactive } from 'vue'
import SearchPage from '~/pages/search/index.vue'
import type { ContentType, SearchResponse, SearchResult } from '~/types/search'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * /search の検索の状態の総当たり（陣 A4-7 T14。CMP-261217-2355。Codex 検分 3 回目）。
 *
 * 画面が今ほしい検索の鍵 key ＝（検索語, 実効の種別, ページ）。実効の種別は、求めた種別が出してよい種別でなければ全種別
 * （閉鎖中・未取得の FILE は全種別）。表示中の状態（表示中の key・進行中の key・失敗した key の有無）を作る準備の手順と、
 * 遷移（URL の語の変更・「戻る」・開閉の各遷移・送信・種別タブ・ページ送り）を組み合わせ、各手順の後に次の不変条件を確かめる。
 *   I1 表示しているなら、その結果カードは今の key の結果だけ（範囲外の FILE は開放中だけ）
 *   I2 件数（全件タブ・TEAM タブ・詳細の種別タブ）とページ送りも今の key のもの
 *   I3 その手順で URL へ書き戻したのは、今の要求（検索語と求めた種別）だけ
 *   I4 応答をすべて返した後は、今の key が失敗していない限り今の key を表示している
 *   I5 表示しているなら、URL は最新の利用者の要求（検索語と求めた種別）と一致する
 *   I6 API に最小文字数未満の語を送らない
 *   I7 利用者が指定した種別は、語の有無にかかわらず保たれる（q 無しの URL の type も、送信で使う）
 * 操作は、URL の語の変更・同じ語で種別だけ外す URL・「戻る」・開閉の各遷移・送信・q 無し URL からの送信・
 * 種別タブ・ページ送り・検索候補の選択（有効な語／最小文字数未満の語）・入力欄での最初の語の再送信（失敗の後に以前の条件へ戻す）。
 * I5 は応答の有無にかかわらず各手順の後に確かめる（検分 5 回目 P2-1）。文字数はコードポイントで数える（検分 5 回目 P3）。
 */

interface Pending {
  params: SearchParams
  resolve: (value: SearchResponse) => void
  reject: (reason: unknown) => void
}
interface SearchParams {
  q: string
  types?: ContentType[]
  page?: number
  size?: number
}

const pendings: Pending[] = []
const search = vi.fn((params: SearchParams) => new Promise<SearchResponse>((resolve, reject) => {
  pendings.push({ params, resolve, reject })
}))
const route = reactive({ params: {}, query: {} as Record<string, string> })

vi.mock('~/composables/useSearchApi', () => ({
  useSearchApi: () => ({
    search,
    // 表示版は要求した時点の画面の開閉と同じ（BE と FE の開閉が一致する場合。食い違いは view-sync.spec.ts）
    searchWithView: (params: SearchParams) => {
      const view = useFeatureFlagStore().closureState === 'open' ? 'OPEN' : 'CLOSED'
      return Promise.resolve(search(params)).then((data: unknown) => ({ data, view }))
    },
  }),
}))
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), warn: vi.fn(), success: vi.fn(), info: vi.fn() }))

const BASE: Record<string, number> = { アルファ: 1, ブラボー: 2, チャーリー: 3, デルタ: 4 }
/** 0 件になる語（概要の応答に検索候補を付ける。broaderQuery は最小文字数未満の 1 文字） */
const ZERO_Q = 'デルタ'
const SHORT_CANDIDATE = 'A'
const VALID_CANDIDATE = 'ブラボー'
const TYPE_INDEX: Record<string, number> = { POST: 1, FILE: 5, TEAM: 7 }

function hit(type: ContentType, id: number): SearchResult {
  return {
    type, id, title: `${type}${id}`, snippet: null, highlights: {}, relevance: null, author: null, scope: null,
    createdAt: '2026-11-17T09:00:00', url: null, actions: [],
  }
}

function overviewIds(q: string): { team: number; file: number } {
  return { team: BASE[q]! * 1000 + 1, file: BASE[q]! * 1000 + 2 }
}

function detailId(q: string, type: ContentType, page: number): number {
  return BASE[q]! * 1000 + 100 + page * 10 + TYPE_INDEX[type]!
}

/** BE の応答（開閉を知らない側として FILE も返す。FE の出し分けを確かめるため）。 */
function respond(params: SearchParams): SearchResponse {
  const base = BASE[params.q]!
  if (params.q === ZERO_Q) {
    return {
      data: {
        results: [],
        typeCounts: { POST: 0, MESSAGE: 0, THREAD: 0, ARTICLE: 0, FILE: 0, USER: 0, TEAM: 0, ORGANIZATION: 0, ACTIVITY: 0 },
        query: params.q, timedOutTypes: [],
        zeroResultsHelp: { didYouMean: VALID_CANDIDATE, broaderQuery: SHORT_CANDIDATE },
      },
      meta: params.types
        ? { viewMode: 'DETAIL', total: 0, page: 0, size: 20, totalPages: 0 }
        : { viewMode: 'OVERVIEW', total: 0, page: 0, size: 5, totalPages: 0 },
    }
  }
  if (!params.types) {
    const ids = overviewIds(params.q)
    return {
      data: {
        results: [hit('TEAM', ids.team), hit('FILE', ids.file)],
        typeCounts: { POST: 0, MESSAGE: 0, THREAD: 0, ARTICLE: 0, FILE: base, USER: 0, TEAM: base, ORGANIZATION: 0, ACTIVITY: 0 },
        query: params.q, timedOutTypes: [], zeroResultsHelp: null,
      },
      meta: { viewMode: 'OVERVIEW', total: base * 2, page: 0, size: 5, totalPages: 0 },
    }
  }
  const type = params.types[0]!
  const page = params.page ?? 0
  return {
    data: {
      results: [hit(type, detailId(params.q, type, page))],
      typeCounts: { [type]: 60 },
      query: params.q, timedOutTypes: [], zeroResultsHelp: null,
    },
    meta: { viewMode: 'DETAIL', total: 60, page, size: 20, totalPages: 3 },
  }
}

type Closure = 'open' | 'closed' | 'unknown'
type Requested = 'ALL' | ContentType

/** 試験側の模型（画面が今ほしい検索）。 */
interface Model {
  closure: Closure
  desired: { q: string; requested: Requested; page: number } | null
  failedKey: string | null
}

function effective(model: Model, requested: Requested): Requested {
  return requested === 'FILE' && model.closure !== 'open' ? 'ALL' : requested
}

/** 文字数はコードポイントで数える（BE の codePointCount と同じ） */
function codePoints(text: string): number {
  return Array.from(text).length
}

function keyOf(model: Model): string | null {
  if (!model.desired || codePoints(model.desired.q) < 2) return null
  const type = effective(model, model.desired.requested)
  return `${model.desired.q}|${type}|${type === 'ALL' ? 0 : model.desired.page}`
}

function expectedUrl(model: Model): Record<string, string> | null {
  if (!model.desired || codePoints(model.desired.q) < 2) return null
  return model.desired.requested === 'ALL'
    ? { q: model.desired.q }
    : { q: model.desired.q, type: model.desired.requested }
}

type Wrapper = Awaited<ReturnType<typeof mountSuspended>>

interface Ctx {
  wrapper: Wrapper
  model: Model
  replace: ReturnType<typeof vi.fn>
}

/** 手順。模型を更新して画面を操作する。 */
interface Step {
  name: string
  run: (ctx: Ctx) => Promise<void>
}

function setKey(ctx: Ctx, update: () => void) {
  const before = keyOf(ctx.model)
  update()
  if (keyOf(ctx.model) !== before) ctx.model.failedKey = null
}

const url = (q: string, type?: ContentType): Step => ({
  name: `URL→${q}${type ? `/${type}` : ''}`,
  run: async (ctx) => {
    setKey(ctx, () => {
      const current = ctx.model.desired
      const requested = type ?? 'ALL'
      // 検索語と求めた種別が今の要求と同じ URL ならページは保つ（URL はページを持たない）
      ctx.model.desired = current && current.q === q && current.requested === requested
        ? current
        : { q, requested, page: 0 }
    })
    route.query = type ? { q, type } : { q }
  },
})

const closure = (to: Closure): Step => ({
  name: `開閉→${to}`,
  run: async (ctx) => {
    setKey(ctx, () => { ctx.model.closure = to })
    useFeatureFlagStore().closureState = to
  },
})

const resolveAll: Step = {
  name: '応答をすべて返す',
  run: async () => {
    while (pendings.length > 0) {
      const next = pendings.shift()!
      next.resolve(respond(next.params))
      await flushPromises()
    }
  },
}

const failLatest: Step = {
  name: '最後の検索を失敗させる',
  run: async (ctx) => {
    // 最後の検索（とその件数用の概要）を失敗させる。進行中の検索は今の key のもの
    const latest = pendings.splice(0, pendings.length)
    for (const p of latest) p.reject(new Error('500'))
    ctx.model.failedKey = keyOf(ctx.model)
  },
}

const submit: Step = {
  name: '送信',
  run: async (ctx) => {
    if (!ctx.model.desired) return
    // 送信は 1 ページ目から取り直す
    ctx.model.desired = { ...ctx.model.desired, page: 0 }
    ctx.model.failedKey = null
    await ctx.wrapper.find('form').trigger('submit')
  },
}

const tabTeam: Step = {
  name: 'TEAM タブ',
  run: async (ctx) => {
    const tab = ctx.wrapper.find('[data-testid="global-search-tab-TEAM"]')
    if (!tab.exists() || !ctx.model.desired) return
    ctx.model.desired = { ...ctx.model.desired!, requested: 'TEAM', page: 0 }
    // タブの選択は（同じ種別でも）取り直す
    ctx.model.failedKey = null
    await tab.trigger('click')
  },
}

const page1: Step = {
  name: '2 ページ目',
  run: async (ctx) => {
    if (!ctx.wrapper.find('[data-testid="global-search-paginator"]').exists() || !ctx.model.desired) return
    setKey(ctx, () => { ctx.model.desired = { ...ctx.model.desired!, page: 1 } })
    ctx.wrapper.findComponent({ name: 'Paginator' }).vm.$emit('page', { page: 1 })
  },
}

/** 同じ語のまま種別だけ外す URL 遷移（例: ?q=A&type=FILE → ?q=A）。 */
const urlDropType: Step = {
  name: 'URL→同じ語・種別なし',
  run: async (ctx) => {
    if (!ctx.model.desired) return
    const q = ctx.model.desired.q
    setKey(ctx, () => {
      const current = ctx.model.desired!
      ctx.model.desired = current.requested === 'ALL' ? current : { q, requested: 'ALL', page: 0 }
    })
    route.query = { q }
  },
}

/** q 無しの URL（種別だけ指定）へ移ってから、語を入れて送信する。 */
const noQueryUrlSubmit: Step = {
  name: 'q 無し URL（FILE）→送信',
  run: async (ctx) => {
    setKey(ctx, () => { ctx.model.desired = { q: '', requested: 'FILE', page: 0 } })
    route.query = { type: 'FILE' }
    await flushPromises()
    await ctx.wrapper.find('[data-testid="global-search-input"]').setValue('チャーリー')
    ctx.model.desired = { q: 'チャーリー', requested: 'FILE', page: 0 }
    ctx.model.failedKey = null
    await ctx.wrapper.find('form').trigger('submit')
  },
}

/**
 * 入力欄に最初の語（アルファ）を入れ直して送信する（検分 5 回目 P2-1）。表示中の結果と同じ鍵になる場合も、URL は最新の
 * 要求へ同期する（例: A 表示中にヘッダーから B へ移って B が失敗 → 入力欄で A を再送信）。求めた種別は保つ。
 */
const resubmitInitial: Step = {
  name: '入力欄でアルファを再送信',
  run: async (ctx) => {
    if (!ctx.model.desired) return
    await ctx.wrapper.find('[data-testid="global-search-input"]').setValue('アルファ')
    ctx.model.desired = { q: 'アルファ', requested: ctx.model.desired.requested, page: 0 }
    ctx.model.failedKey = null
    await ctx.wrapper.find('form').trigger('submit')
  },
}

function candidateButton(wrapper: Wrapper, text: string) {
  const empty = wrapper.find('[data-testid="global-search-empty"]')
  return empty.exists() ? empty.findAll('button').find((b: DOMWrapper<Element>) => b.text() === text) : undefined
}

/** 0 件の検索候補（有効な語）を選ぶ。候補が出ていなければ何もしない。 */
const suggestValid: Step = {
  name: '候補（有効な語）',
  run: async (ctx) => {
    const button = candidateButton(ctx.wrapper, VALID_CANDIDATE)
    if (!button) return
    ctx.model.desired = { q: VALID_CANDIDATE, requested: 'ALL', page: 0 }
    ctx.model.failedKey = null
    await button.trigger('click')
  },
}

/** 最小文字数未満の候補は候補一覧に出さない（選べない）。 */
const suggestShort: Step = {
  name: '候補（最小文字数未満）',
  run: async (ctx) => {
    expect(candidateButton(ctx.wrapper, SHORT_CANDIDATE), '最小文字数未満の候補を出している').toBeUndefined()
  },
}

function cardIds(wrapper: Wrapper): string[] {
  // 結果カードの testid は `global-search-result-{TYPE}-{id}`（カード内部の部品の testid は除く）
  return wrapper.findAll('[data-testid^="global-search-result-"]').map((el: DOMWrapper<Element>) => el.attributes('data-testid')!)
    .filter((id: string) => /^global-search-result-[A-Z]+-\d+$/.test(id))
}

function checkInvariants(ctx: Ctx, label: string, writes: unknown[], settled: boolean) {
  const { wrapper, model } = ctx
  const displayed = wrapper.find('[data-testid="global-search-tab-ALL"]').exists()
  const key = keyOf(model)
  const open = model.closure === 'open'
  expect(wrapper.find('[data-testid="global-search-tab-FILE"]').exists() && !open, `${label}: 閉鎖側で FILE のタブ`).toBe(false)
  // 検索中は結果の欄が読み込み中の表示に替わる（カードを出さない）
  const loading = wrapper.findComponent({ name: 'PageLoading' }).exists()
  if (displayed) {
    expect(key, `${label}: 要求が無いのに表示している`).not.toBeNull()
    const { q, requested, page } = model.desired!
    const type = effective(model, requested)
    if (q === ZERO_Q) {
      expect(cardIds(wrapper), `${label}: I1 0 件の語の結果`).toEqual([])
      expect(wrapper.find('[data-testid="global-search-paginator"]').exists(), `${label}: I2 0 件にページ送り`).toBe(false)
      expect(wrapper.find('[data-testid="global-search-tab-ALL"]').text(), `${label}: I2 0 件の件数`).toContain('(0)')
    } else if (type === 'ALL') {
      const ids = overviewIds(q)
      const expected = [`global-search-result-TEAM-${ids.team}`, ...(open ? [`global-search-result-FILE-${ids.file}`] : [])]
      expect(cardIds(wrapper).sort(), `${label}: I1 概要の結果`).toEqual(loading ? [] : expected.sort())
      expect(wrapper.find('[data-testid="global-search-paginator"]').exists(), `${label}: I2 概要にページ送り`).toBe(false)
      expect(wrapper.find('[data-testid="global-search-tab-ALL"]').text(), `${label}: I2 全件の件数`)
        .toContain(`(${BASE[q]! * (open ? 2 : 1)})`)
    } else {
      expect(cardIds(wrapper), `${label}: I1 詳細の結果`)
        .toEqual(loading ? [] : [`global-search-result-${type}-${detailId(q, type, page)}`])
      expect(wrapper.find('[data-testid="global-search-paginator"]').exists(), `${label}: I2 詳細のページ送り`).toBe(true)
      expect(wrapper.find(`[data-testid="global-search-tab-${type}"]`).text(), `${label}: I2 詳細の件数`).toContain('(60)')
      expect(wrapper.find(`[data-testid="global-search-tab-${type}"]`).attributes('aria-selected'), `${label}: I2 選択中のタブ`).toBe('true')
      if (type !== 'TEAM') {
        expect(wrapper.find('[data-testid="global-search-tab-TEAM"]').text(), `${label}: I2 他の種別の件数は同じ語のもの`)
          .toContain(`(${BASE[q]!})`)
      }
    }
  } else {
    expect(cardIds(wrapper), `${label}: 表示していないのに結果カード`).toEqual([])
    expect(wrapper.find('[data-testid="global-search-paginator"]').exists(), `${label}: 表示していないのにページ送り`).toBe(false)
  }
  const expected = expectedUrl(model)
  for (const written of writes) {
    expect(written, `${label}: I3 URL の書き戻し`).toEqual({ query: expected })
  }
  if (settled && key !== null && model.failedKey !== key) {
    expect(displayed, `${label}: I4 応答を返した後は今の key を表示する`).toBe(true)
  }
  // I5 は応答の有無にかかわらず確かめる（利用者の操作は応答を待たずに URL へ同期する。検分 5 回目 P2-1）
  if (displayed) {
    expect({ ...route.query }, `${label}: I5 URL は最新の利用者の要求`).toEqual(expected)
  }
  for (const call of search.mock.calls) {
    expect(codePoints((call[0] as SearchParams).q), `${label}: I6 最小文字数未満の語を API に送った`).toBeGreaterThanOrEqual(2)
  }
  if (settled && displayed && model.desired!.requested === 'FILE' && open) {
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').attributes('aria-selected'), `${label}: I7 指定した FILE の詳細`).toBe('true')
  }
}

async function runScenario(initial: { closure: Closure; type?: ContentType }, steps: Step[]) {
  const model: Model = { closure: initial.closure, desired: null, failedKey: null }
  useFeatureFlagStore().closureState = initial.closure
  route.query = initial.type ? { q: 'アルファ', type: initial.type } : { q: 'アルファ' }
  model.desired = { q: 'アルファ', requested: initial.type ?? 'ALL', page: 0 }
  const replace = vi.spyOn(useRouter(), 'replace') as unknown as ReturnType<typeof vi.fn>
  replace.mockReset()
  // 実際のルーターと同様に、replace は route.query を書き換える
  replace.mockImplementation(async (to: unknown) => {
    const next = (to as { query?: Record<string, string> }).query
    if (next) route.query = next
    return undefined
  })
  const wrapper = await mountSuspended(SearchPage)
  await flushPromises()
  const ctx: Ctx = { wrapper, model, replace }
  const all = [resolveAll, ...steps, resolveAll]
  const trail: string[] = []
  for (const step of all) {
    trail.push(step.name)
    const before = replace.mock.calls.length
    await step.run(ctx)
    await flushPromises()
    const writes = replace.mock.calls.slice(before).map(call => call[0]).filter(arg => typeof arg === 'object')
    checkInvariants(ctx, trail.join(' → '), writes, step === resolveAll)
  }
}

const INITIALS: Array<{ closure: Closure; type?: ContentType }> = [
  { closure: 'unknown' }, { closure: 'unknown', type: 'FILE' },
  { closure: 'open' }, { closure: 'open', type: 'FILE' },
  { closure: 'closed' }, { closure: 'closed', type: 'FILE' },
]

/** 表示中の key・進行中の key・失敗した key を作る準備。 */
const PREPS: Array<{ name: string; steps: Step[] }> = [
  { name: '表示中だけ', steps: [] },
  { name: '進行中 B 概要', steps: [url('ブラボー')] },
  { name: '進行中 B FILE', steps: [url('ブラボー', 'FILE')] },
  { name: '失敗 B 概要', steps: [url('ブラボー'), failLatest] },
  { name: '失敗 B FILE', steps: [url('ブラボー', 'FILE'), failLatest] },
  { name: '2 ページ目', steps: [page1, resolveAll] },
]

function back(initial: { type?: ContentType }): Step {
  return { ...url('アルファ', initial.type), name: '戻る（A）' }
}

const TRANSITIONS = (initial: { type?: ContentType }): Step[] => [
  back(initial), url('チャーリー'), url('チャーリー', 'FILE'), url(ZERO_Q), urlDropType, noQueryUrlSubmit,
  closure('open'), closure('closed'), closure('unknown'), submit, tabTeam, resubmitInitial,
]
const SECOND = (initial: { type?: ContentType }): Step[] => [
  back(initial), closure('closed'), closure('open'), urlDropType, suggestValid, suggestShort,
]

const CASES = INITIALS.flatMap(initial => PREPS.flatMap(prep => TRANSITIONS(initial).flatMap(first =>
  SECOND(initial).map(second => ({
    name: `${initial.closure}${initial.type ? '/FILE' : ''} | ${prep.name} | ${first.name} | ${second.name}`,
    initial,
    steps: [...prep.steps, first, second],
  })))))

describe('pages/search/index.vue — 検索の状態の総当たり', () => {
  beforeEach(() => {
    pendings.splice(0, pendings.length)
    search.mockClear()
  })
  afterEach(() => {
    useFeatureFlagStore().closureState = 'unknown'
  })

  it('検分 3 回目 P2-1: 開放中に FILE 詳細 A → 概要 B の応答待ちに閉鎖 → 「戻る」で A は A の概要を取り直して表示する', async () => {
    await runScenario({ closure: 'open', type: 'FILE' },
      [url('ブラボー'), closure('closed'), back({ type: 'FILE' })])
  })

  it('検分 3 回目 P2-2: 概要 A → FILE 詳細 B が失敗 → 「戻る」で A → 閉鎖しても B を検索し直さず、A の結果と URL を保つ', async () => {
    await runScenario({ closure: 'open' },
      [url('ブラボー', 'FILE'), failLatest, back({}), closure('closed')])
  })

  it('検分 4 回目 P2-1: 閉鎖中に type=FILE の検索の応答前に同じ語の type 無しへ移ったら、応答後も URL に type=FILE を戻さない', async () => {
    await runScenario({ closure: 'closed', type: 'FILE' }, [submit, urlDropType])
    expect({ ...route.query }).toEqual({ q: 'アルファ' })
  })

  it('検分 4 回目 P2-2: 最小文字数未満の検索候補は出さず API にも送らない。有効な候補は選べる', async () => {
    await runScenario({ closure: 'open' }, [url(ZERO_Q), resolveAll, suggestShort, suggestValid])
    expect(search).toHaveBeenCalledWith({ q: VALID_CANDIDATE, types: undefined, page: undefined, size: undefined })
  })

  it('検分 4 回目 P3: 開放中に q 無しの ?type=FILE で語を入れて送信すると、FILE の詳細で検索する', async () => {
    await runScenario({ closure: 'open' }, [noQueryUrlSubmit])
    expect(search).toHaveBeenCalledWith({ q: 'チャーリー', types: ['FILE'], page: 0, size: 20 })
    expect({ ...route.query }).toEqual({ q: 'チャーリー', type: 'FILE' })
  })

  it('検分 5 回目 P2-1: A 表示中にヘッダーから B へ移って B が失敗 → 入力欄で A を再送信すると、URL は A に戻る', async () => {
    await runScenario({ closure: 'open' }, [url('ブラボー'), failLatest, resubmitInitial])
    expect({ ...route.query }).toEqual({ q: 'アルファ' })
  })

  it('検分 5 回目 P2-1: 閉鎖中の FILE 指定でも同じ（求めた種別は URL に保つ）', async () => {
    await runScenario({ closure: 'closed', type: 'FILE' }, [url('ブラボー', 'FILE'), failLatest, resubmitInitial])
    expect({ ...route.query }).toEqual({ q: 'アルファ', type: 'FILE' })
  })

  it.each(CASES)('$name', async ({ initial, steps }) => {
    await runScenario(initial, steps)
  })
})
