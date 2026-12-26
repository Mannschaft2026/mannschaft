import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

// 陣 A4-7 T5（CMP-261217-2355。AC-10）: ガイド・ダッシュボードの閉鎖用の文言は 6 言語すべてにあり、
// 範囲外の機能名（試合・ファイル・有料・プラン・料金・契約・サポーターほか）を含まない。
const locales: Record<string, RegExp> = {
  ja: /試合|ファイル|有料|プラン|料金|契約|資料|サポーター|シフト|決済|予約/,
  en: /match|file|paid|plan\b|pric|contract|supporter|shift|payment|reservation|booking/i,
  zh: /比赛|文件|资料|付费|方案|费用|合同|支持者|班次|支付|预订|预约/,
  ko: /경기|파일|자료|유료|플랜|요금|계약|서포터|시프트|결제|예약/,
  es: /partido|archivo|material|pago|plan\b|precio|contrato|seguidor|turno|reserva/i,
  de: /Spiel|Datei|kostenpflichtig|Tarif|Preis|Vertrag|Supporter|Unterstützer|Schicht|Zahlung|Reservierung/i,
}

const guideKeys = [
  'team.intro', 'team.qa1Answer', 'team.qa3Answer',
  'limitsTitle', 'optionalLimitQuestion', 'optionalLimitAnswer', 'optionalLimitUnknown',
  'storageUsage', 'storageDynamic',
]

function read(locale: string, file: string): Record<string, unknown> {
  return JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${locale}/${file}.json`), 'utf8'))
}

function get(root: unknown, path: string): unknown {
  return path.split('.').reduce<unknown>(
    (node, key) => (node as Record<string, unknown> | undefined)?.[key], root)
}

describe('閉鎖用の文言（6 言語）', () => {
  it.each(Object.keys(locales))('%s', (locale) => {
    const guide = read(locale, 'scope_guide').scopeGuide
    const dashboard = read(locale, 'dashboard')
    const values = [
      ...guideKeys.map(key => [key, get(guide, `${key}_closed`)] as const),
      ['featuresUnavailable', get(guide, 'featuresUnavailable')] as const,
      ['find_team_description', get(dashboard, 'dashboard.personal.find_team_description_closed')] as const,
    ]
    for (const [key, value] of values) {
      expect(value, `${locale} ${key}`).toBeTypeOf('string')
      expect(value as string, `${locale} ${key}`).not.toMatch(locales[locale]!)
    }
  })

  it('差し込み変数は開放用と同じ', () => {
    for (const locale of Object.keys(locales)) {
      const guide = read(locale, 'scope_guide').scopeGuide
      for (const key of ['optionalLimitAnswer', 'storageUsage']) {
        const vars = (value: unknown) => [...String(value).matchAll(/\{\w+\}/g)].map(m => m[0]).sort()
        expect(vars(get(guide, `${key}_closed`)), `${locale} ${key}`).toEqual(vars(get(guide, key)))
      }
    }
  })
})
