import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, ref } from 'vue'
import TeamMembersPage from '~/pages/teams/[slug]/members.vue'
import OrgMembersPage from '~/pages/organizations/[slug]/members.vue'

/**
 * CMP-261004-1940 AC-11: 退出を 409 ROLE_004 で断られた唯一の ADMIN が、案内どおりメンバー画面へ進むと、
 * オーナー委譲の打診中であること・取消ボタン・再打診できないことを、チームでも組織でも確認できる。
 *
 * 実物のメンバー画面（pages/{teams,organizations}/[slug]/members.vue）と実物の TransferOwnershipPanel を通し、
 * API 境界・シェルの文脈・確認ダイアログだけを代役にする。
 */
const mocks = vi.hoisted(() => ({
  teamPending: vi.fn(),
  teamCancel: vi.fn(),
  orgPending: vi.fn(),
  orgCancel: vi.fn(),
  confirm: vi.fn(),
  success: vi.fn(),
  path: { current: '' },
}))

vi.mock('~/composables/useTeamApi', () => ({
  useTeamApi: () => ({
    getPendingOwnershipOffers: mocks.teamPending,
    cancelOwnershipOffer: mocks.teamCancel,
    createOwnershipOffer: vi.fn(),
    getMembers: vi.fn().mockResolvedValue({ data: [] }),
  }),
}))
vi.mock('~/composables/useOrganizationApi', () => ({
  useOrganizationApi: () => ({
    getPendingOwnershipOffers: mocks.orgPending,
    cancelOwnershipOffer: mocks.orgCancel,
    createOwnershipOffer: vi.fn(),
    getMembers: vi.fn().mockResolvedValue({ data: [] }),
  }),
}))
vi.mock('~/composables/useConfirmDialog', () => ({ useConfirmDialog: () => ({ confirmAction: mocks.confirm }) }))
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ success: mocks.success, error: vi.fn(), info: vi.fn(), warn: vi.fn() }),
}))

const shell = () => ({
  permissionsLoading: ref(false),
  isAdmin: computed(() => true),
  isAdminOrDeputy: computed(() => true),
  displayName: computed(() => 'A'),
  refresh: vi.fn(),
  adminLens: ref(false),
  canManagePermissionGroups: ref(false),
  canGrantAdminOnlyPermissions: ref(false),
})
vi.mock('~/composables/useTeamShellContext', () => ({ useTeamShellContext: () => ({ ...shell(), team: ref({ numericId: 1 }) }) }))
vi.mock('~/composables/useOrgShellContext', () => ({ useOrgShellContext: () => ({ ...shell(), org: ref({ numericId: 1 }) }) }))
mockNuxtImport('useRoute', () => () => ({ path: mocks.path.current, fullPath: mocks.path.current, params: { slug: 'a' }, query: {}, hash: '', meta: {}, matched: [] }))

const ja = JSON.parse(readFileSync(resolve('app/locales/ja/common.json'), 'utf-8')) as { error: Record<string, string> }

const scopes = [
  { label: 'チーム', page: TeamMembersPage, path: '/teams/a/members', pending: mocks.teamPending, cancel: mocks.teamCancel },
  { label: '組織', page: OrgMembersPage, path: '/organizations/a/members', pending: mocks.orgPending, cancel: mocks.orgCancel },
]

beforeEach(() => {
  vi.clearAllMocks()
  mocks.teamPending.mockResolvedValue({ data: [] })
  mocks.orgPending.mockResolvedValue({ data: [] })
})

describe('CMP-261004-1940 AC-11 案内先のメンバー画面で打診中の状態と次の操作を確認できる', () => {
  it('案内文はメンバー画面でのオーナー委譲の状況確認を指している', () => {
    expect(ja.error.ROLE_004).toContain('メンバー画面でオーナー委譲の状況を確認')
  })

  it.each(scopes)('$label: 打診中の表示と取消ボタンを出し、再打診はできない。取消すと再打診できる', async ({ page, path, pending, cancel }) => {
    mocks.path.current = path
    pending.mockResolvedValue({ data: [{ offerId: 'offer-1', target: { userId: 200, displayName: '引き継ぎ先さん' } }] })
    cancel.mockResolvedValue(undefined)
    const w = await mountSuspended(page, {
      global: { stubs: { MemberTable: true, TransferOwnershipOfferCard: true, TeamMemberPermissionGroupsDialog: true, NuxtPage: true } },
    })
    await flushPromises()
    const t = (w.vm as unknown as { $t: (key: string, params?: Record<string, unknown>) => string }).$t

    expect(pending).toHaveBeenCalledWith('a')
    const banner = w.get('[data-testid="transfer-ownership-pending"]')
    expect(banner.text()).toContain(t('role.transfer.offer.pendingByMe', { name: '引き継ぎ先さん' }))
    const cancelButton = banner.get('[data-testid="transfer-ownership-cancel-pending"]')
    expect(cancelButton.text()).toContain(t('role.transfer.offer.cancel'))
    expect(cancelButton.attributes('disabled')).toBeUndefined()
    expect(w.get('[data-testid="transfer-ownership-open"]').attributes('disabled')).toBeDefined()

    await cancelButton.trigger('click')
    expect(mocks.confirm).toHaveBeenCalledTimes(1)
    expect(cancel).not.toHaveBeenCalled()
    await (mocks.confirm.mock.calls[0]![0] as { onAccept: () => Promise<void> }).onAccept()
    await flushPromises()

    expect(cancel).toHaveBeenCalledWith('a', 'offer-1')
    expect(w.find('[data-testid="transfer-ownership-pending"]').exists()).toBe(false)
    expect(w.get('[data-testid="transfer-ownership-open"]').attributes('disabled')).toBeUndefined()
    w.unmount()
  })
})
