import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick } from 'vue'

/**
 * CMP-261203-1520 AC12（FE）: 会費契約管理画面 pages/me/payments/subscriptions.vue の
 * 適格喪失（ELIGIBILITY_LOST）期末解約表示と resume ゲートのエラー写像。
 *
 *   ELG-001: cancelAtPeriodEnd=true かつ ELIGIBILITY_LOST → 「所属終了」専用の文言（USER の cancelScheduled とは別）
 *   ELG-002: USER の期末解約予約は従来の cancelScheduled 文言のまま
 *   ELG-003: PAYER_WITHDRAWAL は払い手退会専用の文言
 *   ELG-004: 予約中（cancelAtPeriodEnd=true）は再開ボタンを出さない（スキップ中でも）
 *   ELG-005: スキップ中かつ予約なしなら再開ボタンを出す（従来動作）
 *   ELG-006: resume が 404 PAYMENT_001 → resumeIneligible（汎用 actionError に潰さない）
 *   ELG-007: resume が 409 SUBSCRIPTION_NOT_ACTIVE（MEMBERSHIP_BILLING_016）→ resumeNotActive
 *   ELG-008: resume が予約中を理由とする 409（その他コード）→ resumeEnding（026）
 *   ELG-009: resume のその他の失敗は actionError のまま
 *
 * CMP-261203-2305 AC9（FE）: 受益者本人（子）には保護者が払う契約を出さない。
 *   BOP-001: 一覧は払い手スコープの listMySubscriptions（GET /api/v1/me/membership-subscriptions）だけで取得し、
 *            受益者視点の一覧を引かない（BE は payer_user_id で絞るため、子の一覧に保護者 P の契約は入らない）
 *   BOP-002: 子のログイン（BE の応答が空）では空表示になり、解約・スキップ・再開の操作ボタンが1つも出ない
 *   BOP-003: BOP-002 の検出方法の対照（払い手本人の契約なら操作ボタンが見つかる）
 */

const mockList = vi.fn()
const mockResume = vi.fn()
vi.mock('~/composables/useMembershipSubscriptionApi', () => ({
  useMembershipSubscriptionApi: () => ({
    listMySubscriptions: mockList,
    cancelSubscription: vi.fn(),
    skipSubscription: vi.fn(),
    resumeSubscription: mockResume,
    subscribe: vi.fn(),
    createSetupIntent: vi.fn(),
    confirmPaymentMethod: vi.fn(),
  }),
}))

const notificationError = vi.fn()
const notificationSuccess = vi.fn()
mockNuxtImport('useNotification', () => () => ({
  error: notificationError,
  success: notificationSuccess,
  warn: vi.fn(),
  info: vi.fn(),
}))

const Page = (await import('~/pages/me/payments/subscriptions.vue')).default

function item(over: Record<string, unknown> = {}) {
  return {
    id: 'sub-1',
    paymentItemId: 7,
    itemName: '年会費',
    beneficiaryUserId: 42,
    beneficiaryDisplayName: '太郎',
    payerUserId: 42,
    scopeKind: 'TEAM',
    scopeId: 1,
    status: 'ACTIVE',
    billingInterval: 'MONTHLY',
    faceAmount: 1000,
    currency: 'JPY',
    nextBillingDate: '2026-12-25',
    validUntil: '2026-12-31',
    cancelAtPeriodEnd: false,
    cancelReason: null,
    skipUntil: null,
    ...over,
  }
}

const DialogStub = defineComponent({
  props: { visible: Boolean },
  setup(_, { slots }) {
    return () => h('div', [slots.default?.(), slots.footer?.()])
  },
})

async function flush(times = 5) {
  for (let i = 0; i < times; i++) await nextTick()
}

async function mountPage(items: unknown[]) {
  mockList.mockResolvedValue({ data: items })
  const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
  await flush()
  return wrapper
}

interface PageVm {
  openDialog: (action: 'cancel' | 'skip' | 'resume', sub: unknown) => void
  confirmAction: () => Promise<void>
}

async function doResume(wrapper: Awaited<ReturnType<typeof mountPage>>, sub: unknown) {
  const vm = wrapper.vm as unknown as PageVm
  vm.openDialog('resume', sub)
  await vm.confirmAction()
  await flush()
}

beforeEach(() => {
  mockList.mockReset()
  mockResume.mockReset()
  notificationError.mockReset()
  notificationSuccess.mockReset()
})

describe('pages/me/payments/subscriptions.vue（適格喪失・resume ゲート）', () => {
  it('ELG-001: ELIGIBILITY_LOST の期末解約予約は「所属終了」専用文言を表示する', async () => {
    const wrapper = await mountPage([item({ cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST' })])
    expect(wrapper.find('[data-testid="subscription-ending-eligibility-lost"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('membership has ended')
    expect(wrapper.find('[data-testid="subscription-ending-user"]').exists()).toBe(false)
  })

  it('ELG-002: USER の期末解約予約は従来の cancelScheduled 文言', async () => {
    const wrapper = await mountPage([item({ cancelAtPeriodEnd: true, cancelReason: 'USER' })])
    expect(wrapper.find('[data-testid="subscription-ending-user"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="subscription-ending-eligibility-lost"]').exists()).toBe(false)
  })

  it('ELG-003: PAYER_WITHDRAWAL は払い手退会専用文言', async () => {
    const wrapper = await mountPage([item({ cancelAtPeriodEnd: true, cancelReason: 'PAYER_WITHDRAWAL' })])
    expect(wrapper.find('[data-testid="subscription-ending-payer-withdrawal"]').exists()).toBe(true)
  })

  it('ELG-004: 予約中は再開ボタンを出さない（スキップ中でも）', async () => {
    const wrapper = await mountPage([
      item({ cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST', skipUntil: '2027-01-25' }),
    ])
    expect(wrapper.find('[data-testid="subscription-resume"]').exists()).toBe(false)
  })

  it('ELG-005: スキップ中かつ予約なしなら再開ボタンを出す', async () => {
    const wrapper = await mountPage([item({ skipUntil: '2027-01-25' })])
    expect(wrapper.find('[data-testid="subscription-resume"]').exists()).toBe(true)
  })

  it('ELG-006: resume 404 PAYMENT_001 → resumeIneligible', async () => {
    const sub = item({ skipUntil: '2027-01-25' })
    const wrapper = await mountPage([sub])
    mockResume.mockRejectedValue({ statusCode: 404, data: { error: { code: 'PAYMENT_001' } } })
    await doResume(wrapper, sub)
    expect(notificationError).toHaveBeenCalledWith(expect.stringContaining('no longer applies'))
  })

  it('ELG-007: resume 409 SUBSCRIPTION_NOT_ACTIVE（MEMBERSHIP_BILLING_016）→ resumeNotActive', async () => {
    const sub = item({ skipUntil: '2027-01-25' })
    const wrapper = await mountPage([sub])
    mockResume.mockRejectedValue({ statusCode: 409, data: { error: { code: 'MEMBERSHIP_BILLING_016' } } })
    await doResume(wrapper, sub)
    expect(notificationError).toHaveBeenCalledWith(expect.stringContaining('not active'))
  })

  it('ELG-008: resume 409 MEMBERSHIP_BILLING_026（予約中）→ resumeEnding', async () => {
    const sub = item({ skipUntil: '2027-01-25' })
    const wrapper = await mountPage([sub])
    mockResume.mockRejectedValue({ statusCode: 409, data: { error: { code: 'MEMBERSHIP_BILLING_026' } } })
    await doResume(wrapper, sub)
    expect(notificationError).toHaveBeenCalledWith(expect.stringContaining('scheduled to end'))
  })

  it('ELG-008b: resume のその他の 409 は actionError（予約中と断定しない）', async () => {
    const sub = item({ skipUntil: '2027-01-25' })
    const wrapper = await mountPage([sub])
    mockResume.mockRejectedValue({ statusCode: 409, data: { error: { code: 'MEMBERSHIP_BILLING_999' } } })
    await doResume(wrapper, sub)
    expect(notificationError).toHaveBeenCalledWith(expect.stringContaining('Operation failed'))
  })

  it('ELG-010: 期末解約予約中は「次回お支払い日」を出さず、利用期限は出す', async () => {
    const wrapper = await mountPage([item({ cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST' })])
    expect(wrapper.text()).not.toContain('Next billing date')
    expect(wrapper.text()).toContain('Valid until')
  })

  it('ELG-011: 予約なしなら従来どおり「次回お支払い日」を出す', async () => {
    const wrapper = await mountPage([item()])
    expect(wrapper.text()).toContain('Next billing date')
  })

  it('ELG-012: 予約中はスキップ中の表示を出さず、終了予告だけを出す', async () => {
    const wrapper = await mountPage([
      item({ cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST', skipUntil: '2027-01-25' }),
    ])
    expect(wrapper.text()).not.toContain('Paused this month')
    expect(wrapper.find('[data-testid="subscription-ending-eligibility-lost"]').exists()).toBe(true)
  })

  it('ELG-013: 保護者が見る（受益者≠払い手）ときは受益者名と項目名を所属終了の注記に含める', async () => {
    const wrapper = await mountPage([
      item({ cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST', beneficiaryUserId: 99, beneficiaryDisplayName: '花子' }),
    ])
    const text = wrapper.find('[data-testid="subscription-ending-eligibility-lost"]').text()
    expect(text).toContain('花子')
    expect(text).toContain('年会費')
  })

  it('ELG-014: 本人（受益者=払い手）の注記は項目名を含み、受益者名は含まない', async () => {
    const wrapper = await mountPage([
      item({ cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST', beneficiaryDisplayName: '太郎' }),
    ])
    const text = wrapper.find('[data-testid="subscription-ending-eligibility-lost"]').text()
    expect(text).toContain('年会費')
    expect(text).not.toContain('太郎')
  })

  it('ELG-015: CANCELLED の契約には期末解約の予告（未来形）を出さない', async () => {
    const wrapper = await mountPage([
      item({ status: 'CANCELLED', cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST' }),
      item({ id: 'sub-2', status: 'CANCELLED', cancelAtPeriodEnd: true, cancelReason: 'USER' }),
      item({ id: 'sub-3', status: 'EXPIRED', cancelAtPeriodEnd: true, cancelReason: 'PAYER_WITHDRAWAL' }),
    ])
    expect(wrapper.find('[data-testid="subscription-ending-eligibility-lost"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="subscription-ending-user"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="subscription-ending-payer-withdrawal"]').exists()).toBe(false)
  })

  it('ELG-016: 受益者名が無く受益者≠払い手のときは、受益者向けの汎用文言（自分向けにしない）', async () => {
    const wrapper = await mountPage([
      item({ cancelAtPeriodEnd: true, cancelReason: 'ELIGIBILITY_LOST', beneficiaryUserId: 99, beneficiaryDisplayName: null }),
    ])
    const text = wrapper.find('[data-testid="subscription-ending-eligibility-lost"]').text()
    expect(text).toContain("member's membership has ended")
    expect(text).not.toContain('Your membership')
  })

  it('ELG-009: resume のその他の失敗（500）は actionError', async () => {
    const sub = item({ skipUntil: '2027-01-25' })
    const wrapper = await mountPage([sub])
    mockResume.mockRejectedValue({ statusCode: 500, data: { error: { code: 'COMMON_999' } } })
    await doResume(wrapper, sub)
    expect(notificationError).toHaveBeenCalledWith(expect.stringContaining('Operation failed'))
  })
})

describe('pages/me/payments/subscriptions.vue（受益者本人には保護者払いの契約を出さない・CMP-261203-2305 AC9）', () => {
  it('BOP-001: 一覧は払い手スコープの listMySubscriptions だけで取得する（引数なし・1回だけ）', async () => {
    await mountPage([])
    expect(mockList).toHaveBeenCalledTimes(1)
    expect(mockList).toHaveBeenCalledWith()
  })

  it('BOP-002: 子のログイン（払い手スコープの応答が空）では空表示になり、操作ボタンを1つも出さない', async () => {
    const wrapper = await mountPage([])
    expect(wrapper.text()).toContain('You have no active recurring payments')
    expect(wrapper.find('[data-testid="subscription-resume"]').exists()).toBe(false)
    // 行ごとの操作ボタン（再開 pi-play・今月スキップ pi-pause・解約 pi-times）は1つも描画されない
    // （確認ダイアログのフッター〔キャンセル・実行〕は行の操作ではないので数えない）。
    expect(wrapper.findAll('.pi-play, .pi-pause, .pi-times')).toHaveLength(0)
    expect(wrapper.findAll('button').filter((b) => /Skip this month|Resume/.test(b.text()))).toHaveLength(0)
    expect(wrapper.text()).not.toContain('年会費')
  })

  it('BOP-003（対照）: 払い手本人の契約が返れば、同じ検出方法で行の操作ボタン（スキップ・解約）が見つかる', async () => {
    const wrapper = await mountPage([item()])
    expect(wrapper.findAll('.pi-pause').length).toBeGreaterThan(0)
    expect(wrapper.findAll('.pi-times').length).toBeGreaterThan(0)
  })
})
