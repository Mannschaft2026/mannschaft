// @vitest-environment node
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { resolveApiErrorMessage } from '~/utils/resolveApiErrorMessage'

/**
 * CMP-261004-1940（2026-12-28 マスター御裁可②）: 最後の管理者の拒否（409 ROLE_004）の理由と案内を 6 言語で出す。
 * ROLE_004 は翻訳を優先するコードに入れ、BE の日本語 message があっても利用中の言語の error.ROLE_004 を返す。
 *
 *   AC-10 ja/en/zh/ko/es/de の各言語で、BE の日本語 message を含む応答でも各言語の案内になる（キーの存在だけでなく解決結果で見る）
 *   AC-11 案内は打診の前後・所属者の有無のどれでも成り立つ文言（裁可した ja）で、存在しない「削除」の操作を案内しない
 */

const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const APPROVED_GUIDANCE_JA = '最後の管理者は退出・除名・ロール変更ができません。'
  + 'メンバー画面でオーナー委譲の状況を確認し、他のメンバーに引き継いでください。'
  + '他にメンバーがいない場合は、先に招待してください。'
/** BE の既定の日本語 message（RoleErrorCode.ROLE_004）。BE はロケールに依らずこれを返しうる。 */
const BE_MESSAGE = '最後の管理者を除名・変更できません'
const JAPANESE = /[\u3040-\u30ff\u3400-\u9fff]/
const KANA = /[\u3040-\u30ff]/

function flatten(node: unknown, prefix = '', out: Record<string, string> = {}): Record<string, string> {
  if (typeof node === 'string') {
    out[prefix] = node
  }
  else if (node && typeof node === 'object') {
    for (const [key, value] of Object.entries(node as Record<string, unknown>)) {
      flatten(value, prefix ? `${prefix}.${key}` : key, out)
    }
  }
  return out
}

function translator(locale: string) {
  const dict = flatten(JSON.parse(readFileSync(resolve(__dirname, '../locales', locale, 'common.json'), 'utf-8')))
  return { dict, tr: { t: (k: string) => dict[k] ?? k, te: (k: string) => k in dict } }
}

describe('resolveApiErrorMessage: 最後の管理者（ROLE_004）の案内（CMP-261004-1940）', () => {
  it.each(LOCALES)('AC-10: %s では BE の日本語 message があっても error.ROLE_004 の訳を返す', (locale) => {
    const { dict, tr } = translator(locale)
    const value = dict['error.ROLE_004']
    expect(typeof value, `${locale}/common.json error.ROLE_004`).toBe('string')
    expect(value!.trim()).not.toBe('')
    expect(resolveApiErrorMessage(tr, 'ROLE_004', BE_MESSAGE)).toBe(value)
    expect(resolveApiErrorMessage(tr, 'ROLE_004', BE_MESSAGE)).not.toBe(BE_MESSAGE)
    if (locale !== 'ja') expect(value, `${locale} に日本語を残さない`).not.toMatch(locale === 'zh' ? KANA : JAPANESE)
  })

  it('AC-11: ja の案内は裁可した文言そのもので、招待を案内し、存在しない削除の操作は案内しない', () => {
    const { dict } = translator('ja')
    expect(dict['error.ROLE_004']).toBe(APPROVED_GUIDANCE_JA)
    expect(dict['error.ROLE_004']).not.toContain('削除')
  })

  it('翻訳を優先するのは ROLE_004 だけ: 他の ROLE_ コード（ROLE_005）は従来どおり BE の message を返す', () => {
    const { tr } = translator('en')
    expect(resolveApiErrorMessage(tr, 'ROLE_005', '自分と同じかそれより上のロールのユーザーはブロックできません'))
      .toBe('自分と同じかそれより上のロールのユーザーはブロックできません')
  })
})
