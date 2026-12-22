import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick } from 'vue'
import Page from '~/pages/my/charts.vue'
import type { ChartRecordSummary, MyChartDetail } from '~/types/chart'

/**
 * CMP-261204-1816 AC-8・AC-12・AC-16: マイカルテが BE 形式（ChartRecordSummaryResponse / ChartRecordResponse）で表示できる。
 * BE のマイカルテ一覧は担当名（staffDisplayName）を null で返す（M9・BE 側は別 CMP）。
 * 旧実装は staffName / status / notes / photos[].photoUrl を読んでおり、詳細で photos が無いと例外になっていた。
 */
const mocks = vi.hoisted(() => ({
  listMyCharts: vi.fn(),
  get: vi.fn(),
  notifyError: vi.fn(),
  handleApiError: vi.fn(),
}))
// CMP-261205-2113: 詳細は本人向けの getMyChart（/api/v1/charts/me/{id}）で取る
mockNuxtImport('useChartApi', () => () => ({ listMyCharts: mocks.listMyCharts, getMyChart: mocks.get }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: mocks.notifyError, warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: mocks.handleApiError,
  handleError: mocks.handleApiError,
  resolveMessage: vi.fn(),
  getFieldErrors: vi.fn(() => ({})),
}))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 10, timezone: 'America/Los_Angeles' } }))

const DialogStub = defineComponent({
  name: 'DialogStub',
  props: ['visible', 'header'],
  setup: (props, { slots }) => () => (props.visible ? h('div', { 'data-testid': 'dialog' }, slots.default?.()) : null),
})

const SUMMARY: ChartRecordSummary = {
  id: 7,
  teamId: 5,
  customerUserId: 10,
  customerDisplayName: '自分',
  staffUserId: 3,
  // M9: BE のマイカルテ一覧は担当名を返さない
  visitDate: '2026-08-20',
  chiefComplaint: '肩こり',
  isSharedToCustomer: true,
}

const DETAIL: MyChartDetail = {
  id: 7,
  teamId: 5,
  visitDate: '2026-08-20',
  chiefComplaint: '肩こり',
  treatmentNote: '施術メモ本文',
  nextRecommendation: '2週間後に再来',
  nextVisitRecommendedDate: '2026-09-03',
  // CMP-261205-2113 M-3: 本人向けの写真はスタッフのメモ（note）を持たない。alt は写真の種別の訳
  photos: [{ id: 1, photoType: 'AFTER', signedUrl: 'https://cdn.example.test/a.png' }],
}

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

beforeEach(() => {
  mocks.listMyCharts.mockReset().mockResolvedValue({ data: [SUMMARY], meta: { total: 1 } })
  mocks.get.mockReset().mockResolvedValue({ data: DETAIL })
  mocks.notifyError.mockReset()
  mocks.handleApiError.mockReset()
})

beforeEach(async () => {
  // 訳文を ja で照合する（テスト環境のブラウザ言語検出に依存させない）
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('pages/my/charts.vue — BE 形式での表示（AC-8）', () => {
  it('一覧: 担当名が null なら代わりの表記を出し、status バッジを出さない', async () => {
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
    await flush()
    const card = wrapper.get('[data-testid="my-chart-7"]')
    expect(card.text()).toContain('担当者未設定')
    expect(card.text()).toContain('肩こり')
    expect(card.text()).not.toContain('確定')
    expect(card.text()).not.toContain('下書き')
    // AC-12: 来店日は暦日（西側TZでも 8/19 にならない）
    expect(card.text()).toContain('8月20日（木）')
  })

  it('詳細: 施術メモ・次回推奨・写真（signedUrl）を例外なく表示する', async () => {
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
    await flush()
    await wrapper.get('[data-testid="my-chart-7"]').trigger('click')
    await flush()
    expect(mocks.get).toHaveBeenCalledWith(7)
    const dialog = wrapper.get('[data-testid="dialog"]')
    expect(dialog.text()).toContain('施術メモ本文')
    expect(dialog.text()).toContain('2週間後に再来')
    expect(dialog.text()).toContain('9月3日（木）')
    expect(dialog.text()).toContain('担当者未設定')
    const img = dialog.get('img')
    expect(img.attributes('src')).toBe('https://cdn.example.test/a.png')
    expect(img.attributes('alt')).toBe('アフター')
  })

  it('詳細: photos が無い応答でも例外にならない', async () => {
    mocks.get.mockResolvedValue({ data: { ...DETAIL, photos: undefined } })
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
    await flush()
    await wrapper.get('[data-testid="my-chart-7"]').trigger('click')
    await flush()
    expect(wrapper.get('[data-testid="dialog"]').text()).toContain('施術メモ本文')
    expect(mocks.handleApiError).not.toHaveBeenCalled()
  })

  it('AC-16: 0件は i18n の空表示を出す', async () => {
    mocks.listMyCharts.mockResolvedValue({ data: [], meta: { total: 0 } })
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
    await flush()
    expect(wrapper.text()).toContain('カルテがありません')
  })
})
