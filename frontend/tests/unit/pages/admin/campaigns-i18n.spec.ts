import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import CampaignsPage from '~/pages/admin/campaigns.vue'

/**
 * 割引キャンペーン一覧の状態と割引率が、表示言語の切替に追従する（CMP-260905-2214）。
 */
const getCampaigns = vi.fn()
vi.mock('~/composables/useCampaignApi', () => ({ useCampaignApi: () => ({ getCampaigns }) }))

describe('pages/admin/campaigns.vue の表示言語', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、混んだ環境ではテスト1件の制限時間を超えるため、先に済ませる
  beforeAll(async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('en')
    await $i18n.setLocale('de')
    await $i18n.setLocale('ja')
  }, 60_000)

  beforeEach(() => {
    getCampaigns.mockResolvedValue({
      data: [
        {
          id: 'campaign-1', name: 'Spring', version: 2, revision: 1,
          products: [{ productKind: 'ADDON', productKey: 'CHAT' }], scopeKinds: ['ORG'],
          startsAt: '2026-04-30T15:00:00Z', endsAt: '2026-05-06T15:00:00Z', status: 'PUBLISHED',
          discountBps: 1250, duration: 'FIRST_INVOICE', months: null, usageLimit: null,
        },
      ],
      meta: { hasNext: false, nextCursor: null },
    })
  })

  // Nuxt の初回描画と 3 言語の切替を含むため、この試験だけ CI の負荷に余裕を持たせる。
  it('同じ画面のまま状態と割引率が選択言語に切り替わる', async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('ja')
    const wrapper = await mountSuspended(CampaignsPage)
    await flushPromises()
    for (const text of ['公開済み', '12.5%']) {
      expect(wrapper.text()).toContain(text)
    }

    try {
      await $i18n.setLocale('en')
      await flushPromises()
      for (const text of ['Published', '12.5%']) {
        expect(wrapper.text()).toContain(text)
      }
      expect(wrapper.text()).not.toMatch(/[぀-ヺー-ヿ一-鿿]/)
      await $i18n.setLocale('de')
      await flushPromises()
      expect(wrapper.text()).toContain('Veröffentlicht')
      expect(wrapper.text()).toMatch(/12,5\s*%/)
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 30_000)
})
