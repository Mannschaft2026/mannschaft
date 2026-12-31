import { defineComponent, h } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import CirculationPage from '~/pages/organizations/[slug]/circulation.vue'

/**
 * CMP-261020-1531 PR-A2（AC-1531-05）: クイック確認の案内の資格は /me/permissions の canManageConfirmable（BE の判定値）を
 * そのまま使う。useRoleAccess を独自の式でモックせず、API 境界（useApi）だけをモックして値が案内まで伝わることを検証する。
 */
const state = vi.hoisted(() => ({ perm: {} as Record<string, unknown>, refresh: vi.fn(), showDrafts: vi.fn() }))
const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-a' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const List = defineComponent({ props: ['scopeType', 'scopeId', 'canManage'], emits: ['select', 'create'], setup(props, { emit, expose }) { expose({ refresh: state.refresh, showDrafts: state.showDrafts }); return () => h('div', [h('button', { 'data-testid': 'list', onClick: () => emit('select', { id: 55, scopeId: 7 }) }, String(props.canManage)), h('button', { 'data-testid': 'create', onClick: () => emit('create') })]) } })
const Create = defineComponent({ props: ['visible', 'scopeType', 'scopeSlug'], emits: ['created', 'draftSaved'], setup: () => () => h('div') })
const Detail = defineComponent({ props: ['visible', 'documentId', 'scopeType', 'scopeId', 'scopeSlug', 'canManage'], emits: ['stamped'], setup(props, { emit }) { return () => h('button', { 'data-testid': 'detail', onClick: () => emit('stamped') }, JSON.stringify(props)) } })
const PERMS: Record<string, Record<string, unknown>> = {
  ADMIN: { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: true },
  DEPUTY_ADMIN: { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true },
  MEMBER: { roleName: 'MEMBER', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false },
}
async function setup(perm: Record<string, unknown>) {
  state.perm = perm
  state.refresh.mockClear()
  apiMock.mockReset().mockImplementation((url: string) =>
    Promise.resolve(url.endsWith('/me/permissions') ? { data: state.perm } : { data: [] }))
  return mountSuspended(CirculationPage, { global: { stubs: { PageLoading: true, PageHeader: true, ConfirmableCirculationGuide: defineComponent({ setup() { return () => h('div', { 'data-testid': 'guide' }) } }), CirculationList: List, CirculationDetailModal: Detail, CirculationCreateModal: Create } } })
}
describe('組織回覧一覧の詳細', () => {
  it.each(['MEMBER', 'ADMIN', 'DEPUTY_ADMIN'])('%s の選択を正しい組織と権限で開き、更新する', async (role) => {
    const w = await setup(PERMS[role]!)
    await w.get('[data-testid="list"]').trigger('click')
    const detail = w.getComponent(Detail)
    expect(detail.props()).toMatchObject({ visible: true, documentId: 55, scopeType: 'organization', scopeId: '7', scopeSlug: 'org-a', canManage: role !== 'MEMBER' })
    await w.get('[data-testid="detail"]').trigger('click')
    expect(state.refresh).toHaveBeenCalledOnce()
  })
})
describe('組織回覧のクイック確認の案内', () => {
  it.each([
    { label: '新 BE の ADMIN', perm: PERMS.ADMIN!, shown: true },
    { label: '新 BE の委任なしの DEPUTY_ADMIN（V216 の既定付与で true）', perm: PERMS.DEPUTY_ADMIN!, shown: true },
    { label: '新 BE の SEND_NOTIFICATION 付き MEMBER（false。BE の送信は 403）', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false }, shown: false },
    { label: '新 BE の明示 false の DEPUTY_ADMIN（代用の式で上書きしない）', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: false }, shown: false },
    { label: '旧 BE の ADMIN', perm: { roleName: 'ADMIN', permissions: [] }, shown: true },
    { label: '旧 BE の SEND_NOTIFICATION を持つ DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'] }, shown: true },
    { label: '旧 BE の委任なしの DEPUTY_ADMIN（既知の制約）', perm: { roleName: 'DEPUTY_ADMIN', permissions: [] }, shown: false },
    { label: '旧 BE の SEND_NOTIFICATION 付き MEMBER', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'] }, shown: false },
    { label: '旧 BE の MEMBER', perm: { roleName: 'MEMBER', permissions: [] }, shown: false },
  ])('AC-1531-05: $label のとき案内は $shown', async ({ perm, shown }) => {
    const w = await setup(perm)
    expect(w.find('[data-testid="guide"]').exists()).toBe(shown)
  })

  it('AC-1531-17: ページ 1 回の表示で /me/permissions は 1 回だけ（判定値は同じ応答に載る）', async () => {
    await setup(PERMS.DEPUTY_ADMIN!)
    expect(apiMock.mock.calls.filter(c => String(c[0]).endsWith('/me/permissions'))).toHaveLength(1)
  })
})

describe('CMP-261227-0758 AC-16: 組織の回覧作成', () => {
  it('「回覧作成」で作成モーダルが組織あてに開き、結果に応じて一覧を更新する', async () => {
    const w = await setup(PERMS.ADMIN!)
    state.showDrafts.mockClear()
    const modal = w.getComponent(Create)
    expect(modal.props('visible')).toBe(false)
    await w.get('[data-testid="create"]').trigger('click')
    expect(modal.props()).toMatchObject({ visible: true, scopeType: 'organization', scopeSlug: 'org-a' })
    modal.vm.$emit('created')
    modal.vm.$emit('draftSaved')
    expect(state.refresh).toHaveBeenCalledOnce()
    expect(state.showDrafts).toHaveBeenCalledOnce()
  })
})
