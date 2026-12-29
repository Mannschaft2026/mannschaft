import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useFormApi } from '~/composables/useFormApi'

/**
 * CMP-261226-0021: BE の form-templates / form-submissions は /{scopeType}/{scopeId}（種類が変数のパス）で
 * `@PathVariable Long scopeId` しか受けない。slug を送ると 400 になる。
 * slug の解決は画面が行い、useFormApi は数値 ID だけを受ける（CMP-261226-0551）。解決の失敗でフォームの API を
 * 呼ばないことは、pages の forms-index（チーム・組織）と forms-admin の templates・submissions が確かめる。
 */
const { api, put, getTeam, getOrganization } = vi.hoisted(() => ({
  api: vi.fn(),
  put: vi.fn(),
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
}))

vi.mock('ofetch', async importOriginal => ({ ...await importOriginal<typeof import('ofetch')>(), ofetch: put }))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization }))

type Api = ReturnType<typeof useFormApi>
type Scope = 'team' | 'organization'

/** スコープ付き関数の全件。[名前, 呼び出し, 期待するパス（/api/v1/{teams|organizations}/{id} より後ろ）] */
const CASES: [string, (f: Api, s: Scope, id: number) => Promise<unknown>, string][] = [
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
  ['submitSubmission', (f, s, id) => f.submitSubmission(s, id, 4), '/form-submissions/4/submit'],
  ['uploadSubmissionFile', (f, s, id) => f.uploadSubmissionFile(s, id, 4, 'k', new File(['a'], 'a.png', { type: 'image/png' })), '/form-submissions/4/upload-url'],
  ['deleteSubmission', (f, s, id) => f.deleteSubmission(s, id, 4), '/form-submissions/4'],
  ['listMySubmissions', (f, s, id) => f.listMySubmissions(s, id), '/form-submissions/my?page=0&size=20'],
]

beforeEach(() => {
  api.mockReset().mockResolvedValue({ data: {} })
  put.mockReset().mockResolvedValue(undefined)
  getTeam.mockReset()
  getOrganization.mockReset()
})

describe.each([['team', 'teams', 11], ['organization', 'organizations', 22]] as const)('useFormApi（%s）', (scope, segment, numericId) => {
  it.each(CASES)('%s は数値 ID のパスへ送り、解決の往復をしない', async (_, call, path) => {
    await call(useFormApi(), scope, numericId)
    expect(api.mock.calls[0]![0]).toBe(`/api/v1/${segment}/${numericId}${path}`)
    expect(getTeam).not.toHaveBeenCalled()
    expect(getOrganization).not.toHaveBeenCalled()
  })
})
