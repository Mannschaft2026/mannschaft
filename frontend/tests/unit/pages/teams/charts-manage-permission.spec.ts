import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { nextTick } from 'vue'
import Page from '~/pages/teams/[slug]/charts.vue'
import { useScopeNotFound } from '~/composables/useScopeNotFound'
import { resolveChartManage } from '~/utils/chartRecord'

/**
 * CMP-261205-2113 AC-16: チームのカルテ画面は管理者（ADMIN、または MANAGE_CHARTS を持つ DEPUTY_ADMIN）だけが使う。
 *   - 管理者でなければ一覧 API を呼ばず「権限がありません」を出し、マイカルテへ案内する（M-7）
 *   - 権限の無い DEPUTY_ADMIN にも作成・編集の操作を出さない（一覧 API も呼ばない）
 *   - MEMBER に MANAGE_CHARTS が付いていても管理者にしない（BE は DEPUTY_ADMIN のときだけ効かせる）
 *   - 在籍していない（ロールが無い）人は従来どおり「見つかりません」
 */
const mocks = vi.hoisted(() => ({
  list: vi.fn(),
  loadPermissions: vi.fn(),
  role: { roleName: null as string | null, permissions: [] as string[], isScopeAdmin: false },
}))

// ゲート（useTeamAccessGate, CMP-261124-0159 PR-F2a）の可否判定。200 で ok にして本文の読み込みへ進める
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 5, slug: 'team-a' } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' }, query: {}, path: '/teams/team-a/charts' }))
mockNuxtImport('useChartApi', () => () => ({
  list: mocks.list, get: vi.fn(), create: vi.fn(), update: vi.fn(), togglePin: vi.fn(), uploadPhoto: vi.fn(), share: vi.fn(),
}))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: computed(() => mocks.role.roleName),
  permissions: computed(() => mocks.role.permissions),
  isScopeAdmin: computed(() => mocks.role.isScopeAdmin),
  roleResolved: computed(() => true),
  roleLoadFailed: computed(() => false),
  loadPermissions: mocks.loadPermissions,
}))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: vi.fn(),
  handleError: vi.fn(),
  resolveMessage: vi.fn(),
  getFieldErrors: vi.fn(() => ({})),
}))

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

function setRole(roleName: string | null, permissions: string[] = [], isScopeAdmin = false) {
  mocks.role.roleName = roleName
  mocks.role.permissions = permissions
  mocks.role.isScopeAdmin = isScopeAdmin
}

beforeEach(async () => {
  mocks.list.mockReset().mockResolvedValue({ data: [], meta: { total: 0 } })
  mocks.loadPermissions.mockReset().mockResolvedValue({ ok: true })
  setRole(null)
  await useNuxtApp().$i18n.setLocale('ja')
})

afterEach(() => {
  useScopeNotFound().reset()
})

describe('resolveChartManage（管理者判定の純関数）', () => {
  it('ADMIN は管理者', () => {
    expect(resolveChartManage({ isScopeAdmin: true, roleName: 'ADMIN', permissions: [] })).toBe(true)
  })
  it('MANAGE_CHARTS を持つ DEPUTY_ADMIN は管理者、持たなければ管理者でない', () => {
    expect(resolveChartManage({ isScopeAdmin: false, roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_CHARTS'] })).toBe(true)
    expect(resolveChartManage({ isScopeAdmin: false, roleName: 'DEPUTY_ADMIN', permissions: ['MANAGE_SHIFTS'] })).toBe(false)
  })
  it('MEMBER は MANAGE_CHARTS を持っていても管理者でない', () => {
    expect(resolveChartManage({ isScopeAdmin: false, roleName: 'MEMBER', permissions: ['MANAGE_CHARTS'] })).toBe(false)
  })
  it('SYSTEM_ADMIN はチームの管理者でなければ管理者でない（M-1）', () => {
    expect(resolveChartManage({ isScopeAdmin: false, roleName: 'SYSTEM_ADMIN', permissions: [] })).toBe(false)
  })
})

describe('pages/teams/[slug]/charts.vue — 管理者だけが使う（CMP-261205-2113 AC-16）', () => {
  it('MEMBER には一覧 API を呼ばずに「権限がありません」を出し、マイカルテへ案内する', async () => {
    setRole('MEMBER')
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.list).not.toHaveBeenCalled()
    const forbidden = wrapper.get('[data-testid="chart-forbidden"]')
    expect(forbidden.text()).toContain('権限がありません')
    expect(forbidden.get('[data-testid="chart-forbidden-my-charts"]').attributes('href')).toBe('/my/charts')
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(false)
    expect(useScopeNotFound().notFound.value).toBe(false)
  })

  it('「権限がありません」の本文は実態（管理者と、カルテ管理の権限を持つ副管理者）と次の行動を伝える（アリシゼーション指摘）', async () => {
    setRole('DEPUTY_ADMIN', ['MANAGE_SHIFTS'])
    const wrapper = await mountSuspended(Page)
    await flush()
    const forbidden = wrapper.get('[data-testid="chart-forbidden"]')
    const i18n = useNuxtApp().$i18n
    expect(forbidden.get('[data-testid="chart-forbidden-title"]').text()).toBe(i18n.t('chartRecord.forbidden.title'))
    const message = forbidden.get('[data-testid="chart-forbidden-message"]').text()
    expect(message).toBe(i18n.t('chartRecord.forbidden.message'))
    // 権限の無い副管理者が読んでも「管理者だけ」と誤解しない本文。依頼先とマイカルテを案内する
    expect(message).toContain('カルテ管理の権限を持つ副管理者')
    expect(message).toContain('チームの管理者に依頼')
    expect(message).toContain('マイカルテ')
    expect(message).not.toContain('管理者だけ')
  })

  it('「マイカルテを開く」はボタンで、スマホで押せる高さ（44px 以上の min-h-11）を持つ（アリシゼーション指摘）', async () => {
    setRole('MEMBER')
    const wrapper = await mountSuspended(Page)
    await flush()
    const link = wrapper.get('[data-testid="chart-forbidden-my-charts"]')
    expect(link.attributes('href')).toBe('/my/charts')
    const button = link.get('button')
    expect(button.text()).toContain(useNuxtApp().$i18n.t('chartRecord.forbidden.toMyCharts'))
    expect(button.classes()).toContain('min-h-11')
  })

  it('MANAGE_CHARTS を持たない DEPUTY_ADMIN にも一覧 API を呼ばず、作成の操作を出さない', async () => {
    setRole('DEPUTY_ADMIN', ['MANAGE_SHIFTS'])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.list).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="chart-forbidden"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(false)
  })

  it('MEMBER に MANAGE_CHARTS が付いていても一覧 API を呼ばない', async () => {
    setRole('MEMBER', ['MANAGE_CHARTS'])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.list).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="chart-forbidden"]').exists()).toBe(true)
  })

  it('MANAGE_CHARTS を持つ DEPUTY_ADMIN は一覧 API を呼び、作成の操作が出る', async () => {
    setRole('DEPUTY_ADMIN', ['MANAGE_CHARTS'])
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.list).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="chart-forbidden"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(true)
  })

  it('ADMIN は一覧 API を呼び、作成の操作が出る', async () => {
    setRole('ADMIN', [], true)
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.list).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(true)
  })

  it('在籍していない（ロールが無い）人は一覧 API を呼ばず、従来どおり「見つかりません」にする', async () => {
    setRole(null)
    const wrapper = await mountSuspended(Page)
    await flush()
    expect(mocks.list).not.toHaveBeenCalled()
    expect(useScopeNotFound().notFound.value).toBe(true)
    expect(wrapper.find('[data-testid="chart-forbidden"]').exists()).toBe(false)
  })
})
