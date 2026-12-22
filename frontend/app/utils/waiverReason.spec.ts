import { describe, expect, it } from 'vitest'
import { stripWaiverReason } from './waiverReason'

describe('免除理由の前後空白', () => {
  it('Javaの制御空白とUnicode空白は前後のみ除き、内部の改行を保つ', () => {
    expect(stripWaiverReason('\u001c\t\u3000a\nb\r\u001f')).toBe('a\nb')
  })
  it('Javaが空白としないNBSP類を除かず、補助文字はcode pointで数えられる', () => {
    const value = '\u00a0' + '😀'.repeat(148) + '\u202f'
    expect(stripWaiverReason(value)).toBe(value)
    expect(Array.from(stripWaiverReason(value))).toHaveLength(150)
  })
})
