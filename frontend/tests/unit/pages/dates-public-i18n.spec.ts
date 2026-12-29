import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import LobbyPage from '~/pages/villages/[id]/lobby.vue'
import VillagesPage from '~/pages/villages/index.vue'
import RecruitmentFeedPage from '~/pages/me/recruitment-feed.vue'
import PublicUserPage from '~/pages/public/users/[id].vue'
import TeamPostPage from '~/pages/public/teams/[slug]/posts/[postId].vue'
import OrganizationPostPage from '~/pages/public/organizations/[slug]/posts/[postId].vue'
import { formatCalendarMonthDay, spacedRangeSeparator } from '~/utils/localDate'

/**
 * 日付の書式と直書きの文言（CMP-260905-2214）のうち、実機でデータを用意しにくい画面を API をモックして確かめる。
 * タイムライン・製品紹介・村の歳時記・シフト詳細は実機 spec（cmp-260905-2214-dates-public-i18n.real.spec.ts）で確かめる。
 */
const m = vi.hoisted(() => ({
  params: {} as Record<string, string>,
  jsonLd: undefined as undefined | (() => unknown),
  threads: vi.fn(), villages: vi.fn(), feed: vi.fn(), post: vi.fn(),
}))
mockNuxtImport('useRoute', () => () => ({ params: m.params, query: {}, path: '/' }))
mockNuxtImport('useSeoPublicPage', () => (opts: { jsonLd: () => unknown }) => {
  m.jsonLd = opts.jsonLd
  return { canonicalUrl: ref('https://example.test/x') }
})
mockNuxtImport('usePublicApi', () => () => ({
  fetchPublicTeamPostDetail: m.post,
  fetchPublicOrganizationPostDetail: m.post,
  fetchPublicUserProfile: () => Promise.resolve({ id: 1, displayName: 'N', avatarUrl: null, memberSince: '2024-03-31' }),
  fetchPublicUserPosts: () => Promise.resolve({
    content: [{ postId: 1, title: 'P', scopeType: 'TEAM', scopeId: '1', createdAt: '2026-05-31T09:00:00' }], totalElements: 1, totalPages: 1, number: 0, size: 20,
  }),
}))
mockNuxtImport('useRecruitmentApi', () => () => ({ getMyFeed: m.feed }))
// 起動プラグイン（extended-scope-closure）が実 API を呼ばないようにする
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: () => Promise.resolve([]), getAnonymousFlags: () => Promise.resolve([]),
}))
vi.mock('~/composables/useVillageApi', () => ({
  useVillageApi: () => ({
    getLobbyChannel: () => Promise.resolve({ chatChannelId: 1 }), listDailyThreads: m.threads,
    getDailyThread: () => Promise.resolve({ messages: [] }), searchVillages: m.villages,
  }),
}))
mockNuxtImport('useChatApi', () => () => ({ getMessages: () => Promise.resolve({ data: [] }), sendMessage: vi.fn(), subscribeChannel: vi.fn(), unsubscribeChannel: vi.fn() }))
vi.mock('~/composables/useVillageContext', () => ({
  useVillageContext: () => ({
    village: ref({ id: 'v1', name: 'V' }), perms: ref({ isMember: true, isAdmin: false, isHeadman: false, myRole: 'VILLAGER' }),
    currentUserId: ref(1), refresh: vi.fn(), myMembership: ref(null), openEditDialog: vi.fn(),
  }),
}))

let wrapper: VueWrapper | undefined
async function mount(component: Parameters<typeof mountSuspended>[0], params: Record<string, string> = {}) {
  m.params = params
  wrapper = await mountSuspended(component, { global: { stubs: { PublicPostDetail: true, PublicPostCommentSection: true } } })
  await flushPromises()
  return wrapper
}
const setLocale = async (code: string) => {
  await useNuxtApp().$i18n.setLocale(code as 'ja')
  await flushPromises()
}
const SLOW = 60_000 // 言語の切替はロケール一式を読み込むため、混んだ CI では既定の5秒を超える

beforeEach(async () => {
  clearNuxtData()
  m.jsonLd = undefined
  await setLocale('ja')
}, SLOW)
afterEach(() => wrapper?.unmount())

describe('日付の書式と直書きの文言', () => {
  it.each([
    ['ja', '5月22日'], ['en', 'May 22'], ['zh', '5月22日'], ['ko', '5월 22일'], ['es', '22 de mayo'], ['de', '22. Mai'],
  ])('月日を %s で表示する', (locale, expected) => {
    expect(formatCalendarMonthDay('2026-05-22', locale)).toBe(expected)
    expect(formatCalendarMonthDay('2026-02-30', locale)).toBe('')
    expect(spacedRangeSeparator(locale)).toBe(locale === 'ja' ? ' 〜 ' : ' – ')
  })

  it('村のロビー: 一昨日より前の会話の日付が、表示言語の切替に追従する', async () => {
    m.threads.mockResolvedValue({ threads: [{ threadDate: '2026-05-22', messageCount: 1 }] })
    await mount(LobbyPage, { id: 'v1' })
    expect(wrapper!.text()).toContain('5月22日')
    await setLocale('en')
    expect(wrapper!.text()).toContain('May 22')
    expect(wrapper!.text()).not.toContain('5月22日')
  }, SLOW)

  it('村の一覧: 名前が空の村の頭文字', async () => {
    m.villages.mockResolvedValue({ content: [{ id: 'v1', slug: 'v', name: '', type: 'COMMUNITY', memberCount: 0 }], totalElements: 1 })
    await mount(VillagesPage)
    expect(wrapper!.findAll('.p-avatar').map((a) => a.text())).toContain('村')
    await setLocale('en')
    expect(wrapper!.findAll('.p-avatar').map((a) => a.text())).toContain('V')
  }, SLOW)

  it('募集フィード: 掲載日時が、表示言語の切替に追従する', async () => {
    m.feed.mockResolvedValue({
      data: [{ id: 1, title: 'T', status: 'OPEN', participationType: 'INDIVIDUAL', visibility: 'PUBLIC', createdAt: '2026-05-02T09:05:00', startAt: '2026-05-03T09:00:00', capacity: 1, confirmedCount: 0 }],
    })
    await mount(RecruitmentFeedPage)
    expect(wrapper!.text()).toContain('2026年5月2日 09:05')
    await setLocale('en')
    expect(wrapper!.text()).toContain('May 2, 2026 09:05')
  }, SLOW)

  it('公開プロフィール: 参加した年月が、表示言語の切替に追従する', async () => {
    await mount(PublicUserPage, { id: '1' })
    expect(wrapper!.text()).toContain('2024年3月から参加')
    expect(wrapper!.text()).toContain('2026/05/31')
    await setLocale('en')
    expect(wrapper!.text()).toContain('Member since March 2024')
    expect(wrapper!.text()).toContain('05/31/2026')
  }, SLOW)

  it.each([['チーム', TeamPostPage], ['組織', OrganizationPostPage]] as const)('公開投稿（%s）: 投稿者名が無いときの構造化データ', async (_, page) => {
    m.post.mockResolvedValue({
      id: 1, title: 'T', bodyHtml: '', publishedAt: '2026-05-01T00:00:00Z', author: null, scope: { scopeName: 'S', type: 'TEAM', id: 1 },
    })
    await mount(page, { slug: '1', postId: '1' })
    expect(m.jsonLd!()).toMatchObject({ author: { name: '投稿者' } })
    await setLocale('en')
    expect(m.jsonLd!()).toMatchObject({ author: { name: 'Author' } })
  }, SLOW)
})
