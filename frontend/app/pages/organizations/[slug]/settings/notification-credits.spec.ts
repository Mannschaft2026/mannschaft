import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import NotificationCreditsPage from './notification-credits.vue'

/**
 * 戦役 CMP-261201-2347 陣 A3-2: 通知クレジット管理画面。
 *
 * - 決済が閉じている（範囲外の閉鎖中）間は購入導線を出さない: パッケージ一覧 API を呼ばず、購入カード・ボタンを描画しない
 *   （BE もパッケージ一覧・Checkout を 403 FEATURE_GATE_001 で閉じている）。
 * - 無料枠の残量と停止予告（NotificationCreditQuotaNotice）は閉鎖中も出す。
 * - API の組織 ID は slug ではなく数値 ID（slug から組織を引いて解決する）。
 */
const mocks = vi.hoisted(() => ({
  getOrganization: vi.fn(),
  getBalance: vi.fn(),
  listPackages: vi.fn(),
  listPurchases: vi.fn(),
  createCheckout: vi.fn(),
  prepare: vi.fn(),
  emailSend: vi.fn(), emailVerify: vi.fn(), passkeyBegin: vi.fn(), passkeyComplete: vi.fn(),
  ensureLoaded: vi.fn(),
  open: { value: false },
}))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'acme' }, query: {}, path: '/organizations/acme/settings/notification-credits' }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: mocks.getOrganization }))
mockNuxtImport('useNotificationCreditApi', () => () => ({
  getBalance: mocks.getBalance,
  listPackages: mocks.listPackages,
  listPurchases: mocks.listPurchases,
  createCheckout: mocks.createCheckout,
  prepare: mocks.prepare, emailSend: mocks.emailSend, emailVerify: mocks.emailVerify, passkeyBegin: mocks.passkeyBegin, passkeyComplete: mocks.passkeyComplete,
}))
mockNuxtImport('useExtendedScope', () => () => ({
  ensureLoaded: mocks.ensureLoaded,
  isOpen: ref(mocks.open.value),
}))

const BALANCE = {
  freeUsedThisMonth: 9500,
  freeQuota: 10000,
  creditBalance: 0,
  inGracePeriod: false,
  gracePeriodEndsAt: null,
  gracePeriodDebt: 0,
}

async function mountPage() {
  const wrapper = await mountSuspended(NotificationCreditsPage, { global: { stubs: { PageHeader: true } } })
  await flushPromises()
  return wrapper
}

describe('organizations/[slug]/settings/notification-credits', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.getOrganization.mockResolvedValue({ data: { numericId: 42 } })
    mocks.getBalance.mockResolvedValue({ data: BALANCE })
    mocks.listPurchases.mockResolvedValue({ data: [] })
    mocks.listPackages.mockResolvedValue({ data: [{ id: 1, name: 'S', credits: 1000, priceJpy: 500 }] })
    mocks.ensureLoaded.mockResolvedValue(undefined)
    mocks.prepare.mockResolvedValue({ data: { transactionId: 'tx-1', organizationId: 42, packageId: 1, amount: 500, currency: 'JPY', credits: 1000, stripePriceId: null } })
    mocks.emailSend.mockResolvedValue({ data: {} })
    mocks.emailVerify.mockResolvedValue({ data: {} })
  })

  it('閉鎖中（決済無効）はパッケージ一覧を呼ばず、購入カード・購入ボタンを出さない。残量と停止予告は出す', async () => {
    mocks.open.value = false
    const wrapper = await mountPage()

    expect(mocks.ensureLoaded).toHaveBeenCalled()
    expect(mocks.listPackages).not.toHaveBeenCalled()
    expect(mocks.prepare).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="credit-packages"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="credit-purchase-button"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="quota-remaining"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="quota-near-limit"]').exists()).toBe(true)
  })

  it('API には slug ではなく数値の組織 ID を渡す', async () => {
    mocks.open.value = false
    await mountPage()

    expect(mocks.getOrganization).toHaveBeenCalledWith('acme')
    expect(mocks.getBalance).toHaveBeenCalledWith('42')
    expect(mocks.listPurchases).toHaveBeenCalledWith('42')
  })

  it('（回帰）決済が開いていればパッケージを表示し購入ボタンを出す', async () => {
    mocks.open.value = true
    const wrapper = await mountPage()

    expect(mocks.listPackages).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="credit-packages"]').exists()).toBe(true)
    expect(wrapper.findAll('[data-testid="credit-purchase-button"]')).toHaveLength(1)
  })
  it('準備とメール認証を経て同じ取引を一度だけ Checkout に渡す', async () => {
    mocks.open.value = true
    mocks.createCheckout.mockReturnValue(new Promise(() => {}))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="credit-purchase-button"]').trigger('click')
    await flushPromises()
    expect(mocks.prepare).toHaveBeenCalledWith('42', 1)
    expect(mocks.createCheckout).not.toHaveBeenCalled()
    const dialog = wrapper.findComponent({ name: 'PurchaseReauthDialog' })
    expect(dialog.exists()).toBe(true)
    await dialog.vm.$props.sendEmailCode()
    expect(mocks.emailSend).toHaveBeenCalledWith('42', { packageId: 1, transactionId: 'tx-1' })
    expect(await dialog.vm.$props.authenticateEmail('123456')).toBe(true)
    expect(mocks.emailVerify).toHaveBeenCalledWith('42', { packageId: 1, transactionId: 'tx-1' }, '123456')
    dialog.vm.$emit('authenticated'); dialog.vm.$emit('authenticated')
    await flushPromises()
    expect(mocks.createCheckout).toHaveBeenCalledTimes(1)
    expect(mocks.createCheckout).toHaveBeenCalledWith('42', 1, 'tx-1')
  })

  it('キャンセル後の遅い認証完了は Checkout を発行しない', async () => {
    mocks.open.value = true
    let resolve!: (value: { data: object }) => void
    mocks.emailVerify.mockReturnValue(new Promise(r => { resolve = r }))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="credit-purchase-button"]').trigger('click'); await flushPromises()
    const dialog = wrapper.findComponent({ name: 'PurchaseReauthDialog' })
    const pending = dialog.vm.$props.authenticateEmail('123456')
    dialog.vm.$emit('cancel'); await flushPromises()
    resolve({ data: {} })
    expect(await pending).toBe(false)
    expect(mocks.createCheckout).not.toHaveBeenCalled()
  })

})
