// @vitest-environment node
/**
 * 番人（CMP-260902-1016）: 管理メニュー共通定義の実行結果スナップショット（scope-admin-menu-items.json）のドリフト検査。
 *
 * BE の到達性の番人 SidebarModuleReachabilityIT は、TeamSidebar / OrganizationSidebar の `...adminItems('<key>')` を
 * このスナップショットで項目（path・moduleSlug・requiredRole・access）に解決する。TS ソースを正規表現で読む方式は
 * 書式（改行・ブロック・filter 内の条件など）の変化で空振りしたため、実際の関数の出力を渡す方式に改めた。
 *
 * - スナップショットは getScopeAdminMenuItems をスコープ（team / organization）ごとに、全ルート利用可能
 *   （isRouteAvailable = () => true）・数値スコープ ID 確定（1）で実行した結果。サイドバーの adminItems と同じく
 *   `new Map(items.map(item => [item.key, item]))` でキー→項目に引く（キー＝展開キー。重複キーは赤）。
 * - キーはスコープ・展開キーとも昇順、改行は LF、末尾改行あり。
 * - コミット済みの JSON と現行の実行結果が一致しなければ赤。共通定義を変えたら再生成してコミットする:
 *     cd frontend && SCOPE_ADMIN_MENU_SNAPSHOT_REGENERATE=1 npx vitest run tests/unit/guards/scope-admin-menu-items-snapshot.spec.ts
 *   環境変数が '1' のときだけ書き出す。
 */
import { describe, expect, it } from 'vitest'
import { readFileSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { getScopeAdminMenuItems, type ScopeAdminMenuItem } from '../../../app/composables/useScopeAdminMenuItems'

const SNAPSHOT_PATH = resolve(__dirname, 'scope-admin-menu-items.json')
const REGENERATE_COMMAND
  = 'cd frontend && SCOPE_ADMIN_MENU_SNAPSHOT_REGENERATE=1 npx vitest run tests/unit/guards/scope-admin-menu-items-snapshot.spec.ts'

/** BE の番人が検査に使う属性（undefined は null に揃える。JSON でキーが消えないように）。 */
interface SnapshotItem {
  labelKey: string
  path: string
  absolutePath: string | null
  moduleSlug: string | null
  requiredRole: string
  access: string | null
}
type Snapshot = Record<'TEAM' | 'ORGANIZATION', Record<string, SnapshotItem>>

const SCOPES = [['TEAM', 'team'], ['ORGANIZATION', 'organization']] as const

function toSnapshotItem(item: ScopeAdminMenuItem): SnapshotItem {
  return {
    labelKey: item.labelKey,
    path: item.path,
    absolutePath: item.absolutePath ?? null,
    moduleSlug: item.moduleSlug ?? null,
    requiredRole: item.requiredRole,
    access: item.access ?? null,
  }
}

/** 現行の共通定義を実行した結果（キー順は昇順で安定させる）。 */
function buildSnapshot(): Snapshot {
  const out = {} as Snapshot
  for (const [name, scopeType] of SCOPES) {
    const items = getScopeAdminMenuItems({ scopeType, slug: 'x', numericScopeId: 1 }, () => true)
    const keys = items.map(item => item.key)
    expect(new Set(keys).size, `${name} の展開キーが重複している（サイドバーの Map で後勝ちになる）: ${keys.join(', ')}`).toBe(keys.length)
    // サイドバーの adminItems と同じ引き方（キー→項目）。
    const byKey = new Map(items.map(item => [item.key, item]))
    const scoped: Record<string, SnapshotItem> = {}
    for (const key of [...byKey.keys()].sort()) scoped[key] = toSnapshotItem(byKey.get(key)!)
    out[name] = scoped
  }
  return out
}

function serializeSnapshot(snapshot: Snapshot): string {
  return JSON.stringify(snapshot, null, 2) + '\n'
}

describe('管理メニュー共通定義の実行結果スナップショット（到達性の番人の入力）', () => {
  it('コミット済みの JSON が現行の実行結果と一致する', () => {
    const actual = serializeSnapshot(buildSnapshot())
    if (process.env.SCOPE_ADMIN_MENU_SNAPSHOT_REGENERATE === '1') {
      writeFileSync(SNAPSHOT_PATH, actual)
      return
    }
    const committed = readFileSync(SNAPSHOT_PATH, 'utf-8')
    expect(committed.includes('\r'), 'scope-admin-menu-items.json は LF で保存すること').toBe(false)
    expect(
      committed,
      `scope-admin-menu-items.json が共通定義（useScopeAdminMenuItems.ts）の実行結果と一致しません。再生成してコミットしてください:\n  ${REGENERATE_COMMAND}`,
    ).toBe(actual)
  })

  it('両スコープとも項目があり、チーム限定・組織限定の差が反映されている', () => {
    const snapshot = buildSnapshot()
    expect(Object.keys(snapshot.TEAM).length).toBeGreaterThan(0)
    expect(Object.keys(snapshot.ORGANIZATION).length).toBeGreaterThan(0)
    expect(snapshot.TEAM).toHaveProperty('shift')
    expect(snapshot.ORGANIZATION).not.toHaveProperty('shift')
    expect(snapshot.ORGANIZATION).toHaveProperty('notification-credits')
    expect(snapshot.TEAM).not.toHaveProperty('notification-credits')
  })
})
