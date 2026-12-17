// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useAuthApi } from './useAuthApi'

const mocks = vi.hoisted(() => ({ api: vi.fn() }))
vi.mock('./useApi', () => ({ useApi: () => (mocks.api) }))

beforeEach(() => vi.clearAllMocks())

describe('useAuthApi OAuth ログインのHTTP契約（CMP-261012-0911 AC-17）', () => {
  it('認可コードは BE の @RequestParam 契約どおりクエリ（?code=）で送り、本文では送らない', async () => {
    await useAuthApi().loginWithOAuth('google', { code: 'auth-code/with+chars', state: 'st-1' })

    // state（CMP-261121-1332）も同じくクエリで送る。Cookie 側はブラウザが自動で付ける
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/auth/oauth/google', {
      method: 'POST', query: { code: 'auth-code/with+chars', state: 'st-1' },
    })
  })
})

describe('useAuthApi 確認メール再送のHTTP契約（CMP-261119-0131）', () => {
  it('email は BE の契約どおり body で送り、クエリには載せない', async () => {
    await useAuthApi().resendVerificationEmail('a+b@example.com')

    expect(mocks.api).toHaveBeenCalledWith('/api/v1/auth/verify-email/resend', {
      method: 'POST', body: { email: 'a+b@example.com' },
    })
  })
})

describe('useAuthApi パスキー開始のHTTP契約', () => {
  it('POSTのqueryへemailを渡す', async () => {
    await useAuthApi().beginWebAuthnLogin('member+passkey@example.com')

    expect(mocks.api).toHaveBeenCalledWith('/api/v1/auth/webauthn/login/begin', {
      method: 'POST', query: { email: 'member+passkey@example.com' },
    })
  })
})
