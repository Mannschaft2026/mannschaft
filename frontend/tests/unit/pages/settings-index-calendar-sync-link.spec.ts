import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * CMP-260912-0911: 重複していた `/admin/google-calendar` を削除した後も、
 * 正規の Google Calendar 連携ページ `/settings/calendar-sync` へ設定ハブから
 * 到達できることを検証する。
 *
 * `/admin/google-calendar` はどこからもリンクされていなかった（削除の根拠）が、
 * `/settings/calendar-sync` はここで確認する導線一本のみで到達可能なため、
 * この導線が壊れると画面に一切到達できなくなる。
 *
 * 設定ハブの項目は共通部品 `useRouteAvailability().filterAvailable` で出し分ける（先行リリース A4-2。#5705）。
 * `/settings/calendar-sync` は機能別キー `FEATURE_WEBHOOK_SYNC_ENABLED`（`GATE_ROUTE_MAP`）の配下で、
 * キーが OFF・未取得なら feature-gate ミドルウェアが画面ごと塞ぐため、導線も出さない（見えるものは踏める）。
 * よって「出る」ことはキーが ON の状態で検証し、OFF で隠れることも併せて固める（CMP-261217-0858）。
 */

const SettingsIndexPage = (await import('~/pages/settings/index.vue')).default

function setWebhookSyncFlag(enabled: boolean) {
  useFeatureFlagStore().$patch({ closureState: 'open', flags: { FEATURE_WEBHOOK_SYNC_ENABLED: enabled } })
}

async function mountAndOpenIndividualItems() {
  // 開閉状態は useState でテスト間に残るため、毎回たたんだ状態から始める
  useState('settings-show-individual').value = false
  const wrapper = await mountSuspended(SettingsIndexPage)
  // 個別設定一覧はアコーディオンで初期折りたたみのため、開いてから検証する
  // （Phase4Links.spec.ts と同じ作法。ラベルは i18n 化されておりロケール依存のため
  // トグルボタン固有のアイコン pi-list で選択する）。
  const toggleButton = wrapper.findAll('button').find(b => b.find('.pi-list').exists())
  expect(toggleButton).toBeTruthy()
  await toggleButton!.trigger('click')
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('設定ハブ Google Calendar 連携導線', () => {
  it('individualItems に /settings/calendar-sync へのリンクが出る', async () => {
    setWebhookSyncFlag(true)
    const wrapper = await mountAndOpenIndividualItems()
    expect(wrapper.html()).toContain('href="/settings/calendar-sync"')
  })

  it('機能別キー FEATURE_WEBHOOK_SYNC_ENABLED が OFF なら導線を出さない（範囲内の項目は残る）', async () => {
    setWebhookSyncFlag(false)
    const wrapper = await mountAndOpenIndividualItems()
    const html = wrapper.html()
    expect(html).not.toContain('href="/settings/calendar-sync"')
    expect(html).toContain('href="/settings/notifications"')
  })
})
