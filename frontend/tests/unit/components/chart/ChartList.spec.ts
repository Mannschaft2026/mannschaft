import { beforeEach, describe, it, expect } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { computed } from 'vue'
import ChartList from '~/components/chart/ChartList.vue'
import { CHART_CAN_MANAGE_KEY } from '~/utils/chartRecord'
import type { ChartRecordSummary } from '~/types/chart'

/**
 * CMP-261204-1816 AC-2・AC-6・AC-12・AC-13・AC-15・AC-16（一覧部品）。
 *   - 顧客名は customerDisplayName、担当名は staffDisplayName（旧 clientName / staffName は BE に無い）
 *   - 名前が欠けている（匿名化・担当未設定）ときは代わりの表記を出す
 *   - BE に status は無いので「確定」「下書き」のバッジを出さない
 *   - ピンは現在値を判断できるよう行（カルテ）ごと通知する
 *   - 新規作成・ピン操作は管理者（ADMIN/DEPUTY_ADMIN）にだけ出す
 */
const ROWS: ChartRecordSummary[] = [
  {
    id: 1,
    teamId: 5,
    customerUserId: 10,
    customerDisplayName: '佐藤花子',
    staffUserId: 2,
    staffDisplayName: '山田スタッフ',
    visitDate: '2026-08-20',
    chiefComplaint: '肩こり',
    isPinned: true,
  },
  {
    // 退会で匿名化されたカルテ（customerUserId・顧客名が null）・担当未設定
    id: 2,
    teamId: 5,
    visitDate: '2026-08-21',
    isPinned: false,
  },
]

async function mountList(canManage: boolean, charts: ChartRecordSummary[] = ROWS) {
  return mountSuspended(ChartList, {
    props: { charts, totalRecords: charts.length },
    global: { provide: { [CHART_CAN_MANAGE_KEY as symbol]: computed(() => canManage) } },
  })
}

beforeEach(async () => {
  // 訳文を ja で照合する（テスト環境のブラウザ言語検出に依存させない）
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('ChartList — BE 形式の一覧表示', () => {
  it('AC-2: 顧客名と担当名を出し、status バッジ（確定・下書き）を出さない', async () => {
    const wrapper = await mountList(true)
    const text = wrapper.text()
    expect(text).toContain('佐藤花子')
    expect(text).toContain('山田スタッフ')
    expect(text).not.toContain('確定')
    expect(text).not.toContain('下書き')
    expect(text).not.toContain('ステータス')
  })

  it('AC-2・AC-15: 顧客名・担当名が無い行（匿名化カルテ）は代わりの表記を出す', async () => {
    const wrapper = await mountList(true)
    const row = wrapper.get('[data-testid="chart-customer-2"]')
    expect(row.text()).toBe('顧客情報なし')
    expect(wrapper.get('[data-testid="chart-staff-2"]').text()).toBe('担当者未設定')
  })

  it('AC-12: 来店日は暦日として整形する（曜日付き）', async () => {
    const wrapper = await mountList(true)
    expect(wrapper.text()).toContain('8月20日（木）')
  })

  it('AC-6: ピンを押すとそのカルテ（現在の isPinned を含む）を通知する', async () => {
    const wrapper = await mountList(true)
    await wrapper.get('[data-testid="chart-pin-1"]').trigger('click')
    const emitted = wrapper.emitted('pin')
    expect(emitted).toHaveLength(1)
    expect(emitted![0]![0]).toMatchObject({ id: 1, isPinned: true })
  })

  it('AC-13: 管理者には新規作成とピン操作を出す', async () => {
    const wrapper = await mountList(true)
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="chart-pin-1"]').exists()).toBe(true)
  })

  it('AC-13: 管理者でなければ新規作成とピン操作を出さない', async () => {
    const wrapper = await mountList(false)
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="chart-pin-1"]').exists()).toBe(false)
  })

  it('AC-16: 0件は i18n の空表示を出す', async () => {
    const wrapper = await mountList(true, [])
    expect(wrapper.get('[data-testid="chart-list-empty"]').text()).toBe('カルテがありません')
  })
})
