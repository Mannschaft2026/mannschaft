// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import NewPage from './new.vue'

/**
 * 組織募集作成画面の権限ガード（CMP-261005-2105 ⑧）。AC-24。
 * MANAGE_RECRUITMENTS を持つときだけフォーム・テンプレート入口を描画し、それ以外では作成 API を呼ばない。
 */
const mocks = vi.hoisted(() => ({
  createListing: vi.fn(),
  reload: vi.fn(),
  state: null as unknown as { value: string },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => false }))
mockNuxtImport('useRoute', () => () => ({ path: '/organizations/o/recruitment-listings/new', params: { slug: 'o' }, query: {} }))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useRecruitmentApi', () => () => ({
  createOrgListing: mocks.createListing,
  listCategories: vi.fn().mockResolvedValue({ data: [] }),
  setDistributionTargets: vi.fn(),
}))
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: vi.fn().mockResolvedValue(1) }))
mockNuxtImport('useRecruitmentCreateAccess', () => () => ({ state: mocks.state, reload: mocks.reload }))

const stub = (testid: string) => defineComponent({ setup: (_, { emit }) => () => h('div', { 'data-testid': testid, onClick: () => emit('submit', {}) }) })

function mountPage() {
  return mount(NewPage, {
    global: {
      stubs: {
        PageHeader: true,
        LoadingBounce: stub('loading'),
        Button: stub('template-entry'),
        RecruitmentTemplateApply: stub('template-apply'),
        MarketListingFormExtension: stub('market-ext'),
        RecruitmentListingForm: stub('listing-form'),
        DashboardErrorState: defineComponent({
          props: ['kind', 'error'],
          emits: ['retry'],
          setup: (props, { emit }) => () => h('div', { 'data-testid': props.kind === 'forbidden' ? 'denied' : 'access-error', onClick: () => emit('retry') }),
        }),
      },
    },
  })
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.state = ref('allowed')
})

describe('組織募集作成画面の権限ガード（AC-24）', () => {
  it('AC-24: 権限あり（allowed）のときだけフォームとテンプレート入口を描画する', async () => {
    const w = mountPage()
    await flushPromises()
    expect(w.find('[data-testid="listing-form"]').exists()).toBe(true)
    expect(w.find('[data-testid="template-entry"]').exists()).toBe(true)
  })

  it('AC-24: 権限なし（denied）は権限不足表示で、フォーム・テンプレート入口を出さず作成 API を呼ばない', async () => {
    mocks.state = ref('denied')
    const w = mountPage()
    await flushPromises()
    expect(w.find('[data-testid="denied"]').exists()).toBe(true)
    expect(w.find('[data-testid="listing-form"]').exists()).toBe(false)
    expect(w.find('[data-testid="template-entry"]').exists()).toBe(false)
    expect(w.find('[data-testid="template-apply"]').exists()).toBe(false)
    expect(mocks.createListing).not.toHaveBeenCalled()
  })

  it('AC-24: 取得中（loading）はフォームを描画しない', async () => {
    mocks.state = ref('loading')
    const w = mountPage()
    await flushPromises()
    expect(w.find('[data-testid="listing-form"]').exists()).toBe(false)
    expect(w.find('[data-testid="template-entry"]').exists()).toBe(false)
    expect(w.find('[data-testid="denied"]').exists()).toBe(false)
  })

  it('AC-24: 取得失敗（error）は権限不足と別のエラー表示で、再取得でき、フォームを出さない', async () => {
    mocks.state = ref('error')
    const w = mountPage()
    await flushPromises()
    expect(w.find('[data-testid="denied"]').exists()).toBe(false)
    const err = w.find('[data-testid="access-error"]')
    expect(err.exists()).toBe(true)
    expect(w.find('[data-testid="listing-form"]').exists()).toBe(false)
    mocks.reload.mockClear()
    await err.trigger('click')
    expect(mocks.reload).toHaveBeenCalledTimes(1)
  })
})
