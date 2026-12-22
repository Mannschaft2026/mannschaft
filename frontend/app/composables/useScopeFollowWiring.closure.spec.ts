import { nextTick, ref } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { FollowStatusApi } from './useFollowSelfStatus'

/**
 * 先行リリース A4-2 T5（CMP-261201-2347）: フォロー（サポーター）は範囲外機能。
 * 閉鎖中（閉鎖状態が未取得・取得失敗を含む）は、シェルページのフォロー結線が
 * フォロー状態の取得（GET follow/status）・応援・解除の API を 1 回も呼ばない（AC-5）。
 * 開放中は従来どおり呼ぶ（AC-2）。
 */

vi.mock('~/composables/useErrorHandler', () => ({
  useErrorHandler: () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }),
}))
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ success: vi.fn(), error: vi.fn() }),
}))
vi.mock('#app', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return { ...actual, useNuxtApp: () => ({ $i18n: { t: (key: string) => key } }) }
})

const { useScopeFollowWiring } = await import('./useScopeFollowWiring')

function makeFollowApi(): FollowStatusApi {
  return {
    follow: vi.fn().mockResolvedValue({}),
    unfollow: vi.fn().mockResolvedValue({}),
    getStatus: vi.fn().mockResolvedValue({ data: { status: 'NONE' } }),
  } as FollowStatusApi
}

function setup(open: boolean) {
  const slug = ref('team-a')
  const extendedScopeOpen = ref(open)
  const api = makeFollowApi()
  const loadPermissions = vi.fn().mockResolvedValue({ ok: true })
  const refreshDetail = vi.fn().mockResolvedValue(undefined)
  const wiring = useScopeFollowWiring({
    scopeSlug: slug,
    api,
    roleAccess: { roleName: ref(null), loadPermissions },
    refreshDetail,
    extendedScopeOpen,
  })
  return { slug, extendedScopeOpen, api, loadPermissions, refreshDetail, wiring }
}

describe('useScopeFollowWiring 閉鎖中の API 呼び出し（A4-2 T5）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('AC-5: 閉鎖中は状態取得・再試行・応援・解除のどれもフォロー API を呼ばない', async () => {
    const { api, loadPermissions, refreshDetail, wiring } = setup(false)

    await wiring.fetchFollowStatus()
    await wiring.retryFollowStatus()
    await wiring.applySupporter()
    await wiring.cancelSupporter()

    expect(api.getStatus).toHaveBeenCalledTimes(0)
    expect(api.follow).toHaveBeenCalledTimes(0)
    expect(api.unfollow).toHaveBeenCalledTimes(0)
    expect(loadPermissions).toHaveBeenCalledTimes(0)
    expect(refreshDetail).toHaveBeenCalledTimes(0)
    expect(wiring.followStatus.value).toBe('UNKNOWN')
  })

  it('AC-2: 開放中は従来どおり状態取得・応援・解除の API を呼ぶ', async () => {
    const { api, wiring } = setup(true)

    await wiring.fetchFollowStatus()
    expect(api.getStatus).toHaveBeenCalledWith('team-a')
    expect(wiring.followStatus.value).toBe('NONE')

    await wiring.applySupporter()
    expect(api.follow).toHaveBeenCalledWith('team-a')

    await wiring.cancelSupporter()
    expect(api.unfollow).toHaveBeenCalledWith('team-a')
  })

  it('AC-4: 未取得のあいだに頼まれた状態取得は、開放が確定してから 1 回だけ行う', async () => {
    const { extendedScopeOpen, api, wiring } = setup(false)

    await wiring.fetchFollowStatus()
    expect(api.getStatus).toHaveBeenCalledTimes(0)

    extendedScopeOpen.value = true
    await nextTick()
    await Promise.resolve()

    expect(api.getStatus).toHaveBeenCalledTimes(1)
    expect(api.getStatus).toHaveBeenCalledWith('team-a')
  })

  it('AC-4: 開放→閉鎖になったら取得済みの状態と確認ダイアログを捨て、再開放時は古い値を出さず取り直す', async () => {
    const { extendedScopeOpen, api, wiring } = setup(true)
    await wiring.fetchFollowStatus()
    expect(wiring.followStatus.value).toBe('NONE')
    wiring.showCancelSupporterConfirm.value = true

    extendedScopeOpen.value = false
    await nextTick()
    expect(wiring.followStatus.value).toBe('UNKNOWN')
    expect(wiring.showCancelSupporterConfirm.value).toBe(false)

    // 再開放では古い NONE を出さず、取り直した値（APPROVED）を出す。
    vi.mocked(api.getStatus).mockResolvedValueOnce({ data: { status: 'APPROVED' } })
    extendedScopeOpen.value = true
    await nextTick()
    await Promise.resolve()
    await Promise.resolve()
    expect(api.getStatus).toHaveBeenCalledTimes(2)
    expect(wiring.followStatus.value).toBe('APPROVED')
  })

  it('AC-4: 取得中に閉鎖になったら、遅れて返った応答で状態を出さない', async () => {
    const { extendedScopeOpen, api, wiring } = setup(true)
    let resolve: (v: unknown) => void = () => {}
    vi.mocked(api.getStatus).mockReturnValueOnce(new Promise((r) => { resolve = r }) as never)
    const pending = wiring.fetchFollowStatus()
    extendedScopeOpen.value = false
    await nextTick()
    resolve({ data: { status: 'APPROVED' } })
    await pending
    expect(wiring.followStatus.value).toBe('UNKNOWN')
  })

  it('AC-4: 頼まれていない・別スコープへ移った後は、開放が確定しても取得しない', async () => {
    const { slug, extendedScopeOpen, api, wiring } = setup(false)

    await wiring.fetchFollowStatus()
    slug.value = 'team-b'
    extendedScopeOpen.value = true
    await nextTick()
    await Promise.resolve()

    expect(api.getStatus).toHaveBeenCalledTimes(0)
  })
})
