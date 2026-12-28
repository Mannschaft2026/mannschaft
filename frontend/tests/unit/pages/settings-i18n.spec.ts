import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AppearancePage from '~/pages/settings/appearance.vue'
import EmailPage from '~/pages/settings/email.vue'
import LoginHistoryPage from '~/pages/settings/login-history.vue'
import ProfilePage from '~/pages/settings/profile.vue'
import SecurityPage from '~/pages/settings/security.vue'
import SocialProfilesPage from '~/pages/settings/social-profiles.vue'

/**
 * 個人設定の画面の文言（CMP-260905-2214）。
 * 実機で起こしにくい失敗の通知と、ログイン履歴の全種別を、API をモックして確かめる。
 * 6言語の表示は実機 spec（cmp-260905-2214-settings-i18n.real.spec.ts）で確かめる。
 */
const { notice, api, settings, contact, auth, social, upload } = vi.hoisted(() => ({
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  api: vi.fn(),
  settings: { getProfile: vi.fn(), changeEmail: vi.fn(), getLoginHistory: vi.fn() },
  contact: { getMyHandle: vi.fn(), updateMyHandle: vi.fn() },
  auth: {
    getSessions: vi.fn(), revokeSession: vi.fn(), revokeAllSessions: vi.fn(), getWebAuthnCredentials: vi.fn(),
    deleteWebAuthnCredential: vi.fn(), updateWebAuthnCredential: vi.fn(),
  },
  social: {
    getMyProfile: vi.fn(), getFollowListVisibility: vi.fn(), updateFollowListVisibility: vi.fn(),
    updateMyProfile: vi.fn(), create: vi.fn(), deleteMyProfile: vi.fn(),
  },
  upload: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useUserSettingsApi', () => () => settings)
mockNuxtImport('useContactApi', () => () => contact)
mockNuxtImport('useAuthApi', () => () => auth)
mockNuxtImport('useSocialProfileApi', () => () => social)
mockNuxtImport('useProfileMediaApi', () => () => ({ uploadAndCommit: upload }))
mockNuxtImport('useErrorReport', () => () => ({ captureQuiet: vi.fn() }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 }, logout: () => {}, loadFromStorage: () => {} }))
// 起動プラグイン（extended-scope-closure）が実 API を呼ばないようにする
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: () => Promise.resolve([]), getAnonymousFlags: () => Promise.resolve([]),
}))

const stubs = {
  ThemeSelector: true, BackgroundColorPicker: true, UserHandleInput: true, SettingsPasswordChange: true,
  SettingsAccountDelete: true, SettingsTwoFactorSection: true, SettingsSecuritySection: true, SecurityHelpDialog: true,
  SettingsPasskeyReauthDialog: true, SettingsPasskeyReauthRetryDialog: true, SocialProfileCard: true,
  Dialog: { props: ['header', 'visible'], template: '<div v-if="visible" data-testid="dialog">{{ header }}<slot /><slot name="footer" /></div>' },
}
let wrapper: VueWrapper | undefined
async function mount(component: Parameters<typeof mountSuspended>[0]) {
  wrapper = await mountSuspended(component, { global: { stubs } })
  await flushPromises()
  return wrapper
}
async function click(label: string) {
  const button = wrapper!.findAll('button').find((b) => b.text() === label)
  expect(button, label).toBeDefined()
  await button!.trigger('click')
  await flushPromises()
}
const fail = () => Promise.reject(new Error('x'))
const setLocale = (code: string) => useNuxtApp().$i18n.setLocale(code as 'ja')

beforeEach(async () => {
  vi.resetAllMocks()
  api.mockResolvedValue({ data: { nickname: 'N', email: 'a@example.com', phoneNumber: '', avatarUrl: null } })
  settings.getProfile.mockResolvedValue({ data: { email: 'a@example.com', hasPassword: true } })
  settings.getLoginHistory.mockResolvedValue({ data: [], meta: { nextCursor: null, hasNext: false } })
  contact.getMyHandle.mockResolvedValue({ data: { contactHandle: 'h' } })
  auth.getSessions.mockResolvedValue({ data: [{ id: 1 }] })
  auth.getWebAuthnCredentials.mockResolvedValue({ data: [{ id: 2, deviceName: 'D' }] })
  social.getMyProfile.mockResolvedValue(null)
  social.getFollowListVisibility.mockResolvedValue('PUBLIC')
  await setLocale('ja')
})
afterEach(() => wrapper?.unmount())

// 言語の切替はロケール一式を読み込むため、混んだ CI では既定の5秒を超える
const SLOW = 60_000

describe('個人設定の文言', () => {
  it('外観: 見出し・見本・保存の通知を出し、表示言語の切替に追従する', async () => {
    await mount(AppearancePage)
    for (const text of ['外観設定', 'チャットプレビュー非表示', '通知バナーでチャットの内容を表示しない', 'プレビュー', 'カードプレビュー', '選択した背景色とテーマが適用されます', 'タグ1', 'タグ2', 'タグ3']) {
      expect(wrapper!.text()).toContain(text)
    }
    await click('設定を保存')
    expect(notice.success).toHaveBeenLastCalledWith('外観設定を保存しました')
    await setLocale('en')
    await flushPromises()
    expect(wrapper!.text()).toContain('Tag 3')
    await click('Save settings')
    expect(notice.success).toHaveBeenLastCalledWith('Appearance settings saved')
  }, SLOW)

  it('メールアドレス: 送信の成功・失敗と、送信後の案内', async () => {
    settings.getProfile.mockImplementationOnce(fail)
    await mount(EmailPage)
    expect(notice.error).toHaveBeenLastCalledWith('プロフィール情報の取得に失敗しました')
    const inputs = wrapper!.findAll('input')
    await inputs[1]!.setValue('new@example.com')
    await inputs[2]!.setValue('pw')
    settings.changeEmail.mockImplementationOnce(fail)
    await click('確認メールを送信')
    expect(notice.error).toHaveBeenLastCalledWith('メールアドレスの変更リクエストに失敗しました')
    settings.changeEmail.mockResolvedValueOnce({})
    await click('確認メールを送信')
    expect(notice.success).toHaveBeenLastCalledWith('確認メールを送信しました')
    expect(wrapper!.text()).toContain('new@example.com に確認メールを送信しました。メール内のリンクをクリックして変更を完了してください。')
  }, SLOW)

  it('ログイン履歴: 全種別の名前と、取得の失敗', async () => {
    const labels = {
      LOGIN_SUCCESS: 'ログイン成功', LOGIN_FAILED: 'ログイン失敗', WEBAUTHN_LOGIN: 'WebAuthn ログイン',
      WEBAUTHN_LOGIN_FAILED: 'WebAuthn ログイン失敗', LOGOUT: 'ログアウト', LOGOUT_SESSION: 'セッションログアウト',
      LOGOUT_ALL_SESSIONS: '全セッションログアウト', TOKEN_REUSE_DETECTED: 'トークン再利用検知',
      DEVICE_FINGERPRINT_MISMATCH: 'デバイス変更検知', NEW_DEVICE_LOGIN: '新規デバイスログイン', UNKNOWN: 'UNKNOWN',
    }
    settings.getLoginHistory.mockResolvedValueOnce({
      data: Object.keys(labels).map((eventType, id) => ({ id, eventType, method: null, ipAddress: null, userAgent: null, createdAt: '2026-12-01T00:00:00Z' })),
      meta: { nextCursor: 'c', hasNext: true },
    })
    await mount(LoginHistoryPage)
    expect(wrapper!.findAll('.p-tag').map((tag) => tag.text())).toEqual(Object.values(labels))
    settings.getLoginHistory.mockImplementationOnce(fail)
    await click('もっと読む')
    expect(notice.error).toHaveBeenLastCalledWith('ログイン履歴の取得に失敗しました')
    settings.getLoginHistory.mockResolvedValueOnce({ data: [], meta: { nextCursor: null, hasNext: false } })
    await click('検索')
    expect(wrapper!.text()).toContain('ログイン履歴がありません')
  }, SLOW)

  it('プロフィール: 見出しと、保存・ハンドル・画像の成功と失敗', async () => {
    await mount(ProfilePage)
    for (const text of ['プロフィール設定', 'プロフィール情報', '画像を変更', '5MB以下のJPG, PNG', '表示名', 'メールアドレスの変更はサポートにお問い合わせください', '電話番号', '@ハンドル', '@ハンドルを設定すると、他のユーザーがあなたを検索して連絡先に追加できます。']) {
      expect(wrapper!.text()).toContain(text)
    }
    const save = async (index: number) => {
      await wrapper!.findAll('button').filter((b) => b.text() === '保存')[index]!.trigger('click')
      await flushPromises()
    }
    await save(0)
    expect(notice.success).toHaveBeenLastCalledWith('プロフィールを更新しました')
    api.mockImplementationOnce(fail)
    await save(0)
    expect(notice.error).toHaveBeenLastCalledWith('プロフィールの更新に失敗しました')
    contact.updateMyHandle.mockResolvedValueOnce({ data: { contactHandle: 'h' } })
    await save(1)
    expect(notice.success).toHaveBeenLastCalledWith('@ハンドルを設定しました')
    contact.updateMyHandle.mockImplementationOnce(fail)
    await save(1)
    expect(notice.error).toHaveBeenLastCalledWith('ハンドルの設定に失敗しました')

    const file = wrapper!.find('input[type="file"]')
    const choose = async (size: number) => {
      Object.defineProperty(file.element, 'files', { configurable: true, value: [{ size }] })
      await file.trigger('change')
      await flushPromises()
    }
    await choose(6 * 1024 * 1024)
    expect(notice.error).toHaveBeenLastCalledWith('ファイルサイズは5MB以下にしてください')
    upload.mockImplementationOnce(fail)
    await choose(1)
    expect(notice.error).toHaveBeenLastCalledWith('アバターのアップロードに失敗しました')
    upload.mockResolvedValueOnce({ url: '/x.png' })
    await choose(1)
    expect(notice.success).toHaveBeenLastCalledWith('アバターを更新しました')
    expect(wrapper!.find('img').attributes('alt')).toBe('アバター')
  }, SLOW)

  it('プロフィール: 取得の失敗を知らせる', async () => {
    api.mockImplementation(fail)
    await mount(ProfilePage)
    expect(notice.error).toHaveBeenCalledWith('プロフィール情報の取得に失敗しました')
  }, SLOW)

  it('セキュリティ: セッションとデバイス名の成功と失敗', async () => {
    await mount(SecurityPage)
    expect(wrapper!.text()).toContain('セキュリティ')
    const section = wrapper!.getComponent({ name: 'SettingsSecuritySection' })
    const emit = async (event: string, ...args: unknown[]) => {
      section.vm.$emit(event, ...args)
      await flushPromises()
    }
    auth.revokeSession.mockImplementationOnce(fail)
    await emit('revoke-session', 1)
    expect(notice.error).toHaveBeenLastCalledWith('セッションの無効化に失敗しました')
    await emit('revoke-session', 1)
    expect(notice.success).toHaveBeenLastCalledWith('セッションを無効化しました')
    auth.revokeAllSessions.mockImplementationOnce(fail)
    await emit('revoke-all-sessions')
    expect(notice.error).toHaveBeenLastCalledWith('全デバイスログアウトに失敗しました')
    await emit('revoke-all-sessions')
    expect(notice.success).toHaveBeenLastCalledWith('全デバイスからログアウトしました')
    await emit('open-rename-dialog', { id: 2, deviceName: 'D' })
    auth.updateWebAuthnCredential.mockImplementationOnce(fail)
    await emit('rename-credential')
    expect(notice.error).toHaveBeenLastCalledWith('デバイス名の更新に失敗しました')
    auth.updateWebAuthnCredential.mockResolvedValueOnce({ data: { id: 2, deviceName: 'E' } })
    await emit('rename-credential')
    expect(notice.success).toHaveBeenLastCalledWith('デバイス名を更新しました')
    wrapper!.unmount()
    auth.getSessions.mockImplementationOnce(fail)
    await mount(SecurityPage)
    expect(notice.error).toHaveBeenLastCalledWith('セキュリティ情報の取得に失敗しました')
  }, SLOW)

  it('ソーシャルプロフィール: 作成・編集・削除・公開設定の成功と失敗', async () => {
    await mount(SocialProfilesPage)
    for (const text of ['ソーシャルプロフィール', '最大3つのプロフィールを作成できます（0/3）', 'フォロー中・フォロワー 一覧を誰に見せるか設定します', 'まだプロフィールがありません']) {
      expect(wrapper!.text()).toContain(text)
    }
    await click('新規作成')
    const dialog = () => wrapper!.find('[data-testid="dialog"]')
    for (const text of ['プロフィール作成', 'ハンドル名 *', '英数字とアンダースコアのみ（変更は30日に1回）', '表示名 *', '自己紹介', 'キャンセル']) {
      expect(dialog().text()).toContain(text)
    }
    const inputs = dialog().findAll('input')
    await inputs[0]!.setValue('h')
    await inputs[1]!.setValue('D')
    social.create.mockImplementationOnce(fail)
    await click('作成')
    expect(notice.error).toHaveBeenLastCalledWith('保存に失敗しました')
    const saved = { id: 1, handle: 'h', displayName: 'D', bio: null }
    social.getMyProfile.mockResolvedValue(saved)
    await click('作成')
    expect(notice.success).toHaveBeenLastCalledWith('プロフィールを作成しました')

    const card = () => wrapper!.getComponent({ name: 'SocialProfileCard' })
    card().vm.$emit('edit', saved)
    await flushPromises()
    expect(dialog().text()).toContain('プロフィール編集')
    await click('更新')
    expect(notice.success).toHaveBeenLastCalledWith('プロフィールを更新しました')
    social.deleteMyProfile.mockImplementationOnce(fail)
    card().vm.$emit('delete', 1)
    await flushPromises()
    expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました')
    social.getMyProfile.mockImplementationOnce(fail)
    card().vm.$emit('delete', 1)
    await flushPromises()
    expect(notice.success).toHaveBeenLastCalledWith('プロフィールを削除しました')
    expect(notice.error).toHaveBeenLastCalledWith('プロフィールの取得に失敗しました')

    const select = wrapper!.getComponent({ name: 'Select' })
    select.vm.$emit('change', {})
    await flushPromises()
    expect(notice.success).toHaveBeenLastCalledWith('フォロー一覧の公開設定を更新しました')
    social.updateFollowListVisibility.mockImplementationOnce(fail)
    select.vm.$emit('change', {})
    await flushPromises()
    expect(notice.error).toHaveBeenLastCalledWith('公開設定の更新に失敗しました')
  }, SLOW)
})
