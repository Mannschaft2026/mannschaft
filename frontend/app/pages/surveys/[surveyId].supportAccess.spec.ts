// @vitest-environment happy-dom
/**
 * CMP-261228-0549: サポート閲覧中（運営が本人の許可を得て画面を見ている間）の匿名アンケートの詳細。
 * 回答・結果・チーム別内訳・回答者を出さず、出さない理由だけを1つ示す。回答の有無で画面を変えない。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, nextTick, reactive, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from './[surveyId].vue'
import jaSurveys from '~/locales/ja/surveys.json'
import type { SurveyDetailResponse, SurveyStatus } from '~/types/survey'

const mocks = vi.hoisted(() => ({
  getSurvey: vi.fn(),
  showError: vi.fn(),
  showSuccess: vi.fn(),
  support: { isActive: false },
}))

mockNuxtImport('definePageMeta', () => () => undefined)
mockNuxtImport('useRoute', () => () => ({
  params: { surveyId: '42' },
  query: { scope: 'ORGANIZATION', scopeSlug: '5' },
}))
mockNuxtImport('navigateTo', () => vi.fn())
mockNuxtImport('useSurveyApi', () => () => ({
  getSurvey: mocks.getSurvey,
  publishSurvey: vi.fn(),
  closeSurvey: vi.fn(),
  deleteSurvey: vi.fn(),
  addQuestion: vi.fn(),
}))
mockNuxtImport('useSupportAccessStore', () => () => mocks.support)
mockNuxtImport('useSurveyBulletinThread', () => () => ({
  getSurveyThread: vi.fn().mockResolvedValue(null),
}))
mockNuxtImport('useNotification', () => () => ({
  error: mocks.showError,
  success: mocks.showSuccess,
}))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: vi.fn(),
  resolveMessage: vi.fn((code: string, fallback?: string) => fallback ?? code),
}))
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction: vi.fn() }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 }, user: { id: 1 } }))
mockNuxtImport('useTeamApi', () => () => ({
  getTeam: vi.fn().mockResolvedValue({ data: { basicInfo: { name: 'テストチーム' } } }),
}))
mockNuxtImport('useOrganizationApi', () => () => ({
  getOrganization: vi.fn().mockResolvedValue({ data: { basicInfo: { name: 'テスト組織' } } }),
}))
mockNuxtImport('useRoleAccess', () => () => ({
  permissions: ref<string[]>([]),
  roleName: ref<string | null>('ADMIN'),
  loadPermissions: vi.fn().mockResolvedValue(undefined),
}))

type SurveyDetail = SurveyDetailResponse['data']

function detail(options: {
  isAnonymous: boolean
  hasResponded?: boolean
  manager?: boolean
  viewerCanViewResults?: boolean
  status?: SurveyStatus
}): SurveyDetail {
  return {
    id: 42,
    status: options.status ?? 'PUBLISHED',
    scope: { scopeType: 'ORGANIZATION', scopeId: '5' },
    content: { title: 'アンケート', description: null },
    policy: {
      isAnonymous: options.isAnonymous,
      allowMultipleSubmissions: false,
      resultsVisibility: 'RESPONDENTS',
      unrespondedVisibility: 'CREATOR_AND_ADMIN',
    },
    distribution: null,
    schedule: { startsAt: null, expiresAt: null, publishedAt: null, closedAt: null },
    stats: { responseCount: 1, targetCount: 3 },
    audit: { version: 0, createdBy: 9, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z' },
    questions: [],
    hasResponded: options.hasResponded ?? false,
    viewerCanViewResults: options.viewerCanViewResults ?? false,
    viewerCanManage: options.manager ?? false,
    viewerCanViewTeamBreakdown: options.manager ?? false,
  } as unknown as SurveyDetail
}

const PassThrough = defineComponent({
  template: '<div><slot name="title" /><slot name="content" /><slot /></div>',
})

async function mountPage(survey: SurveyDetail): Promise<VueWrapper> {
  mocks.getSurvey.mockResolvedValue({ data: survey })
  const wrapper = mount(
    defineComponent({
      setup: () => ({ page: Page }),
      template: '<Suspense><component :is="page" /></Suspense>',
    }),
    {
      global: {
        plugins: [
          createI18n({
            legacy: false,
            locale: 'ja',
            missingWarn: false,
            fallbackWarn: false,
            messages: { ja: jaSurveys, en: {}, zh: {}, ko: {}, es: {}, de: {} },
          }),
        ],
        stubs: {
          PageLoading: true,
          PageHeader: PassThrough,
          SurveyScopeContext: true,
          Badge: true,
          NuxtLink: true,
          SurveyResultsPanel: true,
          SurveyResponseForm: true,
          SurveyTeamBreakdownPanel: true,
          SurveyRespondentsList: true,
          SurveyQuestionEditor: true,
          Card: PassThrough,
          Button: true,
        },
      },
    },
  )
  await flushPromises()
  await flushPromises()
  return wrapper
}

const NOTICE = '[data-testid="survey-support-access-concealed"]'
const HIDDEN = [
  '[data-testid="survey-mode-response"]',
  '[data-testid="survey-mode-results"]',
  '[data-testid="survey-mode-results-withheld-privacy"]',
  '[data-testid="survey-mode-results-forbidden"]',
  '[data-testid="survey-mode-closed-no-permission"]',
  '[data-testid="survey-team-breakdown-section"]',
  '[data-testid="survey-respondents-section"]',
]
const visibleOf = (wrapper: VueWrapper) => HIDDEN.filter((selector) => wrapper.find(selector).exists())

beforeEach(() => {
  vi.clearAllMocks()
  mocks.support = reactive({ isActive: false })
})

describe('サポート閲覧中の匿名アンケートの詳細', () => {
  beforeEach(() => {
    mocks.support.isActive = true
  })

  it.each([
    ['一般メンバー', { manager: false }],
    ['作成者・管理者', { manager: true }],
    ['締切後', { manager: true, status: 'CLOSED' as const }],
  ])('%s: 回答・結果・内訳・回答者を出さず、理由を1つだけ示す', async (_, options) => {
    const wrapper = await mountPage(detail({ isAnonymous: true, ...options }))

    expect(wrapper.findAll(NOTICE)).toHaveLength(1)
    expect(wrapper.get(NOTICE).text()).toBe(
      '匿名アンケートのため、サポート閲覧中は回答・結果・回答者を表示しません',
    )
    expect(visibleOf(wrapper)).toEqual([])
  })

  it('下書き: 下書きの表示は残し、内訳と回答者は出さない', async () => {
    const wrapper = await mountPage(detail({ isAnonymous: true, manager: true, status: 'DRAFT' }))

    expect(wrapper.find('[data-testid="survey-mode-draft"]').exists()).toBe(true)
    expect(wrapper.findAll(NOTICE)).toHaveLength(1)
    expect(visibleOf(wrapper)).toEqual([])
  })

  it('回答済みでも未回答でも同じ画面になる', async () => {
    const answered = await mountPage(detail({ isAnonymous: true, hasResponded: true }))
    const unanswered = await mountPage(detail({ isAnonymous: true, hasResponded: false }))

    expect(answered.find(NOTICE).exists()).toBe(true)
    expect(answered.html()).toBe(unanswered.html())
  })

  it('開いている間に閲覧の期限が切れても、運営画面へ戻るまで伏せたままにする', async () => {
    const wrapper = await mountPage(detail({ isAnonymous: true, manager: true }))
    mocks.support.isActive = false
    await nextTick()

    expect(wrapper.find(NOTICE).exists()).toBe(true)
    expect(visibleOf(wrapper)).toEqual([])
  })

  it('記名アンケートは従来どおり、結果・内訳・回答者を出す', async () => {
    const wrapper = await mountPage(detail({ isAnonymous: false, manager: true, viewerCanViewResults: true }))

    expect(wrapper.find(NOTICE).exists()).toBe(false)
    expect(visibleOf(wrapper)).toEqual([
      '[data-testid="survey-mode-results"]',
      '[data-testid="survey-team-breakdown-section"]',
      '[data-testid="survey-respondents-section"]',
    ])
  })
})

describe('本人のログインの匿名アンケートの詳細', () => {
  it('従来どおり、未回答なら回答欄を出す', async () => {
    const wrapper = await mountPage(detail({ isAnonymous: true }))

    expect(wrapper.find(NOTICE).exists()).toBe(false)
    expect(visibleOf(wrapper)).toEqual(['[data-testid="survey-mode-response"]'])
  })

  it('従来どおり、管理者には結果・内訳・回答者を出す', async () => {
    const wrapper = await mountPage(detail({ isAnonymous: true, manager: true, viewerCanViewResults: true }))

    expect(wrapper.find(NOTICE).exists()).toBe(false)
    expect(visibleOf(wrapper)).toEqual([
      '[data-testid="survey-mode-results"]',
      '[data-testid="survey-team-breakdown-section"]',
      '[data-testid="survey-respondents-section"]',
    ])
  })
})
