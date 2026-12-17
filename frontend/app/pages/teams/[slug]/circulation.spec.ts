import { computed, defineComponent, Fragment, h } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import CirculationPage from '~/pages/teams/[slug]/circulation.vue'

const state = vi.hoisted(() => ({ ok: true, role: 'ADMIN', sendNotification: false }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 't' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: computed(() => ['ADMIN', 'DEPUTY_ADMIN'].includes(state.role)),
  canManageConfirmable: computed(() => state.role === 'ADMIN' || (state.role === 'DEPUTY_ADMIN' && state.sendNotification)),
  loadPermissions: vi.fn(async () => ({ ok: state.ok })),
}))

const List = defineComponent({ emits: ['select'], setup(_, { emit }) { return () => h('button', { 'data-testid': 'circulation-list', onClick: () => emit('select', { id: 55, scopeId: 8 }) }) } })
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
        CirculationCreateModal: true,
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
  beforeEach(() => { state.ok = true; state.role = 'ADMIN'; state.sendNotification = false })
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
    ['ADMIN', false, true],
    ['DEPUTY_ADMIN', true, true],
    ['DEPUTY_ADMIN', false, false],
    ['MEMBER', false, false],
  ])('%s（SEND_NOTIFICATION=%s）のときクイック確認の案内は %s', async (role, sendNotification, shown) => {
    state.role = role
    state.sendNotification = sendNotification
    wrapper = await mountPage()
    expect(wrapper.find('[data-testid="guide"]').exists()).toBe(shown)
  })

  it('権限取得失敗のエラー面も単一ルートで再試行ボタンを描画する', async () => {
    state.ok = false
    wrapper = await mountPage()
    expectSingleRoot(wrapper)
    expect(wrapper.find('[data-testid="circulation-list"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('common.scopeShell.load_error_title')
  })
})
