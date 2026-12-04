import { describe, expect, it } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import PaywallLock from './PaywallLock.vue'
import type { GateCheckResponse, RequiredPaymentItem } from '~/types/payment'

/**
 * CMP-261203-1523: ペイウォールで購入できない閲覧者（非所属・純SUPPORTER・非所属の保護者）に購入ボタンを出さず、
 * 案内文＋スコープのページへのリンクを出す（AC-1 / AC-2 / AC-9）。
 */
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const ButtonStub = {
  props: ['label'],
  emits: ['click'],
  template: '<button type="button" data-testid="paywall-unlock" @click="$emit(\'click\')">{{ label }}</button>',
}
const NuxtLinkStub = {
  props: ['to'],
  template: '<a data-testid="paywall-scope-link" :href="to"><slot /></a>',
}

function item(overrides: Partial<RequiredPaymentItem> = {}): RequiredPaymentItem {
  return { paymentItemId: 20, name: '月会費', faceAmount: 3000, satisfied: false, payable: false, ...overrides }
}

function locked(items: RequiredPaymentItem[]): GateCheckResponse {
  return { accessible: false, titleHidden: false, requiredItems: items }
}

/** PaywallLock の props（gateResult は必須。scopeLink / scopeKind / loading は任意）。 */
interface PaywallLockProps {
  loading?: boolean
  gateResult: GateCheckResponse | null
  scopeLink?: string | null
  scopeKind?: 'TEAM' | 'ORGANIZATION' | null
}

async function mount(props: PaywallLockProps) {
  return mountSuspended(PaywallLock, {
    props,
    global: { stubs: { Button: ButtonStub, NuxtLink: NuxtLinkStub } },
  })
}

describe('PaywallLock（CMP-261203-1523 購入可否の出し分け）', () => {
  it('AC-1: payable=true の項目には購入ボタンを出し、案内文は出さない', async () => {
    const wrapper = await mount({ gateResult: locked([item({ payable: true })]), scopeLink: '/teams/alpha', scopeKind: 'TEAM' })

    expect(wrapper.findAll('[data-testid="paywall-unlock"]')).toHaveLength(1)
    expect(wrapper.text()).toContain('payment.paywall.unlock')
    expect(wrapper.text()).not.toContain('payment.paywall.notPayable')
    expect(wrapper.find('[data-testid="paywall-scope-link"]').exists()).toBe(false)
  })

  it('AC-2: payable=false ならボタンを出さず、案内文とチームのページへのリンクを出す。項目名・金額は表示する', async () => {
    const wrapper = await mount({ gateResult: locked([item()]), scopeLink: '/teams/alpha', scopeKind: 'TEAM' })

    expect(wrapper.find('[data-testid="paywall-unlock"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('payment.paywall.notPayable')
    const link = wrapper.get('[data-testid="paywall-scope-link"]')
    expect(link.attributes('href')).toBe('/teams/alpha')
    expect(link.text()).toBe('payment.paywall.goToTeam')
    expect(wrapper.text()).toContain('payment.paywall.requiredItem')
    expect(wrapper.text()).toMatch(/3,000/)
  })

  it('AC-2: 組織スコープでは「組織のページを見る」リンクになる', async () => {
    const wrapper = await mount({ gateResult: locked([item()]), scopeLink: '/organizations/beta', scopeKind: 'ORGANIZATION' })

    const link = wrapper.get('[data-testid="paywall-scope-link"]')
    expect(link.attributes('href')).toBe('/organizations/beta')
    expect(link.text()).toBe('payment.paywall.goToOrganization')
  })

  it('CMP-261205-0005: スコープのページへのリンクはタップ領域を高さ 44px 以上にする（FE 規約 min-h-11）', async () => {
    const wrapper = await mount({ gateResult: locked([item()]), scopeLink: '/teams/alpha', scopeKind: 'TEAM' })

    expect(wrapper.get('[data-testid="paywall-scope-link"]').classes()).toEqual(
      expect.arrayContaining(['min-h-11', 'inline-flex', 'items-center']),
    )
  })

  it('AC-9: payable が欠落した応答（旧 BE）ではボタンを出さない（fail-closed）', async () => {
    const legacy = { paymentItemId: 20, name: '月会費', faceAmount: 3000, satisfied: false } as unknown as RequiredPaymentItem
    const wrapper = await mount({ gateResult: locked([legacy]), scopeLink: null })

    expect(wrapper.find('[data-testid="paywall-unlock"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('payment.paywall.notPayable')
  })

  it('AC-9: scopeLink が null なら案内文だけでリンクは出さない', async () => {
    const wrapper = await mount({ gateResult: locked([item()]), scopeLink: null })

    expect(wrapper.text()).toContain('payment.paywall.notPayable')
    expect(wrapper.find('[data-testid="paywall-scope-link"]').exists()).toBe(false)
  })

  it('scopeLink を渡さない呼び出し（任意プロップ）でも案内文だけを出す', async () => {
    const wrapper = await mount({ gateResult: locked([item()]) })

    expect(wrapper.text()).toContain('payment.paywall.notPayable')
    expect(wrapper.find('[data-testid="paywall-scope-link"]').exists()).toBe(false)
  })

  it('payable と非 payable が混在するときは payable の項目にだけボタンを出し、案内文も出す', async () => {
    const wrapper = await mount({
      gateResult: locked([item({ paymentItemId: 20, payable: true }), item({ paymentItemId: 21, name: '別会費', payable: false })]),
      scopeLink: '/teams/alpha',
      scopeKind: 'TEAM',
    })

    expect(wrapper.findAll('[data-testid="paywall-unlock"]')).toHaveLength(1)
    expect(wrapper.text()).toContain('payment.paywall.notPayable')
  })

  it('titleHidden=true は従来どおり項目・ボタン・案内文を出さない', async () => {
    const wrapper = await mount({ gateResult: { accessible: false, titleHidden: true, requiredItems: [] }, scopeLink: '/teams/alpha', scopeKind: 'TEAM' })

    expect(wrapper.text()).toContain('payment.paywall.hiddenContent')
    expect(wrapper.text()).not.toContain('payment.paywall.notPayable')
    expect(wrapper.find('[data-testid="paywall-unlock"]').exists()).toBe(false)
  })
})
