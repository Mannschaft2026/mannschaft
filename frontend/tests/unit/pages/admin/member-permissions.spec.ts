import { defineComponent, h, nextTick, reactive } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import MemberPermissionsPage from '~/pages/admin/member-permissions.vue'

const apiMock = vi.fn()
const notificationMock = { success: vi.fn(), error: vi.fn() }
const scopeStoreStub = reactive({ current: { type: 'team', id: '12', name: 'Team 12' } })
const teamStoreStub = reactive({
  myTeams: [{ id: 12, role: 'ADMIN' }],
  fetchMyTeams: vi.fn(async () => {}),
})
const organizationStoreStub = reactive({
  myOrganizations: [] as Array<{ id: number; role: string }>,
  fetchMyOrganizations: vi.fn(async () => {}),
})

mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useScopeStore', () => () => scopeStoreStub)
mockNuxtImport('useTeamStore', () => () => teamStoreStub)
mockNuxtImport('useOrganizationStore', () => () => organizationStoreStub)
mockNuxtImport('useNotification', () => () => notificationMock)
// 入口ガード（useAdminScopeGuard('ADMIN')）は admin-pages-guard.spec.ts で検査する。ここではページ内の権限表示を検査する。
mockNuxtImport('useAdminScopeGuard', async () => {
  const { ref } = await import('vue')
  return () => ({ ready: ref(true) })
})

const DashboardErrorStateStub = defineComponent({
  props: {
    message: String,
    testid: String,
    showRetry: { type: Boolean, default: true },
  },
  emits: ['retry'],
  setup(props, { emit }) {
    return () =>
      h('div', { 'data-testid': props.testid }, [
        h('span', props.message),
        props.showRetry === false
          ? null
          : h(
              'button',
              { 'data-testid': `${props.testid}-retry`, onClick: () => emit('retry') },
              'retry',
            ),
      ])
  },
})

const ButtonStub = defineComponent({
  inheritAttrs: false,
  props: { label: String, disabled: Boolean, loading: Boolean },
  emits: ['click'],
  setup(props, { attrs, emit }) {
    return () =>
      h(
        'button',
        {
          ...attrs,
          disabled: props.disabled || props.loading,
          'data-loading': String(props.loading),
          'data-testid': 'save-member-permissions',
          onClick: () => emit('click'),
        },
        props.label,
      )
  },
})

const ToggleSwitchStub = defineComponent({
  inheritAttrs: false,
  props: { modelValue: Boolean, disabled: Boolean },
  emits: ['update:modelValue'],
  setup(props, { attrs, emit }) {
    return () =>
      h('input', {
        ...attrs,
        type: 'checkbox',
        checked: props.modelValue,
        disabled: props.disabled,
        onChange: (event: Event) =>
          emit('update:modelValue', (event.target as HTMLInputElement).checked),
      })
  },
})

const permissionResponse = {
  data: {
    scopeType: 'TEAM',
    scopeId: 12,
    roleName: 'MEMBER',
    permissions: [
      { name: 'MANAGE_SCHEDULES', enabled: true, inherited: true },
      { name: 'MANAGE_FILES', enabled: false, inherited: false },
      { name: 'MANAGE_POSTS', enabled: true, inherited: false },
    ],
  },
}

const unmountPages: Array<() => void> = []
afterEach(() => { unmountPages.splice(0).forEach(unmount => unmount()) })

async function mountPage() {
  const wrapper = await mountSuspended(MemberPermissionsPage, {
    global: {
      stubs: {
        DashboardErrorState: DashboardErrorStateStub,
        Button: ButtonStub,
        ToggleSwitch: ToggleSwitchStub,
        PageHeader: { template: '<header><slot /><slot name="subtitle" /><slot name="actions" /></header>' },
        PageLoading: { template: '<div data-testid="loading" />' },
        SectionCard: { template: '<section><slot /></section>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

describe('/admin/member-permissions', () => {
  beforeEach(() => {
    apiMock.mockReset()
    notificationMock.success.mockReset()
    notificationMock.error.mockReset()
    teamStoreStub.myTeams = [{ id: 12, role: 'ADMIN' }]
    organizationStoreStub.myOrganizations = []
    scopeStoreStub.current = { type: 'team', id: '12', name: 'Team 12' }
  })

  it('取得失敗をエラー表示し、再試行後にAPIの3権限を表示する', async () => {
    apiMock.mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce(permissionResponse)
    const wrapper = await mountPage()

    expect(wrapper.find('[data-testid="member-permissions-load-error"]').exists()).toBe(true)
    expect(wrapper.findAll('input[type="checkbox"]')).toHaveLength(0)

    await wrapper.get('[data-testid="member-permissions-load-error-retry"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-testid="member-permissions-load-error"]').exists()).toBe(false)
    expect(wrapper.findAll('input[type="checkbox"]')).toHaveLength(3)
    expect(apiMock).toHaveBeenNthCalledWith(2, '/api/v1/admin/member-permissions', {
      query: { scopeType: 'TEAM', scopeId: 12 },
      // 表示版ヘッダを受け取る（CMP-261217-2355）
      onResponse: expect.any(Function),
    })
  })

  it('GETした3権限を完全指定のPUT bodyで保存する', async () => {
    apiMock.mockResolvedValueOnce(permissionResponse).mockResolvedValueOnce(permissionResponse)
    const wrapper = await mountPage()

    await wrapper.get('[data-testid="save-member-permissions"]').trigger('click')
    await flushPromises()

    expect(apiMock).toHaveBeenNthCalledWith(2, '/api/v1/admin/member-permissions', {
      method: 'PUT',
      query: { scopeType: 'TEAM', scopeId: 12 },
      body: {
        permissions: [
          { name: 'MANAGE_SCHEDULES', enabled: true },
          { name: 'MANAGE_FILES', enabled: false },
          { name: 'MANAGE_POSTS', enabled: true },
        ],
      },
    })
    expect(notificationMock.success).toHaveBeenCalledOnce()
  })

  it('非ADMINでは設定APIを呼ばずfail-closedのエラーを表示する', async () => {
    teamStoreStub.myTeams = [{ id: 12, role: 'MEMBER' }]
    const wrapper = await mountPage()

    expect(apiMock).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="member-permissions-access-denied"]').exists()).toBe(true)
  })

  it('旧スコープの遅延応答を破棄し、現在スコープの表示値だけを現在スコープへ保存する', async () => {
    let resolveTeam!: (value: typeof permissionResponse) => void
    const delayedTeam = new Promise<typeof permissionResponse>((resolve) => {
      resolveTeam = resolve
    })
    const organizationResponse = {
      ...permissionResponse,
      data: {
        ...permissionResponse.data,
        scopeType: 'ORGANIZATION',
        scopeId: 33,
        permissions: [
          { name: 'MANAGE_SCHEDULES', enabled: false, inherited: false },
          { name: 'MANAGE_FILES', enabled: true, inherited: false },
          { name: 'MANAGE_POSTS', enabled: false, inherited: false },
        ],
      },
    }
    apiMock.mockImplementation(
      (_url: string, options: { method?: string; query: { scopeId: number } }) => {
        if (options.method === 'PUT') return Promise.resolve(organizationResponse)
        return options.query.scopeId === 12 ? delayedTeam : Promise.resolve(organizationResponse)
      },
    )
    organizationStoreStub.myOrganizations = [{ id: 33, role: 'ADMIN' }]
    const wrapper = await mountPage()

    scopeStoreStub.current = { type: 'organization', id: '33', name: 'Organization 33' }
    await nextTick()
    await flushPromises()
    resolveTeam(permissionResponse)
    await flushPromises()

    const toggles = wrapper.findAll<HTMLInputElement>('input[type="checkbox"]')
    expect(toggles.map((toggle) => toggle.element.checked)).toEqual([false, true, false])

    await wrapper.get('[data-testid="save-member-permissions"]').trigger('click')
    await flushPromises()
    expect(apiMock).toHaveBeenLastCalledWith('/api/v1/admin/member-permissions', {
      method: 'PUT',
      query: { scopeType: 'ORGANIZATION', scopeId: 33 },
      body: {
        permissions: [
          { name: 'MANAGE_SCHEDULES', enabled: false },
          { name: 'MANAGE_FILES', enabled: true },
          { name: 'MANAGE_POSTS', enabled: false },
        ],
      },
    })
  })
  it.each(['スコープ不正', '取得失敗', '権限拒否', '読込中', '権限配列が空'])('P13 %sでは保存ボタン無効でPUTしない', async (condition) => {
    if (condition === 'スコープ不正') scopeStoreStub.current = { type: 'personal', id: '0', name: '個人' }
    if (condition === '権限拒否') teamStoreStub.myTeams = [{ id: 12, role: 'MEMBER' }]
    if (condition === '取得失敗') apiMock.mockRejectedValue(new Error('取得失敗'))
    else if (condition === '読込中') apiMock.mockReturnValue(new Promise(() => {}))
    else apiMock.mockResolvedValue({ data: { ...permissionResponse.data, permissions: condition === '権限配列が空' ? [] : permissionResponse.data.permissions } })
    const wrapper = await mountPage()
    const save = wrapper.get<HTMLButtonElement>('[data-testid="save-member-permissions"]')
    expect(save.element.disabled).toBe(true)
    await save.trigger('click')
    await flushPromises()
    expect(apiMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(0)
    expect(save.classes()).toContain('min-h-11')
  })

  it('P13 取得済みスコープ不一致では保存ボタン無効でPUTしない', async () => {
    apiMock.mockResolvedValueOnce(permissionResponse).mockReturnValue(new Promise(() => {}))
    teamStoreStub.myTeams = [{ id: 12, role: 'ADMIN' }, { id: 13, role: 'ADMIN' }]
    const wrapper = await mountPage()
    expect(wrapper.get<HTMLButtonElement>('[data-testid="save-member-permissions"]').element.disabled).toBe(false)
    scopeStoreStub.current = { type: 'team', id: '13', name: '別チーム' }
    await nextTick()
    await flushPromises()
    const save = wrapper.get<HTMLButtonElement>('[data-testid="save-member-permissions"]')
    expect(save.element.disabled).toBe(true)
    await save.trigger('click')
    expect(apiMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(0)
  })

  it('P13 未編集でも正常時は有効でPUT1回、saving中はloadingで連打を抑止する', async () => {
    let finishSave!: (value: typeof permissionResponse) => void
    apiMock.mockResolvedValueOnce(permissionResponse).mockReturnValue(new Promise<typeof permissionResponse>(resolve => { finishSave = resolve }))
    const wrapper = await mountPage()
    const save = wrapper.get<HTMLButtonElement>('[data-testid="save-member-permissions"]')
    expect(save.element.disabled).toBe(false)
    await save.trigger('click')
    expect(save.attributes('data-loading')).toBe('true')
    expect(save.element.disabled).toBe(true)
    await save.trigger('click')
    expect(apiMock.mock.calls.filter(([, options]) => options?.method === 'PUT')).toHaveLength(1)
    finishSave(permissionResponse)
    await flushPromises()
    expect(save.attributes('data-loading')).toBe('false')
    expect(save.element.disabled).toBe(false)
  })

})
