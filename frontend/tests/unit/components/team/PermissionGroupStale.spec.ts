/**
 * 陣 A4-7 T8a（CMP-261217-2355）:
 * - 失効した要求（スコープ離脱に限らず、閉じて開き直す前の要求）の失敗は、親の画面を「見つかりません」にしない。
 * - 判定できない（unknown）照合は「変わった」と扱わない。確定するまで入力を残し、確定した分類に応じて扱う。
 */
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import TeamPermissionGroupFormDialog from '~/components/team/TeamPermissionGroupFormDialog.vue'
import { primeStubs } from '../organization/member-teams/stubs'
import { apiError, type FakeRequest } from '../../helpers/extendedScopeApi'
import { createPermissionGroupServer } from '../../helpers/permissionGroupServer'
import { resetViewWriteLocks } from '~/composables/useViewWriteOperations'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))

async function settle() {
  for (let i = 0; i < 6; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
const i18n = (key: string) => useNuxtApp().$i18n.t(`teamAffiliations.${key}`)

const serve = (url: string, o?: FakeRequest) => server.api(url, o)
/** 次の該当する GET を保留し、解放したら `status` で失敗させる。 */
function failLater(match: RegExp, status: number): () => void {
  let release = () => {}
  const hold = new Promise<void>((resolve) => { release = resolve })
  let used = false
  boundary.api.mockImplementation(async (url: string, o?: FakeRequest) => {
    if (used || !match.test(url)) return serve(url, o)
    used = true
    await hold
    throw apiError(status, 'COMMON_999')
  })
  return release
}

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation(serve)
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  useFeatureFlagStore().closureState = 'unknown'
  useScopeNotFound().clear()
})

const storedGroup = (index: number) => ({ ...server.stored[index]!, permissions: [...server.stored[index]!.permissions] })

async function mountForm() {
  const w = await mountSuspended(TeamPermissionGroupFormDialog, {
    props: { visible: true, teamSlug: 'team-1', teamId: 7, group: storedGroup(2), canGrantAdminOnly: true, generation: 0 },
    global: { stubs: primeStubs },
  })
  await settle()
  return w
}
async function mountMember() {
  const w = await mountSuspended(TeamMemberPermissionGroupsDialog, {
    props: {
      visible: true, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true,
      member: { userId: 42, displayName: '山田', roleName: 'MEMBER', permissionGroups: [] },
    },
    global: { stubs: primeStubs },
  })
  await settle()
  return w
}

describe('失効した要求の失敗は、親の画面を切り替えない', () => {
  const requests = [
    ['フォームの権限カタログ', /\/api\/v1\/permissions/, mountForm],
    ['割当ダイアログのグループ一覧', /\/permission-groups$/, mountMember],
    ['割当ダイアログの対象の行', /\/members(\?|$)/, mountMember],
  ] as const
  const rows = requests.flatMap(([name, match, mount]) => [403, 404].map(status => [name, status, match, mount] as const))

  beforeEach(() => {
    server.assignments = { 42: [] }
    // ロールの合わないグループがあると、割当ダイアログは対象の行も取り直す。
    server.stored[0]!.targetRole = 'DEPUTY_ADMIN'
  })

  it.each(rows)('%s: 開き直す前の要求の失敗（HTTP %i）', async (_, status, match, mount) => {
    const release = failLater(match, status)
    const w = await mount()
    await w.setProps({ visible: false })
    await w.setProps({ visible: true })
    await settle()
    release()
    await settle()
    expect(useScopeNotFound().notFound.value).toBe(false)
  })

  it.each(rows)('対照 %s: 今の要求の失敗（HTTP %i）は知らせる', async (_, status, match, mount) => {
    const release = failLater(match, status)
    await mount()
    release()
    await settle()
    expect(useScopeNotFound().notFound.value).toBe(true)
  })
})

describe('割当の照合: 並行取得の片方が失敗して終わったら、残りは副作用を起こさない', () => {
  it.each([
    ['対象の行が先に失敗し、グループ一覧が後から 403', /\/members(\?|$)/, /\/permission-groups$/, 403],
    ['対象の行が先に失敗し、グループ一覧が後から 404', /\/members(\?|$)/, /\/permission-groups$/, 404],
    ['グループ一覧が先に失敗し、対象の行が後から 403', /\/permission-groups$/, /\/members(\?|$)/, 403],
  ] as const)('%s', async (_, first, later, status) => {
    server.assignments = { 42: [] }
    const w = await mountMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    let release = () => {}
    const hold = new Promise<void>((resolve) => { release = resolve })
    boundary.api.mockImplementation(async (url: string, o?: FakeRequest) => {
      if (first.test(url)) throw apiError(500, 'COMMON_999')
      if (!later.test(url)) return serve(url, o)
      await hold
      throw apiError(status, 'COMMON_999')
    })
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    release()
    await settle()
    expect(useScopeNotFound().notFound.value).toBe(false)
    expect(server.writes).toHaveLength(0)
  })
})

describe('作成・編集: 判定できない照合は、入力を残して確定を待つ', () => {
  type Form = Awaited<ReturnType<typeof mountForm>>
  const nameInput = (w: Form) => w.find('[data-testid="pf-name"]').element as HTMLInputElement
  const submit = (w: Form) => w.find('[data-testid="pf-submit"]')
  /** 親が一覧を取り直した（対象の行を渡し直し、世代を進める）。 */
  async function reload(w: Form, permissions: string[] | undefined, generation: number) {
    await w.setProps({ group: { ...storedGroup(2), permissions }, generation })
    await settle()
  }
  async function unverified() {
    const w = await mountForm()
    await w.find('[data-testid="pf-name"]').setValue('予定の管理')
    server.omitPermissions = true
    await submit(w).trigger('click')
    await settle()
    server.omitPermissions = false
    expect(w.find('[data-testid="pf-changed"]').text()).toContain(i18n('group_form.unverified_reload'))
    expect(server.writes).toHaveLength(0)
    return w
  }

  it('一致を確認できたら、入力のまま保存できる', async () => {
    const w = await unverified()
    await reload(w, ['MANAGE_SCHEDULES'], 1)
    expect(nameInput(w).value).toBe('予定の管理')
    expect(w.find('[data-testid="pf-changed"]').exists()).toBe(false)
    await submit(w).trigger('click')
    await settle()
    expect(server.writes.map(write => (write.body as { name: string }).name)).toEqual(['予定の管理'])
  })

  it('取り直しても分からなければ入力を持ち続け、分かってから引き継ぐ', async () => {
    const w = await unverified()
    await reload(w, undefined, 1)
    await reload(w, ['MANAGE_SCHEDULES'], 2)
    expect(nameInput(w).value).toBe('予定の管理')
  })

  it('変わったと確定したら、今の内容で初期化する', async () => {
    const w = await unverified()
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await reload(w, ['MANAGE_POSTS'], 1)
    expect(nameInput(w).value).toBe('予定')
    expect(w.find('[data-testid="pf-changed"]').exists()).toBe(false)
  })
})

describe('割当: 判定できない照合は、選択を残して確定を待つ', () => {
  async function unverified() {
    server.assignments = { 42: [] }
    const w = await mountMember()
    await w.find('[data-testid="pg-check-3"]').setValue(true)
    server.omitPermissions = true
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    server.omitPermissions = false
    expect(w.find('[data-testid="pg-assigned-changed"]').text()).toBe(i18n('member_menu.current_unknown'))
    expect(server.writes).toHaveLength(0)
    return w
  }
  type Member = Awaited<ReturnType<typeof unverified>>
  async function reload(w: Member) {
    await w.find('[data-testid="pg-reload"]').trigger('click')
    await settle()
  }

  it('一致を確認できたら、選択のまま保存できる', async () => {
    const w = await unverified()
    await reload(w)
    // 内容は出るが、再確認（差分）は求めない。
    expect(w.find('[data-testid="pg-content-added-3"]').exists()).toBe(false)
    expect(w.find('[data-testid="pg-content-removed-3"]').exists()).toBe(false)
    await w.find('[data-testid="pg-assign-submit"]').trigger('click')
    await settle()
    expect(server.writes.map(write => write.body)).toEqual([{ groupIds: [3] }])
  })

  it('取り直しても権限が読めなければ、変わったとは扱わず選択を残す', async () => {
    const w = await unverified()
    server.omitPermissions = true
    await reload(w)
    // 読めないことは示すが、変わった分の差分は出さない。
    expect(w.find('[data-testid="pg-content-unknown-3"]').exists()).toBe(true)
    expect(w.find('[data-testid="pg-content-added-3"]').exists()).toBe(false)
    expect(w.find('[data-testid="pg-content-removed-3"]').exists()).toBe(false)
    expect((w.find('[data-testid="pg-check-3"]').element as HTMLInputElement).checked).toBe(true)
  })

  it('変わったと確定したら、再確認を求める', async () => {
    const w = await unverified()
    server.stored[2]!.permissions = ['MANAGE_POSTS']
    await reload(w)
    expect(w.find('[data-testid="pg-content-added-3"]').exists()).toBe(true)
  })
})
