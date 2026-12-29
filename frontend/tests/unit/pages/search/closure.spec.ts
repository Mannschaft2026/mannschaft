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
  useSearchApi: () => ({ search }),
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
