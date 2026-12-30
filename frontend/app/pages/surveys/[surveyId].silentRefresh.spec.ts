// @vitest-environment happy-dom
/**
 * 検分対応（CMP-261125-2221 S2）: 督促送信後の裏取得（fetchDetail(silent=true)）が失敗しても、
 * ページ全体をエラー表示に替えず（回答者一覧を消さず）古い表示を残し、失敗は通知で知らせる。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from './[surveyId].vue'
import jaSurveys from '~/locales/ja/surveys.json'
import type { SurveyDetailResponse } from '~/types/survey'

const mocks = vi.hoisted(() => ({
  getSurvey: vi.fn(),
  showError: vi.fn(),
  showSuccess: vi.fn(),
}))

mockNuxtImport('definePageMeta', () => () => undefined)
mockNuxtImport('useRoute', () => () => ({
  params: { surveyId: '42' },
  query: { scope: 'TEAM', scopeSlug: '5' },
}))
mockNuxtImport('navigateTo', () => vi.fn())
mockNuxtImport('useSurveyApi', () => () => ({
  getSurvey: mocks.getSurvey,
  publishSurvey: vi.fn(),
  closeSurvey: vi.fn(),
  deleteSurvey: vi.fn(),
  addQuestion: vi.fn(),
}))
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
mockNuxtImport('useSupportAccessStore', () => () => ({ isActive: false }))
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

function publishedSurvey(responseCount = 0, targetCount: number | null = null, viewerCanViewResults = false): SurveyDetail {
  return {
    id: 42,
    status: 'PUBLISHED',
    scope: { scopeType: 'TEAM', scopeId: '5' },
    content: { title: '公開中アンケート', description: null },
    policy: {
      isAnonymous: false,
      allowMultipleSubmissions: false,
      resultsVisibility: 'RESPONDENTS',
      unrespondedVisibility: 'CREATOR_AND_ADMIN',
    },
    distribution: {
      distributionMode: 'ALL',
      autoPostToTimeline: null,
      seriesId: null,
      remindBeforeHours: null,
      manualRemindCount: 1,
      remindMaxCount: 3,
      lastRemindedAt: null,
      nextRemindableAt: null,
    },
    schedule: { startsAt: null, expiresAt: null, publishedAt: null, closedAt: null },
    stats: { responseCount, targetCount },
    audit: { version: 0, createdBy: 1, createdAt: '2026-11-01T00:00:00Z', updatedAt: '2026-11-01T00:00:00Z' },
    questions: [],
    hasResponded: false,
    viewerCanViewResults,
    viewerCanManage: true,
    viewerCanViewTeamBreakdown: false,
  } as SurveyDetail
}

const RespondentsStub = defineComponent({
  name: 'SurveyRespondentsList',
  emits: ['reminded', 'refresh'],
  template: '<div data-testid="respondents-stub"><button data-testid="respondents-refresh" @click="$emit(\'refresh\')">再読込</button></div>',
})

const ResultsStub = defineComponent({
  name: 'SurveyResultsPanel',
  emits: ['refresh'],
  template: '<button data-testid="survey-results-refresh" @click="$emit(\'refresh\')">再読込</button>',
})

const PassThrough = defineComponent({
  template: '<div><slot name="title" /><slot name="content" /><slot /></div>',
})

const ButtonStub = defineComponent({
  props: { label: { type: String, default: '' } },
  emits: ['click'],
  template: '<button v-bind="$attrs" @click="$emit(\'click\')">{{ label }}</button>',
})

async function mountPage(): Promise<VueWrapper> {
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
          PageHeader: true,
          SurveyScopeContext: true,
          Badge: true,
          NuxtLink: true,
          SurveyResultsPanel: ResultsStub,
          SurveyResponseForm: true,
          SurveyTeamBreakdownPanel: true,
          SurveyRespondentsList: RespondentsStub,
          Card: PassThrough,
          Button: ButtonStub,
          InputText: true,
          Select: true,
          Checkbox: true,
          ToggleSwitch: true,
        },
      },
    },
  )
  await flushPromises()
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
})

describe('アンケート詳細: 督促後の裏取得が失敗した場合（CMP-261125-2221 S2）', () => {
  it('裏取得に失敗してもエラー全画面に替えず、回答者一覧を残して失敗を通知する', async () => {
    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey() })
    const wrapper = await mountPage()

    await wrapper.get('[data-testid="survey-respondents-toggle"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="respondents-stub"]').exists()).toBe(true)

    mocks.getSurvey.mockRejectedValueOnce(new Error('HTTP 500'))
    wrapper.getComponent(RespondentsStub).vm.$emit('reminded')
    await flushPromises()
    await flushPromises()

    expect(mocks.getSurvey).toHaveBeenCalledTimes(2)
    // 一覧は残り、全画面エラーには替わらない
    expect(wrapper.find('[data-testid="respondents-stub"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="survey-respondents-section"]').exists()).toBe(true)
    // 失敗は握りつぶさず通知する
    expect(mocks.showError).toHaveBeenCalledTimes(1)
  })
})

describe('アンケート詳細: 督促の失敗時・再読込時の取り直し（CMP-261125-2221）', () => {
  it('回答者一覧から refresh が来たら、全画面ローディングにせず詳細を裏で取り直す', async () => {
    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey() })
    const wrapper = await mountPage()

    await wrapper.get('[data-testid="survey-respondents-toggle"]').trigger('click')
    await flushPromises()

    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey() })
    wrapper.getComponent(RespondentsStub).vm.$emit('refresh')
    await flushPromises()

    expect(mocks.getSurvey).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="respondents-stub"]').exists()).toBe(true)
  })
})

describe('アンケート詳細: 部分再読込後の回答数同期（CMP-261003-0121）', () => {
  it('回答者一覧の再読込が成功したら最新回答数へ更新し、targetCountは維持する', async () => {
    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(0, 3) })
    const wrapper = await mountPage()

    await wrapper.get('[data-testid="survey-respondents-toggle"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('回答: 0 / 3')

    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(2, 3) })
    await wrapper.get('[data-testid="respondents-refresh"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(wrapper.text()).toContain('回答: 2 / 3')
    expect(wrapper.text()).not.toContain('回答: 2 / 2')
  })

  it('結果の再読込成功後に詳細も取り直し、上部回答数を同期する', async () => {
    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(0, 3, true) })
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain('回答: 0 / 3')

    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(2, 3, true) })
    await wrapper.get('[data-testid="survey-results-refresh"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(wrapper.text()).toContain('回答: 2 / 3')
    expect(wrapper.text()).not.toContain('回答: 2 / 2')
  })

  it('詳細の古い応答が遅れて返っても、後から取得した回答数へ巻き戻らない', async () => {
    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(0, 3, true) })
    const wrapper = await mountPage()
    let resolveOlderRequest!: (value: { data: SurveyDetail }) => void

    mocks.getSurvey.mockReturnValueOnce(new Promise((resolve) => { resolveOlderRequest = resolve }))
    await wrapper.get('[data-testid="survey-results-refresh"]').trigger('click')
    await flushPromises()

    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(2, 3, true) })
    await wrapper.get('[data-testid="survey-results-refresh"]').trigger('click')
    await flushPromises()
    await flushPromises()
    expect(wrapper.text()).toContain('回答: 2 / 3')

    resolveOlderRequest({ data: publishedSurvey(1, 3, true) })
    await flushPromises()
    await flushPromises()

    expect(wrapper.text()).toContain('回答: 2 / 3')
    expect(wrapper.text()).not.toContain('回答: 1 / 3')
  })

  it('結果の再読込後に詳細取得が失敗したら旧値を保持し、再試行成功で更新する', async () => {
    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(1, 3, true) })
    const wrapper = await mountPage()

    mocks.getSurvey.mockRejectedValueOnce(new Error('HTTP 500'))
    await wrapper.get('[data-testid="survey-results-refresh"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(wrapper.text()).toContain('回答: 1 / 3')
    expect(wrapper.find('[data-testid="survey-detail-refresh-retry"]').exists()).toBe(true)

    mocks.getSurvey.mockResolvedValueOnce({ data: publishedSurvey(2, 3, true) })
    await wrapper.get('[data-testid="survey-detail-refresh-retry"]').trigger('click')
    await flushPromises()
    await flushPromises()

    expect(wrapper.text()).toContain('回答: 2 / 3')
    expect(wrapper.find('[data-testid="survey-detail-refresh-retry"]').exists()).toBe(false)
  })
})
