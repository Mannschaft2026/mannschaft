import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { TeamResponse } from '~/types/team'
import type { OrgDetail } from '~/composables/useOrgDetail'
import type { FollowUiStatus } from '~/composables/useFollowSelfStatus'
import type { ClosureState } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import TeamPageHeader from './team/TeamPageHeader.vue'
import OrgPageHeader from './organization/OrgPageHeader.vue'

/**
 * 先行リリース A4-2 T5（CMP-261201-2347）: フォロー（サポーター）は範囲外機能。
 * チーム・組織のヘッダーは、閉鎖中・閉鎖状態が未取得（取得失敗）のときフォロー／サポーターの
 * ボタン・状態表示とサポーター数を出さない（AC-1・AC-4）。開放中は従来どおり出す（AC-2）。
 */

const stubs = {
  ProfileHeader: { template: '<div><slot /></div>' },
  FavoriteToggleButton: true,
  RoleBadge: true,
  Tag: true,
  Menu: { props: ['model'], template: '<div />' },
  BroadcastWizard: true,
  Button: {
    props: ['label', 'loading', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>',
  },
}

const FOLLOW_TEST_IDS = [
  'follow-unfollow-button',
  'follow-pending-cancel-button',
  'follow-fetch-error',
  'follow-permission-sync-error',
  'follow-apply-button',
] as const

/** 各フォロー状態と、その状態で出る要素の data-testid。 */
const CASES: { followStatus: FollowUiStatus, roleName: string | null, syncError: boolean, testId: string }[] = [
  { followStatus: 'APPROVED', roleName: 'SUPPORTER', syncError: false, testId: 'follow-unfollow-button' },
  { followStatus: 'PENDING', roleName: null, syncError: false, testId: 'follow-pending-cancel-button' },
  { followStatus: 'ERROR', roleName: null, syncError: false, testId: 'follow-fetch-error' },
  { followStatus: 'NONE', roleName: null, syncError: true, testId: 'follow-permission-sync-error' },
  { followStatus: 'NONE', roleName: null, syncError: false, testId: 'follow-apply-button' },
]

function setClosure(state: ClosureState) {
  useFeatureFlagStore().closureState = state
}

async function mountTeam(c: (typeof CASES)[number]) {
  const team = {
    id: 1,
    numericId: 1,
    slug: 'team-a',
    visibility: { visibility: 'PRIVATE', supporterEnabled: true },
    metadata: { memberCount: 3 },
    social: { supporterCount: 4 },
    location: { template: 'default' },
  } as unknown as TeamResponse
  return mountSuspended(TeamPageHeader, {
    props: {
      team,
      displayName: 'チームA',
      roleName: c.roleName,
      isAdmin: false,
      isAdminOrDeputy: false,
      followStatus: c.followStatus,
      followLoading: false,
      followPermissionSyncError: c.syncError,
      joinRequestStatus: 'UNKNOWN',
      joinRequestLoading: false,
      templateLabel: {},
    },
    global: { stubs },
  })
}

async function mountOrg(c: (typeof CASES)[number]) {
  const org = {
    id: 'org-a',
    numericId: 1,
    basicInfo: { name: '組織A' },
    visibility: { visibility: 'PRIVATE', supporterEnabled: true },
    metadata: { memberCount: 3 },
    social: { supporterCount: 4 },
  } as unknown as OrgDetail
  return mountSuspended(OrgPageHeader, {
    props: {
      org,
      orgId: 'org-a',
      roleName: c.roleName,
      isAdmin: false,
      isAdminOrDeputy: false,
      followStatus: c.followStatus,
      followLoading: false,
      followPermissionSyncError: c.syncError,
      joinRequestStatus: 'UNKNOWN',
      joinRequestLoading: false,
      ancestors: [],
    },
    global: { stubs },
  })
}

describe.each([
  ['TeamPageHeader', mountTeam],
  ['OrgPageHeader', mountOrg],
] as const)('%s のフォロー・サポーター（A4-2 T5）', (_name, mountHeader) => {
  describe.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s', (closure) => {
    it.each(CASES)('AC-1/AC-4: $followStatus（同期エラー $syncError）でもフォロー系の要素を出さない', async (c) => {
      setClosure(closure)
      const wrapper = await mountHeader(c)
      for (const id of FOLLOW_TEST_IDS) {
        expect(wrapper.find(`[data-testid="${id}"]`).exists()).toBe(false)
      }
    })

    it('AC-1/AC-4: サポーター数を出さない', async () => {
      setClosure(closure)
      const wrapper = await mountHeader(CASES[4]!)
      expect(wrapper.find('[data-testid="scope-header-supporter-count"]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="scope-header-member-count"]').exists()).toBe(true)
    })
  })

  describe('開放中', () => {
    it.each(CASES)('AC-2: $followStatus（同期エラー $syncError）では従来どおり $testId を出す', async (c) => {
      setClosure('open')
      const wrapper = await mountHeader(c)
      expect(wrapper.find(`[data-testid="${c.testId}"]`).exists()).toBe(true)
    })

    it('AC-2: サポーター数を出す', async () => {
      setClosure('open')
      const wrapper = await mountHeader(CASES[4]!)
      expect(wrapper.find('[data-testid="scope-header-supporter-count"]').exists()).toBe(true)
    })
  })
})
