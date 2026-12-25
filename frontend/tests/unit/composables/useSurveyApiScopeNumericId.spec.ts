/**
 * CMP-261226-0021: BE の `/api/v1/{scopeType}/{scopeId}/surveys…` は種類が変数のパスのため数値 ID しか受けない。
 * slug を渡されたスコープ付きの呼び出しは、すべて数値 ID へ解決してから送ること。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useSurveyApi } from '~/composables/useSurveyApi'
import type { CreateSurveyRequest } from '~/types/survey'

const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
}))

mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: mocks.getOrganization }))

type Api = ReturnType<typeof useSurveyApi>

const calls: Array<[string, (api: Api, scopeType: string, scopeId: string) => Promise<unknown>, string]> = [
  ['getSurveys', (a, t, s) => a.getSurveys(t, s, { status: 'PUBLISHED' }), 'surveys?status=PUBLISHED'],
  ['getSurveyStats', (a, t, s) => a.getSurveyStats(t, s), 'surveys/stats'],
  ['getSurvey', (a, t, s) => a.getSurvey(t, s, 9), 'surveys/9'],
  [
    'createSurvey',
    (a, t, s) => a.createSurvey(t, s, { title: 't' } as CreateSurveyRequest),
    'surveys',
  ],
  ['updateSurvey', (a, t, s) => a.updateSurvey(t, s, 9, { title: 't' }), 'surveys/9'],
  ['deleteSurvey', (a, t, s) => a.deleteSurvey(t, s, 9), 'surveys/9'],
  ['publishSurvey', (a, t, s) => a.publishSurvey(t, s, 9), 'surveys/9/publish'],
  ['closeSurvey', (a, t, s) => a.closeSurvey(t, s, 9), 'surveys/9/close'],
  [
    'addQuestion',
    (a, t, s) =>
      a.addQuestion(t, s, 9, { questionText: 'q', questionType: 'TEXT', sortOrder: 1 }),
    'surveys/9/questions',
  ],
  ['deleteQuestion', (a, t, s) => a.deleteQuestion(t, s, 9, 3), 'surveys/9/questions/3'],
  ['getRespondents', (a, t, s) => a.getRespondents(t, s, 9), 'surveys/9/respondents'],
]

const scopes = [
  { scopeType: 'TEAM', segment: 'teams', slug: 'my-team', id: 11 },
  { scopeType: 'ORGANIZATION', segment: 'organizations', slug: 'my-org', id: 22 },
] as const

beforeEach(() => {
  mocks.api.mockReset()
  mocks.getTeam.mockReset()
  mocks.getOrganization.mockReset()
  mocks.getTeam.mockResolvedValue({ data: { numericId: 11 } })
  mocks.getOrganization.mockResolvedValue({ data: { numericId: 22 } })
  mocks.api.mockImplementation(async (url: string) => {
    if (url.endsWith('/responses/me')) return { data: [] }
    if (url.includes('/surveys?')) return { data: [] }
    return { data: { policy: {}, questions: [] } }
  })
})

/** スコープ付きパスの呼び出し先（/api/v1/surveys/{id}/… の個別 EP は除く） */
function scopedUrls(): string[] {
  return mocks.api.mock.calls
    .map((c) => String(c[0]))
    .filter((url) => !url.startsWith('/api/v1/surveys/'))
}

describe.each(scopes)('useSurveyApi ($scopeType) のスコープ ID 解決', (scope) => {
  it.each(calls)('%s: slug を数値 ID に解決して送る', async (_name, call, suffix) => {
    await call(useSurveyApi(), scope.scopeType, scope.slug)
    expect(scopedUrls()).toEqual([`/api/v1/${scope.segment}/${scope.id}/${suffix}`])
  })

  it.each(calls)('%s: 数値 ID は詳細 API を呼ばずそのまま送る', async (_name, call, suffix) => {
    await call(useSurveyApi(), scope.scopeType, '5')
    expect(scopedUrls()).toEqual([`/api/v1/${scope.segment}/5/${suffix}`])
    expect(mocks.getTeam).not.toHaveBeenCalled()
    expect(mocks.getOrganization).not.toHaveBeenCalled()
  })

  it.each(calls)('%s: slug の解決失敗は呼び出し元へ届き、送信しない', async (_name, call) => {
    const failure = Object.assign(new Error('forbidden'), { statusCode: 403 })
    mocks.getTeam.mockRejectedValue(failure)
    mocks.getOrganization.mockRejectedValue(failure)
    await expect(call(useSurveyApi(), scope.scopeType, scope.slug)).rejects.toBe(failure)
    expect(mocks.api).not.toHaveBeenCalled()
  })
})
