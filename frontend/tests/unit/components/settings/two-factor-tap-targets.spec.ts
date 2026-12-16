// @vitest-environment happy-dom
import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { mount, type VueWrapper } from '@vue/test-utils'
import PrimeVue from 'primevue/config'
import SelectButton from 'primevue/selectbutton'
import Password from 'primevue/password'
import Checkbox from 'primevue/checkbox'
import { setActivePinia, createPinia } from 'pinia'
import { nextTick, ref } from 'vue'

/**
 * CMP-261021-1344: 2FA 関連画面のタップ領域を 44px 以上にする（FRONTEND_CODING_CONVENTION §3b）。
 *
 * PrimeVue の Button / InputText（InputOtp の各桁を含む）は main.css が 767px 以下で 44px を下限にしている。
 * それ以外で 2FA 画面に残っていた 44px 未満の操作を、44px 下限クラス（min-h-11 = 2.75rem）で固定する。
 *
 * - AC-1 ログイン時 2FA 検証（/2fa-verify）: 方式切替（SelectButton）の各ボタンと、
 *        「リカバリー」「ログインへ戻る」のテキストリンク
 * - AC-2 2FA リカバリー（/2fa-recovery）: 「コード入力へ戻る」「ログインへ戻る」のテキストリンク
 * - AC-3 本人確認ダイアログ（無効化・再生成）: 要素切替（SelectButton）の各ボタンと、
 *        パスワードの表示切替（既定は 16px の目アイコンだけでボタンでもない）
 * - AC-4 バックアップコード表示ダイアログ: 「保存した」チェック（既定は 20px の四角だけ）
 *
 * 単体テストはレイアウトを計算しないため、既存の同種テスト（toastPassThrough.spec 等）と同じく
 * 操作要素に 44px 下限クラスが付くことを検証する。
 */

const mocks = vi.hoisted(() => ({
  navigateTo: vi.fn(),
}))
const routeState = vi.hoisted(() => ({
  path: '/2fa-verify',
  params: {},
  query: {} as Record<string, string>,
}))

mockNuxtImport('useAuthApi', () => () => ({
  validateMfaLogin: vi.fn(),
  sendLoginEmailOtp: vi.fn(),
  requestMfaRecovery: vi.fn(),
  confirmMfaRecovery: vi.fn(),
}))
mockNuxtImport('useLoginSession', () => () => ({ completeLogin: vi.fn() }))
mockNuxtImport('useRoute', () => () => routeState)
mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useRuntimeConfig', () => () => ({ public: {} }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useHydrated', () => () => ref(true))
mockNuxtImport('readPrefilledInputGroupValue', () => () => '')

vi.mock('~/composables/useApi', () => ({
  useApi: () => vi.fn(),
  armProactiveRefresh: vi.fn(),
}))
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }),
}))
vi.mock('~/composables/useLocale', () => ({
  useLocale: () => ({ applyAccountLocale: vi.fn() }),
}))
vi.mock('~/stores/useAuthStore', () => ({
  useAuthStore: () => ({ setTokens: vi.fn(), setUser: vi.fn(), syncAccountSettings: vi.fn(), serverLogout: vi.fn() }),
}))

const VerifyPage = (await import('~/pages/2fa-verify.vue')).default
const RecoveryPage = (await import('~/pages/2fa-recovery.vue')).default
const ReauthDialog = (await import('~/components/settings/SettingsTwoFactorReauthDialog.vue')).default
const BackupCodesDialog = (await import('~/components/settings/SettingsBackupCodesDialog.vue')).default

async function flush(times = 6): Promise<void> {
  for (let i = 0; i < times; i++) {
    await nextTick()
    await new Promise(resolve => setTimeout(resolve, 0))
  }
}

const TAP = ['min-h-11']
const TAP_SQUARE = ['min-h-11', 'min-w-11']

function expectTapTarget(el: { classes: () => string[] }, required: string[] = TAP) {
  for (const cls of required) expect(el.classes()).toContain(cls)
}

const global = {
  plugins: [PrimeVue],
  mocks: { $t: (key: string) => key },
  components: { SelectButton, Password, Checkbox },
  stubs: {
    NuxtLink: { props: ['to'], template: '<a v-bind="$attrs"><slot /></a>' },
    Message: true,
    InputOtp: true,
    InputText: true,
    Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /></div>' },
    Button: { template: '<button v-bind="$attrs"><slot /></button>' },
  },
}

function toggleButtons(wrapper: VueWrapper, testId: string) {
  const root = wrapper.get(`[data-testid="${testId}"]`)
  const buttons = root.findAll('.p-togglebutton')
  expect(buttons.length).toBeGreaterThan(1)
  return buttons
}

beforeEach(() => {
  setActivePinia(createPinia())
  mocks.navigateTo.mockReset()
})

describe('CMP-261021-1344 2FA 関連画面のタップ領域（44px 以上）', () => {
  it('AC-1: /2fa-verify の方式切替ボタンとテキストリンクに 44px 下限が付く', async () => {
    routeState.query = { session: 'mfa-session', methods: 'TOTP,EMAIL,BACKUP_CODE', primary: 'TOTP' }
    const wrapper = mount(VerifyPage, { global })
    await flush()

    for (const button of toggleButtons(wrapper, 'mfa-method-switch')) expectTapTarget(button, TAP_SQUARE)
    expectTapTarget(wrapper.get('[data-testid="mfa-recovery-link"]'))
    expectTapTarget(wrapper.get('[data-testid="mfa-back-to-login-link"]'))
  })

  it('AC-2: /2fa-recovery のテキストリンクに 44px 下限が付く', async () => {
    routeState.query = { session: 'mfa-session' }
    const wrapper = mount(RecoveryPage, { global })
    await flush()

    expectTapTarget(wrapper.get('[data-testid="mfa-recovery-use-code-link"]'))
    expectTapTarget(wrapper.get('[data-testid="mfa-recovery-back-to-login-link"]'))
  })

  it('AC-3: 本人確認ダイアログの要素切替とパスワード表示切替が 44px 以上のボタンになる', async () => {
    const wrapper = mount(ReauthDialog, {
      props: { visible: true, mode: 'disable', hasPassword: true, twoFaMethod: 'TOTP', busy: false, errorMessage: '', reauthEmail: null },
      global,
    })
    await flush()

    for (const button of toggleButtons(wrapper, 'two-fa-reauth-method')) expectTapTarget(button, TAP_SQUARE)

    const toggle = wrapper.get('[data-testid="two-fa-reauth-password-toggle"]')
    expect(toggle.element.tagName).toBe('BUTTON')
    expect(toggle.attributes('type')).toBe('button')
    expect(toggle.attributes('aria-label')).toBe('settings.security.two_fa.reauth.show_password')
    expectTapTarget(toggle, TAP_SQUARE)

    // 押すとパスワードが見え、もう一度押すと隠れる（既存の表示切替の挙動を保つ）
    const input = wrapper.get('#twoFaReauthPassword')
    expect(input.attributes('type')).toBe('password')
    await toggle.trigger('click')
    await flush(2)
    expect(input.attributes('type')).toBe('text')
    const hide = wrapper.get('[data-testid="two-fa-reauth-password-toggle"]')
    expect(hide.attributes('aria-label')).toBe('settings.security.two_fa.reauth.hide_password')
    expectTapTarget(hide, TAP_SQUARE)
    await hide.trigger('click')
    await flush(2)
    expect(input.attributes('type')).toBe('password')
  })

  it('AC-4: バックアップコード表示ダイアログの「保存した」チェックは 44px 以上の行全体で押せる', async () => {
    const wrapper = mount(BackupCodesDialog, { props: { visible: true, codes: ['12345678'] }, global })
    await flush()

    const row = wrapper.get('[data-testid="two-fa-backup-saved-row"]')
    expect(row.element.tagName).toBe('LABEL')
    expect(row.attributes('for')).toBe('twoFaBackupSaved')
    expectTapTarget(row)
    expect(row.find('#twoFaBackupSaved').exists()).toBe(true)
  })
})
