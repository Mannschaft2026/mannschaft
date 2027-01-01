/**
 * 陣 A4-7 T8a（CMP-261217-2355）: ID として受け付けるのは、半角数字と全角数字だけでできた文字列に限る。
 * 互換文字（丸数字・上付き・ローマ数字）を数字に読み替えない。
 */
import { describe, expect, it } from 'vitest'
import { parseIdText, toHalfWidthDigits } from '~/utils/digitText'
import { ID_CASES } from '../helpers/idCases'

describe('parseIdText', () => {
  it.each(ID_CASES)('%s（%j）', (_, text, expected) => {
    expect(parseIdText(text)).toBe(expected)
  })

  it('全角数字だけを置き換え、ほかの文字は変えない', () => {
    expect(toHalfWidthDigits('１２³①Ａ')).toBe('12³①Ａ')
  })
})
