// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import SocialProfileCard from '~/components/social/SocialProfileCard.vue'
import SettingsRanchSection from '~/components/settings/SettingsRanchSection.vue'
import PaywallLock from '~/components/payment/PaywallLock.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { ClosureState } from '~/constants/featureGates'
import type { SocialProfile } from '~/types/social-profile'
import type { GateCheckResponse } from '~/types/payment'

/**
 * 先行リリース A4-2（CMP-261201-2347・T3）: 個人・設定系の部品が持つ範囲外（閉鎖先）への導線は、
 * 閉鎖中・閉鎖状態が未取得なら描かず（AC-1・AC-4）、開なら従来どおり描く（AC-2）。
 */

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const NuxtLink = { props: ['to'], template: '<a :href="to"><slot /></a>' }
const Button = defineComponent({
  props: { label: { type: String, default: '' } },
  emits: ['click'],
  template: '<button type="button" @click="$emit(\'click\')">{{ label }}</button>',
})

function setup(closure: ClosureState) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useFeatureFlagStore()
  store.closureState = closure
  // 機能別キーは ON のままにして、閉鎖状態だけで出し分けが決まることを確かめる
  store.flags = { FEATURE_BILLING_PAYMENT_ENABLED: true }
  return pinia
}

function links(wrapper: { findAll: (s: string) => { attributes: (n: string) => string | undefined }[] }) {
  return wrapper.findAll('a[href]').map((a) => a.attributes('href'))
}

describe('SocialProfileCard のフォロワー・フォロー中リンク', () => {
  const profile = {
    id: 1, handle: 'h', displayName: 'D', bio: null, avatarUrl: null,
    isActive: true, followerCount: 3, followingCount: 4,
  } as unknown as SocialProfile
  const render = (closure: ClosureState) =>
    mount(SocialProfileCard, {
      props: { profile },
      global: {
        plugins: [setup(closure)],
        mocks: { $t: (k: string) => k },
        stubs: { NuxtLink, Card: { template: '<div><slot name="content" /></div>' } },
      },
    })

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では描かない', (state) => {
    const found = links(render(state))
    expect(found).not.toContain('/profile/followers')
    expect(found).not.toContain('/profile/following')
  })

  it('閉鎖が開なら従来どおり描く', () => {
    const found = links(render('open'))
    expect(found).toContain('/profile/followers')
    expect(found).toContain('/profile/following')
  })
})

describe('SettingsRanchSection の牧場リンク', () => {
  const render = (closure: ClosureState) =>
    mount(SettingsRanchSection, {
      global: {
        plugins: [setup(closure)],
        stubs: { NuxtLink, SectionCard: { template: '<section><slot /></section>' } },
      },
    })

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では描かない', (state) => {
    const found = links(render(state))
    expect(found).not.toContain('/my/ranch')
    expect(found).not.toContain('/my/ranch/results')
  })

  it('閉鎖が開なら従来どおり描く', () => {
    const found = links(render('open'))
    expect(found).toContain('/my/ranch')
    expect(found).toContain('/my/ranch/results')
  })
})

describe('PaywallLock の購入ボタン', () => {
  const gate: GateCheckResponse = {
    accessible: false,
    titleHidden: false,
    requiredItems: [{ paymentItemId: 20, name: '月会費', faceAmount: 3000, satisfied: false, payable: true }],
  }
  const render = (closure: ClosureState) =>
    mount(PaywallLock, {
      props: { gateResult: gate },
      global: { plugins: [setup(closure)], stubs: { Button, NuxtLink } },
    })

  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s では購入ボタンを出さず、案内を出す', (state) => {
    const w = render(state)
    expect(w.find('[data-testid="paywall-unlock"]').exists()).toBe(false)
    expect(w.find('[data-testid="paywall-purchase-unavailable"]').exists()).toBe(true)
  })

  it('閉鎖が開なら従来どおり購入ボタンを出す', () => {
    const w = render('open')
    expect(w.text()).toContain('payment.paywall.unlock')
    expect(w.find('[data-testid="paywall-purchase-unavailable"]').exists()).toBe(false)
  })
})
