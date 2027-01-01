import { beforeEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import { useBellBadge } from '~/composables/useBellBadge'

const { mocks } = vi.hoisted(() => ({
  mocks: {
    getUnreadCount: vi.fn(),
    captureQuiet: vi.fn(),
    auth: null as unknown as { user: { id: number } | null },
  },
}))
vi.mock('~/composables/useNotificationApi', () => ({
  useNotificationApi: () => ({ getUnreadCount: mocks.getUnreadCount }),
}))
vi.mock('~/composables/useErrorReport', () => ({
  useErrorReport: () => ({ captureQuiet: mocks.captureQuiet }),
}))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => mocks.auth }))

/** 解決の順番をテストから決められる応答。 */
function deferredCount() {
  let resolve!: (unreadCount: number) => void
  mocks.getUnreadCount.mockReturnValueOnce(
    new Promise((done) => {
      resolve = (unreadCount) => done({ data: { unreadCount } })
    }),
  )
  return resolve
}

describe('useBellBadge', () => {
  const badge = () => useState<number>('badge:notifCount', () => 0)

  beforeEach(() => {
    mocks.getUnreadCount.mockReset()
    mocks.captureQuiet.mockReset()
    mocks.auth = reactive({ user: { id: 1 } })
    badge().value = 3
  })

  it('BE の未読件数に合わせる', async () => {
    const { captureSession, syncBellBadge } = useBellBadge()
    mocks.getUnreadCount.mockResolvedValueOnce({ data: { unreadCount: 7 } })
    await syncBellBadge(captureSession())
    expect(badge().value).toBe(7)
  })

  it('取得中にアカウントが替わったら、前のアカウントの件数を入れない', async () => {
    const { captureSession, syncBellBadge } = useBellBadge()
    const resolve = deferredCount()
    const pending = syncBellBadge(captureSession())
    mocks.auth.user = { id: 2 }
    resolve(7)
    await pending
    expect(badge().value).toBe(3)
  })

  it('操作中にアカウントが替わっていたら、取得もしない', async () => {
    const { captureSession, syncBellBadge } = useBellBadge()
    const snapshot = captureSession()
    mocks.auth.user = { id: 2 }
    await syncBellBadge(snapshot)
    expect(mocks.getUnreadCount).not.toHaveBeenCalled()
  })

  it('続けて操作したとき、遅れて届いた古い件数で上書きしない', async () => {
    const { captureSession, syncBellBadge } = useBellBadge()
    const first = deferredCount()
    const second = deferredCount()
    const pending = [syncBellBadge(captureSession()), syncBellBadge(captureSession())]
    second(5)
    first(6)
    await Promise.all(pending)
    expect(badge().value).toBe(5)
  })

  it('取得に失敗したら件数を保ち、記録する', async () => {
    const { captureSession, syncBellBadge } = useBellBadge()
    mocks.getUnreadCount.mockRejectedValueOnce(new Error('fixture count failure'))
    await syncBellBadge(captureSession())
    expect(badge().value).toBe(3)
    expect(mocks.captureQuiet).toHaveBeenCalledTimes(1)
  })
})
