/**
 * CMP-261226-0021: アンケート一覧 API（SurveyController）はスコープを slug で引く。
 * 数値 ID を送ると 404 になるため、「今やること」パネルも slug で呼ぶ。
 */
import { describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DashboardActionPanel from '~/components/dashboard/DashboardActionPanel.vue'

const getSurveys = vi.hoisted(() => vi.fn())

mockNuxtImport('useSurveyApi', () => () => ({ getSurveys }))
mockNuxtImport('useTeamStore', () => () => ({
  myTeams: [{ id: 1, slug: 'my-team', name: 'チーム' }],
  fetchMyTeams: vi.fn(),
}))
mockNuxtImport('useOrganizationStore', () => () => ({
  myOrganizations: [{ id: 2, slug: 'my-org', name: '組織' }],
  fetchMyOrganizations: vi.fn(),
}))

describe('DashboardActionPanel のアンケート取得', () => {
  it('チーム・組織の slug で一覧を取る', async () => {
    getSurveys.mockResolvedValue({ data: [] })
    await mountSuspended(DashboardActionPanel)
    await flushPromises()
    expect(getSurveys).toHaveBeenCalledWith('TEAM', 'my-team', expect.anything())
    expect(getSurveys).toHaveBeenCalledWith('ORGANIZATION', 'my-org', expect.anything())
  })
})
