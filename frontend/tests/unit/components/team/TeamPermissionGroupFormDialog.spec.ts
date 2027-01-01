import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import TeamPermissionGroupFormDialog from '~/components/team/TeamPermissionGroupFormDialog.vue'
import { primeStubs } from '../organization/member-teams/stubs'
import { expectedPermissionLabel } from '../../helpers/permissionLabelExpectations'

/**
 * F01.2.1 8-D — チームの権限グループ 作成・編集ダイアログ（§3.2・AC-P03/P04/P10）。
 *
 *   PF-01 開くと権限カタログ（チーム ADMIN+ 用 API）を取得してチェックリストで出す。ADMIN 専用の権限（加盟操作）に印
 *   PF-02 名前・対象ロール・権限を選んで作成すると、POST に {name,targetRole,permissionIds} を渡し saved を発火
 *   PF-03 名前が空・権限が未選択なら保存できない
 *   PF-04 編集では既存の名前・対象ロール・権限（名前→ID に写像）で初期化し、PATCH で更新する
 *   PF-05 保存失敗はダイアログ内にエラーを残し閉じない / 二重送信しない
 *   PF-06 カタログ取得失敗はエラー表示し、保存できない
 *   PF-07 作成→割当の導線: 保存後に「メンバー一覧で割り当てる」案内が出る
 *   PF-08 CMP-261211-1354: 権限グループを操作できない操作者（副管理者・SYSTEM_ADMIN 兼任者）には、権限名に依らず全項目を選ばせず保存させない（理由を出す）
 *   PF-09 CMP-261211-1354: 既存グループも、操作できない操作者には編集全体を不可にする（BE は作成・更新・複製・削除をスコープの ADMIN 本人だけに許す）
 *   PF-10 カタログの assignableTargetRoles に選択中の対象ロールが無い権限（課金権限は DEPUTY_ADMIN のみ）は選べず理由が出る。対象ロールを切り替えると該当の選択は外れる
 *   PF-12 不適合な既存権限（MEMBER 向けグループの課金権限）は「解除のみ可」: チェック済みでも外せ、外すと保存でき、外した後は再チェックできない
 *   PF-13 「シフトの管理」を対象ロールがメンバーのグループで選ぶと、副管理者のグループでのみ有効という注記が出る（保存は止めない。副管理者なら出ない）
 *   PF-11 既存グループが対象ロールと権限の組合せ制約に反している（誰にも割り当てられない）ときは保存させず理由を出す
 */

const orgCreate = vi.fn()
const orgUpdate = vi.fn()
vi.mock('~/composables/useOrganizationApi', () => ({ useOrganizationApi: () => ({ getPermissionGroupsWithView: () => Promise.resolve({ data: { data: editing.group ? [editing.group] : [] }, view: 'OPEN' }), createPermissionGroup: orgCreate, updatePermissionGroup: orgUpdate }) }))

const listPermissionCatalog = vi.fn()
const editing = vi.hoisted(() => ({ group: null as unknown }))
const createPermissionGroup = vi.fn()
const updatePermissionGroup = vi.fn()

vi.mock('~/composables/usePermissionCatalogApi', () => ({
  usePermissionCatalogApi: () => ({
    listPermissionCatalogWithView: (...args: unknown[]) => Promise.resolve(listPermissionCatalog(...args)).then(data => ({ data, view: 'OPEN' })),
  }),
}))
vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({
    createPermissionGroup,
    updatePermissionGroup,
    // 更新は送る直前に一覧を取り直して照合する。編集中のグループは変わっていないものとする。
    getPermissionGroupsWithView: () => Promise.resolve({ data: { data: editing.group ? [editing.group] : [] }, view: 'OPEN' }),
  }),
}))

const BOTH = ['DEPUTY_ADMIN', 'MEMBER']
const catalog = [
  { id: 1, name: 'MANAGE_ORG_AFFILIATION', displayName: '組織への加盟操作', scope: 'TEAM', assignableTargetRoles: BOTH },
  { id: 2, name: 'MANAGE_SCHEDULES', displayName: '予定管理', scope: 'TEAM', assignableTargetRoles: BOTH },
  { id: 3, name: 'MANAGE_TEAM_BILLING', displayName: 'チーム課金管理', scope: 'TEAM', assignableTargetRoles: ['DEPUTY_ADMIN'] },
  { id: 4, name: 'MANAGE_SHIFTS', displayName: 'シフトの管理', scope: 'TEAM', assignableTargetRoles: BOTH },
]

const stubs = { ...primeStubs, NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' } }

async function mountDialog(props: Record<string, unknown> = {}) {
  editing.group = props.group ?? null
  const w = await mountSuspended(TeamPermissionGroupFormDialog, {
    props: { visible: true, teamSlug: 'team-1', teamId: 77, group: null, canGrantAdminOnly: true, ...props },
    global: { stubs },
  })
  await flushPromises()
  return w
}

// 範囲外の権限（MANAGE_SHIFTS 等）は開放が確認できたときだけ新しく選べる（陣 A4-7 T8a）。本 spec は開放を前提にする。
beforeEach(() => {
  useFeatureFlagStore().closureState = 'open'
})

// 保存中のロックはモジュールで持つので、前の試行の分を持ち越さない。
beforeEach(() => resetViewWriteLocks())

describe('TeamPermissionGroupFormDialog', () => {
  beforeEach(() => {
    listPermissionCatalog.mockReset()
    createPermissionGroup.mockReset()
    updatePermissionGroup.mockReset()
    listPermissionCatalog.mockResolvedValue(catalog)
  })

  it('PF-01: カタログを取得して出す。権限ごとの「ADMIN 専用」の印は出さない（CMP-261211-1354: 操作自体が権限名を問わず ADMIN 専用）', async () => {
    const w = await mountDialog()
    expect(listPermissionCatalog).toHaveBeenCalledWith('TEAM', 77)
    expect(w.find('[data-testid="pf-perm-1"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-perm-2"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-admin-only-1"]').exists()).toBe(false)
    expect(w.find('[data-testid="pf-admin-only-2"]').exists()).toBe(false)
  })

  it('PF-02: 作成すると POST に name/targetRole/permissionIds を渡し saved を発火', async () => {
    createPermissionGroup.mockResolvedValue({})
    const w = await mountDialog()
    await w.find('[data-testid="pf-name"]').setValue('加盟担当')
    await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
    await w.find('[data-testid="pf-perm-1"]').setValue(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(createPermissionGroup).toHaveBeenCalledWith('team-1', {
      name: '加盟担当',
      targetRole: 'MEMBER',
      permissionIds: [1],
    }, 'OPEN')
    expect(w.emitted('saved')).toHaveLength(1)
  })

  it('PF-03: 名前が空・権限未選択なら保存できない', async () => {
    const w = await mountDialog()
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await w.find('[data-testid="pf-name"]').setValue('x')
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(createPermissionGroup).not.toHaveBeenCalled()
  })

  it('PF-04: 編集は既存値で初期化し、PATCH で更新する', async () => {
    updatePermissionGroup.mockResolvedValue({})
    const group = { id: 9, name: '予定担当', targetRole: 'DEPUTY_ADMIN', permissions: ['MANAGE_SCHEDULES'] }
    const w = await mountDialog({ group })
    expect((w.find('[data-testid="pf-name"]').element as HTMLInputElement).value).toBe('予定担当')
    expect((w.find('[data-testid="pf-perm-2"]').element as HTMLInputElement).checked).toBe(true)
    expect((w.find('[data-testid="pf-perm-1"]').element as HTMLInputElement).checked).toBe(false)
    await w.find('[data-testid="pf-perm-1"]').setValue(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(updatePermissionGroup).toHaveBeenCalledWith('team-1', 9, {
      name: '予定担当',
      targetRole: 'DEPUTY_ADMIN',
      permissionIds: [1, 2],
    }, 'OPEN')
    expect(createPermissionGroup).not.toHaveBeenCalled()
  })

  it('PF-05: 保存失敗はエラーを残し、二重送信しない', async () => {
    // 確定した拒否（HTTP ステータスの無い例外は、結果が分からない扱い）。
    createPermissionGroup.mockRejectedValue(Object.assign(new Error('403'), { statusCode: 403 }))
    const w = await mountDialog()
    await w.find('[data-testid="pf-name"]').setValue('a')
    await w.find('[data-testid="pf-perm-2"]').setValue(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="pf-error"]').exists()).toBe(true)
    expect(w.emitted('saved')).toBeUndefined()

    let resolve!: () => void
    createPermissionGroup.mockReset()
    createPermissionGroup.mockReturnValue(new Promise<void>((r) => { resolve = r }))
    const submit = w.find('[data-testid="pf-submit"]')
    await submit.trigger('click')
    await submit.trigger('click')
    expect(createPermissionGroup).toHaveBeenCalledTimes(1)
    resolve()
    await flushPromises()
  })

  it('PF-06: カタログ取得失敗はエラー表示し、保存できない', async () => {
    listPermissionCatalog.mockRejectedValue(new Error('boom'))
    const w = await mountDialog()
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
  })

  it('PF-08（CMP-261211-1354）: 操作できない操作者（副管理者・SYSTEM_ADMIN 兼任者）には、権限名に依らず全項目を選ばせず、保存させず、理由を出す', async () => {
    const w = await mountDialog({ canGrantAdminOnly: false })
    for (const id of [1, 2, 4]) {
      expect((w.find(`[data-testid="pf-perm-${id}"]`).element as HTMLInputElement).disabled, `perm ${id}`).toBe(true)
    }
    expect(w.find('[data-testid="pf-admin-only-locked"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    expect(createPermissionGroup).not.toHaveBeenCalled()
  })

  it('PF-09（CMP-261211-1354）: 既存グループは、委譲権限を含まなくても、操作できない操作者には編集させない', async () => {
    const group = { id: 9, name: '予定担当', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'] }
    const w = await mountDialog({ group, canGrantAdminOnly: false })
    expect(w.find('[data-testid="pf-admin-only-locked"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
    expect((w.find('[data-testid="pf-name"]').element as HTMLInputElement).disabled).toBe(true)
    expect(updatePermissionGroup).not.toHaveBeenCalled()
  })

  it('PF-10: 対象ロールに付与できない権限（課金権限は DEPUTY_ADMIN のみ）は選べず、ロール切替で選択が外れる', async () => {
    createPermissionGroup.mockResolvedValue({})
    const w = await mountDialog()
    // 既定の対象ロールは MEMBER: 課金権限は選べない
    expect((w.find('[data-testid="pf-perm-3"]').element as HTMLInputElement).disabled).toBe(true)
    expect(w.find('[data-testid="pf-role-reason-3"]').exists()).toBe(true)
    expect((w.find('[data-testid="pf-perm-2"]').element as HTMLInputElement).disabled).toBe(false)
    // DEPUTY_ADMIN にすると選べる
    await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
    expect((w.find('[data-testid="pf-perm-3"]').element as HTMLInputElement).disabled).toBe(false)
    await w.find('[data-testid="pf-perm-3"]').setValue(true)
    expect((w.find('[data-testid="pf-perm-3"]').element as HTMLInputElement).checked).toBe(true)
    // MEMBER に戻すと、付与できなくなった選択は外れる
    await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
    expect((w.find('[data-testid="pf-perm-3"]').element as HTMLInputElement).checked).toBe(false)
  })

  it('PF-11: 既に組合せ制約に反しているグループは保存させず、理由を出す', async () => {
    const group = { id: 9, name: '課金', targetRole: 'MEMBER', permissions: ['MANAGE_TEAM_BILLING'] }
    const w = await mountDialog({ group })
    expect(w.find('[data-testid="pf-role-conflict"]').exists()).toBe(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(updatePermissionGroup).not.toHaveBeenCalled()
  })

  it('PF-12: 不適合な既存権限は外せて、外すと保存でき、外した後は再チェックできない', async () => {
    updatePermissionGroup.mockResolvedValue({})
    const group = { id: 9, name: '予定+課金', targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING'] }
    const w = await mountDialog({ group })
    const box = (id: number) => w.find(`[data-testid="pf-perm-${id}"]`)
    // 不整合（課金×MEMBER）。チェック済みの課金権限は無効ではなく外せる。保存はできない
    expect(w.find('[data-testid="pf-role-conflict"]').exists()).toBe(true)
    expect((box(3).element as HTMLInputElement).checked).toBe(true)
    expect((box(3).element as HTMLInputElement).disabled).toBe(false)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(updatePermissionGroup).not.toHaveBeenCalled()
    // 外すと整合して保存できる
    await box(3).setValue(false)
    expect(w.find('[data-testid="pf-role-conflict"]').exists()).toBe(false)
    expect((box(3).element as HTMLInputElement).disabled).toBe(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(updatePermissionGroup).toHaveBeenCalledWith('team-1', 9, {
      name: '予定+課金',
      targetRole: 'MEMBER',
      permissionIds: [2],
    }, 'OPEN')
  })

  it('PF-15（A4-7 T3a）: 閉鎖中に保持される範囲外の権限（retainedByExtendedScope）はチェックを外せず、理由が出て、保存に含めて送る', async () => {
    updatePermissionGroup.mockResolvedValue({})
    const group = {
      id: 9, name: '予定+シフト', targetRole: 'DEPUTY_ADMIN',
      permissions: ['MANAGE_SCHEDULES', 'MANAGE_SHIFTS'], retainedByExtendedScope: ['MANAGE_SHIFTS'],
    }
    const w = await mountDialog({ group })
    const box = (id: number) => w.find(`[data-testid="pf-perm-${id}"]`)
    expect((box(4).element as HTMLInputElement).checked).toBe(true)
    expect((box(4).element as HTMLInputElement).disabled).toBe(true)
    expect((box(2).element as HTMLInputElement).disabled).toBe(false)
    expect(w.find('[data-testid="pf-retained-reason-4"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-retained-notice"]').exists()).toBe(true)
    await w.find('[data-testid="pf-name"]').setValue('予定+シフト改')
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(updatePermissionGroup).toHaveBeenCalledWith('team-1', 9, {
      name: '予定+シフト改',
      targetRole: 'DEPUTY_ADMIN',
      permissionIds: [2, 4],
    }, 'OPEN')
  })

  it('PF-17（A4-7 T3a）: 保持される範囲外の権限があるグループは対象ロールを変えられず理由が出る。保持対象は自動で外れない', async () => {
    updatePermissionGroup.mockResolvedValue({})
    const group = {
      id: 9, name: '課金', targetRole: 'DEPUTY_ADMIN',
      permissions: ['MANAGE_SCHEDULES', 'MANAGE_TEAM_BILLING'], retainedByExtendedScope: ['MANAGE_TEAM_BILLING'],
    }
    const w = await mountDialog({ group })
    const role = w.find('[data-testid="pf-target-role"]')
    expect((role.element as HTMLSelectElement).disabled).toBe(true)
    expect(w.find('[data-testid="pf-retained-role-reason"]').exists()).toBe(true)
    // 無効化を迂回して値が変わっても、保持対象（課金 id=3）の選択と理由は残る
    await role.setValue('MEMBER')
    await flushPromises()
    expect((w.find('[data-testid="pf-perm-3"]').element as HTMLInputElement).checked).toBe(true)
    expect(w.find('[data-testid="pf-retained-reason-3"]').exists()).toBe(true)
  })

  it('PF-18（A4-7 T3a）: 保持対象が無ければ対象ロールは従来どおり変えられる', async () => {
    const group = { id: 9, name: '予定', targetRole: 'DEPUTY_ADMIN', permissions: ['MANAGE_SCHEDULES'], retainedByExtendedScope: [] }
    const w = await mountDialog({ group })
    expect((w.find('[data-testid="pf-target-role"]').element as HTMLSelectElement).disabled).toBe(false)
    expect(w.find('[data-testid="pf-retained-role-reason"]').exists()).toBe(false)
  })

  it('PF-16（A4-7 T3a）: retainedByExtendedScope が空（開放中）なら範囲外の権限も従来どおり外せる', async () => {
    updatePermissionGroup.mockResolvedValue({})
    const group = {
      id: 9, name: '予定+シフト', targetRole: 'DEPUTY_ADMIN',
      permissions: ['MANAGE_SCHEDULES', 'MANAGE_SHIFTS'], retainedByExtendedScope: [],
    }
    const w = await mountDialog({ group })
    const box = (id: number) => w.find(`[data-testid="pf-perm-${id}"]`)
    expect((box(4).element as HTMLInputElement).disabled).toBe(false)
    expect(w.find('[data-testid="pf-retained-notice"]').exists()).toBe(false)
    await box(4).setValue(false)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(updatePermissionGroup).toHaveBeenCalledWith('team-1', 9, {
      name: '予定+シフト',
      targetRole: 'DEPUTY_ADMIN',
      permissionIds: [2],
    }, 'OPEN')
  })

  it('PF-07: 保存後に「メンバー一覧で割り当てる」案内が出る', async () => {
    createPermissionGroup.mockResolvedValue({})
    const w = await mountDialog()
    await w.find('[data-testid="pf-name"]').setValue('加盟担当')
    await w.find('[data-testid="pf-perm-1"]').setValue(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="pf-go-members"]').attributes('href')).toBe('/teams/team-1/members')
  })

  it('PF-13: 「シフトの管理」は対象ロールがメンバーのときだけ「副管理者のグループでのみ有効」の注記が出る', async () => {
    const w = await mountDialog()
    expect(w.find('[data-testid="pf-shift-role-notice"]').exists()).toBe(false)
    await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
    await w.find('[data-testid="pf-perm-4"]').setValue(true)
    expect(w.find('[data-testid="pf-shift-role-notice"]').exists()).toBe(true)
    await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
    expect(w.find('[data-testid="pf-shift-role-notice"]').exists()).toBe(false)
    await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
    await w.find('[data-testid="pf-perm-4"]').setValue(false)
    expect(w.find('[data-testid="pf-shift-role-notice"]').exists()).toBe(false)
  })

  it('PF-14（CMP-261205-2113）: 「カルテの管理」は対象ロールがメンバーのときだけ「副管理者のグループでのみ有効」の注記が出る', async () => {
    listPermissionCatalog.mockResolvedValue([
      ...catalog,
      { id: 5, name: 'MANAGE_CHARTS', displayName: 'カルテの管理', scope: 'TEAM', assignableTargetRoles: BOTH },
    ])
    const w = await mountDialog()
    expect(w.find('[data-testid="pf-chart-role-notice"]').exists()).toBe(false)
    await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
    await w.find('[data-testid="pf-perm-5"]').setValue(true)
    expect(w.find('[data-testid="pf-chart-role-notice"]').exists()).toBe(true)
    expect(w.find('[data-testid="pf-shift-role-notice"]').exists()).toBe(false)
    await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
    expect(w.find('[data-testid="pf-chart-role-notice"]').exists()).toBe(false)
  })

  describe('担当スタッフの権限（CMP-261216-1048 AC1-5）', () => {
    const staffCatalog = [
      ...catalog,
      { id: 6, name: 'SERVE_AS_STAFF', displayName: '担当スタッフになれる', scope: 'TEAM', assignableTargetRoles: BOTH },
    ]
    beforeEach(() => {
      listPermissionCatalog.mockResolvedValue(staffCatalog)
    })

    it('PF-15: 対象ロールがメンバーのグループでは、既定の権限がグループの権限に切り替わる注記が出る（副管理者では出ない。保存は止めない）', async () => {
      createPermissionGroup.mockResolvedValue({})
      const w = await mountDialog()
      await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
      expect(w.find('[data-testid="pf-member-group-notice"]').exists()).toBe(true)
      await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
      expect(w.find('[data-testid="pf-member-group-notice"]').exists()).toBe(false)
      await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
      await w.find('[data-testid="pf-name"]').setValue('担当スタッフ')
      await w.find('[data-testid="pf-perm-6"]').setValue(true)
      await w.find('[data-testid="pf-submit"]').trigger('click')
      await flushPromises()
      expect(createPermissionGroup).toHaveBeenCalledWith('team-1', { name: '担当スタッフ', targetRole: 'MEMBER', permissionIds: [6] }, 'OPEN')
    })

    it('PF-16: 担当スタッフの権限を副管理者向けに含めると「副管理者は権限が無くても担当になれる」注記が出る（メンバー向けでは出ない）', async () => {
      const w = await mountDialog()
      await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
      expect(w.find('[data-testid="pf-staff-deputy-notice"]').exists()).toBe(false)
      await w.find('[data-testid="pf-perm-6"]').setValue(true)
      expect(w.find('[data-testid="pf-staff-deputy-notice"]').exists()).toBe(true)
      expect((w.find('[data-testid="pf-perm-6"]').element as HTMLInputElement).disabled).toBe(false)
      await w.find('[data-testid="pf-target-role"]').setValue('MEMBER')
      expect(w.find('[data-testid="pf-staff-deputy-notice"]').exists()).toBe(false)
      expect(w.find('[data-testid="pf-staff-org-notice"]').exists()).toBe(false)
    })

    it('PF-17: 組織の権限グループに担当スタッフの権限を含めると「チームの権限グループでのみ有効」の注記が出る（チームでは出ない）', async () => {
      const w = await mountDialog({ scopeType: 'organization', teamSlug: 'org-1' })
      expect(w.find('[data-testid="pf-staff-org-notice"]').exists()).toBe(false)
      await w.find('[data-testid="pf-perm-6"]').setValue(true)
      expect(w.find('[data-testid="pf-staff-org-notice"]').exists()).toBe(true)
      const team = await mountDialog()
      await team.find('[data-testid="pf-perm-6"]').setValue(true)
      expect(team.find('[data-testid="pf-staff-org-notice"]').exists()).toBe(false)
    })
  })
})

/** ロケールの読み込みとDOM反映を確認する。 */
async function switchLocale(w: Awaited<ReturnType<typeof mountDialog>>, locale: 'ja' | 'en'): Promise<void> {
  const i18n = (w.vm as unknown as { $i18n: { locale: string, setLocale?: (l: string) => Promise<void> } }).$i18n
  if (i18n.setLocale) await i18n.setLocale(locale)
  else i18n.locale = locale
  await vi.waitFor(() => {
    expect(i18n.locale).toBe(locale)
    expect(w.text()).toContain(expectedPermissionLabel(locale, 'MANAGE_SCHEDULES'))
  })
}

/**
 * CMP-261011-0035 ALIC-2 — AC-ALIC2-04: ダイアログの権限名もカタログの displayName（DB 日本語固定）ではなく、
 * 一覧と同じ i18n の訳で出す。displayName='X' を渡しても表示は訳になる。
 */
describe('TeamPermissionGroupFormDialog — 権限名の表示（ALIC-2）', () => {
  // 初回のlocale動的読込はテスト本体の表示検証とは別に準備する。
  beforeAll(async () => {
    listPermissionCatalog.mockResolvedValue(catalog)
    const w = await mountDialog()
    await switchLocale(w, 'ja')
    w.unmount()
  })
  beforeEach(() => {
    listPermissionCatalog.mockReset()
    listPermissionCatalog.mockResolvedValue([
      { id: 2, name: 'MANAGE_SCHEDULES', displayName: 'X', scope: 'TEAM', assignableTargetRoles: BOTH },
      { id: 9, name: 'jobs.manage', displayName: 'X', scope: 'TEAM', assignableTargetRoles: BOTH },
    ])
  })

  it('AC-ALIC2-04: カタログの displayName を使わず、一覧と同じ i18n の訳を出す', async () => {
    const w = await mountDialog()
    await switchLocale(w, 'ja')
    const spans = w.findAll('span').map(s => s.text().trim())
    expect(spans).not.toContain('X')
    for (const code of ['MANAGE_SCHEDULES', 'jobs.manage']) {
      const label = expectedPermissionLabel('ja', code)
      expect(label, `ja の teamAffiliations.permission_names に ${code} の訳が無い`).toBeTypeOf('string')
      expect(spans).toContain(label)
    }
  })

  it('AC-ALIC2-04b: 生の権限コードを表示テキストに出さない', async () => {
    const w = await mountDialog()
    await switchLocale(w, 'ja')
    const text = w.find('fieldset').text()
    for (const code of ['MANAGE_SCHEDULES', 'jobs.manage']) {
      expect(text).toContain(expectedPermissionLabel('ja', code) as string)
      expect(text, `権限コード ${code} が利用者に見えている`).not.toContain(code)
    }
  })

})


describe('組織の権限グループ', () => {
  it('組織カタログから選び、既存DTOで作成する', async () => {
    listPermissionCatalog.mockResolvedValue(catalog)
    orgCreate.mockReset().mockResolvedValue({})
    const w = await mountDialog({ scopeType: 'organization', teamSlug: 'org-1' })
    expect(listPermissionCatalog).toHaveBeenCalledWith('ORGANIZATION', 77)
    await w.find('[data-testid="pf-name"]').setValue('担当')
    await w.find('[data-testid="pf-target-role"]').setValue('DEPUTY_ADMIN')
    await w.find('[data-testid="pf-perm-1"]').setValue(true)
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(orgCreate).toHaveBeenCalledWith('org-1', { name: '担当', targetRole: 'DEPUTY_ADMIN', permissionIds: [1] }, 'OPEN')
  })
  it('組織の既存グループをPATCHする', async () => {
    listPermissionCatalog.mockResolvedValue(catalog)
    orgUpdate.mockReset().mockResolvedValue({})
    const w = await mountDialog({ scopeType: 'organization', teamSlug: 'org-1', group: { id: 5, name: '担当', targetRole: 'DEPUTY_ADMIN', permissions: ['MANAGE_ORG_AFFILIATION'] } })
    await w.find('[data-testid="pf-submit"]').trigger('click')
    await flushPromises()
    expect(orgUpdate).toHaveBeenCalledWith('org-1', 5, { name: '担当', targetRole: 'DEPUTY_ADMIN', permissionIds: [1] }, 'OPEN')
  })
  it('操作できない場合はどの項目も選べず保存できない', async () => {
    listPermissionCatalog.mockResolvedValue(catalog)
    const w = await mountDialog({ scopeType: 'organization', canGrantAdminOnly: false })
    expect((w.find('[data-testid="pf-perm-1"]').element as HTMLInputElement).disabled).toBe(true)
    expect((w.find('[data-testid="pf-perm-2"]').element as HTMLInputElement).disabled).toBe(true)
    expect(w.find('[data-testid="pf-submit"]').exists()).toBe(false)
  })
})


describe('カタログのscope変更', () => {
  it('数値IDが未確定から確定すると自動取得する', async () => {
    listPermissionCatalog.mockReset().mockResolvedValue(catalog)
    const w = await mountDialog({ scopeType: 'organization', teamId: null })
    expect(w.find('[data-testid="pf-load-error"]').exists()).toBe(true)
    await w.setProps({ teamId: 77 }); await flushPromises()
    expect(listPermissionCatalog).toHaveBeenCalledWith('ORGANIZATION', 77)
    expect(w.find('[data-testid="pf-perm-1"]').exists()).toBe(true)
  })
  it('旧scope応答が遅れても新scopeのカタログを上書きしない', async () => {
    let resolveOld!: (value: typeof catalog) => void
    const old = new Promise<typeof catalog>(resolve => { resolveOld = resolve })
    listPermissionCatalog.mockReset().mockReturnValueOnce(old).mockResolvedValueOnce([catalog[1]])
    const w = await mountDialog({ scopeType: 'organization', teamSlug: 'old', teamId: 1 })
    await w.setProps({ teamId: 2 }); await flushPromises()
    resolveOld(catalog); await flushPromises()
    expect(w.find('[data-testid="pf-perm-1"]').exists()).toBe(false)
    expect(w.find('[data-testid="pf-perm-2"]').exists()).toBe(true)
  })
})
