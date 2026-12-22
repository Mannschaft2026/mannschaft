// @vitest-environment happy-dom
// CMP-261201-2347 A4-4: STOMP の FEATURE_DISABLED は再接続を止めたうえで、権限なし（FORBIDDEN）と区別して通知する。
import { describe, expect, it, vi } from 'vitest'
import { handleStompErrorFrame, isFeatureDisabledRejection, isPermanentRejection } from './stompAuth'

vi.mock('~/composables/useApi', () => ({
  performTokenRefresh: vi.fn(),
  handleAuthFailureLogout: vi.fn(),
}))

const frame = (code: string) => ({ headers: { 'x-error-code': code } })
const recovery = { recover: vi.fn() }

describe('STOMP FEATURE_DISABLED の分離', () => {
  it('FEATURE_DISABLED は onDenied にコード付きで渡り、isFeatureDisabledRejection が true', () => {
    const onDenied = vi.fn()
    const result = handleStompErrorFrame(frame('FEATURE_DISABLED'), recovery, { onDenied, onUnauthenticated: vi.fn() })
    expect(result).toBeNull()
    expect(onDenied).toHaveBeenCalledWith('FEATURE_DISABLED')
    expect(isFeatureDisabledRejection('FEATURE_DISABLED')).toBe(true)
    expect(isPermanentRejection('FEATURE_DISABLED')).toBe(true)
  })
  it('FORBIDDEN は閉鎖扱いにならない', () => {
    const onDenied = vi.fn()
    handleStompErrorFrame(frame('FORBIDDEN'), recovery, { onDenied, onUnauthenticated: vi.fn() })
    expect(onDenied).toHaveBeenCalledWith('FORBIDDEN')
    expect(isFeatureDisabledRejection('FORBIDDEN')).toBe(false)
  })
})
