import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import WidgetSurveyResults from '~/components/widgets/WidgetSurveyResults.vue'
// テスト環境の既定ロケールは en。JSON を import すると i18n の変換がかかるためファイルを直接読む
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

const mockGetSurveys = vi.fn()
const mockGetResults = vi.fn()
const mockCaptureQuiet = vi.fn()

mockNuxtImport('useSurveyApi', () => () => ({ getSurveys: mockGetSurveys, getResults: mockGetResults }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: mockCaptureQuiet }))

const enDashboard = () =>
  JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales/en/dashboard.json'), 'utf8')) as {
    dashboard: { widgets: { surveyResults: { empty: string } }; commandCenter: { partialLoadError: string } }
  }

beforeEach(() => {
  mockGetSurveys.mockReset()
  mockGetResults.mockReset()
  mockCaptureQuiet.mockReset()
  mockGetSurveys.mockResolvedValue({
    data: [{ id: 1, status: 'PUBLISHED', content: { title: '週次アンケート' }, stats: { responseCount: 2, targetCount: 3 } }],
  })
  mockGetResults.mockResolvedValue({
    data: {
      surveyId: 1,
      title: '週次アンケート',
      responseCount: 2,
      targetCount: 3,
      questionResults: [{ questionId: 10, questionText: '感想', questionType: 'TEXT', totalResponses: 2, optionResults: [], textResponses: ['良い'] }],
    },
  })
})

describe('WidgetSurveyResults.vue', () => {
  it('object形式の結果から設問カードを描画する', async () => {
    const wrapper = await mountSuspended(WidgetSurveyResults, {
      props: { scopeType: 'team', scopeId: '1' },
      global: { stubs: { SurveyQuestionChart: { template: '<div />' } } },
    })
    await new Promise((resolve) => setTimeout(resolve, 0))

    await wrapper.find('[data-testid="widget-survey-toggle-1"]').trigger('click')
    await new Promise((resolve) => setTimeout(resolve, 0))

    expect(mockGetResults).toHaveBeenCalledWith(1)
    expect(wrapper.find('[data-testid="widget-result-question-10"]').exists()).toBe(true)
  })
})

describe('WidgetSurveyResults.vue の取得失敗（CMP-261226-0021 S-3）', () => {
  const survey = (id: number, status: string) => ({
    id,
    status,
    content: { title: `アンケート${id}` },
    stats: { responseCount: 0, targetCount: 1 },
  })
  const failure = Object.assign(new Error('bad request'), { statusCode: 400 })
  const flush = () => new Promise((resolve) => setTimeout(resolve, 0))

  /** status ごとに成否を切り替える（failing に入っている status は失敗） */
  function mockByStatus(failing: Set<string>) {
    mockGetSurveys.mockImplementation(
      async (_type: string, _id: string, params: { status: string }) => {
        if (failing.has(params.status)) throw failure
        return { data: [survey(params.status === 'PUBLISHED' ? 1 : 2, params.status)] }
      },
    )
  }

  async function mountWidget() {
    const wrapper = await mountSuspended(WidgetSurveyResults, {
      props: { scopeType: 'team', scopeId: 'my-team' },
    })
    await flush()
    return wrapper
  }

  const ERROR = '[data-testid="widget-survey-load-error"]'
  const RETRY = '[data-testid="widget-survey-load-error-retry"]'
  const emptyText = enDashboard().dashboard.widgets.surveyResults.empty

  it('両方失敗: 空状態ではなく取得失敗と再試行を出し、失敗を記録する', async () => {
    mockByStatus(new Set(['PUBLISHED', 'CLOSED']))
    const wrapper = await mountWidget()
    expect(wrapper.find(ERROR).exists()).toBe(true)
    expect(wrapper.find(RETRY).exists()).toBe(true)
    expect(wrapper.text()).not.toContain(emptyText)
    expect(mockCaptureQuiet).toHaveBeenCalledTimes(2)
    expect(mockCaptureQuiet).toHaveBeenCalledWith(failure, expect.anything())
  })

  it.each(['PUBLISHED', 'CLOSED'])(
    '%s だけ失敗: 取れた分を表示しつつ、欠けていることと再試行を出す',
    async (failed) => {
      mockByStatus(new Set([failed]))
      const wrapper = await mountWidget()
      const okId = failed === 'PUBLISHED' ? 2 : 1
      expect(wrapper.find(`[data-testid="widget-survey-toggle-${okId}"]`).exists()).toBe(true)
      expect(wrapper.find(ERROR).text()).toContain(enDashboard().dashboard.commandCenter.partialLoadError)
      expect(wrapper.find(RETRY).exists()).toBe(true)
      expect(mockCaptureQuiet).toHaveBeenCalledWith(failure, expect.anything())
    },
  )

  it('片方失敗で取れた分が0件: 「アンケートがありません」とは表示しない', async () => {
    mockGetSurveys.mockImplementation(
      async (_type: string, _id: string, params: { status: string }) => {
        if (params.status === 'CLOSED') throw failure
        return { data: [] }
      },
    )
    const wrapper = await mountWidget()
    expect(wrapper.find(ERROR).exists()).toBe(true)
    expect(wrapper.text()).not.toContain(emptyText)
  })

  it('再試行で回復したら失敗表示が消え、一覧が出る', async () => {
    const failing = new Set(['PUBLISHED', 'CLOSED'])
    mockByStatus(failing)
    const wrapper = await mountWidget()
    failing.clear()
    await wrapper.find(RETRY).trigger('click')
    await flush()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.find('[data-testid="widget-survey-toggle-1"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="widget-survey-toggle-2"]').exists()).toBe(true)
  })

  it('両方成功で0件なら、失敗表示は出さず空状態を出す', async () => {
    mockGetSurveys.mockResolvedValue({ data: [] })
    const wrapper = await mountWidget()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.text()).toContain(emptyText)
  })
})

describe('WidgetSurveyResults.vue の結果を伏せた理由（CMP-261231-0026）', () => {
  const flush = () => new Promise((resolve) => setTimeout(resolve, 0))
  const WITHHELD = '[data-testid="widget-survey-results-withheld"]'
  const UNAVAILABLE = '[data-testid="widget-survey-results-unavailable"]'
  const QUESTION = '[data-testid="widget-result-question-10"]'
  const refusal = (code: string) => ({ statusCode: 403, data: { error: { code } } })
  const reasonText = (reason: string) =>
    useNuxtApp().$i18n.t(`surveys.results.withheldForPrivacy.${reason}`)

  async function mountWidget() {
    const wrapper = await mountSuspended(WidgetSurveyResults, {
      props: { scopeType: 'team', scopeId: 'my-team' },
      global: { stubs: { SurveyQuestionChart: { template: '<div />' } } },
    })
    await flush()
    return wrapper
  }

  type Wrapper = Awaited<ReturnType<typeof mountWidget>>
  async function toggle(wrapper: Wrapper) {
    await wrapper.find('[data-testid="widget-survey-toggle-1"]').trigger('click')
    await flush()
  }

  beforeEach(() => {
    // 受付中の1件だけを返す
    mockGetSurveys.mockImplementation(
      async (_type: string, _id: string, params: { status: string }) => ({
        data:
          params.status === 'PUBLISHED'
            ? [{ id: 1, status: 'PUBLISHED', content: { title: '匿名' }, stats: { responseCount: 2, targetCount: 3 } }]
            : [],
      }),
    )
  })

  it.each([
    ['SURVEY_025', 'BEFORE_CLOSE'],
    ['SURVEY_026', 'FEW_RESPONDENTS'],
  ])('403 %s は理由を出し、エラー報告へ送らない', async (code, reason) => {
    mockGetResults.mockRejectedValue(refusal(code))
    const wrapper = await mountWidget()
    await toggle(wrapper)

    expect(wrapper.get(WITHHELD).text()).toBe(reasonText(reason))
    expect(wrapper.find(UNAVAILABLE).exists()).toBe(false)
    expect(mockCaptureQuiet).not.toHaveBeenCalled()
  })

  it('権限なしの 403 は従来どおり「表示できません」とし、エラー報告へ送る', async () => {
    mockGetResults.mockRejectedValue(refusal('SURVEY_010'))
    const wrapper = await mountWidget()
    await toggle(wrapper)

    expect(wrapper.find(WITHHELD).exists()).toBe(false)
    expect(wrapper.find(UNAVAILABLE).exists()).toBe(true)
    expect(mockCaptureQuiet).toHaveBeenCalledTimes(1)
  })

  it('一度伏せられても、開き直せば取り直して結果を表示する', async () => {
    mockGetResults.mockRejectedValueOnce(refusal('SURVEY_025'))
    const wrapper = await mountWidget()
    await toggle(wrapper)
    expect(wrapper.find(WITHHELD).exists()).toBe(true)

    await toggle(wrapper)
    await toggle(wrapper)
    expect(mockGetResults).toHaveBeenCalledTimes(2)
    expect(wrapper.find(WITHHELD).exists()).toBe(false)
    expect(wrapper.find(QUESTION).exists()).toBe(true)

    // 取得できた結果は開き直しても取り直さない（従来どおり）
    await toggle(wrapper)
    await toggle(wrapper)
    expect(mockGetResults).toHaveBeenCalledTimes(2)
  })

  it('開いたまま一覧を更新したら、伏せられていた結果も取り直す', async () => {
    mockGetResults.mockRejectedValueOnce(refusal('SURVEY_025'))
    const wrapper = await mountWidget()
    await toggle(wrapper)
    expect(wrapper.find(WITHHELD).exists()).toBe(true)

    await wrapper.find('[data-testid="widget-survey-reload"]').trigger('click')
    await flush()
    await flush()
    expect(wrapper.find(WITHHELD).exists()).toBe(false)
    expect(wrapper.find(QUESTION).exists()).toBe(true)
  })
})
