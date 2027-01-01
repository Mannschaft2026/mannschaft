/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 送り直すと重複ができる書き込み（作成・複製）の結果が分からないときは、拒否の確定と
 * 同じ文言・同じ再送導線にしない。再送は利用者が明示的に選んだときだけ。
 */
import { computed, defineComponent, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPermissionGroupsPage from '~/pages/teams/[slug]/permission-groups.vue'
import OrgPermissionGroupsPage from '~/pages/organizations/[slug]/permission-groups.vue'
import AdminPermissionGroupsPage from '~/pages/admin/permission-groups.vue'
import TeamMemberPermissionGroupsDialog from '~/components/team/TeamMemberPermissionGroupsDialog.vue'
import { useTeamMembers } from '~/composables/team/useTeamMembers'
import { useAdminPermissionGroupApi } from '~/composables/useAdminPermissionGroupApi'
import { useOrganizationApi } from '~/composables/useOrganizationApi'
import { recordUnknownCreation, unknownCreationSession, unknownCreationsOf } from '~/composables/unknownCreations'
import { nextLoadTick, resetViewWriteLocks } from '~/composables/useViewWriteOperations'
import { primeStubs } from '../components/organization/member-teams/stubs'
import type { FakeRequest } from '../helpers/extendedScopeApi'
import { createPermissionGroupServer } from '../helpers/permissionGroupServer'

const server = createPermissionGroupServer()
const boundary = vi.hoisted(() => ({ api: vi.fn(), flags: vi.fn(), error: vi.fn(), warn: vi.fn(), success: vi.fn() }))

mockNuxtImport('useApi', () => () => boundary.api)
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: boundary.flags, getPublicFlags: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: boundary.success, error: boundary.error, warn: boundary.warn, info: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-1' }, query: {}, path: '/teams/team-1/permission-groups' }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'x', numericId: 1 } }) }))
mockNuxtImport('useMyAffiliationLookup', () => () => ({ findMyAffiliation: async () => ({ slug: 'team-a', role: 'ADMIN' }) }))
vi.mock('~/composables/useTeamShellContext', () => ({
  useTeamShellContext: () => ({
    canViewPermissionGroups: computed(() => true),
    canManagePermissionGroups: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    displayName: computed(() => 'チームA'),
    team: computed(() => ({ numericId: 77 })),
  }),
}))
vi.mock('~/composables/useOrgShellContext', () => ({
  useOrgShellContext: () => ({
    isAdmin: computed(() => true),
    roleName: computed(() => 'ADMIN'),
    canViewPermissionGroups: computed(() => true),
    adminLens: computed(() => true),
    canGrantAdminOnlyPermissions: computed(() => true),
    org: computed(() => ({ numericId: 88 })),
  }),
}))
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

const stubs = { ...primeStubs, NuxtLink: true, PageHeader: true }
async function settle() {
  for (let i = 0; i < 8; i++) {
    await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}
const i18n = (key: string, params: Record<string, unknown> = {}) => useNuxtApp().$i18n.t(`teamAffiliations.${key}`, params)

beforeEach(() => {
  server.reset()
  server.view = 'OPEN'
  resetViewWriteLocks()
  boundary.api.mockReset().mockImplementation((url: string, o?: FakeRequest) => server.api(url, o))
  boundary.flags.mockReset().mockImplementation(async () => server.flags())
  boundary.error.mockReset()
  boundary.warn.mockReset()
  useFeatureFlagStore().closureState = 'unknown'
  useScopeStore().setTeamScope(7, 'チームA')
  useScopeNotFound().clear()
  vi.stubGlobal('confirm', vi.fn(() => false))
})

const PAGES = [['チーム', TeamPermissionGroupsPage], ['組織', OrgPermissionGroupsPage], ['管理', AdminPermissionGroupsPage]] as const
/** [名前, 失敗の仕込み, サーバーに反映されたか] */
const UNKNOWN = [
  ['反映後の 500', () => { server.applyThenFail = 500 }, true],
  ['反映後の通信断', () => { server.applyThenFail = 0 }, true],
  ['反映前の 503', () => { server.rejectOnce = [503, 'COMMON_999'] }, false],
] as const

const posts = () => boundary.api.mock.calls.filter(call => (call[1] as FakeRequest | undefined)?.method === 'POST').length

async function mountPage(page: (typeof PAGES)[number][1]) {
  const w = await mountSuspended(page, { global: { stubs } })
  await settle()
  return w
}
type Page = Awaited<ReturnType<typeof mountPage>>
const find = (w: Page, id: string) => w.find(`[data-testid="${id}"]`)
const submit = (w: Page) => w.find('[data-testid="pf-submit"], [data-testid="admin-pg-submit"]')
const disabled = (w: Page) => (submit(w).element as HTMLButtonElement).disabled
async function fillCreate(w: Page) {
  ;(w.vm as unknown as { openCreate: () => void }).openCreate()
  await settle()
  await w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('新しいグループ')
  await w.find('[data-testid="pf-perm-2"]').setValue(true)
  await settle()
}
async function save(w: Page) {
  await submit(w).trigger('click')
  await settle()
}

const allow = async (w: Page) => {
  await find(w, 'pf-resend-allow').trigger('click')
  await settle()
}
const reload = async (w: Page) => {
  await (w.vm as unknown as { load: () => Promise<unknown> }).load()
  await settle()
}
const records = (w: Page) => w.findAll('[data-testid="pf-unknown-record"]').map(record => record.text())
async function reopen(w: Page, name = '新しいグループ') {
  await find(w, 'pf-cancel').trigger('click')
  await settle()
  await fillCreate(w)
  await w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue(name)
  await settle()
}
/** 通信が切れた後、サーバーへの反映は一覧の取り直しより後になる。 */
async function failBeforeApplied(w: Page) {
  server.rejectOnce = [503, 'COMMON_999']
  await fillCreate(w)
  await save(w)
}
const applyLate = (name = '新しいグループ') =>
  server.stored.push({ id: server.stored.length + 1, name, targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'] })

describe.each(PAGES)('%sの画面: 作成の結果が分からない', (_, page) => {
  it.each(UNKNOWN.filter(([, , applied]) => !applied))('%s: 分からないと伝え、選ぶまで送り直さない', async (_, arrange) => {
    const w = await mountPage(page)
    await fillCreate(w)
    arrange()
    await save(w)
    expect(posts()).toBe(1)
    expect(find(w, 'pf-result-unknown').text()).toContain(i18n('unknown_outcome.create'))
    expect(find(w, 'pf-error').exists()).toBe(false)
    expect(disabled(w)).toBe(true)
    await save(w)
    await w.find('form').trigger('submit')
    await settle()
    expect(posts()).toBe(1)
    await allow(w)
    expect(disabled(w)).toBe(false)
    await save(w)
    expect(posts()).toBe(2)
  })

  it.each(UNKNOWN.filter(([, , applied]) => applied))('%s: 一覧で確認できたら、作成済みとして送り直させない', async (_, arrange) => {
    const w = await mountPage(page)
    await fillCreate(w)
    arrange()
    await save(w)
    expect(submit(w).exists()).toBe(false)
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    expect(find(w, 'pf-error').exists()).toBe(false)
    await reopen(w)
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    expect(disabled(w)).toBe(false)
  })

  it.each([
    ['同じ入力', '新しいグループ'],
    ['別の名前', '別のグループ'],
  ])('開き直して%s: 一覧に無くても、確認してからだけ送る', async (_, name) => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    await reopen(w, name)
    expect(records(w)).toHaveLength(1)
    expect(records(w)[0]).toContain('新しいグループ')
    expect(disabled(w)).toBe(true)
    await w.find('form').trigger('submit')
    await settle()
    expect(posts()).toBe(1)
    await allow(w)
    await save(w)
    expect(posts()).toBe(2)
  })

  /** [別の作成の結末, 仕込み, 残る記録の名前] */
  it.each([
    ['成功', () => {}, ['新しいグループ']],
    ['拒否', () => { server.rejectOnce = [400, 'COMMON_001'] }, ['新しいグループ']],
    ['結果不明', () => { server.rejectOnce = [503, 'COMMON_999'] }, ['新しいグループ', '別のグループ']],
  ] as const)('別の名前の作成が%sでも、前の記録は消えない', async (_, arrange, names) => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    await reopen(w, '別のグループ')
    await allow(w)
    arrange()
    await save(w)
    await reopen(w)
    expect(records(w)).toHaveLength(names.length)
    names.forEach((name, index) => expect(records(w)[index]).toContain(name))
    expect(disabled(w)).toBe(true)
  })

  it('反映が後から一覧に現れたら、記録は消える', async () => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    applyLate()
    await reload(w)
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    expect(submit(w).exists()).toBe(false)
    await reopen(w)
    expect(disabled(w)).toBe(false)
  })

  it('送る前から一覧にあった同じ内容のグループでは、確認できたことにしない', async () => {
    applyLate()
    const w = await mountPage(page)
    await failBeforeApplied(w)
    await reload(w)
    expect(records(w)).toHaveLength(1)
    expect(find(w, 'pg-content-4').exists()).toBe(true)
    expect(disabled(w)).toBe(true)
  })

  it('利用者が記録を消せば、ふつうに送れる', async () => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    await find(w, 'pf-unknown-dismiss').trigger('click')
    await settle()
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    await save(w)
    expect(posts()).toBe(2)
  })

  it('確定した拒否は、今までどおり送り直せる', async () => {
    const w = await mountPage(page)
    await fillCreate(w)
    server.rejectOnce = [400, 'COMMON_001']
    await save(w)
    expect(find(w, 'pf-error').exists()).toBe(true)
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    expect(disabled(w)).toBe(false)
  })
})

const i18nWith = (key: string, name: string) => useNuxtApp().$i18n.t(`teamAffiliations.unknown_outcome.${key}`, { name })
const nameInput = (w: Page) => w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').element as HTMLInputElement
const checked = (w: Page) => (w.find('[data-testid="pf-perm-2"]').element as HTMLInputElement).checked

describe.each(PAGES)('%sの画面: 後から作成を確認した', (_, page) => {
  /** [入力の変え方, 仕込み, 残る名前, 残る選択] */
  it.each([
    ['名前を変えた', (w: Page) => w.find('[data-testid="pf-name"], [data-testid="admin-pg-name"]').setValue('次のグループ'), '次のグループ', true],
    ['権限を変えた', (w: Page) => w.find('[data-testid="pf-perm-2"]').setValue(false), '新しいグループ', false],
  ] as const)('%s: 入力を残し、前の作成だけを解消して知らせる', async (_, change, name, selected) => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    await change(w)
    await settle()
    applyLate()
    await reload(w)
    expect(find(w, 'pf-saved').exists()).toBe(false)
    expect(nameInput(w).value).toBe(name)
    expect(checked(w)).toBe(selected)
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    expect(find(w, 'pf-confirmed').text()).toBe(i18nWith('confirmed', '新しいグループ'))
    await reopen(w)
    expect(find(w, 'pf-confirmed').exists()).toBe(false)
  })

  it('送ったときの内容のままなら、作成できたと示す', async () => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    applyLate()
    await reload(w)
    expect(find(w, 'pf-saved').exists()).toBe(true)
    expect(find(w, 'pf-confirmed').exists()).toBe(false)
  })
})

/** 画面を離れて（破棄して）戻る。 */
async function remount(w: Page, page: (typeof PAGES)[number][1]) {
  w.unmount()
  await settle()
  return mountPage(page)
}

describe.each(PAGES)('%sの画面: スコープや画面を離れても記録は残る', (_, page) => {
  /** [離れる順序, 戻った画面を返す手順] */
  it.each([
    ['結果が分かってから離れる', async (w: Page) => {
      await failBeforeApplied(w)
      return remount(w, page)
    }],
    ['応答が届く前に離れる', async (w: Page) => {
      let release = () => {}
      server.holdWrite = new Promise<void>((resolve) => { release = resolve })
      await failBeforeApplied(w)
      w.unmount()
      release()
      await settle()
      return mountPage(page)
    }],
  ] as const)('%s', async (_, leave) => {
    const back = await leave(await mountPage(page))
    await fillCreate(back)
    expect(records(back)).toHaveLength(1)
    expect(disabled(back)).toBe(true)
  })

  it('離れている間に反映されていれば、戻った画面の一覧で解消する', async () => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    w.unmount()
    applyLate()
    const back = await mountPage(page)
    await fillCreate(back)
    expect(find(back, 'pf-result-unknown').exists()).toBe(false)
    expect(disabled(back)).toBe(false)
  })
})

type AuthStore = ReturnType<typeof useAuthStore>
type AuthUser = Parameters<AuthStore['setUser']>[0]
const user = (id: number): AuthUser => ({ id, email: `u${id}@example.com`, fullName: `u${id}`, profileImageUrl: null })

/** 利用者のセッションが終わる操作。 */
const SESSION_ENDS = [
  ['ログアウト', async (auth: AuthStore) => { await auth.logout() }],
  ['認証切れの強制ログアウト', async (auth: AuthStore) => { await auth.logout({ reason: 'session_expired' }) }],
  ['別の利用者のログイン', async (auth: AuthStore) => { await auth.setUser(user(2)) }],
  ['別の利用者の復元', async (auth: AuthStore) => {
    localStorage.setItem('currentUser', JSON.stringify(user(2)))
    auth.loadFromStorage()
  }],
] as const

describe.each(PAGES)('%sの画面: 記録は、その利用者のセッションのもの', (_, page) => {
  beforeEach(async () => {
    await useAuthStore().setUser(user(1))
  })

  it.each(SESSION_ENDS)('%sの後は、記録が無い', async (_, end) => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    w.unmount()
    await end(useAuthStore())
    const back = await mountPage(page)
    await fillCreate(back)
    expect(find(back, 'pf-result-unknown').exists()).toBe(false)
    expect(disabled(back)).toBe(false)
  })

  it.each(SESSION_ENDS)('%sの後に前の利用者の応答が届いても、記録は復活しない', async (_, end) => {
    const w = await mountPage(page)
    let release = () => {}
    server.holdWrite = new Promise<void>((resolve) => { release = resolve })
    await failBeforeApplied(w)
    w.unmount()
    await end(useAuthStore())
    release()
    await settle()
    const back = await mountPage(page)
    await fillCreate(back)
    expect(find(back, 'pf-result-unknown').exists()).toBe(false)
  })

  it('同じ利用者の情報の更新では、記録は残る', async () => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    w.unmount()
    await useAuthStore().setUser(user(1))
    const back = await mountPage(page)
    await fillCreate(back)
    expect(records(back)).toHaveLength(1)
  })
})

const permission = (name: string) => useNuxtApp().$i18n.t(`teamAffiliations.permission_names.${name}`)
const memberRole = () => useNuxtApp().$i18n.t('teamAffiliations.group_form.target_role_member')

describe.each(PAGES)('%sの画面: 記録は 1 件ずつ', (_, page) => {
  /** 同じ内容を 2 回送り、どちらも結果が分からない。 */
  async function twice(w: Page) {
    await failBeforeApplied(w)
    await allow(w)
    server.rejectOnce = [503, 'COMMON_999']
    await save(w)
  }

  it('同じ内容の記録が 2 件で、一致するグループが 1 件なら、1 件だけ解消する', async () => {
    const w = await mountPage(page)
    await twice(w)
    expect(records(w)).toHaveLength(2)
    applyLate()
    await reload(w)
    // 入力が送った内容のままなので、作成できたと示す。もう 1 件は残る。
    expect(find(w, 'pf-saved').exists()).toBe(true)
    await reload(w)
    await reopen(w)
    expect(records(w)).toHaveLength(1)
  })

  it('確定した作成でできたグループでは、前の記録を解消しない', async () => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    await allow(w)
    await save(w)
    await reopen(w)
    expect(records(w)).toHaveLength(1)
  })

  it('内容の違う記録は、それぞれの対象ロールと権限を示し、選んだ 1 件だけ消す', async () => {
    const w = await mountPage(page)
    await failBeforeApplied(w)
    await allow(w)
    await w.find('[data-testid="pf-perm-2"]').setValue(false)
    await w.find('[data-testid="pf-perm-4"]').setValue(true)
    await settle()
    server.rejectOnce = [503, 'COMMON_999']
    await save(w)
    const [first, second] = records(w)
    expect(first).toContain(permission('MANAGE_SCHEDULES'))
    expect(second).not.toContain(permission('MANAGE_SCHEDULES'))
    for (const record of [first, second]) {
      expect(record).toContain(memberRole())
      expect(record).toContain(i18n('unknown_outcome.record_unconfirmed'))
    }
    await w.findAll('[data-testid="pf-unknown-dismiss"]')[1]!.trigger('click')
    await settle()
    expect(records(w)).toHaveLength(1)
    expect(records(w)[0]).toContain(permission('MANAGE_SCHEDULES'))
  })
})

describe.each([
  ['open', 'OPEN', true],
  ['closed', 'CLOSED', false],
] as const)('記録の権限の表示（開閉 %s）', (_, view, shown) => {
  it('範囲外の権限の名前は、開放が確かめられたときだけ出す', async () => {
    server.view = view
    const w = await mountPage(PAGES[0][1])
    recordUnknownCreation({
      kind: 'groupCreate', scope: 'team:77', lists: ['team#77:groups'], tick: 0, name: '記録', targetRole: 'MEMBER',
      permissions: ['MANAGE_FILES', 'BUDGET_VIEW', 'MANAGE_SCHEDULES'], knownIds: null,
    }, unknownCreationSession())
    await fillCreate(w)
    const text = records(w)[0]!
    expect(text).toContain(permission('MANAGE_SCHEDULES'))
    expect(text.includes(permission('MANAGE_FILES'))).toBe(shown)
    expect(text.includes(permission('BUDGET_VIEW'))).toBe(shown)
  })
})

/** 画面が採用しないグループ一覧の取得（割当の照合など）。画面を開く前に用意して、開いた後に呼ぶ。 */
const OTHER_GETS = [
  ['チーム', async () => {
    const api = useTeamMembers()
    return () => api.getPermissionGroupsWithView('team-1')
  }],
  ['組織', async () => {
    // `useOrganizationApi` は setup の中でしか作れない。
    let api!: ReturnType<typeof useOrganizationApi>
    await mountSuspended(defineComponent({ setup: () => {
      api = useOrganizationApi()
      return () => null
    } }))
    return () => api.getPermissionGroupsWithView('team-1')
  }],
  ['管理', async () => {
    const api = useAdminPermissionGroupApi()
    return () => api.getPermissionGroupsWithView({ scopeType: 'TEAM', scopeId: 7 })
  }],
] as const

describe.each(PAGES)('%sの画面: 送る前に一度でも見えたグループは、作成の確認に使わない', (_, page) => {
  it.each(OTHER_GETS)('画面の一覧より後の%sの取得にだけ現れた、他人の同じ内容のグループ', async (_, prepare) => {
    const get = await prepare()
    const w = await mountPage(page)
    applyLate()
    await get()
    await failBeforeApplied(w)
    await reload(w)
    expect(records(w)).toHaveLength(1)
    expect(find(w, 'pf-saved').exists()).toBe(false)
  })
})

describe('割当ダイアログが一覧を採用しても、記録を照合する', () => {
  const member = { userId: 42, displayName: '利用者42', roleName: 'MEMBER', permissionGroups: [] }
  const mountDialog = () => mountSuspended(TeamMemberPermissionGroupsDialog, {
    props: { visible: true, scopeType: 'team' as const, teamSlug: 'team-1', scopeId: 7, canGrantAdminOnly: true, member },
    global: { stubs: primeStubs },
  })
  const record = () => recordUnknownCreation({
    kind: 'groupCreate', scope: 'team:7', lists: ['team#7:groups'], tick: nextLoadTick(), name: '新しいグループ',
    targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'], knownIds: new Set([1, 2, 3]),
  }, unknownCreationSession())

  it.each([
    ['開いたときの取得', async () => {
      record()
      applyLate()
      await mountDialog()
      await settle()
    }],
    ['開いている間の取り直し', async () => {
      const w = await mountDialog()
      await settle()
      record()
      applyLate()
      await (w.vm as unknown as { applyGroupList: (mark: number) => Promise<void> }).applyGroupList(Number.MAX_SAFE_INTEGER)
      await settle()
    }],
  ] as const)('%s', async (_, adopt) => {
    await adopt()
    expect(unknownCreationsOf('team:7', 'groupCreate')).toHaveLength(0)
  })
})

describe('記録は、そのスコープの画面にだけ出す', () => {
  it('管理画面でスコープを切り替えると出ず、戻ると出る', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    await failBeforeApplied(w)
    await find(w, 'pf-cancel').trigger('click')
    useScopeStore().setTeamScope(8, 'チームB')
    await settle()
    await fillCreate(w)
    expect(find(w, 'pf-result-unknown').exists()).toBe(false)
    await find(w, 'pf-cancel').trigger('click')
    useScopeStore().setTeamScope(7, 'チームA')
    await settle()
    await fillCreate(w)
    expect(records(w)).toHaveLength(1)
  })

  it('チームの記録は、組織の画面には出ない', async () => {
    const w = await mountPage(PAGES[0][1])
    await failBeforeApplied(w)
    w.unmount()
    const org = await mountPage(PAGES[1][1])
    await fillCreate(org)
    expect(find(org, 'pf-result-unknown').exists()).toBe(false)
  })
})

describe('同じ名前のグループを示すときも、閉鎖中・開放が未確認ならファイル共有の名前を出さない', () => {
  const file = () => useNuxtApp().$i18n.t('teamAffiliations.permission_names.MANAGE_FILES')
  it.each(PAGES.flatMap(page => (['OPEN', 'CLOSED', 'UNCONFIRMED'] as const).map(view => [page[0], view, page[1]] as const)))(
    '%s × %s', async (_, view, page) => {
      server.view = view === 'CLOSED' ? 'CLOSED' : 'OPEN'
      server.stored.push({ id: 4, name: '新しいグループ', targetRole: 'MEMBER', permissions: ['MANAGE_FILES'] })
      const w = await mountPage(page)
      await failBeforeApplied(w)
      if (view === 'UNCONFIRMED') {
        useFeatureFlagStore().closureState = 'unknown'
        await w.vm.$nextTick()
      }
      const content = find(w, 'pg-content-4')
      // 開放が未確認になった直後は取り直し中で、内容ごと出ないことがある。出ている場合も名前は出さない。
      if (view !== 'UNCONFIRMED') expect(content.exists()).toBe(true)
      expect(content.exists() && content.text().includes(file())).toBe(view === 'OPEN')
    })
})

describe('管理画面の複製の結果が分からない', () => {
  async function duplicate(w: Page) {
    await find(w, 'permission-group-duplicate-3').trigger('click')
    await settle()
  }

  it.each(UNKNOWN)('%s: 分からないと伝え、確認してからだけ送り直す', async (_, arrange) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    arrange()
    await duplicate(w)
    expect(posts()).toBe(1)
    expect(boundary.error.mock.calls.flat()).toContain(i18n('unknown_outcome.duplicate'))
    expect(boundary.error.mock.calls.flat()).not.toContain(useNuxtApp().$i18n.t('adminConsole.permissionGroups.duplicateError'))

    await duplicate(w)
    expect(vi.mocked(confirm)).toHaveBeenCalledWith(i18n('unknown_outcome.duplicate_confirm', { name: '予定' }))
    expect(posts()).toBe(1)

    vi.mocked(confirm).mockReturnValue(true)
    await duplicate(w)
    expect(posts()).toBe(2)
  })

  it('確定した拒否は、確認なしで送り直せる', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    server.rejectOnce = [400, 'COMMON_001']
    await duplicate(w)
    await duplicate(w)
    expect(vi.mocked(confirm)).not.toHaveBeenCalled()
    expect(posts()).toBe(2)
  })

  it('反映されて一覧で確認できたら、複製できたと伝える', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    server.applyThenFail = 500
    server.duplicateApplies = true
    await duplicate(w)
    expect(boundary.success).toHaveBeenCalledWith(useNuxtApp().$i18n.t('adminConsole.permissionGroups.duplicated'))
    await duplicate(w)
    expect(vi.mocked(confirm)).not.toHaveBeenCalled()
  })

  it.each(['別のグループの複製が成功', '拒否'])('%sしても記録は残り、利用者が消すまで確認を求める', async (other) => {
    const w = await mountPage(AdminPermissionGroupsPage)
    server.rejectOnce = [503, 'COMMON_999']
    await duplicate(w)
    if (other === '拒否') {
      vi.mocked(confirm).mockReturnValueOnce(true)
      server.rejectOnce = [400, 'COMMON_001']
      await duplicate(w)
    }
    else {
      await find(w, 'permission-group-duplicate-1').trigger('click')
      await settle()
    }
    vi.mocked(confirm).mockClear()
    await duplicate(w)
    expect(vi.mocked(confirm)).toHaveBeenCalledTimes(1)
    await find(w, 'admin-pg-duplicate-unknown-dismiss').trigger('click')
    await settle()
    const before = posts()
    vi.mocked(confirm).mockClear()
    await duplicate(w)
    expect(vi.mocked(confirm)).not.toHaveBeenCalled()
    expect(posts()).toBe(before + 1)
  })

  it('後から確認できたら、その複製が作成されていたと知らせる', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    server.rejectOnce = [503, 'COMMON_999']
    await duplicate(w)
    const source = server.stored.find(group => group.id === 3)!
    server.stored.push({ ...source, id: 90, name: `${source.name} (コピー)` })
    await reload(w)
    expect(find(w, 'admin-pg-duplicate-unknown').exists()).toBe(false)
    expect(boundary.success).toHaveBeenCalledWith(i18nWith('confirmed', `${source.name} (コピー)`))
  })

  it('送る直前の照合にだけ現れた、他の管理者の複製を、今回の成功と取り違えない', async () => {
    const w = await mountPage(AdminPermissionGroupsPage)
    const source = server.stored.find(group => group.id === 3)!
    server.stored.push({ ...source, id: 90, name: `${source.name} (コピー)` })
    server.rejectOnce = [503, 'COMMON_999']
    boundary.success.mockClear()
    await duplicate(w)
    await reload(w)
    expect(find(w, 'admin-pg-duplicate-unknown').exists()).toBe(true)
    expect(boundary.success).not.toHaveBeenCalled()
  })
})

/**
 * 範囲外の名前が隠れた行（`restrictedByExtendedScope`）は、権限の集合が完全に一致すると確かめられないので、結果不明の
 * 作成・複製の記録を解消する候補にしない（別物と判定して消すこともしない）。隠れていない一致行があれば、それで解消する。
 */
describe('名前が隠れた行を、結果不明の作成・複製が成功した証拠と取り違えない', () => {
  /** 別の管理者が開放中に作った、同じ名前・同じロールで範囲外も持つグループ。 */
  const otherAdmin = (name: string) => server.stored.push({ id: 50, name, targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES', 'MANAGE_FILES'] })
  const exact = (name: string) => server.stored.push({ id: 51, name, targetRole: 'MEMBER', permissions: ['MANAGE_SCHEDULES'] })
  const reloadIn = async (w: Page, view: 'OPEN' | 'CLOSED') => {
    server.view = view
    useFeatureFlagStore().closureState = 'unknown'
    await reload(w)
    await reload(w)
  }

  /** [場合, 一覧に置くもの, 取り直す表示版の順, 記録が残るか] */
  const CASES = [
    ['隠れた同名同ロールの行だけ', (name: string) => otherAdmin(name), ['CLOSED'], true],
    ['隠れた行と、隠れていない一致行', (name: string) => { otherAdmin(name); exact(name) }, ['CLOSED'], false],
    ['隠れた行を、開放してから見直す（範囲外も見えて別物）', (name: string) => otherAdmin(name), ['CLOSED', 'OPEN'], true],
    ['隠れた行を見た後、開放中に一致行が現れる', (name: string) => otherAdmin(name), ['CLOSED', 'OPEN+exact'], false],
  ] as const

  describe.each(PAGES)('%sの画面: 閉鎖中の作成', (_, page) => {
    it.each(CASES)('%s', async (_, arrange, views, remains) => {
      server.namesHidden = true
      server.view = 'CLOSED'
      const w = await mountPage(page)
      await failBeforeApplied(w)
      expect(records(w)).toHaveLength(1)
      arrange('新しいグループ')
      for (const view of views) {
        if (view === 'OPEN+exact') exact('新しいグループ')
        await reloadIn(w, view === 'CLOSED' ? 'CLOSED' : 'OPEN')
        // 取り直しのたびに、隠れた行では解消していない。
        if (view === 'CLOSED' && remains) expect(records(w)).toHaveLength(1)
      }
      expect(records(w)).toHaveLength(remains ? 1 : 0)
      expect(find(w, 'pf-saved').exists()).toBe(!remains)
    })
  })

  describe.each(PAGES)('%sの画面: 開放中に範囲外も選んだ作成', (_, page) => {
    it('閉鎖中の一覧では、作られた行が隠れて確かめられないので残し、開放して見えたら解消する', async () => {
      server.namesHidden = true
      server.view = 'OPEN'
      const w = await mountPage(page)
      server.rejectOnce = [503, 'COMMON_999']
      await fillCreate(w)
      await w.find('[data-testid="pf-perm-5"]').setValue(true)
      await settle()
      await save(w)
      expect(records(w)).toHaveLength(1)
      otherAdmin('新しいグループ')
      await reloadIn(w, 'CLOSED')
      expect(records(w)).toHaveLength(1)
      await reloadIn(w, 'OPEN')
      expect(records(w)).toHaveLength(0)
    })
  })

  describe('管理画面の複製', () => {
    it.each(CASES)('%s', async (_, arrange, views, remains) => {
      server.namesHidden = true
      server.view = 'CLOSED'
      const w = await mountPage(AdminPermissionGroupsPage)
      server.rejectOnce = [503, 'COMMON_999']
      await find(w, 'permission-group-duplicate-3').trigger('click')
      await settle()
      expect(find(w, 'admin-pg-duplicate-unknown').exists()).toBe(true)
      boundary.success.mockClear()
      arrange('予定 (コピー)')
      for (const view of views) {
        if (view === 'OPEN+exact') exact('予定 (コピー)')
        await reloadIn(w, view === 'CLOSED' ? 'CLOSED' : 'OPEN')
        if (view === 'CLOSED' && remains) expect(find(w, 'admin-pg-duplicate-unknown').exists()).toBe(true)
      }
      expect(find(w, 'admin-pg-duplicate-unknown').exists()).toBe(remains)
      expect(boundary.success.mock.calls.flat().includes(i18nWith('confirmed', '予定 (コピー)'))).toBe(!remains)
    })
  })
})
