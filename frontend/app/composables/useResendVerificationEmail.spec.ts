import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useResendVerificationEmail } from './useResendVerificationEmail'

/**
 * CMP-261119-0131 / CMP-261105-0347: 確認メール再送の共通ロジック。
 *   AC-2a: 画面から再送 API を呼べる（body に email）
 *   AC-2b: 応答は存在有無で変わらない中立の文言。連打はクールダウンで抑止し、BE のレート制限文言も出す
 */
const mocks = vi.hoisted(() => ({
  resendVerificationEmail: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
}))
mockNuxtImport('useAuthApi', () => () => ({ resendVerificationEmail: mocks.resendVerificationEmail }))
mockNuxtImport('useNotification', () => () => ({ success: mocks.success, error: mocks.error }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

describe('useResendVerificationEmail', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.clearAllMocks()
    mocks.resendVerificationEmail.mockResolvedValue({})
  })
  afterEach(() => vi.useRealTimers())

  it('AC-2a: 再送すると API を呼び、中立の成功通知を出す', async () => {
    const r = useResendVerificationEmail()
    await r.resend('a@example.test')
    expect(mocks.resendVerificationEmail).toHaveBeenCalledWith('a@example.test')
    expect(mocks.success).toHaveBeenCalledWith('auth.verify_email.resend_success')
  })

  it('AC-2a: 空のメールアドレスでは API を呼ばない', async () => {
    const r = useResendVerificationEmail()
    await r.resend('   ')
    expect(mocks.resendVerificationEmail).not.toHaveBeenCalled()
  })

  it('AC-2b: 成功後 60 秒は再送できず（連打ガード）、経過後は再送できる', async () => {
    const r = useResendVerificationEmail()
    await r.resend('a@example.test')
    expect(r.cooldownSeconds.value).toBe(60)
    await r.resend('a@example.test')
    expect(mocks.resendVerificationEmail).toHaveBeenCalledTimes(1)
    vi.advanceTimersByTime(60_000)
    expect(r.cooldownSeconds.value).toBe(0)
    await r.resend('a@example.test')
    expect(mocks.resendVerificationEmail).toHaveBeenCalledTimes(2)
  })

  it('AC-2b: BE のレート制限メッセージを出し、クールダウンに入る', async () => {
    mocks.resendVerificationEmail.mockRejectedValue({ data: { error: { code: 'AUTH_006', message: 'cooldown (BE)' } } })
    const r = useResendVerificationEmail()
    await r.resend('a@example.test')
    expect(mocks.error).toHaveBeenCalledWith('auth.verify_email.resend_failed_title', 'cooldown (BE)')
    expect(r.cooldownSeconds.value).toBeGreaterThan(0)
  })

  it('メッセージの無い失敗（通信断）は既定文言で、クールダウンには入らない', async () => {
    mocks.resendVerificationEmail.mockRejectedValue(new Error('network'))
    const r = useResendVerificationEmail()
    await r.resend('a@example.test')
    expect(mocks.error).toHaveBeenCalledWith('auth.verify_email.resend_failed_title', 'auth.verify_email.resend_failed_message')
    expect(r.cooldownSeconds.value).toBe(0)
  })
})
