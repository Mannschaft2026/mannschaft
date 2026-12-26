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
import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'
import { shallowRef, watch } from 'vue'
import type { NavigationHookAfter, RouteLocationNormalized } from 'vue-router'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

const { apiMock, navigateMock, afterEachHooks } = vi.hoisted(() => ({
  apiMock: vi.fn(),
  navigateMock: vi.fn(),
  afterEachHooks: new Set<NavigationHookAfter>(),
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigateMock(...args))

const adminScopeQuery = (await import('~/middleware/admin-scope-query')).default
const stampNavigationGeneration = (await import('~/middleware/00.admin-navigation-generation.global')).default
const { useScopeStore } = await import('~/stores/useScopeStore')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')
const { getScopeAdminMenuItems } = await import('~/composables/useScopeAdminMenuItems')

interface Affiliation { id: number, slug: string, role: string }
let myTeams: Affiliation[] | Error
let myOrganizations: Affiliation[] | Error

function toRoute(fullPath: string, override: Partial<{ query: Record<string, unknown>, matchedPath: string }> = {}): RouteLocationNormalized {
  const [path, search = ''] = fullPath.split('?')
  const query = override.query ?? Object.fromEntries(new URLSearchParams(search))
  const matched = override.matchedPath === undefined ? [] : [{ path: override.matchedPath }]
  return { path, fullPath, query, params: {}, meta: {}, matched } as unknown as RouteLocationNormalized
}

/** ルーターが遷移を確定（failure なし）または失敗（キャンセル等）させたときの afterEach を起こす。 */
function finishNavigation(to: RouteLocationNormalized, failure?: unknown) {
  for (const hook of [...afterEachHooks]) hook(to, toRoute('/dashboard'), failure as never)
}

/** 別の画面への遷移が始まった（Nuxt のルーターが各遷移の先頭で呼ぶ page:loading:start）。 */
async function startAnotherNavigation() {
  await useNuxtApp().callHook('page:loading:start')
}

type Outcome = 'pass' | 'redirect' | 'error' | 'abort'

/** ミドルウェアを走らせ（通したら遷移を確定させ）、「通した」「拒否（リダイレクト）」「中断」「エラー」のどれかを返す。 */
async function runRoute(to: RouteLocationNormalized): Promise<Outcome> {
  let result: unknown
  try {
    result = await adminScopeQuery(to, toRoute('/dashboard'))
  }
  catch {
    return 'error'
  }
  if (result === false) return 'abort'
  if (result !== undefined && result !== true) return 'redirect'
  if (navigateMock.mock.calls.length > 0) return 'redirect'
  finishNavigation(to)
  return 'pass'
}

async function run(fullPath: string): Promise<Outcome> {
  return runRoute(toRoute(fullPath))
}

function storedScope(): unknown {
  const raw = localStorage.getItem('currentScope')
  return raw === null ? null : JSON.parse(raw)
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((r) => { resolve = r })
  return { promise, resolve }
}

function affiliationCalls(): string[] {
  return apiMock.mock.calls.map(c => String(c[0])).filter(url => url.startsWith('/api/v1/me/'))
}

beforeEach(() => {
  // ルーターの境界: ミドルウェアが登録する afterEach（遷移の確定・失敗）をテストから起こす。
  afterEachHooks.clear()
  vi.spyOn(useNuxtApp().$router, 'afterEach').mockImplementation((hook: NavigationHookAfter) => {
    afterEachHooks.add(hook)
    return () => { afterEachHooks.delete(hook) }
  })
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

describe('AC-7 Codex3 P1-a: 所属確認の応答待ちに別画面へ移ったら、古い遷移の応答で現在スコープを戻さない', () => {
  function deferTeams() {
    const pending = deferred<undefined>()
    const base = apiMock.getMockImplementation()!
    apiMock.mockImplementation(async (url: string, ...args: unknown[]) => {
      if (url === '/api/v1/me/teams') await pending.promise
      return base(url, ...args)
    })
    return pending
  }

  it('AC-7 Codex3 P1-a: 団体 A（チーム）の確認待ちに団体 B（組織）の画面へ移ると、遅れて返った A の応答で current・localStorage を A に戻さない', async () => {
    const teamsPending = deferTeams()
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    const resultA = adminScopeQuery(toA, toRoute('/dashboard'))

    await startAnotherNavigation()
    expect(await run('/admin/sns-settings?scope=organizations&scopeId=7')).toBe('pass')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })

    teamsPending.resolve(undefined)
    const lateResult = await resultA
    // 古い遷移（ルーターがキャンセル済み）が確定扱いにならないよう、ルーターは A をキャンセルとして afterEach を呼ぶ。
    finishNavigation(toA, { type: 8 })

    expect(lateResult).toBe(false)
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '7' })
    expect(navigateMock).not.toHaveBeenCalled()
  })

  it('AC-7 Codex3 P1-a: 確認待ちの間に別の画面（/dashboard 等）へ移ったら、遅れて返った応答で拒否トースト・/dashboard 誘導もしない', async () => {
    const teamsPending = deferTeams()
    const resultA = adminScopeQuery(toRoute('/admin/line-settings?scope=teams&scopeId=999'), toRoute('/dashboard'))
    await startAnotherNavigation()
    teamsPending.resolve(undefined)
    expect(await resultA).toBe(false)
    expect(navigateMock).not.toHaveBeenCalled()
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex3 P1-a: 確認が通っても遷移が確定しなかった（キャンセル・中断）なら、current・localStorage を書き換えない', async () => {
    const to = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    const result = await adminScopeQuery(to, toRoute('/dashboard'))
    expect(result === undefined || result === true).toBe(true)
    // 確定前は書き換えない（遷移の確定時にだけ反映する）
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
    finishNavigation(to, { type: 8 })
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex3 P1-a: 確認後に別の遷移が先に確定しても、その遷移の確定では A を反映しない（自分の遷移の確定でだけ反映する）', async () => {
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await adminScopeQuery(toA, toRoute('/dashboard'))
    finishNavigation(toRoute('/dashboard'))
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
    // 後から A の確定が来ても、すでに破棄した反映は行わない（1 回きり）
    finishNavigation(toA)
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })
})

describe('AC-6 Codex3 P2-a: ルーターと同じ正規化でページを引き、未知のパスは低い権限へ倒さない', () => {
  beforeEach(() => {
    myOrganizations = [{ id: 7, slug: 'org-a', role: 'DEPUTY_ADMIN' }, { id: 8, slug: 'org-b', role: 'ADMIN' }]
  })

  it.each([
    '/admin/member-permissions/',
    '/admin/Member-Permissions',
  ])('AC-6 Codex3 P2-a: %s（ルーターは同じ画面に解決する）でも ADMIN 必須として DEPUTY_ADMIN を拒否し、current を変えない', async (path) => {
    expect(await run(`${path}?scope=organizations&scopeId=7`)).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/dashboard')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-6 Codex3 P2-a: ルートの一致レコード（matched）があればそのパスで必要ロールを引く', async () => {
    const to = toRoute('/admin/member-permissions/?scope=organizations&scopeId=7', { matchedPath: '/admin/member-permissions' })
    expect(await runRoute(to)).toBe('redirect')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-6 Codex3 P2-a: 共通定義に無いページでクエリが使われたら、ADMIN でも拒否する（低い権限へフォールバックしない）', async () => {
    myOrganizations = [{ id: 7, slug: 'org-a', role: 'ADMIN' }, { id: 8, slug: 'org-b', role: 'ADMIN' }]
    expect(await run('/admin/unknown-page?scope=organizations&scopeId=7')).toBe('redirect')
    expect(affiliationCalls()).toEqual([])
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-6 Codex3 P2-a: 末尾スラッシュ付きでも、必要ロールを満たせば通す（正規化で拒否に倒しすぎない）', async () => {
    expect(await run('/admin/line-settings/?scope=organizations&scopeId=7')).toBe('pass')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
  })
})

describe('AC-7 Codex3 P2-b: 値なしクエリ（null）・空文字は指定なしではなく不正値として拒否する', () => {
  it.each([
    ['?scope', { scope: null }],
    ['?scopeId', { scopeId: null }],
    ['?scope&scopeId', { scope: null, scopeId: null }],
    ['?scope=&scopeId=', { scope: '', scopeId: '' }],
    ['?scope=organizations&scopeId', { scope: 'organizations', scopeId: null }],
  ])('AC-7 Codex3 P2-b: %s は所属一覧を引かずに拒否し、復元済みの別団体で開かない', async (_label, query) => {
    const to = toRoute('/admin/line-settings', { query })
    expect(await runRoute(to)).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/dashboard')
    expect(affiliationCalls()).toEqual([])
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })
})

describe('AC-7 Codex4 P1-a: afterEach の登録・解除は自分の遷移だけが行う', () => {
  it('AC-7 Codex4 P1-a: 遷移 A の確認後に遷移 B が始まり、B の登録後に A がキャンセルされても、B の確定で B のスコープを反映する', async () => {
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await adminScopeQuery(toA, toRoute('/dashboard'))
    // A のページ読み込み中に B が始まる（B の所属確認が通り、B も afterEach を登録する）
    await startAnotherNavigation()
    const toB = toRoute('/admin/sns-settings?scope=organizations&scopeId=7')
    await adminScopeQuery(toB, toRoute('/dashboard'))
    // ルーターが古い A をキャンセルとして afterEach を呼ぶ → その後 B が正常に確定する
    finishNavigation(toA, { type: 8 })
    finishNavigation(toB)

    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '7' })
    // A・B とも自分の遷移の終了で自分の登録を解除している（残骸を残さない）
    expect(afterEachHooks.size).toBe(0)
  })

  it('AC-7 Codex4 P1-a: 古い遷移のキャンセルが後発の正常遷移の確定より後に届いても、B の反映は保たれ A は反映しない', async () => {
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await adminScopeQuery(toA, toRoute('/dashboard'))
    await startAnotherNavigation()
    const toB = toRoute('/admin/sns-settings?scope=organizations&scopeId=7')
    await adminScopeQuery(toB, toRoute('/dashboard'))
    finishNavigation(toB)
    finishNavigation(toA, { type: 8 })

    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '7' })
    expect(afterEachHooks.size).toBe(0)
  })

  it('AC-7 Codex4 P1-a: 他の遷移がキャンセル（失敗）で終わっただけでは自分の登録を解除せず、自分の確定で反映する', async () => {
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await adminScopeQuery(toA, toRoute('/dashboard'))
    finishNavigation(toRoute('/admin/receipts'), { type: 4 })
    finishNavigation(toA)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
    expect(afterEachHooks.size).toBe(0)
  })
})

describe('AC-4 Codex5: 所属一覧の role が SYSTEM_ADMIN 表示のスコープは、権限 API を呼ばず部外者と同じく拒否する', () => {
  beforeEach(() => {
    myOrganizations = [{ id: 7, slug: 'org-a', role: 'SYSTEM_ADMIN' }, { id: 8, slug: 'org-b', role: 'ADMIN' }]
  })

  it.each(ADMIN_PAGES)('AC-4 Codex5: SYSTEM_ADMIN 表示ロールは %s のクエリ導線を拒否し、権限 API を呼ばず、current を変えない', async (page) => {
    expect(await run(`/admin/${page}?scope=organizations&scopeId=7`)).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/dashboard')
    expect(apiMock.mock.calls.some(([url]) => String(url).includes('/me/permissions'))).toBe(false)
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '8' })
  })
})

describe('AC-7 Codex6 P2-a: 遷移の世代は遷移の先頭で to ごとに刻み、named middleware の遅延実行に左右されない', () => {
  /**
   * Nuxt のルーターと同じ順序で遷移の先頭を起こす: page:loading:start → 先頭のグローバルミドルウェア（世代の刻印）。
   * named middleware（admin-scope-query）はこの後、他のグローバルミドルウェアの実行と動的 import を待ってから動く。
   */
  async function beginNavigation(to: RouteLocationNormalized) {
    await useNuxtApp().callHook('page:loading:start')
    await stampNavigationGeneration(to, toRoute('/dashboard'))
  }

  it('AC-7 Codex6 P2-a: 遷移 A の admin-scope-query が遷移 B の開始後に遅れて動いても、A の拒否（トースト・/dashboard 誘導）をしない', async () => {
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=999')
    await beginNavigation(toA)
    // A の named middleware の import を待つ間に、利用者が B へ移る
    await beginNavigation(toRoute('/dashboard'))
    expect(await adminScopeQuery(toA, toRoute('/dashboard'))).toBe(false)
    expect(navigateMock).not.toHaveBeenCalled()
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-7 Codex6 P2-a: 遅れて動いた遷移 A の所属一覧取得が失敗しても、B へ移った後に 503 を出さない', async () => {
    myTeams = new Error('network')
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await beginNavigation(toA)
    await beginNavigation(toRoute('/dashboard'))
    await expect(adminScopeQuery(toA, toRoute('/dashboard'))).resolves.toBe(false)
  })

  it('AC-7 Codex6 P2-a: 遅れて動いた遷移 A の確認が通っても、B の確定後に A のスコープを反映しない', async () => {
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await beginNavigation(toA)
    const toB = toRoute('/admin/sns-settings?scope=organizations&scopeId=7')
    await beginNavigation(toB)
    expect(await adminScopeQuery(toA, toRoute('/dashboard'))).toBe(false)
    expect(await adminScopeQuery(toB, toRoute('/dashboard'))).toBeUndefined()
    finishNavigation(toA, { type: 8 })
    finishNavigation(toB)
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '7' })
    expect(afterEachHooks.size).toBe(0)
  })

  it('AC-7 Codex6 P2-a: 後から別の遷移が始まっていなければ、遅れて動いても A は通し、A の確定で反映する', async () => {
    const toA = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await beginNavigation(toA)
    expect(await adminScopeQuery(toA, toRoute('/dashboard'))).toBeUndefined()
    finishNavigation(toA)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
  })
})

describe('AC-7 Codex8 P1: current がクエリと一致していても確定時に照合し、表示中も URL のスコープから外さない', () => {
  /** ルーターが確定した表示中のルート（vue-router は確定時に currentRoute を to にしてから afterEach を呼ぶ）。 */
  let displayed: ReturnType<typeof shallowRef<RouteLocationNormalized>>
  beforeEach(() => {
    displayed = shallowRef(toRoute('/dashboard'))
    vi.spyOn(useNuxtApp().$router, 'currentRoute', 'get').mockImplementation(() => displayed as never)
  })

  function confirm(to: RouteLocationNormalized) {
    displayed.value = to
    finishNavigation(to)
  }

  it('AC-7 Codex8 P1: 所属確認の時点で current がクエリと一致していても、確定前に別系統が組織 B を書いたら確定時にチーム A へ揃え直す', async () => {
    useScopeStore().setTeamScope(42, 'team-a')
    const to = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    expect(await adminScopeQuery(to, toRoute('/organizations/org-b'))).toBeUndefined()
    // ミドルウェア通過後〜確定前に、組織 B のページで始まっていたルート同期（useScopeRouteSync）が B を書く
    useScopeStore().setOrganizationScope(8, 'org-b')
    confirm(to)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
    expect(storedScope()).toMatchObject({ type: 'team', id: '42' })
    expect(afterEachHooks.size).toBe(0)
  })

  it('AC-7 Codex8 P1: 一致したまま確定しても登録を残さず、current を変えない', async () => {
    useScopeStore().setTeamScope(42, 'team-a')
    const to = toRoute('/admin/line-settings?scope=teams&scopeId=42')
    await adminScopeQuery(to, toRoute('/dashboard'))
    confirm(to)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
    expect(afterEachHooks.size).toBe(0)
  })

  it('AC-7 Codex8 P1: 確定後の表示中に他系統が current を別スコープへ書き換えても、同期的にクエリのスコープへ戻す（別スコープで API を呼ばせない）', async () => {
    const to = toRoute('/admin/receipts?scope=teams&scopeId=42')
    await adminScopeQuery(to, toRoute('/dashboard'))
    confirm(to)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
    const seen: string[] = []
    const stopSeen = watch(() => useScopeStore().current, c => seen.push(`${c.type}:${c.id}`), { flush: 'sync' })
    useScopeStore().setOrganizationScope(8, 'org-b')
    stopSeen()
    // 書き換えの直後（描画・ページキーの再評価より前）にクエリのスコープへ戻っている
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
    expect(storedScope()).toMatchObject({ type: 'team', id: '42' })
    expect(seen.at(-1)).toBe('team:42')
  })

  it('AC-7 Codex8 P1: 別の画面へ移った後の current の変更は戻さない（表示中の管理画面だけを守る）', async () => {
    const to = toRoute('/admin/receipts?scope=teams&scopeId=42')
    await adminScopeQuery(to, toRoute('/dashboard'))
    confirm(to)
    displayed.value = toRoute('/organizations/org-b')
    useScopeStore().setOrganizationScope(8, 'org-b')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
    expect(storedScope()).toMatchObject({ type: 'organization', id: '8' })
  })
})

describe('AC-10 Codex8 P2: 同じ画面のままのスコープ変更で所属取得に失敗したら、エラー画面にせず遷移を中断して入力を残す', () => {
  let toastAdd: Mock<(o: unknown) => void>
  beforeEach(() => {
    toastAdd = vi.fn<(o: unknown) => void>()
    vi.spyOn(useNuxtApp().$toast as { add: (o: unknown) => void }, 'add').mockImplementation(toastAdd)
  })

  it('AC-10 Codex8 P2: 発行者設定（チーム A）から同じ画面の組織へ移る際に所属一覧の取得が失敗したら、fatal を投げず中断し、再試行を促すトーストを出す', async () => {
    myOrganizations = Object.assign(new Error('boom'), { statusCode: 503 })
    useScopeStore().setTeamScope(42, 'team-a')
    const from = toRoute('/admin/receipt-settings?scope=teams&scopeId=42')
    const to = toRoute('/admin/receipt-settings?scope=organizations&scopeId=7')
    await expect(adminScopeQuery(to, from)).resolves.toBe(false)
    expect(navigateMock).not.toHaveBeenCalled()
    expect(toastAdd).toHaveBeenCalledWith(expect.objectContaining({
      severity: 'error',
      summary: useNuxtApp().$i18n.t('adminConsole.middleware.scopeSwitchFailedTitle'),
      detail: useNuxtApp().$i18n.t('adminConsole.middleware.scopeSwitchFailedBody'),
    }))
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '42' })
    expect(afterEachHooks.size).toBe(0)
  })

  it('AC-10 Codex8 P2: ルートの一致レコードが同じ（末尾スラッシュ違い）でも同じ画面として中断する', async () => {
    myOrganizations = new Error('boom')
    const from = toRoute('/admin/receipt-settings/?scope=teams&scopeId=42', { matchedPath: '/admin/receipt-settings' })
    const to = toRoute('/admin/receipt-settings?scope=organizations&scopeId=7', { matchedPath: '/admin/receipt-settings' })
    await expect(adminScopeQuery(to, from)).resolves.toBe(false)
  })

  it('AC-10 Codex8 P2: 別の画面からの遷移・直打ちでの取得失敗は従来どおり 503 のエラー画面にする', async () => {
    myOrganizations = new Error('boom')
    const to = toRoute('/admin/receipt-settings?scope=organizations&scopeId=7')
    await expect(adminScopeQuery(to, toRoute('/admin/receipts?scope=teams&scopeId=42'))).rejects.toMatchObject({ statusCode: 503, fatal: true })
    await expect(adminScopeQuery(to, toRoute('/dashboard'))).rejects.toMatchObject({ statusCode: 503, fatal: true })
    expect(toastAdd).not.toHaveBeenCalled()
  })
})

describe('AC-10 Codex9 P1: 初回表示（アプリ初期化中の同じ画面への replace）の所属取得失敗は従来どおり 503 にする', () => {
  // Nuxt 3.21 の router プラグインは、ルーター準備後に app:created で現在ルートへ force: true の replace を行う
  // （SSR hydration では初回のミドルウェアはこの replace でだけ走る）。from は初期ルート＝同じ画面になるが、
  // アプリ初期化中（nuxtApp.isHydrating）なので表示中の入力は無い。中断（false）すると SPA 初期化では 404、
  // hydration では対象スコープ未確定のまま既存ルートが残るため、503 のエラー画面で伝える。
  let toastAdd: Mock<(o: unknown) => void>
  let originalHydrating: boolean
  beforeEach(() => {
    toastAdd = vi.fn<(o: unknown) => void>()
    vi.spyOn(useNuxtApp().$toast as { add: (o: unknown) => void }, 'add').mockImplementation(toastAdd)
    originalHydrating = useNuxtApp().isHydrating ?? false
  })
  afterEach(() => {
    useNuxtApp().isHydrating = originalHydrating
  })

  it('AC-10 Codex9 P1: 直打ち・新しいタブの初期化中（isHydrating）に同じ画面へ replace した際の取得失敗は fatal の 503 で、中断しない', async () => {
    myOrganizations = new Error('boom')
    useNuxtApp().isHydrating = true
    const url = '/admin/receipt-settings?scope=organizations&scopeId=7'
    const from = toRoute(url, { matchedPath: '/admin/receipt-settings' })
    const to = toRoute(url, { matchedPath: '/admin/receipt-settings' })
    await expect(adminScopeQuery(to, from)).rejects.toMatchObject({ statusCode: 503, fatal: true })
    expect(toastAdd).not.toHaveBeenCalled()
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })

  it('AC-10 Codex9 P1: 初期化中に始まった遷移は、応答待ちの間に初期化が終わっても初回表示として 503 にする', async () => {
    let rejectPending!: (e: unknown) => void
    const failing = new Promise<never>((_, reject) => { rejectPending = reject })
    apiMock.mockImplementation((url: string) => (url === '/api/v1/me/organizations' ? failing : Promise.resolve({ data: [] })))
    useNuxtApp().isHydrating = true
    const url = '/admin/receipt-settings?scope=organizations&scopeId=7'
    const result = adminScopeQuery(toRoute(url), toRoute(url))
    await Promise.resolve()
    useNuxtApp().isHydrating = false
    rejectPending(new Error('boom'))
    await expect(result).rejects.toMatchObject({ statusCode: 503, fatal: true })
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it('AC-10 Codex9 P1: ルーターの初回遷移（from が START_LOCATION）は同じ画面とみなさず 503 にする', async () => {
    myOrganizations = new Error('boom')
    const { START_LOCATION } = await import('vue-router')
    const to = toRoute('/', { query: { scope: 'organizations', scopeId: '7' }, matchedPath: '/admin/receipt-settings' })
    Object.assign(to, { path: '/admin/receipt-settings', fullPath: '/admin/receipt-settings?scope=organizations&scopeId=7' })
    await expect(adminScopeQuery(to, START_LOCATION)).rejects.toMatchObject({ statusCode: 503, fatal: true })
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it('AC-10 Codex9 P1: 初期化完了後の同じ画面のスコープ変更は従来どおり中断して入力を残す（Codex8 P2 を弱めない）', async () => {
    myOrganizations = new Error('boom')
    useNuxtApp().isHydrating = false
    const from = toRoute('/admin/receipt-settings?scope=teams&scopeId=42', { matchedPath: '/admin/receipt-settings' })
    const to = toRoute('/admin/receipt-settings?scope=organizations&scopeId=7', { matchedPath: '/admin/receipt-settings' })
    await expect(adminScopeQuery(to, from)).resolves.toBe(false)
    expect(toastAdd).toHaveBeenCalledTimes(1)
  })
})

describe('AC-7 Codex9 P2: 配列形式のクエリ（単要素を含む）はミドルウェア入口で不正として拒否する', () => {
  it.each([
    [{ scope: ['organizations'], scopeId: '7' }],
    [{ scope: 'organizations', scopeId: ['7'] }],
    [{ scope: ['organizations'], scopeId: ['7'] }],
    [{ scope: ['organizations', 'teams'], scopeId: '7' }],
  ])('AC-7 Codex9 P2: %o は拒否（所属確認もしない・current を書き換えない）', async (query) => {
    const to = toRoute('/admin/vendors', { query })
    expect(await runRoute(to)).toBe('redirect')
    expect(navigateMock).toHaveBeenCalledWith('/dashboard')
    expect(affiliationCalls()).toEqual([])
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })
})

describe('管理者ダッシュボード: 管理メニューに出さないページも、クエリ付きリンクは DEPUTY_ADMIN 以上で通す', () => {
  it.each(['ADMIN', 'DEPUTY_ADMIN'])('%s は組織のリンクで通り、現在スコープが揃う', async (role) => {
    myOrganizations = [{ id: 7, slug: 'org-7', role }]
    expect(await run('/admin/dashboard?scope=organizations&scopeId=7')).toBe('pass')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
  })

  it('MEMBER は拒否する', async () => {
    myTeams = [{ id: 7, slug: 'team-7', role: 'MEMBER' }]
    expect(await run('/admin/dashboard?scope=teams&scopeId=7')).toBe('redirect')
  })

  it('クエリの無い直打ちは従来どおり通す', async () => {
    expect(await run('/admin/dashboard')).toBe('pass')
  })

  it('画面は admin-scope-query を指定している', () => {
    const source = readFileSync(join(process.cwd(), 'app/pages/admin/dashboard.vue'), 'utf8')
    expect(source).toMatch(/middleware:\s*\[\s*'auth'\s*,\s*'admin-scope-query'\s*\]/)
  })

  it('設定ハブ・サイドバーの項目には増やさない', () => {
    for (const scopeType of ['team', 'organization'] as const) {
      const items = getScopeAdminMenuItems({ scopeType, slug: 'x', numericScopeId: 1 })
      expect(items.filter((item) => item.absolutePath?.startsWith('/admin/dashboard'))).toEqual([])
    }
  })
})
