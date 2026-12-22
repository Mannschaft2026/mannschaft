import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'

/**
 * CMP-260902-1016 AC-7 Codex9 P2: /admin/* 8 画面のスコープ解釈は共通パーサー（parseAdminScopeQuery）の結果に揃える。
 *
 * 壊れていたこと: 業者マスタ（/admin/vendors）はクエリを独自に解釈し、`scope` が配列（`['organizations']`）だと
 * `raw === 'organizations'` が偽になってチームの API を呼んでいた。ミドルウェアは単要素配列を組織として所属確認するので、
 * 両方の管理者なら組織 7 の確認でチーム 7 の業者を操作できた。
 *
 * テストケース一覧:
 *  - 配列形式のクエリでは業者 API を呼ばない（チームへ倒さない）
 *  - 正しい組織指定は組織の API を呼ぶ／正しいチーム指定はチームの API を呼ぶ
 *  - 番人: 8 画面のソースは route.query の scope / scopeId を直接読まない（共通パーサー経由）
 */

const mocks = vi.hoisted(() => ({
  route: { path: '/admin/vendors', fullPath: '/admin/vendors', query: {} as Record<string, unknown>, params: {}, meta: {}, matched: [] },
  vendorApi: vi.fn(),
  list: vi.fn(),
}))

mockNuxtImport('useRoute', () => () => mocks.route)
mockNuxtImport('useVendorApi', () => (scope: string, scopeId: string) => {
  mocks.vendorApi(scope, scopeId)
  return { list: mocks.list, create: vi.fn(), update: vi.fn(), remove: vi.fn() }
})
vi.mock('~/composables/useAdminScopeGuard', async (importOriginal) => {
  const { ref } = await import('vue')
  const actual = await importOriginal<typeof import('~/composables/useAdminScopeGuard')>()
  return { ...actual, useAdminScopeGuard: () => ({ ready: ref(true) }) }
})

const Page = (await import('~/pages/admin/vendors/index.vue')).default

async function settle() {
  await new Promise(resolve => setTimeout(resolve, 0))
  await new Promise(resolve => setTimeout(resolve, 0))
}

beforeEach(() => {
  mocks.vendorApi.mockReset()
  mocks.list.mockReset().mockResolvedValue({ data: [], meta: { total: 0 } })
})

describe('AC-7 Codex9 P2: 業者マスタはスコープを共通パーサーで解釈する', () => {
  it.each([
    [{ scope: ['organizations'], scopeId: '7' }],
    [{ scope: 'organizations', scopeId: ['7'] }],
    [{ scope: ['teams'], scopeId: ['7'] }],
  ])('AC-7 Codex9 P2: 配列形式のクエリ %o では業者 API を呼ばない（チームへ倒さない）', async (query) => {
    mocks.route.query = query
    await mountSuspended(Page)
    await settle()
    expect(mocks.list).not.toHaveBeenCalled()
    expect(mocks.vendorApi).not.toHaveBeenCalledWith('teams', '7')
  })

  it('AC-7 Codex9 P2: 組織の正しい指定は組織の API を呼ぶ', async () => {
    mocks.route.query = { scope: 'organizations', scopeId: '7' }
    await mountSuspended(Page)
    await settle()
    expect(mocks.list).toHaveBeenCalled()
    expect(mocks.vendorApi).toHaveBeenLastCalledWith('organizations', '7')
    expect(mocks.vendorApi).not.toHaveBeenCalledWith('teams', expect.anything())
  })

  it('AC-7 Codex9 P2: チームの正しい指定はチームの API を呼ぶ', async () => {
    mocks.route.query = { scope: 'teams', scopeId: '42' }
    await mountSuspended(Page)
    await settle()
    expect(mocks.vendorApi).toHaveBeenLastCalledWith('teams', '42')
  })

  it('AC-7 Codex9 P2: slug・0 など不正な scopeId では API を呼ばない', async () => {
    mocks.route.query = { scope: 'teams', scopeId: 'team-a' }
    await mountSuspended(Page)
    await settle()
    expect(mocks.list).not.toHaveBeenCalled()
  })
})

describe('AC-7 Codex9 P2 番人: 8 画面は route.query の scope / scopeId を独自に解釈しない', () => {
  const pages = ['line-settings.vue', 'sns-settings.vue', 'schedule-settings.vue', 'bulletin-categories.vue', 'receipts.vue', 'receipt-settings.vue', 'member-permissions.vue', 'vendors/index.vue']
  it.each(pages)('AC-7 Codex9 P2: pages/admin/%s', (file) => {
    const src = readFileSync(join(process.cwd(), 'app/pages/admin', file), 'utf-8')
    expect(src).not.toMatch(/query\.scope\b|query\.scopeId\b|query\[['"]scope(Id)?['"]\]/)
  })
})
