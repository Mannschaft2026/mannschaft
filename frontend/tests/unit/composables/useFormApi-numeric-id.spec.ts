import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useFormApi } from '~/composables/useFormApi'

/**
 * CMP-261226-0021: BE の form-templates / form-submissions は /{scopeType}/{scopeId}（種類が変数のパス）で
 * `@PathVariable Long scopeId` しか受けない。slug を送ると 400 になるため、API 呼び出しの直前に数値へ解決する。
 */
const { api, getTeam, getOrganization } = vi.hoisted(() => ({
  api: vi.fn(),
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
}))

mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization }))

type Api = ReturnType<typeof useFormApi>
type Scope = 'team' | 'organization'

/** スコープ付き関数の全件。[名前, 呼び出し, 期待するパス（/api/v1/{teams|organizations}/{id} より後ろ）] */
const CASES: [string, (f: Api, s: Scope, id: string) => Promise<unknown>, string][] = [
  ['listTemplates', (f, s, id) => f.listTemplates(s, id), '/form-templates?page=0&size=20'],
  ['getTemplate', (f, s, id) => f.getTemplate(s, id, 3), '/form-templates/3'],
  ['createTemplate', (f, s, id) => f.createTemplate(s, id, { name: 'n' }), '/form-templates'],
  ['updateTemplate', (f, s, id) => f.updateTemplate(s, id, 3, { name: 'n' }), '/form-templates/3'],
  ['deleteTemplate', (f, s, id) => f.deleteTemplate(s, id, 3), '/form-templates/3'],
  ['publishTemplate', (f, s, id) => f.publishTemplate(s, id, 3), '/form-templates/3/publish'],
  ['closeTemplate', (f, s, id) => f.closeTemplate(s, id, 3), '/form-templates/3/close'],
  ['listTemplateSubmissions', (f, s, id) => f.listTemplateSubmissions(s, id, 3), '/form-templates/3/submissions?page=0&size=20'],
  ['approveSubmission', (f, s, id) => f.approveSubmission(s, id, 3, 4), '/form-templates/3/submissions/4/approve'],
  ['rejectSubmission', (f, s, id) => f.rejectSubmission(s, id, 3, 4), '/form-templates/3/submissions/4/reject'],
  ['returnSubmission', (f, s, id) => f.returnSubmission(s, id, 3, 4), '/form-templates/3/submissions/4/return'],
  ['createSubmission', (f, s, id) => f.createSubmission(s, id, { templateId: 3 }), '/form-submissions'],
  ['getSubmission', (f, s, id) => f.getSubmission(s, id, 4), '/form-submissions/4'],
  ['updateSubmission', (f, s, id) => f.updateSubmission(s, id, 4, {}), '/form-submissions/4'],
  ['deleteSubmission', (f, s, id) => f.deleteSubmission(s, id, 4), '/form-submissions/4'],
  ['listMySubmissions', (f, s, id) => f.listMySubmissions(s, id), '/form-submissions/my?page=0&size=20'],
]

beforeEach(() => {
  api.mockReset().mockResolvedValue({ data: {} })
  getTeam.mockReset().mockResolvedValue({ data: { numericId: 11 } })
  getOrganization.mockReset().mockResolvedValue({ data: { numericId: 22 } })
})

describe.each([['team', 'teams', 11], ['organization', 'organizations', 22]] as const)('useFormApi（%s）', (scope, segment, numericId) => {
  it.each(CASES)('%s は slug を数値 ID へ解決して送る', async (_, call, path) => {
    await call(useFormApi(), scope, 'my-slug')
    expect(api.mock.calls[0]![0]).toBe(`/api/v1/${segment}/${numericId}${path}`)
  })

  it.each(CASES)('%s は数値を渡されたら解決の往復をしない', async (_, call, path) => {
    await call(useFormApi(), scope, '7')
    expect(api.mock.calls[0]![0]).toBe(`/api/v1/${segment}/7${path}`)
    expect(getTeam).not.toHaveBeenCalled()
    expect(getOrganization).not.toHaveBeenCalled()
  })

  it.each(CASES)('%s は slug の解決失敗を握りつぶさず、本体の API を呼ばない', async (_, call) => {
    const failure = Object.assign(new Error('not found'), { statusCode: 404 })
    getTeam.mockRejectedValue(failure)
    getOrganization.mockRejectedValue(failure)
    await expect(call(useFormApi(), scope, 'unknown')).rejects.toBe(failure)
    expect(api).not.toHaveBeenCalled()
  })
})
