import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import RecruitmentManagementPage from './RecruitmentManagementPage.vue'
import RecruitmentCancellationPolicyManagement from './RecruitmentCancellationPolicyManagement.vue'
import RecruitmentTemplateApplyForm from './RecruitmentTemplateApplyForm.vue'
import TeamListingsPage from '~/pages/teams/[slug]/recruitment-listings/index.vue'
import OrganizationListingsPage from '~/pages/organizations/[slug]/recruitment-listings/index.vue'

const state = vi.hoisted(() => ({
  api: vi.fn(),
  allowed: true,
}))
mockNuxtImport('useApi', () => () => state.api)
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'recruitment-scope' } }))

const stubs = {
  PageHeader: true,
  DatePicker: defineComponent({ name: 'TestDatePicker', emits: ['update:modelValue'], render: () => h('input') }),
  PageLoading: true,
  DashboardEmptyState: true,
  ScopeNotFound: { template: '<div data-testid="denied"></div>' },
  SectionCard: { template: '<div><slot /></div>' },
  DashboardErrorState: { props: ['kind'], template: '<button data-testid="retry" :data-kind="kind" @click="$emit(\'retry\')" />' },
  Button: defineComponent({
    props: ['label', 'disabled', 'loading'],
    setup(props, { attrs }) {
      return () => h('button', { ...attrs, disabled: props.disabled || props.loading }, props.label)
    },
  }),
}

function template(id: number, scopeType: 'TEAM' | 'ORGANIZATION', scopeId: number, deletedAt?: string) {
  return {
    id,
    scope: { scopeType, scopeId },
    content: { templateName: `Template ${id}`, title: `Recruitment ${id}` },
    audit: { deletedAt },
  }
}

beforeEach(() => {
  state.allowed = true
  state.api.mockReset().mockImplementation((rawPath: string) => {
    if (rawPath.endsWith('/me/permissions')) {
      // CMP-261217-1436: テンプレートの管理は MANAGE_RECRUITMENTS を持つ副管理者だけ（BE の門の値 canManageRecruitments）
      return Promise.resolve({
        data: state.allowed
          ? { roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_RECRUITMENTS'], scopeAdminOrDeputy: true, canManageRecruitments: true }
          : { roleName: 'MEMBER', permissions: [], scopeAdminOrDeputy: false, canManageRecruitments: false },
      })
    }
    if (rawPath === '/api/v1/organizations/recruitment-scope') return Promise.resolve({ data: { numericId: 42 } })
    return Promise.resolve({ data: [], meta: { total: 0, totalPages: 0 } })
  })
})

describe('CMP-261005-2102 管理と募集作成の入口', () => {
  it.each([
    ['TEAM', TeamListingsPage, '/teams', true],
    ['ORGANIZATION', OrganizationListingsPage, '/organizations', false],
  ] as const)('%sの副管理者（MANAGE_RECRUITMENTS あり）は募集一覧から許可された管理画面へ進める', async (_scope, page, prefix, hasPolicies) => {
    const wrapper = await mountSuspended(page, { global: { stubs } })
    await flushPromises()
    expect(wrapper.find(`a[href="${prefix}/recruitment-scope/recruitment-templates"]`).exists()).toBe(true)
    expect(wrapper.find(`a[href="${prefix}/recruitment-scope/cancellation-policies"]`).exists()).toBe(hasPolicies)
  })

  it('一般メンバーには導線を出さず、直打ちでも管理APIを呼ばない（在籍者なので権限がない旨を出す。CMP-261217-1436）', async () => {
    state.allowed = false
    const list = await mountSuspended(TeamListingsPage, { global: { stubs } })
    await flushPromises()
    expect(list.find('a[href$="recruitment-templates"]').exists()).toBe(false)
    const page = await mountSuspended(RecruitmentManagementPage, {
      props: { scope: 'TEAM', kind: 'templates', slug: 'recruitment-scope', teamNumericId: 42 },
      global: { stubs },
    })
    await flushPromises()
    expect(page.find('[data-kind="forbidden"]').exists()).toBe(true)
    expect(page.find('[data-testid="denied"]').exists()).toBe(false)
    expect(state.api.mock.calls.some(([path]) => String(path).includes('/recruitment-templates'))).toBe(false)
  })

  it.each([['TEAM', 'teams'], ['ORGANIZATION', 'organizations']] as const)(
    '%sの候補に同じ数値IDの異種・別ID・非有効テンプレートを混ぜない',
    async (scope, base) => {
      const other = scope === 'TEAM' ? 'ORGANIZATION' : 'TEAM'
      const endpoint = `/api/v1/${base}/42/recruitment-templates?page=0&size=20`
      state.api.mockImplementationOnce(() => Promise.resolve({
        data: [template(1, scope, 42), template(2, other, 42), template(3, scope, 99), template(4, scope, 42, '2026-12-01')],
        meta: { total: 4, totalPages: 1 },
      }))
      const wrapper = await mountSuspended(RecruitmentTemplateApplyForm, {
        props: { scope, scopeId: '42', slug: 'recruitment-scope' },
        global: { stubs },
      })
      await flushPromises()
      expect(state.api).toHaveBeenCalledExactlyOnceWith(endpoint)
      expect(wrapper.text()).toContain('Template 1')
      for (const id of [2, 3, 4]) expect(wrapper.text()).not.toContain(`Template ${id}`)
    },
  )

  it('開始日時から既定値を計算し、同じ送信を重ねず、消失したテンプレートの選択を解除する', async () => {
    const listingTemplate = {
      ...template(1, 'TEAM', 42),
      defaultSettings: {
        defaultDurationMinutes: 60,
        defaultApplicationDeadlineHours: 24,
        defaultAutoCancelHours: 6,
        defaultCapacity: 8,
        defaultMinCapacity: 4,
      },
      defaultResource: { defaultLocation: 'Gym', defaultVisibility: 'SCOPE_ONLY' },
    }
    const list = { data: [listingTemplate], meta: { total: 1, totalPages: 1 } }
    let rejectCreate: (reason: unknown) => void = () => {}
    const creating = new Promise<never>((_, reject) => { rejectCreate = reject })
    state.api.mockResolvedValueOnce(list).mockReturnValueOnce(creating)
    const wrapper = await mountSuspended(RecruitmentTemplateApplyForm, {
      props: { scope: 'TEAM', scopeId: '42', slug: 'recruitment-scope' },
      global: { stubs },
    })
    await flushPromises()
    await wrapper.get('li button').trigger('click')
    const start = wrapper.getComponent({ name: 'TestDatePicker' })
    start.vm.$emit('update:modelValue', new Date(2027, 0, 7, 18, 0))
    await wrapper.get('form').trigger('submit')
    await wrapper.get('form').trigger('submit')

    expect(state.api).toHaveBeenCalledTimes(2)
    expect(state.api).toHaveBeenNthCalledWith(2, '/api/v1/teams/42/recruitment-listings/from-template', {
      method: 'POST',
      body: {
        templateId: 1,
        startAt: '2027-01-07T18:00',
        endAt: '2027-01-07T19:00',
        applicationDeadline: '2027-01-06T18:00',
        autoCancelAt: '2027-01-06T12:00',
        capacity: 8,
        minCapacity: 4,
      },
    })
    rejectCreate({ statusCode: 404, data: { error: { code: 'RECRUITMENT_313' } } })
    await flushPromises()
    expect(wrapper.find('form').exists()).toBe(false)
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
  })

  it('使用中ポリシーとスナップショットを編集できず、一覧失敗は再試行できる', async () => {
    state.api
      .mockRejectedValueOnce(new Error('network'))
      .mockResolvedValueOnce({ data: [
        { id: 1, isTemplatePolicy: true, isInUse: true, scopeType: 'TEAM', scopeId: 42, policyName: 'In use' },
        { id: 2, isTemplatePolicy: false, isInUse: false, scopeType: 'TEAM', scopeId: 42, policyName: 'Snapshot' },
      ] })
    const wrapper = await mountSuspended(RecruitmentCancellationPolicyManagement, {
      props: { scopeId: '42' },
      global: { stubs },
    })
    await flushPromises()
    await wrapper.get('[data-testid="retry"]').trigger('click')
    await flushPromises()
    const policy = wrapper.get('li')
    expect(policy.text()).toContain('In use')
    expect(wrapper.text()).not.toContain('Snapshot')
    expect(policy.findAll('button')).toHaveLength(2)
    expect(policy.findAll('button').every(button => button.attributes('disabled') != null)).toBe(true)
    expect(state.api).toHaveBeenCalledTimes(2)
  })
})
