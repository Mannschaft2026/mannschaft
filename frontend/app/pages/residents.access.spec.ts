import { clearNuxtState, useAuthStore, useNuxtApp } from '#imports'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import OrganizationResidents from './organizations/[slug]/residents.vue'
import TeamResidents from './teams/[slug]/residents.vue'

/**
 * CMP-261226-0545: 居室の一覧は、管理者・副管理者と確定するまで読み込まない。
 * 権限の判定（useRoleAccess）と「見つかりません」の共有状態（useScopeNotFound）は本物を使い、API の応答だけを差し替える。
 */
const mocks = vi.hoisted(() => ({
  getPermissions: vi.fn(),
  getUnits: vi.fn(),
}))
mockNuxtImport('useApi', () => () => (url: string) => {
  const path = url.split('?')[0]!
  if (path.endsWith('/test-scope/me/permissions')) return mocks.getPermissions(path)
  if (path.endsWith('/test-scope/dwelling-units')) return mocks.getUnits(path)
  // チーム画面の入口判定（公開チームは部外者にも 200 を返す）
  if (path === '/api/v1/teams/test-scope') return Promise.resolve({ data: { id: 'test-scope', numericId: 1 } })
  return Promise.reject(new Error(`想定外の API: ${path}`))
})
mockNuxtImport('useRoute', () => () => ({ path: '/x', query: {}, hash: '', params: { slug: 'test-scope' } }))

const access = (roleName: string | null, scopeAdminOrDeputy: boolean) =>
  ({ data: { roleName, permissions: [], scopeAdmin: roleName === 'ADMIN', scopeAdminOrDeputy } })
const units = { data: [{ id: 1, unitNumber: '101', floor: 1, residentCount: 1 }] }
function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((res) => { resolve = res })
  return { promise, resolve }
}

describe.each([
  ['組織', 'organizations', OrganizationResidents],
  ['チーム', 'teams', TeamResidents],
] as const)('CMP-261226-0545 住民台帳の画面（%s）', (_label, base, page) => {
  let wrapper: VueWrapper
  const testid = (id: string) => wrapper.find(`[data-testid="${id}"]`)
  const notFound = () => useNuxtApp().payload.state['$sscope-not-found'] === true
  async function mountPage() {
    wrapper = await mountSuspended(page)
    await flushPromises()
  }

  beforeEach(async () => {
    vi.resetAllMocks()
    clearNuxtState(['scope-not-found', 'scope-not-found-generation'])
    await useNuxtApp().$i18n.setLocale('ja')
    mocks.getUnits.mockResolvedValue(units)
  })
  afterEach(() => wrapper?.unmount())

  it.each(['ADMIN', 'DEPUTY_ADMIN'])('%s には一覧と住戸の追加を出す', async (role) => {
    mocks.getPermissions.mockResolvedValue(access(role, true))
    await mountPage()

    expect(mocks.getUnits).toHaveBeenCalledExactlyOnceWith(`/api/v1/${base}/test-scope/dwelling-units`)
    expect(wrapper.text()).toContain('101')
    expect(testid('dwelling-unit-create-button').exists()).toBe(true)
    expect(testid('residents-access-denied').exists()).toBe(false)
  })

  it.each(['MEMBER', 'SUPPORTER'])('%s には権限が無い旨だけを出し、一覧 API を1回も呼ばない', async (role) => {
    mocks.getPermissions.mockResolvedValue(access(role, false))
    await mountPage()

    expect(testid('residents-access-denied').text()).toContain('この画面をご利用いただけません')
    expect(testid('residents-access-denied-retry').exists()).toBe(false)
    expect(testid('dwelling-unit-create-button').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('住戸情報がありません')
    expect(mocks.getUnits).not.toHaveBeenCalled()
    expect(notFound()).toBe(false)
  })

  it.each([
    ['null', access(null, false)],
    ['項目なし', { data: { permissions: [], scopeAdminOrDeputy: false } }],
  ])('部外者（ロールが%s）は「見つかりません」にし、一覧 API を呼ばない', async (_role, response) => {
    mocks.getPermissions.mockResolvedValue(response)
    await mountPage()

    expect(notFound()).toBe(true)
    expect(testid('residents-access-denied').exists()).toBe(false)
    expect(mocks.getUnits).not.toHaveBeenCalled()
  })

  it.each([403, 404])('権限の取得が %d なら「見つかりません」にする', async (status) => {
    mocks.getPermissions.mockRejectedValue({ status })
    await mountPage()

    expect(notFound()).toBe(true)
    expect(mocks.getUnits).not.toHaveBeenCalled()
  })

  it('権限の取得に失敗したら再試行でき、成功すれば一覧を出す', async () => {
    mocks.getPermissions.mockRejectedValueOnce({ status: 500 }).mockResolvedValue(access('ADMIN', true))
    await mountPage()

    expect(testid('residents-access-error').exists()).toBe(true)
    expect(testid('residents-access-denied').exists()).toBe(false)
    expect(notFound()).toBe(false)
    expect(mocks.getUnits).not.toHaveBeenCalled()

    await testid('residents-access-error-retry').trigger('click')
    await flushPromises()
    expect(testid('residents-access-error').exists()).toBe(false)
    expect(mocks.getUnits).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('101')
  })

  it('権限が確定するまでは読み込み中のままで、一覧 API を呼ばない', async () => {
    const pending = deferred<unknown>()
    mocks.getPermissions.mockReturnValue(pending.promise)
    await mountPage()

    expect(testid('residents-loading').exists()).toBe(true)
    expect(testid('residents-access-denied').exists()).toBe(false)
    expect(testid('dwelling-unit-create-button').exists()).toBe(false)
    expect(mocks.getUnits).not.toHaveBeenCalled()

    pending.resolve(access('ADMIN', true))
    await flushPromises()
    expect(testid('residents-loading').exists()).toBe(false)
    expect(wrapper.text()).toContain('101')
  })

  it('一覧の取得が通信失敗なら再試行、403なら「見つかりません」にする', async () => {
    mocks.getPermissions.mockResolvedValue(access('ADMIN', true))
    mocks.getUnits.mockRejectedValueOnce({ status: 500 }).mockRejectedValueOnce({ status: 403 })
    await mountPage()
    expect(notFound()).toBe(false)

    await testid('dwelling-units-error-state-retry').trigger('click')
    await flushPromises()
    expect(notFound()).toBe(true)
  })

  it('利用者が替わったら読み込み済みの一覧を消し、前の利用者あての遅い応答も出さない', async () => {
    mocks.getPermissions.mockResolvedValueOnce(access('ADMIN', true)).mockResolvedValue(access('MEMBER', false))
    const slow = deferred<unknown>()
    mocks.getUnits.mockReturnValue(slow.promise)
    await mountPage()
    expect(mocks.getUnits).toHaveBeenCalledTimes(1)

    const auth = useAuthStore()
    const before = auth.user
    try {
      auth.user = { id: 999 } as unknown as typeof auth.user
      await flushPromises()
      slow.resolve(units)
      await flushPromises()
      expect(testid('residents-access-denied').exists()).toBe(true)
      expect(wrapper.text()).not.toContain('101')
      expect(notFound()).toBe(false)
      expect(mocks.getUnits).toHaveBeenCalledTimes(1)
    } finally {
      auth.user = before
    }
  })
})
