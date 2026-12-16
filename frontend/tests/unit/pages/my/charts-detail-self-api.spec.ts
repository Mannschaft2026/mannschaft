import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick } from 'vue'
import Page from '~/pages/my/charts.vue'
import type { ChartRecordSummary, MyChartDetail } from '~/types/chart'

/**
 * CMP-261205-2113 AC-15: マイカルテの詳細は本人向けの API（GET /api/v1/charts/me/{id}）で取る。
 * チームのカルテ詳細 API（/api/v1/teams/{teamId}/charts/{id}）は管理者専用になったので呼ばない。
 * teamId が無い（在籍していない・チームが消えた）カルテでも詳細を開ける（M-6: 在籍を問わない）。
 */
const mocks = vi.hoisted(() => ({
  listMyCharts: vi.fn(),
  getMyChart: vi.fn(),
  get: vi.fn(),
  notifyError: vi.fn(),
  handleApiError: vi.fn(),
}))
mockNuxtImport('useChartApi', () => () => ({ listMyCharts: mocks.listMyCharts, getMyChart: mocks.getMyChart, get: mocks.get }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: mocks.notifyError, warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: mocks.handleApiError,
  handleError: mocks.handleApiError,
  resolveMessage: vi.fn(),
  getFieldErrors: vi.fn(() => ({})),
}))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 10, timezone: 'Asia/Tokyo' } }))

const DialogStub = defineComponent({
  name: 'DialogStub',
  props: ['visible', 'header'],
  setup: (props, { slots }) => () => (props.visible ? h('div', { 'data-testid': 'dialog' }, slots.default?.()) : null),
})

const SUMMARY: ChartRecordSummary = {
  id: 7,
  teamId: 5,
  customerUserId: 10,
  visitDate: '2026-08-20',
  chiefComplaint: '肩こり',
  isSharedToCustomer: true,
}

const MY_DETAIL: MyChartDetail = {
  id: 7,
  teamId: 5,
  teamName: 'サロンA',
  customerUserId: 10,
  visitDate: '2026-08-20',
  staffDisplayName: '担当スタッフ',
  chiefComplaint: '肩こり',
  treatmentNote: '施術メモ本文',
  nextRecommendation: '2週間後に再来',
  nextVisitRecommendedDate: '2026-09-03',
  allergyInfo: 'ラテックス',
  photos: [{ id: 1, photoType: 'AFTER', signedUrl: 'https://cdn.example.test/shared.png' }],
}

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

beforeEach(async () => {
  mocks.listMyCharts.mockReset().mockResolvedValue({ data: [SUMMARY], meta: { total: 1 } })
  mocks.getMyChart.mockReset().mockResolvedValue({ data: MY_DETAIL })
  mocks.get.mockReset()
  mocks.notifyError.mockReset()
  mocks.handleApiError.mockReset()
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('pages/my/charts.vue — 本人向けの詳細 API（CMP-261205-2113 AC-15）', () => {
  it('詳細を開くと getMyChart(id) を呼び、チームのカルテ詳細 API は呼ばない', async () => {
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
    await flush()
    await wrapper.get('[data-testid="my-chart-7"]').trigger('click')
    await flush()
    expect(mocks.getMyChart).toHaveBeenCalledWith(7)
    expect(mocks.get).not.toHaveBeenCalled()
    const dialog = wrapper.get('[data-testid="dialog"]')
    expect(dialog.text()).toContain('施術メモ本文')
    expect(dialog.text()).toContain('担当スタッフ')
    // M-3: アレルギー情報は本人にも返す項目
    expect(dialog.text()).toContain('ラテックス')
    expect(dialog.get('img').attributes('src')).toBe('https://cdn.example.test/shared.png')
  })

  it('teamId が無いカルテ（チームを抜けた等）でも詳細を開ける', async () => {
    mocks.listMyCharts.mockResolvedValue({ data: [{ ...SUMMARY, teamId: undefined }], meta: { total: 1 } })
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
    await flush()
    await wrapper.get('[data-testid="my-chart-7"]').trigger('click')
    await flush()
    expect(mocks.getMyChart).toHaveBeenCalledWith(7)
    expect(wrapper.find('[data-testid="dialog"]').exists()).toBe(true)
  })

  it('詳細が 404（共有が外れた等）なら業務エラーとして出し、ダイアログは開かない', async () => {
    const error = { statusCode: 404, response: { status: 404 } }
    mocks.getMyChart.mockRejectedValue(error)
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
    await flush()
    await wrapper.get('[data-testid="my-chart-7"]').trigger('click')
    await flush()
    expect(mocks.handleApiError).toHaveBeenCalledWith(error)
    expect(wrapper.find('[data-testid="dialog"]').exists()).toBe(false)
  })
})
