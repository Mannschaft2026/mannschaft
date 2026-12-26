// @vitest-environment happy-dom
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, reactive, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import TeamPage from './facilities.vue'
import OrganizationPage from '~/pages/organizations/[slug]/facilities.vue'

const state = vi.hoisted(() => ({ gate: 'ok', teamId: 41 as number | undefined, roleName: 'ADMIN', canManage: true, role: vi.fn(), resolveTeam: vi.fn(), resolveOrg: vi.fn(), markIfDenied: vi.fn(), reloadGate: vi.fn(), roleFactory: vi.fn() }))
const route = reactive({ params: { slug: 'test-scope' } })
mockNuxtImport('useRoute', () => () => route)
mockNuxtImport('useTeamAccessGate', () => () => ({ team: ref({ numericId: state.teamId }), state: ref(state.gate), error: ref({ statusCode: 503 }), load: state.reloadGate, onOk: (fn: () => unknown) => { if (state.gate === 'ok') void fn() } }))
mockNuxtImport('useRoleAccess', () => (scope: string, slug: string, options: unknown) => {
  state.roleFactory(scope, slug, options)
  return { canManageScope: ref(state.canManage), roleName: ref(state.roleName), loadPermissions: state.role }
})
mockNuxtImport('useScopeNumericId', () => () => ({ resolveTeamNumericId: state.resolveTeam, resolveOrgNumericId: state.resolveOrg }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: state.markIfDenied }))
const wrappers: ReturnType<typeof mount>[] = []
const Workspace = defineComponent({ name: 'FacilityWorkspace', props: ['scopeType', 'scopeId', 'canManage', 'canBook'], template: '<div data-testid="workspace" :data-scope="scopeType" :data-id="scopeId" :data-manage="canManage" :data-book="canBook" />' })
const ErrorState = defineComponent({ name: 'DashboardErrorState', props: ['error'], emits: ['retry'], template: '<button data-testid="error" @click="$emit(\'retry\')">retry</button>' })
async function render(scope: 'team' | 'organization') {
  const wrapper = mount(scope === 'team' ? TeamPage : OrganizationPage, { global: { stubs: { FacilityWorkspace: Workspace, DashboardErrorState: ErrorState, ScopeNotFound: { template: '<div data-testid="denied" />' }, PageLoading: { template: '<div data-testid="loading" />' } } } })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
beforeEach(() => {
  // 詳細の拒否で描く ScopeDeniedEntry がストアを読む（CMP-261010-1128。閉鎖状態は未取得なので「見つかりません」になる）
  setActivePinia(createPinia())
  vi.clearAllMocks()
  route.params.slug = 'test-scope'
  state.gate = 'ok'; state.teamId = 41; state.roleName = 'ADMIN'; state.canManage = true
  state.role.mockReset().mockResolvedValue({ ok: true })
  state.resolveTeam.mockReset().mockResolvedValue(41)
  state.resolveOrg.mockReset().mockResolvedValue(42)
  state.markIfDenied.mockReset().mockImplementation((e: { statusCode?: number }) => e.statusCode === 403 || e.statusCode === 404)
})
afterEach(() => { for (const wrapper of wrappers.splice(0)) wrapper.unmount() })
for (const scope of ['team', 'organization'] as const) {
  describe(`${scope} の施設ページ`, () => {
    it('表示 slug から数値 scope ID と管理権限を渡す', async () => {
      const wrapper = await render(scope)
      expect(wrapper.get('[data-testid="workspace"]').attributes()).toMatchObject({ 'data-scope': scope, 'data-id': scope === 'team' ? '41' : '42', 'data-manage': 'true', 'data-book': 'true' })
      expect(state.roleFactory).toHaveBeenCalledWith(scope, expect.objectContaining({ value: 'test-scope' }), { watchScope: false })
      if (scope === 'team') expect(state.resolveTeam).not.toHaveBeenCalled()
      else expect(state.resolveOrg).toHaveBeenCalledWith('test-scope')
    })
    it.each([['MEMBER', true], ['SUPPORTER', false]])('%s は適切な予約可否を渡す', async (role, canBook) => {
      state.roleName = role; state.canManage = false
      const wrapper = await render(scope)
      expect(wrapper.get('[data-testid="workspace"]').attributes()).toMatchObject({ 'data-manage': 'false', 'data-book': String(canBook) })
    })
    it('権限取得の通信失敗は本文を出さず再試行で回復する', async () => {
      state.role.mockResolvedValueOnce({ ok: false, error: { statusCode: 503 } })
      const wrapper = await render(scope)
      expect(wrapper.find('[data-testid="workspace"]').exists()).toBe(false)
      await wrapper.get('[data-testid="error"]').trigger('click'); await flushPromises()
      expect(state.role).toHaveBeenCalledTimes(2)
      expect(wrapper.find('[data-testid="workspace"]').exists()).toBe(true)
    })
  })
}
describe('チームの施設ページ', () => {
  it('スコープゲートが判定中は本文の権限・数値IDを取得しない', async () => {
    state.gate = 'loading'
    const wrapper = await render('team')
    expect(wrapper.find('[data-testid="loading"]').exists()).toBe(true)
    expect(state.role).not.toHaveBeenCalled(); expect(state.resolveTeam).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="workspace"]').exists()).toBe(false)
  })
  it('スコープゲート拒否は本文に入らない', async () => {
    state.gate = 'notFound'
    const wrapper = await render('team')
    expect(wrapper.find('[data-testid="denied"]').exists()).toBe(true)
    expect(state.role).not.toHaveBeenCalled()
  })
  it.each([403, 404])('権限取得で %i は施設の空一覧や操作を表示しない', async (statusCode) => {
    state.role.mockResolvedValueOnce({ ok: false, error: { statusCode } })
    const wrapper = await render('team')
    expect(wrapper.find('[data-testid="workspace"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="error"]').exists()).toBe(true)
  })
  it('ゲート結果に数値IDがない場合は slug を解決する', async () => {
    state.teamId = undefined
    const wrapper = await render('team')
    expect(state.resolveTeam).toHaveBeenCalledWith('test-scope')
    expect(wrapper.get('[data-testid="workspace"]').attributes('data-id')).toBe('41')
  })
})
describe('組織の施設ページ', () => {
  it('切替後に届く旧組織の数値IDを表示しない', async () => {
    let resolveOld!: (id: number) => void
    const oldResult = new Promise<number>(resolve => { resolveOld = resolve })
    state.resolveOrg.mockImplementation((slug: string) => slug === 'test-scope' ? oldResult : Promise.resolve(77))
    const wrapper = await render('organization')
    expect(wrapper.find('[data-testid="workspace"]').exists()).toBe(false)
    route.params.slug = 'next-scope'
    await flushPromises()
    expect(wrapper.get('[data-testid="workspace"]').attributes('data-id')).toBe('77')
    resolveOld(42)
    await flushPromises()
    expect(wrapper.get('[data-testid="workspace"]').attributes('data-id')).toBe('77')
  })
  it.each([403, 404])('組織解決で %i は拒否状態として空一覧を出さない', async (statusCode) => {
    state.resolveOrg.mockRejectedValueOnce({ statusCode })
    const wrapper = await render('organization')
    expect(wrapper.find('[data-testid="denied"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="workspace"]').exists()).toBe(false)
    expect(state.role).not.toHaveBeenCalled()
    expect(state.markIfDenied).toHaveBeenCalledWith({ statusCode })
  })
})
