import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import SurveyResultsPanel from '~/components/survey/SurveyResultsPanel.vue'
import type { SurveyResultSummary } from '~/types/survey'

/**
 * SurveyResultsPanel.vue ユニットテスト
 *
 * 観点:
 *   SRP-001: 集計を渡されたら初回取得を省く（**二重取得の防止**）
 *   SRP-002: 渡されなければ従来どおり自分で取得する（他画面からの利用を壊さない）
 *   SRP-003: 更新ボタンは渡されていても取り直す
 *   SRP-004: 空配列は「回答ゼロ」として扱い、取得し直さない
 *   SRP-006: 匿名のため伏せた 403 は、権限なしと区別して理由を出す（CMP-261231-0026）
 *
 * 背景（SRP-001）: 詳細ページは配信対象かどうかを確かめるため結果取得を1回行っている
 * （403 をサーバーの判定として扱う）。その結果を捨てて本パネルが再取得すると、
 * 結果を閲覧できる全ユーザーの全表示で高コストな集計と転送が必ず2回走る。
 */
const mockGetResults = vi.fn()
const mockShowError = vi.fn()

mockNuxtImport('useSurveyApi', () => () => ({
  getResults: mockGetResults,
}))
mockNuxtImport('useNotification', () => () => ({
  success: vi.fn(),
  info: vi.fn(),
  warn: vi.fn(),
  error: mockShowError,
}))

const RESULT: SurveyResultSummary = {
  questionId: 1,
  questionText: 'Q1',
  questionType: 'SINGLE_CHOICE',
  totalResponses: 3,
  optionResults: [{ optionId: 1, optionText: 'はい', count: 3, percentage: 100 }],
}

beforeEach(() => {
  mockGetResults.mockReset()
  mockShowError.mockReset()
  mockGetResults.mockResolvedValue({
    data: { surveyId: 1, title: 'テスト', responseCount: 3, targetCount: 5, questionResults: [RESULT] },
  })
})

describe('SurveyResultsPanel.vue', () => {
  it('SRP-001: 集計を渡されたら集計 API を呼ばない（二重取得の防止）', async () => {
    const wrapper = await mountSuspended(SurveyResultsPanel, {
      props: { surveyId: 1, initialResults: [RESULT] },
    })
    await new Promise((r) => setTimeout(r, 0))

    // 呼び出し回数そのものを固定する（詳細ページのプローブと合わせて計1回に保つ）
    expect(mockGetResults).toHaveBeenCalledTimes(0)
    // 渡された集計がそのまま描画されること
    expect(wrapper.find('[data-testid="result-question-1"]').exists()).toBe(true)
  })

  it('SRP-002: 渡されなければ従来どおり自分で取得する', async () => {
    const wrapper = await mountSuspended(SurveyResultsPanel, { props: { surveyId: 1 } })
    await new Promise((r) => setTimeout(r, 0))

    expect(mockGetResults).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="result-question-1"]').exists()).toBe(true)
  }, 30_000)

  it('SRP-003: 更新ボタンは渡されていても集計 API を呼ぶ', async () => {
    const wrapper = await mountSuspended(SurveyResultsPanel, {
      props: { surveyId: 1, initialResults: [RESULT] },
    })
    await new Promise((r) => setTimeout(r, 0))
    expect(mockGetResults).toHaveBeenCalledTimes(0)

    await wrapper.find('[data-testid="survey-results-refresh"]').trigger('click')
    await new Promise((r) => setTimeout(r, 0))

    expect(mockGetResults).toHaveBeenCalledTimes(1)
  }, 30_000)

  it('SRP-004: 空配列は「回答ゼロ」として扱い、取得し直さない', async () => {
    // 真偽値で判定していると空配列が falsy 扱いになり、無駄な再取得が復活する
    const wrapper = await mountSuspended(SurveyResultsPanel, {
      props: { surveyId: 1, initialResults: [] },
    })
    await new Promise((r) => setTimeout(r, 0))

    expect(mockGetResults).toHaveBeenCalledTimes(0)
    expect(wrapper.find('[data-testid="survey-results-empty"]').exists()).toBe(true)
  })

  it('SRP-005: 403 は握りつぶさず権限が無い旨を表示する（再試行ボタンは出さない）', async () => {
    mockGetResults.mockRejectedValue({ statusCode: 403 })

    const wrapper = await mountSuspended(SurveyResultsPanel, { props: { surveyId: 1 } })
    await new Promise((r) => setTimeout(r, 0))

    expect(wrapper.find('[data-testid="survey-results-forbidden"]').exists()).toBe(true)
  })

  it.each([
    ['SURVEY_025', 'BEFORE_CLOSE'],
    ['SURVEY_026', 'FEW_RESPONDENTS'],
  ])('SRP-006: 403 %s は権限なしではなく伏せた理由を表示する（再試行ボタン・失敗通知は出さない）', async (code, reason) => {
    mockGetResults.mockRejectedValue({ statusCode: 403, data: { error: { code } } })

    const wrapper = await mountSuspended(SurveyResultsPanel, { props: { surveyId: 1 } })
    await new Promise((r) => setTimeout(r, 0))

    expect(wrapper.get('[data-testid="survey-results-withheld"]').text()).toBe(
      useNuxtApp().$i18n.t(`surveys.results.withheldForPrivacy.${reason}`),
    )
    expect(wrapper.find('[data-testid="survey-results-forbidden"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="survey-results-retry"]').exists()).toBe(false)
    expect(mockShowError).not.toHaveBeenCalled()
  })

  it('SRP-007: 403 以外の失敗は従来どおり失敗通知と再試行ボタンを出す', async () => {
    mockGetResults.mockRejectedValue({ statusCode: 500 })

    const wrapper = await mountSuspended(SurveyResultsPanel, { props: { surveyId: 1 } })
    await new Promise((r) => setTimeout(r, 0))

    expect(wrapper.find('[data-testid="survey-results-retry"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="survey-results-withheld"]').exists()).toBe(false)
    expect(mockShowError).toHaveBeenCalledTimes(1)
  })

  it('CMP-261003-0121: 結果の手動再読込は成功後にだけ親へ詳細再取得を通知する', async () => {
    let resolveRequest!: (value: { data: { surveyId: number; title: string; responseCount: number; targetCount: number; questionResults: SurveyResultSummary[] } }) => void
    mockGetResults.mockReturnValueOnce(new Promise((resolve) => { resolveRequest = resolve }))

    const wrapper = await mountSuspended(SurveyResultsPanel, {
      props: { surveyId: 1, initialResults: [RESULT] },
    })
    await new Promise((r) => setTimeout(r, 0))

    await wrapper.find('[data-testid="survey-results-refresh"]').trigger('click')
    await new Promise((r) => setTimeout(r, 0))
    expect(wrapper.emitted('refresh')).toBeUndefined()

    resolveRequest({
      data: { surveyId: 1, title: 'テスト', responseCount: 2, targetCount: 5, questionResults: [RESULT] },
    })
    await new Promise((r) => setTimeout(r, 0))
    await new Promise((r) => setTimeout(r, 0))

    expect(wrapper.emitted('refresh')).toHaveLength(1)
  }, 30_000)
})
