// @vitest-environment happy-dom
import { PasskeyLoginError } from '~/composables/useWebAuthnLogin'
import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { mount } from '@vue/test-utils'
import PrimeVue from 'primevue/config'
import { setActivePinia, createPinia } from 'pinia'
import { nextTick } from 'vue'

/**
 * pages/login.vue のログイン失敗時エラー出し分け UT。
 *
 * 背景:
 *   ブルートフォース対策（5回失敗で30分ロック）で backend は AuthErrorCode を
 *   { error: { code, message } } 形式で返す。FE はかつて全エラーを汎用文言に
 *   握りつぶしていたため、ロックの事実がユーザーに伝わらなかった。
 *
 * 検証観点:
 *   LOGIN-001: AUTH_003（アカウントロック）→ ロック専用文言キーで notification.error
 *   LOGIN-002: AUTH_002（メール未確認）→ メール未確認文言キーで notification.error
 *   LOGIN-003: AUTH_001（既定）→ 汎用「メール/パスワード不一致」文言キーで notification.error
 *   LOGIN-004: code 無し（ネットワーク断等）→ 既定の汎用文言にフォールバック
 *
 * 検証は「どの i18n キーで通知したか」で行う（実訳文は環境ロケールに依存するため）。
 * そのため useI18n をキーをそのまま返すスタブに差し替える。
 */

const { mockPasskeyLogin, mockSetTokens, mockSetUser, mockSyncSettings, mockServerLogout, mockApplyLocale, mockNavigate, mockArmProactiveRefresh } = vi.hoisted(() => ({
  mockPasskeyLogin: vi.fn(),
  mockSetTokens: vi.fn(),
  mockSetUser: vi.fn(),
  mockSyncSettings: vi.fn(),
  mockServerLogout: vi.fn(),
  mockApplyLocale: vi.fn(),
  mockNavigate: vi.fn(),
  mockArmProactiveRefresh: vi.fn(),
}))
const authState = vi.hoisted(() => ({ isSystemAdmin: false }))
mockNuxtImport('useWebAuthnLogin', () => () => ({
  loginWithPasskey: mockPasskeyLogin,
  prefetchPasskeyLogin: vi.fn(),
}))
mockNuxtImport('navigateTo', () => mockNavigate)
mockNuxtImport('useServerHead', () => () => {})
mockNuxtImport('useRuntimeConfig', () => () => ({ public: {} }))
mockNuxtImport('readPrefilledInputValue', () => () => '')

const mockApi = vi.fn()
vi.mock('~/composables/useApi', () => ({
  useApi: () => mockApi,
  armProactiveRefresh: mockArmProactiveRefresh,
}))

const mockNotifyError = vi.fn()
const mockNotifySuccess = vi.fn()
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({
    error: mockNotifyError,
    success: mockNotifySuccess,
    info: vi.fn(),
    warn: vi.fn(),
    showError: mockNotifyError,
    showSuccess: mockNotifySuccess,
    showInfo: vi.fn(),
    showWarn: vi.fn(),
  }),
}))

vi.mock('~/composables/useLocale', () => ({
  useLocale: () => ({
    applyAccountLocale: mockApplyLocale,
  }),
}))

vi.mock('~/stores/useAuthStore', () => ({
  // app/plugins/auth.client.ts が mount 毎に loadFromStorage() を呼ぶため必須（#2609 是正）。
  useAuthStore: () => ({
    setTokens: mockSetTokens,
    setUser: mockSetUser,
    syncAccountSettings: mockSyncSettings,
    serverLogout: mockServerLogout,
    get isSystemAdmin() { return authState.isSystemAdmin },
    isAuthenticated: false,
    loadFromStorage: vi.fn(),
  }),
}))

// i18n は実インスタンスを使うと環境ロケール（happy-dom の navigator.language = en）に
// 解決され、検証対象が訳文になってしまう。キーをそのまま返すスタブへ差し替えて
// 「どのキーで通知したか」を検証できるようにする。
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const routeState = { path: '/login', params: {} as Record<string, string>, query: {} as Record<string, string> }
mockNuxtImport('useRoute', () => () => routeState)


const LoginPage = (await import('~/pages/login.vue')).default

async function flush(times = 3): Promise<void> {
  for (let i = 0; i < times; i++) await nextTick()
}

const mountLogin = (attachTo?: HTMLElement) => mount(LoginPage, {
  attachTo,
  global: {
    plugins: [PrimeVue],
    mocks: { $t: (key: string) => key },
    stubs: { NuxtLink: { template: '<a><slot /></a>' } },
  },
})

type Wrapper = ReturnType<typeof mountLogin>

async function submit(wrapper: Wrapper): Promise<void> {
  await wrapper.find('form').trigger('submit')
  await flush()
}

beforeEach(() => {
  setActivePinia(createPinia())
  mockApi.mockReset()
  mockNotifyError.mockReset()
  mockNotifySuccess.mockReset()
  routeState.query = {}
  authState.isSystemAdmin = false
  mockPasskeyLogin.mockReset()
  mockSetTokens.mockReset()
  mockSetUser.mockReset()
  mockSyncSettings.mockReset()
  mockServerLogout.mockReset()
  mockApplyLocale.mockReset()
  mockNavigate.mockReset()
  mockArmProactiveRefresh.mockReset()
})

describe('pages/login.vue ログイン失敗時のエラー出し分け', () => {
  it('LOGIN-001: AUTH_003 → アカウントロック専用文言で notification.error', async () => {
    mockApi.mockRejectedValue({ data: { error: { code: 'AUTH_003', message: 'locked' } } })
    const wrapper = mountLogin()
    await submit(wrapper)

    expect(mockNotifyError).toHaveBeenCalledTimes(1)
    expect(mockNotifyError).toHaveBeenCalledWith(
      'auth.login.account_locked',
      'auth.login.account_locked_detail',
    )
  })

  it('LOGIN-002: AUTH_002 → メール未確認文言で notification.error', async () => {
    mockApi.mockRejectedValue({ data: { error: { code: 'AUTH_002' } } })
    const wrapper = mountLogin()
    await submit(wrapper)

    expect(mockNotifyError).toHaveBeenCalledWith(
      'auth.login.email_not_verified',
      'auth.login.email_not_verified_detail',
    )
  })

  it('CMP-261105-0347 AC-2a: AUTH_002 のとき画面内に再送ボタンが出て、押すと入力済みメールで再送 API を呼ぶ', async () => {
    mockApi.mockRejectedValueOnce({ data: { error: { code: 'AUTH_002' } } })
    const wrapper = mountLogin()
    expect(wrapper.find('[data-resend-verification]').exists()).toBe(false)
    await wrapper.find('#email').setValue('unverified@example.test')
    await submit(wrapper)

    expect(wrapper.find('[data-resend-verification]').exists()).toBe(true)
    mockApi.mockResolvedValueOnce({})
    await wrapper.find('[data-resend-verification-button]').trigger('click')
    await flush()

    expect(mockApi).toHaveBeenLastCalledWith('/api/v1/auth/verify-email/resend', {
      method: 'POST', body: { email: 'unverified@example.test' },
    })
    expect(mockNotifySuccess).toHaveBeenCalledWith('auth.verify_email.resend_success')
  })

  it('CMP-261105-0347: AUTH_001（パスワード不一致）では再送ボタンを出さない', async () => {
    mockApi.mockRejectedValue({ data: { error: { code: 'AUTH_001' } } })
    const wrapper = mountLogin()
    await submit(wrapper)

    expect(wrapper.find('[data-resend-verification]').exists()).toBe(false)
  })

  it('LOGIN-003: AUTH_001（既定）→ 汎用「メール/パスワード不一致」文言で notification.error', async () => {
    mockApi.mockRejectedValue({ data: { error: { code: 'AUTH_001' } } })
    const wrapper = mountLogin()
    await submit(wrapper)

    expect(mockNotifyError).toHaveBeenCalledWith(
      'auth.login.failed',
      'auth.login.invalid_credentials',
    )
  })

  it('LOGIN-004: code 無し（ネットワーク断等）→ 既定の汎用文言にフォールバック', async () => {
    mockApi.mockRejectedValue(new Error('Network error'))
    const wrapper = mountLogin()
    await submit(wrapper)

    expect(mockNotifyError).toHaveBeenCalledWith(
      'auth.login.failed',
      'auth.login.invalid_credentials',
    )
  })
})

const mountedPages: Wrapper[] = []
afterEach(() => {
  for (const wrapper of mountedPages) wrapper.unmount()
  mountedPages.length = 0
})

async function mountPasskeyPage(): Promise<Wrapper> {
  const wrapper = mountLogin(document.body)
  mountedPages.push(wrapper)
  await wrapper.find('#email').setValue('member@example.com')
  return wrapper
}

const tokenResponse = { accessToken: 'access', refreshToken: 'refresh', tokenType: 'Bearer', expiresIn: 900 }
const profile = {
  id: 42, email: 'member@example.com', lastName: 'Test', firstName: 'Member',
  avatarUrl: null, systemRole: null, locale: 'ja', timezone: 'Asia/Tokyo', status: 'ACTIVE',
}

describe('pages/login.vue パスキーでログイン', () => {
  it('空フォームでもGoogle URL取得を開始しパスワード認証を送信しない', async () => {
    mockApi.mockResolvedValue({ data: { authUrl: '#google-start' } })
    const wrapper = await mountPasskeyPage()
    await wrapper.find('#email').setValue('')
    const google = wrapper.findAll('button').find(button => button.find('.pi-google').exists())!

    await google.trigger('click')
    await flush()

    expect(mockApi).toHaveBeenCalledOnce()
    expect(mockApi).toHaveBeenCalledWith('/api/v1/auth/oauth/google/auth-url')
    expect(mockPasskeyLogin).not.toHaveBeenCalled()
    expect(mockSetTokens).not.toHaveBeenCalled()
  })

  it('メールとパスワード、パスキー、Googleの順に表示する', async () => {
    const wrapper = await mountPasskeyPage()
    const elements = Array.from(wrapper.element.querySelectorAll('input, button'))
    const index = (selector: string) => elements.indexOf(wrapper.element.querySelector(selector)!)

    expect(index('#email')).toBeLessThan(index('#password'))
    expect(index('[data-login-submit]')).toBeLessThan(index('[data-passkey-login]'))
    const google = wrapper.findAll('button').find(button => button.find('.pi-google').exists())!
    expect(index('[data-passkey-login]')).toBeLessThan(elements.indexOf(google.element))
    expect(wrapper.find('[data-passkey-login] .pi-key').exists()).toBe(true)
  })

  it('パスワード未入力で署名を完了しプロフィールと設定を同期してredirectへ遷移する', async () => {
    mockPasskeyLogin.mockResolvedValue(tokenResponse)
    mockApi.mockResolvedValue({ data: profile })
    routeState.query = { redirect: '/my/profile' }
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush(8)

    expect(mockPasskeyLogin).toHaveBeenCalledWith('member@example.com')
    expect(mockSetTokens).toHaveBeenCalledWith('access', 'refresh')
    expect(mockSetUser).toHaveBeenCalledWith(expect.objectContaining({ id: 42, locale: 'ja' }))
    expect(mockApplyLocale).toHaveBeenCalledWith('ja')
    expect(mockSyncSettings).toHaveBeenCalledOnce()
    expect(mockNavigate).toHaveBeenCalledWith('/my/profile')
    expect(mockApi).not.toHaveBeenCalledWith('/api/v1/auth/login', expect.anything())
  })

  it('プロフィールの管理者ロールをストアへ反映して管理画面へ遷移する', async () => {
    mockPasskeyLogin.mockResolvedValue(tokenResponse)
    mockApi.mockResolvedValue({ data: { ...profile, systemRole: 'SYSTEM_ADMIN' } })
    mockSetUser.mockImplementation((user: { systemRole?: string }) => {
      authState.isSystemAdmin = user.systemRole === 'SYSTEM_ADMIN'
    })
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush(8)

    expect(mockSetUser).toHaveBeenCalledWith(expect.objectContaining({ systemRole: 'SYSTEM_ADMIN' }))
    expect(mockNavigate).toHaveBeenCalledWith('/system-admin')
  })

  it('メール未入力でもパスキーでログインできる', async () => {
    mockPasskeyLogin.mockResolvedValue(tokenResponse)
    mockApi.mockResolvedValue({ data: profile })
    const wrapper = await mountPasskeyPage()
    await wrapper.find('#email').setValue('')

    await wrapper.find('[data-passkey-login]').trigger('click')

    await flush(8)
    expect(mockPasskeyLogin).toHaveBeenCalledExactlyOnceWith(undefined)
    expect(mockSetTokens).toHaveBeenCalledWith('access', 'refresh')
    expect(mockApi).not.toHaveBeenCalledWith('/api/v1/auth/login', expect.anything())
  })

  it('キャンセル後は通知せず操作できる状態へ戻る', async () => {
    mockPasskeyLogin.mockResolvedValue(null)
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush()

    expect(mockNotifyError).not.toHaveBeenCalled()
    expect(mockSetTokens).not.toHaveBeenCalled()
    expect(wrapper.find('[data-passkey-login]').attributes('disabled')).toBeUndefined()
  })

  it('未登録ではパスキー専用案内を表示する', async () => {
    mockPasskeyLogin.mockRejectedValue(new PasskeyLoginError('unregistered'))
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush()

    expect(mockNotifyError).toHaveBeenCalledWith('auth.login.failed', 'auth.login.passkey_unregistered')
    expect(mockSetTokens).not.toHaveBeenCalled()
  })

  it('通信・検証失敗をパスキー専用案内で表示する', async () => {
    mockPasskeyLogin.mockRejectedValue(new Error('network'))
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush()

    expect(mockNotifyError).toHaveBeenCalledWith('auth.login.failed', 'auth.login.passkey_failed')
  })

  it('認証中はパスキー二重実行とパスワードログインを開始しない', async () => {
    let finish: (value: null) => void = () => {}
    mockPasskeyLogin.mockReturnValue(new Promise<null>(resolve => { finish = resolve }))
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await wrapper.find('[data-passkey-login]').trigger('click')
    await wrapper.find('form').trigger('submit')

    expect(mockPasskeyLogin).toHaveBeenCalledOnce()
    expect(mockApi).not.toHaveBeenCalled()
    expect(wrapper.find('[data-login-submit]').attributes('disabled')).toBeDefined()
    finish(null)
    await flush()
  })

  // CMP-261123-1124 AC1/AC7: 旧版は「setUser を呼ばない」前提だったが、それが /login 差し戻しの原因だった。
  // 同意待ちも認証済みとして本人（status 付き）を保存し、設定同期（BE ゲートで AUTH_070）はしない。
  it('AC1: 保護者同意待ちでは status 付きで本人を保存し、設定同期をせず専用ページへ遷移する', async () => {
    mockPasskeyLogin.mockResolvedValue(tokenResponse)
    mockApi.mockResolvedValue({ data: { ...profile, status: 'PENDING_PARENTAL_CONSENT' } })
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush(8)

    expect(mockSetUser).toHaveBeenCalledWith(expect.objectContaining({ id: 42, status: 'PENDING_PARENTAL_CONSENT' }))
    expect(mockSyncSettings).not.toHaveBeenCalled()
    expect(mockNavigate).toHaveBeenCalledWith('/parental-consent/pending')
  })

  it('プロフィール取得失敗ではセッションを解除し成功遷移しない', async () => {
    mockPasskeyLogin.mockResolvedValue(tokenResponse)
    mockApi.mockRejectedValue(new Error('profile unavailable'))
    routeState.query = { redirect: '/my/profile' }
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush(8)

    expect(mockServerLogout).toHaveBeenCalledOnce()
    expect(mockArmProactiveRefresh).not.toHaveBeenCalled()
    expect(mockNavigate).toHaveBeenCalledWith({ path: '/login', query: { redirect: '/my/profile' } }, { replace: true })
    expect(mockSyncSettings).not.toHaveBeenCalled()
    expect(mockNotifyError).toHaveBeenCalledWith('auth.login.failed', 'auth.login.passkey_profile_failed')
  })
})

describe('pages/login.vue パスワード成功経路の回帰', () => {
  const result = { ...tokenResponse, userId: 42, fullName: 'Test Member', email: profile.email }

  it('共通成功処理でプロフィールと設定を同期し復活案内へ遷移する', async () => {
    mockApi.mockResolvedValueOnce({ data: { ...result, reactivated: true } }).mockResolvedValueOnce({ data: profile })
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockSetTokens).toHaveBeenCalledWith('access', 'refresh')
    expect(mockApplyLocale).toHaveBeenCalledWith('ja')
    expect(mockSyncSettings).toHaveBeenCalledOnce()
    expect(mockNavigate).toHaveBeenCalledWith('/account-restore')
  })

  it('パスワード成功後のプロフィール失敗では既存の基本情報フォールバックを維持する', async () => {
    mockApi.mockResolvedValueOnce({ data: result }).mockRejectedValueOnce(new Error('profile'))
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockSetUser).toHaveBeenCalledWith({ id: 42, email: profile.email, fullName: 'Test Member', profileImageUrl: null })
    expect(mockServerLogout).not.toHaveBeenCalled()
    expect(mockNavigate).toHaveBeenCalledWith('/dashboard')
  })

  it('MFA要求時はトークンを保存せず検証画面へ遷移する', async () => {
    mockApi.mockResolvedValue({ data: { mfaRequired: true, mfaSessionToken: 'mfa-session' } })
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush()

    expect(mockSetTokens).not.toHaveBeenCalled()
    expect(mockNavigate).toHaveBeenCalledWith('/2fa-verify?session=mfa-session')
  })
})

describe('pages/login.vue 本人復元後の先回り更新', () => {
  const result = { ...tokenResponse, userId: 42, fullName: 'Test Member', email: profile.email }

  it.each(['password', 'passkey'] as const)('%s成功は本人とlocaleの復元後だけタイマーを武装する', async (method) => {
    let finishUser: () => void = () => {}
    let finishLocale: () => void = () => {}
    mockSetUser.mockReturnValue(new Promise<void>(resolve => { finishUser = resolve }))
    mockApplyLocale.mockReturnValue(new Promise<void>(resolve => { finishLocale = resolve }))
    if (method === 'password')
      mockApi.mockResolvedValueOnce({ data: result }).mockResolvedValueOnce({ data: profile })
    else {
      mockPasskeyLogin.mockResolvedValue(tokenResponse)
      mockApi.mockResolvedValue({ data: profile })
    }
    const wrapper = await mountPasskeyPage()
    try {
      if (method === 'password') await submit(wrapper)
      else await wrapper.find('[data-passkey-login]').trigger('click')
      await flush(8)
      expect(mockSetUser).toHaveBeenCalledOnce()
      expect(mockArmProactiveRefresh).not.toHaveBeenCalled()
      finishUser()
      await flush(8)
      expect(mockApplyLocale).toHaveBeenCalledWith('ja')
      expect(mockArmProactiveRefresh).not.toHaveBeenCalled()
      finishLocale()
      await flush(8)
      expect(mockArmProactiveRefresh).toHaveBeenCalledOnce()
      expect(mockNavigate).toHaveBeenCalledWith('/dashboard')
    } finally {
      finishUser()
      finishLocale()
      await flush(8)
    }
  })

  it('passwordのプロフィール失敗でも基本本人の復元完了までタイマーを武装しない', async () => {
    let finishUser: () => void = () => {}
    mockSetUser.mockReturnValue(new Promise<void>(resolve => { finishUser = resolve }))
    mockApi.mockResolvedValueOnce({ data: result }).mockRejectedValueOnce(new Error('profile'))
    const wrapper = await mountPasskeyPage()
    try {
      await submit(wrapper)
      await flush(8)
      expect(mockSetUser).toHaveBeenCalledWith({ id: 42, email: profile.email, fullName: 'Test Member', profileImageUrl: null })
      expect(mockArmProactiveRefresh).not.toHaveBeenCalled()
      finishUser()
      await flush(8)
      expect(mockArmProactiveRefresh).toHaveBeenCalledOnce()
      expect(mockApplyLocale).not.toHaveBeenCalled()
      expect(mockServerLogout).not.toHaveBeenCalled()
      expect(mockNavigate).toHaveBeenCalledWith('/dashboard')
    } finally {
      finishUser()
      await flush(8)
    }
  })
})

/**
 * CMP-261123-1124 試練（red 先行）: 同意待ちの未成年のログイン後遷移。
 * - AC1: パスワード / パスキーのどちらでも pending に着く。redirect クエリでも迂回できない
 * - AC3: プロフィール取得失敗時の基本情報フォールバックが、同意待ち（JWT ppc=true）を通常ユーザー扱いしない
 * - AC7: 一般ユーザーの redirect 付き遷移は変えない
 */
function jwtWith(payload: Record<string, unknown>): string {
  const b64url = (o: unknown) => btoa(JSON.stringify(o)).replace(/=+$/, '').replace(/\+/g, '-').replace(/\//g, '_')
  return `${b64url({ alg: 'HS256', typ: 'JWT' })}.${b64url(payload)}.signature`
}

describe('pages/login.vue 保護者同意待ち（CMP-261123-1124）', () => {
  const pendingProfile = { ...profile, status: 'PENDING_PARENTAL_CONSENT' }
  const passwordResult = { ...tokenResponse, userId: 42, fullName: 'Test Member', email: profile.email }

  it('AC1: パスワードログインで同意待ちなら status 付きで本人を保存し pending へ遷移する', async () => {
    mockApi.mockResolvedValueOnce({ data: passwordResult }).mockResolvedValueOnce({ data: pendingProfile })
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockSetUser).toHaveBeenCalledWith(expect.objectContaining({ id: 42, status: 'PENDING_PARENTAL_CONSENT' }))
    expect(mockSyncSettings).not.toHaveBeenCalled()
    expect(mockNavigate).toHaveBeenCalledWith('/parental-consent/pending')
    expect(mockNavigate).not.toHaveBeenCalledWith('/dashboard')
  })

  it.each(['/dashboard', '/my/profile', '/parental-consent/manage'])(
    'AC1: redirect=%s 指定でも同意待ちは pending へ着く（迂回できない）',
    async (redirect) => {
      routeState.query = { redirect }
      mockApi.mockResolvedValueOnce({ data: passwordResult }).mockResolvedValueOnce({ data: pendingProfile })
      const wrapper = await mountPasskeyPage()

      await submit(wrapper)
      await flush(8)

      expect(mockNavigate).toHaveBeenCalledWith('/parental-consent/pending')
      expect(mockNavigate).not.toHaveBeenCalledWith(redirect)
    },
  )

  it('AC1: パスキーで redirect 指定でも同意待ちは pending へ着く', async () => {
    routeState.query = { redirect: '/my/profile' }
    mockPasskeyLogin.mockResolvedValue(tokenResponse)
    mockApi.mockResolvedValue({ data: pendingProfile })
    const wrapper = await mountPasskeyPage()

    await wrapper.find('[data-passkey-login]').trigger('click')
    await flush(8)

    expect(mockNavigate).toHaveBeenCalledWith('/parental-consent/pending')
    expect(mockNavigate).not.toHaveBeenCalledWith('/my/profile')
  })

  it('AC3: プロフィール取得失敗のフォールバックでも、トークンが同意待ち（ppc=true）なら通常ユーザー扱いしない', async () => {
    const ppcToken = jwtWith({ sub: '42', ppc: true, exp: Math.floor(Date.now() / 1000) + 900 })
    mockApi
      .mockResolvedValueOnce({ data: { ...passwordResult, accessToken: ppcToken } })
      .mockRejectedValueOnce(new Error('profile'))
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    // 通常ユーザーとして本人を保存しない（保存するなら同意待ちの status を付ける）
    for (const [user] of mockSetUser.mock.calls) {
      expect(user).toEqual(expect.objectContaining({ status: 'PENDING_PARENTAL_CONSENT' }))
    }
    expect(mockSyncSettings).not.toHaveBeenCalled()
    expect(mockNavigate).not.toHaveBeenCalledWith('/dashboard')
    expect(mockNavigate).toHaveBeenCalledWith('/parental-consent/pending')
  })

  it('AC7: ppc=false のトークンでのフォールバックは従来どおり基本情報で /dashboard へ', async () => {
    const activeToken = jwtWith({ sub: '42', ppc: false, exp: Math.floor(Date.now() / 1000) + 900 })
    mockApi
      .mockResolvedValueOnce({ data: { ...passwordResult, accessToken: activeToken } })
      .mockRejectedValueOnce(new Error('profile'))
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockSetUser).toHaveBeenCalledWith(expect.objectContaining({ id: 42 }))
    expect(mockSetUser).not.toHaveBeenCalledWith(expect.objectContaining({ status: 'PENDING_PARENTAL_CONSENT' }))
    expect(mockNavigate).toHaveBeenCalledWith('/dashboard')
  })

  it('AC7: 一般ユーザー（ACTIVE）の redirect 付きパスワードログインは従来どおり redirect 先へ', async () => {
    routeState.query = { redirect: '/my/profile' }
    mockApi.mockResolvedValueOnce({ data: passwordResult }).mockResolvedValueOnce({ data: profile })
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockSyncSettings).toHaveBeenCalledOnce()
    expect(mockNavigate).toHaveBeenCalledWith('/my/profile')
    expect(mockNavigate).not.toHaveBeenCalledWith('/parental-consent/pending')
  })
})

/**
 * CMP-261123-1124 ALIC-1: 新規保護者が メール内リンク→登録→メール確認→ログイン した場合、redirect クエリは失われているが、
 * 承認画面で保存した token から承認画面（token 付き）へ戻る。保存は一度きりで、redirect クエリがあればそちらを優先する。
 */
describe('pages/login.vue 保護者の承認画面への復帰（CMP-261123-1124 ALIC-1）', () => {
  const passwordResult = { ...tokenResponse, userId: 42, fullName: 'Test Member', email: profile.email }

  beforeEach(() => {
    localStorage.clear()
    routeState.query = {}
  })

  it('redirect が無くても、保存済み token の承認画面へ戻り、保存は破棄される', async () => {
    localStorage.setItem('parentalConsentReturn', JSON.stringify({ token: 'tok-9', savedAt: Date.now() }))
    mockApi.mockResolvedValueOnce({ data: passwordResult }).mockResolvedValueOnce({ data: profile })
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockNavigate).toHaveBeenCalledWith('/parental-consent/approve?token=tok-9')
    expect(localStorage.getItem('parentalConsentReturn')).toBeNull()
  })

  it('redirect クエリがあればそちらを優先する（保存は破棄）', async () => {
    localStorage.setItem('parentalConsentReturn', JSON.stringify({ token: 'tok-9', savedAt: Date.now() }))
    routeState.query = { redirect: '/my/profile' }
    mockApi.mockResolvedValueOnce({ data: passwordResult }).mockResolvedValueOnce({ data: profile })
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockNavigate).toHaveBeenCalledWith('/my/profile')
    expect(localStorage.getItem('parentalConsentReturn')).toBeNull()
  })

  it('保存が無ければ従来どおり /dashboard（回帰）', async () => {
    mockApi.mockResolvedValueOnce({ data: passwordResult }).mockResolvedValueOnce({ data: profile })
    const wrapper = await mountPasskeyPage()

    await submit(wrapper)
    await flush(8)

    expect(mockNavigate).toHaveBeenCalledWith('/dashboard')
  })
})
