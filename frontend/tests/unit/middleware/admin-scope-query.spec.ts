/**
 * CMP-260902-1016 AC-7（Codex 再検分 P1）: 管理メニューのリンク（/admin/*?scope=teams|organizations&scopeId=N）で開いた画面は、
 * リンクのスコープを操作対象にする。
 *
 * 事故の筋書き: 団体 A の管理メニューを開いた後、別タブで団体 B を開き（共有 localStorage の現在スコープが B になる）、
 * A のメニューのリンクを新しいタブで開く。新タブは plugins/scope.client.ts が localStorage から B を復元するため、
 * リンクにスコープが無いと /admin/* 画面が B を操作対象にしてしまう（両団体の管理者なら BE の認可も通る）。
 *
 * ミドルウェア admin-scope-query は、クエリのスコープについて所属と必要ロール（共通定義の requiredRole）を所属一覧で
 * 確認してから現在スコープをそのスコープへ揃える。確認できるまでページ（＝管理 API）へ進ませない。
 * 所属なし・権限不足・クエリ不正は部外者と同じ拒否（トースト＋/dashboard。useAdminScopeGuard と同じ導線）、
 * 所属一覧の取得失敗は権限なしに倒さず 503。クエリが無い直打ちは従来どおり（現在スコープを使う）。
 *
 * モックは API 境界（useApi）と navigateTo だけ。ストア・所属照会は本物を通す。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { RouteLocationNormalized } from 'vue-router'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const { apiMock, navigateMock } = vi.hoisted(() => ({ apiMock: vi.fn(), navigateMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigateMock(...args))

const adminScopeQuery = (await import('~/middleware/admin-scope-query')).default
const { useScopeStore } = await import('~/stores/useScopeStore')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')
const { getScopeAdminMenuItems } = await import('~/composables/useScopeAdminMenuItems')

interface Affiliation { id: number, slug: string, role: string }
let myTeams: Affiliation[] | Error
let myOrganizations: Affiliation[] | Error

function toRoute(fullPath: string): RouteLocationNormalized {
  const [path, search = ''] = fullPath.split('?')
  const query = Object.fromEntries(new URLSearchParams(search))
  return { path, fullPath, query, params: {}, meta: {} } as unknown as RouteLocationNormalized
}

/** ミドルウェアを走らせ、「通した」「拒否（リダイレクト）」「エラー」のどれかを返す。 */
async function run(fullPath: string): Promise<'pass' | 'redirect' | 'error'> {
  try {
    const result = await adminScopeQuery(toRoute(fullPath), toRoute('/dashboard'))
    if (result !== undefined && result !== true) return 'redirect'
  }
  catch {
    return 'error'
  }
  return navigateMock.mock.calls.length > 0 ? 'redirect' : 'pass'
}

function affiliationCalls(): string[] {
  return apiMock.mock.calls.map(c => String(c[0])).filter(url => url.startsWith('/api/v1/me/'))
}

beforeEach(() => {
  localStorage.clear()
  navigateMock.mockReset().mockImplementation((to: string) => to)
  myTeams = [{ id: 42, slug: 'team-a', role: 'ADMIN' }, { id: 43, slug: 'team-b', role: 'ADMIN' }]
  myOrganizations = [{ id: 7, slug: 'org-a', role: 'ADMIN' }, { id: 8, slug: 'org-b', role: 'ADMIN' }]
  apiMock.mockReset().mockImplementation((url: string) => {
    const source = url === '/api/v1/me/teams' ? myTeams : url === '/api/v1/me/organizations' ? myOrganizations : null
    if (source === null) return Promise.resolve({ data: [] })
    if (source instanceof Error) return Promise.reject(source)
    return Promise.resolve({ data: source.map(s => ({ ...s, name: s.slug, nickname1: null, iconUrl: null, template: 'x', orgType: 'x', memberCount: 1 })) })
  })
  useTeamStore().$reset()
  useOrganizationStore().$reset()
  // 別タブで団体 B を開いた後の新タブ: 共有 localStorage から B が復元されている状態。
  useScopeStore().setOrganizationScope(8, 'org-b')
})

const ADMIN_PAGES = ['line-settings', 'sns-settings', 'schedule-settings', 'bulletin-categories', 'receipts', 'receipt-settings', 'member-permissions', 'vendors']

describe('AC-7 Codex再検分P1: /admin/* はリンクのスコープを操作対象にする', () => {
  it.each(ADMIN_PAGES)('AC-7 Codex再検分P1: 新タブで %s を団体 A のリンクで開くと、復元された団体 B ではなく A を現在スコープにしてから通す', async (page) => {
    expect(await run(`/admin/${page}?scope=organizations&scopeId=7`)).toBe('pass')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
  })

  it('AC-7 Codex再検分P1: チームのリンクでも、組織 B が復元されていた新タブの現在スコープをチーム A に揃える', async () => {
    expect(await run('/admin/line-settings?scope=teams&scopeId=42')).toBe('pass')
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
  })

  it('AC-7 Codex再検分P1: 所属していない（他テナントの）数値 ID に差し替えられたら、部外者と同じく拒否し現在スコープを書き換えない', async () => {
    expect(await run('/admin/line-settings?scope=organizations&scopeId=999')).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/dashboard')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex再検分P1: MEMBER のスコープは拒否する（現在スコープを書き換えない）', async () => {
    myOrganizations = [{ id: 7, slug: 'org-a', role: 'MEMBER' }, { id: 8, slug: 'org-b', role: 'ADMIN' }]
    expect(await run('/admin/sns-settings?scope=organizations&scopeId=7')).toBe('redirect')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex再検分P1: メンバー権限（ADMIN 専用）は DEPUTY_ADMIN のスコープを拒否し、他の画面は通す', async () => {
    myOrganizations = [{ id: 7, slug: 'org-a', role: 'DEPUTY_ADMIN' }, { id: 8, slug: 'org-b', role: 'ADMIN' }]
    expect(await run('/admin/member-permissions?scope=organizations&scopeId=7')).toBe('redirect')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
    navigateMock.mockClear()
    expect(await run('/admin/receipt-settings?scope=organizations&scopeId=7')).toBe('pass')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
  })

  it.each([
    'scope=organizations&scopeId=org-a',
    'scope=organizations&scopeId=0',
    'scope=organizations&scopeId=-7',
    'scope=organizations&scopeId=1.5',
    'scope=organizations',
    'scopeId=7',
    'scope=personal&scopeId=7',
  ])('AC-7 Codex再検分P1: 不正なスコープ指定（%s）は所属一覧を引かずに拒否する', async (query) => {
    expect(await run(`/admin/line-settings?${query}`)).toBe('redirect')
    expect(affiliationCalls()).toEqual([])
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex再検分P1: 所属一覧の取得に失敗したら権限なしに倒さず、ページへ進ませず（エラー）、現在スコープを書き換えない', async () => {
    myOrganizations = Object.assign(new Error('boom'), { statusCode: 500 })
    expect(await run('/admin/line-settings?scope=organizations&scopeId=7')).toBe('error')
    expect(navigateMock).not.toHaveBeenCalled()
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex再検分P1: クエリの無い直打ちは従来どおり（所属一覧を引かず、現在スコープを変えない）', async () => {
    expect(await run('/admin/line-settings')).toBe('pass')
    expect(affiliationCalls()).toEqual([])
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex再検分P1: 共通定義の /admin/* 項目の遷移先ページは、すべて auth と admin-scope-query のミドルウェアを持つ', () => {
    const root = join(process.cwd(), 'app/pages')
    const missing: string[] = []
    for (const item of getScopeAdminMenuItems({ scopeType: 'team', slug: 'x', numericScopeId: 1 })) {
      if (!item.requiresNumericScopeId) continue
      const path = (item.absolutePath ?? '').split('?')[0]!
      const candidates = [`${path}.vue`, `${path}/index.vue`].map(p => join(root, p))
      const source = candidates.map((file) => {
        try { return readFileSync(file, 'utf8') }
        catch { return '' }
      }).join('\n')
      if (!/middleware:\s*\[\s*'auth'\s*,\s*'admin-scope-query'\s*\]/.test(source)) missing.push(item.key)
    }
    expect(missing).toEqual([])
  })
})
