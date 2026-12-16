import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/**
 * CMP-261124-0159 PR-ALIC-FE ALIC-8 / ALIC-9: 360px の 1 文字折り返しとタップ領域、テンプレートの日本語直書き。
 * レイアウトは jsdom では計算されないため、寸法を決める CSS（クラス・style）を直接固定する。
 */
const app = resolve(__dirname, '../../../app')
const read = (p: string) => readFileSync(resolve(app, p), 'utf-8')
const JA = /[぀-ヿ一-鿿]/
const COMMENT = /^\s*(\/\/|\*|\/\*|<!--)/
const stripBlocks = (s: string) => s.replace(/\/\*[\s\S]*?\*\/|<!--[\s\S]*?-->/g, m => m.replace(/[^\n]/g, ' '))
const literals = (p: string) => stripBlocks(read(p)).split(/\r?\n/).map((l, i) => ({ l, n: i + 1 })).filter(({ l }) => JA.test(l) && !COMMENT.test(l))

describe('ALIC-8: 360px のメンバー一覧とお知らせタブ', () => {
  it('ロール列は固定幅ではなく最小幅で、バッジは折り返さない', () => {
    const table = read('components/MemberTable.vue')
    expect(table).toMatch(/field="roleName"[^>]*style="min-width: 1\d\dpx"/)
    expect(table).not.toMatch(/field="roleName"[^>]*style="width:/)
    expect(read('components/RoleBadge.vue')).toMatch(/<Tag[^>]*class="[^"]*whitespace-nowrap/)
  })

  it('/bulletin の「一覧」「保管庫」タブのタップ領域は高さ 44px 以上', () => {
    const page = read('pages/teams/[slug]/bulletin.vue')
    const tabs = page.match(/<button\s+type="button"\s+class="[^"]*"/g) ?? []
    const tabButtons = tabs.filter(b => b.includes('border-b-2'))
    expect(tabButtons.length).toBe(2)
    for (const b of tabButtons) expect(b).toMatch(/min-h-\[44px\]|min-h-11/)
  })
})

describe('ALIC-9: 日本語の直書きを置かない', () => {
  for (const f of ['components/MemberTable.vue', 'components/dashboard/DashboardPersonalPanel.vue', 'pages/teams/[slug]/files.vue', 'pages/teams/[slug]/chat.vue']) {
    it(`${f} の UI 文字列に日本語の直書きが無い`, () => {
      expect(literals(f).map(({ l, n }) => `${f}:${n}: ${l.trim()}`)).toEqual([])
    })
  }

  const langs = ['ja', 'en', 'zh', 'ko', 'es', 'de']
  it('新設キーが 6 言語すべてにあり、ja 以外に日本語が無い', () => {
    const keys: [string, string][] = [
      ['common.json', 'dashboardPersonal.greetingNamed'],
      ['common.json', 'dashboardPersonal.defaultUserName'],
      ['common.json', 'member.removeAria'],
      ['common.json', 'teamChat.pageTitle'],
      ['common.json', 'teamChat.selectChannel'],
      ['file_sharing.json', 'file_sharing.teamPageTitle'],
    ]
    for (const lang of langs) {
      for (const [file, key] of keys) {
        const json = JSON.parse(read(`locales/${lang}/${file}`)) as Record<string, unknown>
        const v = key.split('.').reduce<unknown>((o, k) => (o as Record<string, unknown> | undefined)?.[k], json)
        expect(typeof v, `${lang}/${file} ${key}`).toBe('string')
        if (lang !== 'ja') expect(v as string, `${lang}/${file} ${key}`).not.toMatch(lang === 'zh' ? /[぀-ヿ]/ : JA)
      }
    }
  })
})
