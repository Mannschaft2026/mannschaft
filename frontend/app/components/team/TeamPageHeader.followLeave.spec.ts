import { beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { TeamResponse } from '~/types/team'
import type { FollowUiStatus } from '~/composables/useFollowSelfStatus'
import TeamPageHeader from './TeamPageHeader.vue'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

// 先行リリースの閉鎖（A4-2。CMP-261201-2347）は開・機能別キーは全 ON にして従来の導線を検証する（閉鎖中は tests/unit/components/scope-admin-closed-links.spec.ts で検証。フォロー・サポーターの閉鎖中は scopeHeaderFollow.closure.spec.ts）。
beforeEach(() => {
  const store = useFeatureFlagStore()
  store.closureState = 'open'
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
})

/**
 * フォロー解除・退出表示の受け入れ条件テスト（チームヘッダー・CMP-261001-0835）。
 * `OrgPageHeader.followLeave.spec.ts` と同型（組織・チーム双方が対象 AC）。
 * ADMIN の退出は CMP-261004-1940（2026-12-28 マスター御裁可③）で「出さない」から「出す」へ変えた。
 */

const MenuStub = {
  props: ['model'],
  template: '<div data-testid="overflow-menu-stub" />',
}

const stubs = {
  ProfileHeader: { template: '<div><slot /></div>' },
  FavoriteToggleButton: true,
  RoleBadge: true,
  Tag: true,
  Menu: MenuStub,
  BroadcastWizard: true,
  Button: {
    props: ['label', 'loading', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>',
  },
}

function makeTeam(supporterEnabled: boolean): TeamResponse {
  return {
    id: 1,
    numericId: 1,
    slug: 'team-a',
    visibility: { visibility: 'PRIVATE', supporterEnabled },
    metadata: { memberCount: 3 },
    location: { template: 'default' },
  } as unknown as TeamResponse
}

interface MountOpts {
  roleName: string | null
  isAdmin?: boolean
  followStatus: FollowUiStatus
  followPermissionSyncError?: boolean
  supporterEnabled?: boolean
}

async function mountHeader(opts: MountOpts) {
  return mountSuspended(TeamPageHeader, {
    props: {
      team: makeTeam(opts.supporterEnabled ?? false),
      displayName: 'チームA',
      roleName: opts.roleName,
      isAdmin: opts.isAdmin ?? false,
      isAdminOrDeputy: opts.isAdmin ?? false,
      followStatus: opts.followStatus,
      followLoading: false,
      followPermissionSyncError: opts.followPermissionSyncError ?? false,
      joinRequestStatus: 'UNKNOWN',
      joinRequestLoading: false,
      templateLabel: {},
    },
    global: { stubs },
  })
}

describe('TeamPageHeader フォロー解除・退出（CMP-261001-0835）', () => {
  // AC-1
  it('AC-1: SUPPORTER ロール・supporterEnabled=false でも APPROVED なら「フォロー解除」導線が出る', async () => {
    const wrapper = await mountHeader({ roleName: 'SUPPORTER', followStatus: 'APPROVED', supporterEnabled: false })
    const button = wrapper.find('[data-testid="follow-unfollow-button"]')
    expect(button.exists()).toBe(true)

    await button.trigger('click')
    expect(wrapper.emitted('showCancelConfirm')).toHaveLength(1)
  })

  it('AC-1: roleName=null でも APPROVED なら「フォロー解除」導線が出る', async () => {
    const wrapper = await mountHeader({ roleName: null, followStatus: 'APPROVED' })
    expect(wrapper.find('[data-testid="follow-unfollow-button"]').exists()).toBe(true)
  })

  // AC-2
  it('AC-2: SUPPORTER には退出ボタン（インライン）が出ない', async () => {
    const wrapper = await mountHeader({ roleName: 'SUPPORTER', isAdmin: false, followStatus: 'APPROVED' })
    expect(wrapper.find('[data-testid="team-leave-button"]').exists()).toBe(false)
  })

  it('AC-2: SUPPORTER には⋯メニューにも退出項目が無い', async () => {
    const wrapper = await mountHeader({ roleName: 'SUPPORTER', isAdmin: false, followStatus: 'APPROVED' })
    const menu = wrapper.findComponent(MenuStub)
    const items = (menu.props('model') ?? []) as { label: string }[]
    expect(items.some(i => i.label === 'チームから退出')).toBe(false)
  })

  // AC-3
  it('AC-3: MEMBER(非ADMIN) には退出が出る', async () => {
    const wrapper = await mountHeader({ roleName: 'MEMBER', isAdmin: false, followStatus: 'NONE' })
    expect(wrapper.find('[data-testid="team-leave-button"]').exists()).toBe(true)
  })

  it('AC-3: MEMBER にはフォロー系ボタンが出ない', async () => {
    const wrapper = await mountHeader({ roleName: 'MEMBER', isAdmin: false, followStatus: 'NONE', supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-apply-button"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="follow-unfollow-button"]').exists()).toBe(false)
  })

  // CMP-261004-1940（2026-12-28 マスター御裁可③）: 仕様（F01.2 02_api_design「自主退会（ADMIN / DEPUTY_ADMIN / MEMBER）」）どおり、
  // ADMIN にも退出の導線を出す（旧契約「ADMIN には退出が出ない」を裁可により反転）。最後の ADMIN は BE が 409 ROLE_004 で断り、案内を出す。
  it('CMP-261004-1940 AC-7: ADMIN にも退出ボタン（インライン）が出て、押すと確認を開く', async () => {
    const wrapper = await mountHeader({ roleName: 'ADMIN', isAdmin: true, followStatus: 'NONE' })
    const button = wrapper.find('[data-testid="team-leave-button"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')
    expect(wrapper.emitted('showLeaveConfirm')).toHaveLength(1)
  })

  it('CMP-261004-1940 AC-7: ADMIN には⋯メニュー（モバイル）にも退出項目が出る', async () => {
    const wrapper = await mountHeader({ roleName: 'ADMIN', isAdmin: true, followStatus: 'NONE' })
    const items = (wrapper.findComponent(MenuStub).props('model') ?? []) as { label: string, command?: () => void }[]
    // 試験環境の既定ロケールに依らないよう、表示名は i18n から引く
    const leaveLabel = (wrapper.vm as unknown as { $t: (key: string) => string }).$t('teamShell.action.leave_button')
    expect(leaveLabel).not.toBe('teamShell.action.leave_button')
    const leave = items.find(i => i.label === leaveLabel)
    expect(leave).toBeDefined()
    leave!.command?.()
    expect(wrapper.emitted('showLeaveConfirm')).toHaveLength(1)
  })

  it('CMP-261004-1940 AC-7（守る契約）: ADMIN にもフォロー系ボタンは出ない', async () => {
    const wrapper = await mountHeader({ roleName: 'ADMIN', isAdmin: true, followStatus: 'NONE', supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-apply-button"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="follow-unfollow-button"]').exists()).toBe(false)
  })

  it('CMP-261004-1940 AC-7（守る契約）: 非所属者（roleName=null・URL 直打ち）には退出がインラインにも⋯メニューにも出ない', async () => {
    const wrapper = await mountHeader({ roleName: null, isAdmin: false, followStatus: 'NONE', supporterEnabled: true })
    expect(wrapper.find('[data-testid="team-leave-button"]').exists()).toBe(false)
    // ⋯メニューは項目が無ければ描画しない
    const menu = wrapper.findComponent(MenuStub)
    const items = (menu.exists() ? menu.props('model') ?? [] : []) as { label: string }[]
    const leaveLabel = (wrapper.vm as unknown as { $t: (key: string) => string }).$t('teamShell.action.leave_button')
    expect(items.some(i => i.label === leaveLabel)).toBe(false)
  })

  // AC-4
  it('AC-4: NONE・roleName無し・supporterEnabled=true なら「フォローする」が出る', async () => {
    const wrapper = await mountHeader({ roleName: null, followStatus: 'NONE', supporterEnabled: true })
    const button = wrapper.find('[data-testid="follow-apply-button"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')
    expect(wrapper.emitted('applySupporter')).toHaveLength(1)
  })

  it('AC-4: NONE でも supporterEnabled=false なら「フォローする」は出ない', async () => {
    const wrapper = await mountHeader({ roleName: null, followStatus: 'NONE', supporterEnabled: false })
    expect(wrapper.find('[data-testid="follow-apply-button"]').exists()).toBe(false)
  })

  it('AC-4: PENDING なら「申請取消」導線が出る', async () => {
    const wrapper = await mountHeader({ roleName: null, followStatus: 'PENDING', supporterEnabled: true })
    const button = wrapper.find('[data-testid="follow-pending-cancel-button"]')
    expect(button.exists()).toBe(true)
    await button.trigger('click')
    expect(wrapper.emitted('cancelSupporter')).toHaveLength(1)
  })

  // 検分修繕: MEMBER/ADMIN 等の正規所属ロールに PENDING 申請が併存しても「取消」は出さない
  // （BE はこの PENDING を解除対象として扱わないため、取消ボタンを出すと誤操作導線になる）。
  it('検分修繕: PENDING でも MEMBER の正規所属があれば「取消」導線を出さない', async () => {
    const wrapper = await mountHeader({ roleName: 'MEMBER', followStatus: 'PENDING', supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-pending-cancel-button"]').exists()).toBe(false)
  })

  it('検分修繕: PENDING でも ADMIN の正規所属があれば「取消」導線を出さない', async () => {
    const wrapper = await mountHeader({ roleName: 'ADMIN', isAdmin: true, followStatus: 'PENDING', supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-pending-cancel-button"]').exists()).toBe(false)
  })

  it('検分修繕: PENDING で roleName=SUPPORTER のときは「取消」導線が出る', async () => {
    const wrapper = await mountHeader({ roleName: 'SUPPORTER', followStatus: 'PENDING', supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-pending-cancel-button"]').exists()).toBe(true)
  })

  // AC台帳の不足分: AC-4 で visibility 自体が未設定（null/undefined）でも例外なく「フォローする」を出さない。
  it('AC-4 不足分: team.visibility が未設定でも「フォローする」は出ない（例外も発生しない）', async () => {
    const wrapper = await mountSuspended(TeamPageHeader, {
      props: {
        team: { id: 1, numericId: 1, slug: 'team-a', metadata: { memberCount: 3 }, location: { template: 'default' } } as unknown as TeamResponse,
        displayName: 'チームA',
        roleName: null,
        isAdmin: false,
        isAdminOrDeputy: false,
        followStatus: 'NONE',
        followLoading: false,
        followPermissionSyncError: false,
        joinRequestStatus: 'UNKNOWN',
        joinRequestLoading: false,
        templateLabel: {},
      },
      global: { stubs },
    })
    expect(wrapper.find('[data-testid="follow-apply-button"]').exists()).toBe(false)
  })

  // AC-6
  it.each(['UNKNOWN', 'LOADING'] as const)('AC-6: %s の間は「フォローする」もエラー表示も出ない', async (status) => {
    const wrapper = await mountHeader({ roleName: null, followStatus: status, supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-apply-button"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="follow-fetch-error"]').exists()).toBe(false)
  })

  it('AC-6: ERROR のときはエラー表示と再試行ボタンが出る', async () => {
    const wrapper = await mountHeader({ roleName: null, followStatus: 'ERROR', supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-fetch-error"]').exists()).toBe(true)
    const retry = wrapper.find('[data-testid="follow-retry-button"]')
    expect(retry.exists()).toBe(true)
    await retry.trigger('click')
    expect(wrapper.emitted('retryFollowStatus')).toHaveLength(1)
  })

  // AC-9
  it('AC-9: 同期失敗中は NONE でも「フォローする」を出さず、同期エラー＋再試行を出す', async () => {
    const wrapper = await mountHeader({
      roleName: null,
      followStatus: 'NONE',
      supporterEnabled: true,
      followPermissionSyncError: true,
    })
    expect(wrapper.find('[data-testid="follow-apply-button"]').exists()).toBe(false)
    const retry = wrapper.find('[data-testid="follow-permission-sync-retry-button"]')
    expect(wrapper.find('[data-testid="follow-permission-sync-error"]').exists()).toBe(true)
    expect(retry.exists()).toBe(true)
    await retry.trigger('click')
    expect(wrapper.emitted('retryFollowPermissionSync')).toHaveLength(1)
  })

  // CMP-261226-0029 A-13: 登録直後の権限の取り直しの失敗。シェルはこの間 ScopeMenuLoadError を隠すので、ヘッダーが必ず出す。
  // APPROVED = 権限だけが失敗、ERROR = 状態の取得と権限の両方が失敗（applySupporter を通した到達は
  // useScopeFollowWiring.headcountRender.spec.ts で確かめる）。どちらも、出す再試行は権限の 1 つだけ。
  it.each(['APPROVED', 'ERROR'] as const)('A-13: 登録後の同期失敗中は followStatus=%s でも、同期エラー＋再試行を出す', async (followStatus) => {
    const wrapper = await mountHeader({ roleName: null, followStatus, supporterEnabled: true, followPermissionSyncError: true })
    expect(wrapper.find('[data-testid="follow-permission-sync-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="follow-fetch-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="follow-unfollow-button"]').exists()).toBe(false)
    await wrapper.find('[data-testid="follow-permission-sync-retry-button"]').trigger('click')
    expect(wrapper.emitted('retryFollowPermissionSync')).toHaveLength(1)
  })
  // 登録後の状態の取得だけが失敗したとき（権限は取れて roleName=SUPPORTER）。
  it('A-13: SUPPORTER でも ERROR なら、状態のエラーと再試行が出て「フォローする」は出ない', async () => {
    const wrapper = await mountHeader({ roleName: 'SUPPORTER', followStatus: 'ERROR', supporterEnabled: true })
    expect(wrapper.find('[data-testid="follow-fetch-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="follow-retry-button"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="follow-apply-button"]').exists()).toBe(false)
  })
})
