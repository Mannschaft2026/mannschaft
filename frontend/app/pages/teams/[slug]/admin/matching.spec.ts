import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { LocationQuery } from 'vue-router'
import MatchingAdminPage from './matching.vue'

const route: { params: { slug: string }; query: LocationQuery } = {
  params: { slug: 'own-team' },
  query: { tab: 'received', requestId: '7', proposalId: '22' },
}
const api = vi.hoisted(() => ({
  getTeam: vi.fn(), getTeamRequests: vi.fn(), getRequest: vi.fn(), getProposals: vi.fn(),
  acceptProposal: vi.fn(), rejectProposal: vi.fn(),
}))

mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: api.getTeam }))
mockNuxtImport('useMatchingApi', () => () => api)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn() }))

const request = { id: 7, team: { id: 10 }, content: { title: '募集' }, status: { proposalCount: 1 } }
const meta = { page: 0, size: 20, total: 1, totalPages: 1 }

describe('チーム管理の受信応募', () => {
  beforeEach(() => {
    route.query = { tab: 'received', requestId: '7', proposalId: '22' }
    api.getTeam.mockReset().mockResolvedValue({ data: { numericId: 10 } })
    api.getTeamRequests.mockReset().mockResolvedValue({ data: [request], meta })
    api.getRequest.mockReset().mockResolvedValue({ data: request })
    api.getProposals.mockReset().mockResolvedValue({
      data: [{ id: 22, requestId: 7, proposingTeamId: 20, content: {}, status: { status: 'PENDING' }, proposedDates: [] }], meta,
    })
    api.acceptProposal.mockReset()
    api.rejectProposal.mockReset()
  })

  it('slug ではなく取得済みのチーム実IDでページング済み募集と応募を読む', async () => {
    await mountSuspended(MatchingAdminPage)
    await flushPromises()
    expect(api.getTeamRequests).toHaveBeenCalledWith(10, { page: 0, size: 20 })
    expect(api.getProposals).toHaveBeenCalledWith(7, { page: 0, size: 20 })
  })

  it.each([
    ['受信応募一覧', { tab: 'received' }, false],
    ['募集のみの個別表示', { tab: 'received', requestId: '7' }, true],
  ])('%sは任意ID未指定をNaNにせずロードを完了する', async (_name, query, loadsProposals) => {
    route.query = query
    const wrapper = await mountSuspended(MatchingAdminPage)
    await flushPromises()

    expect(wrapper.findComponent({ name: 'PageLoading' }).exists()).toBe(false)
    expect(api.getTeamRequests).toHaveBeenCalledWith(10, { page: 0, size: 20 })
    if (loadsProposals) expect(api.getProposals).toHaveBeenCalledWith(7, { page: 0, size: 20 })
    else expect(api.getRequest).not.toHaveBeenCalled()
  })

  it('別チームの募集IDなら応募APIを呼ばず対象なしとして扱う', async () => {
    api.getRequest.mockResolvedValue({ data: { ...request, team: { id: 99 } } })
    const wrapper = await mountSuspended(MatchingAdminPage)
    await flushPromises()
    expect(api.getProposals).not.toHaveBeenCalled()
    expect(wrapper.findComponent({ name: 'DashboardEmptyState' }).exists()).toBe(true)
  })

  it('チーム詳細で403なら共通の拒否表示にし、募集・応募を取得しない', async () => {
    api.getTeam.mockRejectedValueOnce({ statusCode: 403 })
    const wrapper = await mountSuspended(MatchingAdminPage)
    await flushPromises()

    expect(wrapper.findComponent({ name: 'ScopeNotFound' }).exists()).toBe(true)
    expect(api.getTeamRequests).not.toHaveBeenCalled()
    expect(api.getProposals).not.toHaveBeenCalled()
  })

  it('応募が先頭ページ外でも既存のページングAPIをたどって所属を確認する', async () => {
    api.getProposals.mockResolvedValueOnce({ data: [], meta: { ...meta, total: 21, totalPages: 2 } })
      .mockResolvedValueOnce({ data: [{ id: 22, requestId: 7, proposingTeamId: 20, content: {}, status: { status: 'PENDING' }, proposedDates: [] }], meta: { ...meta, page: 1, total: 21, totalPages: 2 } })
    await mountSuspended(MatchingAdminPage)
    await flushPromises()
    expect(api.getProposals).toHaveBeenNthCalledWith(2, 7, { page: 1, size: 20 })
  })
})
