// CMP-261201-2347 A4-4: 範囲外機能の閉鎖（FEATURE_GATE_001）を権限拒否（forbidden）と分類で区別する。
import { describe, expect, it } from 'vitest'
import {
  classifyLoadError,
  isFeatureDisabledError,
  isScopeNotFound,
} from '~/utils/loadError'

const forbiddenWith = (code?: string) => ({
  statusCode: 403,
  data: code === undefined ? undefined : { error: { code } },
})

describe('classifyLoadError: 機能の閉鎖と権限拒否の区別', () => {
  it('403 + FEATURE_GATE_001 は featureDisabled', () => {
    expect(classifyLoadError(forbiddenWith('FEATURE_GATE_001'))).toBe('featureDisabled')
  })
  it('他のエラーコードの 403 は従来どおり forbidden', () => {
    expect(classifyLoadError(forbiddenWith('COMMON_002'))).toBe('forbidden')
  })
  it('コードの無い 403 は forbidden', () => {
    expect(classifyLoadError(forbiddenWith())).toBe('forbidden')
  })
  it('403 以外のステータスに FEATURE_GATE_001 が付いても featureDisabled にしない', () => {
    expect(classifyLoadError({ statusCode: 404, data: { error: { code: 'FEATURE_GATE_001' } } })).toBe('notFoundOrForbidden')
  })
  it('isFeatureDisabledError は 403 + FEATURE_GATE_001 だけ true', () => {
    expect(isFeatureDisabledError(forbiddenWith('FEATURE_GATE_001'))).toBe(true)
    expect(isFeatureDisabledError(forbiddenWith('COMMON_002'))).toBe(false)
    expect(isFeatureDisabledError({ statusCode: 500, data: { error: { code: 'FEATURE_GATE_001' } } })).toBe(false)
  })
  it('閉鎖の 403 は「見つかりません」にせず共通の閉鎖表示へ流す（isScopeNotFound=false）', () => {
    expect(isScopeNotFound(forbiddenWith('FEATURE_GATE_001'))).toBe(false)
  })
  it('権限拒否の 403・404 は従来どおり isScopeNotFound=true、5xx は false', () => {
    expect(isScopeNotFound(forbiddenWith('COMMON_002'))).toBe(true)
    expect(isScopeNotFound(forbiddenWith())).toBe(true)
    expect(isScopeNotFound({ statusCode: 404 })).toBe(true)
    expect(isScopeNotFound({ statusCode: 500 })).toBe(false)
  })
})
