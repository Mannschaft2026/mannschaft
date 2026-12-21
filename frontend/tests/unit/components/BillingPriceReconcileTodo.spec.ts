import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { reactive } from 'vue'
import { createJaLocaleT } from '../helpers/localeJson'

const mockApi = vi.hoisted(() => vi.fn())
const rawQuery = vi.hoisted(() => ({ priceReconcileContractId: 'contract-1' }))
const query = reactive(rawQuery)
mockNuxtImport('useApi', () => () => mockApi)
mockNuxtImport('useRoute', () => () => ({ query }))
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId: vi.fn().mockResolvedValue(42) }))
const jaT = createJaLocaleT(['billing'])
mockNuxtImport('useI18n', () => () => ({ t: jaT }))
const Component = (await import('~/components/billing/BillingPriceReconcileTodo.vue')).default
const hold = { contractId: 'contract-1', productKind: 'PLAN', productKey: 'basic', reason: 'ITEM_MISMATCH', checkedAt: '2026-01-01T00:00:00Z', expectedUnitAmount: '1000', observedUnitAmount: '12', currency: 'JPY', observedCurrency: 'USD', observedAt: '2026-01-02T00:00:00Z', status: 'HELD' }
const page = (items: unknown[]) => ({ data: { items, page: 0, size: 20, total: items.length } })
const stubs = {
  Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' },
  Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
  Message: { template: '<div><slot /></div>' },
}
const mount = (scopeKind: 'TEAM' | 'ORG' = 'TEAM') => mountSuspended(Component, { props: { scopeKind, scopeId: 'my-scope' }, global: { stubs } })

describe('対象スコープの料金確認', () => {
  beforeEach(() => { mockApi.mockReset(); query.priceReconcileContractId = 'contract-1' })
  it.each(['TEAM', 'ORG'] as const)('%s の通知リンクから価格と手順を示し、一致後に再開する', async (scopeKind) => {
    mockApi.mockImplementation((url: string, options?: { method?: string }) => url.endsWith('/holds')
      ? Promise.resolve(page([hold])) : Promise.resolve({ data: { ...hold, status: options?.method === 'POST' ? 'RECOVERED' : 'HELD' } }))
    const wrapper = await mount(scopeKind)
    await flushPromises()
    expect(mockApi).toHaveBeenCalledWith(`/api/v1/me/billing/scopes/${scopeKind}/42/price-reconcile/holds`, { query: { page: 0, size: 20 } })
    expect(mockApi).toHaveBeenCalledWith(`/api/v1/me/billing/scopes/${scopeKind}/42/price-reconcile/contract-1`)
    expect(wrapper.text()).toContain('1000 JPY')
    expect(wrapper.text()).toContain('12 USD')
    expect(wrapper.text()).toContain('2026-01-02T00:00:00Z')
    expect(wrapper.text()).toContain('アプリの契約に登録された単価')
    expect(wrapper.text()).toContain('Stripeの契約で確認した単価')
    expect(wrapper.text()).toContain('契約内容とアプリに登録された単価を確認')
    expect(wrapper.text()).toContain('Stripeを操作できる担当者に依頼')
    expect(wrapper.text()).toContain('通常のプラン変更')
    expect(wrapper.text()).not.toContain('契約の料金情報が一致していないため')
    await wrapper.findAll('button').find(button => button.text() === '再照合')!.trigger('click')
    await flushPromises()
    expect(mockApi).toHaveBeenCalledWith(`/api/v1/me/billing/scopes/${scopeKind}/42/price-reconcile/contract-1/reconcile`, { method: 'POST' })
    expect(wrapper.text()).toContain('受付を自動で再開しました')
    expect(wrapper.text()).toContain('通常のプラン変更')
    expect(wrapper.text()).not.toContain('一時停止しています')
  })
  it('権限不足は表示せず、詳細も取得しない', async () => {
    mockApi.mockRejectedValue({ statusCode: 403 })
    const wrapper = await mount()
    await flushPromises()
    expect(wrapper.text()).toBe('')
    expect(mockApi).toHaveBeenCalledTimes(1)
  })
  it('再照合時に権限を失ったら契約詳細を消す', async () => {
    mockApi.mockImplementation((url: string, options?: { method?: string }) => {
      if (options?.method === 'POST') return Promise.reject({ statusCode: 403 })
      return Promise.resolve(url.endsWith('/holds') ? page([hold]) : { data: hold })
    })
    const wrapper = await mount()
    await flushPromises()
    await wrapper.findAll('button').find(button => button.text() === '再照合')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toBe('')
    expect(wrapper.emitted('authorized')?.at(-1)).toEqual([false])
  })
  it('観測が得られない場合は額と時刻を未確認にする', async () => {
    mockApi.mockImplementation((url: string) => url.endsWith('/holds') ? Promise.resolve(page([hold])) : Promise.resolve({ data: { ...hold, observedUnitAmount: null, observedCurrency: null, observedAt: null, status: 'UNVERIFIED' } }))
    const wrapper = await mount()
    await flushPromises()
    expect(wrapper.text()).toContain('未確認')
    expect(wrapper.text()).not.toContain('12 USD')
    expect(wrapper.text()).toContain('停止を継続しています')
  })
  it('他の契約を開いた後に古い再照合結果が届いても上書きしない', async () => {
    let finish!: (value: unknown) => void
    const pending = new Promise(resolve => { finish = resolve })
    mockApi.mockImplementation((url: string, options?: { method?: string }) => {
      if (options?.method === 'POST') return pending
      if (url.endsWith('/holds')) return Promise.resolve(page([hold]))
      return Promise.resolve({ data: url.endsWith('contract-2') ? { ...hold, contractId: 'contract-2', productKey: 'other' } : hold })
    })
    const wrapper = await mount()
    await flushPromises()
    await wrapper.findAll('button').find(button => button.text() === '再照合')!.trigger('click')
    query.priceReconcileContractId = 'contract-2'
    await flushPromises()
    finish({ data: { ...hold, status: 'RECOVERED' } })
    await flushPromises()
    expect(wrapper.text()).toContain('other')
    expect(wrapper.text()).not.toContain('受付を自動で再開しました')
    expect(wrapper.findAll('button').find(button => button.text() === '再照合')!.attributes('disabled')).toBeUndefined()
  })
  it('対象がない場合と通信失敗を表示する', async () => {
    mockApi.mockImplementation((url: string) => url.endsWith('/holds') ? Promise.resolve(page([])) : Promise.reject({ statusCode: 404 }))
    const wrapper = await mount()
    await flushPromises()
    expect(wrapper.text()).toContain('対象が見つかりません')
    wrapper.unmount()
    mockApi.mockRejectedValue(new Error('offline'))
    const failed = await mount()
    await flushPromises()
    expect(failed.text()).toContain('料金確認の情報を取得できませんでした')
  })
})

it('課金権限が確認された副管理者にはプラン変更だけを表示する', async () => {
  mockApi.mockResolvedValue({ data: { activePlan: { contractId: 'contract-1', planKey: 'basic', contractedAt: '2026-01-01T00:00:00Z', priceJpySnapshot: 1000, status: 'ACTIVE' }, activeAddons: [], entitledFeatures: [] } })
  const Panel = (await import('~/components/billing/BillingManagePanel.vue')).default
  const wrapper = await mountSuspended(Panel, {
    props: { scopeKind: 'TEAM', scopeId: 'my-scope', canManage: false },
    global: { stubs: { BillingPriceReconcileTodo: { emits: ['authorized'], mounted() { this.$emit('authorized', true) }, template: '<div />' } } },
  })
  await flushPromises()
  expect(wrapper.find('[data-testid="billing-change-plan"]').exists()).toBe(true)
  expect(wrapper.find('[data-testid="billing-cancel-plan"]').exists()).toBe(false)
})
