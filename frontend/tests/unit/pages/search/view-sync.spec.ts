import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { reactive } from 'vue'
import SearchPage from '~/pages/search/index.vue'
import type { ContentType, SearchResponse, SearchResult } from '~/types/search'
import type { ExtendedScopeView } from '~/constants/extendedScopeView'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * /search の表示版（`X-Extended-Scope-View`）の照合（陣 A4-7 T14。CMP-261217-2355。Codex 検分 5 回目 P2-2）。
 *
 * BE は検索の応答に、絞り込みに使った開閉（OPEN／CLOSED）を付ける。画面の開閉（公開フラグ）と食い違う応答は表示せずに捨て、
 * 公開フラグを取り直して（`syncClosure`）、取り直した開閉で検索し直す。食い違いが続くとき（公開フラグの取得に失敗する等）は
 * 回数を限って失敗として知らせる（何も表示しない）。
 * 画面の開閉（open／closed／unknown）× BE の開閉（OPEN／CLOSED）× 求めた種別（全種別・FILE・TEAM）の全組み合わせと、
 * 公開フラグの取り直しの成功・失敗を確かめる。
 */

interface SearchParams {
  q: string
  types?: ContentType[]
  page?: number
  size?: number
}

const route = reactive({ params: {}, query: {} as Record<string, string> })
const notifyError = vi.fn()
/** BE の開閉（公開フラグの取り直しもこの値を返す） */
let backend: ExtendedScopeView = 'OPEN'
const searchWithView = vi.fn((params: SearchParams) =>
  Promise.resolve({ data: respond(params, backend), view: backend }))

vi.mock('~/composables/useSearchApi', () => ({ useSearchApi: () => ({ searchWithView }) }))
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useNotification', () => () => ({ error: notifyError, warn: vi.fn(), success: vi.fn(), info: vi.fn() }))

const TEAM_COUNT = 3
const FILE_COUNT = 5

function hit(type: ContentType, id: number): SearchResult {
  return {
    type, id, title: `${type}${id}`, snippet: null, highlights: {}, relevance: null, author: null, scope: null,
    createdAt: '2026-11-17T09:00:00', url: null, actions: [],
  }
}

/** BE の応答。閉鎖中は FILE を結果・件数のキー・total から外す（GlobalSearchQueryService と同じ）。 */
function respond(params: SearchParams, view: ExtendedScopeView): SearchResponse {
  const open = view === 'OPEN'
  const inScope = { POST: 0, MESSAGE: 0, THREAD: 0, ARTICLE: 0, USER: 0, TEAM: TEAM_COUNT, ORGANIZATION: 0, ACTIVITY: 0 }
  if (!params.types) {
    return {
      data: {
        results: [hit('TEAM', 1), ...(open ? [hit('FILE', 2)] : [])],
        typeCounts: open ? { ...inScope, FILE: FILE_COUNT } : inScope,
        query: params.q, timedOutTypes: [], zeroResultsHelp: null,
      },
      meta: { viewMode: 'OVERVIEW', total: TEAM_COUNT + (open ? FILE_COUNT : 0), page: 0, size: 5, totalPages: 0 },
    }
  }
  const type = params.types[0]!
  if (type === 'FILE' && !open) {
    return {
      data: { results: [], typeCounts: {}, query: params.q, timedOutTypes: [], zeroResultsHelp: null },
      meta: { viewMode: 'DETAIL', total: 0, page: 0, size: 20, totalPages: 0 },
    }
  }
  const count = type === 'FILE' ? FILE_COUNT : TEAM_COUNT
  return {
    data: { results: [hit(type, type === 'FILE' ? 20 : 10)], typeCounts: { [type]: count }, query: params.q, timedOutTypes: [], zeroResultsHelp: null },
    meta: { viewMode: 'DETAIL', total: count, page: 0, size: 20, totalPages: 1 },
  }
}

type Closure = 'open' | 'closed' | 'unknown'
type Requested = 'ALL' | 'FILE' | 'TEAM'

function cardIds(wrapper: Awaited<ReturnType<typeof mountSuspended>>): string[] {
  return wrapper.findAll('[data-testid^="global-search-result-"]').map((el: DOMWrapper<Element>) => el.attributes('data-testid')!)
    .filter((id: string) => /^global-search-result-[A-Z]+-\d+$/.test(id)).sort()
}

const CLOSURES: Closure[] = ['open', 'closed', 'unknown']
const BACKENDS: ExtendedScopeView[] = ['OPEN', 'CLOSED']
const REQUESTS: Requested[] = ['ALL', 'FILE', 'TEAM']

/** 画面の開閉が BE の表示版と一致するか（未取得は閉鎖側） */
function matches(closure: Closure, view: ExtendedScopeView): boolean {
  return (closure === 'open') === (view === 'OPEN')
}

const CASES = CLOSURES.flatMap(closure => BACKENDS.flatMap(view => REQUESTS.map(requested => ({
  name: `画面 ${closure} × BE ${view} × ${requested}${matches(closure, view) ? '（一致）' : '（食い違い）'}`,
  closure, view, requested,
}))))

describe('pages/search/index.vue — 表示版の照合', () => {
  let refresh: ReturnType<typeof vi.fn>
  /** 公開フラグの取り直しの結果。'backend' は BE の開閉を返す、'fail' は取得失敗（未取得＝閉鎖側） */
  let refreshOutcome: 'backend' | 'fail'
  let mounted: Awaited<ReturnType<typeof mountSuspended>> | null = null

  beforeEach(() => {
    searchWithView.mockClear()
    notifyError.mockReset()
    // 実際のルーターと同様に、replace は route.query を書き換える
    vi.spyOn(useRouter(), 'replace').mockImplementation(async (to: unknown) => {
      const next = (to as { query?: Record<string, string> }).query
      if (next) route.query = next
      return undefined
    })
    refreshOutcome = 'backend'
    const store = useFeatureFlagStore()
    refresh = vi.spyOn(store, 'refreshClosureState').mockImplementation(async () => {
      store.closureState = refreshOutcome === 'fail' ? 'unknown' : backend === 'OPEN' ? 'open' : 'closed'
    }) as unknown as ReturnType<typeof vi.fn>
  })
  afterEach(() => {
    // 前の試験の画面が残って次の試験の開閉・URL の変化に反応しないよう、先に外す
    mounted?.unmount()
    mounted = null
    vi.restoreAllMocks()
    useFeatureFlagStore().closureState = 'unknown'
  })

  async function mountWith(closure: Closure, view: ExtendedScopeView, requested: Requested) {
    backend = view
    useFeatureFlagStore().closureState = closure
    route.query = requested === 'ALL' ? { q: '資料' } : { q: '資料', type: requested }
    const wrapper = await mountSuspended(SearchPage)
    mounted = wrapper
    await flushPromises()
    await flushPromises()
    return wrapper
  }

  /** BE の開閉で正しく表示していること（食い違った応答の内容を出していない）。 */
  function expectDisplayedAs(wrapper: Awaited<ReturnType<typeof mountSuspended>>, view: ExtendedScopeView, requested: Requested) {
    const open = view === 'OPEN'
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').exists(), '表示している').toBe(true)
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').exists(), 'FILE のタブは開放中だけ').toBe(open)
    const effective = requested === 'FILE' && !open ? 'ALL' : requested
    if (effective === 'ALL') {
      expect(cardIds(wrapper)).toEqual(open ? ['global-search-result-FILE-2', 'global-search-result-TEAM-1'] : ['global-search-result-TEAM-1'])
      expect(wrapper.find('[data-testid="global-search-tab-ALL"]').text()).toContain(`(${TEAM_COUNT + (open ? FILE_COUNT : 0)})`)
    } else {
      expect(cardIds(wrapper)).toEqual([`global-search-result-${effective}-${effective === 'FILE' ? 20 : 10}`])
      expect(wrapper.find(`[data-testid="global-search-tab-${effective}"]`).attributes('aria-selected')).toBe('true')
      expect(wrapper.find('[data-testid="global-search-tab-ALL"]').text()).toContain(`(${TEAM_COUNT + (open ? FILE_COUNT : 0)})`)
    }
    if (!open) expect(wrapper.text(), '閉鎖中に「ファイル」を出さない').not.toMatch(/ファイル/)
    expect(notifyError).not.toHaveBeenCalled()
  }

  it.each(CASES)('$name: 食い違いは捨てて公開フラグを取り直し、BE の開閉で検索し直して表示する', async ({ closure, view, requested }) => {
    const wrapper = await mountWith(closure, view, requested)
    expect(refresh).toHaveBeenCalledTimes(matches(closure, view) ? 0 : 1)
    expect(useFeatureFlagStore().closureState).toBe(matches(closure, view) ? closure : view === 'OPEN' ? 'open' : 'closed')
    expectDisplayedAs(wrapper, view, requested)
    // 求めた種別は URL に保つ（閉鎖中の type=FILE も消さない）
    expect({ ...route.query }).toEqual(requested === 'ALL' ? { q: '資料' } : { q: '資料', type: requested })
  })

  it.each(CASES.filter(c => !matches(c.closure, c.view)))(
    '$name: 公開フラグの取り直しに失敗したとき、食い違いが続けば回数を限って失敗を知らせ、何も表示しない',
    async ({ closure, view, requested }) => {
      refreshOutcome = 'fail'
      const wrapper = await mountWith(closure, view, requested)
      expect(useFeatureFlagStore().closureState).toBe('unknown')
      if (view === 'CLOSED') {
        // 未取得は閉鎖側なので CLOSED と一致する。閉鎖側で表示する
        expectDisplayedAs(wrapper, 'CLOSED', requested)
      } else {
        expect(wrapper.find('[data-testid="global-search-tab-ALL"]').exists(), '食い違った応答を表示しない').toBe(false)
        expect(cardIds(wrapper)).toEqual([])
        expect(notifyError).toHaveBeenCalledTimes(1)
        // 取り直しは 1 回まで（無限に検索し直さない）
        expect(refresh.mock.calls.length).toBeLessThanOrEqual(2)
        expect(searchWithView.mock.calls.length).toBeLessThanOrEqual(4)
      }
    },
  )

  it('表示中に BE だけが閉鎖へ変わった: 次の検索（種別タブ）の CLOSED 応答で取り直し、「ファイル (0)」も古い件数も出さない', async () => {
    const wrapper = await mountWith('open', 'OPEN', 'ALL')
    expectDisplayedAs(wrapper, 'OPEN', 'ALL')
    backend = 'CLOSED'
    await wrapper.find('[data-testid="global-search-tab-FILE"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(refresh).toHaveBeenCalledTimes(1)
    expect(useFeatureFlagStore().closureState).toBe('closed')
    expectDisplayedAs(wrapper, 'CLOSED', 'FILE')
    expect({ ...route.query }).toEqual({ q: '資料', type: 'FILE' })
  })

  it('表示中に BE だけが閉鎖へ変わった: 同じ鍵の送信（全種別）でも CLOSED 応答で取り直し、開放中の件数を使い回さない', async () => {
    const wrapper = await mountWith('open', 'OPEN', 'TEAM')
    expectDisplayedAs(wrapper, 'OPEN', 'TEAM')
    backend = 'CLOSED'
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    await flushPromises()
    expect(refresh).toHaveBeenCalledTimes(1)
    expectDisplayedAs(wrapper, 'CLOSED', 'TEAM')
  })

  it('応答に表示版が無い（契約違反）ときは表示せず失敗を知らせる', async () => {
    searchWithView.mockImplementation((params: SearchParams) =>
      Promise.resolve({ data: respond(params, 'OPEN'), view: null as unknown as ExtendedScopeView }))
    const wrapper = await mountWith('open', 'OPEN', 'ALL')
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').exists()).toBe(false)
    expect(notifyError).toHaveBeenCalledTimes(1)
    searchWithView.mockImplementation((params: SearchParams) =>
      Promise.resolve({ data: respond(params, backend), view: backend }))
  })
})
