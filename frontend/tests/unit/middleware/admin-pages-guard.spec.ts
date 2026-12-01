import { describe, it, expect } from 'vitest'
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'

/**
 * CMP-261012-2343: `pages/admin/` 配下の FE ガード網羅の番人。
 *
 * `/system-admin` 配下は CMP-260930-1933 で `['auth', 'system-admin']` に揃えたが、`/admin` 配下は未調査だった。
 * 全ページを「想定ロール」で分類し、分類の漏れ（新規ページの追加忘れ）と、
 * SYSTEM_ADMIN 専用ページのミドルウェア欠落を機械的に検出する。
 * 根拠となる BE 認可と分類表は docs/security/admin_pages_fe_guard_inventory.md を参照。
 *
 * これは UX（誤遷移の早期遮断）の番人であり、認可の最終判断は BE が担う。
 */

/** BE が SYSTEM_ADMIN 限定で守る API だけを呼ぶページ（`/api/v1/system-admin/**` または SecurityConfig の hasRole 規則、Service 層 checkSystemAdmin）。 */
const SYSTEM_ADMIN_PAGES = [
  'ad-credit-limit-requests.vue',
  'ad-rate-cards.vue',
  'advertiser-accounts.vue',
  'affiliate-settings.vue',
  'announcements.vue',
  'appeals.vue',
  'audit-logs.vue',
  'campaigns.vue',
  'feature-flags.vue',
  'maintenance.vue',
  'moderation.vue',
  'module-pricing.vue',
  'modules.vue',
  'organizations.vue',
  'packages.vue',
  'point-card-synonyms.vue',
  'reports.vue',
  'seasonal-wallpapers.vue',
  'storage-plans.vue',
  'tax-settings.vue',
  'templates.vue',
  'users.vue',
  'villages/creation-requests.vue',
]

/**
 * スコープ（チーム/組織）の ADMIN 系ロールが対象で、ページ内に入口ガードを持つページと、その最低ロール（CMP-261121-2127）。
 * 値は「入口ガードが要求する最低ロール」。BE の最低ロールは docs/security/03_role_authority_model.md §3.7 と揃える。
 *  - 'DEPUTY_ADMIN': useAdminScopeGuard('DEPUTY_ADMIN'…)（対象スコープの ADMIN / DEPUTY_ADMIN）
 *  - 'ADMIN': useAdminScopeGuard('ADMIN'…)（ADMIN のみ。DEPUTY_ADMIN は不可）
 *  - 'ANY_ORG_ADMIN' / 'PROXY_DESK_TEAM': useAdminAnyScopeGuard(...)（スコープ切替に依らず、所属先のいずれかで管理ロールを持つか）
 * shift-budget は先行リリースでは範囲外（閉鎖予定）だが、URL 直打ちを止めるためガード自体は付ける。
 */
const GUARDED_MIN_ROLE: Record<string, 'DEPUTY_ADMIN' | 'ADMIN' | 'ANY_ORG_ADMIN' | 'PROXY_DESK_TEAM'> = {
  'bulletin-categories.vue': 'DEPUTY_ADMIN',
  'line-settings.vue': 'DEPUTY_ADMIN',
  'receipt-settings.vue': 'DEPUTY_ADMIN',
  'receipts.vue': 'DEPUTY_ADMIN',
  'schedule-settings.vue': 'DEPUTY_ADMIN',
  'sns-settings.vue': 'DEPUTY_ADMIN',
  'vendors/index.vue': 'DEPUTY_ADMIN',
  'dashboard.vue': 'DEPUTY_ADMIN',
  'feedbacks.vue': 'DEPUTY_ADMIN',
  'member-permissions.vue': 'ADMIN',
  'permission-groups.vue': 'DEPUTY_ADMIN',
  'promotions.vue': 'DEPUTY_ADMIN',
  'proxy-desk.vue': 'PROXY_DESK_TEAM',
  'proxy/consents.vue': 'ANY_ORG_ADMIN',
  'proxy/records.vue': 'ANY_ORG_ADMIN',
  'shift-budget/alerts.vue': 'DEPUTY_ADMIN',
  'shift-budget/allocations.vue': 'DEPUTY_ADMIN',
  'shift-budget/dashboard.vue': 'DEPUTY_ADMIN',
  'shift-budget/failed-events.vue': 'DEPUTY_ADMIN',
}

const SCOPE_ADMIN_PAGES = Object.keys(GUARDED_MIN_ROLE)

const ROOT = join(process.cwd(), 'app', 'pages', 'admin')

function collectVueFiles(dir: string): string[] {
  return readdirSync(dir).flatMap((name) => {
    const full = join(dir, name)
    return statSync(full).isDirectory() ? collectVueFiles(full) : full.endsWith('.vue') ? [full] : []
  })
}

const allPages = collectVueFiles(ROOT)
  .map((f) => relative(ROOT, f).split('\\').join('/'))
  .sort()

describe('admin 配下ページのガード網羅（番人）', () => {
  it('全ページが想定ロールで分類されている（新規ページは分類表への追加が必須）', () => {
    const classified = new Set([...SYSTEM_ADMIN_PAGES, ...SCOPE_ADMIN_PAGES])
    expect(allPages.filter((p) => !classified.has(p))).toEqual([])
    expect([...classified].filter((p) => !allPages.includes(p))).toEqual([])
  })

  it("SYSTEM_ADMIN 専用ページは middleware: ['auth', 'system-admin'] を指定している", () => {
    const unguarded = SYSTEM_ADMIN_PAGES.filter(
      (p) => !/middleware:\s*\[\s*'auth'\s*,\s*'system-admin'\s*\]/.test(readFileSync(join(ROOT, p), 'utf8')),
    )
    expect(unguarded).toEqual([])
  })

  it('全ページが auth ミドルウェアを含む', () => {
    const missing = allPages.filter(
      (p) => !/middleware:\s*(\[[^\]]*)?'auth'/.test(readFileSync(join(ROOT, p), 'utf8')),
    )
    expect(missing).toEqual([])
  })

  it('SYSTEM_ADMIN 専用ページとスコープ系ページの分類が重複していない', () => {
    expect(SYSTEM_ADMIN_PAGES.filter((p) => SCOPE_ADMIN_PAGES.includes(p))).toEqual([])
  })

  it('スコープ系の全ページが、決めた最低ロールで入口ガードを呼んでいる（ガードが外れる・ロールが緩むと赤）', () => {
    const wrong = Object.entries(GUARDED_MIN_ROLE).filter(([p, role]) => {
      const src = readFileSync(join(ROOT, p), 'utf8')
      if (role === 'ANY_ORG_ADMIN') return !/useAdminAnyScopeGuard\(\s*'organization'/.test(src)
      if (role === 'PROXY_DESK_TEAM') return !/useAdminAnyScopeGuard\(\s*'proxy-desk-team'/.test(src)
      return !new RegExp(`useAdminScopeGuard\\(\\s*'${role}'`).test(src)
    })
    expect(wrong.map(([p]) => p)).toEqual([])
  })

  it('入口ガード未実装の「要判断」ページは残っていない（CMP-261121-2127）', () => {
    const unguarded = allPages.filter((p) => {
      if (SYSTEM_ADMIN_PAGES.includes(p)) return false
      return !/useAdminScopeGuard\(|useAdminAnyScopeGuard\(/.test(readFileSync(join(ROOT, p), 'utf8'))
    })
    expect(unguarded).toEqual([])
  })
})
