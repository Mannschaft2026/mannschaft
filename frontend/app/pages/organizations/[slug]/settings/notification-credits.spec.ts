import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, onMounted, ref } from 'vue'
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
  paymentConfiguration: vi.fn(),
  listSavedCards: vi.fn(),
  createPaymentIntent: vi.fn(),
  confirmPaymentIntent: vi.fn(),
  confirmPaymentAction: vi.fn(),
  validateCard: vi.fn(),
  createPaymentMethod: vi.fn(),
  confirmOrganizationCard: vi.fn(),
  setupSavedCard: vi.fn(),
  completeSavedCard: vi.fn(),
  mountPaymentElement: vi.fn(),
  confirmSetup: vi.fn(),
  prepare: vi.fn(),
  emailSend: vi.fn(), emailVerify: vi.fn(), passkeyBegin: vi.fn(), passkeyComplete: vi.fn(),
  ensureLoaded: vi.fn(),
  navigateTo: vi.fn(),
  routeQuery: {} as Record<string, string>,
  open: { value: false },
}))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'acme' }, query: mocks.routeQuery, path: '/organizations/acme/settings/notification-credits' }))
mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: mocks.getOrganization }))
mockNuxtImport('useNotificationCreditApi', () => () => ({
  getBalance: mocks.getBalance,
  listPackages: mocks.listPackages,
  listPurchases: mocks.listPurchases,
  createCheckout: mocks.createCheckout,
  paymentConfiguration: mocks.paymentConfiguration,
  listSavedCards: mocks.listSavedCards,
  createPaymentIntent: mocks.createPaymentIntent,
  confirmPaymentIntent: mocks.confirmPaymentIntent,
  confirmOrganizationCard: mocks.confirmOrganizationCard,
  setupSavedCard: mocks.setupSavedCard,
  completeSavedCard: mocks.completeSavedCard,
  prepare: mocks.prepare, emailSend: mocks.emailSend, emailVerify: mocks.emailVerify, passkeyBegin: mocks.passkeyBegin, passkeyComplete: mocks.passkeyComplete,
}))
mockNuxtImport('useStripeSetup', () => () => ({
  confirmPaymentAction: mocks.confirmPaymentAction,
  mountPaymentElement: mocks.mountPaymentElement,
  confirmSetup: mocks.confirmSetup,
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

const CardElementStub = defineComponent({
  emits: ['ready'],
  setup(_props, { expose, emit }) {
    expose({ validate: mocks.validateCard, createPaymentMethod: mocks.createPaymentMethod })
    onMounted(() => emit('ready', true))
    return () => null
  },
})

async function mountPage() {
  const wrapper = await mountSuspended(NotificationCreditsPage, {
    global: { stubs: { PageHeader: true, NotificationCreditCardElement: CardElementStub } },
  })
  await flushPromises()
  return wrapper
}

describe('organizations/[slug]/settings/notification-credits', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.routeQuery = {}
    mocks.getOrganization.mockResolvedValue({ data: { numericId: 42 } })
    mocks.getBalance.mockResolvedValue({ data: BALANCE })
    mocks.listPurchases.mockResolvedValue({ data: [] })
    mocks.listPackages.mockResolvedValue({ data: [{ id: 1, name: 'S', credits: 1000, priceJpy: 500 }] })
    mocks.ensureLoaded.mockResolvedValue(undefined)
    mocks.paymentConfiguration.mockResolvedValue({ data: { enabled: false } })
    mocks.listSavedCards.mockResolvedValue({ data: [] })
    mocks.validateCard.mockResolvedValue(true)
    mocks.createPaymentMethod.mockResolvedValue('pm_new')
    mocks.confirmOrganizationCard.mockResolvedValue({ data: {} })
    mocks.setupSavedCard.mockResolvedValue({ data: { setupId: 'setup_1', clientSecret: 'fake_setup_secret' } })
    mocks.completeSavedCard.mockResolvedValue({ data: {} })
    mocks.mountPaymentElement.mockResolvedValue({ unmount: vi.fn() })
    mocks.confirmSetup.mockResolvedValue({ status: 'succeeded', paymentMethodId: 'pm_test' })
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

  it('決済済みの購入履歴の金額・付与通数・状態を表に表示する', async () => {
    mocks.open.value = false
    mocks.listPurchases.mockResolvedValue({ data: [{
      id: 17, packageName: 'S パッケージ', creditsGranted: 1000, priceJpy: 500,
      paymentStatus: 'PAID', paidAt: null, expiresAt: null,
    }] })
    const wrapper = await mountPage()

    const row = wrapper.get('table tbody tr')
    expect(row.text()).toContain('S パッケージ')
    expect(row.text()).toContain('¥500')
    expect(row.text()).toContain('1,000')
    expect(row.text()).toMatch(/Payment complete|Completed|Paid|決済完了/i)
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

  it('確認済みカードで本人確認し、3DS後に同じ購入をサーバーで再確認する', async () => {
    mocks.open.value = true
    mocks.paymentConfiguration.mockResolvedValue({ data: { enabled: true } })
    mocks.listSavedCards.mockResolvedValue({ data: [
      { id: 'card-approved', ownership: 'ORGANIZATION', state: 'CONFIRMED', available: true, brand: 'Visa', last4: '4242' },
      { id: 'card-pending', ownership: 'ORGANIZATION', state: 'PENDING', available: true, brand: 'Visa', last4: '9000' },
      { id: 'card-unavailable', ownership: 'MANAGER', state: 'CONFIRMED', available: false, brand: null, last4: null },
    ] })
    mocks.createPaymentIntent.mockResolvedValue({ data: { purchaseId: 17, status: 'requires_action', clientSecret: 'fake_secret' } })
    mocks.confirmPaymentAction.mockResolvedValue({ status: 'succeeded', paymentIntentStatus: 'requires_confirmation' })
    mocks.confirmPaymentIntent.mockResolvedValue({ data: { purchaseId: 17, status: 'succeeded' } })

    const wrapper = await mountPage()
    await wrapper.get('[data-testid="credit-purchase-button"]').trigger('click')
    expect(wrapper.find('[data-testid="credit-saved-card-card-pending"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="credit-saved-card-card-unavailable"]').exists()).toBe(false)
    await wrapper.get('[data-testid="credit-saved-card-card-approved"]').setValue(true)
    expect(mocks.prepare).not.toHaveBeenCalled()
    await wrapper.get('[data-testid="credit-verify-purchase"]').trigger('click')
    await flushPromises()
    expect(mocks.prepare).toHaveBeenCalledWith('42', 1, 'card-approved')
    expect(mocks.createPaymentIntent).not.toHaveBeenCalled()
    const dialog = wrapper.findComponent({ name: 'PurchaseReauthDialog' })
    expect(await dialog.vm.$props.authenticateEmail('123456')).toBe(true)
    expect(mocks.emailVerify).toHaveBeenCalledWith('42', {
      packageId: 1, transactionId: 'tx-1', savedCardId: 'card-approved',
    }, '123456')
    dialog.vm.$emit('authenticated')
    dialog.vm.$emit('authenticated')
    await flushPromises()

    expect(mocks.createPaymentIntent).toHaveBeenCalledTimes(1)
    expect(mocks.createPaymentIntent).toHaveBeenCalledWith('42', {
      packageId: 1, transactionId: 'tx-1', savedCardId: 'card-approved',
    })
    expect(mocks.confirmPaymentAction).toHaveBeenCalledOnce()
    expect(mocks.confirmPaymentIntent).toHaveBeenCalledWith('42', 17)
    expect(mocks.createCheckout).not.toHaveBeenCalled()
  })

  it('都度払いは本人確認の後に Stripe でカードを参照化する', async () => {
    mocks.open.value = true
    mocks.paymentConfiguration.mockResolvedValue({ data: { enabled: true } })
    mocks.createPaymentIntent.mockResolvedValue({ data: { purchaseId: 17, status: 'succeeded' } })

    const wrapper = await mountPage()
    await wrapper.get('[data-testid="credit-purchase-button"]').trigger('click')
    await wrapper.get('[data-testid="credit-verify-purchase"]').trigger('click')
    await flushPromises()
    expect(mocks.validateCard).toHaveBeenCalledOnce()
    expect(mocks.createPaymentMethod).not.toHaveBeenCalled()
    expect(mocks.createPaymentIntent).not.toHaveBeenCalled()

    wrapper.findComponent({ name: 'PurchaseReauthDialog' }).vm.$emit('authenticated')
    await flushPromises()
    expect(mocks.createPaymentIntent).toHaveBeenCalledWith('42', {
      packageId: 1, transactionId: 'tx-1', paymentMethodId: 'pm_new',
    })
    expect(mocks.createPaymentMethod).toHaveBeenCalledOnce()
    expect(mocks.createCheckout).not.toHaveBeenCalled()
  })

  it('法人確認は発行会社の資料を選び、5条件すべてを申告して実行する', async () => {
    mocks.open.value = true
    mocks.paymentConfiguration.mockResolvedValue({ data: { enabled: true } })
    mocks.listSavedCards.mockResolvedValue({ data: [
      { id: 'pending', ownership: 'ORGANIZATION', state: 'PENDING', available: true, brand: 'Visa', last4: '4242' },
    ] })
    const wrapper = await mountPage()
    const panel = wrapper.getComponent({ name: 'NotificationCreditSavedCards' })
    expect(panel.find('[data-testid="credit-register-card"]').exists()).toBe(false)
    await panel.get('[data-testid="credit-verify-organization-card"]').trigger('click')

    const form = panel.get('form')
    expect(form.get('button[type="submit"]').attributes('disabled')).toBeDefined()
    await form.get('select').setValue('PORTAL')
    for (const checkbox of form.findAll('input[type="checkbox"]')) await checkbox.setValue(true)
    await form.trigger('submit')
    await flushPromises()

    expect(mocks.confirmOrganizationCard).toHaveBeenCalledWith('42', 'pending', {
      evidence: 'PORTAL',
      delegated: true,
      uniquelyMatched: true,
      organizationContractHolder: true,
      noIndividualRestriction: true,
      successorUseApproved: true,
    })
    expect(mocks.listSavedCards).toHaveBeenCalledTimes(2)
  })

  it('旧Checkoutの通信中断からは本人確認済みの同じ購入を再試行する', async () => {
    mocks.open.value = true
    mocks.createCheckout.mockRejectedValueOnce(new Error('network')).mockReturnValueOnce(new Promise(() => {}))
    const wrapper = await mountPage()
    await wrapper.get('[data-testid="credit-purchase-button"]').trigger('click')
    await flushPromises()
    wrapper.findComponent({ name: 'PurchaseReauthDialog' }).vm.$emit('authenticated')
    await flushPromises()

    await wrapper.get('[data-testid="credit-retry-payment"]').trigger('click')
    await flushPromises()
    expect(mocks.prepare).toHaveBeenCalledOnce()
    expect(mocks.createCheckout.mock.calls).toEqual([
      ['42', 1, 'tx-1'],
      ['42', 1, 'tx-1'],
    ])
  })

  it('3DSの復帰時にStripeの値だけを除き、初期ロード失敗後も同じ購入を確認する', async () => {
    mocks.open.value = true
    mocks.routeQuery = {
      payment: 'verify',
      purchaseId: '17',
      payment_intent: 'pi_test',
      payment_intent_client_secret: 'fake_secret',
      redirect_status: 'succeeded',
    }
    mocks.getOrganization.mockRejectedValueOnce(new Error('temporary failure'))
    mocks.confirmPaymentIntent.mockResolvedValue({ data: { purchaseId: 17, status: 'succeeded' } })

    const wrapper = await mountPage()
    expect(mocks.navigateTo).toHaveBeenCalledExactlyOnceWith({
      path: '/organizations/acme/settings/notification-credits',
      query: { payment: 'verify', purchaseId: '17' },
    }, { replace: true })
    expect(mocks.confirmPaymentIntent).not.toHaveBeenCalled()

    // 配備の設定は旧Hostedでも、すでに開始した PaymentIntent の確認を続行する。
    await wrapper.get('[data-testid="credit-retry-payment"]').trigger('click')
    await flushPromises()
    expect(mocks.confirmPaymentIntent).toHaveBeenCalledExactlyOnceWith('42', 17)
    expect(mocks.createCheckout).not.toHaveBeenCalled()
    expect(mocks.navigateTo).toHaveBeenLastCalledWith({
      path: '/organizations/acme/settings/notification-credits', query: {},
    }, { replace: true })
  })

  it('カード登録を有効にした配備で、同意後にStripeを通して法人カードを登録する', async () => {
    mocks.open.value = true
    mocks.paymentConfiguration.mockResolvedValue({ data: { enabled: true, savedCardRegistrationEnabled: true } })
    const wrapper = await mountPage()

    await wrapper.get('[data-testid="credit-register-card"]').trigger('click')
    const panel = wrapper.getComponent({ name: 'NotificationCreditSavedCards' })
    const form = panel.get('form')
    const submit = form.get('button[data-testid="credit-register-submit"]')
    expect(submit.attributes('type')).toBe('submit')
    expect(submit.attributes('disabled')).toBeDefined()
    await form.trigger('submit')
    expect(mocks.setupSavedCard).not.toHaveBeenCalled()
    await form.get('input[type="radio"][value="ORGANIZATION"]').setValue(true)
    await form.get('input[type="checkbox"]').setValue(true)
    expect(submit.attributes('disabled')).toBeUndefined()
    await form.trigger('submit')
    await flushPromises()
    expect(mocks.setupSavedCard).toHaveBeenCalledWith('42', 'ORGANIZATION')
    expect(mocks.mountPaymentElement).toHaveBeenCalledWith('fake_setup_secret', 'notification-credit-setup-element')
    expect(mocks.completeSavedCard).not.toHaveBeenCalled()
    await form.trigger('submit')
    await flushPromises()
    expect(mocks.confirmSetup).toHaveBeenCalledOnce()
    expect(mocks.completeSavedCard).toHaveBeenCalledWith('42', 'setup_1')
  })

})
