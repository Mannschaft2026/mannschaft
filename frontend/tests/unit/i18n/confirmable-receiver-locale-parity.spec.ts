// @vitest-environment node
import { describe, expect, it } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * 試練: 確認通知の受信側（CMP-261002-1602 PR2）の文言が6言語すべてに、その言語の訳で入っていること。
 *
 * 実装側が合わせる契約:
 *  - 受信者の画面の文言は common.json の `confirmable.receiver.*`
 *  - 司令塔のチップは dashboard.json の `dashboard.commandCenter.chipConfirmable`
 *  - チーム／組織パネルの区分名は dashboard.json の `swipeWidgets.actionRequired.confirmable`
 * 日本語残存・構造の全体検査は既存の番人 locale-no-japanese-residue.spec.ts が受け持つ。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const RECEIVER_KEYS = [
  'page_title', // 画面の見出し
  'scope', // スコープの見出し
  'scope_team', // スコープ名が無いときの種類（チーム）
  'scope_organization', // 同（組織）
  'deadline_none', // 締切なし
  'confirm_success', // 確認したときのトースト
  'confirmed_message', // 確認済みの表示（{at} に確認日時）
  'cancelled_message', // 取り消された通知の表示
  'expired_message', // 期限切れの通知の表示
  'completed_message', // 締め切られた（完了）通知の表示
  'related_link', // 関連ページへのリンク
  'not_found', // 見つからない（権限・存在を区別しない）
  'not_found_hint', // 同（補足）
  'load_error', // 取得失敗（再試行あり）
] as const

const here = dirname(fileURLToPath(import.meta.url))
const localesDir = resolve(here, '../../../app/locales')

function read(lang: string, file: string): Record<string, unknown> {
  const raw = readFileSync(resolve(localesDir, lang, file), 'utf-8')
  return JSON.parse(raw.charCodeAt(0) === 0xfeff ? raw.slice(1) : raw) as Record<string, unknown>
}

function pick(obj: Record<string, unknown>, path: string): unknown {
  return path.split('.').reduce<unknown>((cur, key) => (cur && typeof cur === 'object' ? (cur as Record<string, unknown>)[key] : undefined), obj)
}

const KANA = /[぀-ヿ]/
const KANA_OR_KANJI = /[぀-ヿ一-鿿]/

function isNonEmpty(value: unknown): value is string {
  return typeof value === 'string' && value.trim() !== ''
}

describe('確認通知の受信側の文言（CMP-261002-1602 PR2）', () => {
  for (const lang of LANGS) {
    it(`${lang}: confirmable.receiver.* とダッシュボードの区分名がその言語で入っている`, () => {
      const common = read(lang, 'common.json')
      const dashboard = read(lang, 'dashboard.json')
      const values: Array<[string, unknown]> = [
        ...RECEIVER_KEYS.map((key): [string, unknown] => [`confirmable.receiver.${key}`, pick(common, `confirmable.receiver.${key}`)]),
        ['dashboard.commandCenter.chipConfirmable', pick(dashboard, 'dashboard.commandCenter.chipConfirmable')],
        ['swipeWidgets.actionRequired.confirmable', pick(dashboard, 'swipeWidgets.actionRequired.confirmable')],
        ['swipeWidgets.actionRequired.confirmableViewAll', pick(dashboard, 'swipeWidgets.actionRequired.confirmableViewAll')],
      ]
      const missing = values.filter(([, v]) => !isNonEmpty(v)).map(([k]) => k)
      expect(missing).toEqual([])
      if (lang === 'ja') return
      const pattern = lang === 'zh' ? KANA : KANA_OR_KANJI
      const residue = values.filter(([, v]) => isNonEmpty(v) && pattern.test(v)).map(([k]) => k)
      expect(residue).toEqual([])
    })
  }

  it('confirmed_message は全言語で {at} を持つ', () => {
    for (const lang of LANGS) {
      expect(pick(read(lang, 'common.json'), 'confirmable.receiver.confirmed_message')).toContain('{at}')
    }
  })
})
