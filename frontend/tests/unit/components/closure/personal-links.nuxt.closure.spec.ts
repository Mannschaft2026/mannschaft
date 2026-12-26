// @vitest-environment nuxt
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { setActivePinia } from 'pinia'
import { useNuxtApp } from '#app'
import TimelinePostCard from '~/components/timeline/TimelinePostCard.vue'
import SyncProgressIndicator from '~/components/pwa/SyncProgressIndicator.vue'
import WidgetMyTeams from '~/components/widgets/WidgetMyTeams.vue'
import PaywallModal from '~/components/billing/PaywallModal.vue'
import SpotlightSlot from '~/components/spotlight/SpotlightSlot.vue'
import MemberQrPage from '~/pages/my/member-qr.vue'
import HelpQaPage from '~/pages/help/qa.vue'
import SocialHandlePage from '~/pages/social/[handle].vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { useSyncStore } from '~/stores/useSyncStore'
import { useTeamStore } from '~/stores/useTeamStore'
import { usePaywallStore } from '~/stores/usePaywallStore'
import type { ClosureState } from '~/constants/featureGates'
import type { TimelinePostResponse } from '~/types/timeline'

/**
 * 先行リリース A4-2（CMP-261201-2347・T3）: 閉鎖中・閉鎖状態が未取得なら閉鎖先の導線を出さず（AC-1・AC-4）、
 * 開なら従来どおり出す（AC-2）。Nuxt 環境で実部品を描き、導線の有無だけを確かめる。
 */
vi.setConfig({ testTimeout: 120000, hookTimeout: 120000 })

const api = vi.hoisted(() => ({
  getTeamModules: vi.fn(),
  getByHandle: vi.fn(),
}))
mockNuxtImport('useModuleApi', () => () => ({ getTeamModules: api.getTeamModules }))
mockNuxtImport('useSocialProfileApi', () => () => ({ getByHandle: api.getByHandle }))

const CLOSED_STATES: ClosureState[] = ['closed', 'unknown']

function setClosure(closure: ClosureState) {
  setActivePinia(useNuxtApp().$pinia)
  // 機能別キーは ON のままにして、閉鎖状態だけで出し分けが決まることを確かめる
  useFeatureFlagStore().$patch({
    closureState: closure,
    flags: { FEATURE_BILLING_PAYMENT_ENABLED: true, FEATURE_PROMOTION_ENABLED: true, FEATURE_WEBHOOK_SYNC_ENABLED: true },
  })
}

beforeEach(() => {
  api.getTeamModules.mockReset()
  api.getByHandle.mockReset()
})

function hrefs(wrapper: { findAll: (s: string) => { attributes: (n: string) => string | undefined }[] }) {
  return wrapper.findAll('a[href]').map((a) => a.attributes('href'))
}

describe('TimelinePostCard の村バッジ', () => {
  const villagePost = {
    id: 1,
    scope: { scopeType: 'VILLAGE', scopeId: '1', scopeVillageId: 55, name: '山の村' },
    author: { userId: 3, socialProfileId: null, postedAsType: null, postedAsId: null },
    user: { id: 3, displayName: '山田', avatarUrl: null },
    content: { content: 'こんにちは', isPinned: false },
    stats: { replyCount: 0, repostCount: 0 },
    mitayo: false,
    mitayoCount: 0,
    isBookmarked: false,
    attachments: [],
  } as unknown as TimelinePostResponse

  const render = () => mountSuspended(TimelinePostCard, { props: { post: villagePost }, route: '/timeline' })

  it.each(CLOSED_STATES)('閉鎖状態 %s では村へのリンクにしない（バッジ名は残る）', async (state) => {
    setClosure(state)
    const w = await render()
    expect(hrefs(w)).not.toContain('/villages/55')
    expect(w.text()).toContain('山の村')
  })

  it('閉鎖が開なら村へのリンクにする', async () => {
    setClosure('open')
    expect(hrefs(await render())).toContain('/villages/55')
  })
})

describe('SyncProgressIndicator のコンフリクトバッジ', () => {
  const render = async () => {
    useSyncStore().$patch({ conflicts: [{ clientId: 'c1', path: '/x', message: 'm' }] })
    return mountSuspended(SyncProgressIndicator)
  }

  it.each(CLOSED_STATES)('閉鎖状態 %s では /sync/conflicts へのリンクを出さない', async (state) => {
    setClosure(state)
    expect(hrefs(await render())).not.toContain('/sync/conflicts')
  })

  it('閉鎖が開なら従来どおり出す', async () => {
    setClosure('open')
    expect(hrefs(await render())).toContain('/sync/conflicts')
  })
})

describe('WidgetMyTeams の予約リンク', () => {
  const render = async () => {
    useTeamStore().$patch({
      myTeams: [{ id: 1, slug: 'tigers', name: 'タイガース', nickname1: null, iconUrl: null, role: 'MEMBER', template: 'SPORTS', memberCount: 3 }],
    })
    api.getTeamModules.mockResolvedValue({ data: [{ moduleSlug: 'reservation', isEnabled: true }] })
    const w = await mountSuspended(WidgetMyTeams)
    await flushPromises()
    return w
  }

  it.each(CLOSED_STATES)('閉鎖状態 %s では予約リンクを出さず、チームへのリンクは残る', async (state) => {
    setClosure(state)
    const found = hrefs(await render())
    expect(found).not.toContain('/teams/tigers/reservations')
    expect(found).toContain('/teams/tigers')
  })

  it('閉鎖が開なら従来どおり予約リンクを出す', async () => {
    setClosure('open')
    expect(hrefs(await render())).toContain('/teams/tigers/reservations')
  })
})

describe('PaywallModal のプラン CTA', () => {
  const render = async () => {
    usePaywallStore().$patch({
      visible: true,
      message: null,
      details: { featureKey: 'x.y', addonAvailable: false, plansContaining: ['PRO'] },
    })
    const w = await mountSuspended(PaywallModal)
    await flushPromises()
    return w
  }
  const cta = () => document.body.querySelector('[data-testid="paywall-modal-primary-cta"]')

  it.each(CLOSED_STATES)('閉鎖状態 %s ではプランへ進む主 CTA を出さない', async (state) => {
    setClosure(state)
    await render()
    expect(document.body.querySelector('[data-testid="paywall-modal-close"]')).not.toBeNull()
    expect(cta()).toBeNull()
  })

  it('閉鎖が開なら従来どおり主 CTA を出す', async () => {
    setClosure('open')
    await render()
    expect(cta()).not.toBeNull()
  })
})

describe('PaywallModal の割引購入', () => {
  it.each(CLOSED_STATES)('閉鎖状態 %s の有償アドオンでは割引購入を出さない', async (state) => {
    setClosure(state)
    usePaywallStore().$patch({ visible: true, message: null, details: { featureKey: 'x.y', addonAvailable: true, addonPriceJpy: 1000, scopeKind: 'USER', scopeId: 7 } })
    const wrapper = await mountSuspended(PaywallModal)
    await flushPromises()
    expect(document.body.querySelector('[data-testid="paywall-campaign-option"]')).toBeNull()
    wrapper.unmount()
  })
  it('開放中の有償アドオンでは割引購入を表示する', async () => {
    setClosure('open')
    usePaywallStore().$patch({ visible: true, message: null, details: { featureKey: 'x.y', addonAvailable: true, addonPriceJpy: 1000, scopeKind: 'USER', scopeId: 7 } })
    const wrapper = await mountSuspended(PaywallModal)
    await flushPromises()
    expect(document.body.querySelector('[data-testid="paywall-campaign-option"]')).not.toBeNull()
    wrapper.unmount()
  })
})

describe('SpotlightSlot のアップグレード導線', () => {
  const item = { source: 'AFFILIATE', affiliate: { provider: 'AMAZON', affiliateUrl: 'https://example.invalid/a' } }
  const render = () => mountSuspended(SpotlightSlot, { props: { item: item as never, placement: 'DASHBOARD_TILE' } })

  it.each(CLOSED_STATES)('閉鎖状態 %s ではアップグレード導線を出さない', async (state) => {
    setClosure(state)
    const w = await render()
    expect(w.find('[data-testid="spotlight-affiliate"]').exists()).toBe(true)
    expect(w.find('[data-testid="spotlight-upgrade"]').exists()).toBe(false)
  })

  it('閉鎖が開なら従来どおり出す', async () => {
    setClosure('open')
    expect((await render()).find('[data-testid="spotlight-upgrade"]').exists()).toBe(true)
  })
})

describe('pages/my/member-qr のウォレットリンク', () => {
  it.each(CLOSED_STATES)('閉鎖状態 %s では /wallet へのリンクを出さない', async (state) => {
    setClosure(state)
    const w = await mountSuspended(MemberQrPage, { global: { stubs: { LoyaltyMemberQrPanel: true } } })
    expect(hrefs(w)).not.toContain('/wallet')
  })

  it('閉鎖が開なら従来どおり出す', async () => {
    setClosure('open')
    const w = await mountSuspended(MemberQrPage, { global: { stubs: { LoyaltyMemberQrPanel: true } } })
    expect(hrefs(w)).toContain('/wallet')
  })
})

describe('pages/help/qa のチュートリアル誘導', () => {
  it.each(CLOSED_STATES)('閉鎖状態 %s ではオンボーディングへの誘導を出さない', async (state) => {
    setClosure(state)
    const w = await mountSuspended(HelpQaPage)
    expect(hrefs(w)).not.toContain('/my/onboarding')
  })

  it('閉鎖が開なら従来どおり出す', async () => {
    setClosure('open')
    const w = await mountSuspended(HelpQaPage)
    expect(hrefs(w)).toContain('/my/onboarding')
  })
})

describe('pages/social/[handle] のフォロワー・フォロー中リンク', () => {
  const profile = {
    id: 9, userId: 99, handle: 'taro', displayName: '太郎', bio: null, avatarUrl: null,
    isActive: true, isFollowing: false, followerCount: 3, followingCount: 4,
  }
  const render = async () => {
    api.getByHandle.mockResolvedValue(profile)
    const w = await mountSuspended(SocialHandlePage, { route: '/social/taro', global: { stubs: { FollowerList: true } } })
    await flushPromises()
    return w
  }

  it.each(CLOSED_STATES)('閉鎖状態 %s ではフォロワー・フォロー中の一覧へのリンクを出さない', async (state) => {
    setClosure(state)
    const found = hrefs(await render())
    expect(found).not.toContain('/users/99/followers')
    expect(found).not.toContain('/users/99/following')
  })

  it('閉鎖が開なら従来どおり出す', async () => {
    setClosure('open')
    const found = hrefs(await render())
    expect(found).toContain('/users/99/followers')
    expect(found).toContain('/users/99/following')
  })
})
