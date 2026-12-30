import { Linter } from 'eslint'
import tsParser from '@typescript-eslint/parser'
import { describe, expect, it } from 'vitest'
import { directDayjsTzRestriction } from '../../../eslint-rules/dayjs-tz-restriction.mjs'

const linter = new Linter()

function countViolations(code: string): number {
  const messages = linter.verify(code, [{
    languageOptions: { parser: tsParser },
    rules: { 'no-restricted-syntax': ['error', directDayjsTzRestriction] },
  }])
  const fatal = messages.find(message => message.fatal)
  if (fatal) throw new Error(fatal.message)
  return messages.length
}

describe('dayjs.tz の直接呼出し番人', () => {
  it('文字列とタイムゾーンを与える直接呼出しを拒否する', () => {
    expect(countViolations("dayjs.tz(value, 'America/Havana')")).toBe(1)
  })

  it('瞬間の投影と壁時計の共通部品は許す', () => {
    expect(countViolations("dayjs(value).tz('America/Havana')")).toBe(0)
    expect(countViolations("parseWallClockInTz(value, 'America/Havana')")).toBe(0)
    expect(countViolations("dayjs().tz('America/Havana')")).toBe(0)
  })
})
