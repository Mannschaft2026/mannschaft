// @vitest-environment node
/**
 * 試練（CMP-260902-1016 管理者向け管理メニュー）AC-13: 管理メニューが使う i18n キーが 6 言語すべてにある。
 *
 * 対象: 共通定義（getScopeAdminMenuItems）の全項目の labelKey（チーム・組織の両方）、
 * グループ見出し `adminConsole.settingsHub.groups.<group>`（SCOPE_ADMIN_MENU_GROUPS 全部）、
 * 空状態 `adminConsole.settingsHub.empty`、閲覧のみ注記 `adminConsole.settingsHub.readOnly`。
 * ja 以外に日本語を置かないことは既存番人 locale-no-japanese-residue.spec.ts が見る。
 */
import { readdirSync, readFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import {
  getScopeAdminMenuItems,
  SCOPE_ADMIN_MENU_GROUPS,
} from '../../../app/composables/useScopeAdminMenuItems'

const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const LOCALE_DIR = resolve(__dirname, '..', '..', '..', 'app', 'locales')

type Tree = Record<string, unknown>

function loadLocale(code: string): Tree[] {
  const dir = join(LOCALE_DIR, code)
  return readdirSync(dir)
    .filter(name => name.endsWith('.json') || name.endsWith('.ts'))
    .map((name) => {
      const raw = readFileSync(join(dir, name), 'utf-8').replace(/^\uFEFF/, '')
      const body = name.endsWith('.ts') ? raw.replace(/^\s*export\s+default\s*/, '').trim() : raw
      return JSON.parse(body) as Tree
    })
}

function lookup(trees: Tree[], key: string): unknown {
  for (const tree of trees) {
    let node: unknown = tree
    for (const part of key.split('.')) {
      node = node !== null && typeof node === 'object' ? (node as Tree)[part] : undefined
    }
    if (node !== undefined) return node
  }
  return undefined
}

function usedKeys(): string[] {
  const keys = new Set<string>([
    'adminConsole.settingsHub.empty',
    'adminConsole.settingsHub.readOnly',
    ...SCOPE_ADMIN_MENU_GROUPS.map(group => `adminConsole.settingsHub.groups.${group}`),
  ])
  for (const scopeType of ['team', 'organization'] as const) {
    for (const item of getScopeAdminMenuItems({ scopeType, slug: 'x', numericScopeId: 1 })) keys.add(item.labelKey)
  }
  return [...keys].sort()
}

describe('AC-13: 管理メニューの i18n キーが 6 言語にある', () => {
  it.each(LOCALES)('AC-13: %s に管理メニューの全キーが空でない文字列で存在する', (code) => {
    const trees = loadLocale(code)
    const keys = usedKeys()
    expect(keys.length).toBeGreaterThanOrEqual(5 + 12)
    const missing = keys.filter((key) => {
      const value = lookup(trees, key)
      return typeof value !== 'string' || value.trim() === ''
    })
    expect(missing).toEqual([])
  })
})
