// CMP-261201-2347 A4-4: FEATURE_GATE_001 は BE の message より i18n の「提供していません」文言を優先し、権限拒否文言と分ける。
import { describe, expect, it } from 'vitest'
import { resolveApiErrorMessage } from '~/utils/resolveApiErrorMessage'

const dict: Record<string, string> = {
  'error.featureDisabled': 'この機能は現在提供していません',
  'error.COMMON_002': 'この操作を行う権限がありません',
  'error.unknown': 'エラーが発生しました',
}
const tr = { t: (k: string) => dict[k] ?? k, te: (k: string) => k in dict }

describe('resolveApiErrorMessage: 機能の閉鎖', () => {
  it('FEATURE_GATE_001 は BE message があっても error.featureDisabled を返す', () => {
    expect(resolveApiErrorMessage(tr, 'FEATURE_GATE_001', 'この機能は利用できません')).toBe(dict['error.featureDisabled'])
  })
  it('権限拒否 COMMON_002 は権限なし文言のまま（閉鎖文言にならない）', () => {
    expect(resolveApiErrorMessage(tr, 'COMMON_002')).toBe(dict['error.COMMON_002'])
    expect(resolveApiErrorMessage(tr, 'COMMON_002')).not.toBe(dict['error.featureDisabled'])
  })
})
