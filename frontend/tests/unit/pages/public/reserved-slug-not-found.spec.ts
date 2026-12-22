// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, onErrorCaptured, Suspense, type Component } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import PublicOrganizationPage from '~/pages/public/organizations/[slug]/index.vue'
import PublicTeamPage from '~/pages/public/teams/[slug]/index.vue'
import PublicOrganizationPostPage from '~/pages/public/organizations/[slug]/posts/[postId].vue'
import PublicTeamPostPage from '~/pages/public/teams/[slug]/posts/[postId].vue'

/**
 * CMP-261010-1813 公開組織／公開チームページの予約語 slug を 404 にする。
 *
 *   RS-1 予約語 slug（search 等）で公開組織ページを開くと、公開 API を呼ばずに 404 を投げる
 *        （GET /api/v1/public/organizations/search は検索一覧を 200 で返すため、呼ぶと空の組織ページとして描画される）
 *   RS-2 公開チームページも同様（/api/v1/public/teams/search と衝突）
 *   RS-3 公開投稿詳細（組織・チーム）も予約語 slug は API を呼ばずに 404
 *   RS-4 大文字混じり（SEARCH）も予約語として扱う（BE SlugValidator.isReserved は小文字化して判定）
 */
const mocks = vi.hoisted(() => ({
  params: {} as Record<string, string>,
  api: vi.fn(async () => ({})),
  asyncData: vi.fn(),
}))

mockNuxtImport('useRoute', () => () => ({ params: mocks.params, query: {}, path: '/public' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('usePublicApi', () => () => ({
  fetchPublicOrganization: mocks.api,
  fetchPublicOrganizationPosts: mocks.api,
  fetchPublicOrgTimelinePosts: mocks.api,
  fetchPublicOrgEvents: mocks.api,
  fetchPublicTeam: mocks.api,
  fetchPublicTeamPosts: mocks.api,
  fetchPublicTeamTimelinePosts: mocks.api,
  fetchPublicTeamEvents: mocks.api,
  fetchPublicOrganizationPostDetail: mocks.api,
  fetchPublicTeamPostDetail: mocks.api,
}))
mockNuxtImport('useActivityPublicApi', () => () => ({
  fetchPublicOrgActivities: mocks.api,
  fetchPublicTeamActivities: mocks.api,
}))
mockNuxtImport('useFaqApi', () => () => ({
  fetchPublicOrgFaqs: mocks.api,
  fetchPublicTeamFaqs: mocks.api,
}))
mockNuxtImport('useAsyncData', () => mocks.asyncData)

async function mountAndCaptureError(page: Component): Promise<{ statusCode?: number } | null> {
  let captured: { statusCode?: number } | null = null
  const Host = defineComponent({
    setup() {
      onErrorCaptured((e) => {
        captured = e as { statusCode?: number }
        return false
      })
      return () => h(Suspense, null, { default: () => h(page) })
    },
  })
  mount(Host)
  await flushPromises()
  return captured
}

describe('公開ページの予約語 slug（CMP-261010-1813）', () => {
  beforeEach(() => {
    mocks.api.mockClear()
    mocks.asyncData.mockReset()
    // 予約語判定より先に取得へ進んでしまった場合は「組織／チームが取れた」ように振る舞わせ、
    // 404 にならないことで red になるようにする（実バグの再現: search 一覧を組織として描画）。
    mocks.asyncData.mockImplementation(async (_key: string, fn: () => Promise<unknown>) => {
      await fn()
      return { data: { value: { name: 'x' } }, error: { value: null }, refresh: vi.fn() }
    })
  })

  const cases: Array<[string, Component, Record<string, string>]> = [
    ['RS-1 公開組織ページ', PublicOrganizationPage, { slug: 'search' }],
    ['RS-1 予約語 new（公開組織ページ）', PublicOrganizationPage, { slug: 'new' }],
    ['RS-2 公開チームページ', PublicTeamPage, { slug: 'search' }],
    ['RS-3 公開組織投稿詳細', PublicOrganizationPostPage, { slug: 'search', postId: '1' }],
    ['RS-3 公開チーム投稿詳細', PublicTeamPostPage, { slug: 'search', postId: '1' }],
    ['RS-4 大文字の予約語（公開組織ページ）', PublicOrganizationPage, { slug: 'SEARCH' }],
  ]

  it.each(cases)('%s: 公開 API を呼ばずに 404 を投げる', async (_label, page, params) => {
    mocks.params = params
    const error = await mountAndCaptureError(page)
    expect(error?.statusCode).toBe(404)
    expect(mocks.api).not.toHaveBeenCalled()
    expect(mocks.asyncData).not.toHaveBeenCalled()
  })
})
