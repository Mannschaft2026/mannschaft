import { describe, expect, it } from 'vitest'
import { correctionContentLabel, UNCOUNTED_SHIFT_ADD_CONTENT } from './shiftBudgetCorrectionContent'

// CMP-260909-2152 実機の気付き: 締め後追加の摘要は操作した人の画面の言語で保存せず、コードで保存して表示側で訳す
describe('締め後訂正の摘要コード', () => {
  const t = (key: string) => `訳:${key}`

  it('摘要コードは画面の言語の文言に訳す', () => {
    expect(correctionContentLabel(UNCOUNTED_SHIFT_ADD_CONTENT, t)).toBe('訳:shiftBudget.correctionContent.UNCOUNTED_SHIFT_ADD')
  })

  it('利用者の自由記述の摘要はそのまま表示する', () => {
    expect(correctionContentLabel('4/25 の勤務の追加', t)).toBe('4/25 の勤務の追加')
  })

  it('摘要が無ければ空文字', () => {
    expect(correctionContentLabel(null, t)).toBe('')
    expect(correctionContentLabel(undefined, t)).toBe('')
  })
})
