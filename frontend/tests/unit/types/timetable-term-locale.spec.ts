import { describe, expect, it } from 'vitest'
import jaRaw from '../../../app/locales/ja/common.json?raw'
import enRaw from '../../../app/locales/en/common.json?raw'
import zhRaw from '../../../app/locales/zh/common.json?raw'
import koRaw from '../../../app/locales/ko/common.json?raw'
import esRaw from '../../../app/locales/es/common.json?raw'
import deRaw from '../../../app/locales/de/common.json?raw'

// Nuxt i18n のコンパイル前の辞書を比較対象にする。
const ja = JSON.parse(jaRaw) as typeof import('../../../app/locales/ja/common.json')
const en = JSON.parse(enRaw) as typeof import('../../../app/locales/en/common.json')
const zh = JSON.parse(zhRaw) as typeof import('../../../app/locales/zh/common.json')
const ko = JSON.parse(koRaw) as typeof import('../../../app/locales/ko/common.json')
const es = JSON.parse(esRaw) as typeof import('../../../app/locales/es/common.json')
const de = JSON.parse(deRaw) as typeof import('../../../app/locales/de/common.json')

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
