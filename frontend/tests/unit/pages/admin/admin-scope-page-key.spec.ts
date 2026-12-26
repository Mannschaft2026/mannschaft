/**
 * CMP-260902-1016 AC-7（Codex 3 回目検分 P1-b）: /admin/* の 9 画面は「スコープ種別＋ID の組」ごとに別のページとして描く。
 *
 * 事故の筋書き: `/admin/line-settings?scope=teams&scopeId=7` を開いた後、同じ画面のまま
 * `?scope=organizations&scopeId=7` へ SPA 遷移すると、Nuxt はページを再利用する（ルートのパスが同じため）。
 * 画面は scopeId（"7" のまま）しか監視していないので読み直さず、チーム 7 の設定を表示したまま組織 7 へ保存できた。
 *
 * 方式（9 画面で統一）: definePageMeta の key を共通関数 `adminScopePageKey` にし、キーへ現在スコープの
 * 種別＋ID を含める。種別か ID のどちらかが変わればページを作り直す（フォーム・取得状態・ダイアログが初期化され、
 * 新しいスコープで取り直す）。current はミドルウェア admin-scope-query が遷移の確定時にだけ揃える。
 *
 * ここではルーターに登録された実際のルートレコード（definePageMeta から抽出された meta.key）を検査する。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import type { RouteLocationNormalizedLoaded, RouteRecordNormalized } from 'vue-router'
import { useNuxtApp } from '#imports'

const { useScopeStore } = await import('~/stores/useScopeStore')

const ADMIN_PAGES = ['line-settings', 'sns-settings', 'schedule-settings', 'bulletin-categories', 'receipts', 'receipt-settings', 'member-permissions', 'vendors', 'dashboard']

function record(page: string): RouteRecordNormalized {
  const found = useNuxtApp().$router.getRoutes().find(r => r.path === `/admin/${page}`)
  if (!found) throw new Error(`route not found: /admin/${page}`)
  return found
}

function keyOf(page: string, query: Record<string, string>): unknown {
  const r = record(page)
  const key = r.meta.key
  const route = { path: `/admin/${page}`, fullPath: `/admin/${page}`, query, params: {}, meta: r.meta, matched: [r] } as unknown as RouteLocationNormalizedLoaded
  return typeof key === 'function' ? key(route) : key
}

beforeEach(() => {
  localStorage.clear()
})

describe('AC-7 Codex3 P1-b: /admin/* の 9 画面はスコープ種別＋ID の組でページを作り直す', () => {
  it.each(ADMIN_PAGES)('AC-7 Codex3 P1-b: %s は チーム 7 → 組織 7（ID が同じで種別だけ違う）でページキーが変わる', (page) => {
    useScopeStore().setTeamScope(7, 'team-7')
    const teamKey = keyOf(page, { scope: 'teams', scopeId: '7' })
    useScopeStore().setOrganizationScope(7, 'org-7')
    const orgKey = keyOf(page, { scope: 'organizations', scopeId: '7' })
    expect(typeof record(page).meta.key).toBe('function')
    expect(orgKey).not.toEqual(teamKey)
  })

  it.each(ADMIN_PAGES)('AC-7 Codex3 P1-b: %s は 組織 7 → 組織 8（種別が同じで ID だけ違う）でもページキーが変わる', (page) => {
    useScopeStore().setOrganizationScope(7, 'org-7')
    const before = keyOf(page, { scope: 'organizations', scopeId: '7' })
    useScopeStore().setOrganizationScope(8, 'org-8')
    expect(keyOf(page, { scope: 'organizations', scopeId: '8' })).not.toEqual(before)
  })

  it.each(ADMIN_PAGES)('AC-7 Codex3 P1-b: %s は 同じスコープのままなら（絞り込み等の他クエリが変わっても）ページキーが変わらない', (page) => {
    useScopeStore().setOrganizationScope(7, 'org-7')
    const before = keyOf(page, { scope: 'organizations', scopeId: '7' })
    expect(keyOf(page, { scope: 'organizations', scopeId: '7', page: '2', category: 'x' })).toEqual(before)
  })
})
