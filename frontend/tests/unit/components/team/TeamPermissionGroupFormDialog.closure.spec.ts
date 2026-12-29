import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import TeamPermissionGroupFormDialog from '~/components/team/TeamPermissionGroupFormDialog.vue'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import type { ExtendedScopeView } from '~/constants/extendedScopeView'
import { primeStubs } from '../organization/member-teams/stubs'

/**
 * 陣 A4-7 T13（CMP-261217-2355）: 権限グループ作成ダイアログの「メンバー向けのグループ」の注記は、開放中だけ従来の文言
 * （既定の権限の例に「ファイル」＝範囲外のファイル共有を含む）を出し、閉鎖中・未取得・取得失敗・表示版の食い違いでは
 * 範囲外の語を含まない閉鎖用の文言にする（実機 E2E A47R-09a）。チーム・組織・運営の権限グループ画面が同じダイアログを使う。
 */

const server = vi.hoisted(() => ({ view: 'OPEN' as string, flagOpen: true as boolean | null }))

// 表示版と公開フラグが食い違うと取り直す。flagOpen が null なら取得失敗（未取得のまま）。
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getAnonymousFlags: () => server.flagOpen === null
    ? Promise.reject(new Error('unreachable'))
    : Promise.resolve([{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: server.flagOpen }]),
  getPublicFlags: vi.fn(),
}))

vi.mock('~/composables/usePermissionCatalogApi', () => ({
  usePermissionCatalogApi: () => ({
    listPermissionCatalogWithView: () => Promise.resolve({
      data: [{ id: 2, name: 'MANAGE_SCHEDULES', displayName: '予定管理', scope: 'TEAM', assignableTargetRoles: ['DEPUTY_ADMIN', 'MEMBER'] }],
      view: server.view as ExtendedScopeView,
    }),
  }),
}))
vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({
    createPermissionGroup: vi.fn(),
    updatePermissionGroup: vi.fn(),
    getPermissionGroupsWithView: () => Promise.resolve({ data: { data: [] }, view: server.view }),
  }),
}))
vi.mock('~/composables/useOrganizationApi', () => ({
  useOrganizationApi: () => ({
    createPermissionGroup: vi.fn(),
    updatePermissionGroup: vi.fn(),
    getPermissionGroupsWithView: () => Promise.resolve({ data: { data: [] }, view: server.view }),
  }),
}))

const stubs = { ...primeStubs, NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' } }

let restoreLocale: () => Promise<void>
beforeAll(async () => {
  const { $i18n } = useNuxtApp()
  const initial = $i18n.locale.value
  restoreLocale = () => $i18n.setLocale(initial)
  await $i18n.setLocale('ja')
}, 60_000)
afterAll(() => restoreLocale())

beforeEach(() => {
  resetViewWriteLocks()
  server.view = 'OPEN'
  server.flagOpen = true
})

async function noticeText(scopeType: 'team' | 'organization'): Promise<string> {
  const w = await mountSuspended(TeamPermissionGroupFormDialog, {
    props: { visible: true, scopeType, teamSlug: 'scope-1', teamId: 77, group: null, canGrantAdminOnly: true },
    global: { stubs },
  })
  await flushPromises()
  await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
  return w.get('[data-testid="pf-member-group-notice"]').text()
}

const KEY = 'teamAffiliations.group_form.member_group_notice'
const SCOPES = ['team', 'organization'] as const

describe('権限グループ作成ダイアログのメンバー向けグループの注記（範囲外の語）', () => {
  it.each(SCOPES)('%s: 開放中（公開フラグが開・表示版 OPEN）は従来の注記を出す', async (scopeType) => {
    useFeatureFlagStore().closureState = 'open'
    const text = await noticeText(scopeType)
    expect(text).toBe(useNuxtApp().$i18n.t(KEY))
    expect(text).toContain('ファイル')
  })

  it.each(SCOPES.flatMap(scopeType => (['closed', 'unknown'] as const).map(state => ({ scopeType, state }))))(
    '$scopeType: 閉鎖状態 $state ではファイル共有に触れない閉鎖用の注記を出す', async ({ scopeType, state }) => {
      useFeatureFlagStore().closureState = state
      server.view = state === 'closed' ? 'CLOSED' : 'OPEN'
      server.flagOpen = state === 'closed' ? false : null
      const text = await noticeText(scopeType)
      expect(text).toBe(useNuxtApp().$i18n.t(`${KEY}_closed`))
      expect(text).not.toMatch(/ファイル/)
    })
})
