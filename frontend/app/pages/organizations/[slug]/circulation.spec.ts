import { computed, defineComponent, h } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import CirculationPage from '~/pages/organizations/[slug]/circulation.vue'

const state = vi.hoisted(() => ({ role: 'MEMBER', refresh: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-a' } }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: computed(() => ['ADMIN', 'DEPUTY_ADMIN'].includes(state.role)), loadPermissions: vi.fn().mockResolvedValue({ ok: true }) }))
const List = defineComponent({ props: ['scopeType', 'scopeId', 'canManage'], emits: ['select'], setup(props, { emit, expose }) { expose({ refresh: state.refresh }); return () => h('button', { 'data-testid': 'list', onClick: () => emit('select', { id: 55, scopeId: 7 }) }, String(props.canManage)) } })
const Detail = defineComponent({ props: ['visible', 'documentId', 'scopeType', 'scopeId', 'scopeSlug', 'canManage'], emits: ['stamped'], setup(props, { emit }) { return () => h('button', { 'data-testid': 'detail', onClick: () => emit('stamped') }, JSON.stringify(props)) } })
async function setup(role: string) {
  state.role = role
  state.refresh.mockClear()
  return mountSuspended(CirculationPage, { global: { stubs: { PageLoading: true, PageHeader: true, ConfirmableCirculationGuide: true, CirculationList: List, CirculationDetailModal: Detail } } })
}
describe('組織回覧一覧の詳細', () => {
  it.each(['MEMBER', 'ADMIN', 'DEPUTY_ADMIN'])('%s の選択を正しい組織と権限で開き、更新する', async (role) => {
    const w = await setup(role)
    await w.get('[data-testid="list"]').trigger('click')
    const detail = w.getComponent(Detail)
    expect(detail.props()).toMatchObject({ visible: true, documentId: 55, scopeType: 'organization', scopeId: '7', scopeSlug: 'org-a', canManage: role !== 'MEMBER' })
    await w.get('[data-testid="detail"]').trigger('click')
    expect(state.refresh).toHaveBeenCalledOnce()
  })
})
