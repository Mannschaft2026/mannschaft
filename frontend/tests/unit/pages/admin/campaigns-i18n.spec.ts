import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import CampaignsPage from '~/pages/admin/campaigns.vue'

/**
 * 割引キャンペーン一覧の金額・期間・状態・対象が、表示言語の切替に追従する（CMP-260905-2214）。
 * BE に一覧 API が無く実機では一覧の行を出せないため、行の表示はここで確かめる。
 */
const getCampaigns = vi.fn()
vi.mock('~/composables/useCampaignApi', () => ({ useCampaignApi: () => ({ getCampaigns }) }))

describe('pages/admin/campaigns.vue の表示言語', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、混んだ環境ではテスト1件の制限時間を超えるため、先に済ませる
  beforeAll(async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('en')
    await $i18n.setLocale('ja')
  }, 60_000)

  beforeEach(() => {
    getCampaigns.mockResolvedValue({
      data: [
        {
          id: 1, name: 'Spring', description: null, discountType: 'FIXED_AMOUNT', discountValue: 1500,
          target: 'MODULE', targetModuleId: 'CHAT', targetPackageId: null,
          startDate: '2026-05-01', endDate: '2026-05-06', status: 'CANCELLED', createdAt: '2026-04-10T00:00:00Z',
        },
      ],
    })
  })

  // 表示言語の切替は毎回、その言語のファイル一式の読み込みを伴う。混んだ環境では既定の5秒を超えるため、上限を延ばす
  it('ja の表示は従来と同じで、en へ切り替えると同じ画面のまま英語になる', async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('ja')
    const wrapper = await mountSuspended(CampaignsPage)
    await flushPromises()
    for (const text of ['1,500円', 'モジュール', 'キャンセル', '2026/05/01 〜 2026/05/06']) {
      expect(wrapper.text()).toContain(text)
    }

    try {
      await $i18n.setLocale('en')
      await flushPromises()
      for (const text of ['¥1,500', 'Module', 'Cancelled', '05/01/2026 – 05/06/2026']) {
        expect(wrapper.text()).toContain(text)
      }
      expect(wrapper.text()).not.toMatch(/[぀-ヺー-ヿ一-鿿]/)
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)
})
