import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { RECRUITMENT_MANAGE_PERSONAS, RECRUITMENT_STALE_ADMIN, type RecruitmentManagePersona } from '../../../tests/fixtures/recruitmentManagePersonas'
import TeamListingsPage from '~/pages/teams/[slug]/recruitment-listings/index.vue'
import OrgListingsPage from '~/pages/organizations/[slug]/recruitment-listings/index.vue'
import ScopeMarketHub from '~/components/market/ScopeMarketHub.vue'
import RecruitmentManagementPage from './RecruitmentManagementPage.vue'

/**
 * 募集の管理操作の出し分け（CMP-261217-1436 FE）。
 *
 * 募集の管理（作成・取り下げ・参加者管理・申込確定）とテンプレートの管理は、BE の募集管理の門と同じ値
 * （me/permissions の canManageRecruitments）で出し分ける。ADMIN か副管理者か（canManageScope / isAdminOrDeputy）では出さない。
 * useRoleAccess は実物を使い、me/permissions の応答だけを立場ごとに差し替える。
 */
const { api, listTeamListings, listOrganizationListings } = vi.hoisted(() => ({
  api: vi.fn(),
  listTeamListings: vi.fn(),
  listOrganizationListings: vi.fn(),
}))
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useRoute', () => () => ({ path: '/x', params: { slug: 'x' }, query: {} }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: vi.fn().mockResolvedValue('10') }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (fn: () => unknown) => { void fn() },
}))
mockNuxtImport('useRecruitmentApi', () => () => ({ listTeamListings, listOrganizationListings, cancelListing: vi.fn() }))

const openListing = {
  id: 5, categoryId: 1, categoryNameI18nKey: null, title: 'open-listing', participationType: 'INDIVIDUAL',
  startAt: '2027-02-01T10:00:00Z', endAt: '2027-02-01T12:00:00Z', applicationDeadline: '2027-01-31T10:00:00Z',
  capacity: 5, minCapacity: 1, confirmedCount: 0, waitlistCount: 0, status: 'OPEN', visibility: 'PUBLIC',
}

function usePersona(persona: RecruitmentManagePersona) {
  api.mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) return Promise.resolve({ data: persona.permissions })
    return Promise.reject(new Error(`unexpected ${url}`))
  })
}

const stubs = {
  PageHeader: true, LoadingBounce: true, DashboardEmptyState: true, RecruitmentListingCard: true,
  RecruitmentParticipantManager: { template: '<div data-testid="participant-manager" />' },
  RecruitmentTemplateManagement: { template: '<div data-testid="template-management" />' },
  RecruitmentCancellationPolicyManagement: { template: '<div data-testid="policy-management" />' },
  ScopeNotFound: { template: '<div data-testid="scope-not-found" />' },
  Button: {
    props: ['label', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" v-bind="$attrs" @click="$emit(\'click\')">{{ label }}</button>',
  },
}

beforeEach(() => {
  api.mockReset()
  listTeamListings.mockReset().mockResolvedValue({ data: [openListing] })
  listOrganizationListings.mockReset().mockResolvedValue({ data: [openListing] })
})

// 在籍を失ってロールだけ残る ADMIN: 権限の一覧に MANAGE_RECRUITMENTS があっても門は通さない
describe.each([...RECRUITMENT_MANAGE_PERSONAS, RECRUITMENT_STALE_ADMIN])('募集の管理操作の出し分け: $label', (persona) => {
  it.each([
    ['team', TeamListingsPage],
    ['organization', OrgListingsPage],
  ] as const)('%s の募集一覧: 作成ボタンとテンプレートへの導線は募集を管理できる人だけに出す', async (_scope, Page) => {
    usePersona(persona)
    const w = await mountSuspended(Page, { global: { stubs } })
    await flushPromises()
    const createLabel = useNuxtApp().$i18n.t('recruitment.action.create')
    expect(w.findAll('button').some(b => b.text() === createLabel)).toBe(persona.manage)
    expect(w.find('[data-testid="recruitment-nav-templates"]').exists()).toBe(persona.manage)
    w.unmount()
  })

  it('team の募集一覧: キャンセルポリシーへの導線は従来どおり ADMIN・副管理者に出す（§13。本件の範囲外）', async () => {
    usePersona(persona)
    const w = await mountSuspended(TeamListingsPage, { global: { stubs } })
    await flushPromises()
    expect(w.find('[data-testid="recruitment-nav-policies"]').exists()).toBe(persona.scopeManager)
    w.unmount()
  })

  it.each(['team', 'organization'] as const)('%s の市の管理: 作成・参加者管理・取り下げは募集を管理できる人だけが押せる', async (scopeType) => {
    usePersona(persona)
    const w = await mountSuspended(ScopeMarketHub, { props: { scopeType, scopeId: 'x' }, global: { stubs } })
    await flushPromises()
    const disabled = (selector: string) => w.get(selector).attributes('disabled') !== undefined
    expect(disabled(`[data-testid="market-${scopeType}-post-link"]`)).toBe(!persona.manage)
    expect(disabled('[data-testid="market-open-matching"]')).toBe(!persona.manage)
    expect(disabled(`[data-testid="market-listing-participants-${openListing.id}"]`)).toBe(!persona.manage)
    expect(disabled(`[data-testid="market-listing-cancel-${openListing.id}"]`)).toBe(!persona.manage)
    // 押せない人が内部の関数を呼んでも、参加者管理を開かない
    ;(w.vm as unknown as { selectForMatching: (id: number) => void }).selectForMatching(openListing.id)
    await flushPromises()
    expect(w.find('[data-testid="participant-manager"]').exists()).toBe(persona.manage)
    w.unmount()
  })

  it.each([
    ['TEAM', { teamNumericId: 3 }],
    ['ORGANIZATION', {}],
  ] as const)('%s のテンプレート管理（URL 直打ち）: 管理できる人だけに中身を出し、在籍者には権限がない旨、部外者には見つからない表示', async (scope, extra) => {
    usePersona(persona)
    const w = await mountSuspended(RecruitmentManagementPage, {
      props: { scope, slug: 'x', kind: 'templates', ...extra },
      global: { stubs },
    })
    await flushPromises()
    expect(w.find('[data-testid="template-management"]').exists()).toBe(persona.manage)
    const forbiddenTitle = useNuxtApp().$i18n.t('loadErrorState.states.forbidden.title')
    const forbidden = w.find('[data-testid="recruitment-management-forbidden"]')
    expect(forbidden.exists()).toBe(!persona.manage && persona.inScope)
    if (forbidden.exists()) expect(forbidden.text()).toContain(forbiddenTitle)
    expect(w.find('[data-testid="scope-not-found"]').exists()).toBe(!persona.manage && !persona.inScope)
    w.unmount()
  })

  it('TEAM のキャンセルポリシー管理は従来どおり ADMIN・副管理者に中身を出す（本件の範囲外）', async () => {
    usePersona(persona)
    const w = await mountSuspended(RecruitmentManagementPage, {
      props: { scope: 'TEAM', slug: 'x', kind: 'policies', teamNumericId: 3 },
      global: { stubs },
    })
    await flushPromises()
    expect(w.find('[data-testid="policy-management"]').exists()).toBe(persona.scopeManager)
    w.unmount()
  })
})
