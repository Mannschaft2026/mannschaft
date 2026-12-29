import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useAccountDeletion } from './useAccountDeletion'

function deferred() {
  let resolve!: () => void
  let reject!: (error: unknown) => void
  const promise = new Promise<void>((resolvePromise, rejectPromise) => {
    resolve = resolvePromise
    reject = rejectPromise
  })
  return { promise, resolve, reject }
}

const { api, notification, logout, navigate } = vi.hoisted(() => ({
  api: vi.fn(),
  notification: { success: vi.fn(), error: vi.fn() },
  logout: vi.fn(),
  navigate: vi.fn(),
}))

mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useNotification', () => () => notification)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useAuthStore', () => () => ({ logout }))
mockNuxtImport('navigateTo', () => navigate)

beforeEach(() => {
  vi.useFakeTimers()
  vi.clearAllMocks()
  api.mockReset()

})

afterEach(() => {
  vi.useRealTimers()
})

describe('useAccountDeletion', () => {
  it('連打しても通信は1回で、成功後のログアウト・ログイン遷移中も再送信しない', async () => {
    const request = deferred()
    api.mockReturnValueOnce(request.promise)
    const { handleDeleteAccount } = useAccountDeletion()

    const first = handleDeleteAccount('password')
    await handleDeleteAccount('')
    expect(api).toHaveBeenCalledTimes(1)
    expect(api).toHaveBeenCalledWith('/api/v1/users/me', {
      method: 'DELETE', body: { currentPassword: 'password' },
    })

    request.resolve()
    await first
    await handleDeleteAccount('password')
    expect(api).toHaveBeenCalledTimes(1)
    expect(notification.success).toHaveBeenCalledOnce()
    expect(logout).toHaveBeenCalledOnce()
    expect(navigate).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(2000)
    expect(navigate).toHaveBeenCalledExactlyOnceWith('/login')
    await handleDeleteAccount(null)
    expect(api).toHaveBeenCalledTimes(1)
  })

  it('通信失敗を通知した後はパスワードなしの退会を再試行できる', async () => {
    api.mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce(undefined)
    const { handleDeleteAccount } = useAccountDeletion()

    await handleDeleteAccount('password')
    expect(notification.error).toHaveBeenCalledWith('settings.delete_account.delete_error')
    expect(logout).not.toHaveBeenCalled()
    await handleDeleteAccount(null)

    expect(api).toHaveBeenCalledTimes(2)
    expect(api).toHaveBeenLastCalledWith('/api/v1/users/me', {
      method: 'DELETE', body: { currentPassword: null },
    })
    expect(logout).toHaveBeenCalledOnce()
  })

  it('GDPR_011ではダイアログを再表示し、プレビュー更新中の再送信を防ぎ更新後は再試行できる', async () => {
    const preview = deferred()
    api.mockRejectedValueOnce({ data: { error: { code: 'GDPR_011' } } }).mockResolvedValueOnce(undefined)
    const reloadPreview = vi.fn(() => preview.promise)
    const { handleDeleteAccount, showDeletionPreviewDialog, deletionPreviewDialogRef } = useAccountDeletion()
    deletionPreviewDialogRef.value = { reloadPreview }

    const first = handleDeleteAccount('password')
    await Promise.resolve()
    expect(showDeletionPreviewDialog.value).toBe(true)
    expect(reloadPreview).toHaveBeenCalledOnce()
    expect(notification.error).toHaveBeenCalledWith('settings.delete_account.gdpr_011_error')
    expect(logout).not.toHaveBeenCalled()
    await handleDeleteAccount('password')
    expect(api).toHaveBeenCalledTimes(1)

    preview.resolve()
    await first
    await handleDeleteAccount('password')
    expect(api).toHaveBeenCalledTimes(2)
  })
})
