import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useWorkflowApi } from '~/composables/useWorkflowApi'

/** F-1: スコープ付きの呼び出しは、slug を数値の内部 ID へ解決してから送る（CMP-261226-0021）。 */
const { apiFn, getTeam, getOrganization } = vi.hoisted(() => ({
  apiFn: vi.fn(),
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
}))
mockNuxtImport('useApi', () => () => apiFn)
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization }))

const body = { isSealRequired: false }
type Api = ReturnType<typeof useWorkflowApi>
const calls: [string, (api: Api, type: 'team' | 'organization', id: string) => Promise<unknown>, string][] = [
  ['listTemplates', (a, t, i) => a.listTemplates(t, i), 'workflow-templates?page=0&size=20'],
  ['getTemplate', (a, t, i) => a.getTemplate(t, i, 5), 'workflow-templates/5'],
  ['createTemplate', (a, t, i) => a.createTemplate(t, i, body), 'workflow-templates'],
  ['updateTemplate', (a, t, i) => a.updateTemplate(t, i, 5, { ...body, version: 0 }), 'workflow-templates/5'],
  ['deleteTemplate', (a, t, i) => a.deleteTemplate(t, i, 5), 'workflow-templates/5'],
  ['activateTemplate', (a, t, i) => a.activateTemplate(t, i, 5), 'workflow-templates/5/activate'],
  ['deactivateTemplate', (a, t, i) => a.deactivateTemplate(t, i, 5), 'workflow-templates/5/deactivate'],
  ['listRequests', (a, t, i) => a.listRequests(t, i), 'workflow-requests?page=0&size=20'],
  ['getRequest', (a, t, i) => a.getRequest(t, i, 9), 'workflow-requests/9'],
  ['createRequest', (a, t, i) => a.createRequest(t, i, { templateId: 1 }), 'workflow-requests'],
  ['updateRequest', (a, t, i) => a.updateRequest(t, i, 9, { version: 0 }), 'workflow-requests/9'],
  ['deleteRequest', (a, t, i) => a.deleteRequest(t, i, 9), 'workflow-requests/9'],
  ['submitRequest', (a, t, i) => a.submitRequest(t, i, 9), 'workflow-requests/9/submit'],
  ['withdrawRequest', (a, t, i) => a.withdrawRequest(t, i, 9), 'workflow-requests/9/withdraw'],
]

beforeEach(() => {
  vi.resetAllMocks()
  apiFn.mockResolvedValue({})
  getTeam.mockResolvedValue({ data: { numericId: 11 } })
  getOrganization.mockResolvedValue({ data: { numericId: 22 } })
})

describe('useWorkflowApi のスコープ解決（F-1）', () => {
  it.each(calls)('%s: チーム・組織の slug は数値の ID にして送る', async (_name, call, path) => {
    await call(useWorkflowApi(), 'team', 'my-team')
    await call(useWorkflowApi(), 'organization', 'my-org')
    expect(apiFn.mock.calls.map((c) => c[0])).toEqual([`/api/v1/teams/11/${path}`, `/api/v1/organizations/22/${path}`])
  })

  it('数値の URL 文字列はそのまま使い、詳細 API を呼ばない', async () => {
    await useWorkflowApi().getRequest('team', '7', 9)
    expect(apiFn).toHaveBeenCalledWith('/api/v1/teams/7/workflow-requests/9')
    expect(getTeam).not.toHaveBeenCalled()
  })
})
