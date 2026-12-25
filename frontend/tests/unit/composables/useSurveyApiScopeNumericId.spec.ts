/**
 * CMP-261226-0021: アンケートのスコープ付き API は、BE のコントローラで scopeId の受け方が違う。
 *
 * - SurveyController（`@PathVariable String scopeId`）は slug で引く。数値 ID を送ると 404。
 * - SurveyQuestionController（`@PathVariable Long scopeId`、パスの種類が変数）は数値 ID だけ。slug は 400。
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
type Call = [string, (api: Api, scopeType: string, scopeId: string) => Promise<unknown>, string]

const slugCalls: Call[] = [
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
  ['getRespondents', (a, t, s) => a.getRespondents(t, s, 9), 'surveys/9/respondents'],
]

const numericCalls: Call[] = [
  [
    'addQuestion',
    (a, t, s) => a.addQuestion(t, s, 9, { questionText: 'q', questionType: 'TEXT', sortOrder: 1 }),
    'surveys/9/questions',
  ],
  ['deleteQuestion', (a, t, s) => a.deleteQuestion(t, s, 9, 3), 'surveys/9/questions/3'],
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

describe.each(scopes)('useSurveyApi ($scopeType) のスコープ ID', (scope) => {
  it.each(slugCalls)('%s: slug のまま送る（数値は BE が 404）', async (_name, call, suffix) => {
    await call(useSurveyApi(), scope.scopeType, scope.slug)
    expect(scopedUrls()).toEqual([`/api/v1/${scope.segment}/${scope.slug}/${suffix}`])
    expect(mocks.getTeam).not.toHaveBeenCalled()
    expect(mocks.getOrganization).not.toHaveBeenCalled()
  })

  it.each(numericCalls)('%s: slug を数値 ID に解決して送る', async (_name, call, suffix) => {
    await call(useSurveyApi(), scope.scopeType, scope.slug)
    expect(scopedUrls()).toEqual([`/api/v1/${scope.segment}/${scope.id}/${suffix}`])
  })

  it.each(numericCalls)('%s: slug の解決失敗は呼び出し元へ届き、送信しない', async (_name, call) => {
    const failure = Object.assign(new Error('forbidden'), { statusCode: 403 })
    mocks.getTeam.mockRejectedValue(failure)
    mocks.getOrganization.mockRejectedValue(failure)
    await expect(call(useSurveyApi(), scope.scopeType, scope.slug)).rejects.toBe(failure)
    expect(mocks.api).not.toHaveBeenCalled()
  })
})
