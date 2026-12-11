import { describe, expect, it, vi, afterEach, beforeEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'
import NotificationCreditQuotaNotice from './NotificationCreditQuotaNotice.vue'
import type { NotificationCreditBalance } from '~/types/notification-credit'

/**
 * 戦役 CMP-261201-2347 陣 A3-2（マスター裁可 3）: 通知クレジットの無料枠（組織ごと月 10,000 通）で止める運用で、
 * 「上限に近い」「上限到達で送信停止（72 時間の猶予後）」を利用者に知らせる表示。
 * 閾値は BE の既存アラート（9,000 通＝90%）に合わせる。決済が閉じている（purchasable=false）間は購入を促さない。
 */
function balance(over: Partial<NotificationCreditBalance> = {}): NotificationCreditBalance {
  return {
    freeUsedThisMonth: 0,
    freeQuota: 10000,
    creditBalance: 0,
    inGracePeriod: false,
    gracePeriodEndsAt: null,
    gracePeriodDebt: 0,
    ...over,
  }
}

async function mountNotice(b: NotificationCreditBalance, purchasable = false) {
  return mountSuspended(NotificationCreditQuotaNotice, { props: { balance: b, purchasable } })
}

describe('NotificationCreditQuotaNotice', () => {
  beforeEach(async () => {
    // 文言の検証は日本語ロケールで行う（テスト環境の既定ロケールに依存しない）。
    await useNuxtApp().$i18n.setLocale('ja')
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('残りの無料枠を常に表示する', async () => {
    const wrapper = await mountNotice(balance({ freeUsedThisMonth: 1234 }))
    const remaining = wrapper.find('[data-testid="quota-remaining"]')
    expect(remaining.exists()).toBe(true)
    expect(remaining.text()).toContain('8,766')
    expect(remaining.text()).toContain('10,000')
    expect(wrapper.find('[data-testid="quota-near-limit"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="quota-reached"]').exists()).toBe(false)
  })

  it('90% 未満では警告を出さない（8,999 通）', async () => {
    const wrapper = await mountNotice(balance({ freeUsedThisMonth: 8999 }))
    expect(wrapper.find('[data-testid="quota-near-limit"]').exists()).toBe(false)
  })

  it('90% 以上で「上限に近い」と、上限到達で 72 時間の猶予後に止まる旨を出す（閉鎖中は購入を促さない）', async () => {
    const wrapper = await mountNotice(balance({ freeUsedThisMonth: 9000 }))
    const near = wrapper.find('[data-testid="quota-near-limit"]')
    expect(near.exists()).toBe(true)
    expect(near.text()).toContain('72')
    expect(near.text()).not.toContain('購入')
  })

  it('上限に達して猶予前なら「上限到達」と、次の送信から 72 時間後に止まる旨を出す', async () => {
    const wrapper = await mountNotice(balance({ freeUsedThisMonth: 10000 }))
    const reached = wrapper.find('[data-testid="quota-reached"]')
    expect(reached.exists()).toBe(true)
    expect(reached.text()).toContain('72')
    expect(reached.text()).not.toContain('購入')
    expect(wrapper.find('[data-testid="quota-near-limit"]').exists()).toBe(false)
  })

  it('猶予期間中は停止日時を出す（閉鎖中は翌月 1 日に戻る旨、購入は促さない）', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-10T00:00:00+09:00'))
    const wrapper = await mountNotice(balance({
      freeUsedThisMonth: 10000,
      inGracePeriod: true,
      gracePeriodEndsAt: '2026-12-12T09:00:00',
      gracePeriodDebt: 120,
    }))
    const grace = wrapper.find('[data-testid="quota-grace"]')
    expect(grace.exists()).toBe(true)
    expect(grace.text()).toContain('2026')
    expect(grace.text()).toContain('1日')
    expect(grace.text()).not.toContain('購入')
  })

  it('猶予期間を過ぎたら送信停止中と出す', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-20T00:00:00+09:00'))
    const wrapper = await mountNotice(balance({
      freeUsedThisMonth: 10000,
      inGracePeriod: true,
      gracePeriodEndsAt: '2026-12-12T09:00:00',
    }))
    expect(wrapper.find('[data-testid="quota-blocked"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="quota-grace"]').exists()).toBe(false)
  })

  it('決済が開いている（purchasable）ときは購入で継続できる旨を出す（回帰）', async () => {
    const wrapper = await mountNotice(balance({ freeUsedThisMonth: 10000 }), true)
    expect(wrapper.find('[data-testid="quota-reached"]').text()).toContain('購入')
  })

  it('クレジット残高で賄える間は止まらないので、停止予告ではなく消費中と出す', async () => {
    const wrapper = await mountNotice(balance({ freeUsedThisMonth: 10000, creditBalance: 500 }), true)
    expect(wrapper.find('[data-testid="quota-credits-in-use"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="quota-reached"]').exists()).toBe(false)
  })
})
