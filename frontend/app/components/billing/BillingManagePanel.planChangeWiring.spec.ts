import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import BillingManagePanel from './BillingManagePanel.vue'

/**
 * Billing Center PR6b-1 H群の**番人** — 「確定ボタンを押したら実 API が呼ばれる」ことを直接主張する。
 *
 * <p><b>この番人を置いた理由</b>: PR6a では「新しいダイアログがどこからも参照されていない」欠陥が
 * 単体テスト緑・CI 全緑をすり抜けた。PR6b-1 では同じ事故が**二度目**として起きた——
 * `BillingManagePanel.vue` は `BillingPlanChangeDialog` へ `:preview="null"` `:target-plan-key="''"`
 * `:submitting="false"` を固定値で渡し、`@confirm` に相当するハンドラを一つも繋いでいなかった。
 * `BillingManagePanel.planChange.spec.ts`（AC-125）は「ダイアログが開くこと」しか測っておらず、
 * **押しても何も起きないこと**を見逃した。</p>
 *
 * <p>したがって本ファイルは「開くこと」では満足せず、
 * <b>見積り `POST …/change-previews` → 適用 `POST …/changes` → 3DS `GET …/payment-action`</b>
 * が**期待の body で実際に呼ばれた**ことを `useApi` の spy で assert する。
 * スタブでダイアログを置換しない（`mountSuspended` の実マウント＋実クリック）。</p>
 *
 * <p><b>結線前に red であることの実測</b>: 本ファイルは結線前のコード（`@confirm` 未接続・
 * `useBillingApi` に upgrade 系の呼び出しが 0 件）では、変更先プランの選択要素が存在せず
 * `wrapper.get('[data-testid="plan-change-target-select"]')` で必ず失敗する。</p>
 */

const mockApi = vi.fn()
vi.mock('~/composables/useApi', () => ({ useApi: () => mockApi }))

const confirmPaymentAction = vi.fn()

mockNuxtImport('useI18n', () => () => ({
  locale: { value: 'ja' },
  t: (key: string, params?: Record<string, unknown>) =>
    params ? `${key}:${JSON.stringify(params)}` : key,
}))
mockNuxtImport('useDatetime', () => () => ({
  formatDate: (v: string | null | undefined) => v ?? '',
  formatDateTime: (v: string | null | undefined) => v ?? '',
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() }))
mockNuxtImport('useStripeSetup', () => () => ({ confirmPaymentAction }))
// ポーリング間隔をゼロにして実時計待ちを排除する（AC-135 の既定値そのものは
// `usePlanChangePolling.planChange.spec.ts` が別途固定している）。
mockNuxtImport('usePlanChangePolling', () => () => ({
  intervalMs: 0,
  maxAttempts: 3,
  start: async (poll: () => Promise<{ done: boolean }>) => {
    for (let i = 0; i < 3; i++) {
      const r = await poll()
      if (r.done) return
    }
  },
}))

const CONTRACT_ID = '00000000-0000-7000-8000-000000000001'
const PREVIEW_ID = '00000000-0000-7000-8000-000000000010'
const CHANGE_ID = '00000000-0000-7000-8000-000000000020'
const APPROVAL_ID = '00000000-0000-7000-8000-000000000030'
const CONTINUATION_APPROVAL_ID = '00000000-0000-7000-8000-000000000040'
const CLIENT_SECRET = 'pi_test_secret_value'

function activePlanFixture(overrides: Record<string, unknown> = {}) {
  return {
    contractId: CONTRACT_ID,
    planKey: 'BASIC',
    featureKey: null,
    contractedAt: '2026-01-01T00:00:00Z',
    priceJpySnapshot: 1000,
    status: 'ACTIVE',
    currentPeriodEnd: '2026-09-30T15:00:00Z',
    canCancel: true,
    canResume: false,
    cancel: null,
    version: 3,
    pendingChange: null,
    changeablePlanKeys: ['FULL'],
    ...overrides,
  }
}

function previewResponse() {
  return {
    data: {
      previewId: PREVIEW_ID,
      kind: 'UPGRADE',
      amountDueNow: {
        currency: 'jpy',
        amountIncludingTax: 1500,
        amountExcludingTax: 1364,
        taxAmount: 136,
        taxName: '消費税',
        taxRateBasisPoints: 1000,
      },
      effectiveAt: '2026-09-16T00:00:00Z',
      expiresAt: '2026-09-16T00:10:00Z',
    },
  }
}

function preparedTerms() {
  return {
    contractId: CONTRACT_ID, fromPlan: 'BASIC', toPlan: 'FULL', amount: 1500, currency: 'JPY', nextAmount: 2000,
    nextAt: '2026-10-01T00:00:00Z', expiresAt: '2026-09-16T00:10:00Z',
    lines: [{ amount: 1500, currency: 'jpy', description: '変更分' }],
    nextLines: [{ amount: 2000, currency: 'jpy', description: '次月分' }],
  }
}

/** URL でルーティングする API スタブ。想定外の URL は握りつぶさず明示的に失敗させる。 */
function installApiRouter(changeStatus: 'APPLIED' | 'REQUIRES_ACTION', paymentAction: Record<string, string> | Promise<Record<string, string>> = {
  type: 'use_stripe_sdk', clientSecret: CLIENT_SECRET, expiresAt: '2026-09-16T00:15:00Z',
}, options: { approval?: Partial<ReturnType<typeof preparedTerms>>, requireContinuation?: boolean } = {}) {
  mockApi.mockImplementation(async (url: string, request?: { headers?: Record<string, string> }) => {
    if (String(url).includes('/entitlements')) {
      return {
        data: {
          scopeKind: 'USER',
          scopeId: 1,
          activePlan: activePlanFixture(),
          activeAddons: [],
          entitledFeatures: [],
        },
      }
    }
    if (String(url) === '/api/v1/billing/plans') {
      return {
        data: {
          plans: [
            { planKey: 'BASIC', displayNameKey: 'billing.plans.basic.name', baseMonthlyPriceJpy: 1000 },
            { planKey: 'FULL', displayNameKey: 'billing.plans.full.name', baseMonthlyPriceJpy: 2000 },
          ],
        },
      }
    }
    if (String(url).includes('/change-previews')) return previewResponse()
    if (String(url).endsWith('/changes/approvals/prepare')) {
      return { data: { ...preparedTerms(), ...options.approval, transactionId: APPROVAL_ID, previewId: PREVIEW_ID } }
    }
    if (String(url).endsWith('/payment-action/approvals/prepare') && options.requireContinuation) {
      return { data: { ...preparedTerms(), transactionId: CONTINUATION_APPROVAL_ID, changeId: CHANGE_ID } }
    }
    if (String(url).endsWith('/approvals/passkey/begin')) throw new Error('fixture without a passkey')
    if (String(url).includes('/approvals/email/')) return { data: {} }
    if (String(url).includes('/payment-action')) {
      if (options.requireContinuation && request?.headers?.['X-Payment-Approval'] !== CONTINUATION_APPROVAL_ID) {
        throw Object.assign(new Error('Payment approval is required'), {
          status: 409,
          data: { error: { code: 'PAYMENT_APPROVAL_001' } },
        })
      }
      return { data: { paymentAction: await paymentAction } }
    }
    if (String(url).endsWith('/changes')) {
      return { data: { changeId: CHANGE_ID, status: changeStatus, effectiveAt: '2026-09-16T00:00:00Z' } }
    }
    throw new Error(`unexpected API call: ${String(url)}`)
  })
}

async function openDialogAndSelectTarget(scopeKind: 'USER' | 'TEAM' | 'ORG', scopeId: string) {
  const wrapper = await mountSuspended(BillingManagePanel, {
    props: { scopeKind, scopeId, canManage: true },
    global: { stubs: { teleport: true } },
  })
  await flushPromises()

  await wrapper.get('[data-testid="billing-change-plan"]').trigger('click')
  await flushPromises()

  const select = wrapper.get('[data-testid="plan-change-target-select"]')
  await select.setValue('FULL')
  await flushPromises()

  return wrapper
}

async function confirmWithEmail(wrapper: Awaited<ReturnType<typeof openDialogAndSelectTarget>>) {
  await wrapper.get('[data-testid="plan-change-confirm-button"]').trigger('click')
  await flushPromises()
  expect(mockApi.mock.calls.some(([url]) => String(url).endsWith('/changes'))).toBe(false)
  expect(wrapper.text()).toContain(CONTRACT_ID)
  expect(wrapper.text()).toContain('変更分')
  expect(wrapper.text()).toContain('次月分')
  expect(wrapper.text()).toContain('2026-10-01T00:00:00Z')
  expect(wrapper.text()).not.toContain('payment.purchaseReauth.paymentMethod')
  await authenticateWithEmail(wrapper)
}

async function authenticateWithEmail(wrapper: Awaited<ReturnType<typeof openDialogAndSelectTarget>>) {
  const passkey = wrapper.find('[data-testid="passkey"]')
  if (passkey.exists()) {
    await passkey.trigger('click')
    await flushPromises()
  }
  await wrapper.get('[data-testid="email"]').trigger('click')
  await flushPromises()
  await wrapper.get('#purchase-reauth-code').setValue('123456')
  const form = wrapper.findAll('form').find(candidate => candidate.find('#purchase-reauth-code').exists())
  expect(form).toBeDefined()
  await form?.trigger('submit')
  await flushPromises()
}

beforeEach(() => {
  mockApi.mockReset()
  confirmPaymentAction.mockReset()
  confirmPaymentAction.mockResolvedValue({ status: 'succeeded', paymentIntentStatus: 'succeeded' })
})

describe('Stripe 正本の承認内容との照合', () => {
  it.each([
    { amount: 1501 },
    { lines: [{ amount: 1500, currency: 'usd', description: '別通貨' }] },
  ])('承認内容が見積りと整合しない場合は認証も契約変更も行わない (%j)', async (approval) => {
    installApiRouter('APPLIED', undefined, { approval })
    const wrapper = await openDialogAndSelectTarget('USER', '')

    await wrapper.get('[data-testid="plan-change-confirm-button"]').trigger('click')
    await flushPromises()

    expect(wrapper.text()).toContain('billing.manage.planChange.previewFailed')
    expect(wrapper.find('[data-testid="email"]').exists()).toBe(false)
    expect(mockApi.mock.calls.some(([url]) => String(url).endsWith('/changes'))).toBe(false)
  })

  it('同じ差額の継続承認はカード表示なしでOTPを通り、その変更のStripe請求書を取得する', async () => {
    const invoiceUrl = 'https://invoice.stripe.com/i/test_continuation'
    installApiRouter('REQUIRES_ACTION', {
      type: 'hosted_invoice', hostedInvoiceUrl: invoiceUrl, expiresAt: new Date(Date.now() + 600_000).toISOString(),
    }, { requireContinuation: true })
    const wrapper = await openDialogAndSelectTarget('USER', '')

    await confirmWithEmail(wrapper)
    expect(wrapper.text()).toContain(CONTRACT_ID)
    expect(wrapper.text()).toContain('次月分')
    expect(wrapper.text()).not.toContain('payment.purchaseReauth.paymentMethod')
    expect(wrapper.find('[data-testid="plan-change-hosted-invoice-link"]').exists()).toBe(false)

    await authenticateWithEmail(wrapper)

    const paymentAction = `/api/v1/me/billing/contracts/${CONTRACT_ID}/changes/${CHANGE_ID}/payment-action`
    expect(mockApi).toHaveBeenCalledWith(`${paymentAction}/approvals/prepare`, expect.anything())
    expect(mockApi).toHaveBeenCalledWith(paymentAction, { headers: { 'X-Payment-Approval': CONTINUATION_APPROVAL_ID } })
    expect(wrapper.get('[data-testid="plan-change-hosted-invoice-link"]').attributes('href')).toBe(invoiceUrl)
  })
})
afterEach(() => { vi.restoreAllMocks() })

describe.each([
  { scopeKind: 'USER' as const, scopeId: '' },
  { scopeKind: 'TEAM' as const, scopeId: 'team-slug-1' },
  { scopeKind: 'ORG' as const, scopeId: 'org-slug-1' },
])('番人($scopeKind): 確定ボタンで実 API が呼ばれる（no-op でないこと）', ({ scopeKind, scopeId }) => {
  it('変更先の選択で change-previews が、確定で changes が、期待の body で呼ばれる', async () => {
    installApiRouter('APPLIED')
    const wrapper = await openDialogAndSelectTarget(scopeKind, scopeId)

    // 見積り（AC-1〜9）: 選択の時点で Stripe 由来の金額を取りに行く
    const previewCall = mockApi.mock.calls.find(([url]) => String(url).includes('/change-previews'))
    expect(previewCall).toBeDefined()
    expect(String(previewCall?.[0])).toBe(`/api/v1/me/billing/contracts/${CONTRACT_ID}/change-previews`)
    expect(previewCall?.[1]).toMatchObject({
      method: 'POST',
      body: { toProductKind: 'PLAN', toProductKey: 'FULL', version: 3 },
    })

    // 見積りの金額が画面に出ている（押す前に見せる・AC-126）
    expect(wrapper.get('[data-testid="plan-change-amount-due-now"]').text()).toContain('1500')

    // 確定（AC-29〜31）: ここが no-op だった欠陥の本体
    await confirmWithEmail(wrapper)

    const changeCall = mockApi.mock.calls.find(([url]) => String(url).endsWith('/changes'))
    expect(changeCall).toBeDefined()
    expect(String(changeCall?.[0])).toBe(`/api/v1/me/billing/contracts/${CONTRACT_ID}/changes`)
    expect(changeCall?.[1]).toMatchObject({
      method: 'POST',
      body: { previewId: PREVIEW_ID, version: 3, transactionId: APPROVAL_ID },
    })
  })
})

describe('番人: REQUIRES_ACTION では payment-action を取得して 3DS を発火する', () => {
  it('GET …/payment-action が呼ばれ、clientSecret が confirmPaymentAction へ渡る', async () => {
    installApiRouter('REQUIRES_ACTION')
    const wrapper = await openDialogAndSelectTarget('USER', '')

    await confirmWithEmail(wrapper)

    const actionCall = mockApi.mock.calls.find(([url]) => String(url).includes('/payment-action'))
    expect(actionCall).toBeDefined()
    expect(String(actionCall?.[0])).toBe(
      `/api/v1/me/billing/contracts/${CONTRACT_ID}/changes/${CHANGE_ID}/payment-action`,
    )
    expect(confirmPaymentAction).toHaveBeenCalledTimes(1)
    expect(confirmPaymentAction.mock.calls[0]?.[0]).toMatchObject({ clientSecret: CLIENT_SECRET })
  })

  it('AC-55/57/59: clientSecret が DOM・URL・browser storage のいずれにも残らない', async () => {
    installApiRouter('REQUIRES_ACTION')
    const wrapper = await openDialogAndSelectTarget('USER', '')

    await confirmWithEmail(wrapper)

    expect(wrapper.html()).not.toContain(CLIENT_SECRET)
    expect(window.location.href).not.toContain(CLIENT_SECRET)
    expect(JSON.stringify({ ...localStorage })).not.toContain(CLIENT_SECRET)
    expect(JSON.stringify({ ...sessionStorage })).not.toContain(CLIENT_SECRET)
  })
})

describe('Stripe 請求書でプラン変更の支払いを続ける', () => {
  it('承認した同じ変更の請求書だけを別タブに開き、アプリ側で支払い状況を確認できる', async () => {
    const invoiceUrl = 'https://invoice.stripe.com/i/test_invoice'
    installApiRouter('REQUIRES_ACTION', {
      type: 'hosted_invoice', hostedInvoiceUrl: invoiceUrl, expiresAt: new Date(Date.now() + 600_000).toISOString(),
    })
    const wrapper = await openDialogAndSelectTarget('USER', '')

    await confirmWithEmail(wrapper)

    expect(mockApi.mock.calls.some(([url]) => url ===
      `/api/v1/me/billing/contracts/${CONTRACT_ID}/changes/${CHANGE_ID}/payment-action`)).toBe(true)
    const link = wrapper.get('[data-testid="plan-change-hosted-invoice-link"]')
    expect(link.attributes('href')).toBe(invoiceUrl)
    expect(link.attributes('target')).toBe('_blank')
    expect(link.attributes('rel')).toBe('noopener noreferrer')
    expect(link.attributes('referrerpolicy')).toBe('no-referrer')
    expect(confirmPaymentAction).not.toHaveBeenCalled()
    expect(wrapper.get<HTMLButtonElement>('[data-testid="plan-change-confirm-button"]').element.disabled).toBe(true)

    await wrapper.get('[data-testid="plan-change-check-hosted-invoice-status"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="plan-change-hosted-invoice-link"]').exists()).toBe(false)
    expect(mockApi.mock.calls.filter(([url]) => String(url).endsWith('/changes'))).toHaveLength(1)
  })

  it.each(['http://invoice.stripe.com/i/test', 'https://invoice.stripe.com.evil.test/i/test',
    'https://fixture@invoice.stripe.com/i/test', 'https://invoice.stripe.com:444/i/test',
    'https://invoice.stripe.com/portal/test', undefined])(
    '許可外または欠落した請求書URLを拒否する (%s)', async (url) => {
      const expiresAt = new Date(Date.now() + 600_000).toISOString()
      installApiRouter('REQUIRES_ACTION', url ? { type: 'hosted_invoice', hostedInvoiceUrl: url, expiresAt } : { type: 'hosted_invoice', expiresAt })
      const wrapper = await openDialogAndSelectTarget('USER', '')

      await confirmWithEmail(wrapper)

      expect(wrapper.find('[data-testid="plan-change-hosted-invoice-link"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="plan-change-failed-notice"]').exists()).toBe(true)
      expect(confirmPaymentAction).not.toHaveBeenCalled()
    },
  )

  it('Stripe の請求書URLが正規でも、支払期限切れなら開くボタンを表示しない', async () => {
    installApiRouter('REQUIRES_ACTION', {
      type: 'hosted_invoice', hostedInvoiceUrl: 'https://invoice.stripe.com/i/test_invoice',
      expiresAt: new Date(Date.now() - 60_000).toISOString(),
    })
    const wrapper = await openDialogAndSelectTarget('USER', '')

    await confirmWithEmail(wrapper)

    expect(wrapper.find('[data-testid="plan-change-hosted-invoice-link"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="plan-change-failed-notice"]').exists()).toBe(true)
    expect(confirmPaymentAction).not.toHaveBeenCalled()
  })

  it('表示対象が切り替わった後、前の変更の遅い応答を表示しない', async () => {
    const action = Promise.withResolvers<Record<string, string>>()
    installApiRouter('REQUIRES_ACTION', action.promise)
    const wrapper = await openDialogAndSelectTarget('TEAM', 'team-one')
    await confirmWithEmail(wrapper)
    expect(mockApi.mock.calls.some(([url]) => String(url).endsWith('/payment-action'))).toBe(true)

    await wrapper.setProps({ scopeId: 'team-two' })
    await wrapper.get('[data-testid="billing-change-plan"]').trigger('click')
    await flushPromises()
    action.resolve({
      type: 'hosted_invoice', hostedInvoiceUrl: 'https://invoice.stripe.com/i/test_previous_change',
      expiresAt: new Date(Date.now() + 600_000).toISOString(),
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="billing-plan-change-dialog"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="plan-change-hosted-invoice-link"]').exists()).toBe(false)
    expect(confirmPaymentAction).not.toHaveBeenCalled()
  })
})
