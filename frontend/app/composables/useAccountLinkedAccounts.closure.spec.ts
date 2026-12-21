// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, nextTick, ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useAccountLinkedAccounts } from './useAccountLinkedAccounts'

// 先行リリース A4-5 T4（AC-2a〜2d・P2-13）: LINE 連携は範囲外。
// 閉鎖・未取得・取得失敗では LINE の状態取得・解除を呼ばない。OAuth 一覧は LINE と独立に取る。
const h = vi.hoisted(() => ({
  open: null as unknown as { value: boolean },
  getOAuthProviders: vi.fn(),
  unlinkOAuthProvider: vi.fn(),
  getLineStatus: vi.fn(),
  unlinkLine: vi.fn(),
  getOAuthLinkAuthUrl: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
}))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => h.open.value))
mockNuxtImport('useUserSettingsApi', () => () => ({
  getOAuthProviders: h.getOAuthProviders,
  unlinkOAuthProvider: h.unlinkOAuthProvider,
  getLineStatus: h.getLineStatus,
  unlinkLine: h.unlinkLine,
  getOAuthLinkAuthUrl: h.getOAuthLinkAuthUrl,
}))
mockNuxtImport('useNotification', () => () => ({ success: h.success, error: h.error }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const google = { provider: 'GOOGLE', providerEmail: 'a@example.com', connectedAt: '2026-01-01T00:00:00' }
const linkedLine = { isLinked: true, lineUserId: 'U1', displayName: 'taro', pictureUrl: null, linkedAt: '2026-01-01T00:00:00' }

beforeEach(() => {
  h.open = ref(true)
  for (const fn of [h.getOAuthProviders, h.unlinkOAuthProvider, h.getLineStatus, h.unlinkLine, h.getOAuthLinkAuthUrl, h.success, h.error]) fn.mockReset()
  h.getOAuthProviders.mockResolvedValue({ data: [google] })
  h.getLineStatus.mockResolvedValue({ data: linkedLine })
  h.unlinkLine.mockResolvedValue({})
})

describe('useAccountLinkedAccounts の閉鎖中の LINE（AC-2a〜2d）', () => {
  it.each([false])('閉鎖・未取得・取得失敗では OAuth だけ取り、LINE の状態取得は 0 件（AC-2a）', async (open) => {
    h.open = ref(open)
    const { loadLinkedAccounts, oauthProviders, lineStatus } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    expect(h.getOAuthProviders).toHaveBeenCalledTimes(1)
    expect(oauthProviders.value).toEqual([google])
    expect(h.getLineStatus).toHaveBeenCalledTimes(0)
    expect(lineStatus.value).toBeNull()
    expect(h.error).toHaveBeenCalledTimes(0)
  })

  it('OAuth が 0 件なら失敗の通知なしの正常な空（AC-2b）', async () => {
    h.open = ref(false)
    h.getOAuthProviders.mockResolvedValue({ data: [] })
    const { loadLinkedAccounts, oauthProviders } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    expect(oauthProviders.value).toEqual([])
    expect(h.error).toHaveBeenCalledTimes(0)
  })

  it('開放中は LINE も取る（対照）', async () => {
    const { loadLinkedAccounts, lineStatus } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    expect(h.getLineStatus).toHaveBeenCalledTimes(1)
    expect(lineStatus.value).toEqual(linkedLine)
  })

  it('LINE の取得が失敗しても取れた OAuth 一覧を失わず、LINE の失敗だけ通知する（AC-2c）', async () => {
    h.getLineStatus.mockRejectedValue(new Error('boom'))
    const { loadLinkedAccounts, oauthProviders, lineStatus } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    expect(oauthProviders.value).toEqual([google])
    expect(lineStatus.value).toBeNull()
    expect(h.error).toHaveBeenCalledTimes(1)
    expect(h.error).toHaveBeenCalledWith('settings.linked_accounts.toast.line_load_error')
  })

  it.each([true, false])('OAuth の失敗は LINE の非取得と区別して通知する（AC-2d・開放=%s）', async (open) => {
    h.open = ref(open)
    h.getOAuthProviders.mockRejectedValue(new Error('boom'))
    const { loadLinkedAccounts, oauthProviders } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    expect(oauthProviders.value).toEqual([])
    expect(h.error).toHaveBeenCalledWith('settings.linked_accounts.toast.load_error')
    expect(h.error).not.toHaveBeenCalledWith('settings.linked_accounts.toast.line_load_error')
  })

  it('閉鎖中は LINE の解除を呼ばない（P2-13）', async () => {
    h.open = ref(false)
    const { handleUnlinkLine } = useAccountLinkedAccounts()
    await handleUnlinkLine()
    expect(h.unlinkLine).toHaveBeenCalledTimes(0)
  })

  it('開放中は LINE を解除でき、状態が未連携になる（対照）', async () => {
    const { loadLinkedAccounts, handleUnlinkLine, lineStatus } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    await handleUnlinkLine()
    expect(h.unlinkLine).toHaveBeenCalledTimes(1)
    expect(lineStatus.value?.isLinked).toBe(false)
  })

  it('未取得→開放で LINE を 1 回取り直す（AC-1k 相当）', async () => {
    h.open = ref(false)
    const { loadLinkedAccounts, lineStatus } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    expect(h.getLineStatus).toHaveBeenCalledTimes(0)
    h.open.value = true
    await nextTick()
    await vi.waitFor(() => expect(lineStatus.value).toEqual(linkedLine))
    expect(h.getLineStatus).toHaveBeenCalledTimes(1)
  })

  it('未取得→閉鎖では LINE を取らず、開放→閉鎖で状態を捨てる', async () => {
    const { loadLinkedAccounts, lineStatus } = useAccountLinkedAccounts()
    await loadLinkedAccounts()
    expect(lineStatus.value).toEqual(linkedLine)
    h.open.value = false
    await nextTick()
    expect(lineStatus.value).toBeNull()
    expect(h.getLineStatus).toHaveBeenCalledTimes(1)
  })
})
