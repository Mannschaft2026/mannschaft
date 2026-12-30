import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import SearchPage from '~/pages/search/index.vue'
import type { SearchResponse, SearchResult } from '~/types/search'

/**
 * 陣 A4-7 T14（CMP-261217-2355）: 横断検索の範囲外の種別（FILE＝ファイル共有）を、閉鎖中・閉鎖状態の未取得（取得失敗を含む）
 * では種別タブ・結果カード・タイムアウトの警告に出さない。開放中（closureState が open）だけ従来どおり出す。
 * BE も閉鎖中は FILE を返さない（GlobalSearchFileVisibilityIT の ExtendedScopeClosure）が、FE は BE の開閉を確かめられない
 * ので、FE が持つ種別の一覧は FE の閉鎖判定で出し分ける。
 */

const search = vi.fn()
const route = { params: {}, query: {} as Record<string, string> }

vi.mock('~/composables/useSearchApi', () => ({
  useSearchApi: () => ({
    search,
    // 表示版は要求した時点の画面の開閉と同じ（BE と FE の開閉が一致する場合。食い違いは view-sync.spec.ts）
    searchWithView: (params: unknown) => {
      const view = useFeatureFlagStore().closureState === 'open' ? 'OPEN' : 'CLOSED'
      return Promise.resolve(search(params)).then((data: unknown) => ({ data, view }))
    },
  }),
}))
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), warn: vi.fn(), success: vi.fn(), info: vi.fn() }))

const { useFeatureFlagStore } = await import('~/stores/featureFlags')

function hit(type: SearchResult['type'], id: number): SearchResult {
  return {
    type,
    id,
    title: `${type}${id}`,
    snippet: null,
    highlights: {},
    relevance: null,
    author: null,
    scope: null,
    createdAt: '2026-11-17T09:00:00',
    url: null,
    actions: [],
  }
}

/** BE が開放中に返す形（FILE を含む）。FE の閉鎖判定だけで出し分けることを確かめるため、閉鎖の場合もこれを返す。 */
const OVERVIEW: SearchResponse = {
  data: {
    results: [hit('TEAM', 1), hit('FILE', 2)],
    typeCounts: { POST: 0, MESSAGE: 0, THREAD: 0, ARTICLE: 0, FILE: 3, USER: 0, TEAM: 4, ORGANIZATION: 0, ACTIVITY: 0 },
    query: '資料',
    timedOutTypes: ['FILE'],
    zeroResultsHelp: null,
  },
  meta: { viewMode: 'OVERVIEW', total: 7, page: 0, size: 5, totalPages: 0 },
}

async function mountPage() {
  const wrapper = await mountSuspended(SearchPage)
  await flushPromises()
  return wrapper
}

describe('pages/search/index.vue — 範囲外の種別（FILE）の閉鎖', () => {
  beforeEach(() => {
    search.mockReset().mockResolvedValue(OVERVIEW)
    vi.spyOn(useRouter(), 'replace').mockResolvedValue(undefined)
    route.query = { q: '資料' }
  })

  it.each(['closed', 'unknown'] as const)('閉鎖状態 %s: FILE の種別タブ・結果カード・タイムアウトの種別名を出さず、すべての件数にも数えない', async (state) => {
    useFeatureFlagStore().closureState = state
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-result-FILE-2"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-result-TEAM-1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').text()).toContain('(4)')
    expect(wrapper.find('[data-testid="global-search-timeout"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(useNuxtApp().$i18n.t('globalSearch.types.FILE'))
  })

  it.each(['closed', 'unknown'] as const)('閉鎖状態 %s: URL の type=FILE は無視し、全種別で検索する', async (state) => {
    useFeatureFlagStore().closureState = state
    route.query = { q: '資料', type: 'FILE' }
    const wrapper = await mountPage()
    expect(search).toHaveBeenCalledWith({ q: '資料', types: undefined, page: undefined, size: undefined })
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').exists()).toBe(false)
  })

  it('開放中: FILE の種別タブ・結果カード・タイムアウトの警告を出し、件数に数える', async () => {
    useFeatureFlagStore().closureState = 'open'
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').text()).toContain('(3)')
    expect(wrapper.find('[data-testid="global-search-result-FILE-2"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').text()).toContain('(7)')
    expect(wrapper.find('[data-testid="global-search-timeout"]').exists()).toBe(true)
  })

  it('開放中: URL の type=FILE は FILE の詳細ビューで検索する', async () => {
    useFeatureFlagStore().closureState = 'open'
    route.query = { q: '資料', type: 'FILE' }
    await mountPage()
    expect(search).toHaveBeenCalledWith({ q: '資料', types: ['FILE'], page: 0, size: 20 })
  })
})

/** FILE の詳細ビューの応答（開放中に BE が返す形）。 */
const FILE_DETAIL: SearchResponse = {
  data: {
    results: [hit('FILE', 9)],
    typeCounts: { FILE: 45 },
    query: '資料',
    timedOutTypes: [],
    zeroResultsHelp: null,
  },
  meta: { viewMode: 'DETAIL', total: 45, page: 0, size: 20, totalPages: 3 },
}

type State = 'open' | 'closed' | 'unknown'

/**
 * 「URL の要求種別」と「実際に使える種別」を分ける（Codex 検分 P2-1・P2-2）。実効の種別は閉鎖状態と URL から常に導き、
 * 閉鎖状態が変わったら、実効の種別が変わる場合だけ検索し直す。URL の type は利用者の要求として保ち、閉鎖状態では
 * 書き換えない（閉鎖中・未取得でも type=FILE を消さない）。
 */
describe('pages/search/index.vue — 閉鎖状態の遷移と URL の type', () => {
  let replace: ReturnType<typeof vi.fn>

  beforeEach(() => {
    search.mockReset().mockImplementation(async (params: { types?: string[] }) =>
      params.types?.includes('FILE') ? FILE_DETAIL : OVERVIEW)
    replace = vi.spyOn(useRouter(), 'replace').mockResolvedValue(undefined) as unknown as ReturnType<typeof vi.fn>
    replace.mockClear()
  })

  /** 画面が URL へ書き戻した値（試験基盤のルート初期化 `'/'` は除く）。 */
  function writtenQueries(): unknown[] {
    const written = replace.mock.calls.map(call => call[0]).filter(arg => typeof arg === 'object')
    expect(written.length).toBeGreaterThan(0)
    return written
  }

  const OVERVIEW_CALL = { q: '資料', types: undefined, page: undefined, size: undefined }
  const FILE_CALL = { q: '資料', types: ['FILE'], page: 0, size: 20 }
  const TRANSITIONS: Array<[State, State]> = [['unknown', 'open'], ['unknown', 'closed'], ['open', 'closed'], ['closed', 'open']]

  /**
   * FILE の詳細で表示している。検索語が変わった詳細ビューは件数用の概要も同時に取る（既存仕様）ので、
   * `since` 以降の呼び出しに FILE の詳細が含まれることで確かめる。
   */
  function expectFileDetail(wrapper: Awaited<ReturnType<typeof mountPage>>, since = 0) {
    expect(search.mock.calls.slice(since).map(call => call[0])).toContainEqual(FILE_CALL)
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').attributes('aria-selected')).toBe('true')
    expect(wrapper.find('[data-testid="global-search-result-FILE-9"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="global-search-paginator"]').exists()).toBe(true)
  }

  function expectOverviewWithoutFile(wrapper: Awaited<ReturnType<typeof mountPage>>) {
    expect(search).toHaveBeenLastCalledWith(OVERVIEW_CALL)
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').attributes('aria-selected')).toBe('true')
    expect(wrapper.find('[data-testid="global-search-result-FILE-9"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-result-TEAM-1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="global-search-paginator"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-empty"]').exists()).toBe(false)
  }

  it.each(TRANSITIONS)('URL に type=FILE: %s → %s で実効の種別を導き直し、URL の type=FILE は消さない', async (from, to) => {
    useFeatureFlagStore().closureState = from
    route.query = { q: '資料', type: 'FILE' }
    const wrapper = await mountPage()
    if (from === 'open') expectFileDetail(wrapper)
    else expectOverviewWithoutFile(wrapper)

    const before = search.mock.calls.length
    useFeatureFlagStore().closureState = to
    await flushPromises()
    if (to === 'open') expectFileDetail(wrapper, before)
    else expectOverviewWithoutFile(wrapper)
    // 検索するたびに URL へ書き戻すのは利用者の要求（type=FILE）。閉鎖状態では書き換えない
    for (const written of writtenQueries()) {
      expect(written).toEqual({ query: { q: '資料', type: 'FILE' } })
    }
  })

  it.each(TRANSITIONS)('URL に type 無し: %s → %s では概要のまま（検索し直さない）。FILE のタブは開放中だけ', async (from, to) => {
    useFeatureFlagStore().closureState = from
    route.query = { q: '資料' }
    const wrapper = await mountPage()
    expect(search).toHaveBeenCalledTimes(1)

    useFeatureFlagStore().closureState = to
    await flushPromises()
    expect(search).toHaveBeenCalledTimes(1)
    expect(search).toHaveBeenLastCalledWith(OVERVIEW_CALL)
    expect(wrapper.find('[data-testid="global-search-tab-FILE"]').exists()).toBe(to === 'open')
    expect(wrapper.find('[data-testid="global-search-result-FILE-2"]').exists()).toBe(to === 'open')
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').text()).toContain(to === 'open' ? '(7)' : '(4)')
    for (const written of writtenQueries()) {
      expect(written).toEqual({ query: { q: '資料' } })
    }
  })

  it.each(['closed', 'unknown'] as const)('開放中の FILE 検索の応答待ちに %s へ変わったら、その応答は捨てて概要に切り替える', async (to) => {
    let resolveFile: (value: SearchResponse) => void = () => {}
    search.mockImplementation((params: { types?: string[] }) => params.types?.includes('FILE')
      ? new Promise<SearchResponse>((resolve) => { resolveFile = resolve })
      : Promise.resolve(OVERVIEW))
    useFeatureFlagStore().closureState = 'open'
    route.query = { q: '資料', type: 'FILE' }
    const wrapper = await mountSuspended(SearchPage)
    await flushPromises()
    expect(search).toHaveBeenCalledWith(FILE_CALL)

    useFeatureFlagStore().closureState = to
    await flushPromises()
    resolveFile(FILE_DETAIL)
    await flushPromises()
    expectOverviewWithoutFile(wrapper)
  })

  it.each(['closed', 'unknown'] as const)('FILE の詳細表示中に %s へ変わったら、ページ送りの状態も概要に揃え、以後の操作で FILE を送らない', async (to) => {
    useFeatureFlagStore().closureState = 'open'
    route.query = { q: '資料', type: 'FILE' }
    const wrapper = await mountPage()
    expectFileDetail(wrapper)

    useFeatureFlagStore().closureState = to
    await flushPromises()
    expectOverviewWithoutFile(wrapper)

    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(search).toHaveBeenLastCalledWith(OVERVIEW_CALL)
  })
})

/**
 * 実効の種別が変わって検索し直すときは、前の種別の結果・件数・ページ送り・件数を取った検索語をまとめて捨てる
 * （Codex 検分 2 回目 P2-2）。再検索中・再検索の失敗時に古い件数をタブに出さず、閉鎖→開放でも件数を取り直す。
 */
describe('pages/search/index.vue — 閉鎖状態の遷移で件数も捨てる', () => {
  beforeEach(() => {
    vi.spyOn(useRouter(), 'replace').mockResolvedValue(undefined)
    route.query = { q: '資料', type: 'FILE' }
  })

  const OVERVIEW_CALL = { q: '資料', types: undefined, page: undefined, size: undefined }
  const FILE_CALL = { q: '資料', types: ['FILE'], page: 0, size: 20 }

  it('FILE の詳細（開放中）→ 閉鎖: 概要の再検索中は前の件数のタブを出さない', async () => {
    useFeatureFlagStore().closureState = 'open'
    search.mockReset().mockImplementation(async (params: { types?: string[] }) =>
      params.types?.includes('FILE') ? FILE_DETAIL : OVERVIEW)
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="global-search-tab-TEAM"]').text()).toContain('(4)')

    search.mockImplementation(() => new Promise<SearchResponse>(() => {}))
    useFeatureFlagStore().closureState = 'closed'
    await flushPromises()
    expect(search).toHaveBeenLastCalledWith(OVERVIEW_CALL)
    expect(wrapper.find('[data-testid="global-search-tab-TEAM"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').exists()).toBe(false)
  })

  it('FILE の詳細（開放中）→ 閉鎖: 概要の再検索が失敗したら、空の結果と前の件数を並べて出さない', async () => {
    useFeatureFlagStore().closureState = 'open'
    search.mockReset().mockImplementation(async (params: { types?: string[] }) =>
      params.types?.includes('FILE') ? FILE_DETAIL : OVERVIEW)
    const wrapper = await mountPage()

    search.mockRejectedValue(new Error('500'))
    useFeatureFlagStore().closureState = 'closed'
    await flushPromises()
    expect(wrapper.find('[data-testid="global-search-tab-TEAM"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-tab-ALL"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-empty"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="global-search-result-FILE-9"]').exists()).toBe(false)
  })

  it('閉鎖中の概要 → 開放: FILE の詳細に加えて、同じ語の概要の件数も取り直す', async () => {
    useFeatureFlagStore().closureState = 'closed'
    search.mockReset().mockImplementation(async (params: { types?: string[] }) =>
      params.types?.includes('FILE') ? FILE_DETAIL : OVERVIEW)
    const wrapper = await mountPage()
    expect(search).toHaveBeenCalledTimes(1)
    const before = search.mock.calls.length

    useFeatureFlagStore().closureState = 'open'
    await flushPromises()
    const calls = search.mock.calls.slice(before).map(call => call[0])
    expect(calls).toContainEqual(FILE_CALL)
    expect(calls).toContainEqual(OVERVIEW_CALL)
    expect(wrapper.find('[data-testid="global-search-tab-TEAM"]').text()).toContain('(4)')
  })
})
