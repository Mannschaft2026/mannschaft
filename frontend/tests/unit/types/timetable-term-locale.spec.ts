import { describe, expect, it } from 'vitest'
import ja from '../../../app/locales/ja/common.json'
import en from '../../../app/locales/en/common.json'
import zh from '../../../app/locales/zh/common.json'
import ko from '../../../app/locales/ko/common.json'
import es from '../../../app/locales/es/common.json'
import de from '../../../app/locales/de/common.json'

describe('学期名の重複エラーの翻訳', () => {
  it.each([
    ['ja', ja], ['en', en], ['zh', zh], ['ko', ko], ['es', es], ['de', de],
  ])('%s に名称重複の案内がある', (locale, messages) => {
    const message = messages.timetable.term_name_duplicate
    expect(message.trim(), locale).not.toBe('')
    expect(message).not.toBe('timetable.term_name_duplicate')
    if (locale !== 'ja') expect(message).not.toBe(ja.timetable.term_name_duplicate)
  })
})
