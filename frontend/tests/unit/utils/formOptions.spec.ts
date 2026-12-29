import { describe, expect, it } from 'vitest'
import { parseOptionsJson, serializeOptions, validateOptions } from '~/utils/formOptions'

/** CMP-261226-0551: 選択肢の解釈と検査は BE の B14・D4（FormFieldOptions）と同じ規則。 */
describe('parseOptionsJson', () => {
  it('文字列だけの配列はそのまま返す（検査はしない）', () => {
    expect(parseOptionsJson('["A","B"]')).toEqual({ broken: false, options: ['A', 'B'] })
    expect(parseOptionsJson('["A"," A ",""]')).toEqual({ broken: false, options: ['A', ' A ', ''] })
    expect(parseOptionsJson('[]')).toEqual({ broken: false, options: [] })
  })

  it.each([null, undefined, '', '   '])('未設定（%j）は壊れていない0件', (json) => {
    expect(parseOptionsJson(json)).toEqual({ broken: false, options: [] })
  })

  it.each(['{', 'abc', '["A"] x', '{"a":"b"}', '"A"', '1', 'null', '[1,2]', '["A",null]', '[["A"]]'])(
    '壊れた形（%s）は例外を投げず broken', (json) => {
      expect(parseOptionsJson(json)).toEqual({ broken: true, options: [] })
    })
})

describe('validateOptions', () => {
  it('1件以上・空白でない・重複なしなら null', () => {
    expect(validateOptions(['A', 'a', 'B'])).toBeNull()
  })

  it('0件', () => {
    expect(validateOptions([])).toBe('empty')
  })

  it.each([[['']], [['A', '  ']], [['　']]])('空白だけ %j', (options) => {
    expect(validateOptions(options)).toBe('blank')
  })

  it('前後の空白を除いて重複', () => {
    expect(validateOptions(['A', ' A　'])).toBe('duplicate')
  })
})

describe('serializeOptions', () => {
  it('文字列配列を JSON にする（値は書き換えない）', () => {
    expect(serializeOptions(['A', ' B ', '"c"'])).toBe('["A"," B ","\\"c\\""]')
  })
})
