import { describe, it, expect, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import MarketDetail from '~/pages/market/listings/[id].vue'
const { getMarketListing, locale } = vi.hoisted(() => ({ getMarketListing: vi.fn(), locale: { current: null as unknown } }))
mockNuxtImport('useMarketApi', () => () => ({ getMarketListing }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, locale: locale.current }))
mockNuxtImport('useAuthStore', () => () => ({ isAuthenticated: false }))
mockNuxtImport('useTeamStore', () => () => ({}))
mockNuxtImport('useRecruitmentApi', () => () => ({}))
mockNuxtImport('useNotification', () => () => ({}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: () => '' }))
mockNuxtImport('useRoute', () => () => ({ params: { id: '1' } }))
const item = { id: 1, title: 'Old listing', owner: { scopeType: 'PERSONAL', displayName: 'Name' }, category: { nameKey: 'category' }, status: 'OPEN', regions: [] }
const stubs = { PageHeader: { props: ['title'], template: '<h1>{{ title }}</h1>' }, SectionCard: { template: '<section><slot /></section>' }, NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' }, PageLoading: true, Avatar: true, Tag: true, Button: true, Dialog: true, Select: true, Textarea: true, RecruitmentPaymentConfirmationButton: true, MarketConnectOnboarding: true }
async function render() { return mountSuspended(MarketDetail, { global: { stubs, mocks: { $t: (key: string) => key } } }) }
describe('公開札の404', () => {
  it('初回404で見つからない表示と市へのリンクを出す', async () => {
    locale.current = ref('ja')
    getMarketListing.mockReset().mockRejectedValueOnce({ response: { status: 404 } })
    const w = await render()
    expect(w.text()).toContain('common.scopeNotFound.title')
    expect(w.get('a').attributes('href')).toBe('/market')
    expect(w.find('[data-testid="market-detail-card"]').exists()).toBe(false)
    w.unmount()
  })
  it('再取得404で旧札を消す', async () => {
    const lang = ref('ja'); locale.current = lang
    getMarketListing.mockReset().mockResolvedValueOnce({ data: item }).mockRejectedValueOnce({ response: { status: 404 } })
    const w = await render()
    expect(w.text()).toContain('Old listing')
    lang.value = 'en'; await flushPromises()
    expect(w.text()).toContain('common.scopeNotFound.title')
    expect(w.text()).not.toContain('Old listing')
    expect(w.get('a').attributes('href')).toBe('/market')
    w.unmount()
  })
  it.each(['古い成功', '古い404'])('%sは新しい結果を上書きしない', async (oldResult) => {
    const lang = ref('ja'); locale.current = lang
    let resolveOld!: (value: unknown) => void
    let rejectOld!: (reason: unknown) => void
    getMarketListing.mockReset().mockResolvedValueOnce({ data: item })
      .mockReturnValueOnce(new Promise((resolve, reject) => { resolveOld = resolve; rejectOld = reject }))
    if (oldResult === '古い成功') getMarketListing.mockRejectedValueOnce({ response: { status: 404 } })
    else getMarketListing.mockResolvedValueOnce({ data: { ...item, title: 'New listing' } })
    const w = await render()
    lang.value = 'en'; await flushPromises()
    lang.value = 'de'; await flushPromises()
    if (oldResult === '古い成功') resolveOld({ data: item })
    else rejectOld({ response: { status: 404 } })
    await flushPromises()
    if (oldResult === '古い成功') {
      expect(w.text()).toContain('common.scopeNotFound.title')
      expect(w.text()).not.toContain('Old listing')
    } else {
      expect(w.text()).toContain('New listing')
      expect(w.text()).not.toContain('common.scopeNotFound.title')
    }
    w.unmount()
  })

})
