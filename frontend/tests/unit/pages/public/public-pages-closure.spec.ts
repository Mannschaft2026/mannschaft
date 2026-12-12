// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref, Suspense, watch, type Component } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import PublicOrganizationPage from '~/pages/public/organizations/[slug]/index.vue'
import PublicTeamPage from '~/pages/public/teams/[slug]/index.vue'

/**
 * 先行リリース A4-2（CMP-261201-2347）公開チーム・組織ページの閉鎖中の出し分け。
 *
 *   PP-1 閉鎖中（closed）: 公開イベントのタブ・FAQ 節・FAQPage JSON-LD を出さず、公開 events / faqs API を呼ばない（AC-5/7）
 *   PP-2 未取得・取得失敗（unknown）: 閉鎖中と同じく隠す（fail-closed。AC-4）。実 store の closureState を使う
 *   PP-4 unknown → open に変わったら取り直して表示する（watch の配線）
 *   PP-3 開放中（open）: 従来どおりイベントのタブ・FAQ 節・FAQPage JSON-LD を出し、API を呼ぶ（AC-2）
 */
const mocks = vi.hoisted(() => ({
  events: vi.fn(),
  faqs: vi.fn(),
  jsonLd: { value: undefined as unknown },
  params: { slug: 'sample' } as Record<string, string>,
}))

mockNuxtImport('useRoute', () => () => ({ params: mocks.params, query: {}, path: '/public' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useSeoMeta', () => () => undefined)
mockNuxtImport('useSeoPublicPage', () => (opts: { jsonLd: (ctx: unknown) => unknown }) => {
  mocks.jsonLd.value = opts.jsonLd({ canonicalUrl: 'https://example.test/x', baseUrl: 'https://example.test' })
  return { canonicalUrl: ref('https://example.test/x') }
})
mockNuxtImport('usePublicApi', () => () => {
  const empty = async () => ({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 20 })
  const entity = async () => ({
    name: 'n', slug: 'sample', timelinePostsPublic: true, publicEventsEnabled: true,
  })
  return {
    fetchPublicOrganization: entity,
    fetchPublicOrganizationPosts: empty,
    fetchPublicOrgTimelinePosts: empty,
    fetchPublicOrgEvents: mocks.events,
    fetchPublicTeam: entity,
    fetchPublicTeamPosts: empty,
    fetchPublicTeamTimelinePosts: empty,
    fetchPublicTeamEvents: mocks.events,
  }
})
mockNuxtImport('useActivityPublicApi', () => () => ({
  fetchPublicOrgActivities: async () => [],
  fetchPublicTeamActivities: async () => [],
}))
mockNuxtImport('useFaqApi', () => () => ({
  fetchPublicOrgFaqs: mocks.faqs,
  fetchPublicTeamFaqs: mocks.faqs,
}))
mockNuxtImport('useAsyncData', () => async (_key: string, fn: () => Promise<unknown>, opts?: { default?: () => unknown, watch?: unknown[] }) => {
  const data = ref(opts?.default ? opts.default() : null)
  data.value = await fn()
  // watch に積まれた ref が変わったら取り直す（本物の useAsyncData と同じ。unknown→open の配線の回帰検出用）
  if (opts?.watch?.length) watch(opts.watch as never, async () => { data.value = await fn() })
  return { data, error: ref(null), refresh: vi.fn() }
})

const stubs = {
  PublicTeamHeader: true, PublicOrgHeader: true, PublicOrganizationHeader: true, PublicPostCard: true, LoginCtaCard: true,
  Tabs: { template: '<div><slot /></div>' },
  TabList: { template: '<div><slot /></div>' },
  Tab: { props: ['value'], template: '<button :data-tab="value"><slot /></button>' },
  TabPanels: { template: '<div><slot /></div>' },
  TabPanel: { props: ['value'], template: '<div :data-panel="value"><slot /></div>' },
  Accordion: { template: '<div><slot /></div>' },
  AccordionPanel: { template: '<div><slot /></div>' },
  AccordionHeader: { template: '<div><slot /></div>' },
  AccordionContent: { template: '<div><slot /></div>' },
  Button: true,
}

async function render(page: Component) {
  const Host = defineComponent({ setup: () => () => h(Suspense, null, { default: () => h(page) }) })
  const w = mount(Host, { global: { stubs } })
  await flushPromises()
  return w
}

function hasFaqPage(): boolean {
  const graph = (mocks.jsonLd.value as { '@graph'?: Array<{ '@type': string }> } | undefined)?.['@graph'] ?? []
  return graph.some(n => n['@type'] === 'FAQPage')
}

const pages: Array<[string, Component]> = [
  ['公開チームページ', PublicTeamPage],
  ['公開組織ページ', PublicOrganizationPage],
]

describe('公開ページの閉鎖中の出し分け（先行リリース A4-2）', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    mocks.events.mockReset()
    mocks.faqs.mockReset()
    mocks.events.mockResolvedValue({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 20 })
    mocks.faqs.mockResolvedValue([{ questionKey: null, questionText: 'Q', answer: 'A' }])
    mocks.jsonLd.value = undefined
  })

  describe.each(pages)('%s', (_name, page) => {
    // 実 store の closureState を使う（composable を mock しない）。閉鎖中も未取得も `open` 以外は隠す（fail-closed）
    it.each([['PP-1 閉鎖中', 'closed'], ['PP-2 未取得・取得失敗', 'unknown']] as const)('%s: イベントのタブ・FAQ 節・FAQPage を出さず API を呼ばない', async (_l, state) => {
      useFeatureFlagStore().closureState = state
      const w = await render(page)
      expect(w.find('[data-tab="events"]').exists()).toBe(false)
      expect(w.find('[data-testid="public-events-section"]').exists()).toBe(false)
      expect(w.find('[data-testid="public-faq-section"]').exists()).toBe(false)
      expect(hasFaqPage()).toBe(false)
      expect(mocks.events).not.toHaveBeenCalled()
      expect(mocks.faqs).not.toHaveBeenCalled()
      // ページ自体（投稿タブ）は出る（200 のまま）
      expect(w.find('[data-tab="posts"]').exists()).toBe(true)
    })

    it('PP-4 unknown から open に変わったら取り直して表示する', async () => {
      const store = useFeatureFlagStore()
      store.closureState = 'unknown'
      const w = await render(page)
      expect(mocks.faqs).not.toHaveBeenCalled()
      store.closureState = 'open'
      await flushPromises()
      expect(mocks.faqs).toHaveBeenCalled()
      expect(mocks.events).toHaveBeenCalled()
      expect(w.find('[data-tab="events"]').exists()).toBe(true)
      expect(w.find('[data-testid="public-faq-section"]').exists()).toBe(true)
    })

    it('PP-3 開放中: 従来どおり出し、API を呼ぶ', async () => {
      useFeatureFlagStore().closureState = 'open'
      const w = await render(page)
      expect(w.find('[data-tab="events"]').exists()).toBe(true)
      expect(w.find('[data-testid="public-events-section"]').exists()).toBe(true)
      expect(w.find('[data-testid="public-faq-section"]').exists()).toBe(true)
      expect(hasFaqPage()).toBe(true)
      expect(mocks.events).toHaveBeenCalled()
      expect(mocks.faqs).toHaveBeenCalled()
    })
  })
})
