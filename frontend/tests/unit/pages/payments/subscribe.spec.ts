import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { setActivePinia, createPinia } from 'pinia'
import { defineComponent, nextTick } from 'vue'
import { createMemoryHistory } from 'vue-router'
import type { MembershipApprovalPreview } from '~/types/membershipSubscription'

/**
 * F08.9 P5 加入ページ pages/payments/subscribe/[itemId].vue のフロー UT。
 *
 * 検証観点:
 *   SUB-001: 受益者=自分（既定）で次へ → カード登録の本人確認 → createSetupIntent → カード欄
 *   SUB-002: カード success → confirmPaymentMethod → 加入の本人確認 → subscribe → 完了
 *   SUB-003: subscribe を呼ぶ body は beneficiaryUserId=自分・idempotencyKey 付き
 *   SUB-004: 後見下の子を選んで加入 → beneficiaryUserId=子 ID で subscribe
 *   SUB-005: 409 ALREADY_EXISTS → errorAlreadyExists 文言を表示し確定画面に留まる
 *   SUB-006: 409 NOT_RECURRING → errorNotRecurring 文言にマップ
 *   SUB-007: 3DS 復帰（setup_intent_client_secret クエリ・succeeded）→ confirm → 加入の本人確認 → subscribe 続行
 *   SUB-008: 3DS 復帰で router.replace によりクエリが除去される（secret を残さない）
 *   SUB-010: router.replace が reject しても加入が完了し console.warn が呼ばれる
 *   SUB-011: 3DS 復帰クエリの beneficiaryUserId が switchableChildren に無い → finalizeSubscription 呼ばれず・受益者ステップ表示・warn
 *   SUB-012: children API 失敗（mockRejected）＋クエリ ben=100 → finalizeSubscription 呼ばれず・受益者ステップ表示・warn
 *
 * CMP-261202-0850（受益者スコープ所属チェック・FE 側 AC1/2/9）:
 *   SUB-013: GET /payment-items/{id} が 404（PAYMENT_001）→ itemUnavailable 表示・手順/カード欄なし・子一覧取得なし・loading なし
 *   SUB-014: GET が 403 → 同上
 *   SUB-015: GET が 404/403 以外（500）→ 握りつぶさず genericError 表示でフロー停止
 *   SUB-016: GET 成功 → 従来どおり受益者選択・次へ・加入まで通る（AC1）
 *   SUB-017: 保護者（子選択）ケースで GET 成功 → 子 ID で subscribe（AC2）
 *   SUB-018: subscribe 応答 PAYMENT_001 → itemUnavailable に写像
 *   SUB-019: subscribe 応答 MEMBERSHIP_BILLING_001 → errorPayerNotAuthorized に写像
 */

// ── Stripe / API / guardianship / auth / notification のモック ──
const mockCreateSetupIntent = vi.fn()
const mockConfirmPaymentMethod = vi.fn()
const mockSubscribe = vi.fn()
const mockListMySubscriptions = vi.fn()
vi.mock('~/composables/useMembershipSubscriptionApi', () => ({
  useMembershipSubscriptionApi: () => ({
    createSetupIntent: mockCreateSetupIntent,
    confirmPaymentMethod: mockConfirmPaymentMethod,
    subscribe: mockSubscribe,
    listMySubscriptions: mockListMySubscriptions,
    cancelSubscription: vi.fn(),
    skipSubscription: vi.fn(),
    resumeSubscription: vi.fn(),
  }),
}))

const cardApprovalId = 'card-approval-1'
const subscriptionApprovalId = 'subscription-approval-1'
const mockPrepareApproval = vi.fn()
const mockSendApprovalEmail = vi.fn()
const mockVerifyApprovalEmail = vi.fn()
vi.mock('~/composables/usePaymentApprovalChallenges', () => ({
  usePaymentApprovalChallenges: (base: string | (() => string), payload: () => object) => {
    const path = () => typeof base === 'function' ? base() : base
    return {
      passkeyAvailable: { value: false },
      prepare: () => mockPrepareApproval(path(), payload()),
      sendEmail: (id: string) => mockSendApprovalEmail(path(), id),
      verifyEmail: (id: string, code: string) => mockVerifyApprovalEmail(path(), id, code),
    }
  },
}))

const mockGetPaymentItemById = vi.fn()
vi.mock('~/composables/usePaymentApi', () => ({
  usePaymentApi: () => ({
    getPaymentItemById: mockGetPaymentItemById,
  }),
}))

const mockListSwitchableChildren = vi.fn()
vi.mock('~/composables/useGuardianshipApi', () => ({
  useGuardianshipApi: () => ({
    listSwitchableChildren: mockListSwitchableChildren,
  }),
}))

const mockRetrieveSetupIntent = vi.fn()
vi.mock('~/composables/useStripeSetup', () => ({
  useStripeSetup: () => ({
    retrieveSetupIntent: mockRetrieveSetupIntent,
    getStripe: vi.fn(),
    mountPaymentElement: vi.fn(),
    confirmSetup: vi.fn(),
  }),
}))

vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({
    user: { id: 42, fullName: 'テスト 太郎' },
    loadFromStorage: vi.fn(),
  }),
}))

// useRoute を制御可能にする（3DS 復帰クエリの注入のため）。
// mountSuspended の route オプションは useRoute().query へ確実に反映されないため明示モックする。
// useRouter は Nuxt 内部プラグインが afterEach/beforeResolve 等を使うため、
// これらすべてのメソッドを持つ完全なモックオブジェクトを返す必要がある。
const routeState = {
  path: '/payments/subscribe/7',
  params: { itemId: '7' } as Record<string, string>,
  query: {} as Record<string, string>,
}
mockNuxtImport('useRoute', () => () => routeState)

// router.replace を制御可能にするための vi.fn()。
// SUB-010 で reject させて console.warn を検証する。
const mockRouterReplace = vi.fn().mockResolvedValue(undefined)

// useRouter は Nuxt 内部プラグイン（chunk-reload, navigation-repaint 等）が
// afterEach/beforeResolve 等を使うため、これらすべてを vi.fn() として含むモックを返す。
mockNuxtImport('useRouter', () => () => ({
  options: { history: createMemoryHistory() },
  replace: (...args: unknown[]) => mockRouterReplace(...args),
  push: vi.fn().mockResolvedValue(undefined),
  go: vi.fn(),
  back: vi.fn(),
  forward: vi.fn(),
  beforeEach: vi.fn().mockReturnValue(vi.fn()),
  afterEach: vi.fn().mockReturnValue(vi.fn()),
  beforeResolve: vi.fn().mockReturnValue(vi.fn()),
  onError: vi.fn().mockReturnValue(vi.fn()),
  addRoute: vi.fn(),
  removeRoute: vi.fn(),
  hasRoute: vi.fn().mockReturnValue(false),
  getRoutes: vi.fn().mockReturnValue([]),
  resolve: vi.fn().mockReturnValue({ href: '/', fullPath: '/', matched: [], params: {}, query: {}, hash: '', meta: {}, name: undefined, redirectedFrom: undefined }),
  currentRoute: { value: routeState },
  isReady: vi.fn().mockResolvedValue(undefined),
}))

// StripePaymentForm は Stripe.js に依存するため、success/error を手動 emit できる stub に置換する。
const StripePaymentFormStub = defineComponent({
  name: 'StripePaymentForm',
  props: { clientSecret: { type: String, required: true }, returnUrl: { type: String, required: true } },
  emits: ['success', 'error'],
  template: '<div data-testid="stripe-form-stub" />',
})

const SubscribePage = (await import('~/pages/payments/subscribe/[itemId].vue')).default

/** mountSuspended の共通オプション（StripePaymentForm を stub に差し替え）。 */
function mountWith(routeQuery: Record<string, string> = {}) {
  routeState.path = '/payments/subscribe/7'
  routeState.params = { itemId: '7' }
  routeState.query = { ...routeQuery }
  return mountSuspended(SubscribePage, {
    global: {
      stubs: {
        StripePaymentForm: StripePaymentFormStub,
        Dialog: { props: ['visible'], template: '<div v-if="visible" role="dialog"><slot /></div>' },
      },
    },
  })
}

beforeEach(() => {
  setActivePinia(createPinia())
  mockPrepareApproval.mockReset().mockImplementation(async (path: string, payload: { beneficiaryUserId?: number }) => {
    if (path === '/api/v1/me/payment-methods/setup-intent/approvals') return { data: { approvalId: cardApprovalId } }
    const quote: MembershipApprovalPreview = {
      transactionId: subscriptionApprovalId,
      itemId: 7,
      itemName: '年会費',
      beneficiaryUserId: payload.beneficiaryUserId ?? 42,
      amount: 1000,
      currency: 'JPY',
      interval: 'MONTHLY',
      nextChargeAt: '2027-01-01T00:00:00Z',
    }
    return { data: quote }
  })
  mockSendApprovalEmail.mockReset().mockResolvedValue(undefined)
  mockVerifyApprovalEmail.mockReset().mockResolvedValue(true)
  mockCreateSetupIntent.mockReset()
  mockConfirmPaymentMethod.mockReset()
  mockSubscribe.mockReset()
  mockListMySubscriptions.mockReset().mockResolvedValue({ data: [] })
  mockListSwitchableChildren.mockReset()
  mockRetrieveSetupIntent.mockReset()
  mockRouterReplace.mockReset().mockResolvedValue(undefined)
  mockGetPaymentItemById.mockReset().mockResolvedValue({
    data: { id: 7, meta: { type: 'RECURRING' }, term: null },
  })

  mockListSwitchableChildren.mockResolvedValue({ data: { children: [], blockedChildren: [] } })
  mockCreateSetupIntent.mockResolvedValue({ data: { clientSecret: 'seti_secret_1', setupIntentId: 'seti_1', status: 'requires_payment_method' } })
  mockConfirmPaymentMethod.mockResolvedValue({ data: { saved: true, defaultPaymentMethod: 'pm_1' } })
  mockSubscribe.mockResolvedValue({ data: { id: 'sub_1' } })
})

/** subscribe 呼び出しの body（型安全に取り出すためのヘルパー）。 */
function subscribeBody(callIndex = 0): { beneficiaryUserId: number; idempotencyKey?: string; transactionId: string } {
  return mockSubscribe.mock.calls[callIndex]![1] as {
    beneficiaryUserId: number
    idempotencyKey?: string
    transactionId: string
  }
}

// テスト環境では i18n の locale messages を読み込まないため $t はキーをそのまま返す。
// 文言は data-testid とエラー i18n キー（rendered = key）で検証する。
type Wrapper = Awaited<ReturnType<typeof mountWith>>

async function flush(times = 3): Promise<void> {
  for (let i = 0; i < times; i++) await nextTick()
}

async function clickNext(wrapper: Wrapper): Promise<void> {
  const next = wrapper.find('[data-testid="subscribe-next"]')
  expect(next.exists()).toBe(true)
  await next.trigger('click')
  await flush()
}

async function approveByEmail(wrapper: Wrapper) {
  await wrapper.get('[role="dialog"] [data-testid="email"]').trigger('click')
  await flushPromises()
  await wrapper.get('#purchase-reauth-code').setValue('123456')
  await wrapper.get('[role="dialog"] form').trigger('submit')
  await flushPromises()
}

async function openCardStep(wrapper: Wrapper) {
  await clickNext(wrapper)
  await approveByEmail(wrapper)
}

async function confirmCardAndApproveSubscription(wrapper: Wrapper) {
  wrapper.findComponent(StripePaymentFormStub).vm.$emit('success')
  await flushPromises()
  expect(mockSubscribe).not.toHaveBeenCalled()
  await approveByEmail(wrapper)
}

function errorText(wrapper: Wrapper): string {
  return wrapper.find('[data-testid="subscribe-error"]').text()
}

describe('pages/payments/subscribe/[itemId].vue', () => {
  // この試練で初めてカード登録の確認ダイアログを描画するため、Nuxtの初回読み込みを含めて待つ。
  it('SUB-001: 次へ → カード登録の本人確認 → createSetupIntent → カード欄', async () => {
    const wrapper = await mountWith()
    await flush()

    await clickNext(wrapper)

    expect(mockCreateSetupIntent).not.toHaveBeenCalled()
    await approveByEmail(wrapper)

    expect(mockCreateSetupIntent).toHaveBeenCalledExactlyOnceWith(cardApprovalId)
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(true)
  }, 20_000)

  it('SUB-002/003: カードの確認 → 加入の本人確認 → 本人ID・冪等キー・承認IDを送る', async () => {
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)

    // Stripeの確認後も、加入用の再認証が済むまでは購入しない。
    await confirmCardAndApproveSubscription(wrapper)

    expect(mockConfirmPaymentMethod).toHaveBeenCalledWith({ setupIntentId: 'seti_1' })
    expect(mockSubscribe).toHaveBeenCalledTimes(1)
    // 呼び出し順: confirm が subscribe より前。
    expect(mockConfirmPaymentMethod.mock.invocationCallOrder[0]!)
      .toBeLessThan(mockSubscribe.mock.invocationCallOrder[0]!)

    expect(mockSubscribe.mock.calls[0]![0]).toBe(7)
    const body = subscribeBody()
    expect(body.beneficiaryUserId).toBe(42)
    expect(body.transactionId).toBe(subscriptionApprovalId)
    expect(mockVerifyApprovalEmail.mock.calls).toEqual([
      ['/api/v1/me/payment-methods/setup-intent/approvals', cardApprovalId, '123456'],
      ['/api/v1/payment-items/7/subscribe/approvals', subscriptionApprovalId, '123456'],
    ])
    expect(typeof body.idempotencyKey).toBe('string')
    expect((body.idempotencyKey ?? '').length).toBeGreaterThan(0)

    // 完了ステップが表示される。
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(true)
  })

  it('SUB-004: 後見下の子を選んで加入 → beneficiaryUserId=子 ID で subscribe', async () => {
    mockListSwitchableChildren.mockResolvedValue({
      data: {
        children: [{ childUserId: 99, displayName: '子 花子', stageKey: 'elementary', switchAllowed: true }],
        blockedChildren: [],
      },
    })
    const wrapper = await mountWith()
    await flush()

    // 子のラジオ（2 番目）を選択する。
    const radios = wrapper.findAll('input[type="radio"]')
    expect(radios.length).toBe(2)
    await radios[1]!.setValue()
    await flush()

    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(subscribeBody().beneficiaryUserId).toBe(99)
  })

  it('SUB-005: 409 ALREADY_EXISTS → errorAlreadyExists 文言を表示し確定画面に留まる', async () => {
    mockSubscribe.mockRejectedValue({ data: { error: { code: 'MEMBERSHIP_BILLING_021' } } })
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(errorText(wrapper)).toContain('An active recurring payment already exists')
    // 同じ加入の試行を続けるため、完了済みのカード登録は繰り返さない。
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(false)
    expect(wrapper.find('[data-testid="subscribe-next"]').exists()).toBe(false)
    expect(mockCreateSetupIntent).toHaveBeenCalledTimes(1)
  })

  it('SUB-006: 409 NOT_RECURRING → errorNotRecurring 文言にマップ', async () => {
    mockSubscribe.mockRejectedValue({ data: { error: { code: 'MEMBERSHIP_BILLING_019' } } })
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(errorText(wrapper)).toContain('This fee does not support recurring payments')
  })

  it('SUB-007/008: 3DS 復帰（succeeded）→ confirm → 加入の本人確認 → subscribe 続行・既存 SetupIntent を retrieve', async () => {
    mockRetrieveSetupIntent.mockResolvedValue({
      status: 'ok',
      setupIntent: { id: 'seti_1', status: 'succeeded', payment_method: 'pm_3ds' },
    })
    const wrapper = await mountWith({
      setup_intent_client_secret: 'seti_secret_3ds',
      beneficiaryUserId: '42',
    })
    // onMounted の項目取得 → 復帰処理を待つ。
    await flush(10)

    expect(mockRetrieveSetupIntent).toHaveBeenCalledWith('seti_secret_3ds')
    expect(mockConfirmPaymentMethod).toHaveBeenCalledWith({ setupIntentId: 'seti_1' })
    expect(mockSubscribe).not.toHaveBeenCalled()
    await approveByEmail(wrapper)
    expect(mockSubscribe).toHaveBeenCalledTimes(1)
    expect(subscribeBody().beneficiaryUserId).toBe(42)

    // 復帰時は createSetupIntent を呼ばない（既存 SetupIntent を retrieve するため）。
    expect(mockCreateSetupIntent).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(true)
  })

  it('SUB-009: 3DS 復帰で認証失敗（requires_payment_method）→ authFailed 表示・再試行可', async () => {
    mockRetrieveSetupIntent.mockResolvedValue({
      status: 'ok',
      setupIntent: { id: 'seti_1', status: 'requires_payment_method', payment_method: null },
    })
    const wrapper = await mountWith({
      setup_intent_client_secret: 'seti_secret_fail',
      beneficiaryUserId: '42',
    })
    await flush()

    expect(mockSubscribe).not.toHaveBeenCalled()
    expect(errorText(wrapper)).toContain('Card authentication was not completed')
  })

  it('SUB-010: router.replace が reject しても加入が完了し console.warn が呼ばれる', async () => {
    // 前テスト（SUB-009）の非同期残存処理が確実に終わるよう複数 tick 待機する。
    // SUB-009 の handleRedirectReturn は loadSwitchableChildren / router.replace /
    // retrieveSetupIntent / finalizeSubscription と多段 await を持つため、
    // 残存処理が SUB-010 の mock 設定に干渉しないようにする。
    await flush(10)

    // replace を reject させる（重複ナビゲーション等のシミュレーション）。
    // @nuxt/test-utils の mountSuspended 内部でも router.replace が呼ばれるため、
    // 最初の呼び出し（Nuxt 内部）は成功させ、以降（コンポーネントの handleRedirectReturn）は reject させる。
    let replaceCallCount = 0
    mockRouterReplace.mockImplementation(() => {
      replaceCallCount++
      if (replaceCallCount === 1) return Promise.resolve(undefined)
      return Promise.reject(new Error('NavigationDuplicated: Avoided redundant navigation'))
    })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})

    mockRetrieveSetupIntent.mockResolvedValue({
      status: 'ok',
      setupIntent: { id: 'seti_1', status: 'succeeded', payment_method: 'pm_warn_test' },
    })
    const wrapper = await mountWith({
      setup_intent_client_secret: 'seti_secret_warn',
      beneficiaryUserId: '42',
    })
    await flush(10)

    expect(mockSubscribe).not.toHaveBeenCalled()
    await approveByEmail(wrapper)
    // replace 失敗でも加入フローが継続し完了ステップが表示される。
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(true)
    expect(mockSubscribe).toHaveBeenCalledTimes(1)

    // console.warn が呼ばれ、path は含まれるが secret 値は含まれないこと。
    expect(warnSpy).toHaveBeenCalled()
    const warnArgs = warnSpy.mock.calls.find((args) =>
      String(args[0]).includes('secret クエリの URL 除去に失敗した'),
    )
    expect(warnArgs).toBeDefined()
    // ログに client_secret の値（'seti_secret_warn'）が含まれていないこと。
    expect(JSON.stringify(warnArgs)).not.toContain('seti_secret_warn')

    warnSpy.mockRestore()
  })

  it('SUB-011: 3DS 復帰クエリの beneficiaryUserId が switchableChildren に無い → finalizeSubscription 呼ばれず・受益者ステップ表示・console.warn', async () => {
    // switchableChildren には childUserId=100 の子のみ存在。クエリは 999（どちらでもない）。
    mockListSwitchableChildren.mockResolvedValue({
      data: {
        children: [{ childUserId: 100, displayName: '子 花子', stageKey: 'elementary', switchAllowed: true }],
        blockedChildren: [],
      },
    })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})

    mockRetrieveSetupIntent.mockResolvedValue({
      status: 'ok',
      setupIntent: { id: 'seti_1', status: 'succeeded', payment_method: 'pm_selffall' },
    })
    // beneficiaryUserId=999 → 自分(42)でも子(100)でもない → 自動課金を中断。
    const wrapper = await mountWith({
      setup_intent_client_secret: 'seti_secret_unknown',
      beneficiaryUserId: '999',
    })
    await flush()

    // 自動課金が中断されるため subscribe は呼ばれない。
    expect(mockSubscribe).not.toHaveBeenCalled()
    // 受益者選択ステップへ戻る（subscribe-done は表示されない）。
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(false)
    // エラーメッセージが表示される。
    expect(wrapper.find('[data-testid="subscribe-error"]').exists()).toBe(true)

    // console.warn が呼ばれ、自動課金中断を示すメッセージが含まれること。
    expect(warnSpy).toHaveBeenCalled()
    const warnArgs = warnSpy.mock.calls.find((args) =>
      String(args[0]).includes('ホワイトリスト外のため自動課金を中断'),
    )
    expect(warnArgs).toBeDefined()
    // ログにパスが含まれること。
    expect(JSON.stringify(warnArgs)).toContain(routeState.path)

    warnSpy.mockRestore()
  })

  it('SUB-012: children API 失敗（mockRejected）＋クエリ ben=100 → finalizeSubscription 呼ばれず・受益者ステップ表示・console.warn', async () => {
    // loadSwitchableChildren が API エラーで失敗（空配列にフォールバックする実装）。
    // その後、クエリの beneficiaryUserId=100 は switchableChildren（空）に見つからないため、
    // SELF でも子でも確認できない → 自動課金を中断する。
    mockListSwitchableChildren.mockRejectedValue(new Error('Network error'))
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})

    mockRetrieveSetupIntent.mockResolvedValue({
      status: 'ok',
      setupIntent: { id: 'seti_1', status: 'succeeded', payment_method: 'pm_api_fail' },
    })
    // beneficiaryUserId=100: children API 失敗で空配列 → ホワイトリスト照合不能 → 中断。
    const wrapper = await mountWith({
      setup_intent_client_secret: 'seti_secret_apifail',
      beneficiaryUserId: '100',
    })
    await flush()

    // children API 失敗で switchableChildren が空になり、ben=100 は確認できない。
    // → finalizeSubscription は自動実行されない。
    expect(mockSubscribe).not.toHaveBeenCalled()
    // 受益者選択ステップへ戻る。
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(false)
    // エラーメッセージが表示される。
    expect(wrapper.find('[data-testid="subscribe-error"]').exists()).toBe(true)

    // console.warn が呼ばれること（children API 失敗 + 自動課金中断の両方）。
    expect(warnSpy).toHaveBeenCalled()
    const warnArgs = warnSpy.mock.calls.find((args) =>
      String(args[0]).includes('ホワイトリスト外のため自動課金を中断'),
    )
    expect(warnArgs).toBeDefined()
    // childrenLoaded: 0 が含まれること（API 失敗で空配列の場合）。
    expect(JSON.stringify(warnArgs)).toContain('"childrenLoaded":0')

    warnSpy.mockRestore()
  })
})

describe('CMP-261202-0850 受益者スコープ所属チェック（FE）', () => {
  /** $fetch(ofetch) 由来のエラー形（status と data.error.code）。 */
  function apiError(status: number, code: string) {
    return { statusCode: status, status, data: { error: { code } } }
  }

  function expectBlocked(wrapper: Wrapper): void {
    // 手順・カード欄・次へボタンが描画されない。
    expect(wrapper.find('[data-testid="subscribe-next"]').exists()).toBe(false)
    expect(wrapper.find('input[type="radio"]').exists()).toBe(false)
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(false)
    expect(wrapper.find('ol[aria-label="steps"]').exists()).toBe(false)
    // 無限 loading にならない。
    expect(wrapper.findComponent({ name: 'LoadingBounce' }).exists()).toBe(false)
    // 子一覧取得もしない。
    expect(mockListSwitchableChildren).not.toHaveBeenCalled()
    // 課金系 API も呼ばない。
    expect(mockCreateSetupIntent).not.toHaveBeenCalled()
    expect(mockSubscribe).not.toHaveBeenCalled()
  }

  it('SUB-013: GET 404（PAYMENT_001）→ itemUnavailable・手順/カード欄なし・子一覧取得なし・loading なし', async () => {
    mockGetPaymentItemById.mockRejectedValue(apiError(404, 'PAYMENT_001'))
    const wrapper = await mountWith()
    await flush(10)

    expect(errorText(wrapper)).toContain('This fee could not be found, or it is not available to you')
    expect(wrapper.find('[data-testid="subscribe-back-link"]').text()).toContain('Back to dashboard')
    // 404 は再試行しても結果が変わらないため再試行ボタンを出さない。
    expect(wrapper.find('[data-testid="subscribe-retry"]').exists()).toBe(false)
    expectBlocked(wrapper)
  })

  it('SUB-014: GET 403（COMMON_002）→ itemUnavailable で同様に停止', async () => {
    mockGetPaymentItemById.mockRejectedValue(apiError(403, 'COMMON_002'))
    const wrapper = await mountWith()
    await flush(10)

    expect(errorText(wrapper)).toContain('This fee could not be found, or it is not available to you')
    expectBlocked(wrapper)
  })

  it('SUB-015: GET が 404/403 以外（500）→ 握りつぶさず genericError を表示してフロー停止', async () => {
    mockGetPaymentItemById.mockRejectedValue(apiError(500, 'COMMON_999'))
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const wrapper = await mountWith()
    await flush(10)

    expect(errorText(wrapper)).toContain('An error occurred while processing the payment')
    expectBlocked(wrapper)
    warnSpy.mockRestore()
  })

  it('SUB-016: GET 成功 → 従来どおり受益者選択から加入まで通る（AC1）', async () => {
    const wrapper = await mountWith()
    await flush(10)

    expect(mockGetPaymentItemById).toHaveBeenCalledWith(7)
    expect(wrapper.find('[data-testid="subscribe-error"]').exists()).toBe(false)
    expect(mockListSwitchableChildren).toHaveBeenCalledTimes(1)

    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(subscribeBody().beneficiaryUserId).toBe(42)
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(true)
  })

  it('SUB-017: 保護者（子選択）でも GET 成功なら子 ID で加入できる（AC2）', async () => {
    mockListSwitchableChildren.mockResolvedValue({
      data: {
        children: [{ childUserId: 99, displayName: '子 花子', stageKey: 'elementary', switchAllowed: true }],
        blockedChildren: [],
      },
    })
    const wrapper = await mountWith()
    await flush(10)

    const radios = wrapper.findAll('input[type="radio"]')
    expect(radios.length).toBe(2)
    await radios[1]!.setValue()
    await flush()
    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(subscribeBody().beneficiaryUserId).toBe(99)
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(true)
  })

  it('SUB-018: subscribe 応答 404 PAYMENT_001 → itemUnavailable に写像', async () => {
    mockSubscribe.mockRejectedValue(apiError(404, 'PAYMENT_001'))
    const wrapper = await mountWith()
    await flush(10)
    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(errorText(wrapper)).toContain('This fee could not be found, or it is not available to you')
  })

  it('SUB-019: subscribe 応答 403 MEMBERSHIP_BILLING_001 → errorPayerNotAuthorized に写像', async () => {
    mockSubscribe.mockRejectedValue(apiError(403, 'MEMBERSHIP_BILLING_001'))
    const wrapper = await mountWith()
    await flush(10)
    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(errorText(wrapper)).toContain('You are not authorized to pay for this member')
  })

  it('SUB-020: GET 500 → 再試行ボタン表示・押下で項目取得からやり直し成功すると加入フローへ進む', async () => {
    mockGetPaymentItemById.mockRejectedValueOnce(apiError(500, 'COMMON_999'))
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const wrapper = await mountWith()
    await flush(10)

    const retry = wrapper.find('[data-testid="subscribe-retry"]')
    expect(retry.exists()).toBe(true)
    expect(mockListSwitchableChildren).not.toHaveBeenCalled()

    await retry.trigger('click')
    await flush(10)

    expect(mockGetPaymentItemById).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="subscribe-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="subscribe-retry"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="subscribe-next"]').exists()).toBe(true)
    expect(mockListSwitchableChildren).toHaveBeenCalledTimes(1)
    warnSpy.mockRestore()
  })

  // ── CMP-261203-1520 AC8（FE）: 期末解約予約中の再加入 ──
  it('SUB-022: （最後の砦）subscribe 409 MEMBERSHIP_BILLING_026 → 一覧の validUntil で期末日入り文言・カード入力に戻さない', async () => {
    mockSubscribe.mockRejectedValue({
      statusCode: 409,
      data: { error: { code: 'MEMBERSHIP_BILLING_026' } },
    })
    // 事前検知は通過（競合で直後に予約された想定）→ 409 の最後の砦で一覧から期末日を取る。
    mockListMySubscriptions.mockResolvedValueOnce({ data: [] })
    mockListMySubscriptions.mockResolvedValue({
      data: [
        { id: 's0', paymentItemId: 99, beneficiaryUserId: 42, status: 'ACTIVE', cancelAtPeriodEnd: true, validUntil: '2027-05-31' },
        { id: 's1', paymentItemId: 7, beneficiaryUserId: 42, status: 'ACTIVE', cancelAtPeriodEnd: true, validUntil: '2026-12-31' },
      ],
    })
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(errorText(wrapper)).toMatch(/ends on .*2026.*subscribe again/)
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(false)
    expect(mockCreateSetupIntent).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="subscribe-next"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="subscribe-back-link"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="subscribe-subscriptions-link"]').exists()).toBe(true)
  })

  it('SUB-023: 一覧から期末日を取れない（空・失敗）場合は日付なしの専用文言を出す', async () => {
    mockSubscribe.mockRejectedValue({
      statusCode: 409,
      data: { error: { code: 'MEMBERSHIP_BILLING_026' } },
    })
    mockListMySubscriptions.mockResolvedValueOnce({ data: [] })
    mockListMySubscriptions.mockRejectedValue({ statusCode: 500 })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)
    await confirmCardAndApproveSubscription(wrapper)

    expect(errorText(wrapper)).toContain('end of the billing period')
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(false)
    warnSpy.mockRestore()
  })

  // ── アリシゼーション ALC-5/ALC-7: カード欄の前に期末解約予約を検知・導線 ──
  it('SUB-024: 受益者を選んで次へ → 同じ項目・受益者の予約中契約があればカード欄の前に案内（SetupIntent を作らない）', async () => {
    mockListMySubscriptions.mockResolvedValue({
      data: [
        { id: 's0', paymentItemId: 99, beneficiaryUserId: 42, status: 'ACTIVE', cancelAtPeriodEnd: true, validUntil: '2027-05-31' },
        { id: 's2', paymentItemId: 7, beneficiaryUserId: 77, status: 'ACTIVE', cancelAtPeriodEnd: true, validUntil: '2027-06-30' },
        { id: 's3', paymentItemId: 7, beneficiaryUserId: 42, status: 'ACTIVE', cancelAtPeriodEnd: false, validUntil: '2027-07-31' },
        { id: 's1', paymentItemId: 7, beneficiaryUserId: 42, status: 'ACTIVE', cancelAtPeriodEnd: true, validUntil: '2026-12-31' },
      ],
    })
    const wrapper = await mountWith()
    await flush()
    await clickNext(wrapper)
    await flush(5)

    expect(mockCreateSetupIntent).not.toHaveBeenCalled()
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(false)
    expect(errorText(wrapper)).toMatch(/ends on .*2026.*subscribe again/)
    expect(wrapper.find('[data-testid="subscribe-subscriptions-link"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="subscribe-back-link"]').exists()).toBe(true)
  })

  it('SUB-028: 期末を過ぎて CANCELLED になった契約（cancelAtPeriodEnd=true が残る）は予約中と見なさず加入へ進める', async () => {
    mockListMySubscriptions.mockResolvedValue({
      data: [{ id: 's9', paymentItemId: 7, beneficiaryUserId: 42, status: 'CANCELLED', cancelAtPeriodEnd: true, validUntil: '2026-10-31' }],
    })
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)
    expect(mockCreateSetupIntent).toHaveBeenCalledTimes(1)
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(true)
  })

  it.each(['PENDING', 'PAST_DUE'])('SUB-028b: status=%s の予約中契約も予約中と見なして止める', async (status) => {
    mockListMySubscriptions.mockResolvedValue({
      data: [{ id: 's8', paymentItemId: 7, beneficiaryUserId: 42, status, cancelAtPeriodEnd: true, validUntil: '2026-12-31' }],
    })
    const wrapper = await mountWith()
    await flush()
    await clickNext(wrapper)
    expect(mockCreateSetupIntent).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="subscribe-error"]').exists()).toBe(true)
  })

  it('SUB-029: 予約中で止められても受益者の選択に戻れる（別の受益者を選び直せる）', async () => {
    mockListMySubscriptions.mockResolvedValueOnce({
      data: [{ id: 's1', paymentItemId: 7, beneficiaryUserId: 42, status: 'ACTIVE', cancelAtPeriodEnd: true, validUntil: '2026-12-31' }],
    })
    const wrapper = await mountWith()
    await flush()
    await clickNext(wrapper)
    expect(wrapper.find('[data-testid="subscribe-next"]').exists()).toBe(false)
    const reselect = wrapper.find('[data-testid="subscribe-reselect"]')
    expect(reselect.exists()).toBe(true)
    await reselect.trigger('click')
    await flush(5)
    expect(wrapper.find('[data-testid="subscribe-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="subscribe-next"]').exists()).toBe(true)
  })

  it('SUB-025: 一覧に予約中契約が無ければ従来どおりカード欄へ進む', async () => {
    mockListMySubscriptions.mockResolvedValue({
      data: [{ id: 's3', paymentItemId: 7, beneficiaryUserId: 42, status: 'ACTIVE', cancelAtPeriodEnd: false, validUntil: '2027-07-31' }],
    })
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)
    expect(mockCreateSetupIntent).toHaveBeenCalledTimes(1)
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(true)
  })

  it('SUB-026: 一覧の取得に失敗してもカード欄へ進める（BE の 409 が最後の砦）', async () => {
    mockListMySubscriptions.mockRejectedValue({ statusCode: 500 })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const wrapper = await mountWith()
    await flush()
    await openCardStep(wrapper)
    expect(mockCreateSetupIntent).toHaveBeenCalledTimes(1)
    expect(wrapper.findComponent(StripePaymentFormStub).exists()).toBe(true)
    warnSpy.mockRestore()
  })

  it('SUB-027: itemUnavailable（404）でもダッシュボードに加えて契約一覧へのリンクを出す', async () => {
    mockGetPaymentItemById.mockRejectedValue({ statusCode: 404, status: 404, data: { error: { code: 'PAYMENT_001' } } })
    const wrapper = await mountWith()
    await flush(10)
    expect(wrapper.find('[data-testid="subscribe-back-link"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="subscribe-subscriptions-link"]').exists()).toBe(true)
  })

  it('SUB-021: 3DS 復帰時の GET 一時失敗（500）→ 再試行で復帰処理が続行し加入が完了する', async () => {
    mockGetPaymentItemById.mockRejectedValueOnce(apiError(500, 'COMMON_999'))
    mockRetrieveSetupIntent.mockResolvedValue({
      status: 'ok',
      setupIntent: { id: 'seti_1', status: 'succeeded', payment_method: 'pm_retry3ds' },
    })
    const warnSpy = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const wrapper = await mountWith({ setup_intent_client_secret: 'seti_secret_retry', beneficiaryUserId: '42' })
    await flush(10)

    expect(mockSubscribe).not.toHaveBeenCalled()
    await wrapper.find('[data-testid="subscribe-retry"]').trigger('click')
    await flush(15)

    expect(mockSubscribe).not.toHaveBeenCalled()
    await approveByEmail(wrapper)
    expect(mockSubscribe).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="subscribe-done"]').exists()).toBe(true)
    warnSpy.mockRestore()
  })
})
