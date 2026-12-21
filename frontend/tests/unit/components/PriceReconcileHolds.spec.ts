import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { reactive } from 'vue'
import { createJaLocaleT } from '../helpers/localeJson'

const mockApi = vi.hoisted(() => vi.fn())
const rawQuery = vi.hoisted(() => ({ tab: 'price-reconcile', contractId: 'contract-1' }))
const query = reactive(rawQuery)
mockNuxtImport('useApi', () => () => mockApi)
mockNuxtImport('useRoute', () => () => ({ query }))
const jaT = createJaLocaleT(['billing'])
mockNuxtImport('useI18n', () => () => ({ t: jaT }))
const Component = (await import('~/components/system-admin/PriceReconcileHolds.vue')).default
const hold = { contractId: 'contract-1', productKind: 'PLAN', productKey: 'basic', scopeKind: 'TEAM', scopeId: 1, reason: 'private provider detail', checkedAt: null, expectedUnitAmount: '1000', observedUnitAmount: null, currency: 'JPY' }
const page = (items: unknown[]) => ({ data: { items, page: 0, size: 20, total: items.length } })
const stubs = {
  Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' },
  DataTable: { template: '<div><slot name="empty" /><slot /></div>' },
  Column: { template: '<div />' },
  Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
  Message: { template: '<div><slot /></div>' },
}

describe('料金確認待ち', () => {
  beforeEach(() => { mockApi.mockReset(); query.contractId = 'contract-1' })
  it('通知リンクから対象を表示し、復旧結果と一覧更新を示す', async () => {
    mockApi.mockImplementation((url: string, options?: { method?: string }) => options?.method === 'POST'
      ? Promise.resolve({ data: { ...hold, observedUnitAmount: '1000', status: 'RECOVERED' } })
      : Promise.resolve(page([hold])))
    const wrapper = await mountSuspended(Component, { global: { stubs } })
    await flushPromises()
    expect(wrapper.text()).toContain('1000 JPY')
    expect(wrapper.text()).toContain('未確認')
    expect(wrapper.text()).toContain('この対象の新規契約と、この契約のプラン変更を一時停止しています。')
    expect(wrapper.text()).toContain('申込み時の契約内容とStripeの契約価格を照合し、必要な修正が済んだら「再照合」を押してください。両方の契約情報が一致すれば受付を再開します。')
    expect(wrapper.text()).not.toContain('private provider detail')
    expect(mockApi).toHaveBeenCalledWith('/api/v1/system-admin/billing/price-reconcile/holds', { query: { page: 0, size: 20, contractId: 'contract-1' } })
    await wrapper.findAll('button').find(b => b.text() === '再照合')!.trigger('click')
    await flushPromises()
    expect(mockApi).toHaveBeenCalledWith('/api/v1/system-admin/billing/price-reconcile/contract-1/reconcile', { method: 'POST' })
    expect(wrapper.text()).toContain('契約の料金情報が一致したため、受付を自動で再開しました。')
    expect(wrapper.text()).not.toContain('この対象の新規契約と、この契約のプラン変更を一時停止しています。')
  })
  it('観測通貨を表示し、未知の理由は原文を表示しない', async () => {
    mockApi.mockResolvedValue(page([{ ...hold, observedUnitAmount: '12', observedCurrency: 'USD', reason: 'ITEM_MISMATCH' }]))
    const wrapper = await mountSuspended(Component, { global: { stubs } })
    await flushPromises()
    expect(wrapper.text()).toContain('12 USD')
    expect(wrapper.text()).toContain('価格情報が一致しません')
    wrapper.unmount()
    mockApi.mockResolvedValue(page([{ ...hold, observedUnitAmount: '12', reason: 'private provider detail' }]))
    const unknown = await mountSuspended(Component, { global: { stubs } })
    await flushPromises()
    expect(unknown.text()).toContain('12 未確認')
    expect(unknown.text()).not.toContain('private provider detail')
  })
  it('再照合中に別の契約を開いた場合、古い応答で詳細を上書きしない', async () => {
    let finish!: (value: unknown) => void
    const pending = new Promise(resolve => { finish = resolve })
    const other = { ...hold, contractId: 'contract-2', productKey: 'other' }
    mockApi.mockImplementation((_url: string, options?: { method?: string; query?: { contractId?: string } }) => {
      if (options?.method === 'POST') return pending
      return Promise.resolve(page(options?.query?.contractId === 'contract-2' ? [other] : [hold]))
    })
    const wrapper = await mountSuspended(Component, { global: { stubs } })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '再照合')!.trigger('click')
    query.contractId = 'contract-2'
    await flushPromises()
    expect(wrapper.text()).toContain('contract-2')
    finish({ data: { ...hold, status: 'RECOVERED' } })
    await flushPromises()
    expect(wrapper.text()).toContain('contract-2')
    expect(wrapper.text()).not.toContain('契約の料金情報が一致したため、受付を自動で再開しました。')
    expect(wrapper.findAll('button').find(b => b.text() === '再照合')!.attributes('disabled')).toBeUndefined()
  })
  it.each([
    ['HELD', '契約の料金情報が一致していないため、停止を継続しています。'],
    ['UNVERIFIED', '契約の料金情報を確認できなかったため、停止を継続しています。'],
  ])('%s の場合は停止継続を示す', async (status, message) => {
    mockApi.mockImplementation((_url: string, options?: { method?: string }) => options?.method === 'POST'
      ? Promise.resolve({ data: { ...hold, status } }) : Promise.resolve(page([hold])))
    const wrapper = await mountSuspended(Component, { global: { stubs } })
    await flushPromises()
    await wrapper.findAll('button').find(b => b.text() === '再照合')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain(message)
  })
  it('対象がない場合と取得失敗を区別する', async () => {
    mockApi.mockResolvedValue(page([]))
    const wrapper = await mountSuspended(Component, { global: { stubs } })
    await flushPromises()
    expect(wrapper.text()).toContain('対象の契約は見つかりませんでした')
    wrapper.unmount()
    mockApi.mockRejectedValue(new Error('offline'))
    const failed = await mountSuspended(Component, { global: { stubs } })
    await flushPromises()
    expect(failed.text()).toContain('処理できませんでした')
    expect(failed.text()).toContain('一覧を取得できませんでした')
  })
})
