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
 *  - 'BUDGET_VIEW': useShiftBudgetViewGuard(...)（組織に在籍し BUDGET_VIEW を持つ。BE の ShiftBudgetSummaryService#hasOrgPermission と同じ。ロールでは判定しない）
 *  - 'ANY_ORG_ADMIN' / 'PROXY_DESK_TEAM': useAdminAnyScopeGuard(...)（スコープ切替に依らず、所属先のいずれかで管理ロールを持つか）
 * shift-budget は先行リリースでは範囲外（閉鎖予定）だが、URL 直打ちを止めるためガード自体は付ける。
 */
const GUARDED_MIN_ROLE: Record<string, 'DEPUTY_ADMIN' | 'ADMIN' | 'BUDGET_VIEW' | 'ANY_ORG_ADMIN' | 'PROXY_DESK_TEAM'> = {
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
  'shift-budget/alerts.vue': 'BUDGET_VIEW',
  'shift-budget/allocations.vue': 'BUDGET_VIEW',
  'shift-budget/close-corrections.vue': 'BUDGET_VIEW',
  'shift-budget/dashboard.vue': 'BUDGET_VIEW',
  'shift-budget/failed-events.vue': 'BUDGET_VIEW',
  'shift-budget/settings.vue': 'BUDGET_VIEW',
}

/**
 * 判定が通るまで admin API を呼ばず本文も出さない（`ready` ゲート）ページ（CMP-261121-2127）。
 * 入口ガードが描画後に弾くだけだと、onMounted の読み込みが判定と並走して権限なしでも API に届く。
 * 方式: ガードが `ready` を返し、ページは本文を `v-if="ready"` で隠し、読み込みを `ready` 後に走らせる。
 * route middleware 化は slug を持たない横断ルートの既存ページにも波及するため採らない。
 * 注: 先行の7ページ（bulletin-categories・line-settings・receipt-settings・receipts・schedule-settings・
 * sns-settings・vendors/index）は従来の onMounted 方式のまま（別件で段階移行）。
 */
const READY_GATED_PAGES = [
  'dashboard.vue',
  'feedbacks.vue',
  'member-permissions.vue',
  'permission-groups.vue',
  'promotions.vue',
  'proxy-desk.vue',
  'proxy/consents.vue',
  'proxy/records.vue',
  'shift-budget/alerts.vue',
  'shift-budget/allocations.vue',
  'shift-budget/close-corrections.vue',
  'shift-budget/dashboard.vue',
  'shift-budget/failed-events.vue',
  'shift-budget/settings.vue',
]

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

  it('旧モジュール価格 URL は認証・運営権限を維持して価格改定画面へ遷移し旧 API を使わない', () => {
    const src = readFileSync(join(ROOT, 'module-pricing.vue'), 'utf8')
    expect(src).toMatch(/middleware:\s*\[\s*'auth'\s*,\s*'system-admin'\s*\]/)
    expect(src).toMatch(/navigateTo\(\s*['"]\/system-admin\/price-revisions['"]/)
    // SSR では auth / system-admin が早期 return するため、転送はクライアントに限る。
    expect(src).toMatch(/if\s*\(\s*import\.meta\.client\s*\)\s*\{[^}]*navigateTo/s)
    expect(src).not.toMatch(/useModulePricingApi|system-admin\/module-pricing/)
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
      if (role === 'BUDGET_VIEW') return !/useShiftBudgetViewGuard\(/.test(src) || /useAdminScopeGuard\(/.test(src)
      if (role === 'ANY_ORG_ADMIN') return !/useAdminAnyScopeGuard\(\s*'organization'/.test(src)
      if (role === 'PROXY_DESK_TEAM') return !/useAdminAnyScopeGuard\(\s*'proxy-desk-team'/.test(src)
      return !new RegExp(`useAdminScopeGuard\\(\\s*'${role}'`).test(src)
    })
    expect(wrong.map(([p]) => p)).toEqual([])
  })

  it('ready ゲートのページは、ガードの ready を受け取り、本文を v-if で隠し、判定前に API を呼ばない', () => {
    const bad = READY_GATED_PAGES.filter((p) => {
      const src = readFileSync(join(ROOT, p), 'utf8')
      // ready の分割代入（取得失敗の表示に使う loadError・retry を併せて受け取る形を含む。CMP-261225-0902）。
      const receives = /const \{ (?:[\w: ]+, )*ready(?:, [\w: ]+)* \} = use(AdminScopeGuard|AdminAnyScopeGuard|ShiftBudgetViewGuard)\(/.test(src)
      const hides = /v-if="ready"|v-if="!ready"|v-else-if/.test(src) && /\bready\b/.test(src.split('<template>')[1] ?? '')
      // onMounted の素の読み込み（判定と並走する）が残っていないこと。
      const racing = /onMounted\(\s*(load|loadData|\(\) => load\(\))\s*\)/.test(src)
      return !receives || !hides || racing
    })
    expect(bad).toEqual([])
  })

  it('入口ガード未実装の「要判断」ページは残っていない（CMP-261121-2127）', () => {
    const unguarded = allPages.filter((p) => {
      if (SYSTEM_ADMIN_PAGES.includes(p)) return false
      return !/useAdminScopeGuard\(|useAdminAnyScopeGuard\(|useShiftBudgetViewGuard\(/.test(readFileSync(join(ROOT, p), 'utf8'))
    })
    expect(unguarded).toEqual([])
  })
})
