/**
 * CMP-261228-0549: サポート閲覧中は、匿名アンケートの自分の回答（BE が必ず 403 で拒む）を取りに行かない。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useSurveyApi } from '~/composables/useSurveyApi'

const mocks = vi.hoisted(() => ({ api: vi.fn(), support: { isActive: false } }))

mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn() }))
mockNuxtImport('useOrganizationApi', () => () => ({ getOrganization: vi.fn() }))
mockNuxtImport('useSupportAccessStore', () => () => mocks.support)

const DETAIL = '/api/v1/teams/my-team/surveys/9'
const MINE = '/api/v1/surveys/9/responses/me'

async function open(isActive: boolean, isAnonymous: boolean) {
  mocks.support.isActive = isActive
  mocks.api.mockImplementation((path: string) =>
    Promise.resolve({ data: path === MINE ? [{ questionId: 1 }] : { id: 9, policy: { isAnonymous } } }))
  const { data } = await useSurveyApi().getSurvey('TEAM', 'my-team', 9)
  return { paths: mocks.api.mock.calls.map(([path]) => path), hasResponded: data.hasResponded }
}

describe('useSurveyApi.getSurvey: 結果を伏せた理由（CMP-261231-0026）', () => {
  beforeEach(() => mocks.api.mockReset())

  it.each([
    ['BEFORE_CLOSE', 'BEFORE_CLOSE'],
    ['FEW_RESPONDENTS', 'FEW_RESPONDENTS'],
    [null, null],
    [undefined, null],
  ])('応答の %s を %s として画面へ渡す', async (wire, expected) => {
    mocks.support.isActive = false
    mocks.api.mockImplementation((path: string) =>
      Promise.resolve({
        data: path === MINE ? [] : { id: 9, policy: { isAnonymous: true }, resultsWithheldReason: wire },
      }))
    const { data } = await useSurveyApi().getSurvey('TEAM', 'my-team', 9)
    expect(data.resultsWithheldReason).toBe(expected)
  })
})

describe('useSurveyApi.getSurvey: サポート閲覧中の自分の回答', () => {
  beforeEach(() => mocks.api.mockReset())

  it('匿名アンケートでは呼ばず、回答済みとも示さない', async () => {
    expect(await open(true, true)).toEqual({ paths: [DETAIL], hasResponded: false })
  })

  it.each([
    ['サポート閲覧中の記名アンケート', true, false],
    ['本人のログインの匿名アンケート', false, true],
  ])('%s では従来どおり呼ぶ', async (_, isActive, isAnonymous) => {
    expect(await open(isActive, isAnonymous)).toEqual({ paths: [DETAIL, MINE], hasResponded: true })
  })
})
