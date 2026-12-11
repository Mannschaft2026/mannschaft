import { readFileSync, readdirSync, statSync } from 'node:fs'
import { join, relative, resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * 先行リリース A4-2 T1（CMP-261201-2347）AC-3: 導線の出し分け判定は `isRouteAvailable` 1 関数に一本化する。
 *
 * 従来は 5 つの出口（グローバルナビ・スコープサイドバー・スコープタブ・マイページ・設定ハブ）が
 * それぞれ `matchGateKey` ＋ `isEnabled` を直接組み合わせていたため、範囲外ルートの閉鎖（閉鎖表）を
 * 足すと 5 か所すべてを直す必要があり、どこか 1 つが漏れると閉鎖先への導線が残る。
 * この番人は (1) 5 出口が共通部品を通っていること、(2) 共通部品の外で `matchGateKey` を直接使っていないこと、
 * (3) 5 出口が機能別キーを自前で評価していないこと、をソース走査で確かめる。
 */

const APP_DIR = resolve(__dirname, '../../../app')

/** 導線の 5 出口（ソースは frontend/app 起点）。 */
const EXITS = [
  'composables/useAppNavGroups.ts',
  'components/BaseSidebar.vue',
  'components/scope/ScopePageShell.vue',
  'pages/my/index.vue',
  'components/admin/AdminSettingsHub.vue',
] as const

/** `matchGateKey` を直接使ってよいファイル（定義元。共通判定の純関数もここに置く）。 */
const MATCH_GATE_KEY_ALLOWED = new Set(['constants/featureGates.ts'])

function walk(dir: string): string[] {
  return readdirSync(dir).flatMap((name) => {
    const full = join(dir, name)
    if (statSync(full).isDirectory()) return walk(full)
    return /\.(ts|vue)$/.test(name) && !/\.spec\.ts$/.test(name) ? [full] : []
  })
}

function read(rel: string): string {
  return readFileSync(join(APP_DIR, rel), 'utf8')
}

describe('AC-3: 導線判定の一本化', () => {
  it.each(EXITS)('%s は isRouteAvailable / filterAvailable を通して判定する', (rel) => {
    const src = read(rel)
    expect(src).toMatch(/\b(isRouteAvailable|filterAvailable)\(/)
  })

  it.each(EXITS)(
    '%s は機能別キーを自前で評価しない（isEnabled・gateKey を直接使わない）',
    (rel) => {
      const src = read(rel)
      expect(src).not.toMatch(/\.isEnabled\(/)
      expect(src).not.toMatch(/\bgateKey\b/)
    },
  )

  it('matchGateKey を直接使うのは定義元だけ（0 件）', () => {
    const offenders = walk(APP_DIR)
      .map((file) => relative(APP_DIR, file).split('\\').join('/'))
      .filter((rel) => !MATCH_GATE_KEY_ALLOWED.has(rel))
      .filter((rel) => /\bmatchGateKey\b/.test(read(rel)))
    expect(offenders).toEqual([])
  })

  it('スコープサイドバーの項目に機能別キーを手書きしない（パスから解決する）', () => {
    for (const rel of [
      'types/sidebar.ts',
      'components/TeamSidebar.vue',
      'components/OrganizationSidebar.vue',
    ]) {
      expect(read(rel), rel).not.toMatch(/\bgateKey\b/)
    }
  })
})
