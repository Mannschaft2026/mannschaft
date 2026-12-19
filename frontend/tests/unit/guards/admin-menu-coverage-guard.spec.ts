// @vitest-environment node
/**
 * 番人（CMP-260902-1016 管理者向け管理メニュー AC-12）。
 *
 * (a) 共通定義（app/composables/useScopeAdminMenuItems.ts の getScopeAdminMenuItems）の全リンク先が app/pages に実在する。
 * (b) app/pages/admin 配下の全ページが「共通定義に掲載」か「理由付き除外リスト
 *     （fixtures/admin-menu-page-exclusions.json）」のどちらか一方に載っている。
 *     除外リストの各行は実在するページで、理由が空でないこと（実在しなくなった行・掲載との重複は赤）。
 *
 * 新しい /admin/* 画面を足したときに管理メニューへの導線を忘れる（または黙って載せない）事故を CI で止める。
 * 共通定義は外部依存なしの純関数である前提（node 環境で相対 import する）。
 */
import { describe, expect, it } from 'vitest'
import { existsSync, readdirSync, statSync } from 'node:fs'
import { join, relative, resolve, sep } from 'node:path'
import exclusions from './fixtures/admin-menu-page-exclusions.json'
import { getScopeAdminMenuItems, resolveScopeAdminMenuLink } from '../../../app/composables/useScopeAdminMenuItems'

const PAGES = resolve(__dirname, '..', '..', '..', 'app', 'pages')

interface Exclusion { path: string, category: string, reason: string }
const EXCLUSIONS = (exclusions as { entries: Exclusion[] }).entries

function stripQuery(link: string): string {
  return link.split(/[?#]/)[0] ?? link
}

/** ルートパス（/teams/x/settings/shift 等）から pages 配下のファイル候補を返す。slug 部分は [slug] に置き換える。 */
function pageCandidates(routePath: string): string[] {
  const segs = routePath.split('/').filter(Boolean)
  if ((segs[0] === 'teams' || segs[0] === 'organizations') && segs.length >= 2) segs[1] = '[slug]'
  const base = join(PAGES, ...segs)
  return [`${base}.vue`, join(base, 'index.vue')]
}

function menuLinks(): string[] {
  const links = new Set<string>()
  for (const scopeType of ['team', 'organization'] as const) {
    const scope = { scopeType, slug: 'x', numericScopeId: 1 }
    for (const item of getScopeAdminMenuItems(scope)) links.add(stripQuery(resolveScopeAdminMenuLink(item, scope)))
  }
  return [...links].sort()
}

/** pages/admin 配下の .vue（spec を除く）をルートパスへ変換して返す。 */
function adminPageRoutes(): string[] {
  const out: string[] = []
  const walk = (dir: string) => {
    for (const name of readdirSync(dir)) {
      const full = join(dir, name)
      if (statSync(full).isDirectory()) walk(full)
      else if (name.endsWith('.vue')) {
        const rel = relative(PAGES, full).split(sep).join('/').replace(/\.vue$/, '').replace(/\/index$/, '')
        out.push(`/${rel}`)
      }
    }
  }
  walk(join(PAGES, 'admin'))
  return out.sort()
}

describe('AC-12: 管理メニューの番人', () => {
  it('AC-12(a): 共通定義の全リンク先が app/pages に実在する', () => {
    const links = menuLinks()
    expect(links.length).toBeGreaterThanOrEqual(13)
    const missing = links.filter(link => !pageCandidates(link).some(existsSync))
    expect(missing).toEqual([])
  })

  it('AC-12(b): pages/admin 配下の全ページが「共通定義に掲載」か「理由付き除外リスト」のどちらかにある', () => {
    const listed = new Set(menuLinks())
    const excluded = new Set(EXCLUSIONS.map(e => e.path))
    const uncovered = adminPageRoutes().filter(route => !listed.has(route) && !excluded.has(route))
    expect(uncovered).toEqual([])
  })

  it('AC-12(b): 除外リストは実在ページだけ・理由必須・掲載との重複なし・重複行なし', () => {
    const routes = new Set(adminPageRoutes())
    const listed = new Set(menuLinks())
    const stale = EXCLUSIONS.filter(e => !routes.has(e.path)).map(e => e.path)
    const noReason = EXCLUSIONS.filter(e => e.reason.trim() === '' || e.category.trim() === '').map(e => e.path)
    const both = EXCLUSIONS.filter(e => listed.has(e.path)).map(e => e.path)
    const paths = EXCLUSIONS.map(e => e.path)
    expect(stale).toEqual([])
    expect(noReason).toEqual([])
    expect(both).toEqual([])
    expect(new Set(paths).size).toBe(paths.length)
  })

  it('AC-12(b): /admin/* の掲載8種は除外リストに無く、共通定義にある', () => {
    const listed = new Set(menuLinks())
    for (const p of ['line-settings', 'sns-settings', 'schedule-settings', 'bulletin-categories', 'receipts', 'receipt-settings', 'member-permissions', 'vendors']) {
      expect(listed.has(`/admin/${p}`), p).toBe(true)
    }
  })
})
