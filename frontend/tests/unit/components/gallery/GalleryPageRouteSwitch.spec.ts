/**
 * 試練 SG2（CMP-261217-2357 G2）: 親ページが slug を固定値で持つと、同じページインスタンスが再利用されて
 * ルートが変わっても子が取り直さない。ルートの slug を切り替えて、取り直すことを確かめる。
 * あわせて見出し「ギャラリー」を直書きにしない（i18n）。
 */
import { reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamGalleryPage from '~/pages/teams/[slug]/gallery.vue'
import OrgGalleryPage from '~/pages/organizations/[slug]/gallery.vue'
import enMessages from '~/locales/en/common.json'

const { getAlbums, resolveScopeNumericId, route } = vi.hoisted(() => ({
  getAlbums: vi.fn(),
  resolveScopeNumericId: vi.fn(),
  route: { params: { slug: 'alpha' } } as { params: { slug: string } },
}))
const reactiveRoute = reactive(route)
mockNuxtImport('useRoute', () => () => reactiveRoute)
mockNuxtImport('useGalleryApi', () => () => ({ getAlbums }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId }))

const i18n = createI18n({
  legacy: false,
  locale: 'en',
  messages: { ja: {}, en: enMessages, zh: {}, ko: {}, es: {}, de: {} },
})

const stubs = { Button: true, Dialog: true, VideoPlayer: true, LoadingBounce: true, PageHeader: { props: ['title'], template: '<h1>{{ title }}</h1>' } }

describe.each([
  ['チーム', TeamGalleryPage, 'TEAM'],
  ['組織', OrgGalleryPage, 'ORGANIZATION'],
] as const)('%sのギャラリーページ', (_label, Page, scopeType) => {
  beforeEach(() => {
    getAlbums.mockReset()
    resolveScopeNumericId.mockReset()
    reactiveRoute.params.slug = 'alpha'
    resolveScopeNumericId.mockImplementation(async (_t: string, ref: string) => (ref === 'alpha' ? 11 : 22))
    getAlbums.mockResolvedValue({ data: [] })
  })

  it('ルートの slug が変わったら、新しい slug のアルバムを取り直す', async () => {
    const wrapper = await mountSuspended(Page, { global: { plugins: [i18n], stubs } })
    await flushPromises()
    expect(getAlbums).toHaveBeenLastCalledWith(scopeType, 11)
    reactiveRoute.params.slug = 'beta'
    await flushPromises()
    expect(resolveScopeNumericId).toHaveBeenLastCalledWith(scopeType, 'beta')
    expect(getAlbums).toHaveBeenLastCalledWith(scopeType, 22)
    expect(getAlbums).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('見出しはロケールから出す（直書きの「ギャラリー」を出さない）', async () => {
    const wrapper = await mountSuspended(Page, { global: { plugins: [i18n], stubs } })
    await flushPromises()
    expect(wrapper.find('h1').text()).toBe('Gallery')
    wrapper.unmount()
  })
})
