import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, nextTick } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from '~/pages/teams/[slug]/charts.vue'

const mocks = vi.hoisted(() => ({ list: vi.fn(), get: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' } }))
mockNuxtImport('useChartApi', () => () => ({
  list: mocks.list, get: mocks.get, create: vi.fn(), update: vi.fn(), togglePin: vi.fn(), uploadPhoto: vi.fn(),
}))
mockNuxtImport('useRoleAccess', () => () => ({ loadPermissions: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: vi.fn(() => false) }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (value: string) => value }))

const ChartList = defineComponent({
  props: ['charts'],
  emits: ['select'],
  template: '<button data-testid="select-chart" @click="$emit(\'select\', charts[0])" />',
})
const Dialog = defineComponent({ template: '<div><slot /></div>' })
const BeforeAfterPhoto = defineComponent({ props: ['photos'], template: '<div data-testid="before-after" />' })
const PageHeader = defineComponent({ template: '<div />' })
const PageLoading = defineComponent({ template: '<div />' })
const ChartForm = defineComponent({ template: '<div />' })

const summary = { id: 10, visitDate: '2026-12-05', status: 'FINALIZED', staffName: '担当' }
const detail = {
  ...summary,
  teamId: 1,
  customerDisplayName: '顧客',
  staffDisplayName: '担当',
  sectionsEnabled: { PHOTOS: true },
  photos: [{ id: 1, chartId: 10, photoType: 'BEFORE', signedUrl: 'https://storage.example.test/chart.jpg?signature=trusted', signedUrlExpiresAt: '2026-12-05T12:15:00Z', caption: null, sortOrder: 0, createdAt: '2026-12-05T12:00:00Z' }],
}

describe('pages/teams/[slug]/charts.vue のカルテ写真', () => {
  beforeEach(() => {
    mocks.list.mockResolvedValue({ data: [summary], meta: { total: 1 } })
    mocks.get.mockResolvedValue({ data: detail })
  })

  it('実DTOの sectionsEnabled.PHOTOS が有効なら写真コンポーネントへ署名URLを渡す', async () => {
    const wrapper = await mountSuspended(Page, {
      global: { stubs: { ChartList, Dialog, BeforeAfterPhoto, PageHeader, PageLoading, ChartForm } },
    })
    await nextTick()
    await wrapper.get('[data-testid="select-chart"]').trigger('click')
    await nextTick()
    await nextTick()

    const photo = wrapper.getComponent(BeforeAfterPhoto)
    expect(photo.props('photos')).toEqual(detail.photos)
  })
})
