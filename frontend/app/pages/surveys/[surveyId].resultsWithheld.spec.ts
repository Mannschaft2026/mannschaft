// @vitest-environment happy-dom
/**
 * CMP-261231-0026: 匿名アンケートの結果は「締切後 かつ 回答者5人以上」のときだけ見せる。
 * 判定は BE が行い（詳細応答の resultsWithheldReason）、画面は理由を示す。回答の導線は失わせない。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from './[surveyId].vue'
import jaSurveys from '~/locales/ja/surveys.json'
import type {
  SurveyDetailResponse,
  SurveyResultsWithheldReason,
  SurveyStatus,
} from '~/types/survey'

const mocks = vi.hoisted(() => ({
  getSurvey: vi.fn(),
  showError: vi.fn(),
  showSuccess: vi.fn(),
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
mockNuxtImport('useSupportAccessStore', () => () => ({ isActive: false }))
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
  reason: SurveyResultsWithheldReason | null
  isAnonymous?: boolean
  hasResponded?: boolean
  allowMultiple?: boolean
  manager?: boolean
  viewerCanViewResults?: boolean
  responseCount?: number
  status?: SurveyStatus
}): SurveyDetail {
  return {
    id: 42,
    status: options.status ?? 'PUBLISHED',
    scope: { scopeType: 'ORGANIZATION', scopeId: '5' },
    content: { title: 'アンケート', description: null },
    policy: {
      isAnonymous: options.isAnonymous ?? true,
      allowMultipleSubmissions: options.allowMultiple ?? false,
      resultsVisibility: 'ALL_MEMBERS',
      unrespondedVisibility: 'CREATOR_AND_ADMIN',
    },
    distribution: null,
    schedule: { startsAt: null, expiresAt: null, publishedAt: null, closedAt: null },
    stats: { responseCount: options.responseCount ?? 1, targetCount: 30 },
    audit: { version: 0, createdBy: 9, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z' },
    questions: [],
    hasResponded: options.hasResponded ?? false,
    viewerCanViewResults: options.viewerCanViewResults ?? false,
    resultsWithheldReason: options.reason,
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
          Button: { template: '<button />' },
        },
      },
    },
  )
  await flushPromises()
  await flushPromises()
  return wrapper
}

const WITHHELD = '[data-testid="survey-mode-results-withheld-privacy"]'
const NOTICE = '[data-testid="survey-results-withheld-notice"]'
const FORM = '[data-testid="survey-mode-response"]'
const RESULTS = '[data-testid="survey-mode-results"]'
const FORBIDDEN = '[data-testid="survey-mode-results-forbidden"]'
const CLOSED = '[data-testid="survey-mode-closed-no-permission"]'
const CTA = '[data-testid="survey-respond-cta"]'

const BEFORE_CLOSE = '匿名を守るため、結果は締切後に、回答が5人以上のときだけ表示します'
const FEW_RESPONDENTS = '回答が5人未満のため、匿名を守るために結果を表示しません'

const has = (wrapper: VueWrapper, selector: string) => wrapper.find(selector).exists()

beforeEach(() => vi.clearAllMocks())

describe('匿名アンケートの結果を伏せるときの詳細画面', () => {
  it.each([
    ['一般メンバー', false],
    ['管理者', true],
  ])('締切前・未回答の%s: 回答フォームを先に出し、結果の扱いは下に添える', async (_, manager) => {
    const wrapper = await mountPage(detail({ reason: 'BEFORE_CLOSE', manager }))

    expect(has(wrapper, FORM)).toBe(true)
    expect(has(wrapper, WITHHELD)).toBe(false)
    const notice = wrapper.get(NOTICE)
    expect(notice.text()).toBe(BEFORE_CLOSE)
    expect(
      wrapper.get(FORM).element.compareDocumentPosition(notice.element) &
        Node.DOCUMENT_POSITION_FOLLOWING,
    ).toBeTruthy()
  })

  it.each([
    ['一般メンバー', false],
    ['管理者', true],
  ])('締切前・回答済みの%s: 理由を示し、権限なしとは示さない', async (_, manager) => {
    const wrapper = await mountPage(
      detail({ reason: 'BEFORE_CLOSE', manager, hasResponded: true, responseCount: 20 }),
    )

    expect(wrapper.get(WITHHELD).text()).toBe(BEFORE_CLOSE)
    expect(has(wrapper, RESULTS)).toBe(false)
    expect(has(wrapper, FORBIDDEN)).toBe(false)
    expect(has(wrapper, CTA)).toBe(false)
  })

  it('締切前・回答済み・複数回答可: 理由の画面から回答フォームへ移れる', async () => {
    const wrapper = await mountPage(
      detail({ reason: 'BEFORE_CLOSE', hasResponded: true, allowMultiple: true }),
    )

    expect(has(wrapper, WITHHELD)).toBe(true)
    await wrapper.get(CTA).trigger('click')
    expect(has(wrapper, FORM)).toBe(true)
  })

  it.each([
    ['一般メンバー', false],
    ['管理者', true],
  ])('締切後・5人未満の%s: 理由だけを示し、現在の人数や残り人数は示さない', async (_, manager) => {
    const wrapper = await mountPage(
      detail({ reason: 'FEW_RESPONDENTS', manager, status: 'CLOSED', responseCount: 4 }),
    )

    expect(wrapper.get(WITHHELD).text()).toBe(FEW_RESPONDENTS)
    expect(has(wrapper, FORBIDDEN)).toBe(false)
    expect(has(wrapper, CLOSED)).toBe(false)
    expect(has(wrapper, CTA)).toBe(false)
  })
})

describe('受付中の状態のまま期限を過ぎ、5人未満で伏せるときの詳細画面', () => {
  it.each([
    ['未回答', { hasResponded: false }],
    ['回答済み・複数回答可', { hasResponded: true, allowMultiple: true }],
  ])('%s: 必ず断られる回答フォームも回答導線も出さず、理由だけを示す', async (_, options) => {
    const wrapper = await mountPage(detail({ reason: 'FEW_RESPONDENTS', ...options }))

    expect(wrapper.get(WITHHELD).text()).toBe(FEW_RESPONDENTS)
    expect(has(wrapper, FORM)).toBe(false)
    expect(has(wrapper, CTA)).toBe(false)
  })
})

describe('伏せる理由が無いときの詳細画面（FE は回答数や公開設定から独自に伏せない）', () => {
  it.each([
    ['匿名・締切後', { isAnonymous: true, status: 'CLOSED' as const }],
    ['記名・受付中', { isAnonymous: false }],
  ])('%s: BE が閲覧可とした結果を、回答数によらず出す', async (_, options) => {
    const wrapper = await mountPage(
      detail({ reason: null, viewerCanViewResults: true, responseCount: 1, ...options }),
    )

    expect(has(wrapper, RESULTS)).toBe(true)
    expect(has(wrapper, WITHHELD)).toBe(false)
    expect(has(wrapper, NOTICE)).toBe(false)
  })

  it('理由なしの拒否は従来どおり権限なしと示す', async () => {
    const wrapper = await mountPage(detail({ reason: null }))

    expect(has(wrapper, FORBIDDEN)).toBe(true)
    expect(has(wrapper, WITHHELD)).toBe(false)
  })
})
