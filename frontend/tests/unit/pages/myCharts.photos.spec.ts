/**
 * マイカルテの写真（第2回検分・既存の不具合）: BE の ChartPhotoResponse は `signedUrl` を返すのに、ページが
 * `photoUrl` を読んでいたため写真が出なかった。通常は signedUrl の写真を出し、代理（サポート閲覧）中で
 * signedUrl が null のときは画像を出さず「写真は非表示」の案内を出すことを固定する。
 * 詳細は本人向けの API（GET /api/v1/charts/me/{id}、CMP-261205-2113）で取り、代理中は BE（ChartMyFacade）が
 * signedUrl と期限を null にして返す。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { MyChartDetail, MyChartPhoto } from '~/types/chart'

const mocks = vi.hoisted(() => ({
  listMyCharts: vi.fn(),
  getMyChart: vi.fn(),
  get: vi.fn(),
}))
mockNuxtImport('useChartApi', () => () => ({ listMyCharts: mocks.listMyCharts, getMyChart: mocks.getMyChart, get: mocks.get }))

const stubs = {
  PageHeader: true,
  PageLoading: true,
  Badge: true,
  Dialog: { template: '<div class="dialog-stub"><slot /></div>' },
}

function chart(photos: MyChartPhoto[]): MyChartDetail {
  return {
    id: 7, teamId: 3, teamName: 'サロン', customerUserId: 42, staffDisplayName: '担当',
    visitDate: '2026-11-20',
    photos,
  }
}

async function openDetail(photos: MyChartPhoto[]) {
  mocks.listMyCharts.mockResolvedValue({ data: [{ id: 7, teamId: 3, visitDate: '2026-11-20' }], meta: { total: 1 } })
  mocks.getMyChart.mockResolvedValue({ data: chart(photos) })
  const page = await import('~/pages/my/charts.vue')
  const wrapper = await mountSuspended(page.default, { global: { stubs } })
  await flushPromises()
  await wrapper.find('.cursor-pointer').trigger('click')
  await flushPromises()
  expect(mocks.getMyChart).toHaveBeenCalledWith(7)
  expect(mocks.get).not.toHaveBeenCalled()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
})

describe('マイカルテの写真', () => {
  it('通常（代理中でない）は BE の signedUrl の写真を出す', async () => {
    const wrapper = await openDetail([
      { id: 1, photoType: 'BEFORE', signedUrl: 'https://signed.example/b.jpg' },
    ])
    const img = wrapper.find('.dialog-stub img')
    expect(img.exists()).toBe(true)
    expect(img.attributes('src')).toBe('https://signed.example/b.jpg')
    expect(wrapper.text()).not.toContain('Photos are not shown during support viewing')
  })

  it('代理中で signedUrl が null なら画像を出さず非表示の案内を出す', async () => {
    const wrapper = await openDetail([{ id: 1, photoType: 'BEFORE', signedUrl: undefined, signedUrlExpiresAt: undefined }])
    expect(wrapper.find('.dialog-stub img').exists()).toBe(false)
    expect(wrapper.text()).toContain('Photos are not shown during support viewing')
  })
})
