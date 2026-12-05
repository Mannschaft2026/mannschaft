import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, nextTick } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from '~/pages/my/charts.vue'

const mocks = vi.hoisted(() => ({ list: vi.fn(), get: vi.fn() }))
mockNuxtImport('useChartApi', () => () => ({ listMyCharts: mocks.list, get: mocks.get }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (value: string) => value }))

const Dialog = defineComponent({ template: '<div><slot /></div>' })
const Badge = defineComponent({ template: '<span />' })
const DashboardEmptyState = defineComponent({ template: '<div />' })

const summary = { id: 10, visitDate: '2026-12-05', status: 'FINALIZED', staffName: '担当', chiefComplaint: null }
const detail = {
  ...summary,
  teamId: 1,
  clientUserId: 2,
  clientName: '顧客',
  staffUserId: 3,
  notes: null,
  nextVisitRecommendation: null,
  isPinned: false,
  sections: { bodyChart: false, colorRecipe: false, beforeAfter: true, questionnaire: false, consent: false },
  photos: [
    { id: 1, chartId: 10, photoType: 'BEFORE', signedUrl: 'https://storage.example.test/chart.jpg?signature=trusted', signedUrlExpiresAt: '2026-12-05T12:15:00Z', caption: null, sortOrder: 0, createdAt: '2026-12-05T12:00:00Z' },
    { id: 2, chartId: 10, photoType: 'AFTER', signedUrl: null, photoUrl: 'https://public.example.test/should-not-render.jpg', caption: null, sortOrder: 1, createdAt: '2026-12-05T12:00:00Z' },
  ],
  version: 1,
  createdAt: '2026-12-05T12:00:00Z',
  updatedAt: '2026-12-05T12:00:00Z',
}

describe('pages/my/charts.vue のカルテ写真', () => {
  beforeEach(() => {
    mocks.list.mockResolvedValue({ data: [summary], meta: { total: 1 } })
    mocks.get.mockResolvedValue({ data: detail })
  })

  it('再取得した署名付きURLだけを表示し、旧photoUrlを描画しない', async () => {
    const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog, Badge, DashboardEmptyState } } })
    await nextTick()
    await wrapper.get('.cursor-pointer').trigger('click')
    await nextTick()
    await nextTick()

    const images = wrapper.findAll('img')
    expect(images).toHaveLength(1)
    expect(images[0].attributes('src')).toBe(detail.photos[0].signedUrl)
    expect(wrapper.html()).not.toContain('should-not-render.jpg')
  })
})
