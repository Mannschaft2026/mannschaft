import { defineComponent, Fragment, h } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import CirculationPage from '~/pages/teams/[slug]/circulation.vue'

/**
 * CMP-261020-1531 PR-A2（AC-1531-05）: クイック確認の案内の資格は /me/permissions の canManageConfirmable（BE の判定値）を
 * そのまま使う。useRoleAccess を独自の式でモックせず、API 境界（useApi）だけをモックして値が案内まで伝わることを検証する。
 * 回覧板の案内はレンズの状態を受け取らない（資格だけで判定する）。
 */
type PermissionData = Record<string, unknown>
const state = vi.hoisted(() => ({ ok: true, perm: {} as Record<string, unknown>, refresh: vi.fn(), showDrafts: vi.fn() }))
const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 't' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const ADMIN: PermissionData = { roleName: 'ADMIN', permissions: [], scopeAdmin: true, scopeAdminOrDeputy: true, canManageConfirmable: true }
function installApi() {
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url.endsWith('/me/permissions')) {
      return state.ok
        ? Promise.resolve({ data: state.perm })
        : Promise.reject(Object.assign(new Error('server error'), { statusCode: 500, response: { status: 500 } }))
    }
    return Promise.resolve({ data: [] })
  })
}

const List = defineComponent({ emits: ['select', 'create'], setup(_, { emit, expose }) { expose({ refresh: state.refresh, showDrafts: state.showDrafts }); return () => h('div', [h('button', { 'data-testid': 'circulation-list', onClick: () => emit('select', { id: 55, scopeId: 8 }) }), h('button', { 'data-testid': 'create', onClick: () => emit('create') })]) } })
const Create = defineComponent({ props: ['visible', 'scopeType', 'scopeSlug'], emits: ['created', 'draftSaved', 'update:visible'], setup: () => () => h('div') })
const Detail = defineComponent({ props: ['visible', 'documentId', 'scopeType', 'scopeId', 'scopeSlug', 'canManage'], setup() { return () => h('div') } })
const stub = (testid: string) => defineComponent({ setup() { return () => h('div', { 'data-testid': testid }) } })
let wrapper: Awaited<ReturnType<typeof mountPage>> | undefined
async function mountPage() {
  return mountSuspended(CirculationPage, {
    global: {
      stubs: {
        PageHeader: stub('page-header'),
        PageLoading: stub('page-loading'),
        ConfirmableCirculationGuide: stub('guide'),
        CirculationList: List,
        CirculationDetailModal: Detail,
        CirculationCreateModal: Create,
      },
    },
  })
}

/** 描画ツリーの最上位が Fragment（= 複数ルート / コメント混在）でないことを検査する。 */
function expectSingleRoot(w: NonNullable<typeof wrapper>) {
  const subTree = w.vm.$.subTree
  expect(subTree.type).not.toBe(Fragment)
  expect(subTree.el).toBeInstanceOf(HTMLElement)
}

describe('CMP-261013-0821 チーム回覧ページの単一ルート', () => {
  beforeEach(() => { state.ok = true; state.perm = ADMIN; installApi() })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('成功パスは単一ルートで本文（一覧）を描画する', async () => {
    wrapper = await mountPage()
    expectSingleRoot(wrapper)
    expect(wrapper.find('[data-testid="circulation-list"]').exists()).toBe(true)
  })

  it('チーム一覧の選択でチーム詳細と管理権限を渡す', async () => {
    wrapper = await mountPage()
    await wrapper.get('[data-testid="circulation-list"]').trigger('click')
    expect(wrapper.getComponent(Detail).props()).toMatchObject({ visible: true, documentId: 55, scopeType: 'team', scopeId: '8', scopeSlug: 't', canManage: true })
  })

  it.each([
    { label: '新 BE の ADMIN', perm: ADMIN, shown: true },
    { label: '新 BE の委任なしの DEPUTY_ADMIN（V216 の既定付与で true）', perm: { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true }, shown: true },
    { label: '新 BE の SEND_NOTIFICATION 付き MEMBER（false。BE の送信は 403）', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: false, canManageConfirmable: false }, shown: false },
    { label: '新 BE の明示 false の DEPUTY_ADMIN（代用の式で上書きしない）', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: false }, shown: false },
    { label: '旧 BE の ADMIN', perm: { roleName: 'ADMIN', permissions: [] }, shown: true },
    { label: '旧 BE の SEND_NOTIFICATION を持つ DEPUTY_ADMIN', perm: { roleName: 'DEPUTY_ADMIN', permissions: ['SEND_NOTIFICATION'] }, shown: true },
    { label: '旧 BE の委任なしの DEPUTY_ADMIN（既知の制約）', perm: { roleName: 'DEPUTY_ADMIN', permissions: [] }, shown: false },
    { label: '旧 BE の SEND_NOTIFICATION 付き MEMBER', perm: { roleName: 'MEMBER', permissions: ['SEND_NOTIFICATION'] }, shown: false },
    { label: '旧 BE の MEMBER', perm: { roleName: 'MEMBER', permissions: [] }, shown: false },
  ])('AC-1531-05: $label のときクイック確認の案内は $shown', async ({ perm, shown }) => {
    state.perm = perm
    wrapper = await mountPage()
    expect(wrapper.find('[data-testid="guide"]').exists()).toBe(shown)
  })

  it('AC-1531-17: ページ 1 回の表示で /me/permissions は 1 回だけ（判定値は同じ応答に載る）', async () => {
    state.perm = { roleName: 'DEPUTY_ADMIN', permissions: [], scopeAdmin: false, scopeAdminOrDeputy: true, canManageConfirmable: true }
    wrapper = await mountPage()
    expect(apiMock.mock.calls.filter(c => String(c[0]).endsWith('/me/permissions'))).toHaveLength(1)
  })

  it('権限取得失敗のエラー面も単一ルートで再試行ボタンを描画する', async () => {
    state.ok = false
    wrapper = await mountPage()
    expectSingleRoot(wrapper)
    expect(wrapper.find('[data-testid="circulation-list"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('common.scopeShell.load_error_title')
  })
})

describe('CMP-261227-0758 AC-16: チームの回覧作成', () => {
  beforeEach(() => { state.ok = true; state.perm = ADMIN; installApi(); state.refresh.mockClear(); state.showDrafts.mockClear() })
  afterEach(() => { wrapper?.unmount(); wrapper = undefined })

  it('「回覧作成」で作成モーダルがチームあてに開き、結果に応じて一覧を更新する', async () => {
    wrapper = await mountPage()
    const modal = wrapper.getComponent(Create)
    expect(modal.props('visible')).toBe(false)
    await wrapper.get('[data-testid="create"]').trigger('click')
    expect(modal.props()).toMatchObject({ visible: true, scopeType: 'team', scopeSlug: 't' })
    modal.vm.$emit('created')
    expect(state.refresh).toHaveBeenCalledOnce()
    expect(state.showDrafts).not.toHaveBeenCalled()
    modal.vm.$emit('draftSaved')
    expect(state.showDrafts).toHaveBeenCalledOnce()
    expect(state.refresh).toHaveBeenCalledOnce()
  })
})
