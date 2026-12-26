import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import TeamReservationGuideContent from '~/components/reservation/TeamReservationGuideContent.vue'

/**
 * TeamReservationGuideContent.vue（チーム予約ガイド・タブ別内容）ユニットテスト — 番人
 *
 * 背景: マスター評「現状のガイドでは作成者の私でさえ使い方がわからない」を受け、
 * ガイドを isAdmin 一括出し分けから activeTab（開いていたタブ）連動へ全面書き直しした
 * （第三弾第一波C）。本テストは activeTab の切り替えで正しいタブのセクション見出しが
 * 描画されることを固定し、タブ非連動への後退（再発）を防ぐ番人とする。
 *
 * 観点:
 *   AC-1: activeTab=0（予約する）で「マトリックスの見方」系の見出しが描画される
 *   AC-2: activeTab=2（予約対象の管理）で「予約対象を作る」系の初期セットアップ見出しが描画される
 *   AC-3（F03.4.5 §5.2）: resourceName prop が呼称差し込み箇所（setup1_title 等）に反映される
 *
 * 注: テスト環境の既定ロケールは en。i18n 実解決の描画文字列（英語）で検証する
 *     （MenuManager.spec.ts 等の既存パターンを踏襲）。
 *     resourceName 未指定時は「Bookable Item」相当のフォールバック（呼称差し込み前と文言が一致）。
 */
describe('TeamReservationGuideContent.vue タブ別ガイド', () => {
  it('AC-1: activeTab=0（予約する）でマトリックスの見方セクションが描画される', async () => {
    const wrapper = await mountSuspended(TeamReservationGuideContent, {
      props: { canManageReservation: false, activeTab: 0 },
    })

    expect(wrapper.text()).toContain('Reading the matrix')
    expect(wrapper.text()).toContain('Booking flow')
    // 予約一覧・予約対象の管理タブの見出しは描画されない（タブ連動の裏取り）
    expect(wrapper.text()).not.toContain('Create Bookable Item')
  })

  it('AC-2: activeTab=2（予約対象の管理）で初期セットアップ①のセクションが描画される（resourceName未指定=DEFAULTフォールバック）', async () => {
    const wrapper = await mountSuspended(TeamReservationGuideContent, {
      props: { canManageReservation: true, activeTab: 2 },
    })

    // F03.4.5 §3.2 管理タブ再編: ①営業時間（新設）→②予約対象→③メニュー→④週間スケジュール
    expect(wrapper.text()).toContain('1. Set business hours')
    expect(wrapper.text()).toContain('2. Create Bookable Item')
    expect(wrapper.text()).toContain('Create a weekly schedule')
    // 予約するタブの見出しは描画されない（タブ連動の裏取り）
    expect(wrapper.text()).not.toContain('Reading the matrix')
  })

  it('AC-3（F03.4.5 §5.2）: resourceName="Seat" 指定時、初期セットアップ見出し・手順に「Seat」が差し込まれる', async () => {
    const wrapper = await mountSuspended(TeamReservationGuideContent, {
      props: { canManageReservation: true, activeTab: 2, resourceName: 'Seat' },
    })

    expect(wrapper.text()).toContain('2. Create Seat')
    expect(wrapper.text()).toContain('Add Seat')
    // DEFAULT フォールバック文言が漏れて残っていないこと（差し込み漏れの検出）
    expect(wrapper.text()).not.toContain('Create Bookable Item')
  })

  it('AC-4（CMP-261225-0240）: 予約を管理できない人の activeTab=2 は、呼び方の設定のカードだけを描画する', async () => {
    const wrapper = await mountSuspended(TeamReservationGuideContent, {
      props: { canManageReservation: false, activeTab: 2 },
    })

    expect(wrapper.text()).toContain('Change what bookable items are called')
    expect(wrapper.text()).toContain('Manage reservations')
    // 管理できない操作（営業時間・予約対象の作成・週間スケジュール）の手順は出さない
    expect(wrapper.text()).not.toContain('1. Set business hours')
    expect(wrapper.text()).not.toContain('Create Bookable Item')
    expect(wrapper.text()).not.toContain('Create a weekly schedule')
  })

  it('AC-4（CMP-261225-0240）: 予約を管理できない人は managementSection 指定でも呼び方の設定のカードだけ', async () => {
    const wrapper = await mountSuspended(TeamReservationGuideContent, {
      props: { canManageReservation: false, activeTab: 2, managementSection: 'lines' },
    })

    expect(wrapper.text()).toContain('Change what bookable items are called')
    expect(wrapper.text()).not.toContain('Create Bookable Item')
  })
})
