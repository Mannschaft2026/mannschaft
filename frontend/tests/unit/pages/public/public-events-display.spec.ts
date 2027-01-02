// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref, Suspense, type Component } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import PublicOrganizationPage from '~/pages/public/organizations/[slug]/index.vue'
import PublicTeamPage from '~/pages/public/teams/[slug]/index.vue'

/**
 * 公開チーム・組織ページの「行事」タブの中身と出す条件（CMP-270101-1415・CMP-261217-0023）。
 *
 *   PE-1 題名・会場（名前と住所）・説明・開催日を、BE の応答項目（title / venueName / venueAddress / summary / startAt）から出す
 *   PE-2 日付・会場・説明が無い（null・欠落）ときは、その欄を出さない
 *   PE-3 開催日: 同日は単日、複数日は範囲。時刻つきは利用者のタイムゾーン、終日は暦日のまま（終了は排他的）
 *   PE-4 チームの行事タブは publicEventsEnabled、タイムラインタブは timelinePostsPublic だけで決まる
 */
const mocks = vi.hoisted(() => ({
  events: vi.fn(),
  timeline: vi.fn(),
  settings: { timelinePostsPublic: false, publicEventsEnabled: true },
}))

const pageOf = (content: unknown[]) => ({ content, totalElements: content.length, totalPages: 1, number: 0, size: 20 })

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'sample' }, query: {}, path: '/public' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useSeoMeta', () => () => undefined)
mockNuxtImport('useSeoPublicPage', () => () => ({ canonicalUrl: ref('https://example.test/x') }))
mockNuxtImport('usePublicApi', () => () => {
  const entity = async () => ({ name: 'n', slug: 'sample', ...mocks.settings })
  const empty = async () => pageOf([])
  return {
    fetchPublicOrganization: entity,
    fetchPublicOrganizationPosts: empty,
    fetchPublicOrgTimelinePosts: mocks.timeline,
    fetchPublicOrgEvents: mocks.events,
    fetchPublicTeam: entity,
    fetchPublicTeamPosts: empty,
    fetchPublicTeamTimelinePosts: mocks.timeline,
    fetchPublicTeamEvents: mocks.events,
  }
})
mockNuxtImport('useActivityPublicApi', () => () => ({
  fetchPublicOrgActivities: async () => [],
  fetchPublicTeamActivities: async () => [],
}))
// 公開組織ページの大会タブ用（タブを開くまで呼ばれない）
mockNuxtImport('useTournamentBase', () => () => ({ getPublicTournaments: async () => ({ data: [] }) }))
mockNuxtImport('useFaqApi', () => () => ({
  fetchPublicOrgFaqs: async () => [],
  fetchPublicTeamFaqs: async () => [],
}))
mockNuxtImport('useAsyncData', () => async (_key: string, fn: () => Promise<unknown>) => ({
  data: ref(await fn()), error: ref(null), refresh: vi.fn(),
}))

const slotOnly = { template: '<div><slot /></div>' }
const stubs = {
  PublicTeamHeader: true, PublicOrganizationHeader: true, PublicPostCard: true, LoginCtaCard: true, Button: true,
  Tabs: slotOnly, TabList: slotOnly, TabPanels: slotOnly,
  Tab: { props: ['value'], template: '<button :data-tab="value"><slot /></button>' },
  TabPanel: { props: ['value'], template: '<div :data-panel="value"><slot /></div>' },
}

async function render(page: Component) {
  const Host = defineComponent({ setup: () => () => h(Suspense, null, { default: () => h(page) }) })
  const w = mount(Host, { global: { stubs } })
  await flushPromises()
  return w
}

async function renderEvent(page: Component, event: Record<string, unknown>) {
  mocks.events.mockResolvedValue(pageOf([{ id: 1, title: '夏合宿', ...event }]))
  const w = await render(page)
  return w.get('[data-testid="public-event-item"]')
}

const pages: Array<[string, Component]> = [
  ['公開チームページ', PublicTeamPage],
  ['公開組織ページ', PublicOrganizationPage],
]

beforeEach(() => {
  setActivePinia(createPinia())
  useFeatureFlagStore().closureState = 'open'
  mocks.settings = { timelinePostsPublic: false, publicEventsEnabled: true }
  mocks.events.mockReset().mockResolvedValue(pageOf([]))
  mocks.timeline.mockReset().mockResolvedValue(pageOf([]))
})

describe.each(pages)('%s の行事タブの中身', (_name, page) => {
  it('PE-1 題名・会場名・住所・説明・開催日を出す', async () => {
    const item = await renderEvent(page, {
      venueName: '市民体育館', venueAddress: '千代田区1-1', summary: '3日間の合宿です',
      startAt: '2027-02-10T09:00:00+09:00', endAt: '2027-02-10T17:00:00+09:00', allDay: false,
    })
    expect(item.get('h3').text()).toBe('夏合宿')
    expect(item.get('[data-testid="public-event-venue"]').text()).toBe('市民体育館')
    expect(item.get('[data-testid="public-event-address"]').text()).toBe('千代田区1-1')
    expect(item.get('[data-testid="public-event-summary"]').text()).toBe('3日間の合宿です')
    expect(item.get('[data-testid="public-event-date"]').text()).toBe('2027/02/10')
  })

  it.each([
    ['null', { startAt: null, endAt: null, allDay: null, venueName: null, venueAddress: null, summary: null }],
    ['項目の欠落', {}],
  ])('PE-2 日時・会場・説明が無い（%s）ときは題名だけを出し、空の欄を出さない', async (_label, event) => {
    const item = await renderEvent(page, event)
    expect(item.text()).toBe('夏合宿')
    expect(item.findAll('span')).toHaveLength(0)
    expect(item.find('p').exists()).toBe(false)
  })

  it('PE-2 会場は住所だけでも出す', async () => {
    const item = await renderEvent(page, { venueAddress: '千代田区1-1' })
    expect(item.find('[data-testid="public-event-venue"]').exists()).toBe(false)
    expect(item.get('[data-testid="public-event-address"]').text()).toBe('千代田区1-1')
  })

  it.each([
    ['終了なし', 'Asia/Tokyo', false, '2027-02-10T09:00:00+09:00', null, '2027/02/10'],
    ['複数日', 'Asia/Tokyo', false, '2027-02-10T09:00:00+09:00', '2027-02-12T17:00:00+09:00', '2027/02/10 〜 2027/02/12'],
    ['翌日0時ちょうど終了は当日扱い', 'Asia/Tokyo', false, '2027-02-10T22:00:00+09:00', '2027-02-11T00:00:00+09:00', '2027/02/10'],
    ['時刻つきは利用者のタイムゾーン', 'America/New_York', false, '2027-02-10T09:00:00+09:00', '2027-02-10T17:00:00+09:00', '2027/02/09 〜 2027/02/10'],
    ['終日1日（終了は翌日0時）', 'Asia/Tokyo', true, '2027-02-10T00:00:00+09:00', '2027-02-11T00:00:00+09:00', '2027/02/10'],
    ['終日1日（終了は当日23:59:59）', 'Asia/Tokyo', true, '2027-02-10T00:00:00+09:00', '2027-02-10T23:59:59+09:00', '2027/02/10'],
    ['終日複数日・月またぎ', 'Asia/Tokyo', true, '2027-02-27T00:00:00+09:00', '2027-03-01T00:00:00+09:00', '2027/02/27 〜 2027/02/28'],
    ['終日はタイムゾーンでずらさない', 'America/New_York', true, '2027-02-10T00:00:00+09:00', '2027-02-12T00:00:00+09:00', '2027/02/10 〜 2027/02/11'],
    ['終日で開始と終了が同時刻', 'Asia/Tokyo', true, '2027-02-10T00:00:00+09:00', '2027-02-10T00:00:00+09:00', '2027/02/10'],
  ])('PE-3 開催日: %s', async (_label, timezone, allDay, startAt, endAt, expected) => {
    useAuthStore().user = { timezone } as ReturnType<typeof useAuthStore>['user']
    const item = await renderEvent(page, { allDay, startAt, endAt })
    expect(item.get('[data-testid="public-event-date"]').text()).toBe(expected)
  })
})

describe.each(pages)('%s のタブを出す条件', (_name, page) => {
  it('PE-4 行事だけ公開: 行事タブだけを出し、行事だけ取得する', async () => {
    const w = await render(page)
    expect(w.find('[data-tab="events"]').exists()).toBe(true)
    expect(w.find('[data-panel="events"]').exists()).toBe(true)
    expect(w.find('[data-tab="timeline"]').exists()).toBe(false)
    expect(mocks.events).toHaveBeenCalled()
    expect(mocks.timeline).not.toHaveBeenCalled()
  })

  it('PE-4 タイムラインだけ公開: タイムラインタブだけを出し、行事を取得しない', async () => {
    mocks.settings = { timelinePostsPublic: true, publicEventsEnabled: false }
    const w = await render(page)
    expect(w.find('[data-tab="timeline"]').exists()).toBe(true)
    expect(w.find('[data-tab="events"]').exists()).toBe(false)
    expect(w.find('[data-panel="events"]').exists()).toBe(false)
    expect(mocks.timeline).toHaveBeenCalled()
    expect(mocks.events).not.toHaveBeenCalled()
  })

  it.each(['closed', 'unknown'] as const)('PE-4 先行リリースの閉鎖中（%s）は行事を公開していても出さず、取得しない', async (state) => {
    useFeatureFlagStore().closureState = state
    const w = await render(page)
    expect(w.find('[data-tab="events"]').exists()).toBe(false)
    expect(mocks.events).not.toHaveBeenCalled()
  })
})
