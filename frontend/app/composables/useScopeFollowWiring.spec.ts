import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { nextTick, ref } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import type { FollowStatusApi } from './useFollowSelfStatus'

const handleApiErrorMock = vi.fn()
const notificationSuccessMock = vi.fn()
const notificationErrorMock = vi.fn()
const apiMock = vi.fn()

vi.mock('~/composables/useErrorHandler', () => ({
  useErrorHandler: () => ({ handleApiError: handleApiErrorMock, getFieldErrors: () => ({}) }),
}))
vi.mock('~/composables/useNotification', () => ({
  useNotification: () => ({ success: notificationSuccessMock, error: notificationErrorMock }),
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => apiMock }))
vi.mock('#app', async (importOriginal) => {
  const actual = await importOriginal<Record<string, unknown>>()
  return { ...actual, useNuxtApp: () => ({ $i18n: { t: (key: string) => key } }) }
})

const { useScopeFollowWiring } = await import('./useScopeFollowWiring')
const { useRoleAccess } = await import('./useRoleAccess')

function deferred<T = unknown>() {
  let resolve: (value: T) => void = () => {}
  let reject: (reason?: unknown) => void = () => {}
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

function perms(roleName: string | null) {
  return { data: { roleName, permissions: roleName ? [`perm.${roleName}`] : [] } }
}

function makeFollowApi(overrides: Partial<FollowStatusApi> = {}): FollowStatusApi {
  return {
    follow: vi.fn().mockResolvedValue({}),
    unfollow: vi.fn().mockResolvedValue({}),
    getStatus: vi.fn().mockResolvedValue({ data: { status: 'APPROVED' } }),
    ...overrides,
  } as FollowStatusApi
}

/**
 * 実物の `useRoleAccess`（HTTP だけモック）と結線した状態で、シェルページが使う
 * フォロー結線ラッパーを検証する（CMP-261001-0835 検分修繕2）。
 */
function setup(followApi: FollowStatusApi) {
  const slug = ref('team-a')
  const roleAccess = useRoleAccess('team', slug)
  const loadPermissionsSpy = vi.fn(roleAccess.loadPermissions)
  const wiring = useScopeFollowWiring({
    scopeSlug: slug,
    api: followApi,
    roleAccess: { roleName: roleAccess.roleName, roleLoadFailed: roleAccess.roleLoadFailed, loadPermissions: loadPermissionsSpy },
    // 先行リリースの閉鎖は開（従来の期待を保つ。閉鎖中は useScopeFollowWiring.closure.spec.ts）。
    extendedScopeOpen: ref(true),
  })
  return { slug, roleAccess, loadPermissionsSpy, wiring }
}

describe('useScopeFollowWiring（シェルページのフォロー結線）', () => {
  beforeEach(() => {
    handleApiErrorMock.mockReset()
    notificationSuccessMock.mockReset()
    notificationErrorMock.mockReset()
    apiMock.mockReset()
  })

  it('AC-5: roleName が SUPPORTER でもフォロー状態 GET が呼ばれ、APPROVED が反映される', async () => {
    apiMock.mockResolvedValue(perms('SUPPORTER'))
    const followApi = makeFollowApi()
    const { roleAccess, wiring } = setup(followApi)
    await roleAccess.loadPermissions()
    expect(roleAccess.roleName.value).toBe('SUPPORTER')

    await wiring.fetchFollowStatus()

    expect(followApi.getStatus).toHaveBeenCalledWith('team-a')
    expect(wiring.followStatus.value).toBe('APPROVED')
  })

  it('AC-7: 解除成功後に loadPermissions が呼ばれ、その結果 roleName が更新されダイアログが閉じる', async () => {
    apiMock.mockResolvedValueOnce(perms('SUPPORTER')).mockResolvedValueOnce(perms(null))
    const followApi = makeFollowApi()
    const { roleAccess, loadPermissionsSpy, wiring } = setup(followApi)
    await roleAccess.loadPermissions()
    await wiring.fetchFollowStatus()
    wiring.showCancelSupporterConfirm.value = true

    await wiring.cancelSupporter()

    expect(followApi.unfollow).toHaveBeenCalledWith('team-a')
    expect(loadPermissionsSpy).toHaveBeenCalledTimes(1)
    expect(roleAccess.roleName.value).toBeNull()
    expect(wiring.followStatus.value).toBe('NONE')
    expect(wiring.followPermissionSyncError.value).toBe(false)
    expect(wiring.showCancelSupporterConfirm.value).toBe(false)
  })

  it('AC-8: 解除 API が失敗したらダイアログを開いたままにし、権限再取得も呼ばない', async () => {
    const followApi = makeFollowApi({ unfollow: vi.fn().mockRejectedValue(new Error('boom')) })
    const { loadPermissionsSpy, wiring } = setup(followApi)
    await wiring.fetchFollowStatus()
    wiring.showCancelSupporterConfirm.value = true

    await wiring.cancelSupporter()

    expect(wiring.showCancelSupporterConfirm.value).toBe(true)
    expect(wiring.followStatus.value).toBe('APPROVED')
    expect(loadPermissionsSpy).not.toHaveBeenCalled()
  })

  it('AC-9: 解除後の権限同期が失敗したら同期失敗を立て、再試行は権限だけを取り直して解消する', async () => {
    apiMock
      .mockResolvedValueOnce(perms('SUPPORTER'))
      .mockRejectedValueOnce(new Error('sync failed'))
      .mockResolvedValueOnce(perms(null))
    const followApi = makeFollowApi()
    const { roleAccess, loadPermissionsSpy, wiring } = setup(followApi)
    await roleAccess.loadPermissions()
    await wiring.fetchFollowStatus()

    await wiring.cancelSupporter()
    expect(wiring.followPermissionSyncError.value).toBe(true)
    expect(notificationErrorMock).toHaveBeenCalledTimes(1)

    await wiring.retryFollowPermissionSync()

    expect(wiring.followPermissionSyncError.value).toBe(false)
    expect(loadPermissionsSpy).toHaveBeenCalledTimes(2)
    expect(followApi.unfollow).toHaveBeenCalledTimes(1)
    expect(followApi.getStatus).toHaveBeenCalledTimes(1)
    expect(roleAccess.roleName.value).toBeNull()
  })

  it('AC-6: retryFollowStatus はフォロー状態を取り直す', async () => {
    const followApi = makeFollowApi({
      getStatus: vi.fn()
        .mockRejectedValueOnce(new Error('boom'))
        .mockResolvedValueOnce({ data: { status: 'PENDING' } }),
    })
    const { wiring } = setup(followApi)
    await wiring.fetchFollowStatus()
    expect(wiring.followStatus.value).toBe('ERROR')

    await wiring.retryFollowStatus()

    expect(wiring.followStatus.value).toBe('PENDING')
  })

  it('検分修繕2: slug が変わった瞬間に同期的に状態を初期化し、A の遅延した解除応答を B に反映しない', async () => {
    const unfollow = deferred()
    const followApi = makeFollowApi({ unfollow: vi.fn().mockReturnValue(unfollow.promise) })
    apiMock.mockReturnValue(new Promise(() => {}))
    const { slug, loadPermissionsSpy, wiring } = setup(followApi)
    await wiring.fetchFollowStatus()
    wiring.showCancelSupporterConfirm.value = true

    const cancelling = wiring.cancelSupporter()
    slug.value = 'team-b'
    // ページの slug watch が詳細取得を await する前の時点で、既に初期化されている。
    expect(wiring.followStatus.value).toBe('UNKNOWN')
    expect(wiring.followLoading.value).toBe(false)
    expect(wiring.showCancelSupporterConfirm.value).toBe(false)

    unfollow.resolve({})
    await cancelling

    expect(wiring.followStatus.value).toBe('UNKNOWN')
    expect(loadPermissionsSpy).not.toHaveBeenCalled()
    expect(notificationSuccessMock).not.toHaveBeenCalled()
  })

  it('検分修繕2: 解除後の権限再取得の開始後に遷移しても、A の権限応答で B の roleName を上書きしない', async () => {
    const permsA = deferred<ReturnType<typeof perms>>()
    const permsB = deferred<ReturnType<typeof perms>>()
    apiMock.mockImplementation((url: string) =>
      url.includes('/team-a/') ? permsA.promise : permsB.promise)
    const followApi = makeFollowApi()
    const { slug, roleAccess, loadPermissionsSpy, wiring } = setup(followApi)
    await wiring.fetchFollowStatus()

    const cancelling = wiring.cancelSupporter()
    await vi.waitFor(() => expect(loadPermissionsSpy).toHaveBeenCalledTimes(1))
    slug.value = 'team-b'
    await vi.waitFor(() => expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/team-b/me/permissions'))

    permsB.resolve(perms('MEMBER'))
    await vi.waitFor(() => expect(roleAccess.roleName.value).toBe('MEMBER'))
    permsA.reject(new Error('A failed late'))
    await cancelling

    expect(roleAccess.roleName.value).toBe('MEMBER')
    expect(wiring.followPermissionSyncError.value).toBe(false)
    expect(notificationErrorMock).not.toHaveBeenCalled()
  })

  it('検分修繕3: A の解除成功→権限再取得待機中に B へ遷移→B の解除確認を開いても、A の権限応答到着で B のダイアログを閉じない', async () => {
    const permsA = deferred<ReturnType<typeof perms>>()
    apiMock.mockImplementation((url: string) =>
      url.includes('/team-a/') ? permsA.promise : Promise.resolve(perms('MEMBER')))
    const followApi = makeFollowApi()
    const { slug, wiring } = setup(followApi)
    await wiring.fetchFollowStatus()

    // A の解除は成功し、権限再取得（A 向け）が未解決のまま B へ遷移する。
    const cancelling = wiring.cancelSupporter()
    await vi.waitFor(() => expect(followApi.unfollow).toHaveBeenCalledTimes(1))
    slug.value = 'team-b'
    // B で解除確認ダイアログを開く（A の権限応答とは無関係に B の UI 操作として開く）。
    wiring.showCancelSupporterConfirm.value = true

    // A の権限応答が遅れて到着しても、B のダイアログは閉じたままにしてはならない。
    permsA.resolve(perms(null))
    await cancelling

    expect(wiring.showCancelSupporterConfirm.value).toBe(true)
  })

  // CMP-261226-0029 A-13: サポーターになった直後に、再読み込みなしでメニュー（roleName で出し分ける）を出す。
  describe('サポーターになった直後の権限の取り直し（A-13）', () => {
    it('APPROVED になったら権限を取り直し、roleName が SUPPORTER になる', async () => {
      apiMock.mockResolvedValueOnce(perms(null)).mockResolvedValueOnce(perms('SUPPORTER'))
      const { roleAccess, loadPermissionsSpy, wiring } = setup(makeFollowApi())
      await roleAccess.loadPermissions()
      expect(roleAccess.roleName.value).toBeNull()

      await wiring.applySupporter()

      expect(loadPermissionsSpy).toHaveBeenCalledTimes(1)
      expect(roleAccess.roleName.value).toBe('SUPPORTER')
      expect(wiring.followPermissionSyncError.value).toBe(false)
    })

    it('権限の取り直しが失敗しても登録は成功扱いで、同期失敗を立て、再試行は権限だけを取り直す', async () => {
      apiMock.mockRejectedValueOnce(new Error('503')).mockResolvedValueOnce(perms('SUPPORTER'))
      const followApi = makeFollowApi()
      const { roleAccess, loadPermissionsSpy, wiring } = setup(followApi)

      await wiring.applySupporter()

      expect(wiring.followStatus.value).toBe('APPROVED')
      expect(notificationSuccessMock).toHaveBeenCalledWith('common.scopeShell.supporter_registered')
      expect(handleApiErrorMock).not.toHaveBeenCalled()
      expect(wiring.followPermissionSyncError.value).toBe(true)
      expect(notificationErrorMock).toHaveBeenCalledTimes(1)
      expect(wiring.followLoading.value).toBe(false)

      await wiring.retryFollowPermissionSync()

      expect(wiring.followPermissionSyncError.value).toBe(false)
      expect(roleAccess.roleName.value).toBe('SUPPORTER')
      expect(loadPermissionsSpy).toHaveBeenCalledTimes(2)
      expect(followApi.follow).toHaveBeenCalledTimes(1)
    })

    it('状態の取得だけが失敗したときも権限を取り直し、状態は「取得失敗」にして、再試行で APPROVED に戻る', async () => {
      apiMock.mockResolvedValue(perms('SUPPORTER'))
      const getStatus = vi.fn().mockRejectedValueOnce(new Error('boom')).mockResolvedValue({ data: { status: 'APPROVED' } })
      const { roleAccess, wiring } = setup(makeFollowApi({ getStatus }))

      await wiring.applySupporter()

      expect(roleAccess.roleName.value).toBe('SUPPORTER')
      expect(wiring.followStatus.value).toBe('ERROR')
      expect(wiring.followPermissionSyncError.value).toBe(false)

      await wiring.retryFollowStatus()

      expect(wiring.followStatus.value).toBe('APPROVED')
    })

    it('登録後の状態の取得が失敗しても、その間に始まった新しい取得の結果を「取得失敗」で上書きしない', async () => {
      apiMock.mockResolvedValue(perms('SUPPORTER'))
      const late = deferred<{ data: { status: 'APPROVED' } }>()
      const getStatus = vi.fn().mockReturnValueOnce(late.promise).mockResolvedValue({ data: { status: 'APPROVED' } })
      const { wiring } = setup(makeFollowApi({ getStatus }))

      const applying = wiring.applySupporter()
      await vi.waitFor(() => expect(getStatus).toHaveBeenCalledTimes(1))
      await wiring.fetchFollowStatus()
      late.reject(new Error('A failed late'))
      await applying

      expect(wiring.followStatus.value).toBe('APPROVED')
    })

    it('登録後の状態の取得中に別スコープへ移ったら、A の失敗を B の状態へ反映しない', async () => {
      const late = deferred<{ data: { status: 'APPROVED' } }>()
      const { slug, wiring } = setup(makeFollowApi({ getStatus: vi.fn().mockReturnValue(late.promise) }))
      apiMock.mockResolvedValue(perms(null))

      const applying = wiring.applySupporter()
      await nextTick()
      slug.value = 'team-b'
      late.reject(new Error('A failed late'))
      await applying

      expect(wiring.followStatus.value).toBe('UNKNOWN')
      expect(handleApiErrorMock).not.toHaveBeenCalled()
    })

    it('同期失敗の再試行は、取り直しが終わるまで二重に走らせず、その間は処理中にする', async () => {
      const pending = deferred<ReturnType<typeof perms>>()
      apiMock.mockRejectedValueOnce(new Error('503')).mockReturnValue(pending.promise)
      const { loadPermissionsSpy, wiring } = setup(makeFollowApi())
      await wiring.applySupporter()
      expect(loadPermissionsSpy).toHaveBeenCalledTimes(1)

      const first = wiring.retryFollowPermissionSync()
      const second = wiring.retryFollowPermissionSync()
      expect(wiring.followLoading.value).toBe(true)
      expect(loadPermissionsSpy).toHaveBeenCalledTimes(2)
      pending.resolve(perms('SUPPORTER'))
      await Promise.all([first, second])

      expect(loadPermissionsSpy).toHaveBeenCalledTimes(2)
      expect(wiring.followLoading.value).toBe(false)
      expect(wiring.followPermissionSyncError.value).toBe(false)
    })

    it('同期失敗の再試行中に別スコープへ移ったら、A の完了で B の処理中を消さない', async () => {
      const permsA = deferred<ReturnType<typeof perms>>()
      const followB = deferred()
      const follow = vi.fn().mockResolvedValueOnce({}).mockReturnValue(followB.promise)
      apiMock.mockRejectedValueOnce(new Error('503')).mockReturnValueOnce(permsA.promise).mockResolvedValue(perms(null))
      const { slug, wiring } = setup(makeFollowApi({ follow }))
      await wiring.applySupporter()

      const retrying = wiring.retryFollowPermissionSync()
      slug.value = 'team-b'
      expect(wiring.followLoading.value).toBe(false)
      const applyingB = wiring.applySupporter()
      permsA.resolve(perms('SUPPORTER'))
      await retrying
      expect(wiring.followLoading.value).toBe(true)
      followB.resolve({})
      await applyingB
      expect(wiring.followLoading.value).toBe(false)
    })

    it('承認待ち（PENDING）ではロールが変わらないので、権限を取り直さない', async () => {
      const { loadPermissionsSpy, wiring } = setup(makeFollowApi({ getStatus: vi.fn().mockResolvedValue({ data: { status: 'PENDING' } }) }))

      await wiring.applySupporter()

      expect(wiring.followStatus.value).toBe('PENDING')
      expect(loadPermissionsSpy).not.toHaveBeenCalled()
    })

    it('follow が失敗したら権限を取り直さない', async () => {
      const { loadPermissionsSpy, wiring } = setup(makeFollowApi({ follow: vi.fn().mockRejectedValue(new Error('boom')) }))

      await wiring.applySupporter()

      expect(loadPermissionsSpy).not.toHaveBeenCalled()
      expect(wiring.followPermissionSyncError.value).toBe(false)
    })

    it('権限を取り直している間に別スコープへ移ったら、A の失敗を B へ反映しない', async () => {
      const permsA = deferred<ReturnType<typeof perms>>()
      apiMock.mockImplementation((url: string) =>
        url.includes('/team-a/') ? permsA.promise : Promise.resolve(perms('MEMBER')))
      const { slug, roleAccess, loadPermissionsSpy, wiring } = setup(makeFollowApi())

      const applying = wiring.applySupporter()
      await vi.waitFor(() => expect(loadPermissionsSpy).toHaveBeenCalledTimes(1))
      slug.value = 'team-b'
      expect(wiring.followPermissionReloading.value).toBe(false)
      await vi.waitFor(() => expect(roleAccess.roleName.value).toBe('MEMBER'))
      permsA.reject(new Error('A failed late'))
      await applying

      expect(roleAccess.roleName.value).toBe('MEMBER')
      expect(wiring.followStatus.value).toBe('UNKNOWN')
      expect(wiring.followPermissionSyncError.value).toBe(false)
      expect(notificationErrorMock).not.toHaveBeenCalled()
    })

    it('取り直している間だけ「裏で取り直し中」を立てる（シェルが本文を読み込み表示へ戻さないため）', async () => {
      const pending = deferred<ReturnType<typeof perms>>()
      apiMock.mockReturnValue(pending.promise)
      const { wiring } = setup(makeFollowApi())

      const applying = wiring.applySupporter()
      await vi.waitFor(() => expect(wiring.followPermissionReloading.value).toBe(true))
      pending.resolve(perms('SUPPORTER'))
      await applying

      expect(wiring.followPermissionReloading.value).toBe(false)
    })

    it('ほかの再試行で権限の取得が成功したら、残っていた同期失敗を消す', async () => {
      apiMock.mockRejectedValueOnce(new Error('503')).mockResolvedValueOnce(perms('SUPPORTER'))
      const { roleAccess, wiring } = setup(makeFollowApi())
      await wiring.applySupporter()
      expect(wiring.followPermissionSyncError.value).toBe(true)

      await roleAccess.loadPermissions()
      await nextTick()

      expect(wiring.followPermissionSyncError.value).toBe(false)
    })
  })
})

/**
 * 両シェルページが本 composable を実物の loadPermissions と結線し、ヘッダ・確認ダイアログへ
 * そのラッパーを渡していることの最小限の固定（ラッパー内部の挙動は上の単体テストで検証）。
 */
describe.each([
  ['app/pages/organizations/[slug].vue', 'orgSlug', 'OrgPageHeader'],
  ['app/pages/teams/[slug].vue', 'teamSlug', 'TeamPageHeader'],
])('%s のフォロー結線', (file, slugName, header) => {
  const source = readFileSync(resolve(process.cwd(), file), 'utf8').replace(/\r\n/g, '\n')

  it('useScopeFollowWiring に slug と実物の roleName/loadPermissions を渡している', () => {
    expect(source).toMatch(new RegExp(`useScopeFollowWiring\\(\\{\\s*scopeSlug: ${slugName},`))
    expect(source).toContain('roleAccess: { roleName, roleLoadFailed, loadPermissions },')
    // 先行リリース A4-2 T5: 閉鎖判定を渡し、閉鎖中はフォロー API を呼ばない。
    expect(source).toContain('extendedScopeOpen: useExtendedScopeOpen(),')
  })

  it('ヘッダと確認ダイアログが composable のラッパーを直接呼ぶ', () => {
    const headerBlock = source.match(new RegExp(`<${header}[\\s\\S]*?/>`))?.[0] ?? ''
    expect(headerBlock).toContain(':follow-status="followStatus"')
    expect(headerBlock).toContain(':follow-permission-sync-error="followPermissionSyncError"')
    expect(headerBlock).toContain('@cancel-supporter="cancelSupporter"')
    expect(headerBlock).toContain('@retry-follow-status="retryFollowStatus"')
    expect(headerBlock).toContain('@retry-follow-permission-sync="retryFollowPermissionSync"')
    expect(source).toMatch(/v-model:visible="showCancelSupporterConfirm"[\s\S]*?@click="cancelSupporter"/)
  })
})
