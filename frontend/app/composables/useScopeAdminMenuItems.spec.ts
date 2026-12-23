/**
 * 試練（CMP-260902-1016 管理者向け管理メニュー）: スコープ別の管理メニュー項目の共通定義。
 *
 * ## 実装側が満たすべきインターフェース（このテストが正本）
 *
 * ファイル: `frontend/app/composables/useScopeAdminMenuItems.ts`（外部依存なしの純関数。型 import のみ）
 *
 * ```ts
 * import type { SidebarItem } from '~/types/sidebar'
 *
 * export type ScopeAdminMenuKey =
 *   | 'shift' | 'faq-settings' | 'public-settings' | 'todo-status-labels' | 'notification-credits'
 *   | 'line-settings' | 'sns-settings' | 'schedule-settings' | 'bulletin-categories'
 *   | 'receipts' | 'receipt-settings' | 'member-permissions' | 'vendors'
 *
 * export type ScopeAdminMenuGroup = 'operations' | 'communication' | 'members' | 'money' | 'facility'
 * // 表示順
 * export const SCOPE_ADMIN_MENU_GROUPS: readonly ScopeAdminMenuGroup[]
 *   // = ['operations', 'communication', 'members', 'money', 'facility']
 *
 * export interface ScopeAdminMenuScope {
 *   scopeType: 'team' | 'organization'
 *   slug: string
 *   // 解決済みの数値スコープ ID（正の安全整数）。未確定・解決失敗は null
 *   numericScopeId: number | null
 * }
 *
 * // SidebarItem をそのまま拡張する（サイドバーの categories にそのまま入れられ、isSidebarItemVisible にも渡せる）
 * export interface ScopeAdminMenuItem extends SidebarItem {
 *   key: ScopeAdminMenuKey
 *   group: ScopeAdminMenuGroup
 *   // 遷移先が useScopeStore().current（数値 ID）か数値 scopeId クエリで動く画面か（/admin/* は true）
 *   requiresNumericScopeId: boolean
 * }
 *
 * // スコープで出しうる管理メニュー項目（権限・モジュールでは絞らない）。
 * // numericScopeId が null のときは requiresNumericScopeId の項目を返さない（slug を数値 ID の代わりに流さない）。
 * export function getScopeAdminMenuItems(scope: ScopeAdminMenuScope): ScopeAdminMenuItem[]
 *
 * // 項目のリンク先。absolutePath があればそれ、無ければ `/${teams|organizations}/${slug}/${path}`
 * export function resolveScopeAdminMenuLink(item: ScopeAdminMenuItem, scope: ScopeAdminMenuScope): string
 * ```
 *
 * 権限の既定（requiredRole / access）はサイドバーの現行値を引き継ぐ。設定ハブ既存5項目（settings/*）の差は
 * 実装コメントで明文化する: シフト設定は設定ハブでは DEPUTY_ADMIN にも出す（現ハブ挙動）が、サイドバーは
 * access 'shift-manage'（MANAGE_SHIFTS 必須）。公開設定・TODO ラベルはサイドバーに無い。
 */
import { describe, expect, it } from 'vitest'
import {
  findScopeAdminPageItem,
  getScopeAdminMenuItems,
  parseAdminScopeQuery,
  resolveScopeAdminMenuLink,
  SCOPE_ADMIN_MENU_GROUPS,
  type ScopeAdminMenuScope,
} from './useScopeAdminMenuItems'

const team: ScopeAdminMenuScope = { scopeType: 'team', slug: 'sample', numericScopeId: 42 }
const org: ScopeAdminMenuScope = { scopeType: 'organization', slug: 'sample', numericScopeId: 7 }

const ADMIN_PAGE_KEYS = [
  'line-settings', 'sns-settings', 'schedule-settings', 'bulletin-categories',
  'receipts', 'receipt-settings', 'member-permissions', 'vendors',
] as const

const EXPECTED_GROUP: Record<string, string> = {
  'shift': 'operations',
  'schedule-settings': 'operations',
  'todo-status-labels': 'operations',
  'line-settings': 'communication',
  'sns-settings': 'communication',
  'notification-credits': 'communication',
  'faq-settings': 'communication',
  'public-settings': 'communication',
  'bulletin-categories': 'communication',
  'member-permissions': 'members',
  'receipts': 'money',
  'receipt-settings': 'money',
  'vendors': 'facility',
}

function linksByKey(scope: ScopeAdminMenuScope): Record<string, string> {
  return Object.fromEntries(getScopeAdminMenuItems(scope).map(item => [item.key, resolveScopeAdminMenuLink(item, scope)]))
}

describe('管理メニューの共通定義', () => {
  it('AC-1: チームは既存4項目＋/admin/* 設定8種を持ち、リンク先が正しい（vendors は数値 scopeId）', () => {
    expect(linksByKey(team)).toEqual({
      'shift': '/teams/sample/settings/shift',
      'faq-settings': '/teams/sample/settings/faq-settings',
      'public-settings': '/teams/sample/settings/public-settings',
      'todo-status-labels': '/teams/sample/settings/todo-status-labels',
      'line-settings': '/admin/line-settings?scope=teams&scopeId=42',
      'sns-settings': '/admin/sns-settings?scope=teams&scopeId=42',
      'schedule-settings': '/admin/schedule-settings?scope=teams&scopeId=42',
      'bulletin-categories': '/admin/bulletin-categories?scope=teams&scopeId=42',
      'receipts': '/admin/receipts?scope=teams&scopeId=42',
      'receipt-settings': '/admin/receipt-settings?scope=teams&scopeId=42',
      'member-permissions': '/admin/member-permissions?scope=teams&scopeId=42',
      'vendors': '/admin/vendors?scope=teams&scopeId=42',
    })
  })

  it('AC-1: 組織は既存4項目（通知クレジットを含む）＋/admin/* 設定8種を持ち、vendors は数値 scopeId', () => {
    expect(linksByKey(org)).toEqual({
      'faq-settings': '/organizations/sample/settings/faq-settings',
      'public-settings': '/organizations/sample/settings/public-settings',
      'todo-status-labels': '/organizations/sample/settings/todo-status-labels',
      'notification-credits': '/organizations/sample/settings/notification-credits',
      'line-settings': '/admin/line-settings?scope=organizations&scopeId=7',
      'sns-settings': '/admin/sns-settings?scope=organizations&scopeId=7',
      'schedule-settings': '/admin/schedule-settings?scope=organizations&scopeId=7',
      'bulletin-categories': '/admin/bulletin-categories?scope=organizations&scopeId=7',
      'receipts': '/admin/receipts?scope=organizations&scopeId=7',
      'receipt-settings': '/admin/receipt-settings?scope=organizations&scopeId=7',
      'member-permissions': '/admin/member-permissions?scope=organizations&scopeId=7',
      'vendors': '/admin/vendors?scope=organizations&scopeId=7',
    })
  })

  it('AC-1: 各項目はグループを持ち、グループの表示順が定まっている', () => {
    expect(SCOPE_ADMIN_MENU_GROUPS).toEqual(['operations', 'communication', 'members', 'money', 'facility'])
    for (const scope of [team, org]) {
      for (const item of getScopeAdminMenuItems(scope)) {
        expect([item.key, item.group]).toEqual([item.key, EXPECTED_GROUP[item.key]])
        expect(item.labelKey).not.toBe('')
        expect(item.icon).toMatch(/^pi pi-/)
      }
    }
  })

  it('AC-5: 権限の既定はサイドバーの現行値を引き継ぐ（member-permissions は ADMIN、receipts は receipt-manage）', () => {
    for (const scope of [team, org]) {
      const items = Object.fromEntries(getScopeAdminMenuItems(scope).map(item => [item.key, item]))
      expect(items['member-permissions']).toMatchObject({ requiredRole: 'ADMIN', moduleSlug: null })
      expect(items.receipts).toMatchObject({ requiredRole: 'DEPUTY_ADMIN', access: 'receipt-manage', moduleSlug: 'payment' })
      expect(items['receipt-settings']).toMatchObject({ requiredRole: 'DEPUTY_ADMIN', moduleSlug: 'payment' })
      expect(items['bulletin-categories']).toMatchObject({ requiredRole: 'DEPUTY_ADMIN', moduleSlug: 'bulletin' })
      expect(items.vendors).toMatchObject({ requiredRole: 'DEPUTY_ADMIN', moduleSlug: 'repair_longterm_plan' })
      for (const key of ['line-settings', 'sns-settings', 'schedule-settings'] as const) {
        expect(items[key]).toMatchObject({ requiredRole: 'DEPUTY_ADMIN', moduleSlug: null })
      }
    }
  })

  it.each([null, Number.NaN, 0, -1, 1.5])(
    'AC-7: 数値 ID が未確定・不正（%s）なら /admin/* 項目を返さず、slug を scopeId に流さない',
    (numericScopeId) => {
      for (const scopeType of ['team', 'organization'] as const) {
        const scope = { scopeType, slug: 'sample', numericScopeId }
        const items = getScopeAdminMenuItems(scope)
        const keys = items.map(item => item.key)
        for (const key of ADMIN_PAGE_KEYS) expect(keys).not.toContain(key)
        for (const item of items) {
          expect(resolveScopeAdminMenuLink(item, scope)).not.toMatch(/scopeId=sample|^\/admin\//)
        }
        // スコープ相対の設定（settings/*）は slug で動くので残す
        expect(keys).toContain('public-settings')
      }
    },
  )

  it('AC-7: /admin/* 項目は requiresNumericScopeId=true、settings/* は false', () => {
    for (const item of getScopeAdminMenuItems(team)) {
      expect([item.key, item.requiresNumericScopeId]).toEqual([item.key, (ADMIN_PAGE_KEYS as readonly string[]).includes(item.key)])
    }
  })

  // 別タブで別団体を開いた後に、こちらのメニューのリンクを新しいタブで開いても、共有 localStorage に最後に保存された
  // 別団体ではなく、リンクを出したスコープを操作対象にする。そのためリンク自体が対象スコープ（種別＋数値 ID）を運ぶ。
  it.each([
    { scope: team, query: 'scope=teams&scopeId=42' },
    { scope: org, query: 'scope=organizations&scopeId=7' },
  ])('AC-7 Codex再検分P1: /admin/* のリンクは全項目が対象スコープ（$query）をクエリで運ぶ', ({ scope, query }) => {
    const adminItems = getScopeAdminMenuItems(scope).filter(item => item.requiresNumericScopeId)
    expect(adminItems.map(item => item.key).sort()).toEqual([...ADMIN_PAGE_KEYS].sort())
    for (const item of adminItems) {
      const link = resolveScopeAdminMenuLink(item, scope)
      expect([item.key, link.split('?')[1]]).toEqual([item.key, query])
      expect(link).not.toMatch(/scopeId=sample/)
    }
  })
})

describe('AC-7 Codex3 P2-b: parseAdminScopeQuery はキーが無いときだけ「指定なし」', () => {
  it('AC-7 Codex3 P2-b: キーが無ければ null（指定なし）', () => {
    expect(parseAdminScopeQuery({})).toBeNull()
    expect(parseAdminScopeQuery({ page: '2' })).toBeNull()
  })

  it.each([
    [{ scope: null }],
    [{ scopeId: null }],
    [{ scope: null, scopeId: null }],
    [{ scope: '', scopeId: '' }],
    [{ scope: 'teams', scopeId: null }],
    [{ scope: [null], scopeId: '7' }],
  ])('AC-7 Codex3 P2-b: 値なし・空文字（%o）は invalid', (query) => {
    expect(parseAdminScopeQuery(query)).toBe('invalid')
  })

  it('AC-7 Codex3 P2-b: 正しい指定は種別と数値 ID を返す', () => {
    expect(parseAdminScopeQuery({ scope: 'teams', scopeId: '42' })).toEqual({ scopeType: 'team', numericScopeId: 42 })
  })
})

describe('AC-6 Codex3 P2-a: findScopeAdminPageItem はルーターと同じ正規化で引く', () => {
  it.each(['/admin/member-permissions', '/admin/member-permissions/', '/admin/MEMBER-PERMISSIONS'])('AC-6 Codex3 P2-a: %s はメンバー権限（ADMIN 必須）の項目', (path) => {
    expect(findScopeAdminPageItem('organization', path)).toMatchObject({ key: 'member-permissions', requiredRole: 'ADMIN' })
  })

  it('AC-6 Codex3 P2-a: 共通定義に無いパスは null（呼び出し側が拒否する）', () => {
    expect(findScopeAdminPageItem('team', '/admin/unknown')).toBeNull()
    expect(findScopeAdminPageItem('team', '/admin/member-permissions/extra')).toBeNull()
  })
})

describe('AC-7 Codex9 P2: parseAdminScopeQuery は配列形式（単要素を含む）を不正値として扱う', () => {
  it.each([
    [{ scope: ['organizations'], scopeId: '7' }],
    [{ scope: 'teams', scopeId: ['42'] }],
    [{ scope: ['teams'], scopeId: ['42'] }],
    [{ scope: ['teams', 'organizations'], scopeId: '42' }],
    [{ scope: [], scopeId: '42' }],
  ])('AC-7 Codex9 P2: %o は invalid', (query) => {
    expect(parseAdminScopeQuery(query)).toBe('invalid')
  })
})
