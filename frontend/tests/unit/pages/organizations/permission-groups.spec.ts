import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { computed, ref } from 'vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import { expectedPermissionLabel } from '../../helpers/permissionLabelExpectations'

/**
 * CMP-261011-0035 ALIC-2 — /organizations/{slug}/permission-groups の権限名表示。
 * 権限グループは永続シェル（useOrgShellContext）の permissionGroups から渡り、一覧は本物を描画する。
 *
 *   AC-ALIC2-02 組織ページでも権限コードではなく i18n の訳を出す（ja）。コード文字列は DOM に出さない
 *   AC-ALIC2-09 件数は不変（回帰）。組織側は対象ロールを出さず編集ボタンを出す（回帰）
 *   CMP-261211-1354 閲覧はチーム画面（canViewPermissionGroups）と同じ基準: 組織の ADMIN・DEPUTY_ADMIN は一覧を読め
 *     （編集は ADMIN 本人だけ）、SYSTEM_ADMIN 単独（組織の ADMIN 割当なし）は URL 直打ちでもダッシュボードへ戻す
 */
const CODES = ['BUDGET_VIEW', 'MANAGE_VOTES', 'PROXY_INPUT_EXECUTE']
const shell = vi.hoisted(() => ({ canGrant: true, roleName: 'ADMIN', isAdmin: true, canView: true }))
const navigateToMock = vi.hoisted(() => vi.fn())
const getPermissionGroupsMock = vi.hoisted(() => vi.fn())

// 一覧と一緒に確かめる操作可否（/me/permissions）。外枠の値と同じものを返す。
mockNuxtImport('useApi', () => () => async () => ({ data: { canGrantAdminOnlyPermissions: shell.canGrant } }))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({
    isAdmin: computed(() => shell.isAdmin),
    roleName: computed(() => shell.roleName),
    roleResolved: ref(true),
    canViewPermissionGroups: computed(() => shell.canView),
    org: ref({ numericId: 11 }), adminLens: ref(true), canGrantAdminOnlyPermissions: computed(() => shell.canGrant),
  }),
}))
mockNuxtImport('navigateTo', () => navigateToMock)
mockNuxtImport('useOrganizationApi', () => () => ({ getPermissionGroupsWithView: getPermissionGroupsMock }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'org-1' }, query: {}, path: '/organizations/org-1/permission-groups' }))

/** テスト環境の既定ロケールに依存しないよう、明示的に切り替えて再描画を待つ。 */
async function switchLocale(w: { vm: unknown }, locale: 'ja' | 'en'): Promise<void> {
  const i18n = (w.vm as { $i18n: { locale: string, setLocale?: (l: string) => Promise<void> } }).$i18n
  if (i18n.setLocale) await i18n.setLocale(locale)
  else i18n.locale = locale
  for (let i = 0; i < 10; i++) {
    await flushPromises()
    await new Promise(r => setTimeout(r, 25))
  }
}

async function mountPage() {
  getPermissionGroupsMock.mockResolvedValue({ view: null, data: { data: [{ id: 11, name: '会計の係', description: '予算を見る', permissions: CODES, createdAt: '2026-01-01T00:00:00Z' }] } })
  const w = await mountSuspended(OrgPermissionGroupsPage)
  await flushPromises()
  await switchLocale(w, 'ja')
  return w
}

describe('pages/organizations/[slug]/permission-groups.vue — 権限名の表示（ALIC-2）', () => {
  it('AC-ALIC2-02: 組織の権限を ja の訳で表示し、権限コードの文字列は DOM に出さない', async () => {
    const w = await mountPage()
    const text = w.text()
    expect(text).toContain('会計の係')
    for (const code of CODES) {
      const label = expectedPermissionLabel('ja', code)
      expect(label, `ja の teamAffiliations.permission_names に ${code} の訳が無い`).toBeTypeOf('string')
      expect(text).toContain(label)
      expect(text).not.toContain(code)
    }
  })

  it('CMP-261211-1354: 権限グループを操作できない管理者（SYSTEM_ADMIN 兼任者）には作成・編集を出さず、閲覧専用の注記を出す（チーム画面と揃える）', async () => {
    shell.canGrant = false
    try {
      const w = await mountPage()
      expect(w.text()).toContain('会計の係')
      expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
      expect(w.find('[data-testid="group-edit-11"]').exists()).toBe(false)
      expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
    }
    finally {
      shell.canGrant = true
    }
  })

  it('CMP-261211-1354: 組織の DEPUTY_ADMIN は一覧を閲覧でき（ダッシュボードへ戻さない）、作成・編集は出さず注記を出す', async () => {
    Object.assign(shell, { canGrant: false, roleName: 'DEPUTY_ADMIN', isAdmin: false, canView: true })
    navigateToMock.mockClear()
    try {
      const w = await mountPage()
      expect(w.text()).toContain('会計の係')
      expect(getPermissionGroupsMock).toHaveBeenCalledWith('org-1')
      expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
      expect(w.find('[data-testid="group-edit-11"]').exists()).toBe(false)
      expect(w.find('[data-testid="permission-groups-admin-only-notice"]').exists()).toBe(true)
      expect(navigateToMock).not.toHaveBeenCalled()
    }
    finally {
      Object.assign(shell, { canGrant: true, roleName: 'ADMIN', isAdmin: true, canView: true })
    }
  })

  it('CMP-261211-1354: SYSTEM_ADMIN 単独（組織の ADMIN 割当なし）は URL 直打ちでも一覧 API を呼ばずダッシュボードへ戻す', async () => {
    Object.assign(shell, { canGrant: false, roleName: 'SYSTEM_ADMIN', isAdmin: true, canView: false })
    navigateToMock.mockClear()
    getPermissionGroupsMock.mockClear()
    try {
      const w = await mountSuspended(OrgPermissionGroupsPage)
      await flushPromises()
      expect(getPermissionGroupsMock).not.toHaveBeenCalled()
      expect(w.find('[data-testid="permission-group-create"]').exists()).toBe(false)
      expect(w.text()).not.toContain('会計の係')
      expect(navigateToMock).toHaveBeenCalledWith('/organizations/org-1')
    }
    finally {
      Object.assign(shell, { canGrant: true, roleName: 'ADMIN', isAdmin: true, canView: true })
    }
  })

  it('AC-ALIC2-09（回帰）: 件数は不変、組織側は対象ロールを出さず編集ボタンを出す', async () => {
    const w = await mountPage()
    expect(w.find('[data-testid="group-count-11"]').text()).toContain('3')
    expect(w.find('[data-testid="group-target-role-11"]').exists()).toBe(false)
    expect(w.find('[data-testid="group-edit-11"]').exists()).toBe(true)
  })
})
