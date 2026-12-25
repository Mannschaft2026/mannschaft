// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, inject, provide, reactive, ref } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import TeamDigest from '~/pages/teams/[slug]/timeline-digest.vue'
import OrgDigest from '~/pages/organizations/[slug]/timeline-digest.vue'

// CMP-261224-1218: 「ブログに公開」は ADMIN か、MANAGE_CONTENT を委任された副管理者にだけ出す。
const access = vi.hoisted(() => ({
  role: 'ADMIN' as string,
  permissions: [] as string[],
}))
mockNuxtImport('useRoleAccess', () => () => ({
  isScopeAdmin: ref(access.role === 'ADMIN'),
  roleName: ref(access.role),
  can: (p: string) => access.permissions.includes(p),
  loadPermissions: vi.fn(),
}))
mockNuxtImport('useRoute', () => () => reactive({ params: { slug: 'public-a' } }))
mockNuxtImport('useTimelineDigestApi', () => () => ({
  listDigests: vi.fn().mockResolvedValue({ data: [{ id: 1, status: 'GENERATED' }] }),
  deleteDigest: vi.fn(),
  publishDigest: vi.fn(),
  regenerateDigest: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: vi.fn(() => false) }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useDatetime', () => () => ({ formatDate: (value: string) => value }))
mockNuxtImport('useTeamApi', () => () => ({
  getTeam: vi.fn().mockResolvedValue({ data: { numericId: 101 } }),
}))
mockNuxtImport('useOrganizationApi', () => () => ({
  getOrganization: vi.fn().mockResolvedValue({ data: { numericId: 101 } }),
}))

mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({ team: ref({ id: 'public-a', slug: 'public-a', numericId: 101 }) }),
}))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({ org: ref({ id: 'public-a', slug: 'public-a', numericId: 101 }) }),
}))

const Table = defineComponent({
  name: 'DataTable',
  props: ['value'],
  setup(props, { slots }) {
    provide('digestRows', () => props.value as unknown[])
    return () => h('div', slots.default?.())
  },
})
const Column = defineComponent({
  name: 'Column',
  setup(_, { slots }) {
    const rows = inject<() => unknown[]>('digestRows', () => [])
    return () => h('div', rows().map((data) => slots.body?.({ data })))
  },
})
const Button = defineComponent({
  name: 'Button',
  props: ['icon', 'label'],
  setup: (props) => () => h('button', { 'data-icon': props.icon }),
})
const Empty = defineComponent({ setup: () => () => h('div') })

let wrapper: VueWrapper | undefined
beforeEach(() => {
  access.role = 'ADMIN'
  access.permissions = []
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe.each([
  { scope: 'TEAM', component: TeamDigest },
  { scope: 'ORGANIZATION', component: OrgDigest },
])('$scope ダイジェストの「ブログに公開」ボタン', ({ component }) => {
  it.each([
    { label: 'ADMIN', role: 'ADMIN', permissions: [], visible: true },
    {
      label: '委任された副管理者',
      role: 'DEPUTY_ADMIN',
      permissions: ['MANAGE_CONTENT'],
      visible: true,
    },
    { label: '委任のない副管理者', role: 'DEPUTY_ADMIN', permissions: [], visible: false },
    { label: '権限を持つMEMBER', role: 'MEMBER', permissions: ['MANAGE_CONTENT'], visible: false },
  ])('$label: 表示=$visible', async ({ role, permissions, visible }) => {
    access.role = role
    access.permissions = permissions
    wrapper = mount(component, {
      global: {
        mocks: { $t: (key: string) => key },
        directives: { tooltip: {} },
        stubs: {
          DataTable: Table,
          Column,
          Button,
          DigestStatusBadge: Empty,
          DigestGenerateDialog: Empty,
          DigestConfigForm: Empty,
          Dialog: Empty,
          PageHeader: Empty,
          PageLoading: Empty,
          LoadingBounce: Empty,
          DashboardErrorState: Empty,
          ScopeNotFound: Empty,
        },
      },
    })
    await flushPromises()

    // 再生成ボタンは常に出る（一覧の行が描画されていることの確認）
    expect(wrapper.find('[data-icon="pi pi-refresh"]').exists()).toBe(true)
    expect(wrapper.find('[data-icon="pi pi-upload"]').exists()).toBe(visible)
  })
})
